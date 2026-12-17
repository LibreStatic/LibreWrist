package shminterop.bp;

import android.content.Context;
import android.os.PowerManager;
import android.util.Log;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import shminterop.spo2.SysProp;

/**
 * Standalone green-light test for #42, started from the phone patcher (inert unless the system
 * property {@code debug.shminterop.green_probe} is set before the app process first reaches
 * {@code WatchOverrides.sensorAvailability}, which runs at SHM start-up).
 *
 * The property value is a nonce chosen by the phone. A daemon thread polls it every 2 s and, on every
 * new non-empty value (the first one read included), runs one standalone {@link GreenProbe} on
 * PPG_CONTINUOUS (GREEN) for 20 s, with no BP tracker and no calibration screen. It logs under tag
 * {@code GreenProbe}:
 *
 *   PPG_CONTINUOUS[GREEN] standalone <nonce> start
 *   PPG_CONTINUOUS[GREEN] standalone <nonce> done: n=<count> st={<status>:<count>,...}
 *   PPG_CONTINUOUS[GREEN] standalone <nonce> failed: <reason>
 *
 * The end lines carry counts only (no ADC values), so they are not health data; the per-window
 * "green:" stats lines of GreenProbe are, and still appear during the run.
 *
 * The property {@code debug.shminterop.green_probe_mode}, read for each new nonce, picks the green
 * paths: empty or {@code continuous} as above; {@code on_demand} opens PPG_ON_DEMAND (GREEN, 100 Hz)
 * instead; {@code both} opens the two at the same time. Each path logs its own start line and exactly
 * one end line with its own label, e.g. {@code PPG_ON_DEMAND[GREEN] standalone <nonce> done: ...}. An
 * unknown mode logs {@code failed: unknown mode <value>} with the continuous label and runs nothing.
 *
 * A partial wake lock is held for the run: with the screen off the CPU suspends, the run's timer
 * stops with it, and the run (and the phone's wait) would stretch far beyond 20 s.
 */
public final class GreenProbeDriver {
    static final String TAG = "GreenProbe";
    static final String PROP = "debug.shminterop.green_probe";
    static final String MODE_PROP = "debug.shminterop.green_probe_mode";
    static final String MODE_CONTINUOUS = "continuous";
    static final String MODE_ON_DEMAND = "on_demand";
    static final String MODE_BOTH = "both";
    static final String UNKNOWN_MODE = "unknown mode ";
    /** Margin of the wake lock's own timeout over the run, so a stuck run cannot hold it for long. */
    static final long WAKE_MARGIN_MS = 15_000L;
    static final String WAKE_TAG = "shminterop:greenprobe";
    static final long POLL_MS = 2000L;
    static final long RUN_MS = 20_000L;
    static final long MAX_AGE_MS = 120_000L;
    static final String EXPIRED = "expired";
    static final String ALREADY_RUN = "already run";
    static final String LAST_RUN_FILE = "shminterop-green-probe-last";
    static final String SKIPPED_BP = "skipped: blood pressure measurement running";

    private static final AtomicBoolean started = new AtomicBoolean(false);

    private GreenProbeDriver() {}

    /** Pure change tracking: the nonce to run for each successive property value, or null. */
    static final class Tracker {
        private String last = "";

        String onValue(String value) {
            String v = value == null ? "" : value.trim();
            if (v.equals(last)) return null;
            last = v;
            return v.isEmpty() ? null : v;
        }
    }

    /** The green paths of [mode] (the trimmed value of MODE_PROP), or null when the mode is unknown. */
    static List<GreenProbe.Source> sourcesFor(String mode) {
        return sourcesFor(mode, null);
    }

    /**
     * The green paths of [mode] for the request [nonce]. The phone binds a mode to its request as
     * {@code <mode>@<nonce>}: a mode bound to another nonce was left by a request that never cleared it
     * (phone app killed), so it is ignored and the request runs the plain continuous test, as a phone
     * without modes expects. A null [nonce] skips that check.
     */
    static List<GreenProbe.Source> sourcesFor(String mode, String nonce) {
        String m = mode == null ? "" : mode.trim();
        int at = m.lastIndexOf('@');
        if (at >= 0) {
            if (nonce != null && !nonce.equals(m.substring(at + 1))) return Collections.singletonList(GreenProbe.Source.CONTINUOUS);
            m = m.substring(0, at);
        }
        if (m.isEmpty() || MODE_CONTINUOUS.equals(m)) return Collections.singletonList(GreenProbe.Source.CONTINUOUS);
        if (MODE_ON_DEMAND.equals(m)) return Collections.singletonList(GreenProbe.Source.ON_DEMAND);
        // On-demand first, as the BP measurement opens its tracker before the probe beside it.
        if (MODE_BOTH.equals(m)) {
            return Collections.unmodifiableList(Arrays.asList(GreenProbe.Source.ON_DEMAND, GreenProbe.Source.CONTINUOUS));
        }
        return null;
    }

    static String startLine(String nonce) {
        return startLine(GreenProbe.Source.CONTINUOUS, nonce);
    }

    static String startLine(GreenProbe.Source source, String nonce) {
        return prefix(source, nonce) + "start";
    }

    /** [histogram] is the {@code {status:count,...}} text of the run's status counts. */
    static String doneLine(String nonce, int n, String histogram) {
        return doneLine(GreenProbe.Source.CONTINUOUS, nonce, n, histogram);
    }

    static String doneLine(GreenProbe.Source source, String nonce, int n, String histogram) {
        return prefix(source, nonce) + "done: n=" + n + " st=" + histogram;
    }

    static String failedLine(String nonce, String reason) {
        return failedLine(GreenProbe.Source.CONTINUOUS, nonce, reason);
    }

    static String failedLine(GreenProbe.Source source, String nonce, String reason) {
        return prefix(source, nonce) + "failed: " + reason;
    }

    private static String prefix(GreenProbe.Source source, String nonce) {
        return source.label + " standalone " + nonce + " ";
    }

    /** Idempotent; called from WatchOverrides.sensorAvailability. Never throws. */
    public static void ensureStarted() {
        if (!started.compareAndSet(false, true)) return;
        try {
            final String initial = SysProp.get(PROP);
            if (initial.isEmpty()) return; // inert: no thread at all
            Log.i(TAG, "green probe driver enabled (" + PROP + "); test-only");
            Thread t = new Thread(new Runnable() {
                @Override public void run() { loop(initial); }
            }, "GreenProbeDriver");
            t.setDaemon(true);
            t.start();
        } catch (Throwable t) {
            Log.w(TAG, "driver start failed: " + t);
        }
    }

    private static void loop(String initial) {
        Tracker tracker = new Tracker();
        String value = initial;
        while (true) {
            try {
                String nonce = tracker.onValue(value);
                if (nonce != null) {
                    if (fresh(nonce, System.currentTimeMillis())) runOnce(nonce);
                    else Log.i(TAG, failedLine(nonce, EXPIRED));
                }
            } catch (Throwable t) {
                Log.w(TAG, "poll failed: " + t);
            }
            try {
                Thread.sleep(POLL_MS);
            } catch (InterruptedException e) {
                return;
            }
            value = SysProp.get(PROP);
        }
    }

    /** One standalone run; logs, for each green path of the mode, the start line and exactly one end line. */
    static void runOnce(String nonce) {
        Context ctx = BpAdapter.appContext();
        if (ctx != null && !claim(ctx.getFilesDir(), nonce)) {
            // A new SHM process re-reads a nonce an earlier process already ran (the clear did not arrive),
            // or the record of runs is unusable (logged above).
            Log.i(TAG, failedLine(nonce, ALREADY_RUN));
            return;
        }
        String mode = SysProp.get(MODE_PROP).trim();
        List<GreenProbe.Source> sources = sourcesFor(mode, nonce);
        if (sources == null) {
            Log.i(TAG, failedLine(nonce, UNKNOWN_MODE + mode));
            return;
        }
        for (GreenProbe.Source s : sources) Log.i(TAG, startLine(s, nonce));
        if (ctx == null) {
            for (GreenProbe.Source s : sources) Log.i(TAG, failedLine(s, nonce, "no context"));
            return;
        }
        PowerManager.WakeLock wake = holdWakeLock(ctx, RUN_MS + WAKE_MARGIN_MS);
        try {
            // Every run of the group ending on its own (error, superseded...) ends the wait early.
            final CountDownLatch failed = new CountDownLatch(sources.size());
            List<GreenProbe.Run> runs = BpAdapter.startStandaloneGreenProbe(ctx, sources, new GreenProbe.Run.Callback() {
                @Override public void onFailed(String reason) { failed.countDown(); }
            });
            if (runs == null) {
                for (GreenProbe.Source s : sources) Log.i(TAG, failedLine(s, nonce, SKIPPED_BP));
                return;
            }
            try {
                failed.await(RUN_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            // Only this run's probes: a BP measurement may have replaced them meanwhile.
            GreenProbe.stop(runs.get(0));
            for (GreenProbe.Run run : runs) Log.i(TAG, endLine(nonce, run));
        } finally {
            release(wake);
        }
    }

    /**
     * A partial, non-reference-counted wake lock held for [timeoutMs] at most, or null when it could not
     * be taken (logged; the run goes on without it). Never throws.
     */
    static PowerManager.WakeLock holdWakeLock(Context ctx, long timeoutMs) {
        try {
            Object pm = ctx.getSystemService(Context.POWER_SERVICE);
            if (!(pm instanceof PowerManager)) {
                Log.w(TAG, "no PowerManager; running without a wake lock");
                return null;
            }
            PowerManager.WakeLock wl = ((PowerManager) pm).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_TAG);
            wl.setReferenceCounted(false);
            wl.acquire(timeoutMs);
            return wl;
        } catch (Throwable t) {
            Log.w(TAG, "wake lock not acquired: " + t);
            return null;
        }
    }

    static void release(PowerManager.WakeLock wl) {
        if (wl == null) return;
        try {
            if (wl.isHeld()) wl.release();
        } catch (Throwable t) {
            Log.w(TAG, "wake lock release failed: " + t);
        }
    }

    /**
     * Records [nonce] as run in [dir] and returns true, or returns false when it was the last nonce
     * run, also by an earlier SHM process. Fails closed: when the file cannot be read or written the
     * run is refused too, since it could not be told apart from a repeat or kept from becoming one.
     */
    static boolean claim(File dir, String nonce) {
        File f = new File(dir, LAST_RUN_FILE);
        try {
            if (f.isFile()) {
                byte[] b = Files.readAllBytes(f.toPath());
                if (nonce.equals(new String(b, StandardCharsets.UTF_8).trim())) return false;
            }
        } catch (Throwable t) {
            Log.w(TAG, "could not read " + f + ": " + t);
            return false;
        }
        try {
            Files.write(f.toPath(), nonce.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable t) {
            Log.w(TAG, "could not write " + f + ": " + t);
            return false;
        }
        return true;
    }

    static String endLine(String nonce, GreenProbe.Run run) {
        String failure = run.failure();
        if (failure != null) return failedLine(run.source, nonce, failure);
        String[] snap = run.snapshot();
        return doneLine(run.source, nonce, Integer.parseInt(snap[0]), snap[1]);
    }

    /**
     * The nonce is the phone's wall clock in ms when it asked (the watch clock follows the phone's).
     * A request older than [MAX_AGE_MS] is stale: the phone could not clear the property (watch gone
     * mid-test, app killed), so a later SHM start must not run the probe without a new confirmation.
     */
    static boolean fresh(String nonce, long nowMs) {
        long at;
        try {
            at = Long.parseLong(nonce);
        } catch (NumberFormatException e) {
            return false;
        }
        return Math.abs(nowMs - at) <= MAX_AGE_MS;
    }
}
