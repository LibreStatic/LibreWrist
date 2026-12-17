package shminterop.bp;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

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
 */
public final class GreenProbeDriver {
    static final String TAG = "GreenProbe";
    static final String PROP = "debug.shminterop.green_probe";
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

    static String startLine(String nonce) {
        return prefix(nonce) + "start";
    }

    /** [histogram] is the {@code {status:count,...}} text of the run's status counts. */
    static String doneLine(String nonce, int n, String histogram) {
        return prefix(nonce) + "done: n=" + n + " st=" + histogram;
    }

    static String failedLine(String nonce, String reason) {
        return prefix(nonce) + "failed: " + reason;
    }

    private static String prefix(String nonce) {
        return GreenProbe.SOURCE + " standalone " + nonce + " ";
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

    /** One standalone run; logs the start line and exactly one end line. */
    static void runOnce(String nonce) {
        Context ctx = BpAdapter.appContext();
        if (ctx != null && !claim(ctx.getFilesDir(), nonce)) {
            // A new SHM process re-reads a nonce an earlier process already ran (the clear did not arrive),
            // or the record of runs is unusable (logged above).
            Log.i(TAG, failedLine(nonce, ALREADY_RUN));
            return;
        }
        Log.i(TAG, startLine(nonce));
        if (ctx == null) {
            Log.i(TAG, failedLine(nonce, "no context"));
            return;
        }
        final CountDownLatch failed = new CountDownLatch(1);
        GreenProbe.Run run = BpAdapter.startStandaloneGreenProbe(ctx, new GreenProbe.Run.Callback() {
            @Override public void onFailed(String reason) { failed.countDown(); }
        });
        if (run == null) {
            Log.i(TAG, failedLine(nonce, SKIPPED_BP));
            return;
        }
        try {
            failed.await(RUN_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        // Only this run's probe: a BP measurement may have replaced it meanwhile.
        GreenProbe.stop(run);
        Log.i(TAG, endLine(nonce, run));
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
        if (failure != null) return failedLine(nonce, failure);
        String[] snap = run.snapshot();
        return doneLine(nonce, Integer.parseInt(snap[0]), snap[1]);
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
