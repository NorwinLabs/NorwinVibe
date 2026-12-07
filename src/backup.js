/* Backup & restore: one file with your favourites, history, playlists, listening stats, settings and license keys, so you can move
   them to another phone or to the Windows app. Song files are NOT in it (they would make it huge); playlists remember each song's
   artist, title and album so the other device can find the same songs in its own library.
   Restoring ADDS to what is already on the device (nothing is deleted), and settings only change if you ask for that.
   The file is checked very strictly: anything of the wrong type, too long or unexpected is dropped, never run.
   Pure functions, shared by the app and the tests (node src/backup.test.js). */
(function (root) {
  const MAX_CHARS = 8e6; // biggest file we will read (about 8 MB)
  const MAX = { favs: 5000, history: 200, keepHistory: 60, lists: 500, listSongs: 5000, tracks: 50000, days: 20000, licenses: 50, prefs: 120 };
  const THUMB_MAX = 12000; // small pictures (the Windows app's) travel with favourites; big phone covers are left out to keep the file small
  const BAD_KEYS = new Set(['__proto__', 'constructor', 'prototype']);
  const NOT_SETTINGS = new Set(['owned', 'sleepEnds', 'version', 'licenses', 'devAsFree', 'installId', 'notesVersion', 'adminToken', 'caraddrs', 'pin', 'mini']); // per-device or not settings at all
  const UI_KEYS = ['nv.ui', 'nv.looks', 'nv.lyroff', 'nv.lyrGlobal', 'vibe.fx']; // look / sound choices kept outside the main settings
  const LICENSE = /^[A-Za-z0-9_-]{4,4000}\.[A-Za-z0-9_-]{4,400}$/;

  const isObj = (o) => !!o && typeof o === 'object' && !Array.isArray(o);
  const str = (v, max) => (typeof v === 'string' && v.length <= max ? v : '');
  const num = (v) => (typeof v === 'number' && Number.isFinite(v) && v >= 0 ? v : 0);
  const okKey = (k, max) => typeof k === 'string' && k.length > 0 && k.length <= max && !BAD_KEYS.has(k);
  const norm = (v) => String(v || '').trim().toLowerCase();
  const tagKey = (t) => `${norm(t.artist)}|${norm(t.title)}|${norm(t.album)}`; // how a song is recognised on another device
  const noAlbum = (k) => k.split('|').slice(0, 2).join('|');

  /* ---------- cleaning: each returns only well-formed data ---------- */
  function cleanEntries(list, cap) { // favourites / history: [{ id: "artist|title", title, artist, app, ts, thumb }]
    const out = [], seen = new Set();
    for (const e of Array.isArray(list) ? list : []) {
      if (out.length >= cap) break;
      if (!isObj(e) || !okKey(e.id, 400) || seen.has(e.id)) continue;
      seen.add(e.id);
      const thumb = str(e.thumb, THUMB_MAX);
      out.push({ id: e.id, title: str(e.title, 300), artist: str(e.artist, 300), app: str(e.app, 60), ts: num(e.ts), thumb: /^data:image\/(jpeg|png|webp);base64,[A-Za-z0-9+/=]+$/.test(thumb) ? thumb : '' });
    }
    return out;
  }
  function cleanStats(s) { // { since, total (seconds), plays, tracks: { "artist|title": { t, a, s: seconds, p: plays, l: last played (ms) } }, days: { "2026-12-07": seconds } }
    const out = { v: 1, since: 0, total: 0, plays: 0, tracks: {}, days: {} };
    if (!isObj(s)) return out;
    out.since = num(s.since); out.total = num(s.total); out.plays = Math.floor(num(s.plays));
    let n = 0;
    if (isObj(s.tracks)) for (const [k, t] of Object.entries(s.tracks)) {
      if (n >= MAX.tracks) break;
      if (!okKey(k, 400) || !isObj(t)) continue;
      out.tracks[k] = { t: str(t.t, 300), a: str(t.a, 300), s: num(t.s), p: Math.floor(num(t.p)), l: num(t.l) }; n++;
    }
    n = 0;
    if (isObj(s.days)) for (const [k, v] of Object.entries(s.days)) {
      if (n >= MAX.days) break;
      if (/^\d{4}-\d{2}-\d{2}$/.test(k)) { out.days[k] = num(v); n++; }
    }
    return out;
  }
  function cleanLists(list) { // [{ name, songs: [{ id, k: "artist|title|album" }] }]
    const out = [];
    for (const p of Array.isArray(list) ? list : []) {
      if (out.length >= MAX.lists) break;
      if (!isObj(p)) continue;
      const name = str(p.name, 200).trim().slice(0, 60); if (!name) continue;
      const songs = [];
      for (const s of Array.isArray(p.songs) ? p.songs : []) {
        if (songs.length >= MAX.listSongs) break;
        if (!isObj(s)) continue;
        const id = str(s.id, 1000), k = str(s.k, 1000);
        if ((id || k) && (!k || k.split('|').length === 3)) songs.push({ id, k });
      }
      out.push({ name, songs });
    }
    return out;
  }
  function cleanPrefs(p) { // plain switches and choices only; each app checks them again when it applies them
    const out = {}; let n = 0;
    if (!isObj(p)) return out;
    for (const [k, v] of Object.entries(p)) {
      if (n >= MAX.prefs) break;
      if (!/^[A-Za-z][A-Za-z0-9]{0,30}$/.test(k) || NOT_SETTINGS.has(k)) continue;
      if (typeof v === 'boolean' || (typeof v === 'string' && v.length <= 40) || (typeof v === 'number' && Number.isFinite(v))) { out[k] = v; n++; }
    }
    return out;
  }
  function cleanJson(v, depth) { // plain data (numbers, text, lists, objects), a few levels deep, nothing else
    if (v === null || typeof v === 'boolean' || (typeof v === 'number' && Number.isFinite(v))) return v;
    if (typeof v === 'string') return v.length <= 2000 ? v : undefined;
    if (depth <= 0) return undefined;
    if (Array.isArray(v)) return v.slice(0, 1000).map((x) => cleanJson(x, depth - 1)).filter((x) => x !== undefined);
    if (isObj(v)) {
      const out = {}; let n = 0;
      for (const [k, x] of Object.entries(v)) { if (n >= 5000) break; if (!okKey(k, 400)) continue; const c = cleanJson(x, depth - 1); if (c !== undefined) { out[k] = c; n++; } }
      return out;
    }
    return undefined;
  }
  function cleanUi(u) {
    const out = {};
    if (!isObj(u)) return out;
    for (const k of UI_KEYS) if (k in u) { const c = cleanJson(u[k], 4); if (c !== undefined && c !== null) out[k] = c; }
    return out;
  }
  const cleanLicenses = (l) => [...new Set((Array.isArray(l) ? l : []).filter((k) => typeof k === 'string' && LICENSE.test(k.trim())).map((k) => k.trim()))].slice(0, MAX.licenses);
  const cleanData = (d) => ({
    favs: cleanEntries(d.favs, MAX.favs), history: cleanEntries(d.history, MAX.history), playlists: cleanLists(d.playlists),
    stats: cleanStats(d.stats), prefs: cleanPrefs(d.prefs), licenses: cleanLicenses(d.licenses), ui: cleanUi(d.ui),
  });

  /* ---------- making a backup ---------- */
  // cur: { favs, history, playlists: [{ name, ids }] or null, songs: [{ id, artist, title, album }], stats, prefs, licenses, ui, device }
  function makeBackup(cur, opts) {
    const o = opts || {};
    const byId = new Map((cur.songs || []).map((t) => [t.id, t]));
    const playlists = (cur.playlists || []).map((p) => ({ name: p.name, songs: (p.ids || []).map((id) => byId.get(id)).filter(Boolean).map((t) => ({ id: t.id, k: tagKey(t) })) }));
    const out = {
      app: 'NorwinVibe', kind: 'backup', v: 1, created: new Date(o.now || Date.now()).toISOString(),
      id: o.id || Math.random().toString(36).slice(2, 12), device: str(cur.device, 64),
      data: cleanData({ ...cur, playlists }),
    };
    let text = JSON.stringify(out);
    if (text.length > MAX_CHARS) { // too big: drop the favourite / history pictures first
      out.data.favs.forEach((e) => { e.thumb = ''; }); out.data.history.forEach((e) => { e.thumb = ''; });
      text = JSON.stringify(out);
    }
    return text;
  }

  /* ---------- reading a backup file (throws a plain-English Error if it is not one we can use) ---------- */
  function parseBackup(text) {
    if (typeof text !== 'string' || !text.trim()) throw new Error('That file is empty');
    if (text.length > MAX_CHARS) throw new Error('That file is too big to be a NorwinVibe backup');
    let o; try { o = JSON.parse(text); } catch { throw new Error('That is not a NorwinVibe backup'); }
    if (!isObj(o) || o.app !== 'NorwinVibe' || !isObj(o.data)) throw new Error('That is not a NorwinVibe backup');
    if (o.kind === undefined && o.v === 1) return fromOldBackup(o); // made by an earlier version of the app
    if (o.kind !== 'backup') throw new Error('That is not a NorwinVibe backup');
    if (o.v !== 1) throw new Error('That backup was made by a newer version of NorwinVibe. Update the app, then try again.');
    return { id: str(o.id, 64), device: str(o.device, 64), created: str(o.created, 40), data: cleanData(o.data) };
  }
  function fromOldBackup(o) { // { app, v: 1, saved, prefs, data: { "nv.favs": "<text>", ... } }
    const get = (k) => { try { return typeof o.data[k] === 'string' ? JSON.parse(o.data[k]) : undefined; } catch { return undefined; } };
    const lists = get('vibe.playlists');
    const ui = {}; UI_KEYS.forEach((k) => { const v = get(k); if (v !== undefined) ui[k] = v; });
    const created = str(o.saved, 40);
    return {
      id: created ? 'old:' + created : '', device: '', created,
      data: cleanData({ favs: get('nv.favs'), history: get('nv.history'), stats: get('nv.stats'), prefs: o.prefs, ui, licenses: [],
        playlists: Array.isArray(lists) ? lists.map((p) => (isObj(p) ? { name: p.name, songs: (Array.isArray(p.ids) ? p.ids : []).map((id) => ({ id })) } : null)) : [] }),
    };
  }

  /* ---------- restoring: merges a backup into what is on this device ----------
     cur: { favs, history, stats, playlists: [{ id, name, ids }] or null (no playlists on this device), songs, licenses, device, merged: [backup ids] }
     opts: { settings: true to also restore settings, newId: () => a new playlist id }
     Stats are added together, except when the backup came from this same device or was already restored once: then the higher
     number wins, so restoring twice never doubles your play counts. */
  function mergeBackup(cur, b, opts) {
    const o = opts || {}, d = b.data, r = { favs: 0, history: 0, lists: 0, listsSame: 0, listsSkipped: 0, songsMatched: 0, songsTotal: 0, tracks: 0, licenses: 0, settings: false, statsMode: 'sum' };
    const merged = Array.isArray(cur.merged) ? cur.merged.filter((x) => typeof x === 'string') : [];

    const union = (have, add, cap, key) => {
      const list = (Array.isArray(have) ? have : []).filter((e) => isObj(e) && typeof e.id === 'string'), ids = new Set(list.map((e) => e.id)); let n = 0; // this device's own entries are kept as they are
      for (const e of add) if (!ids.has(e.id)) { list.push(e); ids.add(e.id); n++; }
      list.sort((x, y) => (y.ts || 0) - (x.ts || 0)); r[key] = n;
      return list.slice(0, cap);
    };
    const favs = union(cur.favs, d.favs, MAX.favs, 'favs');
    const history = union(cur.history, d.history, MAX.keepHistory, 'history');
    r.history = Math.min(r.history, history.length);

    const stats = cleanStats(cur.stats), add = d.stats;
    const same = (b.device && b.device === cur.device) || (b.id && merged.includes(b.id));
    r.statsMode = same ? 'max' : 'sum';
    const comb = (x, y) => (same ? Math.max(x, y) : x + y);
    for (const [k, t] of Object.entries(add.tracks)) {
      const h = Object.prototype.hasOwnProperty.call(stats.tracks, k) ? stats.tracks[k] : null;
      if (!h) { stats.tracks[k] = { ...t }; r.tracks++; continue; }
      const before = h.p;
      h.s = comb(h.s, t.s); h.p = comb(h.p, t.p); h.l = Math.max(h.l, t.l); h.t = h.t || t.t; h.a = h.a || t.a;
      if (h.p !== before) r.tracks++;
    }
    for (const [k, v] of Object.entries(add.days)) stats.days[k] = comb(stats.days[k] || 0, v);
    stats.total = comb(stats.total, add.total); stats.plays = comb(stats.plays, add.plays);
    stats.since = Math.min(...[stats.since, add.since].filter((x) => x > 0), Date.now());

    let playlists = null;
    if (Array.isArray(cur.playlists)) {
      playlists = cur.playlists.map((p) => ({ ...p, ids: [...(p.ids || [])] }));
      const songs = cur.songs || [], byId = new Map(songs.map((t) => [t.id, t])), byKey = new Map(), byTitle = new Map();
      for (const t of songs) { const k = tagKey(t); if (!byKey.has(k)) byKey.set(k, t.id); if (!byTitle.has(noAlbum(k))) byTitle.set(noAlbum(k), t.id); }
      const find = (s) => { // same id with the same tags (this phone), else the same artist + title + album, else the same artist + title
        const t = byId.get(s.id); if (t && (!s.k || tagKey(t) === s.k)) return t.id;
        return s.k ? byKey.get(s.k) || byTitle.get(noAlbum(s.k)) || '' : '';
      };
      const lower = (n) => n.toLowerCase();
      for (const p of d.playlists) {
        const ids = [...new Set(p.songs.map(find).filter(Boolean))];
        const clash = playlists.find((x) => lower(x.name) === lower(p.name));
        const family = playlists.filter((x) => lower(x.name) === lower(p.name) || (lower(x.name).startsWith(lower(p.name) + ' (') && /\(\d+\)$/.test(x.name)));
        if (family.some((x) => ids.every((id) => x.ids.includes(id)))) { r.listsSame++; continue; } // already here, maybe as "Road trip (2)" (restored before)
        r.songsTotal += p.songs.length; r.songsMatched += Math.min(ids.length, p.songs.length);
        if (clash && clash.ids.every((id) => ids.includes(id))) { clash.ids = ids; r.lists++; continue; } // a part of it (restored before all the music was found): fill it in
        let name = p.name;
        for (let i = 2; playlists.some((x) => lower(x.name) === lower(name)); i++) name = `${p.name.slice(0, 60 - String(i).length - 3)} (${i})`;
        playlists.push({ id: o.newId ? o.newId() : Math.random().toString(36).slice(2), name, ids }); r.lists++;
      }
    } else r.listsSkipped = d.playlists.length;

    const have = new Set(cleanLicenses(cur.licenses)), licenses = d.licenses.filter((k) => !have.has(k));
    r.licenses = licenses.length;
    const prefs = o.settings ? d.prefs : null, ui = o.settings ? d.ui : null;
    r.settings = !!o.settings && (Object.keys(d.prefs).length + Object.keys(d.ui).length) > 0;
    if (b.id && !merged.includes(b.id)) merged.push(b.id);
    return { favs, history, stats, playlists, licenses, prefs, ui, merged: merged.slice(-50), report: r };
  }

  // the report as one plain-English sentence
  function summary(r) {
    const n = (x, one, many) => `${x} ${x === 1 ? one : many || one + 's'}`;
    const parts = [];
    if (r.favs) parts.push(n(r.favs, 'favourite'));
    if (r.lists) parts.push(`${n(r.lists, 'playlist')} (${r.songsMatched} of ${n(r.songsTotal, 'song')} found in your library)`);
    if (r.tracks) parts.push(`stats for ${n(r.tracks, 'song')}`);
    if (r.licenses) parts.push(n(r.licenses, 'license key'));
    if (r.settings) parts.push('your settings');
    let s = parts.length ? 'Restored ' + parts.join(', ').replace(/, ([^,]*)$/, ' and $1') + '.' : 'Nothing new to restore: this device already has everything in that backup.';
    if (r.listsSkipped) s += ` ${n(r.listsSkipped, 'playlist')} skipped (playlists are only on the phone).`;
    if (r.lists && r.songsMatched < r.songsTotal) s += ' Songs not on this device were left out; add them, then restore again to fill the playlists.';
    return s;
  }

  const api = { makeBackup, parseBackup, mergeBackup, summary, tagKey, UI_KEYS, MAX_CHARS };
  if (typeof module !== 'undefined' && module.exports) module.exports = api; else root.Backup = api;
})(typeof window !== 'undefined' ? window : globalThis);
