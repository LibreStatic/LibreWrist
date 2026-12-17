package shminterop.bp;

import android.content.Context;
import android.util.Log;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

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
 * It also runs standalone ({@link #startStandalone}, driven by GreenProbeDriver) with no BP tracker; a BP
 * start, stop or release ends such a run as superseded, and {@link #stop(Run)} only stops its own run.
 * A standalone run may also open PPG_ON_DEMAND with GREEN alone ({@link Source#ON_DEMAND}), on its own
 * or beside PPG_CONTINUOUS, to tell whether the 100 Hz path fails by itself and whether opening it
 * takes the 25 Hz green down too (as seen beside the BP tracker). The on-demand tracker holds the
 * shared PPG_ON_DEMAND key like any other (TrackerKeyGate), and it only opens while no BP measurement
 * runs; a BP start supersedes it before opening its own tracker.
 *
 * PPG_GREEN is not probed: IHRN sessions register that key for this app and the service keeps one
 * listener per app and type, so a probe could replace or unset a running IHRN session's listener.
 */
final class GreenProbe {
    private static final String TAG = "GreenProbe";
    static final String SOURCE = "PPG_CONTINUOUS[GREEN]";

    /** A green path a probe opens: its log label and the Health Tracking Service tracker type. */
    enum Source {
        CONTINUOUS(SOURCE, ServiceProtocol.TRACKER_PPG_CONTINUOUS),
        ON_DEMAND("PPG_ON_DEMAND[GREEN]", ServiceProtocol.TRACKER_PPG_ON_DEMAND);

        final String label;
        final String trackerType;

        Source(String label, String trackerType) {
            this.label = label;
            this.trackerType = trackerType;
        }
    }
    /** Samples per stats line. */
    static final int WINDOW = 100;
    /** Stats lines per measurement, so a long session cannot flood the log. */
    static final int MAX_LINES = 30;

    private static final Object LOCK = new Object();
    /** The open probe trackers. Under LOCK. */
    private static final List<PpgTracker> open = new ArrayList<PpgTracker>();
    /** The standalone runs (one per source) that own {@link #open}, or null (BP-side probe or none). Under LOCK. */
    private static List<Run> currentRuns;

    static final String SUPERSEDED = "superseded by blood pressure measurement";

    private GreenProbe() {}

    /**
     * One standalone run (the test action, no BP measurement): the token that {@link #stop(Run)}
     * checks, so a timer of this run cannot stop a probe a BP measurement started afterwards, and the
     * aggregate over the whole run (counts only, no ADC values). The first end reason wins.
     */
    static final class Run {
        private final BpAdapter.StatusCounts hist = new BpAdapter.StatusCounts();
        private int n;
        private String failure;
        private final Callback callback;
        final Source source;

        Run(Callback callback) { this(Source.CONTINUOUS, callback); }

        Run(Source source, Callback callback) {
            this.source = source;
            this.callback = callback;
        }

        /** Notified once per run when it ends on its own account (error, unsupported, superseded...). */
        interface Callback {
            void onFailed(String reason);
        }

        synchronized void add(PpgBatch batch) {
            if (batch == null) return;
            for (PpgSample s : batch.samples) {
                hist.add(s.greenStatus);
                n++;
            }
        }

        synchronized int count() { return n; }

        /** The status histogram in the format of the stats lines, e.g. {@code {0:480,-1:20}}. */
        synchronized String histogram() { return hist.toString(); }

        /** Null while the run has not failed. */
        synchronized String failure() { return failure; }

        /** Count and histogram read together, so a late batch cannot make them disagree. */
        synchronized String[] snapshot() { return new String[] {String.valueOf(n), hist.toString()}; }

        void fail(String reason) {
            synchronized (this) {
                if (failure != null) return;
                failure = reason;
            }
            if (callback != null) callback.onFailed(reason);
        }
    }

    /** BP-side probe (beside the BP tracker): replaces any probe, ends a standalone run as superseded. */
    static void start(Context ctx) {
        synchronized (LOCK) {
            supersedeLocked();
            open(ctx, Source.CONTINUOUS, null);
        }
    }

    /**
     * Standalone run. The caller (BpAdapter) holds RETRY_LOCK and has checked that no BP measurement
     * runs. Returns the run token; a failure to open the tracker ends the run at once with
     * "connection failed" (callback invoked before returning).
     */
    static Run startStandalone(Context ctx, Run.Callback callback) {
        return startStandalone(ctx, Collections.singletonList(Source.CONTINUOUS), callback).get(0);
    }

    /**
     * Standalone run on [sources], all open at the same time, one {@link Run} per source in the same
     * order. The runs are one owner: {@link #stop(Run)} with any of them stops them all.
     */
    static List<Run> startStandalone(Context ctx, List<Source> sources, Run.Callback callback) {
        synchronized (LOCK) {
            supersedeLocked();
            List<Run> runs = new ArrayList<Run>();
            for (Source s : sources) runs.add(new Run(s, callback));
            currentRuns = Collections.unmodifiableList(runs);
            for (Run run : runs) open(ctx, run.source, run);
            return currentRuns;
        }
    }

    private static void open(Context ctx, Source source, final Run run) {
        final Stats stats = new Stats(source.label);
        PpgTracker created = null;
        try {
            created = new PpgTracker(ctx,
                    Collections.singletonList(ServiceProtocol.PPG_TYPE_GREEN),
                    Collections.singletonList(source.trackerType),
                    new Conn(stats, run));
            open.add(created);
            created.start();
        } catch (Throwable t) {
            log(source.label + " start failed: " + t);
            if (created != null) {
                open.remove(created);
                // A half-started tracker may still arm and hold its key; stop it.
                try { created.stop(); } catch (Throwable ignored) {}
            }
            if (run != null) run.fail("connection failed");
        }
    }

    /** The tracker listener; [run] is null for the BP-side probe. */
    static final class Conn implements PpgTracker.Listener {
        private final Stats stats;
        private final Run run;

        Conn(Stats stats, Run run) {
            this.stats = stats;
            this.run = run;
        }

        @Override public void onArmed() { log(stats.name + " armed"); }
        @Override public void onBatch(PpgBatch batch) {
            stats.add(batch);
            if (run != null) run.add(batch);
        }
        @Override public void onError(HealthError error) {
            log(stats.name + " onError " + error);
            if (run != null) run.fail(error.name());
        }
        @Override public void onUnsupported() {
            log(stats.name + " not supported");
            if (run != null) run.fail("unsupported");
        }
        @Override public void onConnectionFailed(String reason) {
            log(stats.name + " connection failed: " + reason);
            if (run != null) run.fail("connection failed");
        }
        @Override public void onConnectionEnded() {}
    }

    /** Stops whatever probe runs; a standalone run ends as superseded. */
    static void stop() {
        synchronized (LOCK) {
            supersedeLocked();
        }
    }

    /**
     * Stops the probe only while [run] (or a run started with it) still owns it (a BP measurement
     * may have replaced it).
     */
    static void stop(Run run) {
        synchronized (LOCK) {
            if (run == null || currentRuns == null || !currentRuns.contains(run)) return;
            stopLocked();
        }
    }

    private static void supersedeLocked() {
        List<Run> ended = currentRuns;
        stopLocked();
        if (ended != null) for (Run run : ended) run.fail(SUPERSEDED);
    }

    private static void stopLocked() {
        for (PpgTracker t : open) {
            try { t.stop(); } catch (Throwable ignored) {}
        }
        open.clear();
        currentRuns = null;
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
