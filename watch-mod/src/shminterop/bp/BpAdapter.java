package shminterop.bp;

import android.content.Context;
import android.os.Bundle;
import android.os.SystemClock;

import com.samsung.android.hardware.sensormanager.SemBpManualSensorEvent;
import com.samsung.android.hardware.sensormanager.SemSensorListener;

import shminterop.hsdk.HealthError;
import shminterop.hsdk.PpgBatch;
import shminterop.hsdk.PpgSample;
import shminterop.hsdk.PpgTracker;
import shminterop.hsdk.PpgWireDump;
import shminterop.hsdk.ServiceProtocol;
import shminterop.spo2.SpO2Adapter;
import shminterop.spo2.SysProp;
import shminterop.watch.DevModeNotice;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bridge Health Tracking Service (shminterop.hsdk client) -> blood pressure pipeline of the
 * modified SHM.
 *
 * Replaces the registration of sensor 28 (0x1c, manual BP), which the sem_sensor binder rejects
 * for SSENSOR: it obtains the PPG_ON_DEMAND green tracker from the health service (normal
 * permissions) and repackages every sample as a SemBpManualSensorEvent, the event type the
 * original consumer (pl.smali, BP case of onEventChanged) expects:
 *
 *   Bundle key "green_raw" = raw green-LED ADC count, passed through unchanged.
 *
 * Unlike ECG there is no scale or centre in the APK (pl copies the int to the float ring as is;
 * the interpretation is done by the native BP library) and no sequence requirement (the BP case
 * only casts the event and reads green_raw). The consumer expects one sample per event at about
 * 100 Hz: the pipeline watchdog (rl.smali) needs more than 200 accumulated samples before it
 * starts feeding BpAlgorithm, and the pump drains one sample per 10 ms tick.
 *
 * While the service connects (or if it never connects) a keepalive emits synthetic events with
 * green_raw = 0 at 10 Hz so the pipeline is not starved; they stop as soon as real data flows.
 * Sensor 24 (HR) is deliberately not intercepted: its events only carry motion/quality flags for
 * the abort logic, never data, and the native library derives the result HR from the PPG.
 */
public final class BpAdapter {

    static final int TYPE_BP = 28;
    static final String GREEN_RAW_KEY = "green_raw";
    static final String TAG = "BpAdapter";
    static final String SPO2_YIELD_NAME = "blood pressure";

    static volatile SemSensorListener sink;
    static PpgTracker tracker;
    // PPG callbacks arrive on several binder threads; the lock keeps ring writes and stats coherent.
    static final Object DELIVERY_LOCK = new Object();
    static final AtomicBoolean running = new AtomicBoolean(false);
    static final AtomicBoolean everReal = new AtomicBoolean(false);
    static final AtomicBoolean hiddenApiCauseLogged = new AtomicBoolean(false);
    static volatile long lastRealMs;
    static ScheduledExecutorService keepalive;

    // Touched only under DELIVERY_LOCK. statN counts samples fed to the pipeline, statBad the
    // ones whose green channel the service did not report as normal (they are fed anyway, like
    // the vendor HAL path does; only the ratio is logged).
    static int statBatches = 0;
    static int statN = 0, statBad = 0;
    static int statMin = Integer.MAX_VALUE, statMax = Integer.MIN_VALUE;
    static long statSum = 0;
    static final Window win = new Window();
    /** Data points of the first batches whose decoded wire values are logged (tag PpgWire). */
    static final int WIRE_DUMP_POINTS = 300;
    /** Developer option: {@code setprop debug.shminterop.ppg_dump 1} logs the raw PPG wire values. */
    static final String PPG_DUMP_PROP = "debug.shminterop.ppg_dump";

    /** Fixed small map of status value to count: few distinct values are expected. */
    static final class StatusCounts {
        static final int CAP = 6;
        final int[] keys = new int[CAP];
        final int[] counts = new int[CAP];
        int size;
        int overflow;

        void add(int status) {
            for (int i = 0; i < size; i++) {
                if (keys[i] == status) { counts[i]++; return; }
            }
            if (size < CAP) { keys[size] = status; counts[size++] = 1; } else { overflow++; }
        }

        void reset() { size = 0; overflow = 0; }

        @Override public String toString() {
            StringBuilder sb = new StringBuilder("{");
            for (int i = 0; i < size; i++) {
                if (i > 0) sb.append(',');
                sb.append(keys[i]).append(':').append(counts[i]);
            }
            if (overflow > 0) sb.append(",other:").append(overflow);
            return sb.append('}').toString();
        }
    }

    /** Extra per-window stats (diagnostics only); touched only under DELIVERY_LOCK. */
    static final class Window {
        final StatusCounts greenStatus = new StatusCounts();
        final StatusCounts redStatus = new StatusCounts();
        final StatusCounts irStatus = new StatusCounts();
        int redMin, redMax, irMin, irMax;
        long absDiffSum;
        int diffN;
        int prevGreen;
        boolean hasPrev;
        boolean any;

        Window() { reset(); }

        void reset() {
            greenStatus.reset();
            redStatus.reset();
            irStatus.reset();
            redMin = Integer.MAX_VALUE; redMax = Integer.MIN_VALUE;
            irMin = Integer.MAX_VALUE; irMax = Integer.MIN_VALUE;
            absDiffSum = 0;
            diffN = 0;
            hasPrev = false;
            any = false;
        }

        void add(PpgSample p) {
            any = true;
            greenStatus.add(p.greenStatus);
            redStatus.add(p.redStatus);
            irStatus.add(p.irStatus);
            if (p.redAdc < redMin) redMin = p.redAdc;
            if (p.redAdc > redMax) redMax = p.redAdc;
            if (p.irAdc < irMin) irMin = p.irAdc;
            if (p.irAdc > irMax) irMax = p.irAdc;
            if (hasPrev) {
                absDiffSum += Math.abs((long) p.greenAdc - prevGreen);
                diffN++;
            }
            prevGreen = p.greenAdc;
            hasPrev = true;
        }

        /** The extension appended to the stats line (leading space included). */
        String format() {
            if (!any) return "";
            return String.format(java.util.Locale.ROOT,
                    " gstat=%s red=[%d..%d] st=%s ir=[%d..%d] st=%s mad=%.2f",
                    greenStatus, redMin, redMax, redStatus, irMin, irMax, irStatus,
                    diffN == 0 ? 0.0 : (double) absDiffSum / diffN);
        }
    }

    /** The whole periodic line; the first fields keep the wording of earlier logs. */
    static String formatStats(int n, int min, int max, long sum, int bad, long lastRealAgoMs,
                              Window w) {
        return String.format(java.util.Locale.ROOT,
                "stats: n=%d min=%d max=%d mean=%.1f adc abnormal=%d/%d (last real %d ms ago)%s",
                n, min, max, (double) sum / n, bad, n, lastRealAgoMs, w.format());
    }

    private BpAdapter() {}

    /**
     * Called from the patched registerListener of sensor 28 in sl.g (common to measurement and
     * calibration). The original int result is discarded there, so unlike {@code EcgAdapter.start}
     * there is nothing to return.
     */
    public static void start(SemSensorListener listener, int sensorType) {
        if (sensorType != TYPE_BP) {
            log("start: ignoring sensor type " + sensorType);
            return;
        }
        sink = listener;
        // Under RETRY_LOCK so a green-only retry of the previous measurement cannot run in between: it
        // either finishes before (and its tracker is stopped here) or sees the new measurement and skips.
        final int gen;
        synchronized (RETRY_LOCK) {
            gen = measurement.incrementAndGet();
            stopTracker();
            // A standalone green-light test must not keep PPG_CONTINUOUS open beside this measurement;
            // its run ends as superseded (the BP-side probe below replaces it either way).
            GreenProbe.stop();
            // Set here, under the lock startStandaloneGreenProbe checks, so no standalone test can be
            // admitted between the stop above and this measurement taking the sensor.
            running.set(true);
        }
        // The apnea recording (SpO2Adapter) drives the same optical sensor with RED/IR selected, and
        // on its PPG_ON_DEMAND fallback even the same tracker of this app (the service keeps one
        // per appId and tracker type), so it steps aside while BP measures.
        yieldSpo2();
        everReal.set(false);
        synchronized (DELIVERY_LOCK) { resetStats(); }
        List<String> channels = channelsFor(armWireDump());
        Context ctx = appContext();
        log("start: sink=" + listener + " ctx=" + ctx);
        if (ctx == null) {
            trackerChannels = channels;
            startKeepalive();
            return;
        }
        synchronized (RETRY_LOCK) {
            openTracker(ctx, channels);
            // Under the lock with RELEASE_FOR_SPO2, which bumps the measurement: a release that ran
            // since this start began must not see the probe reopen PPG_CONTINUOUS after it.
            if (DIAGNOSTIC_CHANNELS.equals(channels) && measurement.get() == gen) GreenProbe.start(ctx);
            else GreenProbe.stop();
        }
        startKeepalive();
    }

    static void openTracker(Context ctx, List<String> channels) {
        trackerChannels = channels;
        PpgTracker created = null;
        try {
            created = new PpgTracker(ctx, channels, new Conn(measurement.get(), channels));
            created.setWireDump(true);
            tracker = created;
            created.start();
        } catch (Throwable t) {
            log("connect failed: " + t);
            tracker = null;
            // A half-started tracker may still arm and hold the PPG_ON_DEMAND key; stop it.
            if (created != null) try { created.stop(); } catch (Throwable ignored) {}
        }
    }

    /**
     * Measurement whose diagnostic tracker already claimed its green-only retry (guarded by RETRY_LOCK,
     * like the measurement change in start(), so a late callback cannot take a newer measurement's retry).
     */
    static int retriedMeasurement = -1;

    /**
     * Whether an error on the tracker with [channels] calls for one retry with green only. The
     * service's policy check is documented as independent of the channels (it skips with Health
     * Platform developer mode on), but the #42 watch refused the GREEN+RED+IR tracker with
     * SDK_POLICY_ERROR. Retrying with green alone tells the two causes apart in one log: green-only
     * accepted means the extra channels were refused, green-only refused means developer mode is off.
     */
    static boolean retryWithGreenOnly(HealthError error, List<String> channels) {
        return error == HealthError.SDK_POLICY_ERROR && DIAGNOSTIC_CHANNELS.equals(channels);
    }

    /**
     * [gen] and [channels] are those of the tracker that reported the error: an error from an earlier
     * measurement, or from a tracker released to the apnea recording, starts no retry.
     */
    static void onTrackerError(HealthError error, int gen, List<String> channels) {
        log("onError " + error);
        if (gen != measurement.get()) return;
        if (error == HealthError.SDK_POLICY_ERROR && GREEN_ONLY.equals(channels)) {
            log("SDK_POLICY_ERROR with green only: Health Platform developer mode is probably off");
            // Otherwise the calibration only times out (#83).
            if (running.get()) DevModeNotice.show(appContext(), "BP");
            return;
        }
        if (!running.get() || !retryWithGreenOnly(error, channels)) return;
        final Context ctx = appContext();
        if (ctx == null) return;
        synchronized (RETRY_LOCK) {
            if (gen != measurement.get() || retriedMeasurement == gen) return;
            retriedMeasurement = gen;
        }
        log("policy refused " + channels.toString().replace(" ", "") + "; retrying with green only");
        // Not on the binder thread that delivered the error: stopping and creating a tracker makes binder calls.
        new Thread(new Runnable() {
            @Override public void run() {
                synchronized (RETRY_LOCK) {
                    // Skip when this measurement stopped or a new one started meanwhile.
                    if (!running.get() || measurement.get() != gen) return;
                    stopTracker();
                    openTracker(ctx, GREEN_ONLY);
                }
            }
        }, "BpAdapter-green-retry").start();
    }

    /**
     * Starts the standalone green-light test (GreenProbeDriver) unless a BP measurement runs; null
     * then. Checked under RETRY_LOCK like start(), so a BP start either sees the run and supersedes
     * it, or this sees the measurement and refuses.
     */
    static GreenProbe.Run startStandaloneGreenProbe(Context ctx, GreenProbe.Run.Callback callback) {
        synchronized (RETRY_LOCK) {
            if (running.get()) return null;
            return GreenProbe.startStandalone(ctx, callback);
        }
    }

    /** The same for a run on several green paths at once (one run per source); null while BP runs. */
    static List<GreenProbe.Run> startStandaloneGreenProbe(Context ctx, List<GreenProbe.Source> sources,
            GreenProbe.Run.Callback callback) {
        synchronized (RETRY_LOCK) {
            if (running.get()) return null;
            return GreenProbe.startStandalone(ctx, sources, callback);
        }
    }

    /** Guards the green-only retry against a concurrent stop(), which stops the tracker under it. */
    private static final Object RETRY_LOCK = new Object();
    /** Incremented by every start(), so a retry scheduled for an earlier measurement does nothing. */
    static final AtomicInteger measurement = new AtomicInteger();

    /** Called from WatchOverrides.unregisterListener for sensor 28 (sl.i). */
    public static void stop(SemSensorListener listener, int sensorType) {
        if (sensorType != TYPE_BP) return;
        log("stop");
        running.set(false);
        PpgWireDump.disarm();
        stopKeepalive();
        synchronized (RETRY_LOCK) { stopTracker(); }
        GreenProbe.stop();
        sink = null;
        reclaimSpo2();
    }

    /**
     * Run by SpO2Adapter when its safety bound takes the PPG hardware back from a BP session that
     * never stopped: stops our tracker, so it gives back the PPG_ON_DEMAND key the recording's
     * tracker waits for. Does not call back into SpO2Adapter.
     */
    static final Runnable RELEASE_FOR_SPO2 = new Runnable() {
        @Override public void run() {
            log("PPG tracker taken back by the apnea recording (safety bound); stopping ours");
            // The recording's red/IR tracker feeds the same parser: a leftover BP dump budget must not log its samples.
            PpgWireDump.disarm();
            // Bumping the measurement also cancels a pending green-only retry, which would take the sensor back.
            synchronized (RETRY_LOCK) {
                measurement.incrementAndGet();
                stopTracker();
                // The recording runs on PPG_CONTINUOUS, which the probe also opens.
                GreenProbe.stop();
            }
        }
    };

    static void yieldSpo2() {
        try {
            SpO2Adapter.yieldPpg(SPO2_YIELD_NAME, RELEASE_FOR_SPO2);
        } catch (Throwable t) {
            log("SpO2 yield failed: " + t);
        }
    }

    static void reclaimSpo2() {
        try {
            SpO2Adapter.reclaimPpg(SPO2_YIELD_NAME);
        } catch (Throwable t) {
            log("SpO2 reclaim failed: " + t);
        }
    }

    static void stopTracker() {
        PpgTracker t = tracker;
        tracker = null;
        if (t != null) {
            try { t.stop(); } catch (Throwable ignored) {}
        }
    }

    // ---------------------------------------------------------------- service events

    static final class Conn implements PpgTracker.Listener {
        private final int gen;
        private final List<String> channels;

        Conn(int gen, List<String> channels) {
            this.gen = gen;
            this.channels = channels;
        }

        @Override public void onArmed() {
            PpgTracker t = tracker;
            log("tracker armed: " + (t == null ? null : t.trackerType()) + " "
                    + trackerChannels.toString().replace(" ", ""));
        }

        @Override public void onUnsupported() {
            log("PPG_ON_DEMAND not supported by the health service");
        }

        @Override public void onConnectionFailed(String reason) {
            log("onConnectionFailed " + reason);
        }

        @Override public void onConnectionEnded() {
            log("onConnectionEnded");
        }

        @Override public void onError(HealthError error) {
            onTrackerError(error, gen, channels);
        }

        @Override public void onBatch(PpgBatch batch) {
            if (!running.get() || sink == null || batch == null || batch.samples.length == 0) return;
            synchronized (DELIVERY_LOCK) { deliverBatch(batch); }
        }

        private void deliverBatch(PpgBatch batch) {
            lastRealMs = SystemClock.elapsedRealtime();
            everReal.set(true);
            PpgSample[] points = batch.samples;
            int n = points.length;
            for (int i = 0; i < n; i++) {
                int adc = points[i].greenAdc;
                if (!points[i].isGreenNormal()) statBad++;
                statN++;
                if (adc < statMin) statMin = adc;
                if (adc > statMax) statMax = adc;
                statSum += adc;
                win.add(points[i]);
                deliver(adc);
            }
            statBatches++;
            if (statBatches % 100 == 0 && statN > 0) {
                log(formatStats(statN, statMin, statMax, statSum, statBad,
                        lastRealMs == 0L ? -1L : SystemClock.elapsedRealtime() - lastRealMs, win));
                resetStats();
            }
        }
    }

    /** Emits one event per sample: the BP case of pl reads exactly one green_raw per event. */
    static void deliver(int greenAdc) {
        SemSensorListener l = sink;
        if (l == null || !running.get()) return;
        try {
            Bundle b = new Bundle();
            b.putInt(GREEN_RAW_KEY, greenAdc);
            // The other keys of the vendor event (agc_*, acc_*, accuracy) are never read by the
            // patched SHM (only getGreenRaw is called) and Bundle getters default to 0 anyway.
            SemBpManualSensorEvent ev = new SemBpManualSensorEvent(TYPE_BP, b);
            l.onEventChanged(ev);
        } catch (Throwable t) {
            if (t instanceof LinkageError && hiddenApiCauseLogged.compareAndSet(false, true)) {
                log("deliver failed: hidden-API enforcement on One UI 8 Watch denies the"
                        + " SemBpManualSensorEvent constructor to this app (" + t + ")");
            } else {
                log("deliver failed: " + t);
            }
        }
    }

    // --------------------------------------------------------------- keepalive

    static void startKeepalive() {
        stopKeepalive();
        keepalive = Executors.newSingleThreadScheduledExecutor();
        keepalive.scheduleWithFixedDelay(new Runnable() {
            @Override public void run() {
                try {
                    if (!running.get()) return;
                    if (everReal.get()) return; // real data already flowing: do not synthesise
                    synchronized (DELIVERY_LOCK) {
                        if (everReal.get()) return;
                        deliver(0); // flatline: keeps the pipeline fed, no pulse to misread
                    }
                } catch (Throwable ignored) {}
            }
        }, 100L, 100L, TimeUnit.MILLISECONDS);
    }

    static void stopKeepalive() {
        ScheduledExecutorService k = keepalive;
        keepalive = null;
        if (k != null) {
            try { k.shutdownNow(); } catch (Throwable ignored) {}
        }
    }

    // ------------------------------------------------------------------ utils

    static void resetStats() {
        statBatches = 0;
        statN = 0;
        statBad = 0;
        statMin = Integer.MAX_VALUE;
        statMax = Integer.MIN_VALUE;
        statSum = 0;
        win.reset();
    }

    static Context appContext() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = at.getMethod("currentApplication").invoke(null);
            return app instanceof Context ? (Context) app : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Arms the raw PPG dump only when the developer property is {@code 1}; read once per start. */
    /** Arms the wire dump when the property is "1", otherwise disarms it; returns whether it is armed. */
    static boolean armWireDump() {
        if ("1".equals(SysProp.get(PPG_DUMP_PROP))) {
            PpgWireDump.arm(WIRE_DUMP_POINTS);
            log("ppg wire dump armed (" + PPG_DUMP_PROP + "=1)");
            return true;
        }
        PpgWireDump.disarm();
        return false;
    }

    /**
     * LED channels the BP tracker requests. Normally only green, the one the estimator reads. With the
     * diagnostic dump armed, red and IR are requested too: the estimator still gets green only, but the
     * stats and wire lines then show whether the service drives any LED for this app at all, which
     * tells a green-channel problem (#42: green status -1 on every sample) from a tracker that runs no LED.
     */
    static List<String> channelsFor(boolean diagnostic) {
        return diagnostic ? DIAGNOSTIC_CHANNELS : GREEN_ONLY;
    }

    static final List<String> GREEN_ONLY = Collections.singletonList(ServiceProtocol.PPG_TYPE_GREEN);
    static final List<String> DIAGNOSTIC_CHANNELS = Collections.unmodifiableList(Arrays.asList(
            ServiceProtocol.PPG_TYPE_GREEN, ServiceProtocol.PPG_TYPE_RED, ServiceProtocol.PPG_TYPE_IR));
    /** Channels of the current tracker, for the "tracker armed" line. */
    static volatile List<String> trackerChannels = GREEN_ONLY;

    static void log(String s) {
        android.util.Log.i(TAG, s);
    }
}
