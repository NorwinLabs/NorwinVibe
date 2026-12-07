# License Worker (Stripe -> signed key -> email)

Sells Pro ($4.99) and the theme packs ($0.99). After a Stripe payment this Cloudflare Worker signs a license key with
your private key (same format as `scripts/make-license.js`) and emails it to the buyer. The app already verifies these
keys, so nothing in the app changes except the checkout links.

## One-tap activation (the key lands in the app by itself)

1. The buyer taps Buy in the app; the Payment Link opens in the browser and they pay.
2. Stripe sends them to `/thanks?session_id=...`. That page shows a big **Open in NorwinVibe** button, the key in a box with
   a Copy button, and says a copy was emailed. If the key is not ready yet (the buyer got there a moment before Stripe told
   the Worker), the page re-checks by itself every 3 seconds, 10 times.
3. The button opens `norwinvibe://redeem?key=<key>`. The phone (Android) and the Windows app are registered for that link:
   the app opens, checks the key's signature exactly like a pasted key, stores it and says "NorwinVibe Pro is unlocked".
   Only the key is taken from the link, a fake key unlocks nothing, and developer keys are never accepted from a link.
   Windows registers the link the first time the new version runs. On another device, or with an older app, the buyer
   pastes the key from the page or the email as before.

The Stripe account can be shared with other products: the Worker only makes keys for sessions whose Payment Link has
metadata `app` = `norwinvibe` (or whose link id is listed in `LINK_ITEMS`). Everything else is answered "not ours".

## One-time setup

1. **Keys** (skip if done): `node scripts/gen-keys.js` creates `licensing/public.pem` (ships in the app) and
   `.licensing/private.pem` (secret, never commit).
2. **Stripe**: create three Payment Links (Pro, Cyberpunk, Night City). On each, add metadata `app` = `norwinvibe` **and** `item` = `pro`,
   `cyberpunk` or `nightcity` (without `app` the sale is ignored, because the account is shared with other products), and set "After payment > Don't show confirmation page, redirect" to
   `https://<your-worker>.workers.dev/thanks?session_id={CHECKOUT_SESSION_ID}`.
3. **Resend** (resend.com): verify a sending domain, create an API key, set `FROM_EMAIL` in `wrangler.toml`.
4. **Deploy**:
   ```
   cd worker && npm install
   npx wrangler kv namespace create KEYS        # paste the id into wrangler.toml
   npx wrangler secret put LICENSE_PRIVATE_KEY  # paste the contents of .licensing/private.pem
   npx wrangler secret put RESEND_API_KEY
   npx wrangler deploy
   ```
5. **Stripe webhook**: Developers > Webhooks > add `https://<your-worker>.workers.dev/stripe-webhook` for
   `checkout.session.completed` and `checkout.session.async_payment_succeeded`, then
   `npx wrangler secret put STRIPE_WEBHOOK_SECRET` with its `whsec_...`.
6. **App**: put each Payment Link URL in `store.config.json` (`checkoutUrl`), and `https://<your-worker>.workers.dev/restore` as `restoreUrl` (this shows "Lost your key? Email my keys" in the Theme Store), then ship a new build.

Pro includes every theme pack. Check it end to end in Stripe test mode first (card 4242 4242 4242 4242).
## Owner checklist (still to do by hand)

- [ ] Stripe: three Payment Links with metadata `app` = `norwinvibe` + `item`, redirecting to `/thanks?session_id={CHECKOUT_SESSION_ID}` (step 2).
- [ ] Resend domain + API key, then deploy the Worker with its KV namespace and secrets (steps 3-4).
- [ ] Stripe webhook pointed at `/stripe-webhook`, and its `whsec_...` saved as a secret (step 5).
- [ ] Fill `store.config.json`: each `checkoutUrl` (the Payment Link URLs) and `restoreUrl`, then ship new desktop and phone builds (step 6).
- [ ] Test purchase in Stripe test mode on a phone and on Windows: tap "Open in NorwinVibe" and check it unlocks.

`npm test` checks signing, the Stripe signature check, a full purchase (key stored + emailed, retries harmless), that other products' sales are
ignored, the thank-you page (one-tap link encoded and escaped, auto-refresh while waiting) and the restore flow, all locally with fakes.
