/* One-tap activation links, shared by the desktop app, the phone app and the tests (node src/redeemlink.test.js).
   The thank-you page after buying (worker/src/index.js) has an "Open in NorwinVibe" button that opens
   norwinvibe://redeem?key=<license key>. The ONLY thing taken from the link is the key, and the app still checks its
   signature exactly like a pasted key, so a made-up link unlocks nothing. Developer keys are never accepted from a link. */
(function (root) {
  const SOLD = ['pro', 'cyberpunk', 'nightcity']; // what a link may unlock (the things the store sells)
  const NAMES = { pro: 'NorwinVibe Pro', cyberpunk: 'The Cyberpunk theme', nightcity: 'The Night City theme' };
  // 'norwinvibe://redeem?key=abc.def' -> 'abc.def'; anything else (other links, junk, a missing or odd-looking key) -> null.
  // Parsed by hand rather than with new URL(), which older Android WebViews read differently for custom schemes.
  function keyFromUrl(url) {
    const m = /^norwinvibe:\/\/redeem\/?\?([^#]*)/i.exec(String(url || '').trim());
    if (!m) return null;
    let key; try { key = new URLSearchParams(m[1]).get('key'); } catch { return null; }
    key = String(key || '').trim();
    return key.length <= 4000 && /^[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+$/.test(key) ? key : null;
  }
  const unlockedText = (item) => `${NAMES[item] || 'Your purchase'} is unlocked`;
  const api = { SOLD, keyFromUrl, unlockedText };
  if (typeof module !== 'undefined' && module.exports) module.exports = api; else root.RedeemLink = api;
})(typeof window !== 'undefined' ? window : globalThis);
