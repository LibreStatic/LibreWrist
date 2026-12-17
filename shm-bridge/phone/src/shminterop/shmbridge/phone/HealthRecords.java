package shminterop.shmbridge.phone;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Derives forwardable records from stored minute epochs (docs/shealth-local-sync.md, "Phone:
 * store, derivation and forwarding"). Pure Java and idempotent: the same epochs give the same keys.
 *
 * <p>HR and steps: one record per 10-minute block (aligned to unix minute / 10), keys
 * {@code hr:<block start minute>} / {@code steps:<block start minute>}, start = block start, end =
 * last minute with data + 1. A block is complete when all 10 minutes are stored or when its start
 * is more than 30 minutes older than the newest epoch. Sleep: key {@code sleep:<start minute>},
 * emitted when the session ended at least 30 minutes before the newest epoch.</p>
 */
final class HealthRecords {

    static final int BLOCK_MIN = 10;
    static final long COMPLETE_AFTER_MIN = 30;
    static final long MIN_MS = 60_000L;

    private final SleepStager stager;

    HealthRecords(SleepStager stager) {
        this.stager = stager;
    }

    /**
     * @param epochs  epochs in {@code [windowStartMinute, ...)}, any order
     * @param newestMinute newest stored epoch minute (of the whole store)
     * @param windowStartMinute first minute the epochs were loaded from; sleep sessions starting
     *        within 30 minutes of it may be truncated and are skipped (a truncated start would give
     *        a different key). Use {@code Long.MIN_VALUE} when the epochs are not windowed.
     */
    List<HealthRecord> derive(List<Epoch> epochs, long newestMinute, long windowStartMinute) {
        List<HealthRecord> out = new ArrayList<>();
        Map<Long, List<Epoch>> blocks = new LinkedHashMap<>();
        List<Epoch> sorted = new ArrayList<>(epochs);
        sorted.sort(Comparator.comparingLong(e -> e.m));
        for (Epoch e : sorted) {
            long b = e.m - Math.floorMod(e.m, (long) BLOCK_MIN);
            blocks.computeIfAbsent(b, k -> new ArrayList<>()).add(e);
        }
        for (Map.Entry<Long, List<Epoch>> en : blocks.entrySet()) {
            long b = en.getKey();
            List<Epoch> es = dedup(en.getValue());
            boolean complete = es.size() == BLOCK_MIN || newestMinute - b > COMPLETE_AFTER_MIN;
            if (!complete) continue;
            HealthRecord hr = hrRecord(b, es);
            if (hr != null) out.add(hr);
            HealthRecord st = stepsRecord(b, es);
            if (st != null) out.add(st);
        }
        for (SleepStager.Session s : stager.stage(sorted)) {
            long startMin = s.startMs / MIN_MS, endMin = s.endMs / MIN_MS;
            if (endMin > newestMinute - COMPLETE_AFTER_MIN) continue;
            if (windowStartMinute != Long.MIN_VALUE && startMin < windowStartMinute + COMPLETE_AFTER_MIN) continue;
            out.add(sleepRecord(startMin, s));
        }
        out.sort(Comparator.<HealthRecord>comparingLong(r -> r.startMs).thenComparing(r -> r.key));
        return out;
    }

    private static List<Epoch> dedup(List<Epoch> in) {
        Map<Long, Epoch> m = new LinkedHashMap<>();
        for (Epoch e : in) m.put(e.m, e);
        return new ArrayList<>(m.values());
    }

    private static HealthRecord hrRecord(long block, List<Epoch> es) {
        double sum = 0;
        long samples = 0;
        int min = Integer.MAX_VALUE, max = Integer.MIN_VALUE;
        long lastMin = -1;
        for (Epoch e : es) {
            if (e.hn <= 0 || e.h <= 0) continue;
            sum += (e.h / 10.0) * e.hn;
            samples += e.hn;
            min = Math.min(min, e.hl);
            max = Math.max(max, e.hh);
            lastMin = e.m;
        }
        if (samples == 0) return null;
        Map<String, Double> f = new LinkedHashMap<>();
        f.put("bpm", sum / samples);
        f.put("min", (double) min);
        f.put("max", (double) max);
        f.put("samples", (double) samples);
        return new HealthRecord(HealthRecord.Type.HR, "hr:" + block, block * MIN_MS, (lastMin + 1) * MIN_MS, f, null);
    }

    private static HealthRecord stepsRecord(long block, List<Epoch> es) {
        long steps = 0, lastMin = -1;
        Map<String, Double> f = new LinkedHashMap<>();
        for (Epoch e : es) {
            if (e.s <= 0) continue;
            steps += e.s;
            lastMin = e.m;
            f.merge("min" + (e.m - block), (double) e.s, Double::sum);
        }
        if (steps == 0) return null;
        f.put("count", (double) steps);
        return new HealthRecord(HealthRecord.Type.STEPS, "steps:" + block, block * MIN_MS, (lastMin + 1) * MIN_MS, f, null);
    }

    private static HealthRecord sleepRecord(long startMin, SleepStager.Session s) {
        double[] mins = new double[SleepStager.Stage.values().length];
        for (SleepStager.Span sp : s.stages) mins[sp.stage.ordinal()] += (sp.endMs - sp.startMs) / (double) MIN_MS;
        Map<String, Double> f = new LinkedHashMap<>();
        f.put("durationMin", (s.endMs - s.startMs) / (double) MIN_MS);
        f.put("awakeMin", mins[SleepStager.Stage.AWAKE.ordinal()]);
        f.put("lightMin", mins[SleepStager.Stage.LIGHT.ordinal()]);
        f.put("deepMin", mins[SleepStager.Stage.DEEP.ordinal()]);
        f.put("remMin", mins[SleepStager.Stage.REM.ordinal()]);
        return new HealthRecord(HealthRecord.Type.SLEEP, "sleep:" + startMin, s.startMs, s.endMs, f, s.stages);
    }
}
