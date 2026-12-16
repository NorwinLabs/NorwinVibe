package com.norwinlabs.vibe;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.IntentFilter;
import android.media.AudioManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.Icon;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Base64;

/**
 * Foreground service (type: mediaPlayback) that keeps the app process, and the music (the native player, or the web
 * player for songs it cannot play), alive while the screen is off, the app is in the background or it was swiped away.
 *
 * Everyone gets the "now playing" notification. With Pro it is a real media notification (artwork, previous /
 * play-pause / next, a seek bar on the lock screen) backed by a MediaSession, and the home-screen widget is enabled.
 * Button presses are sent back to the web UI through {@link MediaServicePlugin#dispatch}.
 */
public class MediaPlaybackService extends Service {
    private static Context appCtx;
    static final String PREFS = "vibe_media";
    static final String ACTION_PREV = "com.norwinlabs.vibe.PREV";
    static final String ACTION_TOGGLE = "com.norwinlabs.vibe.TOGGLE";
    static final String ACTION_NEXT = "com.norwinlabs.vibe.NEXT";
    static final String ACTION_SHUFFLE = "com.norwinlabs.vibe.SHUFFLE";
    static final String ACTION_REPEAT = "com.norwinlabs.vibe.REPEAT";

    private static final String CHANNEL_ID = "playback";
    private static final int NOTIFICATION_ID = 7;
    private static volatile boolean running = false;
    private static MediaSession session;
    private static Bitmap lastArt;
    private static String lastSong = "";
    private static PowerManager.WakeLock wakeLock;

    /** Keeps the CPU awake so audio does not stutter with the screen off, but only while something is actually playing. */
    private static synchronized void setWake(Context ctx, boolean on) {
        if (on) {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NorwinVibe:playback");
                wakeLock.setReferenceCounted(false);
            }
            if (!wakeLock.isHeld()) wakeLock.acquire(6 * 60 * 60 * 1000L);
        } else if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
    }

    /** What the web UI tells us about the current song. */
    static final class Params {
        String title = "NorwinVibe", text = "", album = "", art = "";
        boolean playing = false, pro = false, shuffle = false, modes = false; // modes: this update carries the shuffle / repeat state (the native player's own updates do not)
        String repeat = "None"; // None, List or Track
        long position = 0, duration = 0;
    }

    private static void ensureChannel(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Playback", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("Shows what is playing and keeps music going in the background");
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    private static PendingIntent action(Context ctx, String action, int code) {
        Intent i = new Intent(ctx, MediaActionReceiver.class).setAction(action).setPackage(ctx.getPackageName());
        return PendingIntent.getBroadcast(ctx, code, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private static Notification.Action act(Context ctx, int icon, String title, String action, int code) {
        return new Notification.Action.Builder(Icon.createWithResource(ctx, icon), title, action(ctx, action, code)).build();
    }

    static Context appContext() { return appCtx; }
    static boolean isRunning() { return running; }
    static boolean shuffleOn() { return gShuffle; }

    private static volatile long askedAt = 0;
    /**
     * Starts the service if it is not running. Android 12+ only lets an app start it from the background at certain moments
     * (a play press from the car, a headset or the notification; "Display over other apps" allowed); at other times this
     * returns false instead of failing, so the caller can fall back (open the app, or ask with a notification).
     */
    static boolean ensureStarted(Context c, boolean playing) {
        if (running || System.currentTimeMillis() - askedAt < 4000) return true; // already up, or just asked for
        Params p = new Params();
        Params last = lastP;
        if (last != null) { p.title = last.title; p.text = last.text; p.album = last.album; p.pro = last.pro; p.duration = last.duration; }
        p.playing = playing;
        return start(c, p);
    }

    /** Starts (or restarts with this song) the service. False when Android refuses (ForegroundServiceStartNotAllowedException: the app is in the background). */
    static boolean start(Context c, Params p) {
        try {
            androidx.core.content.ContextCompat.startForegroundService(c, startIntent(c, p));
            askedAt = System.currentTimeMillis();
            return true;
        } catch (Exception e) { return false; }
    }
    static boolean starting() { return System.currentTimeMillis() - askedAt < 4000; }

    /** Start the music with the web UI not running: the native player carries on with the last queue. False if that could not happen. */
    static boolean startNative(Context c) {
        Context app = c.getApplicationContext();
        if (!NativePlayer.engaged() && !NativePlayer.hasSaved(app)) return false; // nothing played yet: the app has to start it
        if (!ensureStarted(app, true)) return false;
        NativePlayer.post(() -> { if (!NativePlayer.resume(app)) MediaServicePlugin.openApp(app, "aa"); }); // the saved songs are all gone: open the app instead
        return true;
    }

    /** Buttons (notification, lock screen, headset, widget, focus changes): the native player handles them when it is playing, otherwise the web UI does. */
    static void command(String a, long pos) {
        if (NativePlayer.engaged()) NativePlayer.post(() -> {
            switch (a) {
                case "play": NativePlayer.play(); break;
                case "pause": NativePlayer.pause(); break;
                case "toggle": if (NativePlayer.isPlaying()) NativePlayer.pause(); else NativePlayer.play(); break;
                case "next": NativePlayer.next(); break;
                case "prev": NativePlayer.prev(); break;
                case "seekTo": NativePlayer.seek(pos); break;
                case "duck": NativePlayer.setDucked(true); break;
                case "unduck": NativePlayer.setDucked(false); break;
                default: break;
            }
        });
        else MediaServicePlugin.dispatch(a, pos);
    }

    /**
     * Shuffle / repeat pressed (lock screen, notification, the Android Auto player or its Home menu). The web UI owns the play order when
     * it is running and answers with setModes; with the app closed (the car started the music natively) the native player does it here.
     */
    static void toggleMode(String which) {
        if (MediaServicePlugin.alive()) { MediaServicePlugin.dispatch(which, 0); return; }
        Context c = appCtx;
        if ("shuffle".equals(which)) {
            final boolean on = !gShuffle;
            NativePlayer.post(() -> NativePlayer.setShuffle(on));
            setModes(c, on, gRepeat);
        } else if ("repeat".equals(which)) {
            final String next = "None".equals(gRepeat) ? "List" : "List".equals(gRepeat) ? "Track" : "None"; // off > all > one > off
            NativePlayer.post(() -> NativePlayer.setRepeat(next));
            setModes(c, gShuffle, next);
        }
    }
    static String repeatMode() { return gRepeat; }
    /** The cover of the song playing (null if it has none): the fullscreen car player shows it. */
    static Bitmap art() { return lastArt; }
    /** The session's token, creating the session if needed, for the fullscreen car player's controls. */
    static MediaSession.Token token(Context ctx) { return ensureSession(ctx).getSessionToken(); }

    /** The native player found the cover in the file's tags. */
    static void setArt(Context ctx, Bitmap bmp, Params p) {
        lastArt = bmp;
        update(ctx, p);
    }

    private static MediaPlaybackService inst;
    private static volatile boolean lastPlaying = false;
    private static volatile long lastPlayAt = 0;
    /** Remembers whether we are playing and when we last were; a pause the user chose cancels any pending "resume after the interruption". */
    private static void noteState(boolean playing) {
        if (playing || lastPlaying) lastPlayAt = System.currentTimeMillis(); // (also the moment it stops: "paused for a while" counts from the pause)
        lastPlaying = playing;
        MediaPlaybackService i = inst;
        if (i != null && playing) i.pausedByFocus = false; // (only playing again cancels the resume: the notification keeps reporting "paused" all through a call, which must not)
        if (i != null && playing) i.takeFocus(); // (playing again after the speaker was given back: ask for it again)
        if (i != null && playing) i.handler.removeCallbacks(i.lossWatch); // (played again: a later pause must not be undone by the loss watch)
        // Paused by the user (not by a call or other media): give the speaker back, so other apps can start or resume their own sound
        if (i != null && !playing) i.handler.postDelayed(() -> { if (!lastPlaying && !i.pausedByFocus) i.dropFocus(); }, 1500);
    }
    /** The native player is about to make sound: take audio focus (and watch for headphones being unplugged). */
    static void focus() { if (inst != null) inst.takeFocus(); }

    /** One MediaSession shared by the notification, lock screen, headsets and Android Auto. */
    static synchronized MediaSession ensureSession(Context ctx) {
        appCtx = ctx.getApplicationContext();
        if (session == null) {
            session = new MediaSession(appCtx, "NorwinVibe");
            session.setCallback(new MediaSession.Callback() {
                @Override public void onPlay() {
                    // A play press (car, headset, lock screen) is one of the moments Android lets the service start from the background: start it now, so
                    // the web UI (which may only be able to ask a moment later) does not fail to.
                    if (NativePlayer.engaged()) { command("play", 0); return; }
                    if (MediaServicePlugin.alive()) { ensureStarted(appCtx, false); command("play", 0); return; }
                    if (!startNative(appCtx)) MediaServicePlugin.openApp(appCtx, "aa"); // the app is not running: carry on natively, or open it
                }
                @Override public void onPause() { command("pause", 0); }
                @Override public void onCustomAction(String action, android.os.Bundle extras) { if ("shuffle".equals(action) || "repeat".equals(action)) toggleMode(action); } // lock screen / Android Auto buttons
                @Override public void onSkipToNext() { command("next", 0); }
                @Override public void onSkipToPrevious() { command("prev", 0); }
                @Override public void onSeekTo(long pos) { command("seekTo", pos); }
                @Override public void onPlayFromMediaId(String mediaId, android.os.Bundle extras) {
                    if (AutoBrowserService.isModeItem(mediaId)) { AutoBrowserService.handlePlay(mediaId); return; } // Shuffle / Repeat on the car's Home menu: no need to start anything
                    ensureStarted(appCtx, false); AutoBrowserService.handlePlay(mediaId);
                }
                @Override public void onPlayFromSearch(String query, android.os.Bundle extras) { ensureStarted(appCtx, false); MediaServicePlugin.dispatchPlay(null, null, query == null ? "" : query, null); }
            });
            session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
            loadModes(appCtx);
            // Start in a paused, ready-to-play state (so Android Auto shows a player it can tap and press play on even before anything has played,
            // with its shuffle and repeat buttons), and let the car's "open on the phone" go to the app
            session.setPlaybackState(state(false, 0, gShuffle, gRepeat));
            session.setSessionActivity(PendingIntent.getActivity(appCtx, 1, new Intent(appCtx, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
            session.setActive(true);
        }
        return session;
    }

    /** Pro: keeps the session's song and play state up to date. */
    /* ---- lyrics on the car screen: the web UI sends the song's timed lyrics once; the native player's clock picks the line ---- */
    private static volatile double[] lyrTimes; private static volatile String[] lyrText; private static volatile String lyrSong = "";
    private static volatile String lyricLine = null; private static int lyrIdx = -2;
    private static volatile double lyrShift = 0;
    /** lines: null to clear. songId: the song they belong to (they are dropped when another song starts). shift: seconds to add (timing nudges). */
    static void setLyrics(String songId, double[] times, String[] text, double shift) {
        lyrSong = songId == null ? "" : songId; lyrTimes = times; lyrText = text; lyrShift = shift; lyrIdx = -2;
        if (times == null && lyricLine != null) { lyricLine = null; refreshMeta(); }
    }
    /** Called by the native player a few times a second while it plays. */
    static void lyricTick(String songId, long posMs) {
        double[] t = lyrTimes; String[] x = lyrText;
        if (t == null || x == null || !AutoBrowserService.alive) return; // only while the car is connected
        if (!lyrSong.equals(songId)) { setLyrics(null, null, null, 0); return; } // a new song: its own lyrics will follow
        int i = CarLibrary.lineAt(t, posMs / 1000.0 + lyrShift);
        if (i == lyrIdx) return;
        lyrIdx = i;
        String line = i >= 0 && i < x.length ? x[i].trim() : null;
        lyricLine = line == null || line.isEmpty() ? null : line;
        refreshMeta();
    }
    /** The car disconnected: put the artist back. */
    static void carGone() { if (lyricLine != null) { lyricLine = null; lyrIdx = -2; refreshMeta(); } }
    private static void refreshMeta() {
        Params p = lastP; Context c = appCtx;
        if (p == null || c == null || session == null) return;
        try { session.setMetadata(meta(p).build()); } catch (Exception ignored) { }
    }
    private static MediaMetadata.Builder meta(Params p) {
        MediaMetadata.Builder md = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, p.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, p.text)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, p.album)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, p.duration);
        String l = lyricLine;
        if (l != null) { // the car shows the subtitle under the title: the lyric line, with the artist still in the artist slot
            md.putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, p.title).putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, "\u266A " + l)
              .putString(MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION, p.text);
        }
        if (lastArt != null) md.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, lastArt);
        return md;
    }

    private static void updateSession(Context ctx, Params p) {
        ensureSession(ctx);
        session.setMetadata(meta(p).build());
        session.setPlaybackState(state(p.playing, p.position, p.shuffle, p.repeat));
    }

    /** The play state the lock screen and Android Auto show, always with the shuffle and repeat buttons (the car puts them beside the controls). */
    private static PlaybackState state(boolean playing, long pos, boolean shuffle, String repeat) {
        long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
                | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS | PlaybackState.ACTION_SEEK_TO
                | PlaybackState.ACTION_PLAY_FROM_MEDIA_ID | PlaybackState.ACTION_PLAY_FROM_SEARCH;
        return new PlaybackState.Builder()
                .setActions(actions)
                .addCustomAction(new PlaybackState.CustomAction.Builder("shuffle", shuffle ? "Shuffle on" : "Shuffle off", shuffle ? R.drawable.ic_shuffle_on : R.drawable.ic_shuffle).build())
                .addCustomAction(new PlaybackState.CustomAction.Builder("repeat", repeatLabel(repeat), repeatIcon(repeat)).build())
                .setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED, pos, playing ? 1f : 0f)
                .build();
    }
    static String repeatLabel(String mode) { return "Track".equals(mode) ? "Repeat one" : "List".equals(mode) ? "Repeat all" : "Repeat off"; }

    /* shuffle / repeat are remembered, so the car's buttons are right after the phone restarts the app (the web UI starts with shuffle on) */
    private static boolean modesLoaded = false;
    private static void loadModes(Context c) {
        if (modesLoaded || c == null) return;
        modesLoaded = true;
        SharedPreferences sp = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        gShuffle = sp.getBoolean("shuffle", true); gRepeat = sp.getString("repeat", "None");
    }
    private static void saveModes(Context c) {
        if (c == null) return;
        modesLoaded = true;
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("shuffle", gShuffle).putString("repeat", gRepeat).apply();
    }

    private static int repeatIcon(String mode) { return "Track".equals(mode) ? R.drawable.ic_repeat_one_on : "List".equals(mode) ? R.drawable.ic_repeat_on : R.drawable.ic_repeat; }

    private static void releaseSession() {
        if (AutoBrowserService.alive) return; // Android Auto is still using it
        if (session != null) { try { session.setActive(false); session.release(); } catch (Exception ignored) { } session = null; }
    }

    private static Notification build(Context ctx, Params p) {
        Intent open = new Intent(ctx, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(ctx, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ? new Notification.Builder(ctx, CHANNEL_ID) : new Notification.Builder(ctx);
        b.setContentTitle(p.title)
                .setContentText(p.text)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentIntent(pi)
                .setOngoing(p.playing)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .setVisibility(Notification.VISIBILITY_PUBLIC);
        // Bluetooth / headset buttons, the notification shade and the lock screen: for everyone
        updateSession(ctx, p);
        if (lastArt != null) b.setLargeIcon(lastArt);
        // shuffle, previous, play / pause, next, repeat: the middle three show in the small lock-screen / notification view
        b.addAction(act(ctx, p.shuffle ? R.drawable.ic_shuffle_on : R.drawable.ic_shuffle, p.shuffle ? "Shuffle on" : "Shuffle off", ACTION_SHUFFLE, 4));
        b.addAction(act(ctx, android.R.drawable.ic_media_previous, "Previous", ACTION_PREV, 1));
        b.addAction(act(ctx, p.playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play, p.playing ? "Pause" : "Play", ACTION_TOGGLE, 2));
        b.addAction(act(ctx, android.R.drawable.ic_media_next, "Next", ACTION_NEXT, 3));
        b.addAction(act(ctx, repeatIcon(p.repeat), repeatLabel(p.repeat), ACTION_REPEAT, 5));
        b.setStyle(new Notification.MediaStyle().setMediaSession(session.getSessionToken()).setShowActionsInCompactView(1, 2, 3));
        return b.build();
    }

    /** Stores the song for the widget and applies any new artwork. Returns the notification to show. */
    private static Notification apply(Context ctx, Params p) {
        String song = p.title + "\n" + p.text + "\n" + p.album;
        boolean newSong = !song.equals(lastSong);
        lastSong = song;
        if (newSong && (p.art == null || p.art.isEmpty())) lastArt = null; // a song without a cover must not keep the previous song's
        if (p.art != null && !p.art.isEmpty()) {
            try { byte[] raw = Base64.decode(p.art, Base64.DEFAULT); lastArt = BitmapFactory.decodeByteArray(raw, 0, raw.length); } catch (Exception ignored) { }
        }
        SharedPreferences.Editor e = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit();
        e.putString("title", p.title).putString("artist", p.text).putBoolean("playing", p.playing).putBoolean("pro", p.pro).apply();
        NowPlayingWidget.refreshAll(ctx);
        return build(ctx, p);
    }

    /** Refreshes the notification, session and widget (track change, play / pause, seek) without restarting the service. */
    private static volatile boolean gShuffle = false;
    private static volatile String gRepeat = "None";
    private static volatile Params lastP;
    /** The web UI changed shuffle / repeat: remember it and redraw the notification, lock screen and Android Auto buttons. */
    static void setModes(Context ctx, boolean shuffle, String repeat) {
        boolean changed = gShuffle != shuffle || !gRepeat.equals(repeat == null ? "None" : repeat);
        gShuffle = shuffle; gRepeat = repeat == null ? "None" : repeat;
        saveModes(ctx);
        if (changed) { AutoBrowserService.modesChanged(); CarPlayerService.refresh(); } // the Home menu's Shuffle / Repeat labels, the fullscreen car player
        Params p = lastP;
        if (p == null || ctx == null) { // nothing played yet: still show the new state on the car's buttons
            if (session != null) try { session.setPlaybackState(state(lastPlaying, 0, gShuffle, gRepeat)); } catch (Exception ignored) { }
            return;
        }
        p.playing = lastPlaying; p.shuffle = gShuffle; p.repeat = gRepeat; // a redraw only: it must not touch the play-state bookkeeping
        Notification n = apply(ctx, p);
        if (running) ((NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE)).notify(NOTIFICATION_ID, n);
    }

    static void update(Context ctx, Params p) {
        if (p.modes) { // the web UI's own state wins
            boolean changed = gShuffle != p.shuffle || !gRepeat.equals(p.repeat);
            gShuffle = p.shuffle; gRepeat = p.repeat; modesLoaded = true;
            if (changed) { saveModes(ctx); AutoBrowserService.modesChanged(); CarPlayerService.refresh(); }
        } else { loadModes(ctx); p.shuffle = gShuffle; p.repeat = gRepeat; }
        lastP = p;
        noteState(p.playing);
        Notification n = apply(ctx, p);
        if (running) setWake(ctx, p.playing);
        if (running) ((NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE)).notify(NOTIFICATION_ID, n);
    }

    static Intent startIntent(Context ctx, Params p) {
        return new Intent(ctx, MediaPlaybackService.class)
                .putExtra("title", p.title).putExtra("text", p.text).putExtra("album", p.album).putExtra("art", p.art)
                .putExtra("playing", p.playing).putExtra("pro", p.pro).putExtra("position", p.position).putExtra("duration", p.duration);
    }

    /* Headphones unplugged / Bluetooth dropped: pause instead of blasting the speaker.
       Calls and other apps: pause (or lower the volume) while they speak, then carry on. */
    private boolean pausedByFocus = false, ducked = false, focusHeld = false;
    private long focusPauseAt = 0;
    private boolean focusPauseCall = false;
    private final android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());
    /* While paused by something else, watch for a phone call (the audio mode becomes ring / call / communication). Calls resume the music
       when they end however long they were; an alarm or other media does not. (No phone permission needed: it only reads the audio mode.) */
    private boolean watching = false, sawCall = false;
    private long watchSince = 0;
    private int calm = 0;
    private boolean inCall() {
        AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return false;
        int md = am.getMode();
        return md == AudioManager.MODE_IN_CALL || md == AudioManager.MODE_IN_COMMUNICATION || md == AudioManager.MODE_RINGTONE;
    }
    /** The music just stopped because another app took the speaker. If that turns out to be a phone call, start again when the call is over,
        even when the phone never hands the focus back (some take it "for good"). */
    private void startWatch(boolean callNow) {
        watching = true; watchSince = System.currentTimeMillis(); sawCall = callNow; calm = 0;
        handler.removeCallbacks(callWatch); handler.postDelayed(callWatch, 300);
    }
    private final Runnable callWatch = new Runnable() {
        @Override public void run() {
            if (!watching) return;
            if (lastPlaying) { watching = false; return; } // playing again (the user, or the focus came back): nothing to do
            boolean call = inCall();
            if (call) { sawCall = true; focusPauseCall = true; calm = 0; }
            else if (sawCall && ++calm >= 2) { // the call ended and the audio mode has been back to normal for a moment
                watching = false; pausedByFocus = false; takeFocus(); command("play", 0); return;
            }
            long waited = System.currentTimeMillis() - watchSince;
            if ((!sawCall && !pausedByFocus && waited > 4000) || waited > 4 * 3600 * 1000L) { watching = false; return; } // not a call: nothing to wait for
            handler.postDelayed(this, 700);
        }
    };
    /* Android Auto connecting: it binds to AutoBrowserService (which stamps "aaSeen") and often takes the audio route and focus for a moment */
    private boolean aaRecent() { return System.currentTimeMillis() - getSharedPreferences("vibe_car", Context.MODE_PRIVATE).getLong("aaSeen", 0) < 20000; }
    /** Is the sound going somewhere other than the phone's own speaker (a Bluetooth speaker or car, a USB device, wired headphones)? */
    private boolean externalOutput() {
        AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return false;
        try {
            for (android.media.AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                switch (d.getType()) {
                    case android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP: case android.media.AudioDeviceInfo.TYPE_USB_DEVICE: case android.media.AudioDeviceInfo.TYPE_USB_HEADSET:
                    case android.media.AudioDeviceInfo.TYPE_USB_ACCESSORY: case android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES: case android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET: return true;
                    default: if (Build.VERSION.SDK_INT >= 24 && d.getType() == android.media.AudioDeviceInfo.TYPE_BUS) return true; if (Build.VERSION.SDK_INT >= 31 && d.getType() == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET) return true;
                }
            }
        } catch (Exception ignored) { }
        return false;
    }
    private final BroadcastReceiver noisy = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (!AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(i.getAction())) return;
            final boolean was = lastPlaying;
            command("pause", 0); // the speaker or headphones that were playing went away: never blast the phone's own speaker
            // ... but moving from one output to another (Bluetooth speaker -> the car, Android Auto taking over) is not "unplugged": carry on there
            if (was) handler.postDelayed(() -> { if (!lastPlaying && !pausedByFocus && (AutoBrowserService.alive || externalOutput())) command("play", 0); }, 1500);
        }
    };
    private final AudioManager.OnAudioFocusChangeListener focusListener = (change) -> {
        switch (change) {
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT: {
                if (!lastPlaying) break; // not playing: there is nothing to pause, and nothing to resume afterwards
                AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
                focusPauseCall = am != null && am.getMode() != AudioManager.MODE_NORMAL; // a phone call: worth resuming after, however long it was
                pausedByFocus = true; focusPauseAt = System.currentTimeMillis(); command("pause", 0);
                startWatch(focusPauseCall); break;
            }
            case AudioManager.AUDIOFOCUS_LOSS:
                { final boolean was = lastPlaying; pausedByFocus = false; focusHeld = false; command("pause", 0);
                  if (was) startWatch(inCall()); // (a call that takes the focus for good: carry on when it ends)
                  if (was && aaRecent()) handler.postDelayed(() -> { if (!lastPlaying) { takeFocus(); command("play", 0); } }, 2500); // Android Auto grabbed the speaker as it connected: take it back and carry on
                  else if (was) startLossWatch();
                  break; } // another app took the speaker "for good": if it really plays something (its own music or video), stay paused
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                ducked = true; command("duck", 0); break;
            case AudioManager.AUDIOFOCUS_GAIN:
                // Resume after a short blip (a notification, a navigation prompt) or a call. An alarm or a long interruption: stay paused.
                if (pausedByFocus) { pausedByFocus = false; watching = false; if (focusPauseCall || System.currentTimeMillis() - focusPauseAt < 20000) command("play", 0); }
                if (ducked) { ducked = false; command("unduck", 0); }
                break;
            default: break;
        }
    };

    /* Many apps and system sounds ask for the speaker "for good" when they only need it for a moment (a voice note, an alert, the
       assistant, the car's own sounds). Android then tells us to stop and never gives it back, so the music just stopped for no visible
       reason. After such a loss, watch for a few seconds: if nothing else is actually playing or listening, carry on. If another app really
       plays (music, a video), stay paused. */
    private long lossAt = 0;
    private int lossQuiet = 0;
    private void startLossWatch() { lossAt = System.currentTimeMillis(); lossQuiet = 0; handler.removeCallbacks(lossWatch); handler.postDelayed(lossWatch, 1000); }
    private boolean othersBusy() {
        AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return true;
        if (am.isMusicActive() || inCall()) return true;
        try { if (Build.VERSION.SDK_INT >= 24 && !am.getActiveRecordingConfigurations().isEmpty()) return true; } catch (Exception ignored) { } // the assistant (or a voice message) is listening
        return false;
    }
    private final Runnable lossWatch = new Runnable() {
        @Override public void run() {
            if (lastPlaying || focusHeld || !running) return; // playing again already (the user, or something else brought it back)
            if (inCall()) return;                               // a call: the call watch resumes after it
            if (othersBusy()) lossQuiet = 0; else lossQuiet++;
            if (lossQuiet >= 3) { takeFocus(); if (focusHeld) command("play", 0); return; } // quiet for 3 seconds: nothing really took over
            if (System.currentTimeMillis() - lossAt < 15000) handler.postDelayed(this, 1000);
        }
    };

    @SuppressWarnings("deprecation")
    private void takeFocus() {
        if (focusHeld) return;
        AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        if (am != null) {
            int r = am.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
            focusHeld = r == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
            if (r == AudioManager.AUDIOFOCUS_REQUEST_FAILED) command("pause", 0); // an alarm or a call has the speaker: do not play over (or silently under) it
        }
        try { registerReceiver(noisy, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)); } catch (Exception ignored) { }
    }

    @SuppressWarnings("deprecation")
    private void dropFocus() {
        AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        if (am != null && focusHeld) am.abandonAudioFocus(focusListener);
        focusHeld = false;
        try { unregisterReceiver(noisy); } catch (Exception ignored) { }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Params p = new Params();
        if (intent != null) {
            if (intent.getStringExtra("title") != null) p.title = intent.getStringExtra("title");
            if (intent.getStringExtra("text") != null) p.text = intent.getStringExtra("text");
            if (intent.getStringExtra("album") != null) p.album = intent.getStringExtra("album");
            if (intent.getStringExtra("art") != null) p.art = intent.getStringExtra("art");
            p.playing = intent.getBooleanExtra("playing", true);
            p.pro = intent.getBooleanExtra("pro", false);
            p.position = intent.getLongExtra("position", 0);
            p.duration = intent.getLongExtra("duration", 0);
        }
        ensureChannel(this);
        noteState(p.playing);
        Notification n = apply(this, p);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        else startForeground(NOTIFICATION_ID, n);
        running = true; inst = this;
        if (p.playing) takeFocus();
        setWake(this, p.playing);
        return START_NOT_STICKY; // if the system kills it there is nothing worth restarting
    }

    @Override
    public void onDestroy() {
        running = false; if (inst == this) inst = null;
        NativePlayer.post(NativePlayer::shutdown);
        dropFocus();
        releaseSession();
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("playing", false).apply();
        NowPlayingWidget.refreshAll(this);
        setWake(this, false);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
