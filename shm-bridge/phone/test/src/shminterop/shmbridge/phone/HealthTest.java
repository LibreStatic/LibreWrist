package shminterop.shmbridge.phone;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

/**
 * Host (JVM) tests of the health pipeline classes: {@link EpochCodec}, {@link SleepStager} and
 * {@link HealthRecords}. No JUnit: main() runs each test and prints PASS/FAIL.
 */
public final class HealthTest {

    static final boolean VERBOSE = System.getenv("HEALTH_TEST_VERBOSE") != null;
    /** 2024-03-10 00:00 UTC, as a unix minute. */
    static final long DAY = LocalDate.of(2024, 3, 10).atStartOfDay(ZoneOffset.UTC).toEpochSecond() / 60;

    interface Test { void run() throws Exception; }

    static void check(boolean cond, String what) {
        if (!cond) throw new AssertionError(what);
    }

    static long t(int day, int h, int m) { return DAY + day * 1440L + h * 60L + m; }

    static SleepStager utc() { return new SleepStager(ms -> 0L); }

    // ------------------------------------------------------------ synthetic data

    /** Accelerometer off (daytime): no steps, no activity data, no HR. */
    static void day(List<Epoch> out, long from, long to) {
        for (long m = from; m < to; m++) out.add(new Epoch(m, 0, 0, 0, 0, 0, -1, 1));
    }

    /** Resting minutes with the accelerometer on; HR in 90-minute cycles (deep-like, light, REM-like). */
    static void rest(List<Epoch> out, long from, long to, long seed) {
        Random r = new Random(seed);
        for (long m = from; m < to; m++) {
            long i = m - from;
            long pos = i % 90;
            double v = pos < 40 ? 50 + r.nextGaussian() * 0.4
                    : pos < 70 ? 60 + r.nextGaussian() * 1.5
                    : 66 + r.nextGaussian() * 6;
            int h = (int) Math.round(v * 10);
            int a = i % 37 == 36 ? 100 : 0;  // a lone movement burst now and then
            out.add(new Epoch(m, 0, h, 3, h / 10 - 1, h / 10 + 1, a, 1));
        }
    }

    static void set(List<Epoch> eps, long from, long to, int s, int w) {
        for (int i = 0; i < eps.size(); i++) {
            Epoch e = eps.get(i);
            if (e.m >= from && e.m < to) eps.set(i, new Epoch(e.m, s, e.h, e.hn, e.hl, e.hh, e.a, w));
        }
    }

    static void setA(List<Epoch> eps, long from, long to, int a) {
        for (int i = 0; i < eps.size(); i++) {
            Epoch e = eps.get(i);
            if (e.m >= from && e.m < to) eps.set(i, new Epoch(e.m, e.s, e.h, e.hn, e.hl, e.hh, a, e.w));
        }
    }

    /** 22:00-23:00 evening, 23:00-07:00 night, 07:00-08:00 morning with steps. */
    static List<Epoch> night() {
        List<Epoch> l = new ArrayList<>();
        day(l, t(0, 22, 0), t(0, 23, 0));
        rest(l, t(0, 23, 0), t(1, 7, 0), 7);
        for (long m = t(1, 7, 0); m < t(1, 8, 0); m++) l.add(new Epoch(m, 5, 800, 3, 75, 85, 0, 1));
        return l;
    }

    static int minutes(SleepStager.Session s, SleepStager.Stage st) {
        int n = 0;
        for (SleepStager.Span sp : s.stages) if (sp.stage == st) n += (sp.endMs - sp.startMs) / 60000;
        return n;
    }

    static void checkContiguous(SleepStager.Session s) {
        check(!s.stages.isEmpty(), "stages not empty");
        check(s.stages.get(0).startMs == s.startMs, "stages start at the session start");
        check(s.stages.get(s.stages.size() - 1).endMs == s.endMs, "stages end at the session end");
        for (int i = 0; i < s.stages.size(); i++) {
            SleepStager.Span sp = s.stages.get(i);
            check(sp.endMs > sp.startMs, "positive span");
            if (i > 0) {
                check(s.stages.get(i - 1).endMs == sp.startMs, "no gap/overlap at span " + i);
                check(s.stages.get(i - 1).stage != sp.stage, "adjacent equal stages merged at " + i);
            }
        }
    }

    // ------------------------------------------------------------ decoder

    static void decoder() {
        EpochCodec.Batch b = EpochCodec.decode(
                "{\"v\":1,\"seq\":42,\"e\":[[100,5,700,3,60,80,120,1],[101,0,0,0,0,0,-1,-1]]}");
        check(b.seq == 42, "seq");
        check(b.epochs.size() == 2, "two epochs");
        check(b.epochs.get(0).equals(new Epoch(100, 5, 700, 3, 60, 80, 120, 1)), "epoch 0 " + b.epochs.get(0));
        check(b.epochs.get(1).equals(new Epoch(101, 0, 0, 0, 0, 0, -1, -1)), "epoch 1 (negatives)");
        check(EpochCodec.decode(" { \"seq\" : 7 , \"v\" : 1 , \"e\" : [ ] } ").epochs.isEmpty(), "empty e, spaces, key order");
        check(EpochCodec.decode("{\"v\":1,\"seq\":1,\"x\":{\"y\":[1,\"a\\\"b\",null,true]},\"e\":[]}").seq == 1, "unknown keys skipped");
        String[] bad = {
                "", "[]", "{}", "{\"v\":2,\"seq\":1,\"e\":[]}", "{\"v\":1,\"e\":[]}", "{\"v\":1,\"seq\":1}",
                "{\"v\":1,\"seq\":1,\"e\":[[1,2,3]]}", "{\"v\":1,\"seq\":1,\"e\":[[1,2,3,4,5,6,7,8,9]]}",
                "{\"v\":1,\"seq\":1,\"e\":[[1,2,3,4,5,6,7,1.5]]}", "{\"v\":1,\"seq\":1,\"e\":[[1,2,3,4,5,6,7,\"x\"]]}",
                "{\"v\":1,\"seq\":1,\"e\":[[-1,2,3,4,5,6,7,8]]}", "{\"v\":1,\"seq\":1,\"e\":[]} x",
                "{\"v\":1,\"seq\":1,\"e\":[", "{\"v\":1,\"seq\":\"1\",\"e\":[]}"};
        for (String s : bad) {
            boolean threw = false;
            try { EpochCodec.decode(s); } catch (IllegalArgumentException e) { threw = true; }
            check(threw, "rejects: " + s);
        }
    }

    // ------------------------------------------------------------ stager

    static void clearNight() {
        List<SleepStager.Session> ss = utc().stage(night());
        check(ss.size() == 1, "one session, got " + ss.size());
        SleepStager.Session s = ss.get(0);
        check(s.startMs == t(0, 23, 0) * 60000, "session start 23:00");
        check(s.endMs == t(1, 7, 0) * 60000, "session end 07:00");
        checkContiguous(s);
        int len = 480;
        check(minutes(s, SleepStager.Stage.DEEP) <= 0.25 * len, "deep cap: " + minutes(s, SleepStager.Stage.DEEP));
        check(minutes(s, SleepStager.Stage.REM) <= 0.30 * len, "rem cap: " + minutes(s, SleepStager.Stage.REM));
        check(minutes(s, SleepStager.Stage.DEEP) > 0, "some deep sleep");
        long total = 0;
        for (SleepStager.Span sp : s.stages) {
            total += (sp.endMs - sp.startMs) / 60000;
            if (sp.stage == SleepStager.Stage.DEEP) check(sp.startMs < s.startMs + (long) (0.6 * len * 60000), "deep in the first 60%");
            if (sp.stage == SleepStager.Stage.REM) check(sp.endMs > s.startMs + 60 * 60000L, "no REM in the first 60 min");
        }
        check(total == len, "stages cover the session: " + total);
        // deterministic, and input order does not matter
        List<Epoch> shuffled = night();
        Collections.shuffle(shuffled, new Random(1));
        SleepStager.Session s2 = utc().stage(shuffled).get(0);
        check(s2.stages.toString().equals(s.stages.toString()), "deterministic / order independent");
    }

    static void longWakeSplits() {
        List<Epoch> l = night();
        set(l, t(1, 3, 0), t(1, 3, 40), 3, 1);  // 40 minutes with steps
        List<SleepStager.Session> ss = utc().stage(l);
        check(ss.size() == 2, "40-min wake splits: " + ss.size());
        check(ss.get(0).startMs == t(0, 23, 0) * 60000 && ss.get(0).endMs == t(1, 3, 0) * 60000, "first part 23:00-03:00");
        check(ss.get(1).startMs == t(1, 3, 40) * 60000 && ss.get(1).endMs == t(1, 7, 0) * 60000, "second part 03:40-07:00");
        for (SleepStager.Session s : ss) checkContiguous(s);
    }

    static void shortWakeMerges() {
        List<Epoch> l = night();
        set(l, t(1, 3, 0), t(1, 3, 15), 3, 1);  // 15 minutes with steps
        List<SleepStager.Session> ss = utc().stage(l);
        check(ss.size() == 1, "15-min wake merges: " + ss.size());
        SleepStager.Session s = ss.get(0);
        check(s.startMs == t(0, 23, 0) * 60000 && s.endMs == t(1, 7, 0) * 60000, "bounds kept");
        checkContiguous(s);
        check(minutes(s, SleepStager.Stage.AWAKE) >= 15, "awake stage over the wake: " + minutes(s, SleepStager.Stage.AWAKE));
        long awake = 0;
        for (SleepStager.Span sp : s.stages) {
            if (sp.stage == SleepStager.Stage.AWAKE && sp.startMs >= t(1, 3, 0) * 60000 && sp.endMs <= t(1, 3, 15) * 60000) awake += (sp.endMs - sp.startMs) / 60000;
        }
        check(awake == 15, "the 15 wake minutes are AWAKE: " + awake);
    }

    static void offWristSplits() {
        List<Epoch> l = night();
        set(l, t(1, 3, 0), t(1, 3, 30), 0, 0);  // off wrist for 30 minutes
        check(utc().stage(l).size() == 2, "off-wrist 30 min splits");
    }

    static void stepsForceWake() {
        List<Epoch> l = night();
        set(l, t(1, 2, 30), t(1, 2, 31), 12, 1);  // one minute with steps, nothing else
        List<SleepStager.Session> ss = utc().stage(l);
        check(ss.size() == 1, "one session");
        // the minute is wake: removing the steps changes the awake minutes only when it matters
        check(minutes(ss.get(0), SleepStager.Stage.AWAKE) == 0, "a single wake minute does not make a window AWAKE");
        // two wake minutes in the same window do
        set(l, t(1, 2, 31), t(1, 2, 32), 12, 1);
        ss = utc().stage(l);
        check(minutes(ss.get(0), SleepStager.Stage.AWAKE) >= 5, "two wake minutes make an AWAKE window");
    }

    static void naps() {
        List<Epoch> l = new ArrayList<>();
        day(l, t(0, 12, 0), t(0, 14, 0));
        rest(l, t(0, 14, 0), t(0, 14, 45), 3);
        day(l, t(0, 14, 45), t(0, 16, 0));
        List<SleepStager.Session> ss = utc().stage(l);
        check(ss.size() == 1, "daytime nap kept");
        check(ss.get(0).startMs == t(0, 14, 0) * 60000 && ss.get(0).endMs == t(0, 14, 45) * 60000, "nap bounds");
        checkContiguous(ss.get(0));
        // same minutes at 06:00 local time: not a nap
        check(new SleepStager(ms -> -8 * 3600_000L).stage(l).isEmpty(), "nap outside 10:00-20:00 local dropped");
        check(new SleepStager(ms -> 3 * 3600_000L).stage(l).size() == 1, "nap at 17:00 local kept");

        List<Epoch> e = new ArrayList<>();
        day(e, t(0, 20, 0), t(0, 21, 0));
        rest(e, t(0, 21, 0), t(0, 21, 45), 3);
        day(e, t(0, 21, 45), t(0, 23, 0));
        check(utc().stage(e).isEmpty(), "45-min evening rest dropped");

        List<Epoch> f = new ArrayList<>();
        day(f, t(0, 20, 0), t(0, 21, 0));
        rest(f, t(0, 21, 0), t(0, 22, 5), 3);
        day(f, t(0, 22, 5), t(0, 23, 0));
        check(utc().stage(f).size() == 1, "65-min evening sleep kept");
        // 25 minutes is too short for anything
        List<Epoch> g = new ArrayList<>();
        day(g, t(0, 12, 0), t(0, 13, 0));
        rest(g, t(0, 13, 0), t(0, 13, 25), 3);
        day(g, t(0, 13, 25), t(0, 14, 0));
        check(utc().stage(g).isEmpty(), "25-min rest dropped");
    }

    static void accelOff() {
        // 5 minutes of accelerometer off inside the night: bridged, counted as sleep
        List<Epoch> l = night();
        setA(l, t(1, 2, 0), t(1, 2, 5), -1);
        List<SleepStager.Session> ss = utc().stage(l);
        check(ss.size() == 1, "short accel-off bridged: one session");
        check(minutes(ss.get(0), SleepStager.Stage.AWAKE) == 0, "bridged minutes are not awake");
        // a missing stretch (no epochs) is treated the same way
        List<Epoch> m = new ArrayList<>();
        for (Epoch e : night()) if (e.m < t(1, 2, 0) || e.m >= t(1, 2, 5)) m.add(e);
        check(utc().stage(m).size() == 1 && minutes(utc().stage(m).get(0), SleepStager.Stage.AWAKE) == 0, "5 missing minutes bridged");
        // 15 minutes off: not bridged (>= 10 apart) but the wake gap is < 20, so one session with AWAKE
        List<Epoch> mid = night();
        setA(mid, t(1, 2, 0), t(1, 2, 15), -1);
        ss = utc().stage(mid);
        check(ss.size() == 1, "15-min accel-off keeps one session");
        check(minutes(ss.get(0), SleepStager.Stage.AWAKE) >= 15, "unbridged accel-off minutes are awake");
        // 25 minutes off: split
        List<Epoch> big = night();
        setA(big, t(1, 2, 0), t(1, 2, 25), -1);
        check(utc().stage(big).size() == 2, "25-min accel-off splits");
        // accelerometer off all night (ACTIVE mode only): no sleep is detected
        List<Epoch> none = new ArrayList<>();
        day(none, t(0, 23, 0), t(1, 7, 0));
        check(utc().stage(none).isEmpty(), "no accelerometer, no sleep");
        check(utc().stage(new ArrayList<Epoch>()).isEmpty(), "no epochs, no sessions");
    }

    static void smoothAndCap() {
        SleepStager.Stage L = SleepStager.Stage.LIGHT, D = SleepStager.Stage.DEEP, A = SleepStager.Stage.AWAKE,
                R = SleepStager.Stage.REM;
        int[] len = new int[8];
        Arrays.fill(len, 5);
        SleepStager.Stage[] a = {L, L, D, L, L, L, L, L};  // 5-min DEEP: replaced
        SleepStager.smooth(a, len);
        check(Arrays.asList(a).stream().allMatch(x -> x == L), "short deep absorbed: " + Arrays.toString(a));
        SleepStager.Stage[] b = {L, L, D, D, L, L, R, R};  // 10-min segments stay
        SleepStager.smooth(b, len);
        check(Arrays.equals(b, new SleepStager.Stage[] {L, L, D, D, L, L, R, R}), "10-min segments kept: " + Arrays.toString(b));
        SleepStager.Stage[] c = {L, L, A, L, L, L, L, L};  // a 5-min AWAKE stays
        SleepStager.smooth(c, len);
        check(c[2] == A, "5-min awake kept");
        SleepStager.Stage[] d = {L, L, L, R, D, D, D, D};  // short REM takes the longer neighbour
        SleepStager.smooth(d, len);
        check(d[3] == D, "short REM takes the longer neighbour: " + Arrays.toString(d));
        // cap: 4 of 8 windows DEEP (50%) with a 25% cap -> the two weakest become LIGHT
        SleepStager.Stage[] e = {D, D, D, D, L, L, L, L};
        double[] margin = {4, 1, 3, 2, 0, 0, 0, 0};
        SleepStager.cap(e, len, margin, D, 0.25 * 40);
        check(Arrays.equals(e, new SleepStager.Stage[] {D, L, D, L, L, L, L, L}), "cap turns the weakest to LIGHT: " + Arrays.toString(e));
    }

    // ------------------------------------------------------------ records

    static Epoch hr(long m, int h10, int n, int lo, int hi, int steps) {
        return new Epoch(m, steps, h10, n, lo, hi, 0, 1);
    }

    static HealthRecords records() { return new HealthRecords(utc()); }

    static HealthRecord find(List<HealthRecord> rs, String key) {
        for (HealthRecord r : rs) if (r.key.equals(key)) return r;
        return null;
    }

    static void blocks() {
        List<Epoch> l = new ArrayList<>();
        l.add(hr(100, 600, 2, 55, 65, 3));
        l.add(hr(101, 700, 1, 70, 70, 0));
        for (long m = 102; m < 110; m++) l.add(hr(m, 0, 0, 0, 0, 0));
        List<HealthRecord> rs = records().derive(l, 109, Long.MIN_VALUE);
        HealthRecord h = find(rs, "hr:100");
        check(h != null && rs.size() == 2, "full block yields hr and steps: " + rs);
        check(h.type == HealthRecord.Type.HR, "hr type");
        check(h.startMs == 100 * 60000L && h.endMs == 102 * 60000L, "end = last minute with data + 1");
        check(Math.abs(h.fields.get("bpm") - (60.0 * 2 + 70.0) / 3) < 1e-9, "weighted mean bpm " + h.fields.get("bpm"));
        check(h.fields.get("min") == 55 && h.fields.get("max") == 70 && h.fields.get("samples") == 3, "min/max/samples " + h.fields);
        HealthRecord st = find(rs, "steps:100");
        check(st != null && st.type == HealthRecord.Type.STEPS && st.fields.get("count") == 3, "steps record");
        check(st.startMs == 100 * 60000L && st.endMs == 101 * 60000L, "steps bounds");

        // incomplete block: 6 of 10 minutes, newest 115 -> held back
        List<Epoch> p = new ArrayList<>();
        for (long m = 110; m < 116; m++) p.add(hr(m, 650, 1, 65, 65, 1));
        check(records().derive(p, 115, Long.MIN_VALUE).isEmpty(), "incomplete block held back");
        check(records().derive(p, 140, Long.MIN_VALUE).isEmpty(), "exactly 30 min older is not yet old enough");
        List<HealthRecord> late = records().derive(p, 141, Long.MIN_VALUE);
        check(late.size() == 2 && find(late, "hr:110") != null && find(late, "steps:110") != null, "released after 30 min: " + late);
        check(find(late, "hr:110").endMs == 116 * 60000L, "partial block end");
        check(find(late, "steps:110").fields.get("count") == 6, "partial steps");

        // a block without HR yields only steps; one without steps only hr
        List<Epoch> q = new ArrayList<>();
        for (long m = 120; m < 130; m++) q.add(hr(m, 0, 0, 0, 0, 2));
        for (long m = 130; m < 140; m++) q.add(hr(m, 600, 1, 60, 60, 0));
        List<HealthRecord> r = records().derive(q, 139, Long.MIN_VALUE);
        check(r.size() == 2 && find(r, "steps:120") != null && find(r, "hr:130") != null && find(r, "hr:120") == null
                && find(r, "steps:130") == null, "blocks without hr or steps: " + r);
        // blocks align to unix minute / 10
        check(find(records().derive(Arrays.asList(hr(1234567, 600, 1, 60, 60, 0)), 1235000, Long.MIN_VALUE), "hr:1234560") != null, "block alignment");
        // duplicate minutes: the last one wins and counts once
        List<Epoch> dup = new ArrayList<>(l);
        dup.add(hr(100, 800, 1, 80, 80, 9));
        HealthRecord d = find(records().derive(dup, 109, Long.MIN_VALUE), "steps:100");
        check(d.fields.get("count") == 9, "duplicate minute replaced: " + d.fields);
    }

    static void sleepRecords() {
        List<Epoch> l = night();
        long end = t(1, 7, 0), start = t(0, 23, 0);
        check(find(records().derive(l, end + 29, Long.MIN_VALUE), "sleep:" + start) == null, "not final yet");
        List<HealthRecord> rs = records().derive(l, end + 30, Long.MIN_VALUE);
        HealthRecord s = find(rs, "sleep:" + start);
        check(s != null && s.type == HealthRecord.Type.SLEEP, "final at end + 30 min");
        check(s.startMs == start * 60000 && s.endMs == end * 60000, "sleep bounds");
        check(!s.stages.isEmpty() && s.stages.get(0).startMs == s.startMs && s.stages.get(s.stages.size() - 1).endMs == s.endMs, "stages attached");
        double sum = s.fields.get("awakeMin") + s.fields.get("lightMin") + s.fields.get("deepMin") + s.fields.get("remMin");
        check(sum == 480 && s.fields.get("durationMin") == 480, "stage minutes add up");
        // a session starting right at the window start may be truncated: skipped
        check(find(records().derive(l, end + 30, start - 10), "sleep:" + start) == null, "window-start session skipped");
        check(find(records().derive(l, end + 30, start - 60), "sleep:" + start) != null, "inside the window kept");
        // sorted by start
        for (int i = 1; i < rs.size(); i++) check(rs.get(i - 1).startMs <= rs.get(i).startMs, "sorted by start");
    }

    static final long CATCHUP_MIN = 8 * 24 * 60L;

    static List<Epoch> shift(List<Epoch> eps, long delta) {
        List<Epoch> out = new ArrayList<>();
        for (Epoch e : eps) out.add(new Epoch(e.m + delta, e.s, e.h, e.hn, e.hl, e.hh, e.a, e.w));
        return out;
    }

    static int sleepCount(List<HealthRecord> rs) {
        int n = 0;
        for (HealthRecord r : rs) if (r.type == HealthRecord.Type.SLEEP) n++;
        return n;
    }

    static List<String> stageShape(HealthRecord r) {
        List<String> o = new ArrayList<>();
        for (SleepStager.Span sp : r.stages) {
            o.add(sp.stage + ":" + (sp.startMs - r.startMs) / 60000 + "-" + (sp.endMs - r.startMs) / 60000);
        }
        return o;
    }

    static void catchUpActivity() {
        long block = t(0, 12, 0);
        List<Epoch> l = new ArrayList<>();
        for (long m = block; m < block + 10; m++) l.add(hr(m, 600, 1, 60, 60, 2));
        long newest = block + 3 * 1440L + 600;
        l.add(hr(newest, 600, 1, 60, 60, 0));
        long rangeStart = newest - CATCHUP_MIN;
        List<HealthRecord> rs = records().deriveCatchUp(l, newest, rangeStart);
        HealthRecord h = find(rs, "hr:" + block);
        HealthRecord st = find(rs, "steps:" + block);
        check(h != null && st != null, "3-day-old block derived: " + rs);
        check(h.fields.get("samples") == 10, "hr samples " + h.fields);
        check(st.fields.get("count") == 20, "steps total " + st.fields);
    }

    static void catchUpSleepOldNight() {
        long nightStart = t(0, 23, 0);
        long key = nightStart;
        HealthRecord ref = find(records().derive(night(), t(1, 7, 0) + 30, Long.MIN_VALUE), "sleep:" + key);
        check(ref != null, "latest-night baseline sleep record");

        long delta = 3 * 1440L;
        List<Epoch> l = new ArrayList<>();
        day(l, t(0, 0, 0), t(0, 22, 0) + delta);
        l.addAll(shift(night(), delta));
        long newest = t(4, 9, 30);
        day(l, t(4, 8, 0), newest + 1);
        long rangeStart = Math.max(l.get(0).m, newest - CATCHUP_MIN);
        List<HealthRecord> rs = records().deriveCatchUp(l, newest, rangeStart);
        HealthRecord s = find(rs, "sleep:" + (key + delta));
        check(s != null && sleepCount(rs) == 1, "one record for the 3-day-old night: " + rs);
        check(s.startMs == ref.startMs + delta * 60000L && s.endMs == ref.endMs + delta * 60000L, "same bounds");
        check(s.fields.equals(ref.fields), "same stage minutes: " + s.fields + " vs " + ref.fields);
        check(stageShape(s).equals(stageShape(ref)), "same stages: " + stageShape(s) + " vs " + stageShape(ref));
    }

    static void catchUpSleepStraddle() {
        long delta = 1440L;
        long nightStart = t(0, 23, 0) + delta;  // t(1, 23, 0)
        List<Epoch> l = new ArrayList<>();
        day(l, t(0, 12, 0), t(0, 22, 0) + delta);
        l.addAll(shift(night(), delta));
        long newest = nightStart + 2099;  // window 0 starts 60 min before the session
        day(l, t(1, 8, 0) + delta, newest + 1);
        long rangeStart = l.get(0).m;
        List<HealthRecord> rs = records().deriveCatchUp(l, newest, rangeStart);
        check(sleepCount(rs) == 1 && find(rs, "sleep:" + nightStart) != null,
                "straddling night emitted once: " + rs);
    }

    static void catchUpCutoff() {
        long oldBlock = t(0, 12, 0);
        List<Epoch> l = new ArrayList<>();
        for (long m = oldBlock; m < oldBlock + 10; m++) l.add(hr(m, 600, 1, 60, 60, 2));
        long newest = oldBlock + CATCHUP_MIN + 60;
        long newerBlock = newest - 300;
        for (long m = newerBlock; m < newerBlock + 10; m++) l.add(hr(m, 700, 1, 70, 70, 4));
        l.add(hr(newest, 700, 1, 70, 70, 0));
        List<HealthRecord> rs = records().deriveCatchUp(l, newest, newest - CATCHUP_MIN);
        check(find(rs, "hr:" + oldBlock) == null && find(rs, "steps:" + oldBlock) == null,
                "8-day-old block ignored: " + rs);
        check(find(rs, "hr:" + newerBlock) != null && find(rs, "steps:" + newerBlock) != null,
                "in-range block derived: " + rs);
    }

    static void idempotent() {
        List<Epoch> l = night();
        long newest = t(1, 8, 0) - 1;
        List<HealthRecord> a = records().derive(l, newest, Long.MIN_VALUE);
        List<Epoch> sh = new ArrayList<>(l);
        Collections.shuffle(sh, new Random(5));
        List<HealthRecord> b = records().derive(sh, newest, Long.MIN_VALUE);
        List<String> ka = new ArrayList<>(), kb = new ArrayList<>();
        for (HealthRecord r : a) ka.add(r.key);
        for (HealthRecord r : b) kb.add(r.key);
        check(!ka.isEmpty() && ka.equals(kb), "same keys in the same order");
        check(new HashSet<>(ka).size() == ka.size(), "keys are unique");
        for (int i = 0; i < a.size(); i++) {
            check(a.get(i).fields.equals(b.get(i).fields) && a.get(i).startMs == b.get(i).startMs && a.get(i).endMs == b.get(i).endMs, "same content " + a.get(i).key);
        }
        // an extra later epoch does not change the keys of what was already emitted
        List<Epoch> more = new ArrayList<>(l);
        more.add(hr(t(1, 8, 0), 700, 1, 70, 70, 0));
        Set<String> kc = new HashSet<>();
        for (HealthRecord r : records().derive(more, t(1, 8, 0), Long.MIN_VALUE)) kc.add(r.key);
        check(kc.containsAll(ka), "earlier keys stable when newer data arrives");
    }

    static void syntheticWatchInputs() {
        // The watch debug hook's night profile must give the phone at least one sleep session.
        List<shminterop.shmbridge.watch.EpochAggregator.Epoch> src =
                shminterop.shmbridge.watch.SyntheticEpochs.generate("night", t(0, 23, 0), 480);
        List<Epoch> night = new ArrayList<>();
        for (shminterop.shmbridge.watch.EpochAggregator.Epoch e : src) {
            night.add(new Epoch(e.m, e.s, e.h, e.hn, e.hl, e.hh, e.a, e.w));
        }
        List<SleepStager.Session> ss = utc().stage(night);
        check(ss.size() >= 1, "night synthetic yields a sleep session: " + ss.size());
        SleepStager.Session s = ss.get(0);
        check(s.startMs == t(0, 23, 0) * 60000, "starts at the synthetic start");
        check(s.endMs - s.startMs >= 60 * 60000L, "at least 60 minutes");
        checkContiguous(s);
        check(minutes(s, SleepStager.Stage.AWAKE) > 0, "wake bursts stage AWAKE");
        check(minutes(s, SleepStager.Stage.DEEP) > 0, "slow low HR stages DEEP");
        check(minutes(s, SleepStager.Stage.REM) > 0, "higher-variance stretches stage REM");
        // Day: accelerometer off and walking bursts, never a sleep session.
        List<Epoch> day = new ArrayList<>();
        for (shminterop.shmbridge.watch.EpochAggregator.Epoch e :
                shminterop.shmbridge.watch.SyntheticEpochs.generate("day", t(0, 9, 0), 480)) {
            day.add(new Epoch(e.m, e.s, e.h, e.hn, e.hl, e.hh, e.a, e.w));
        }
        check(utc().stage(day).isEmpty(), "day synthetic has no sleep session");
    }

    // ------------------------------------------------------------ runner

    static int failed;

    // ------------------------------------------------------------ Health+ mapping

    static void mapping() {
        ShealthMapping map = new ShealthMapping(ms -> 3_600_000L);
        java.util.Map<String, Double> hr = new java.util.LinkedHashMap<>();
        hr.put("bpm", 61.25); hr.put("min", 55.0); hr.put("max", 70.0); hr.put("samples", 120.0);
        java.util.Map<String, Double> st = new java.util.LinkedHashMap<>();
        st.put("min0", 200.0); st.put("min3", 212.0); st.put("count", 412.0);
        long s0 = t(0, 23, 0) * 60_000L;
        List<SleepStager.Span> spans = Arrays.asList(
                new SleepStager.Span(s0, s0 + 30 * 60_000L, SleepStager.Stage.LIGHT),
                new SleepStager.Span(s0 + 30 * 60_000L, s0 + 50 * 60_000L, SleepStager.Stage.DEEP),
                new SleepStager.Span(s0 + 50 * 60_000L, s0 + 55 * 60_000L, SleepStager.Stage.AWAKE),
                new SleepStager.Span(s0 + 55 * 60_000L, s0 + 70 * 60_000L, SleepStager.Stage.REM));
        List<HealthRecord> recs = Arrays.asList(
                new HealthRecord(HealthRecord.Type.HR, "hr:100", 6_000_000L, 6_540_000L, hr, null),
                new HealthRecord(HealthRecord.Type.STEPS, "steps:100", 6_000_000L, 6_300_000L, st, null),
                new HealthRecord(HealthRecord.Type.SLEEP, "sleep:" + t(0, 23, 0), s0, s0 + 70 * 60_000L,
                        new java.util.HashMap<>(), spans));
        String w = map.toWire(recs);
        check(w.equals(map.toWire(recs)), "deterministic output");
        check(w.startsWith("[{\"key\":\"hr:100\"") && w.endsWith("]"), "array of records");
        int depth = 0;
        for (char c : w.toCharArray()) {
            if (c == '{' || c == '[') depth++;
            if (c == '}' || c == ']') depth--;
            check(depth >= 0, "balanced");
        }
        check(depth == 0, "balanced at the end");
        check(w.contains("\"t\":\"com.samsung.health.heart_rate\""), "hr type");
        check(w.contains("\"heart_rate\":61.25,\"min\":55.0,\"max\":70.0"), "hr floats");
        check(w.contains("\"heart_beat_count\":120"), "hr count");
        check(w.contains("\"l\":{\"start_time\":6000000,\"end_time\":6540000,\"time_offset\":3600000}"), "times");
        int stepRows = w.split("\"t\":\"com.samsung.shealth.tracker.pedometer_step_count\"", -1).length - 1;
        check(stepRows == 2, "one pedometer row per minute with steps: " + stepRows);
        String sc = "\"" + ShealthMapping.STEP_COUNT;
        check(w.contains("\"l\":{" + sc + "start_time\":6180000," + sc + "end_time\":6239999,"),
                "minute 3 row spans 60 s - 1 ms, inherited names qualified");
        check(w.contains(sc + "count\":212,\"walk_step\":212,\"run_step\":0,\"duration\":60000,\"version_code\":4"),
                "pedometer ints");
        check(w.contains(sc + "count\":200,\"walk_step\":200,\"run_step\":0,\"duration\":60000"), "minute 0");
        check(w.contains(sc + "distance\":") && w.contains(sc + "calorie\":"), "pedometer floats qualified");
        check(w.split("\"k\":" + sc + "datauuid\"", -1).length - 1 == 2, "pedometer rows name their datauuid");
        check(!w.contains("\"k\":\"datauuid\""), "own-type rows use the default datauuid");
        check(!w.contains("count\":412"), "no block-total row");
        check(w.contains("\"analyze\":\"steps\""), "steps trigger the summary");
        String sleepId = ShealthMapping.uuid("sleep:" + t(0, 23, 0), 0);
        check(sleepId.equals(ShealthMapping.uuid("sleep:" + t(0, 23, 0), 0)), "uuid is name-based");
        check(!sleepId.equals(ShealthMapping.uuid("sleep:" + t(0, 23, 0), 1)), "uuid differs per row");
        check(w.contains("\"analyze\":\"sleep\""), "sleep is analyzed");
        check(w.contains("{\"t\":\"com.samsung.health.sleep\",\"u\":\"" + sleepId + "\""), "sleep row uuid");
        int stages = w.split("\"t\":\"com.samsung.health.sleep_stage\"", -1).length - 1;
        check(stages == 4, "one stage row per span: " + stages);
        check(w.split("\"sleep_id\":\"" + sleepId + "\"", -1).length - 1 == 4, "stages point to the sleep row");
        for (int code : new int[] {40001, 40002, 40003, 40004}) check(w.contains("\"stage\":" + code), "stage " + code);
        check(!w.contains("40005") && !w.contains("40006"), "no latency/gap codes");
        java.util.Map<String, Double> bad = new java.util.LinkedHashMap<>(hr);
        bad.put("bpm", Double.NaN);
        boolean threw = false;
        try {
            map.toWire(Collections.singletonList(new HealthRecord(HealthRecord.Type.HR, "hr:1", 0, 1, bad, null)));
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        check(threw, "NaN rejected");
    }

    static void run(String name, Test t) {
        try {
            t.run();
            System.out.println("PASS " + name);
        } catch (Throwable e) {
            failed++;
            System.out.println("FAIL " + name + ": " + e);
            if (VERBOSE) e.printStackTrace(System.out);
        }
    }

    public static void main(String[] args) {
        run("decoder", HealthTest::decoder);
        run("stager: clear night", HealthTest::clearNight);
        run("stager: 40-min wake splits", HealthTest::longWakeSplits);
        run("stager: 15-min wake merges", HealthTest::shortWakeMerges);
        run("stager: off-wrist splits", HealthTest::offWristSplits);
        run("stager: steps force wake", HealthTest::stepsForceWake);
        run("stager: naps and evening rest", HealthTest::naps);
        run("stager: accelerometer off", HealthTest::accelOff);
        run("stager: smoothing and caps", HealthTest::smoothAndCap);
        run("records: blocks and completeness", HealthTest::blocks);
        run("records: sleep", HealthTest::sleepRecords);
        run("records: catch-up HR and steps 3 days old", HealthTest::catchUpActivity);
        run("records: catch-up sleep 3 days old", HealthTest::catchUpSleepOldNight);
        run("records: catch-up sleep straddling windows", HealthTest::catchUpSleepStraddle);
        run("records: catch-up ignores data older than 8 days", HealthTest::catchUpCutoff);
        run("records: idempotency", HealthTest::idempotent);
        run("mapping: Health+ wire format", HealthTest::mapping);
        run("synthetic: watch debug profiles through the stager", HealthTest::syntheticWatchInputs);
        System.out.println(failed == 0 ? "ALL PASSED" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
