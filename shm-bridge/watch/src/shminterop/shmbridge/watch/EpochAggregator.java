package shminterop.shmbridge.watch;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Pure Java (no Android) aggregation of raw watch sensor readings into minute epochs
 * (contract: docs/shealth-local-sync.md, "Watch: collection"). Thread-safe.
 *
 * <p>Readings arrive with wall-clock timestamps in milliseconds (the caller converts the sensor's
 * {@code elapsedRealtimeNanos} base). A reading is attributed to the minute
 * {@code floor(ms / 60000)}; readings for an already sealed minute are attributed to the oldest
 * unsealed minute instead, so a sealed epoch is never produced twice.</p>
 */
public final class EpochAggregator {

    public static final long MINUTE_MS = 60000L;
    /** A minute is sealed once it ended more than this long ago. */
    public static final long SEAL_DELAY_MS = 2 * MINUTE_MS;
    public static final int HR_MAX = 250;
    static final double GRAVITY = 9.80665;
    static final double ACTIVITY_DEADBAND = 0.05;

    /** One sealed minute. {@code a} is -1 when the accelerometer was off, {@code w} is -1 when unknown. */
    public static final class Epoch {
        public final long m;
        public final int s, h, hn, hl, hh, a, w;

        public Epoch(long m, int s, int h, int hn, int hl, int hh, int a, int w) {
            this.m = m; this.s = s; this.h = h; this.hn = hn; this.hl = hl; this.hh = hh;
            this.a = a; this.w = w;
        }

        @Override public boolean equals(Object o) {
            if (!(o instanceof Epoch)) return false;
            Epoch e = (Epoch) o;
            return m == e.m && s == e.s && h == e.h && hn == e.hn && hl == e.hl && hh == e.hh
                    && a == e.a && w == e.w;
        }

        @Override public int hashCode() { return Long.hashCode(m) * 31 + s; }

        @Override public String toString() {
            return "[" + m + "," + s + "," + h + "," + hn + "," + hl + "," + hh + "," + a + "," + w + "]";
        }
    }

    private static final class Bucket {
        int steps;
        long hrSum;
        int hrN, hrMin = Integer.MAX_VALUE, hrMax;
        double activity;
    }

    private final TreeMap<Long, Bucket> buckets = new TreeMap<>();
    /** Accelerometer on-spans [start, end) in ms; end = Long.MAX_VALUE while open. */
    private final List<long[]> spans = new ArrayList<>();
    /** Wear changes {ts, state} sorted by ts (state 1 on wrist, 0 off). */
    private final List<long[]> wear = new ArrayList<>();
    private boolean hasLast;
    private long lastCount, lastCountTs;
    /** Minutes below this are sealed. */
    private long sealedUpTo;

    // ------------------------------------------------------------------ inputs

    /** Cumulative step counter reading. A value below the previous one is a reset: new baseline, no steps. */
    public synchronized void onStepCounter(long tsMs, long count) {
        if (hasLast && count >= lastCount && count - lastCount > 0) {
            bucket(tsMs).steps += (int) Math.min(Integer.MAX_VALUE, count - lastCount);
        }
        hasLast = true;
        lastCount = count;
        lastCountTs = tsMs;
    }

    /** Heart rate sample; {@code reliable} false (no contact / unreliable accuracy) or an invalid bpm is dropped. */
    public synchronized void onHeartRate(long tsMs, float bpm, boolean reliable) {
        if (!reliable || !(bpm > 0) || bpm > HR_MAX) return;
        int v = Math.round(bpm);
        Bucket b = bucket(tsMs);
        b.hrSum += v;
        b.hrN++;
        if (v < b.hrMin) b.hrMin = v;
        if (v > b.hrMax) b.hrMax = v;
    }

    /** Accelerometer sample (m/s^2). Only counted inside an on-span (see {@link #setAccelerometer}). */
    public synchronized void onAccel(long tsMs, float x, float y, float z) {
        double mag = Math.sqrt((double) x * x + (double) y * y + (double) z * z);
        double d = Math.abs(mag - GRAVITY) - ACTIVITY_DEADBAND;
        if (d > 0) bucket(tsMs).activity += d * 1000.0;
        else bucket(tsMs);
    }

    /** Accelerometer turned on or off at {@code tsMs}; minutes with no on-time get {@code a = -1}. */
    public synchronized void setAccelerometer(long tsMs, boolean on) {
        long[] open = spans.isEmpty() ? null : spans.get(spans.size() - 1);
        boolean isOpen = open != null && open[1] == Long.MAX_VALUE;
        if (on && !isOpen) spans.add(new long[]{tsMs, Long.MAX_VALUE});
        else if (!on && isOpen) open[1] = Math.max(open[0], tsMs);
    }

    /** Wear state change (offbody detector). */
    public synchronized void onWear(long tsMs, boolean onWrist) {
        int i = wear.size();
        while (i > 0 && wear.get(i - 1)[0] > tsMs) i--;
        wear.add(i, new long[]{tsMs, onWrist ? 1 : 0});
        bucket(tsMs); // the change itself is reported even if nothing else happened that minute
    }

    // ------------------------------------------------------------------ sealing

    /** Returns (and forgets) every epoch whose minute ended more than 2 minutes before {@code nowMs}, oldest first. */
    public synchronized List<Epoch> seal(long nowMs) {
        long cutoff = Math.floorDiv(nowMs - SEAL_DELAY_MS, MINUTE_MS);
        List<Epoch> out = new ArrayList<>();
        if (cutoff <= sealedUpTo && buckets.isEmpty()) return out;
        TreeSet<Long> mins = new TreeSet<>();
        for (Long k : buckets.keySet()) if (k < cutoff) mins.add(k);
        for (long[] sp : spans) {
            long from = Math.max(Math.floorDiv(sp[0], MINUTE_MS), sealedUpTo);
            long to = sp[1] == Long.MAX_VALUE ? cutoff - 1
                    : Math.min(Math.floorDiv(sp[1] - 1, MINUTE_MS), cutoff - 1);
            for (long m = from; m <= to; m++) mins.add(m);
        }
        for (long m : mins) {
            Bucket b = buckets.get(m);
            boolean accelOn = accelOn(m);
            if (b == null && !accelOn) continue;
            if (b == null) b = new Bucket();
            int h = b.hrN == 0 ? 0 : (int) Math.round((double) b.hrSum / b.hrN * 10.0);
            int a = accelOn ? (int) Math.min(Integer.MAX_VALUE, Math.round(b.activity)) : -1;
            out.add(new Epoch(m, b.steps, h, b.hrN, b.hrN == 0 ? 0 : b.hrMin, b.hrN == 0 ? 0 : b.hrMax,
                    a, wearAt(m)));
        }
        // Forget sealed state.
        buckets.headMap(cutoff, false).clear();
        if (cutoff > sealedUpTo) sealedUpTo = cutoff;
        long boundary = sealedUpTo * MINUTE_MS;
        for (int i = spans.size() - 1; i >= 0; i--) {
            if (spans.get(i)[1] != Long.MAX_VALUE && spans.get(i)[1] <= boundary) spans.remove(i);
        }
        int keepFrom = 0;
        for (int i = 0; i < wear.size(); i++) if (wear.get(i)[0] < boundary) keepFrom = i;
        for (int i = 0; i < keepFrom; i++) wear.remove(0);
        return out;
    }

    /** Minute (inclusive) below which everything is sealed. */
    public synchronized long sealedUpTo() { return sealedUpTo; }

    // ------------------------------------------------------------------ persisted state

    /** Minimal state to survive a process restart: last step counter value and time, sealed boundary. */
    public synchronized String saveState() {
        if (!hasLast) return "{}";
        return "{\"c\":" + lastCount + ",\"t\":" + lastCountTs + ",\"u\":" + sealedUpTo + "}";
    }

    /** Restores {@link #saveState}; garbage or an empty string leaves the aggregator without baseline. */
    public synchronized void restoreState(String json) {
        if (json == null) return;
        long c = numField(json, "c", Long.MIN_VALUE);
        if (c == Long.MIN_VALUE) return;
        hasLast = true;
        lastCount = c;
        lastCountTs = numField(json, "t", 0);
        sealedUpTo = Math.max(sealedUpTo, numField(json, "u", 0));
    }

    // ------------------------------------------------------------------ internals

    private Bucket bucket(long tsMs) {
        long m = Math.max(Math.floorDiv(tsMs, MINUTE_MS), sealedUpTo);
        Bucket b = buckets.get(m);
        if (b == null) {
            b = new Bucket();
            buckets.put(m, b);
        }
        return b;
    }

    private boolean accelOn(long minute) {
        long s = minute * MINUTE_MS, e = s + MINUTE_MS;
        for (long[] sp : spans) if (sp[0] < e && sp[1] > s) return true;
        return false;
    }

    private int wearAt(long minute) {
        long end = (minute + 1) * MINUTE_MS;
        int state = -1;
        for (long[] w : wear) {
            if (w[0] >= end) break;
            state = (int) w[1];
        }
        return state;
    }

    /** Reads {@code "key":<integer>} from a flat JSON object; {@code def} if absent. */
    static long numField(String json, String key, long def) {
        int i = json.indexOf("\"" + key + "\"");
        if (i < 0) return def;
        i = json.indexOf(':', i);
        if (i < 0) return def;
        i++;
        while (i < json.length() && json.charAt(i) == ' ') i++;
        int j = i;
        if (j < json.length() && json.charAt(j) == '-') j++;
        while (j < json.length() && Character.isDigit(json.charAt(j))) j++;
        if (j == i || (j == i + 1 && json.charAt(i) == '-')) return def;
        try { return Long.parseLong(json.substring(i, j)); } catch (NumberFormatException e) { return def; }
    }
}
