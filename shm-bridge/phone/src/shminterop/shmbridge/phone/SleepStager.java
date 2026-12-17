package shminterop.shmbridge.phone;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.TimeZone;
import java.util.function.LongUnaryOperator;

/**
 * Actigraphy + heart-rate sleep staging (docs/shealth-local-sync.md, "Sleep staging"). Pure
 * Java and deterministic. It is a heuristic, not a clinical algorithm and not Samsung's model.
 *
 * <p>Input: minute epochs (any order, duplicates: the last one of a minute wins). Minutes without
 * an epoch count like minutes with the accelerometer off. The per-night median that normalises the
 * activity counts is the median of all non-zero counts in the input. Output: sessions whose stages
 * cover {@code [startMs, endMs)} contiguously.</p>
 *
 * <p>Choices where the document leaves room: percentiles use linear interpolation; windows are 5
 * minutes from the session start (the last one may be shorter); a window needs 2 minutes with
 * heart rate to be staged DEEP/REM; "activity" in a window means minutes with {@code a > 0}; a nap
 * (30..59 min) is kept when it starts and ends between 10:00 and 20:00 local time; when a cap is
 * exceeded, the weakest windows are those with the smallest combined margin (bpm) to the
 * thresholds, the later ones first on ties.</p>
 */
final class SleepStager {

    enum Stage { AWAKE, LIGHT, DEEP, REM }

    static final class Span {
        final long startMs, endMs;
        final Stage stage;

        Span(long startMs, long endMs, Stage stage) {
            this.startMs = startMs; this.endMs = endMs; this.stage = stage;
        }

        @Override public String toString() { return stage + "[" + startMs / 60000 + "," + endMs / 60000 + ")"; }
    }

    static final class Session {
        final long startMs, endMs;
        final List<Span> stages;

        Session(long startMs, long endMs, List<Span> stages) {
            this.startMs = startMs; this.endMs = endMs; this.stages = stages;
        }
    }

    static final long MIN_MS = 60_000L;
    static final double[] WEIGHTS = {0.04, 0.04, 0.20, 0.30, 1.00, 0.30, 0.20};  // k = -4..2
    static final int MERGE_GAP_MIN = 20;
    static final int MIN_SESSION_MIN = 60;
    static final int MIN_NAP_MIN = 30;
    static final int OFF_BRIDGE_MIN = 10;
    static final int WINDOW_MIN = 5;
    static final double DEEP_MAX_FRACTION = 0.25, REM_MAX_FRACTION = 0.30;

    private final LongUnaryOperator tzOffsetMs;

    SleepStager() {
        this(ms -> TimeZone.getDefault().getOffset(ms));
    }

    /** @param tzOffsetMs UTC offset in ms of the local time zone at a given unix time in ms */
    SleepStager(LongUnaryOperator tzOffsetMs) {
        this.tzOffsetMs = tzOffsetMs;
    }

    List<Session> stage(List<Epoch> input) {
        List<Session> out = new ArrayList<>();
        if (input.isEmpty()) return out;
        long first = Long.MAX_VALUE, last = Long.MIN_VALUE;
        for (Epoch e : input) { first = Math.min(first, e.m); last = Math.max(last, e.m); }
        int n = (int) (last - first + 1);
        Epoch[] ep = new Epoch[n];
        for (Epoch e : input) ep[(int) (e.m - first)] = e;

        boolean[] wake = scoreWake(ep);
        // sessions (indexes into ep)
        int i = 0;
        while (i < n) {
            if (wake[i]) { i++; continue; }
            int st = i, end = i;  // end = last sleep minute
            int j = i + 1;
            while (j < n) {
                if (!wake[j]) { end = j; j++; continue; }
                int k = j;
                while (k < n && wake[k]) k++;
                if (k < n && k - j < MERGE_GAP_MIN) { j = k; continue; }
                break;
            }
            i = Math.max(j, end + 1);
            int dur = end + 1 - st;
            if (!keep(first + st, first + end + 1, dur)) continue;
            out.add(new Session((first + st) * MIN_MS, (first + end + 1) * MIN_MS,
                    stages(ep, wake, st, end + 1, first)));
        }
        return out;
    }

    private boolean keep(long startMin, long endMin, int dur) {
        if (dur >= MIN_SESSION_MIN) return true;
        if (dur < MIN_NAP_MIN) return false;
        int sm = minuteOfDay(startMin), em = minuteOfDay(endMin);
        return sm >= 10 * 60 && em <= 20 * 60 && em > sm;
    }

    private int minuteOfDay(long unixMin) {
        long local = unixMin * MIN_MS + tzOffsetMs.applyAsLong(unixMin * MIN_MS);
        return (int) Math.floorMod(local / MIN_MS, 1440L);
    }

    // ------------------------------------------------------------ sleep/wake

    private static boolean[] scoreWake(Epoch[] ep) {
        int n = ep.length;
        List<Integer> nz = new ArrayList<>();
        for (Epoch e : ep) if (e != null && e.a > 0) nz.add(e.a);
        double med = 1;
        if (!nz.isEmpty()) {
            Collections.sort(nz);
            med = nz.get(nz.size() / 2);
        }
        boolean[] wake = new boolean[n];
        boolean[] unknown = new boolean[n];
        boolean[] sleepKnown = new boolean[n];
        for (int i = 0; i < n; i++) {
            Epoch e = ep[i];
            if (e == null) { unknown[i] = true; continue; }
            if (e.s > 0 || e.w == 0) { wake[i] = true; continue; }
            if (e.a < 0) { unknown[i] = true; continue; }
            double d = 0;
            for (int k = -4; k <= 2; k++) {
                int q = i + k;
                if (q < 0 || q >= n || ep[q] == null || ep[q].a <= 0) continue;
                d += WEIGHTS[k + 4] * (ep[q].a / med);
            }
            wake[i] = d >= 1.0;
            sleepKnown[i] = !wake[i];
        }
        for (int i = 0; i < n; ) {
            if (!unknown[i]) { i++; continue; }
            int j = i;
            while (j < n && unknown[j]) j++;  // run [i, j)
            int p = i - 1;
            while (p >= 0 && !sleepKnown[p]) p--;
            int q = j;
            while (q < n && !sleepKnown[q]) q++;
            boolean sleep = p >= 0 && q < n && q - p < OFF_BRIDGE_MIN;
            for (int k = i; k < j; k++) wake[k] = !sleep;
            i = j;
        }
        return wake;
    }

    // ------------------------------------------------------------ stages

    private static List<Span> stages(Epoch[] ep, boolean[] wake, int st, int end, long base) {
        int len = end - st;
        double[] hr = new double[len];
        List<Double> all = new ArrayList<>();
        for (int i = 0; i < len; i++) {
            Epoch e = ep[st + i];
            hr[i] = e != null && e.hn > 0 && e.h > 0 ? e.h / 10.0 : Double.NaN;
            if (!Double.isNaN(hr[i])) all.add(hr[i]);
        }
        Collections.sort(all);
        double med = all.isEmpty() ? 0 : percentile(all, 0.5);
        double p25 = all.isEmpty() ? 0 : percentile(all, 0.25);

        int nw = (len + WINDOW_MIN - 1) / WINDOW_MIN;
        int[] wStart = new int[nw], wLen = new int[nw];
        double[] hw = new double[nw], sw = new double[nw];
        boolean[] valid = new boolean[nw];
        int[] wakeMin = new int[nw], actMin = new int[nw];
        List<Double> sws = new ArrayList<>();
        for (int w = 0; w < nw; w++) {
            wStart[w] = w * WINDOW_MIN;
            wLen[w] = Math.min(WINDOW_MIN, len - wStart[w]);
            double sum = 0;
            int cnt = 0;
            for (int i = wStart[w]; i < wStart[w] + wLen[w]; i++) {
                if (wake[st + i]) wakeMin[w]++;
                Epoch e = ep[st + i];
                if (e != null && e.a > 0) actMin[w]++;
                if (!Double.isNaN(hr[i])) { sum += hr[i]; cnt++; }
            }
            if (cnt >= 2) {
                valid[w] = true;
                hw[w] = sum / cnt;
                double v = 0;
                for (int i = wStart[w]; i < wStart[w] + wLen[w]; i++) {
                    if (!Double.isNaN(hr[i])) v += (hr[i] - hw[w]) * (hr[i] - hw[w]);
                }
                sw[w] = Math.sqrt(v / cnt);
                sws.add(sw[w]);
            }
        }
        Collections.sort(sws);
        double lowT = sws.isEmpty() ? 0 : percentile(sws, 1.0 / 3), highT = sws.isEmpty() ? 0 : percentile(sws, 2.0 / 3);

        Stage[] sg = new Stage[nw];
        double[] deepMargin = new double[nw], remMargin = new double[nw];
        for (int w = 0; w < nw; w++) {
            if (valid[w]) {
                deepMargin[w] = (p25 - hw[w]) + (lowT - sw[w]);
                remMargin[w] = (hw[w] - med) + (sw[w] - highT);
            } else {
                deepMargin[w] = remMargin[w] = Double.NEGATIVE_INFINITY;
            }
            if (wakeMin[w] >= 2) sg[w] = Stage.AWAKE;
            else if (valid[w] && hw[w] <= p25 && sw[w] <= lowT && actMin[w] == 0
                    && wStart[w] < 0.6 * len) sg[w] = Stage.DEEP;
            else if (valid[w] && hw[w] >= med && sw[w] >= highT && actMin[w] <= 1
                    && wStart[w] >= 60) sg[w] = Stage.REM;
            else sg[w] = Stage.LIGHT;
        }
        smooth(sg, wLen);
        cap(sg, wLen, deepMargin, Stage.DEEP, DEEP_MAX_FRACTION * len);
        cap(sg, wLen, remMargin, Stage.REM, REM_MAX_FRACTION * len);

        List<Span> spans = new ArrayList<>();
        for (int w = 0; w < nw; w++) {
            long s0 = (base + st + wStart[w]) * MIN_MS, e0 = s0 + wLen[w] * MIN_MS;
            Span prev = spans.isEmpty() ? null : spans.get(spans.size() - 1);
            if (prev != null && prev.stage == sg[w]) {
                spans.set(spans.size() - 1, new Span(prev.startMs, e0, sg[w]));
            } else {
                spans.add(new Span(s0, e0, sg[w]));
            }
        }
        return spans;
    }

    private static int minLen(Stage s) {
        return s == Stage.AWAKE ? 5 : s == Stage.LIGHT ? 0 : 10;
    }

    /** Segments shorter than the minimum take the stage of the longer neighbour. */
    static void smooth(Stage[] sg, int[] wLen) {
        while (true) {
            // segments as [firstWindow, endWindow)
            List<int[]> segs = new ArrayList<>();
            for (int w = 0; w < sg.length; ) {
                int e = w;
                int dur = 0;
                while (e < sg.length && sg[e] == sg[w]) dur += wLen[e++];
                segs.add(new int[] {w, e, dur});
                w = e;
            }
            if (segs.size() < 2) return;
            boolean changed = false;
            for (int k = 0; k < segs.size() && !changed; k++) {
                int[] sgm = segs.get(k);
                if (sgm[2] >= minLen(sg[sgm[0]])) continue;
                int[] prev = k > 0 ? segs.get(k - 1) : null, next = k + 1 < segs.size() ? segs.get(k + 1) : null;
                Stage to;
                if (prev == null) to = sg[next[0]];
                else if (next == null) to = sg[prev[0]];
                else to = next[2] > prev[2] ? sg[next[0]] : sg[prev[0]];
                for (int w = sgm[0]; w < sgm[1]; w++) sg[w] = to;
                changed = true;
            }
            if (!changed) return;
        }
    }

    /** While {@code stage} exceeds {@code maxMin}, the window with the smallest margin turns LIGHT. */
    static void cap(Stage[] sg, int[] wLen, double[] margin, Stage stage, double maxMin) {
        while (true) {
            int total = 0, weakest = -1;
            for (int w = 0; w < sg.length; w++) {
                if (sg[w] != stage) continue;
                total += wLen[w];
                if (weakest < 0 || margin[w] <= margin[weakest]) weakest = w;
            }
            if (total <= maxMin || weakest < 0) return;
            sg[weakest] = Stage.LIGHT;
        }
    }

    /** Linear-interpolation percentile of a sorted list, p in [0,1]. */
    static double percentile(List<Double> sorted, double p) {
        double pos = (sorted.size() - 1) * p;
        int lo = (int) Math.floor(pos), hi = (int) Math.ceil(pos);
        return sorted.get(lo) + (sorted.get(hi) - sorted.get(lo)) * (pos - lo);
    }
}
