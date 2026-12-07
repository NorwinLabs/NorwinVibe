package com.norwinlabs.vibe;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The library as the car sees it, built from the snapshot the web UI pushes. Plain Java (no Android classes), so the unit tests
 * in app/src/test can check it off the phone.
 *
 * Snapshot: { songs: [{id, t, a, al, p, d}], lists: [{id, name, ids}], favs, recent, most, stale: [ids], last: id, grid }
 *   t title, a artist, al album, p the file (empty: only the web player can open it), d length in seconds
 */
final class CarLibrary {
    static final class Song { String id = "", title = "", artist = "", album = "", path = ""; long dur; }

    final Map<String, Song> songs = new LinkedHashMap<>();
    final Map<String, List<String>> albums = new LinkedHashMap<>(), artists = new LinkedHashMap<>();
    final List<String[]> lists = new ArrayList<>(); // [id, name]
    final Map<String, List<String>> listIds = new LinkedHashMap<>();
    final List<String> favs = new ArrayList<>(), recent = new ArrayList<>(), most = new ArrayList<>(), stale = new ArrayList<>();
    String last = "";
    boolean grid = true;

    private static List<String> ids(JSONArray a) {
        List<String> out = new ArrayList<>();
        for (int i = 0; a != null && i < a.length(); i++) { String s = a.optString(i, ""); if (!s.isEmpty()) out.add(s); }
        return out;
    }

    /** Never throws: a broken snapshot gives an empty (or partial) library. */
    static CarLibrary parse(String json) {
        CarLibrary m = new CarLibrary();
        try {
            JSONObject o = json == null || json.isEmpty() ? new JSONObject() : new JSONObject(json);
            m.grid = o.optBoolean("grid", true);
            m.last = o.optString("last", "");
            JSONArray songs = o.optJSONArray("songs");
            for (int i = 0; songs != null && i < songs.length(); i++) {
                JSONObject t = songs.optJSONObject(i);
                if (t == null) continue;
                Song s = new Song();
                s.id = t.optString("id", ""); s.title = t.optString("t", ""); s.artist = t.optString("a", ""); s.album = t.optString("al", ""); s.path = t.optString("p", ""); s.dur = t.optLong("d", 0);
                if (s.id.isEmpty() || m.songs.containsKey(s.id)) continue;
                m.songs.put(s.id, s);
                if (!s.album.isEmpty()) add(m.albums, s.album, s.id);
                if (!s.artist.isEmpty()) add(m.artists, s.artist, s.id);
            }
            JSONArray lists = o.optJSONArray("lists");
            for (int i = 0; lists != null && i < lists.length(); i++) {
                JSONObject l = lists.optJSONObject(i);
                if (l == null || l.optString("id", "").isEmpty()) continue;
                m.lists.add(new String[]{ l.optString("id"), l.optString("name", "") });
                m.listIds.put(l.optString("id"), m.known(ids(l.optJSONArray("ids"))));
            }
            m.favs.addAll(m.known(ids(o.optJSONArray("favs"))));
            m.recent.addAll(m.known(ids(o.optJSONArray("recent"))));
            m.most.addAll(m.known(ids(o.optJSONArray("most"))));
            m.stale.addAll(m.known(ids(o.optJSONArray("stale"))));
        } catch (Exception ignored) { }
        sortKeys(m.albums); sortKeys(m.artists); // A-Z, like the library on the phone
        return m;
    }

    private List<String> known(List<String> ids) { List<String> out = new ArrayList<>(); for (String id : ids) if (songs.containsKey(id)) out.add(id); return out; }
    private static void add(Map<String, List<String>> map, String key, String id) { List<String> l = map.get(key); if (l == null) map.put(key, l = new ArrayList<>()); l.add(id); }
    private static void sortKeys(Map<String, List<String>> map) {
        List<String> keys = new ArrayList<>(map.keySet());
        Collections.sort(keys, String.CASE_INSENSITIVE_ORDER);
        Map<String, List<String>> sorted = new LinkedHashMap<>();
        for (String k : keys) sorted.put(k, map.get(k));
        map.clear(); map.putAll(sorted);
    }

    /** The song "Continue" starts from: the one the native player stopped on (savedId), else the one the web UI played last. */
    String resumeId(String savedId) {
        if (savedId != null && songs.containsKey(savedId)) return savedId;
        return songs.containsKey(last) ? last : null;
    }

    /* ---------------- search (typed or spoken on the car screen) ---------------- */

    static final class Results { final List<String> albums = new ArrayList<>(), artists = new ArrayList<>(), songs = new ArrayList<>(); }

    private static String norm(String s) { return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", " ").trim(); }

    /** How well `hay` matches the query's words: every word must be found; a whole-name match ranks first. 0 = no match. */
    static int score(String hay, String query) {
        String h = norm(hay), q = norm(query);
        if (q.isEmpty() || h.isEmpty()) return 0;
        if (h.equals(q)) return 100;
        int n = 0;
        for (String w : q.split(" ")) {
            if (h.startsWith(w) || h.contains(" " + w)) n += 3;      // the start of a word
            else if (h.contains(w)) n += 1;                           // inside a word
            else return 0;
        }
        return n + (h.startsWith(q) ? 10 : 0);
    }

    Results search(String query, int maxEach, int maxSongs) {
        Results r = new Results();
        r.albums.addAll(best(albums.keySet(), query, maxEach));
        r.artists.addAll(best(artists.keySet(), query, maxEach));
        List<Object[]> hits = new ArrayList<>();
        for (Song s : songs.values()) {
            int sc = Math.max(score(s.title, query) * 2, score(s.title + " " + s.artist + " " + s.album, query));
            if (sc > 0) hits.add(new Object[]{ sc, s.id });
        }
        Collections.sort(hits, (a, b) -> (Integer) b[0] - (Integer) a[0]);
        for (int i = 0; i < hits.size() && i < maxSongs; i++) r.songs.add((String) hits.get(i)[1]);
        return r;
    }

    private static List<String> best(Iterable<String> names, String query, int max) {
        List<Object[]> hits = new ArrayList<>();
        for (String n : names) { int sc = score(n, query); if (sc > 0) hits.add(new Object[]{ sc, n }); }
        Collections.sort(hits, (a, b) -> (Integer) b[0] - (Integer) a[0]);
        List<String> out = new ArrayList<>();
        for (int i = 0; i < hits.size() && i < max; i++) out.add((String) hits.get(i)[1]);
        return out;
    }

    /* ---------------- lyrics on the car screen ---------------- */

    /** The index of the lyric line showing at `pos` seconds (times sorted ascending), or -1 before the first line. */
    static int lineAt(double[] times, double pos) {
        int lo = 0, hi = times == null ? -1 : times.length - 1, ans = -1;
        while (lo <= hi) { int mid = (lo + hi) >>> 1; if (times[mid] <= pos) { ans = mid; lo = mid + 1; } else hi = mid - 1; }
        return ans;
    }
}
