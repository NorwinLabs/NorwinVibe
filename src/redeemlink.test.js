// node src/redeemlink.test.js
const assert = require('assert');
const { keyFromUrl, unlockedText, SOLD } = require('./redeemlink.js');
const k = 'eyJpdGVtIjoicHJvIn0.c2lnLV9fc2ln';
assert.equal(keyFromUrl(`norwinvibe://redeem?key=${k}`), k);
assert.equal(keyFromUrl(`NorwinVibe://redeem/?key=${encodeURIComponent(k)}&x=1#frag`), k, 'trailing slash, other params, fragment, case');
assert.equal(keyFromUrl(`norwinvibe://redeem?key=%20${k}%20`), k, 'spaces around the key are dropped');
assert.equal(keyFromUrl(`norwinvibe://other?key=${k}`), null, 'only the redeem link');
assert.equal(keyFromUrl(`https://evil.test/?key=${k}`), null, 'only our scheme');
assert.equal(keyFromUrl(`xnorwinvibe://redeem?key=${k}`), null);
assert.equal(keyFromUrl('norwinvibe://redeem'), null, 'no key');
assert.equal(keyFromUrl('norwinvibe://redeem?key='), null, 'empty key');
assert.equal(keyFromUrl('norwinvibe://redeem?key=<script>.x'), null, 'odd characters rejected');
assert.equal(keyFromUrl('norwinvibe://redeem?key=nodot'), null, 'not key-shaped');
assert.equal(keyFromUrl(`norwinvibe://redeem?key=${'a'.repeat(4000)}.b`), null, 'absurdly long');
assert.equal(keyFromUrl(null), null); assert.equal(keyFromUrl(undefined), null); assert.equal(keyFromUrl(42), null);
assert.equal(unlockedText('pro'), 'NorwinVibe Pro is unlocked');
assert(!SOLD.includes('dev'), 'developer keys are never accepted from a link');
console.log('redeemlink ok');
