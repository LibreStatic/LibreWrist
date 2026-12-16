package shminterop.bp;

import android.content.Context;
import android.util.Log;

import java.util.Collections;

import shminterop.hsdk.AccelBatch;
import shminterop.hsdk.GreenAccelTracker;
import shminterop.hsdk.HealthError;
import shminterop.hsdk.PpgBatch;
import shminterop.hsdk.PpgSample;
import shminterop.hsdk.PpgTracker;
import shminterop.hsdk.ServiceProtocol;

/**
 * Diagnostic for #42, run beside the BP tracker only while the raw PPG option is on: on the Galaxy
 * Watch8 Classic the 100 Hz green of PPG_ON_DEMAND (sensor 61) arrives with status -1 and noise-floor
 * counts while red and IR are valid. This opens the two other green sources of the Health Tracking
 * Service, PPG_CONTINUOUS with GREEN (sensor 60, 25 Hz) and PPG_GREEN (the IHRN tracker), and logs
 * their green statistics with tag {@code GreenProbe}, to tell a watch whose green LED cannot be
 * reached through the service from one where only the 100 Hz path fails. Nothing here reaches SHM.
 */
final class GreenProbe {
    private static final String TAG = "GreenProbe";
    /** Samples per stats line. */
    static final int WINDOW = 100;
    /** Stats lines per source and measurement, so a long session cannot flood the log. */
    static final int MAX_LINES = 30;

    private static final Object LOCK = new Object();
    private static PpgTracker continuous;
    private static GreenAccelTracker green;
    /**
     * True while an IHRN session runs: it registers the same PPG_GREEN and ACCELEROMETER keys for this
     * app, and the service keeps one listener per app and type, so the probe must neither replace
     * those listeners nor unset them on stop. IHRN wins: it stops the probe's PPG_GREEN when it starts.
     */
    private static boolean ihrnActive;

    private GreenProbe() {}

    static void start(Context ctx) {
        synchronized (LOCK) {
            stopLocked();
            final Stats contStats = new Stats("PPG_CONTINUOUS[GREEN]");
            final Stats greenStats = new Stats("PPG_GREEN");
            try {
                continuous = new PpgTracker(ctx,
                        Collections.singletonList(ServiceProtocol.PPG_TYPE_GREEN),
                        Collections.singletonList(ServiceProtocol.TRACKER_PPG_CONTINUOUS),
                        new PpgTracker.Listener() {
                            @Override public void onArmed() { log(contStats.name + " armed"); }
                            @Override public void onBatch(PpgBatch batch) { contStats.add(batch); }
                            @Override public void onError(HealthError error) { log(contStats.name + " onError " + error); }
                            @Override public void onUnsupported() { log(contStats.name + " not supported"); }
                            @Override public void onConnectionFailed(String reason) { log(contStats.name + " connection failed: " + reason); }
                            @Override public void onConnectionEnded() {}
                        });
                continuous.start();
            } catch (Throwable t) {
                log(contStats.name + " start failed: " + t);
                continuous = null;
            }
            if (ihrnActive) {
                log(greenStats.name + " skipped: an IHRN session uses that tracker");
                return;
            }
            try {
                green = new GreenAccelTracker(ctx, new GreenAccelTracker.Listener() {
                    @Override public void onArmed() { log(greenStats.name + " armed"); }
                    @Override public void onGreen(PpgBatch batch) { greenStats.add(batch); }
                    @Override public void onAccel(AccelBatch batch) {}
                    @Override public void onError(String tracker, HealthError error) { log(tracker + " onError " + error); }
                    @Override public void onUnsupported(String tracker) { log(tracker + " not supported"); }
                    @Override public void onConnectionFailed(String reason) { log(greenStats.name + " connection failed: " + reason); }
                    @Override public void onConnectionEnded() {}
                });
                green.start();
            } catch (Throwable t) {
                log(greenStats.name + " start failed: " + t);
                green = null;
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
        stopGreenLocked();
    }

    private static void stopGreenLocked() {
        if (green != null) {
            try { green.stop(); } catch (Throwable ignored) {}
            green = null;
        }
    }

    /** An IHRN session starts: stop the probe's PPG_GREEN before IHRN registers the same keys. */
    static void ihrnStarting() {
        synchronized (LOCK) {
            ihrnActive = true;
            if (green != null) log("PPG_GREEN stopped: an IHRN session starts");
            stopGreenLocked();
        }
    }

    /** The IHRN session ended; a later probe may open PPG_GREEN again. */
    static void ihrnEnded() {
        synchronized (LOCK) { ihrnActive = false; }
    }

    static boolean greenOpenForTest() {
        synchronized (LOCK) { return green != null; }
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
