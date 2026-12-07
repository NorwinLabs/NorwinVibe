// node src/backup.test.js
const assert = require('assert'), B = require('./backup.js');

// a phone with three songs, a playlist, favourites, stats and settings
const phoneA = {
  device: 'dev-a', merged: [],
  songs: [{ id: 'p:/a/1.mp3', artist: 'Daft Punk', title: 'Digital Love', album: 'Discovery' }, { id: 'p:/a/2.mp3', artist: 'M83', title: 'Midnight City', album: 'Hurry Up' }, { id: 'p:/a/3.mp3', artist: 'Air', title: 'La Femme', album: 'Moon Safari' }],
  playlists: [{ id: 'l1', name: 'Road trip', ids: ['p:/a/1.mp3', 'p:/a/2.mp3', 'p:/a/3.mp3', 'p:/a/gone.mp3'] }],
  favs: [{ id: 'daft punk|digital love', title: 'Digital Love', artist: 'Daft Punk', app: 'Library', ts: 200, thumb: 'data:image/jpeg;base64,AAAA' }, { id: 'm83|midnight city', title: 'Midnight City', artist: 'M83', ts: 100, thumb: 'data:image/jpeg;base64,' + 'A'.repeat(50000) }],
  history: [{ id: 'air|la femme', title: 'La Femme', artist: 'Air', ts: 300 }],
  stats: { v: 1, since: 1000, total: 500, plays: 5, tracks: { 'daft punk|digital love': { t: 'Digital Love', a: 'Daft Punk', s: 400, p: 4, l: 5000 }, 'air|la femme': { t: 'La Femme', a: 'Air', s: 100, p: 1, l: 7000 } }, days: { '2026-12-01': 500 } },
  prefs: { theme: 'retro', lyrics: false, owned: ['pro'], version: '1.0', sleepEnds: 0, caraddrs: ['AA:BB'], pin: true },
  licenses: ['eyJpdGVtIjoicHJvIn0.c2lnbmF0dXJl'],
  ui: { 'nv.ui': { calm: true, big: { x: 1 } }, 'nv.lyrGlobal': 0.4, 'nv.other': 'not copied' },
};
const text = B.makeBackup(phoneA, { now: Date.UTC(2026, 11, 7), id: 'bk1' });
const file = JSON.parse(text);
assert.deepEqual([file.app, file.kind, file.v, file.id, file.device], ['NorwinVibe', 'backup', 1, 'bk1', 'dev-a']);
assert.equal(file.created, '2026-12-07T00:00:00.000Z');
assert.deepEqual(file.data.playlists, [{ name: 'Road trip', songs: [{ id: 'p:/a/1.mp3', k: 'daft punk|digital love|discovery' }, { id: 'p:/a/2.mp3', k: 'm83|midnight city|hurry up' }, { id: 'p:/a/3.mp3', k: 'air|la femme|moon safari' }] }], 'songs no longer in the library are left out');
assert.deepEqual(file.data.prefs, { theme: 'retro', lyrics: false }, 'only settings, nothing per-device');
assert.equal(file.data.favs[0].thumb, 'data:image/jpeg;base64,AAAA'); assert.equal(file.data.favs[1].thumb, '', 'big pictures stay behind');
assert.deepEqual(Object.keys(file.data.ui), ['nv.ui', 'nv.lyrGlobal']);
assert.equal(file.data.licenses.length, 1);

// restored on another phone: different ids, one song has a different album tag, one is missing
const b = B.parseBackup(text);
const phoneB = {
  device: 'dev-b', merged: [],
  songs: [{ id: 'p:/b/x.mp3', artist: 'daft punk ', title: 'Digital Love', album: 'DISCOVERY' }, { id: 'p:/b/y.mp3', artist: 'M83', title: 'Midnight City', album: 'Single' }],
  playlists: [{ id: 'q1', name: 'road trip', ids: ['p:/b/y.mp3', 'p:/b/other.mp3'] }],
  favs: [{ id: 'm83|midnight city', title: 'Midnight City', artist: 'M83', ts: 400, thumb: 'data:image/jpeg;base64,' + 'B'.repeat(50000) }],
  history: [],
  stats: { v: 1, since: 500, total: 60, plays: 1, tracks: { 'daft punk|digital love': { t: 'Digital Love', a: 'Daft Punk', s: 60, p: 1, l: 9000 } }, days: { '2026-12-01': 60, '2026-12-02': 30 } },
  licenses: [],
};
let n = 0;
const m = B.mergeBackup(phoneB, b, { newId: () => 'new' + (++n) });
// favourites: union, no duplicates, this phone's own picture kept
assert.deepEqual(m.favs.map((e) => e.id), ['m83|midnight city', 'daft punk|digital love']);
assert.equal(m.favs[0].thumb.length > 50000, true);
assert.equal(m.report.favs, 1);
// stats: plays and time added, the latest "last played" kept, new songs added
assert.deepEqual(m.stats.tracks['daft punk|digital love'], { t: 'Digital Love', a: 'Daft Punk', s: 460, p: 5, l: 9000 });
assert.deepEqual(m.stats.tracks['air|la femme'], { t: 'La Femme', a: 'Air', s: 100, p: 1, l: 7000 });
assert.deepEqual([m.stats.total, m.stats.plays, m.stats.since, m.stats.days['2026-12-01'], m.stats.days['2026-12-02']], [560, 6, 500, 560, 30]);
assert.equal(m.report.statsMode, 'sum');
// playlists: matched by tags (case / spaces ignored, album may differ), the clash renamed, the missing song left out
assert.deepEqual(m.playlists.map((p) => [p.id, p.name, p.ids]), [['q1', 'road trip', ['p:/b/y.mp3', 'p:/b/other.mp3']], ['new1', 'Road trip (2)', ['p:/b/x.mp3', 'p:/b/y.mp3']]]);
assert.deepEqual([m.report.songsMatched, m.report.songsTotal, m.report.lists], [2, 3, 1]);
assert.deepEqual(phoneB.playlists[0].ids.length, 2, 'the input is not changed');
// licenses added (checked again by the app), settings only when asked
assert.deepEqual(m.licenses, ['eyJpdGVtIjoicHJvIn0.c2lnbmF0dXJl']);
assert.equal(m.prefs, null); assert.equal(m.ui, null); assert.equal(m.report.settings, false);
assert.deepEqual(B.mergeBackup(phoneB, b, { settings: true }).prefs, { theme: 'retro', lyrics: false });
assert.deepEqual(m.merged, ['bk1']);
assert.match(B.summary(m.report), /^Restored 1 favourite, 1 playlist \(2 of 3 songs found in your library\), stats for 2 songs and 1 license key\./);

// restoring the same backup again: nothing doubles, the playlist is not duplicated
const again = B.mergeBackup({ ...phoneB, favs: m.favs, stats: m.stats, playlists: m.playlists, licenses: m.licenses, merged: m.merged }, b, {});
assert.equal(again.report.statsMode, 'max');
assert.deepEqual(again.stats.tracks['daft punk|digital love'].p, 5);
assert.equal(again.stats.total, 560);
assert.equal(again.playlists.length, 2); assert.equal(again.report.listsSame, 1);
assert.equal(B.summary(again.report).startsWith('Nothing new'), true);
// restored on the phone it came from: matched by id, stats not doubled
const self = B.mergeBackup(phoneA, b, {});
assert.equal(self.report.statsMode, 'max'); assert.equal(self.stats.plays, 5);
// a playlist restored before the music was found is filled in later, not duplicated
const empty = B.mergeBackup({ ...phoneB, songs: [], playlists: [] }, b, { newId: () => 'e1' });
assert.deepEqual(empty.playlists, [{ id: 'e1', name: 'Road trip', ids: [] }]);
const filled = B.mergeBackup({ ...phoneB, playlists: empty.playlists }, b, {});
assert.deepEqual(filled.playlists, [{ id: 'e1', name: 'Road trip', ids: ['p:/b/x.mp3', 'p:/b/y.mp3'] }]);
// the Windows app has no playlists: they are skipped and reported
const desk = B.mergeBackup({ favs: [], stats: null, playlists: null, licenses: ['eyJpdGVtIjoicHJvIn0.c2lnbmF0dXJl'] }, b, {});
assert.equal(desk.playlists, null); assert.equal(desk.report.listsSkipped, 1); assert.deepEqual(desk.licenses, []);
assert.match(B.summary(desk.report), /playlists are only on the phone/);
// name clash with numbers already taken
const clash = B.mergeBackup({ ...phoneB, playlists: [{ id: 'a', name: 'Road trip', ids: ['zz'] }, { id: 'b', name: 'Road trip (2)', ids: ['zz'] }] }, b, { newId: () => 'c' });
assert.equal(clash.playlists[2].name, 'Road trip (3)');

// bad files are rejected
const bad = (t, re) => assert.throws(() => B.parseBackup(t), re);
bad('', /empty/); bad('not json', /not a NorwinVibe backup/); bad('[]', /not a NorwinVibe backup/); bad('null', /not a NorwinVibe backup/);
bad(JSON.stringify({ app: 'Other', kind: 'backup', v: 1, data: {} }), /not a NorwinVibe/);
bad(JSON.stringify({ app: 'NorwinVibe', kind: 'theme', v: 1, data: {} }), /not a NorwinVibe/);
bad(JSON.stringify({ app: 'NorwinVibe', kind: 'backup', v: 2, data: {} }), /newer version/);
bad(JSON.stringify({ app: 'NorwinVibe', kind: 'backup', v: 1, data: 'x' }), /not a NorwinVibe/);
bad('{"app":"NorwinVibe","kind":"backup","v":1,"data":{},"pad":"' + 'x'.repeat(B.MAX_CHARS) + '"}', /too big/);
// ... and anything malformed inside one is dropped, never kept
const evil = B.parseBackup(JSON.stringify({ app: 'NorwinVibe', kind: 'backup', v: 1, id: 7, data: {
  favs: [{ id: 'a|b', title: '<img src=x onerror=alert(1)>', thumb: 'javascript:alert(1)' }, { id: 5 }, 'x', { id: 'a|b' }, { id: '__proto__' }],
  playlists: [{ name: '', songs: [] }, { name: 'ok', songs: [{ id: 3 }, { k: 'a|b' }, { k: 'a|b|c' }, null] }, 'x'],
  stats: { total: -5, plays: 'lots', tracks: { '__proto__': { p: 1 }, 'a|b': { p: 2, s: Infinity }, toString: { p: 1 } }, days: { 'yesterday': 5, '2026-01-01': 9 } },
  prefs: { theme: 'neon', 'bad key': 1, obj: { a: 1 }, long: 'x'.repeat(100), devAsFree: true },
  licenses: ['abcd.efgh', 'no spaces allowed.x', 42],
  ui: { 'nv.ui': { color: '#ff0000', deep: { a: { b: { c: { d: 1 } } } } }, 'vibe.prefs': { theme: 'x' } },
} }));
assert.equal(evil.id, '');
assert.deepEqual(evil.data.favs.map((e) => [e.id, e.thumb]), [['a|b', '']]);
assert.equal(evil.data.favs[0].title, '<img src=x onerror=alert(1)>', 'text is kept as text: the app shows it with textContent');
assert.deepEqual(evil.data.playlists, [{ name: 'ok', songs: [{ id: '', k: 'a|b|c' }] }]);
assert.deepEqual([evil.data.stats.total, evil.data.stats.plays, Object.keys(evil.data.stats.tracks), evil.data.stats.tracks['a|b'], evil.data.stats.days], [0, 0, ['a|b', 'toString'], { t: '', a: '', s: 0, p: 2, l: 0 }, { '2026-01-01': 9 }]);
assert.equal(B.mergeBackup({}, evil, {}).stats.tracks.toString.p, 1, 'odd names are just names');
assert.equal(Object.getPrototypeOf(evil.data.stats.tracks), Object.prototype);
assert.deepEqual(evil.data.prefs, { theme: 'neon' });
assert.deepEqual(evil.data.licenses, ['abcd.efgh']);
assert.deepEqual(evil.data.ui, { 'nv.ui': { color: '#ff0000', deep: { a: { b: {} } } } });

// a file from the earlier "Export" button still restores
const old = B.parseBackup(JSON.stringify({ app: 'NorwinVibe', v: 1, saved: '2026-01-01T00:00:00.000Z', prefs: { theme: 'neon' }, data: { 'nv.favs': JSON.stringify([{ id: 'a|b', title: 'B', artist: 'A', ts: 1 }]), 'nv.stats': '{broken', 'vibe.playlists': JSON.stringify([{ id: 'x', name: 'Old', ids: ['p:/a/1.mp3'] }]), 'nv.lyrGlobal': '0.2' } }));
assert.deepEqual([old.id, old.data.favs.length, old.data.prefs.theme, Object.keys(old.data.stats.tracks).length, old.data.ui['nv.lyrGlobal']], ['old:2026-01-01T00:00:00.000Z', 1, 'neon', 0, 0.2]);
assert.deepEqual(B.mergeBackup(phoneA, old, { newId: () => 'o' }).playlists[1], { id: 'o', name: 'Old', ids: ['p:/a/1.mp3'] }, 'matched by id on the same phone');
console.log('backup ok');
