package shminterop.shmbridge.watch;

import java.util.ArrayList;
import java.util.List;

/**
 * One recorded workout: the samples and totals that {@link WorkoutService} receives from Health
 * Services, and the summary computed from them. Pure Java (no Android types) so it is unit-tested on
 * the host; persistence is {@link WorkoutStore} + {@link WorkoutCodec}.
 *
 * <p>All times are wall-clock milliseconds since the epoch. Health Services stamps its data points
 * with the time since boot; {@link #bootEpochMs} and {@link #wallClockMs} convert them.</p>
 *
 * <p>Series are append-only and strictly increasing in time: a sample that is not newer than the
 * last one of its series is dropped (Health Services may deliver a data point again after a flush
 * or a resume). Cumulative totals keep the latest reported value. Values that are not reported are
 * {@code NaN}. Not thread-safe: the service uses it from one thread.</p>
 */
final class WorkoutSession {

    static final int SCHEMA_VERSION = 1;
    static final String IN_PROGRESS = "in_progress";
    static final String FINISHED = "finished";

    static final String END_USER = "user";
    static final String END_AUTO = "auto";
    static final String END_RECOVERED = "recovered";

    /** Plausible heart-rate range; anything else is a sensor glitch and is dropped. */
    static final double HR_MIN = 20, HR_MAX = 300;

    final String id;
    final String sport;
    final long startMs;
    String status = IN_PROGRESS;
    /** 0 while in progress. */
    long endMs;
    String endReason;
    /** Last time the session was written to disk. */
    long updatedMs;
    /** Whether GPS recording was requested for this session. */
    boolean gps;
    /** What was missing or unsupported, e.g. {@code location_permission_missing}. */
    final List<String> flags = new ArrayList<>();

    // Series: {t, value...}.
    final List<double[]> hr = new ArrayList<>();        // {t, bpm}
    final List<double[]> loc = new ArrayList<>();       // {t, lat, lon, alt, accuracy}
    final List<double[]> speed = new ArrayList<>();     // {t, m/s}
    // Pause intervals {start, end}; end 0 while the pause is open.
    final List<long[]> pauses = new ArrayList<>();

    double distanceM = Double.NaN;
    double caloriesKcal = Double.NaN;
    double steps = Double.NaN;
    double elevGainM = Double.NaN;
    double elevLossM = Double.NaN;
    double altMin = Double.NaN;
    double altMax = Double.NaN;

    /** Latest (wall-clock time, active duration) pair reported by Health Services, or 0 / 0. */
    long checkpointAtMs;
    long checkpointActiveMs;

    WorkoutSession(String id, String sport, long startMs) {
        this.id = id;
        this.sport = sport;
        this.startMs = startMs;
    }

    // ------------------------------------------------------------------ clock conversion

    /**
     * Wall-clock time of the last boot, from one reading of both clocks. Health Services
     * durations "from boot" use the elapsed-realtime clock, which keeps running in deep sleep.
     */
    static long bootEpochMs(long wallNowMs, long elapsedRealtimeMs) {
        return wallNowMs - elapsedRealtimeMs;
    }

    /** Wall-clock time of a data point stamped {@code durationFromBootMs} after boot. */
    static long wallClockMs(long bootEpochMs, long durationFromBootMs) {
        return bootEpochMs + durationFromBootMs;
    }

    // ------------------------------------------------------------------ samples

    boolean addHeartRate(long t, double bpm) {
        if (!(bpm >= HR_MIN && bpm <= HR_MAX)) return false;
        return append(hr, new double[] {t, bpm});
    }

    /** Altitude and accuracy are NaN when unknown; they do not reject the point. */
    boolean addLocation(long t, double lat, double lon, double alt, double accuracyM) {
        if (!(lat >= -90 && lat <= 90 && lon >= -180 && lon <= 180)) return false;
        if (!append(loc, new double[] {t, lat, lon, alt, accuracyM})) return false;
        addAltitude(alt);
        return true;
    }

    boolean addSpeed(long t, double mps) {
        if (!(mps >= 0 && mps < 100)) return false;
        return append(speed, new double[] {t, mps});
    }

    /** Barometric or GPS altitude (metres): only extends the min / max. */
    void addAltitude(double alt) {
        if (Double.isNaN(alt) || Double.isInfinite(alt)) return;
        if (Double.isNaN(altMin) || alt < altMin) altMin = alt;
        if (Double.isNaN(altMax) || alt > altMax) altMax = alt;
    }

    private static boolean append(List<double[]> series, double[] p) {
        if (!series.isEmpty() && series.get(series.size() - 1)[0] >= p[0]) return false;
        series.add(p);
        return true;
    }

    // ------------------------------------------------------------------ cumulative totals

    void setDistanceM(double v) { if (valid(v)) distanceM = v; }
    void setCaloriesKcal(double v) { if (valid(v)) caloriesKcal = v; }
    void setSteps(double v) { if (valid(v)) steps = v; }
    void setElevationGainM(double v) { if (valid(v)) elevGainM = v; }
    void setElevationLossM(double v) { if (valid(v)) elevLossM = v; }

    private static boolean valid(double v) { return !Double.isNaN(v) && !Double.isInfinite(v) && v >= 0; }

    // ------------------------------------------------------------------ pauses and active time

    boolean isPaused() {
        return !pauses.isEmpty() && pauses.get(pauses.size() - 1)[1] == 0;
    }

    /** Health Services reported a (user or automatic) pause at {@code t}. A second call is ignored. */
    void onPaused(long t) {
        if (!isPaused()) pauses.add(new long[] {t, 0});
    }

    void onResumed(long t) {
        if (isPaused()) pauses.get(pauses.size() - 1)[1] = Math.max(t, pauses.get(pauses.size() - 1)[0]);
    }

    /**
     * The active duration Health Services reports with each update, valid at wall-clock {@code atMs}.
     * It is authoritative: later active time is added to it, minus the pauses after it.
     */
    void setActiveCheckpoint(long atMs, long activeMs) {
        if (atMs > 0 && activeMs >= 0 && atMs >= checkpointAtMs) {
            checkpointAtMs = atMs;
            checkpointActiveMs = activeMs;
        }
    }

    /** Milliseconds of [from, to] that lie inside a pause (an open pause lasts until {@code to}). */
    private long pausedOverlap(long from, long to) {
        long sum = 0;
        for (long[] p : pauses) {
            long ps = Math.max(p[0], from);
            long pe = Math.min(p[1] == 0 ? to : p[1], to);
            if (pe > ps) sum += pe - ps;
        }
        return sum;
    }

    /** Active (unpaused) milliseconds up to {@code endMs}, or up to {@code nowMs} while in progress. */
    long activeMs(long nowMs) {
        long end = status.equals(FINISHED) ? endMs : nowMs;
        if (checkpointAtMs > 0 && checkpointAtMs <= end) {
            return checkpointActiveMs + Math.max(0, end - checkpointAtMs - pausedOverlap(checkpointAtMs, end));
        }
        return Math.max(0, end - startMs - pausedOverlap(startMs, end));
    }

    // ------------------------------------------------------------------ lifecycle

    /** Latest sample or checkpoint time; {@code startMs} when there is none. */
    long lastActivityMs() {
        long t = Math.max(startMs, Math.max(checkpointAtMs, updatedMs));
        for (List<double[]> s : java.util.Arrays.asList(hr, loc, speed)) {
            if (!s.isEmpty()) t = Math.max(t, (long) s.get(s.size() - 1)[0]);
        }
        return t;
    }

    /** Closes the session: an open pause ends with it. A finished session is not changed again. */
    void finish(long end, String reason) {
        if (status.equals(FINISHED)) return;
        endMs = Math.max(end, startMs);
        endReason = reason;
        onResumed(endMs);
        status = FINISHED;
    }

    void note(String flag) {
        if (!flags.contains(flag)) flags.add(flag);
    }

    // ------------------------------------------------------------------ summary

    static final class Summary {
        long startMs, endMs, activeMs;
        /** NaN when the series was not recorded. */
        double distanceM = Double.NaN, caloriesKcal = Double.NaN, steps = Double.NaN;
        double hrMean = Double.NaN, hrMax = Double.NaN, hrMin = Double.NaN;
        double speedMean = Double.NaN, speedMax = Double.NaN;
        double altMin = Double.NaN, altMax = Double.NaN;
        double elevGainM = Double.NaN, elevLossM = Double.NaN;
        int hrCount, locCount;
    }

    /**
     * Summary of what is recorded so far. Mean speed is distance over active time when both are known
     * (the usual definition), else the mean of the speed samples; maximum speed is the largest sample.
     */
    Summary summary(long nowMs) {
        Summary s = new Summary();
        s.startMs = startMs;
        s.endMs = status.equals(FINISHED) ? endMs : nowMs;
        s.activeMs = activeMs(nowMs);
        s.distanceM = distanceM;
        s.caloriesKcal = caloriesKcal;
        s.steps = steps;
        s.elevGainM = elevGainM;
        s.elevLossM = elevLossM;
        s.altMin = altMin;
        s.altMax = altMax;
        s.hrCount = hr.size();
        s.locCount = loc.size();
        if (!hr.isEmpty()) {
            double sum = 0, min = Double.MAX_VALUE, max = -Double.MAX_VALUE;
            for (double[] p : hr) { sum += p[1]; min = Math.min(min, p[1]); max = Math.max(max, p[1]); }
            s.hrMean = sum / hr.size();
            s.hrMin = min;
            s.hrMax = max;
        }
        if (!speed.isEmpty()) {
            double sum = 0, max = 0;
            for (double[] p : speed) { sum += p[1]; max = Math.max(max, p[1]); }
            s.speedMean = sum / speed.size();
            s.speedMax = max;
        }
        if (!Double.isNaN(distanceM) && s.activeMs > 0) s.speedMean = distanceM / (s.activeMs / 1000.0);
        return s;
    }
}
