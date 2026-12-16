package com.norwinlabs.vibe;

import android.content.Intent;
import android.graphics.Bitmap;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.car.app.CarAppService;
import androidx.car.app.CarContext;
import androidx.car.app.Screen;
import androidx.car.app.Session;
import androidx.car.app.model.Action;
import androidx.car.app.model.ActionStrip;
import androidx.car.app.model.CarIcon;
import androidx.car.app.model.ItemList;
import androidx.car.app.model.ListTemplate;
import androidx.car.app.model.Pane;
import androidx.car.app.model.PaneTemplate;
import androidx.car.app.model.Row;
import androidx.car.app.model.Template;
import androidx.car.app.model.Toggle;
import androidx.car.app.validation.HostValidator;
import androidx.core.graphics.drawable.IconCompat;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;

import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * "NorwinVibe Player" in Android Auto: a now-playing screen that fills the car's display (big album cover, song, large buttons), with
 * shuffle, repeat and the sleep timer one tap away. Android Auto only lets a music app use its own player layout, so this is a separate
 * car app (Car App Library templates, allowed while driving) that drives the same media session as the music app in the car's launcher:
 * the lock screen, the notification and the car's own player all stay in step with it.
 */
public class CarPlayerService extends CarAppService {

    private static final Handler H = new Handler(Looper.getMainLooper());
    private static final Set<Screen> SCREENS = Collections.newSetFromMap(new WeakHashMap<>());

    /** Something the car player shows changed (song, play state, shuffle / repeat, sleep timer): redraw it (at most once a second). */
    static void refresh() { H.removeCallbacks(REDRAW); H.postDelayed(REDRAW, 250); }
    private static long lastDraw = 0;
    private static final Runnable REDRAW = new Runnable() {
        @Override public void run() {
            long wait = 1000 - (System.currentTimeMillis() - lastDraw);
            if (wait > 0) { H.postDelayed(this, wait); return; }
            lastDraw = System.currentTimeMillis();
            Screen[] list; synchronized (SCREENS) { list = SCREENS.toArray(new Screen[0]); }
            for (Screen s : list) { try { s.invalidate(); } catch (Exception ignored) { } }
        }
    };
    private static void track(Screen s) {
        s.getLifecycle().addObserver(new DefaultLifecycleObserver() {
            @Override public void onStart(@NonNull LifecycleOwner o) { synchronized (SCREENS) { SCREENS.add(s); } }
            @Override public void onStop(@NonNull LifecycleOwner o) { synchronized (SCREENS) { SCREENS.remove(s); } }
        });
    }

    @NonNull @Override
    public HostValidator createHostValidator() {
        // The app is installed outside the Play Store (Android Auto's "Unknown sources"), and the screen only offers the same playback controls
        // as the exported media browser service, so any host may show it.
        return HostValidator.ALLOW_ALL_HOSTS_VALIDATOR;
    }

    @NonNull @Override
    public Session onCreateSession() {
        return new Session() {
            @NonNull @Override
            public Screen onCreateScreen(@NonNull Intent intent) { return new PlayerScreen(getCarContext()); }
        };
    }

    /* ---------------- helpers ---------------- */

    private static CarIcon icon(CarContext c, int drawable) { return new CarIcon.Builder(IconCompat.createWithResource(c, drawable)).build(); }

    private static Bitmap artFor; private static CarIcon artIcon; // the cover, scaled once per song (it crosses to the car on every redraw)
    private static CarIcon cover(CarContext c) {
        Bitmap b = MediaPlaybackService.art();
        if (b == null) return CarIcon.APP_ICON;
        if (b != artFor) {
            artFor = b;
            try {
                int max = 480, w = b.getWidth(), h = b.getHeight(); float k = Math.min(1f, max / (float) Math.max(w, h));
                Bitmap small = k < 1f ? Bitmap.createScaledBitmap(b, Math.max(1, Math.round(w * k)), Math.max(1, Math.round(h * k)), true) : b;
                artIcon = new CarIcon.Builder(IconCompat.createWithBitmap(small)).build();
            } catch (Exception e) { artIcon = CarIcon.APP_ICON; }
        }
        return artIcon;
    }

    private static String repeatText(String mode) { return "Track".equals(mode) ? "One song" : "List".equals(mode) ? "All" : "Off"; }
    private static int repeatIcon(String mode) { return "Track".equals(mode) ? R.drawable.ic_repeat_one_on : "List".equals(mode) ? R.drawable.ic_repeat_on : R.drawable.ic_repeat; }

    /* ---------------- now playing ---------------- */

    static final class PlayerScreen extends Screen {
        private MediaController controller;
        private final MediaController.Callback cb = new MediaController.Callback() {
            @Override public void onPlaybackStateChanged(PlaybackState state) { refresh(); }
            @Override public void onMetadataChanged(MediaMetadata metadata) { refresh(); }
        };

        PlayerScreen(CarContext c) {
            super(c);
            track(this);
            getLifecycle().addObserver(new DefaultLifecycleObserver() {
                @Override public void onCreate(@NonNull LifecycleOwner o) {
                    try { controller = new MediaController(c, MediaPlaybackService.token(c)); controller.registerCallback(cb, H); } catch (Exception ignored) { }
                }
                @Override public void onDestroy(@NonNull LifecycleOwner o) {
                    if (controller != null) try { controller.unregisterCallback(cb); } catch (Exception ignored) { }
                }
            });
        }

        private MediaController.TransportControls tc() { return controller != null ? controller.getTransportControls() : null; }

        @NonNull @Override
        public Template onGetTemplate() {
            CarContext c = getCarContext();
            MediaMetadata md = controller != null ? controller.getMetadata() : null;
            PlaybackState st = controller != null ? controller.getPlaybackState() : null;
            boolean playing = st != null && st.getState() == PlaybackState.STATE_PLAYING;

            String title = md != null ? md.getString(MediaMetadata.METADATA_KEY_TITLE) : null;
            String artist = md != null ? md.getString(MediaMetadata.METADATA_KEY_ARTIST) : null;
            String album = md != null ? md.getString(MediaMetadata.METADATA_KEY_ALBUM) : null;
            String lyric = md != null ? md.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE) : null; // the current lyric line, when there is one
            boolean nothing = title == null || title.isEmpty() || "NorwinVibe".equals(title) && (artist == null || artist.isEmpty());

            Row.Builder song = new Row.Builder().setTitle(nothing ? "Nothing playing yet" : title);
            String who = join(artist, album);
            song.addText(nothing ? "Press play to carry on where you left off" : who.isEmpty() ? " " : who);
            if (lyric != null && !lyric.isEmpty() && !nothing) song.addText(lyric);

            String sh = MediaPlaybackService.shuffleOn() ? "Shuffle on" : "Shuffle off";
            String rp = "Repeat " + repeatText(MediaPlaybackService.repeatMode()).toLowerCase(java.util.Locale.ROOT);
            int left = SleepTimer.minutesLeft();
            Row status = new Row.Builder().setTitle(playing ? "Playing" : "Paused")
                    .addText(sh + "  ·  " + rp + (left > 0 ? "  ·  Sleep in " + left + " min" : "")).build();

            Pane.Builder pane = new Pane.Builder().addRow(song.build()).addRow(status);
            boolean v4 = c.getCarAppApiLevel() >= 4; // a big picture beside the text, and a highlighted main button (newer cars)
            if (v4) pane.setImage(cover(c));

            Action.Builder playPause = new Action.Builder().setTitle(playing ? "Pause" : "Play")
                    .setIcon(icon(c, playing ? R.drawable.ic_pause : R.drawable.ic_play))
                    .setOnClickListener(() -> { MediaController.TransportControls t = tc(); if (t != null) { if (playing) t.pause(); else t.play(); } refresh(); });
            if (v4) playPause.setFlags(Action.FLAG_PRIMARY);
            pane.addAction(playPause.build());
            pane.addAction(new Action.Builder().setTitle("Next").setIcon(icon(c, R.drawable.ic_next))
                    .setOnClickListener(() -> { MediaController.TransportControls t = tc(); if (t != null) t.skipToNext(); }).build());

            ActionStrip strip = new ActionStrip.Builder()
                    .addAction(new Action.Builder().setIcon(icon(c, R.drawable.ic_prev))
                            .setOnClickListener(() -> { MediaController.TransportControls t = tc(); if (t != null) t.skipToPrevious(); }).build())
                    .addAction(new Action.Builder().setIcon(icon(c, R.drawable.ic_more))
                            .setOnClickListener(() -> getScreenManager().push(new OptionsScreen(c))).build())
                    .build();

            return new PaneTemplate.Builder(pane.build()).setTitle("NorwinVibe").setHeaderAction(Action.APP_ICON).setActionStrip(strip).build();
        }

        private static String join(String a, String b) {
            boolean ha = a != null && !a.isEmpty(), hb = b != null && !b.isEmpty();
            return ha && hb ? a + "  ·  " + b : ha ? a : hb ? b : "";
        }
    }

    /* ---------------- shuffle, repeat, sleep timer ---------------- */

    static final class OptionsScreen extends Screen {
        OptionsScreen(CarContext c) { super(c); track(this); }

        @NonNull @Override
        public Template onGetTemplate() {
            CarContext c = getCarContext();
            boolean sh = MediaPlaybackService.shuffleOn();
            String rp = MediaPlaybackService.repeatMode();
            ItemList.Builder list = new ItemList.Builder();
            list.addItem(new Row.Builder().setTitle("Shuffle").addText(sh ? "On" : "Off")
                    .setImage(icon(c, sh ? R.drawable.ic_shuffle_on : R.drawable.ic_shuffle))
                    .setToggle(new Toggle.Builder(on -> { if (on != MediaPlaybackService.shuffleOn()) MediaPlaybackService.toggleMode("shuffle"); refresh(); }).setChecked(sh).build())
                    .build());
            list.addItem(new Row.Builder().setTitle("Repeat: " + repeatText(rp)).addText("Tap for " + ("None".equals(rp) ? "all" : "List".equals(rp) ? "one song" : "off"))
                    .setImage(icon(c, repeatIcon(rp)))
                    .setOnClickListener(() -> { MediaPlaybackService.toggleMode("repeat"); refresh(); })
                    .build());
            int left = SleepTimer.minutesLeft();
            list.addItem(new Row.Builder().setTitle(SleepTimer.label()).addText(left > 0 ? "Tap to change or turn off" : "Pause the music after a while")
                    .setImage(icon(c, R.drawable.ic_sleep)).setBrowsable(true)
                    .setOnClickListener(() -> getScreenManager().push(new SleepScreen(c)))
                    .build());
            return new ListTemplate.Builder().setSingleList(list.build()).setTitle("Play mode").setHeaderAction(Action.BACK).build();
        }
    }

    static final class SleepScreen extends Screen {
        SleepScreen(CarContext c) { super(c); track(this); }

        @NonNull @Override
        public Template onGetTemplate() {
            CarContext c = getCarContext();
            ItemList.Builder list = new ItemList.Builder();
            int left = SleepTimer.minutesLeft();
            int rows = 0;
            if (left > 0) { list.addItem(pick(c, "Turn off", left + " min left now", 0)); rows++; }
            for (int m : SleepTimer.CHOICES) {
                if (rows++ >= 6) break; // the car shows only so many rows while driving
                list.addItem(pick(c, m < 60 ? m + " minutes" : m % 60 == 0 ? (m / 60) + (m == 60 ? " hour" : " hours") : (m / 60.0) + " hours", null, m));
            }
            return new ListTemplate.Builder().setSingleList(list.build()).setTitle("Sleep timer").setHeaderAction(Action.BACK).build();
        }

        private Row pick(CarContext c, String title, String sub, int minutes) {
            Row.Builder r = new Row.Builder().setTitle(title).setImage(icon(c, R.drawable.ic_sleep))
                    .setOnClickListener(() -> { SleepTimer.setMinutes(minutes); getScreenManager().pop(); });
            if (sub != null) r.addText(sub);
            return r.build();
        }
    }
}
