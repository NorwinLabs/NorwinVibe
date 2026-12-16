package com.norwinlabs.vibe;

import android.os.Handler;
import android.os.Looper;

/**
 * The sleep timer's native side: it pauses the music when the time is up even with the app closed (the car started the music) or the
 * web UI's timers held back in the background. The web UI tells it about timers set on the phone (setSleep), and a timer set in the
 * car is passed on to the web UI when it is running, so both show the same time left (and the web UI's Pro fade-out still happens).
 */
final class SleepTimer {
    private SleepTimer() { }

    static final int[] CHOICES = { 15, 30, 45, 60, 90, 120 }; // minutes, as offered in the car
    private static final Handler H = new Handler(Looper.getMainLooper());
    private static volatile long ends = 0;

    private static final Runnable fire = () -> {
        ends = 0;
        H.removeCallbacks(SleepTimer.tick);
        MediaPlaybackService.command("pause", 0);
        changed();
    };
    /** Once a minute while it runs: the car's "N min left" labels. */
    private static final Runnable tick = new Runnable() {
        @Override public void run() { if (ends == 0) return; changed(); H.postDelayed(this, 60000); }
    };

    /** When the music will pause (ms since 1970), or 0 for no timer. */
    static long endsAt() { long e = ends; return e > System.currentTimeMillis() ? e : 0; }

    /** Minutes left, rounded up; 0 for no timer. */
    static int minutesLeft() { long e = endsAt(); return e == 0 ? 0 : (int) Math.ceil((e - System.currentTimeMillis()) / 60000.0); }

    /** Picked in the car: minutes (0 turns it off). The web UI, if it is running, sets its own timer too (and answers with setFromApp). */
    static void setMinutes(int minutes) {
        schedule(minutes > 0 ? System.currentTimeMillis() + minutes * 60000L : 0);
        if (MediaServicePlugin.alive()) MediaServicePlugin.dispatch("sleep", Math.max(0, minutes));
    }

    /** The web UI's timer (set on the phone or passed on from the car): when it ends, 0 for none. */
    static void setFromApp(long endsAt) {
        if (Math.abs(endsAt - ends) < 2000) return; // the same timer, told back to us
        schedule(endsAt);
    }

    private static void schedule(long endsAt) {
        H.post(() -> {
            H.removeCallbacks(fire); H.removeCallbacks(tick);
            long left = endsAt - System.currentTimeMillis();
            ends = left > 0 ? endsAt : 0;
            if (ends > 0) { H.postDelayed(fire, left); H.postDelayed(tick, 60000); }
            changed();
        });
    }

    /** Redraw what shows the timer: the car's Home menu and the fullscreen car player. */
    private static void changed() {
        AutoBrowserService.modesChanged();
        CarPlayerService.refresh();
    }

    /** "Sleep timer: 25 min left" / "Sleep timer: Off". */
    static String label() { int m = minutesLeft(); return m > 0 ? "Sleep timer: " + m + " min left" : "Sleep timer: Off"; }
}
