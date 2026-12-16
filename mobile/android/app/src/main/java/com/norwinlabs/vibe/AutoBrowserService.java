package com.norwinlabs.vibe;

import android.content.Context;
import android.content.Intent;
import android.media.session.MediaSession;
import android.net.Uri;
import android.os.Bundle;
import android.os.Process;
import android.support.v4.media.MediaBrowserCompat;
import android.support.v4.media.MediaDescriptionCompat;
import android.support.v4.media.session.MediaSessionCompat;

import androidx.media.MediaBrowserServiceCompat;

import com.getcapacitor.JSArray;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Android Auto (and Google Assistant) media browsing. The web UI pushes a snapshot of the library (see {@link CarLibrary}) and this
 * service turns it into the car's browse tree: tabs for Home (Continue, Shuffle all, Favourites, Recently played, Most played,
 * Not played in a while, All songs), Albums, Artists and Playlists, plus search from the car screen.
 *
 * Large tiles (the default, "grid" in the snapshot): albums, artists and playlists show as big covers in a grid, the way the car
 * shows them for the big music apps; covers come from {@link ArtProvider}. Songs stay a list, which is easier to read while driving.
 *
 * Picking something goes to the web UI if it is running; with the app closed the native player plays it straight away.
 * Built on MediaBrowserServiceCompat (androidx.media) because the car's search only reaches compat services.
 * Pro only: for free users the web UI pushes an empty snapshot.
 */
public class AutoBrowserService extends MediaBrowserServiceCompat {
    private static final String ROOT = "root", HOME = "home", ALBUMS = "albums", ARTISTS = "artists", LISTS = "lists",
            SONGS = "songs", FAVS = "fav", RECENT = "recent", MOST = "most", STALE = "stale", SHUFFLE_ALL = "*all*", RESUME = "*resume*",
            MODE_SHUFFLE = "*mode-shuffle*", MODE_REPEAT = "*mode-repeat*", // the Shuffle / Repeat switches on Home
            SLEEP = "*sleep*", SLEEP_SET = "*sleep:"; // the sleep timer folder on Home, and its choices ("*sleep:30*"; 0 is off)
    static final String SEP = "\u0001";
    private static final String PREFS = "vibe_auto";
    private static final int MAX_ITEMS = 500; // the car only shows so many anyway, and every item crosses to Android Auto in one go

    // Android Auto's content-style hints (androidx.media.utils.MediaConstants)
    private static final String STYLE_SUPPORTED = "android.media.browse.CONTENT_STYLE_SUPPORTED";
    private static final String STYLE_BROWSABLE = "android.media.browse.CONTENT_STYLE_BROWSABLE_HINT";
    private static final String STYLE_PLAYABLE = "android.media.browse.CONTENT_STYLE_PLAYABLE_HINT";
    private static final String STYLE_SINGLE = "android.media.browse.CONTENT_STYLE_SINGLE_ITEM_HINT";
    private static final String SEARCH_SUPPORTED = "android.media.browse.SEARCH_SUPPORTED";
    private static final String GROUP_TITLE = "android.media.browse.CONTENT_STYLE_GROUP_TITLE_HINT";
    private static final int LIST = 1, GRID = 2;

    static volatile boolean alive = false;
    private static AutoBrowserService instance;

    /* ---------------- the library, as the car sees it ---------------- */

    private static volatile CarLibrary model;
    private static final Object LOCK = new Object();

    private static java.io.File snapFile(Context c) { return new java.io.File(c.getFilesDir(), "auto.json"); }

    /** The current library, read from disk the first time (the car can connect before the app has run). */
    static CarLibrary model(Context c) {
        CarLibrary m = model;
        if (m != null) return m;
        synchronized (LOCK) {
            if (model != null) return model;
            String json = "";
            try {
                java.io.File f = snapFile(c.getApplicationContext());
                if (f.exists()) {
                    byte[] raw = new byte[(int) f.length()];
                    try (java.io.FileInputStream in = new java.io.FileInputStream(f)) { int off = 0, n; while (off < raw.length && (n = in.read(raw, off, raw.length - off)) > 0) off += n; }
                    json = new String(raw, "UTF-8");
                } else json = c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("snap", ""); // (older versions kept it here)
            } catch (Exception ignored) { }
            model = CarLibrary.parse(json);
            return model;
        }
    }

    static CarLibrary.Song song(Context c, String id) { return id == null ? null : model(c).songs.get(id); }

    /** Called by the plugin when the web UI has a new library snapshot. */
    static void setSnapshot(Context ctx, String json) {
        final Context app = ctx.getApplicationContext();
        final String snap = json == null ? "" : json;
        model = CarLibrary.parse(snap);
        new Thread(() -> { // the snapshot can be large: write it off the main thread
            java.io.File f = snapFile(app), tmp = new java.io.File(f.getPath() + ".tmp");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) { out.write(snap.getBytes("UTF-8")); } catch (Exception e) { return; }
            if (tmp.renameTo(f)) app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("snap").apply();
        }).start();
        AutoBrowserService s = instance;
        if (s != null) s.refresh();
    }

    private final Set<String> loaded = Collections.synchronizedSet(new HashSet<>());
    static boolean isModeItem(String mediaId) { return MODE_SHUFFLE.equals(mediaId) || MODE_REPEAT.equals(mediaId) || (mediaId != null && mediaId.startsWith(SLEEP_SET)); }

    /** Shuffle or repeat changed (from anywhere): redraw Home so its switches show the new state. */
    static void modesChanged() { AutoBrowserService s = instance; if (s != null) { try { s.notifyChildrenChanged(HOME); s.notifyChildrenChanged(SLEEP); } catch (Exception ignored) { } } }

    private void refresh() {
        notifyChildrenChanged(ROOT);
        List<String> ids; synchronized (loaded) { ids = new ArrayList<>(loaded); }
        for (String id : ids) if (!ROOT.equals(id)) notifyChildrenChanged(id);
    }

    /* ---------------- the service ---------------- */

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        alive = true;
        model(this);
        MediaSession s = MediaPlaybackService.ensureSession(this);
        setSessionToken(MediaSessionCompat.Token.fromToken(s.getSessionToken()));
    }

    @Override
    public void onDestroy() {
        alive = false;
        if (instance == this) instance = null;
        MediaPlaybackService.carGone(); // lyrics come off the subtitle
        super.onDestroy();
    }

    private static final String[] CAR_HOSTS = { "com.google.android.projection.gearhead", "com.google.android.apps.automotive.templates.host", "com.google.android.gms" };

    private boolean trusted(String pkg, int uid) {
        if (uid == Process.myUid() || uid == Process.SYSTEM_UID) return true;
        return getPackageName().equals(pkg) || "com.google.android.projection.gearhead".equals(pkg) || "com.google.android.googlequicksearchbox".equals(pkg)
                || "com.google.android.carassistant".equals(pkg) || "com.google.android.apps.automotive.templates.host".equals(pkg) || "com.android.systemui".equals(pkg)
                || "com.google.android.autosimulator".equals(pkg) || "com.google.android.gms".equals(pkg);
    }

    @Override
    public BrowserRoot onGetRoot(String clientPackageName, int clientUid, Bundle rootHints) {
        if (!trusted(clientPackageName, clientUid)) return null;
        // Android Auto connects to the media app when it starts (and when the user opens the app on the car screen): start the music
        for (String host : CAR_HOSTS) if (host.equals(clientPackageName)) {
            getApplicationContext().getSharedPreferences("vibe_car", Context.MODE_PRIVATE).edit().putLong("aaSeen", System.currentTimeMillis()).apply(); // (the music service keeps playing through the connection hand-over)
            carConnected(getApplicationContext());
            break;
        }
        grantArt(clientPackageName);
        Bundle extras = new Bundle();
        boolean grid = model(this).grid;
        extras.putBoolean(STYLE_SUPPORTED, true);
        extras.putBoolean(SEARCH_SUPPORTED, true);
        extras.putInt(STYLE_BROWSABLE, grid ? GRID : LIST); // albums, artists, playlists: big covers
        extras.putInt(STYLE_PLAYABLE, LIST);                // songs: a list, easier to read at a glance
        return new BrowserRoot(ROOT, extras);
    }

    /** Lets the car read the covers ArtProvider serves (it is not exported: only the apps we hand them to can read them). */
    private void grantArt(String pkg) {
        Uri base = ArtProvider.base(this);
        int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION;
        List<String> pkgs = new ArrayList<>();
        if (pkg != null && !pkg.equals(getPackageName())) pkgs.add(pkg);
        for (String h : CAR_HOSTS) if (!pkgs.contains(h)) pkgs.add(h);
        for (String p : pkgs) { try { grantUriPermission(p, base, flags); } catch (Exception ignored) { } } // (a package that is not installed)
    }

    private static final long QUIET_MS = 90 * 1000; // Android Auto reconnects a few times as it starts: only start the music once
    private static void carConnected(Context c) {
        android.content.SharedPreferences sp = c.getSharedPreferences("vibe_car", Context.MODE_PRIVATE);
        if (!sp.getBoolean("aa", true)) return;
        long now = System.currentTimeMillis();
        if (now - sp.getLong("lastAA", 0) < QUIET_MS) return;
        sp.edit().putLong("lastAA", now).apply();
        MediaServicePlugin.dispatchCar(c, "aa");
    }

    /* ---------------- items ---------------- */

    private MediaBrowserCompat.MediaItem item(String id, String title, String sub, boolean playable, Uri icon, Bundle extras) {
        MediaDescriptionCompat.Builder d = new MediaDescriptionCompat.Builder().setMediaId(id).setTitle(title).setSubtitle(sub);
        if (icon != null) d.setIconUri(icon);
        if (extras != null) d.setExtras(extras);
        return new MediaBrowserCompat.MediaItem(d.build(), playable ? MediaBrowserCompat.MediaItem.FLAG_PLAYABLE : MediaBrowserCompat.MediaItem.FLAG_BROWSABLE);
    }

    private Uri art(String songId) { return songId == null ? null : ArtProvider.uri(this, songId); }
    private Uri res(int drawable) { return Uri.parse("android.resource://" + getPackageName() + "/" + drawable); }

    /** A tile that opens a list of songs (Favourites, an album, ...): its songs show as a list even in large-tile mode. */
    private static Bundle songsInside() { Bundle b = new Bundle(); b.putInt(STYLE_PLAYABLE, LIST); return b; }
    /** A big tile, for one item in a list (Continue and Shuffle all on Home). */
    private static Bundle bigTile() { Bundle b = new Bundle(); b.putInt(STYLE_SINGLE, GRID); return b; }
    private static Bundle group(Bundle b, String title) { if (b == null) b = new Bundle(); b.putString(GROUP_TITLE, title); return b; }

    private static String count(int n) { return n == 1 ? "1 song" : n + " songs"; }
    private static String first(List<String> ids) { return ids == null || ids.isEmpty() ? null : ids.get(0); }

    private void songs(List<MediaBrowserCompat.MediaItem> out, CarLibrary m, String prefix, List<String> ids, String groupTitle) {
        for (int i = 0; ids != null && i < ids.size() && out.size() < MAX_ITEMS; i++) {
            CarLibrary.Song s = m.songs.get(ids.get(i));
            if (s == null) continue;
            out.add(item(prefix + s.id, s.title, s.artist, true, art(s.id), groupTitle == null ? null : group(null, groupTitle)));
        }
    }

    private String savedId() { return getSharedPreferences("vibe_queue", Context.MODE_PRIVATE).getString("id", null); }

    @Override
    public void onLoadChildren(String parentId, Result<List<MediaBrowserCompat.MediaItem>> result) {
        loaded.add(parentId);
        List<MediaBrowserCompat.MediaItem> out = new ArrayList<>();
        try {
            CarLibrary m = model(this);
            if (ROOT.equals(parentId)) {
                // the car shows these as tabs across the top (it takes up to four)
                if (!m.songs.isEmpty()) out.add(item(HOME, "Home", null, false, null, null));
                if (!m.albums.isEmpty()) out.add(item(ALBUMS, "Albums", null, false, null, null));
                if (!m.artists.isEmpty()) out.add(item(ARTISTS, "Artists", null, false, null, null));
                if (!m.lists.isEmpty()) out.add(item(LISTS, "Playlists", null, false, null, null));
            } else if (HOME.equals(parentId)) {
                String r = m.resumeId(savedId());
                if (r != null) { CarLibrary.Song s = m.songs.get(r); out.add(item(RESUME, "Continue: " + s.title, s.artist, true, art(r), bigTile())); }
                out.add(item(SHUFFLE_ALL, "Shuffle all", count(m.songs.size()), true, res(R.drawable.ic_shuffle_on), bigTile()));
                // switches: tapping one flips it (the same as the shuffle / repeat buttons beside the car's player controls)
                boolean sh = MediaPlaybackService.shuffleOn(); String rp = MediaPlaybackService.repeatMode();
                out.add(item(MODE_SHUFFLE, sh ? "Shuffle: On" : "Shuffle: Off", "Tap to turn " + (sh ? "off" : "on"), true,
                        res(sh ? R.drawable.ic_shuffle_on : R.drawable.ic_shuffle), group(null, "Play mode")));
                out.add(item(MODE_REPEAT, "List".equals(rp) ? "Repeat: All" : "Track".equals(rp) ? "Repeat: One song" : "Repeat: Off",
                        "Tap for " + ("None".equals(rp) ? "repeat all" : "List".equals(rp) ? "repeat one song" : "no repeat"), true,
                        res("Track".equals(rp) ? R.drawable.ic_repeat_one_on : "List".equals(rp) ? R.drawable.ic_repeat_on : R.drawable.ic_repeat), group(null, "Play mode")));
                int left = SleepTimer.minutesLeft();
                out.add(item(SLEEP, SleepTimer.label(), left > 0 ? "Tap to change or turn off" : "Pause the music after a while", false,
                        res(R.drawable.ic_sleep), group(songsInside(), "Play mode")));
                if (!m.favs.isEmpty()) out.add(item(FAVS, "Favourites", count(m.favs.size()), false, art(first(m.favs)), songsInside()));
                if (!m.recent.isEmpty()) out.add(item(RECENT, "Recently played", count(m.recent.size()), false, art(first(m.recent)), songsInside()));
                if (!m.most.isEmpty()) out.add(item(MOST, "Most played", count(m.most.size()), false, art(first(m.most)), songsInside()));
                if (!m.stale.isEmpty()) out.add(item(STALE, "Not played in a while", count(m.stale.size()), false, art(first(m.stale)), songsInside()));
                out.add(item(SONGS, "All songs", count(m.songs.size()), false, art(m.songs.isEmpty() ? null : m.songs.keySet().iterator().next()), songsInside()));
            } else if (SLEEP.equals(parentId)) {
                int left = SleepTimer.minutesLeft();
                if (left > 0) out.add(item(SLEEP_SET + "0*", "Turn off", left + " min left now", true, res(R.drawable.ic_sleep), null));
                for (int mins : SleepTimer.CHOICES)
                    out.add(item(SLEEP_SET + mins + "*", mins < 60 ? mins + " minutes" : mins % 60 == 0 ? (mins / 60) + (mins == 60 ? " hour" : " hours") : (mins / 60.0) + " hours",
                            "Pause the music then", true, res(R.drawable.ic_sleep), null));
            } else if (SONGS.equals(parentId)) {
                songs(out, m, "S", new ArrayList<>(m.songs.keySet()), null);
            } else if (FAVS.equals(parentId)) {
                songs(out, m, "F", m.favs, null);
            } else if (RECENT.equals(parentId)) {
                songs(out, m, "R", m.recent, null);
            } else if (MOST.equals(parentId)) {
                songs(out, m, "M", m.most, null);
            } else if (STALE.equals(parentId)) {
                songs(out, m, "N", m.stale, null);
            } else if (ALBUMS.equals(parentId)) {
                for (Map.Entry<String, List<String>> e : m.albums.entrySet()) {
                    if (out.size() >= MAX_ITEMS) break;
                    CarLibrary.Song s = m.songs.get(first(e.getValue()));
                    out.add(item("B" + e.getKey(), e.getKey(), s != null ? s.artist : count(e.getValue().size()), false, art(first(e.getValue())), songsInside()));
                }
            } else if (ARTISTS.equals(parentId)) {
                for (Map.Entry<String, List<String>> e : m.artists.entrySet()) {
                    if (out.size() >= MAX_ITEMS) break;
                    out.add(item("C" + e.getKey(), e.getKey(), count(e.getValue().size()), false, art(first(e.getValue())), songsInside()));
                }
            } else if (LISTS.equals(parentId)) {
                for (String[] l : m.lists) {
                    List<String> ids = m.listIds.get(l[0]);
                    out.add(item("L" + l[0], l[1], count(ids == null ? 0 : ids.size()), false, art(first(ids)), songsInside()));
                }
            } else if (parentId.startsWith("B")) {
                songs(out, m, "b" + parentId.substring(1) + SEP, m.albums.get(parentId.substring(1)), null);
            } else if (parentId.startsWith("C")) {
                songs(out, m, "c" + parentId.substring(1) + SEP, m.artists.get(parentId.substring(1)), null);
            } else if (parentId.startsWith("L")) {
                String lid = parentId.substring(1);
                songs(out, m, "T" + lid + SEP, m.listIds.get(lid), null);
            }
        } catch (Exception ignored) { }
        result.sendResult(out);
    }

    /** Search typed or spoken on the car screen: matching albums and artists (as tiles), then songs. */
    @Override
    public void onSearch(String query, Bundle extras, Result<List<MediaBrowserCompat.MediaItem>> result) {
        List<MediaBrowserCompat.MediaItem> out = new ArrayList<>();
        try {
            CarLibrary m = model(this);
            CarLibrary.Results r = m.search(query, 6, 60);
            for (String a : r.albums) {
                List<String> ids = m.albums.get(a); CarLibrary.Song s = m.songs.get(first(ids));
                out.add(item("B" + a, a, s != null ? s.artist : "", false, art(first(ids)), group(songsInside(), "Albums")));
            }
            for (String a : r.artists) {
                List<String> ids = m.artists.get(a);
                out.add(item("C" + a, a, count(ids.size()), false, art(first(ids)), group(songsInside(), "Artists")));
            }
            songs(out, m, "Q", r.songs, "Songs");
        } catch (Exception ignored) { }
        result.sendResult(out);
    }

    /* ---------------- playing what was picked ---------------- */

    /**
     * A tile or song picked in the car. Media ids: "*all*" (shuffle everything), "*resume*" (carry on), "S"/"F"/"R"/"M"/"N"/"Q" + songId
     * (all songs / favourites / recently played / most played / not played in a while / a search result), "b" + album, "c" + artist or
     * "T" + playlistId, then SEP + songId.
     */
    static void handlePlay(String mediaId) {
        Context c = MediaPlaybackService.appContext();
        if (mediaId == null || mediaId.isEmpty() || c == null) return;
        CarLibrary m = model(c);
        if (SHUFFLE_ALL.equals(mediaId)) { play(c, null, "*all*", new ArrayList<>(m.songs.keySet()), true); return; }
        if (RESUME.equals(mediaId)) { resume(c); return; }
        if (MODE_SHUFFLE.equals(mediaId)) { MediaPlaybackService.toggleMode("shuffle"); return; }
        if (MODE_REPEAT.equals(mediaId)) { MediaPlaybackService.toggleMode("repeat"); return; }
        if (mediaId.startsWith(SLEEP_SET)) {
            try { SleepTimer.setMinutes(Integer.parseInt(mediaId.substring(SLEEP_SET.length(), mediaId.length() - 1))); } catch (NumberFormatException ignored) { }
            return;
        }
        if (mediaId.length() < 2) return;
        char k = mediaId.charAt(0); String rest = mediaId.substring(1);
        switch (k) {
            case 'S': case 'Q': play(c, rest, null, null, false); return;
            case 'F': play(c, rest, null, m.favs, false); return;
            case 'R': play(c, rest, null, m.recent, false); return;
            case 'M': play(c, rest, null, m.most, false); return;
            case 'N': play(c, rest, null, m.stale, false); return;
            default: break;
        }
        int sep = rest.indexOf(SEP);
        if (sep < 1) return;
        String key = rest.substring(0, sep), id = rest.substring(sep + 1);
        if (k == 'b') play(c, id, null, m.albums.get(key), false);
        else if (k == 'c') play(c, id, null, m.artists.get(key), false);
        else if (k == 'T') play(c, id, key, null, false);
    }

    /** "Continue": carry on with whatever was playing, exactly as the play button does. */
    private static void resume(Context c) {
        if (NativePlayer.engaged() || MediaServicePlugin.alive()) { MediaPlaybackService.command("play", 0); return; }
        if (!MediaPlaybackService.startNative(c)) MediaServicePlugin.openApp(c, "aa");
    }

    /**
     * id: the song to start with (null: a random one); list: a playlist id, or "*all*"; ids: the songs it was picked from.
     * The web UI plays it if it is running; otherwise the native player does, so the car works with the app closed.
     */
    private static void play(Context c, String id, String list, List<String> ids, boolean shuffleAll) {
        if (MediaServicePlugin.alive()) { MediaServicePlugin.dispatchPlay(id, list, null, ids); return; }
        CarLibrary m = model(c);
        List<String> pool = ids != null ? ids : list != null ? m.listIds.get(list) : new ArrayList<>(m.songs.keySet());
        List<CarLibrary.Song> queue = new ArrayList<>();
        for (int i = 0; pool != null && i < pool.size(); i++) { CarLibrary.Song s = m.songs.get(pool.get(i)); if (s != null && !s.path.isEmpty()) queue.add(s); }
        CarLibrary.Song start = id == null ? null : m.songs.get(id);
        if (queue.isEmpty() || (start != null && start.path.isEmpty())) { MediaServicePlugin.dispatchPlay(id, list, null, ids); return; } // only the web player can open it: open the app
        if (shuffleAll || MediaPlaybackService.shuffleOn()) Collections.shuffle(queue);
        if (start != null) { queue.remove(start); queue.add(0, start); }
        final JSArray items = new JSArray();
        try {
            for (CarLibrary.Song s : queue) {
                JSONObject o = new JSONObject();
                o.put("id", s.id); o.put("path", s.path); o.put("title", s.title); o.put("artist", s.artist); o.put("album", s.album); o.put("dur", s.dur);
                items.put(o);
            }
        } catch (Exception e) { return; }
        if (!MediaPlaybackService.ensureStarted(c, true)) { MediaServicePlugin.dispatchPlay(id, list, null, ids); return; }
        final Context app = c.getApplicationContext();
        NativePlayer.post(() -> NativePlayer.setQueue(app, items, 0, true, 0));
    }
}
