// One-time (and safe to re-run) Stripe setup for selling NorwinVibe, in a Stripe account that may also sell other products
// (it is shared with NorwinInventory). Run by .github/workflows/setup-selling.yml; never needs to run on anyone's computer.
//
//   STRIPE_SECRET_KEY=sk_... WORKER_URL=https://...workers.dev node worker/setup/stripe-setup.mjs <webhook-secret-out-file>
//
// Creates, or finds and reuses, for Pro and each theme pack in store.config.json:
//   a product + price (tagged metadata app=norwinvibe, item=<id>) and a Payment Link whose metadata carries the same tags
//   (Stripe copies a link's metadata onto its checkout sessions, which is how the license worker knows a sale is ours),
//   redirecting to <worker>/thanks after payment.
// Then (re)creates the webhook endpoint <worker>/stripe-webhook. Stripe only reveals an endpoint's signing secret when it is
// created, so an existing one for that URL is replaced. The secret is written to the given file, never printed.
// Prints the Payment Link URLs as JSON on the last line of stdout.

import fs from 'node:fs';

const KEY = process.env.STRIPE_SECRET_KEY || '';
const WORKER = String(process.env.WORKER_URL || '').replace(/\/+$/, '');
const MODE = process.env.STRIPE_MODE || 'test'; // test | live: the key must match, so a test run can never touch real money
const out = process.argv[2];
const APP = 'norwinvibe';
const EVENTS = ['checkout.session.completed', 'checkout.session.async_payment_succeeded'];

const die = (msg) => { console.error(`::error::${msg}`); process.exit(1); };
if (!/^(sk|rk)_(test|live)_/.test(KEY)) die('STRIPE_SECRET_KEY is missing or is not a Stripe secret / restricted key.');
if (!KEY.includes(`_${MODE}_`)) die(`This is a ${MODE} run but the key is not a ${MODE}-mode key.`);
if (!/^https:\/\/[a-z0-9.-]+(\/|$)/i.test(WORKER)) die('WORKER_URL must be the https address of the license worker.');
if (!out) die('Pass the file to write the webhook signing secret to.');

// Stripe's API takes form-encoded bodies with bracketed keys: { a: { b: 1 } } -> a[b]=1
function form(obj, prefix = '', parts = []) {
  for (const [k, v] of Object.entries(obj)) {
    const key = prefix ? `${prefix}[${k}]` : k;
    if (v && typeof v === 'object') form(v, key, parts);
    else if (v !== undefined) parts.push(`${encodeURIComponent(key)}=${encodeURIComponent(String(v))}`);
  }
  return parts.join('&');
}
async function stripe(method, path, body) {
  const r = await fetch(`https://api.stripe.com/v1/${path}`, {
    method, headers: { Authorization: `Bearer ${KEY}`, ...(body ? { 'Content-Type': 'application/x-www-form-urlencoded' } : {}) },
    body: body ? form(body) : undefined,
  });
  const j = await r.json().catch(() => ({}));
  if (!r.ok) die(`Stripe ${method} ${path.split('?')[0]} failed: ${(j.error && j.error.message) || r.status}`);
  return j;
}
async function listAll(path) { // follows Stripe's pagination
  const all = []; let after = '';
  for (;;) {
    const sep = path.includes('?') ? '&' : '?';
    const page = await stripe('GET', `${path}${sep}limit=100${after ? `&starting_after=${after}` : ''}`);
    all.push(...page.data);
    if (!page.has_more || !page.data.length) return all;
    after = page.data[page.data.length - 1].id;
  }
}

const cents = (price) => { const m = /(\d+)(?:\.(\d{1,2}))?/.exec(String(price || '')); return m ? Number(m[1]) * 100 + Number((m[2] || '0').padEnd(2, '0')) : 0; };
const cfg = JSON.parse(fs.readFileSync(new URL('../../store.config.json', import.meta.url), 'utf8'));
const items = Object.entries(cfg.items || {}).map(([id, v]) => ({ id, name: v.name || id, amount: cents(v.price) }));
if (!items.length || items.some((i) => !i.amount)) die('store.config.json needs a name and a price like "$4.99" for every item.');

const products = (await listAll('products?active=true')).filter((p) => p.metadata && p.metadata.app === APP);
const links = (await listAll('payment_links?active=true')).filter((l) => l.metadata && l.metadata.app === APP);
const redirect = `${WORKER}/thanks?session_id={CHECKOUT_SESSION_ID}`;
const result = {};

for (const it of items) {
  const tags = { app: APP, item: it.id };
  let product = products.find((p) => p.metadata.item === it.id);
  if (!product) { product = await stripe('POST', 'products', { name: it.name, metadata: tags }); console.log(`created product ${it.name}`); }
  else if (product.name !== it.name) product = await stripe('POST', `products/${product.id}`, { name: it.name });

  const prices = await listAll(`prices?product=${product.id}&active=true`);
  let price = prices.find((p) => p.unit_amount === it.amount && p.currency === 'usd' && !p.recurring);
  if (!price) { price = await stripe('POST', 'prices', { product: product.id, unit_amount: it.amount, currency: 'usd', metadata: tags }); console.log(`created price ${it.name} $${(it.amount / 100).toFixed(2)}`); }

  let link = links.find((l) => l.metadata.item === it.id && l.metadata.price === price.id);
  if (link && !(link.after_completion && link.after_completion.redirect && link.after_completion.redirect.url === redirect)) {
    link = await stripe('POST', `payment_links/${link.id}`, { after_completion: { type: 'redirect', redirect: { url: redirect } } });
  }
  if (!link) {
    link = await stripe('POST', 'payment_links', {
      line_items: { 0: { price: price.id, quantity: 1 } }, metadata: { ...tags, price: price.id },
      after_completion: { type: 'redirect', redirect: { url: redirect } },
    });
    console.log(`created payment link for ${it.name}`);
  }
  for (const old of links.filter((l) => l.metadata.item === it.id && l.id !== link.id)) await stripe('POST', `payment_links/${old.id}`, { active: false }); // an older price: retire its link
  result[it.id] = link.url;
}

// The webhook: Stripe sends every sale in the account here (including other products'); the worker ignores what is not tagged as ours
const hookUrl = `${WORKER}/stripe-webhook`;
for (const ep of await listAll('webhook_endpoints')) if (ep.url === hookUrl) await stripe('DELETE', `webhook_endpoints/${ep.id}`);
const ep = await stripe('POST', 'webhook_endpoints', { url: hookUrl, enabled_events: Object.fromEntries(EVENTS.map((e, i) => [i, e])), description: 'NorwinVibe license keys', metadata: { app: APP } });
fs.writeFileSync(out, ep.secret, { mode: 0o600 });
console.log('webhook endpoint ready');
console.log(JSON.stringify({ links: result, restoreUrl: `${WORKER}/restore` }));
