package shminterop.bp;

import android.content.Context;
import android.util.Log;

import java.util.Collections;

import shminterop.hsdk.HealthError;
import shminterop.hsdk.PpgBatch;
import shminterop.hsdk.PpgSample;
import shminterop.hsdk.PpgTracker;
import shminterop.hsdk.ServiceProtocol;

/**
 * Diagnostic for #42, run beside the BP tracker only while the raw PPG option is on: on the Galaxy
 * Watch8 Classic the 100 Hz green of PPG_ON_DEMAND (sensor 61) arrives with status -1 and noise-floor
 * counts while red and IR are valid. This opens PPG_CONTINUOUS with GREEN (sensor 60, 25 Hz), the
 * other green path of the Health Tracking Service that has its own tracker key, and logs its green
 * statistics with tag {@code GreenProbe}, to tell a watch whose green LED cannot be reached through
 * the service from one where only the 100 Hz path fails. Nothing here reaches SHM.
 *
 * PPG_GREEN is not probed: IHRN sessions register that key for this app and the service keeps one
 * listener per app and type, so a probe could replace or unset a running IHRN session's listener.
 */
final class GreenProbe {
    private static final String TAG = "GreenProbe";
    static final String SOURCE = "PPG_CONTINUOUS[GREEN]";
    /** Samples per stats line. */
    static final int WINDOW = 100;
    /** Stats lines per measurement, so a long session cannot flood the log. */
    static final int MAX_LINES = 30;

    private static final Object LOCK = new Object();
    private static PpgTracker continuous;

    private GreenProbe() {}

    static void start(Context ctx) {
        synchronized (LOCK) {
            stopLocked();
            final Stats stats = new Stats(SOURCE);
            try {
                continuous = new PpgTracker(ctx,
                        Collections.singletonList(ServiceProtocol.PPG_TYPE_GREEN),
                        Collections.singletonList(ServiceProtocol.TRACKER_PPG_CONTINUOUS),
                        new PpgTracker.Listener() {
                            @Override public void onArmed() { log(SOURCE + " armed"); }
                            @Override public void onBatch(PpgBatch batch) { stats.add(batch); }
                            @Override public void onError(HealthError error) { log(SOURCE + " onError " + error); }
                            @Override public void onUnsupported() { log(SOURCE + " not supported"); }
                            @Override public void onConnectionFailed(String reason) { log(SOURCE + " connection failed: " + reason); }
                            @Override public void onConnectionEnded() {}
                        });
                continuous.start();
            } catch (Throwable t) {
                log(SOURCE + " start failed: " + t);
                continuous = null;
            }
        }
    }

    static void stop() {
        synchronized (LOCK) { stopLocked(); }
    }

    private static void stopLocked() {
        if (continuous != null) {
            try { continuous.stop(); } catch (Throwable ignored) {}
            continuous = null;
        }
    }

    /** Green statistics of one source, one line per {@link #WINDOW} samples. */
    static final class Stats {
        final String name;
        private final BpAdapter.StatusCounts status = new BpAdapter.StatusCounts();
        private int n;
        private int min;
        private int max;
        private long sum;
        private long absDiffSum;
        private int prev;
        private int lines;

        Stats(String name) {
            this.name = name;
            reset();
        }

        void add(PpgBatch batch) {
            if (batch == null) return;
            synchronized (this) {
                for (PpgSample s : batch.samples) {
                    String line = addSample(s.greenAdc, s.greenStatus);
                    if (line != null) log(line);
                }
            }
        }

        /** Returns the stats line when this sample completes a window and the line budget allows. */
        String addSample(int adc, int st) {
            if (n > 0) absDiffSum += Math.abs((long) adc - prev);
            prev = adc;
            if (adc < min) min = adc;
            if (adc > max) max = adc;
            sum += adc;
            status.add(st);
            n++;
            if (n < WINDOW) return null;
            String line = lines < MAX_LINES ? format() : null;
            lines++;
            reset();
            return line;
        }

        String format() {
            return String.format(java.util.Locale.ROOT, "%s green: n=%d min=%d max=%d mean=%.1f st=%s mad=%.2f",
                    name, n, min, max, (double) sum / n, status, n > 1 ? (double) absDiffSum / (n - 1) : 0.0);
        }

        private void reset() {
            n = 0;
            min = Integer.MAX_VALUE;
            max = Integer.MIN_VALUE;
            sum = 0;
            absDiffSum = 0;
            status.reset();
        }
    }

    static void log(String s) {
        Log.i(TAG, s);
    }
}
