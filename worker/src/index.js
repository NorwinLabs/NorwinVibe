// Sells NorwinVibe license keys: Stripe -> (this Worker) -> signed key emailed to the buyer.
//   POST /stripe-webhook   Stripe `checkout.session.completed`: signs a key and emails it
//   GET  /thanks?session_id=cs_...   page Stripe sends buyers to after paying: shows their key and an "Open in NorwinVibe" button
//                                    (norwinvibe://redeem?key=..., which the app catches and unlocks itself; see src/redeemlink.js)
//   POST /restore                    "Lost your key?": emails every key bought with that address again
// Keys have the same format scripts/make-license.js makes: base64url(JSON) + '.' + base64url(ed25519 signature).

const ITEMS = ['pro', 'cyberpunk', 'nightcity'];
const enc = new TextEncoder();
const b64u = (buf) => btoa(String.fromCharCode(...new Uint8Array(buf))).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
const hex = (buf) => [...new Uint8Array(buf)].map((b) => b.toString(16).padStart(2, '0')).join('');
const esc = (s) => String(s).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[c]);

export async function signLicense(privatePem, item, ref) {
  const der = Uint8Array.from(atob(privatePem.replace(/-----[^-]+-----|\s/g, '')), (c) => c.charCodeAt(0));
  const key = await crypto.subtle.importKey('pkcs8', der, { name: 'Ed25519' }, false, ['sign']);
  const payload = enc.encode(JSON.stringify({ item, ref, ts: Date.now() }));
  return `${b64u(payload)}.${b64u(await crypto.subtle.sign('Ed25519', key, payload))}`;
}

// Stripe-Signature: t=<unix>,v1=<hmac sha256 of "t.body"> (5 minute tolerance)
export async function verifyStripe(body, header, secret, now = Date.now()) {
  const parts = Object.fromEntries((header || '').split(',').map((p) => p.split('=')));
  if (!parts.t || !parts.v1 || Math.abs(now / 1000 - Number(parts.t)) > 300) return false;
  const key = await crypto.subtle.importKey('raw', enc.encode(secret), { name: 'HMAC', hash: 'SHA-256' }, false, ['sign']);
  const mac = hex(await crypto.subtle.sign('HMAC', key, enc.encode(`${parts.t}.${body}`)));
  return mac.length === parts.v1.length && [...mac].reduce((d, c, i) => d | (c.charCodeAt(0) ^ parts.v1.charCodeAt(i)), 0) === 0;
}

// The Stripe account is shared with other products (NorwinInventory...), so their purchases arrive here too. A sale is ours only if
// its Payment Link carries metadata app = norwinvibe (plus item = pro / cyberpunk / nightcity), or its link id is listed in LINK_ITEMS.
function itemFor(session, env) {
  const md = session.metadata || {};
  let links = {}; try { links = JSON.parse(env.LINK_ITEMS || '{}') || {}; } catch { /* bad JSON */ }
  const item = (md.app === 'norwinvibe' && md.item) || (session.payment_link && Object.hasOwn(links, session.payment_link) ? links[session.payment_link] : null);
  return ITEMS.includes(item) ? item : null;
}

const NAMES = { pro: 'NorwinVibe Pro', cyberpunk: 'the Cyberpunk theme', nightcity: 'the Night City theme' };

async function sendEmail(env, to, item, key) {
  const r = await fetch('https://api.resend.com/emails', {
    method: 'POST', headers: { Authorization: `Bearer ${env.RESEND_API_KEY}`, 'Content-Type': 'application/json' },
    body: JSON.stringify({
      from: env.FROM_EMAIL, to: [to], subject: `Your NorwinVibe license key`,
      text: `Thanks for buying ${NAMES[item]}!\n\nYour license key:\n\n${key}\n\nTo unlock it: open NorwinVibe > Settings > Theme Store > Redeem, paste the key and confirm. Keep this email; the key works on every device you paste it into.\n`,
    }),
  });
  if (!r.ok) throw new Error(`email failed: ${r.status} ${await r.text()}`);
}

async function addEmailKey(env, email, item, key) {
  const k = `email:${email.trim().toLowerCase()}`, list = JSON.parse((await env.KEYS.get(k)) || '[]');
  if (!list.some((x) => x.key === key)) list.push({ item, key });
  await env.KEYS.put(k, JSON.stringify(list));
}

const CORS = { 'Access-Control-Allow-Origin': '*', 'Access-Control-Allow-Methods': 'POST, OPTIONS', 'Access-Control-Allow-Headers': 'Content-Type' };
// "Lost your key?": always answers ok (so nobody can probe which emails bought), at most one email per address per minute
async function restore(request, env) {
  let email = '';
  try { email = String((await request.json()).email || '').trim().toLowerCase(); } catch { /* not JSON */ }
  const json = (o, status = 200) => new Response(JSON.stringify(o), { status, headers: { ...CORS, 'Content-Type': 'application/json' } });
  if (!/^[^\s@]{1,64}@[^\s@]{1,190}$/.test(email)) return json({ ok: false }, 400);
  if (await env.KEYS.get(`rl:${email}`)) return json({ ok: true });
  await env.KEYS.put(`rl:${email}`, '1', { expirationTtl: 60 });
  const list = JSON.parse((await env.KEYS.get(`email:${email}`)) || '[]');
  if (list.length) await sendKeysEmail(env, email, list);
  return json({ ok: true });
}
async function sendKeysEmail(env, to, list) {
  const body = list.map((x) => `${NAMES[x.item] || x.item}:\n${x.key}`).join('\n\n');
  const r = await fetch('https://api.resend.com/emails', {
    method: 'POST', headers: { Authorization: `Bearer ${env.RESEND_API_KEY}`, 'Content-Type': 'application/json' },
    body: JSON.stringify({ from: env.FROM_EMAIL, to: [to], subject: 'Your NorwinVibe license keys', text: `Here are your license keys again.\n\n${body}\n\nOpen NorwinVibe > Settings > Theme Store > Redeem and paste one.\n` }),
  });
  if (!r.ok) throw new Error(`email failed: ${r.status}`);
}

async function webhook(request, env) {
  const body = await request.text();
  if (!(await verifyStripe(body, request.headers.get('Stripe-Signature'), env.STRIPE_WEBHOOK_SECRET))) return new Response('bad signature', { status: 400 });
  const event = JSON.parse(body);
  if (event.type !== 'checkout.session.completed' && event.type !== 'checkout.session.async_payment_succeeded') return new Response('ignored');
  const s = event.data.object;
  if (s.payment_status !== 'paid') return new Response('not paid yet'); // delayed methods send async_payment_succeeded later
  const item = itemFor(s, env);
  if (!item) return new Response('not ours', { status: 200 }); // another product's sale (or an unknown item); 200 so Stripe stops retrying
  if (await env.KEYS.get(`order:${s.id}`)) return new Response('already sent');
  const key = await signLicense(env.LICENSE_PRIVATE_KEY, item, s.id);
  await env.KEYS.put(`order:${s.id}`, JSON.stringify({ item, key }));
  const to = s.customer_details && s.customer_details.email;
  if (to) await addEmailKey(env, to, item, key); // remembered by email so "Lost your key?" can send it again
  if (to) await sendEmail(env, to, item, key); // a thrown error returns 500 so Stripe retries; the key is already stored
  return new Response('ok');
}

// The link the "Open in NorwinVibe" button opens. The app takes ONLY the key from it and checks its signature like a pasted key.
export const redeemLink = (key) => `norwinvibe://redeem?key=${encodeURIComponent(key)}`;
const TRIES = 10; // the buyer can land here a moment before Stripe's webhook has made the key: re-check every 3 s, 10 times

async function thanks(url, env) {
  const id = url.searchParams.get('session_id') || '';
  const ok = /^cs_[A-Za-z0-9_]+$/.test(id);
  const rec = ok ? await env.KEYS.get(`order:${id}`) : null;
  const o = rec ? JSON.parse(rec) : null;
  const page = (inner, head = '') => new Response(`<!doctype html><meta charset=utf-8><meta name=viewport content="width=device-width,initial-scale=1"><title>NorwinVibe</title>${head}<body style="font:16px system-ui;max-width:560px;margin:10vh auto;padding:0 16px;background:#0c0c12;color:#fff">${inner}`, { headers: { 'Content-Type': 'text/html;charset=utf-8', 'Cache-Control': 'no-store' } });
  if (!o) {
    const n = Math.max(0, Math.min(TRIES, parseInt(url.searchParams.get('n'), 10) || 0));
    const again = ok && n < TRIES ? `<meta http-equiv=refresh content="3;url=/thanks?session_id=${esc(encodeURIComponent(id))}&amp;n=${n + 1}">` : '';
    return page(`<h2>Thanks!</h2><p>Your key is being prepared${again ? ' &ndash; this page updates by itself in a moment' : ''}. It is also emailed to you, so you can close this page if it takes long. You can refresh this page too.</p>`, again);
  }
  return page(`<h2>Thanks for buying ${esc(NAMES[o.item])}!</h2>
<p><a href="${esc(redeemLink(o.key))}" style="display:block;text-align:center;padding:18px;border-radius:14px;background:#7c5cff;color:#fff;font-size:20px;font-weight:600;text-decoration:none">Open in NorwinVibe</a></p>
<p style="opacity:.8">That unlocks it in the app on this device. On another device, or if the button does nothing (an older NorwinVibe), paste the key in NorwinVibe &rsaquo; Settings &rsaquo; Theme Store &rsaquo; Redeem.</p>
<p>Your license key (a copy has been emailed to you too):</p><textarea id=k readonly rows=5 style="width:100%;font:13px monospace" onclick="this.select()">${esc(o.key)}</textarea>
<p><button onclick="navigator.clipboard.writeText(document.getElementById('k').value).then(()=>{this.textContent='Copied'})" style="padding:8px 16px;font:inherit">Copy key</button></p>`);
}

export { webhook, restore };
export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (request.method === 'OPTIONS') return new Response(null, { status: 204, headers: CORS });
    if (request.method === 'POST' && url.pathname === '/stripe-webhook') return webhook(request, env);
    if (request.method === 'POST' && url.pathname === '/restore') return restore(request, env);
    if (request.method === 'GET' && url.pathname === '/thanks') return thanks(url, env);
    return new Response('Not found', { status: 404 });
  },
};
