package com.norwinlabs.vibe;

import android.Manifest;
import android.os.Build;

import androidx.activity.result.ActivityResult;

import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;

/**
 * JS bridge for MediaPlaybackService:  MediaService.start / update / stop,
 * and an "action" event ({ action: play | pause | toggle | next | prev | seekTo, position }) for the notification,
 * lock screen and widget buttons.
 */
@CapacitorPlugin(
    name = "MediaService",
    permissions = {
        @Permission(alias = "notifications", strings = { Manifest.permission.POST_NOTIFICATIONS }),
        @Permission(alias = "bluetooth", strings = { "android.permission.BLUETOOTH_CONNECT" })
    }
)
public class MediaServicePlugin extends Plugin {
    private static MediaServicePlugin instance;

    @Override
    public void load() { instance = this; }

    @Override
    protected void handleOnDestroy() { if (instance == this) instance = null; }

    private static String pendingId, pendingList, pendingQuery;
    private static java.util.List<String> pendingIds;
    private static String pendingCar; private static long pendingCarAt; // pendingCar: what started it, "bt" (Bluetooth) or "aa" (Android Auto)

    /** A song (or a voice search) chosen in Android Auto; ids: the album / artist / favourites it was picked from. If the web UI is not running, remember it and open the app. */
    static void dispatchPlay(String id, String list, String query, java.util.List<String> ids) {
        MediaServicePlugin p = instance;
        if (p != null) {
            JSObject o = new JSObject();
            o.put("action", query != null ? "playSearch" : "playId");
            if (id != null) o.put("id", id);
            if (list != null) o.put("list", list);
            if (query != null) o.put("query", query);
            if (ids != null) o.put("ids", new org.json.JSONArray(ids));
            p.notifyListeners("action", o, true);
            return;
        }
        pendingId = id; pendingList = list; pendingQuery = query; pendingIds = ids;
        android.content.Context c = MediaPlaybackService.appContext();
        if (c != null) {
            try { c.startActivity(new android.content.Intent(c, MainActivity.class).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK | android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)); } catch (Exception ignored) { }
        }
    }

    /** The phone connected to the car. Tell the web UI to start the music, or wake the app (or nudge the user) if it is not running. */
    static void dispatchCar(android.content.Context c, String src) {
        MediaServicePlugin p = instance;
        if (p != null) {
            // The web UI starts the music, but with the app in the background Android 12+ may not let it start the music service: start it here
            // while we can, and if even that is refused, fall through to the notification so the user can start it with one tap.
            boolean svc = MediaPlaybackService.ensureStarted(c, false);
            JSObject o = new JSObject(); o.put("action", "carStart"); o.put("src", src);
            p.notifyListeners("action", o, true);
            if (svc) return;
            nudge(c);
            return;
        }
        // The app is not running: carry on with the last queue natively, without opening the app
        if (!NativePlayer.engaged() && MediaPlaybackService.startNative(c)) return;
        openApp(c, src);
    }

    /** Open the app so the web UI starts the music (it asks takePending for the reason), or ask with a notification. */
    static void openApp(android.content.Context c, String src) {
        pendingCar = src; pendingCarAt = System.currentTimeMillis();
        // Android only lets an app that is not on screen open itself if the user allowed "Display over other apps"; without it, ask with a notification
        android.content.Intent open = new android.content.Intent(c, MainActivity.class).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK | android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (android.provider.Settings.canDrawOverlays(c)) {
            try { c.startActivity(open); return; } catch (Exception ignored) { }
        }
        nudge(c);
    }

    /** "Connected to your car: tap to start your music" (Android did not let the app start by itself). */
    private static void nudge(android.content.Context c) {
        android.content.Intent open = new android.content.Intent(c, MainActivity.class).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK | android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP);
        try {
            android.app.NotificationManager nm = (android.app.NotificationManager) c.getSystemService(android.content.Context.NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(new android.app.NotificationChannel("car", "Car", android.app.NotificationManager.IMPORTANCE_HIGH));
            android.app.PendingIntent pi = android.app.PendingIntent.getActivity(c, 7, open, android.app.PendingIntent.FLAG_UPDATE_CURRENT | android.app.PendingIntent.FLAG_IMMUTABLE);
            android.app.Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new android.app.Notification.Builder(c, "car") : new android.app.Notification.Builder(c);
            b.setContentTitle("Connected to your car").setContentText("Tap to start your music").setSmallIcon(c.getApplicationInfo().icon).setContentIntent(pi).setAutoCancel(true);
            nm.notify(8, b.build()); // (not 7: that is the music notification)
        } catch (Exception ignored) { }
    }

    /** The web UI asks, once it has started, whether the car picked something while it was not running. */
    @PluginMethod
    public void takePending(PluginCall call) {
        JSObject o = new JSObject();
        if (pendingId != null) o.put("id", pendingId);
        if (pendingList != null) o.put("list", pendingList);
        if (pendingQuery != null) o.put("query", pendingQuery);
        if (pendingIds != null) o.put("ids", new org.json.JSONArray(pendingIds));
        if (pendingCar != null && System.currentTimeMillis() - pendingCarAt < 10 * 60 * 1000) o.put("car", pendingCar); // only if the car connected a moment ago
        pendingCar = null; pendingId = null; pendingList = null; pendingQuery = null; pendingIds = null;
        call.resolve(o);
    }

    /** The library / playlists for the Android Auto browse tree (empty for free users). */
    @PluginMethod
    public void setLibrary(PluginCall call) {
        AutoBrowserService.setSnapshot(getContext(), call.getData().toString());
        call.resolve();
    }

    /* ---- "start my music when I get in the car" settings (mirrored to SharedPreferences for CarReceiver) ---- */

    private android.content.SharedPreferences carPrefs() { return getContext().getSharedPreferences(CarReceiver.PREFS, android.content.Context.MODE_PRIVATE); }

    @PluginMethod
    public void carSet(PluginCall call) {
        java.util.HashSet<String> addrs = new java.util.HashSet<>();
        try { com.getcapacitor.JSArray a = call.getArray("addrs"); for (int i = 0; a != null && i < a.length(); i++) addrs.add(a.getString(i)); } catch (Exception ignored) { }
        carPrefs().edit().putBoolean("aa", !Boolean.FALSE.equals(call.getBoolean("aa", true))).putBoolean("on", Boolean.TRUE.equals(call.getBoolean("on", false))).putStringSet("addrs", addrs).apply();
        call.resolve();
    }

    @PluginMethod
    public void carStatus(PluginCall call) {
        JSObject o = new JSObject();
        o.put("overlay", android.provider.Settings.canDrawOverlays(getContext()));
        o.put("bluetooth", Build.VERSION.SDK_INT < 31 || getPermissionState("bluetooth") == PermissionState.GRANTED);
        call.resolve(o);
    }

    /** Paired Bluetooth devices, so the user can say which one is the car (asks for Bluetooth access the first time). */
    @PluginMethod
    public void carDevices(PluginCall call) {
        if (Build.VERSION.SDK_INT >= 31 && getPermissionState("bluetooth") != PermissionState.GRANTED) { requestPermissionForAlias("bluetooth", call, "afterBluetooth"); return; }
        listDevices(call);
    }

    @PermissionCallback
    private void afterBluetooth(PluginCall call) { listDevices(call); }

    private void listDevices(PluginCall call) {
        JSObject o = new JSObject(); com.getcapacitor.JSArray out = new com.getcapacitor.JSArray();
        try {
            android.bluetooth.BluetoothAdapter ad = android.bluetooth.BluetoothAdapter.getDefaultAdapter();
            if (ad != null) for (android.bluetooth.BluetoothDevice d : ad.getBondedDevices()) {
                JSObject x = new JSObject(); x.put("name", d.getName() == null ? d.getAddress() : d.getName()); x.put("addr", d.getAddress()); x.put("car", CarReceiver.looksLikeCar(d)); out.put(x);
            }
        } catch (SecurityException e) { o.put("denied", true); }
        o.put("devices", out); call.resolve(o);
    }

    /** Opens the system page where the user allows "Display over other apps", which is what lets the app open itself when the car connects. */
    @PluginMethod
    public void carOverlaySettings(PluginCall call) {
        try {
            android.content.Intent i = new android.content.Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:" + getContext().getPackageName()));
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK); getContext().startActivity(i);
        } catch (Exception ignored) { }
        call.resolve();
    }

    /** The current song's timed lyrics, for the line under the title on the Android Auto screen ({ id, times: [s], text: [line], shift }); no times clears them. */
    @PluginMethod
    public void setLyrics(PluginCall call) {
        try {
            com.getcapacitor.JSArray t = call.getArray("times"), x = call.getArray("text");
            if (t == null || x == null || t.length() == 0 || t.length() != x.length()) { MediaPlaybackService.setLyrics(null, null, null, 0); call.resolve(); return; }
            int n = Math.min(t.length(), 2000);
            double[] times = new double[n]; String[] text = new String[n];
            for (int i = 0; i < n; i++) { times[i] = t.getDouble(i); text[i] = x.optString(i, ""); }
            Double shift = call.getDouble("shift");
            MediaPlaybackService.setLyrics(call.getString("id", ""), times, text, shift == null ? 0 : shift);
        } catch (Exception e) { MediaPlaybackService.setLyrics(null, null, null, 0); }
        call.resolve();
    }

    /** Shuffle / repeat changed in the web UI (so the lock screen and Android Auto buttons show the right state). */
    @PluginMethod
    public void setModes(PluginCall call) {
        MediaPlaybackService.setModes(getContext(), Boolean.TRUE.equals(call.getBoolean("shuffle", false)), call.getString("repeat", "None"));
        call.resolve();
    }

    /** The web UI's sleep timer changed (set on the phone, or passed on from the car): when it ends (ms), 0 for none. */
    @PluginMethod
    public void setSleep(PluginCall call) {
        Long ends = call.getLong("ends", 0L);
        SleepTimer.setFromApp(ends == null ? 0 : ends);
        call.resolve();
    }

    static boolean alive() { return instance != null; }

    /** Native player -> web UI ({ type: track | state | needjs | error, ... }). */
    static void dispatchNative(JSObject o) {
        MediaServicePlugin p = instance;
        if (p != null) p.notifyListeners("native", o);
    }

    /* ---- the native player (NativePlayer): queue, transport, volume, equalizer + crossfade ---- */

    private void ensureRunning(boolean playing) { MediaPlaybackService.ensureStarted(getContext(), playing); }

    private static void applyFx(PluginCall call) {
        boolean pro = Boolean.TRUE.equals(call.getBoolean("pro", false)), eq = Boolean.TRUE.equals(call.getBoolean("eq", false));
        float[] g = new float[5];
        try { com.getcapacitor.JSArray a = call.getArray("gains"); for (int i = 0; i < 5 && a != null && i < a.length(); i++) g[i] = (float) a.getDouble(i); } catch (Exception ignored) { }
        Integer xf = call.getInt("xfade", 0);
        NativePlayer.setFx(pro, eq, g, xf == null ? 0 : xf, !Boolean.FALSE.equals(call.getBoolean("rg", true)), !Boolean.FALSE.equals(call.getBoolean("slow", true)), call.getString("filter", "none"), Boolean.TRUE.equals(call.getBoolean("rgAlbum", false)));
    }

    @PluginMethod
    public void setQueue(PluginCall call) {
        final com.getcapacitor.JSArray items = call.getArray("items");
        if (items == null) { call.reject("no items"); return; }
        final int index = call.getInt("index", 0) == null ? 0 : call.getInt("index", 0);
        final boolean autoplay = Boolean.TRUE.equals(call.getBoolean("autoplay", true));
        final long pos = call.getLong("position", 0L) == null ? 0 : call.getLong("position", 0L);
        final String repeat = call.getString("repeat", "None");
        final float vol = call.getFloat("volume", 1f) == null ? 1f : call.getFloat("volume", 1f);
        final boolean muted = Boolean.TRUE.equals(call.getBoolean("muted", false));
        final boolean keep = Boolean.TRUE.equals(call.getBoolean("keep", false));
        if (!keep) ensureRunning(autoplay);
        NativePlayer.post(() -> {
            if (keep) { NativePlayer.replaceQueue(items, index); call.resolve(); return; }
            applyFx(call);
            NativePlayer.setRepeat(repeat); NativePlayer.setVolume(vol, muted);
            NativePlayer.setQueue(getContext(), items, index, autoplay, pos);
            call.resolve();
        });
    }

    @PluginMethod
    public void playIndex(PluginCall call) {
        final int index = call.getInt("index", 0) == null ? 0 : call.getInt("index", 0);
        final boolean autoplay = Boolean.TRUE.equals(call.getBoolean("autoplay", true));
        final long pos = call.getLong("position", 0L) == null ? 0 : call.getLong("position", 0L);
        ensureRunning(autoplay);
        NativePlayer.post(() -> { applyFx(call); NativePlayer.playIndex(index, autoplay, pos); call.resolve(); });
    }

    @PluginMethod public void play(PluginCall call) { NativePlayer.post(() -> { NativePlayer.play(); call.resolve(); }); }
    @PluginMethod public void pause(PluginCall call) { NativePlayer.post(() -> { NativePlayer.pause(); call.resolve(); }); }
    @PluginMethod public void next(PluginCall call) { NativePlayer.post(() -> { NativePlayer.next(); call.resolve(); }); }
    @PluginMethod public void prev(PluginCall call) { NativePlayer.post(() -> { NativePlayer.prev(); call.resolve(); }); }
    @PluginMethod public void release(PluginCall call) { NativePlayer.post(() -> { NativePlayer.release(); call.resolve(); }); }

    @PluginMethod
    public void seek(PluginCall call) {
        final long ms = call.getLong("ms", 0L) == null ? 0 : call.getLong("ms", 0L);
        NativePlayer.post(() -> { NativePlayer.seek(ms); call.resolve(); });
    }

    @PluginMethod
    public void setRepeat(PluginCall call) {
        final String r = call.getString("mode", "None");
        NativePlayer.post(() -> { NativePlayer.setRepeat(r); call.resolve(); });
    }

    @PluginMethod
    public void setVolume(PluginCall call) {
        final float v = call.getFloat("volume", 1f) == null ? 1f : call.getFloat("volume", 1f);
        final boolean m = Boolean.TRUE.equals(call.getBoolean("muted", false));
        NativePlayer.post(() -> { NativePlayer.setVolume(v, m); call.resolve(); });
    }

    @PluginMethod
    public void setLoop(PluginCall call) {
        final long a = call.getLong("a", 0L) == null ? 0 : call.getLong("a", 0L), b = call.getLong("b", 0L) == null ? 0 : call.getLong("b", 0L);
        NativePlayer.post(() -> { NativePlayer.setLoop(a, b); call.resolve(); });
    }

    @PluginMethod
    public void setFx(PluginCall call) { NativePlayer.post(() -> { applyFx(call); call.resolve(); }); }

    @PluginMethod
    public void getState(PluginCall call) { NativePlayer.post(() -> NativePlayer.state(call)); }

    /* ---- copies of songs added with "Add files": written next to the app so the native player can open them ---- */

    private java.io.File musicDir() {
        java.io.File d = new java.io.File(getContext().getFilesDir(), "music");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    @PluginMethod
    public void storeFile(PluginCall call) {
        String id = call.getString("id", ""), data = call.getString("data", "");
        if (id == null || id.isEmpty()) { call.reject("no id"); return; }
        java.io.File f = new java.io.File(musicDir(), id.replaceAll("[^A-Za-z0-9._-]", "_"));
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(f, Boolean.TRUE.equals(call.getBoolean("append", false)))) {
            out.write(android.util.Base64.decode(data == null ? "" : data, android.util.Base64.DEFAULT));
        } catch (Exception e) { call.reject("Could not save the song: " + e.getMessage()); return; }
        JSObject o = new JSObject(); o.put("path", f.getAbsolutePath()); call.resolve(o);
    }

    @PluginMethod
    public void deleteFile(PluginCall call) {
        String path = call.getString("path", "");
        try {
            java.io.File f = new java.io.File(path == null ? "" : path).getCanonicalFile();
            if (f.getParentFile() != null && f.getParentFile().equals(musicDir().getCanonicalFile())) f.delete(); // only our own copies
        } catch (Exception ignored) { }
        call.resolve();
    }

    /* ---- backup files (Settings > About > Back up / Restore from backup): Android's own "save to" and "open" screens, so the
       user picks the place (Downloads, Google Drive...). Only text goes in and out; the web page checks it (src/backup.js). ---- */

    @PluginMethod
    public void saveDocument(PluginCall call) {
        String name = call.getString("name", "norwinvibe-backup.json");
        android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(android.content.Intent.CATEGORY_OPENABLE)
            .setType("application/json")
            .putExtra(android.content.Intent.EXTRA_TITLE, (name == null ? "norwinvibe-backup.json" : name).replaceAll("[^A-Za-z0-9._ -]", "_"));
        startActivityForResult(call, i, "saveDocumentDone");
    }

    @ActivityCallback
    private void saveDocumentDone(PluginCall call, ActivityResult result) {
        if (call == null) return; // the app was closed while the screen was open
        try {
            android.net.Uri uri = result.getResultCode() == android.app.Activity.RESULT_OK && result.getData() != null ? result.getData().getData() : null;
            JSObject o = new JSObject();
            if (uri == null) { o.put("saved", false); call.resolve(o); return; } // canceled
            String content = call.getString("content", "");
            try (java.io.OutputStream out = openForWrite(uri)) {
                if (out == null) throw new java.io.IOException("no stream");
                out.write((content == null ? "" : content).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            o.put("saved", true); call.resolve(o);
        } catch (Exception e) {
            call.reject("Could not save the backup");
        } finally {
            getBridge().releaseCall(call); // drop the saved call (it holds the whole file)
        }
    }

    private java.io.OutputStream openForWrite(android.net.Uri uri) throws java.io.FileNotFoundException {
        android.content.ContentResolver cr = getContext().getContentResolver();
        try { return cr.openOutputStream(uri, "wt"); } // "wt": replace the file if one of that name was picked
        catch (Exception e) { return cr.openOutputStream(uri, "w"); } // some storage apps do not offer "wt"
    }

    @PluginMethod
    public void openDocument(PluginCall call) {
        android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(android.content.Intent.CATEGORY_OPENABLE)
            .setType("*/*")
            .putExtra(android.content.Intent.EXTRA_MIME_TYPES, new String[] { "application/json", "text/plain", "application/octet-stream" }); // a .json from email or a chat app is often "octet-stream"
        startActivityForResult(call, i, "openDocumentDone");
    }

    @ActivityCallback
    private void openDocumentDone(PluginCall call, ActivityResult result) {
        if (call == null) return;
        try {
            android.net.Uri uri = result.getResultCode() == android.app.Activity.RESULT_OK && result.getData() != null ? result.getData().getData() : null;
            JSObject o = new JSObject();
            if (uri == null) { o.put("canceled", true); call.resolve(o); return; }
            int max = Math.max(1, Math.min(16000000, call.getInt("maxBytes", 8000000)));
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
            try (java.io.InputStream in = getContext().getContentResolver().openInputStream(uri)) {
                if (in == null) throw new java.io.IOException("no stream");
                byte[] b = new byte[65536]; int n;
                while ((n = in.read(b)) != -1) {
                    buf.write(b, 0, n);
                    if (buf.size() > max) { call.reject("That file is too big"); return; } // never read a huge file into memory
                }
            }
            o.put("text", new String(buf.toByteArray(), java.nio.charset.StandardCharsets.UTF_8)); call.resolve(o);
        } catch (Exception e) {
            call.reject("Could not open that file");
        } finally {
            getBridge().releaseCall(call);
        }
    }

    /** Called from the service / receiver; delivered to the web UI if it is alive. */
    static void dispatch(String action, long positionMs) {
        MediaServicePlugin p = instance;
        if (p == null) return;
        JSObject o = new JSObject();
        o.put("action", action);
        o.put("position", positionMs);
        p.notifyListeners("action", o, true);
    }

    private static MediaPlaybackService.Params read(PluginCall call) {
        MediaPlaybackService.Params p = new MediaPlaybackService.Params();
        p.title = call.getString("title", "NorwinVibe");
        p.text = call.getString("text", "");
        p.album = call.getString("album", "");
        p.art = call.getString("art", "");
        p.playing = Boolean.TRUE.equals(call.getBoolean("playing", true));
        p.pro = Boolean.TRUE.equals(call.getBoolean("pro", false));
        p.shuffle = Boolean.TRUE.equals(call.getBoolean("shuffle", false));
        p.repeat = call.getString("repeat", "None");
        p.modes = call.hasOption("shuffle") || call.hasOption("repeat");
        Long pos = call.getLong("position", 0L);
        Long dur = call.getLong("duration", 0L);
        p.position = pos == null ? 0 : pos;
        p.duration = dur == null ? 0 : dur;
        return p;
    }

    @PluginMethod
    public void start(PluginCall call) {
        // Android 13+ asks before showing notifications. The service runs either way, so carry on whatever the answer.
        if (Build.VERSION.SDK_INT >= 33 && getPermissionState("notifications") != PermissionState.GRANTED) {
            requestPermissionForAlias("notifications", call, "afterPermission");
            return;
        }
        begin(call);
    }

    @PermissionCallback
    private void afterPermission(PluginCall call) {
        begin(call);
    }

    private void begin(PluginCall call) {
        MediaPlaybackService.Params p = read(call);
        // already up (e.g. started for the car) or starting: just show the song
        if (MediaPlaybackService.isRunning() || MediaPlaybackService.starting() || MediaPlaybackService.start(getContext(), p)) {
            if (MediaPlaybackService.isRunning()) MediaPlaybackService.update(getContext(), p);
            call.resolve();
            return;
        }
        call.reject("Android did not let the music service start from the background");
    }

    @PluginMethod
    public void update(PluginCall call) {
        MediaPlaybackService.update(getContext(), read(call));
        call.resolve();
    }

    @PluginMethod
    public void stop(PluginCall call) {
        if (NativePlayer.isPlaying()) { call.resolve(); return; } // a stale "paused for half an hour" timer in the web UI must never stop music that is playing
        getContext().stopService(new android.content.Intent(getContext(), MediaPlaybackService.class));
        call.resolve();
    }
}
