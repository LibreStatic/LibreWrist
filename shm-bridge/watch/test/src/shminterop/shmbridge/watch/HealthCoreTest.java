package shminterop.shmbridge.watch;

import shminterop.shmbridge.watch.EpochAggregator.Epoch;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * Host (JVM) tests of the pure health classes: {@link EpochAggregator}, {@link HealthOutbox} and
 * {@link RestModeTracker}. No JUnit: main() runs each test and prints PASS/FAIL.
 */
public final class HealthCoreTest {

    interface T { void run() throws Exception; }

    static final long MIN = 60000L;
    /** Minute 1000 starts here. */
    static final long T0 = 1000 * MIN;

    static int failures;

    static void check(boolean cond, String what) {
        if (!cond) throw new AssertionError(what);
    }

    static void eq(long expected, long actual, String what) {
        if (expected != actual) throw new AssertionError(what + ": expected " + expected + ", got " + actual);
    }

    static Epoch find(List<Epoch> es, long m) {
        for (Epoch e : es) if (e.m == m) return e;
        return null;
    }

    // ------------------------------------------------------------------ EpochAggregator

    static void stepsDeltaAttributedToLaterMinute() {
        EpochAggregator a = new EpochAggregator();
        a.onStepCounter(T0 + 10_000, 5000);          // baseline, no steps
        a.onStepCounter(T0 + 5 * MIN + 1000, 5030);  // +30 in minute 1005
        a.onStepCounter(T0 + 5 * MIN + 30_000, 5035);// +5 same minute
        List<Epoch> es = a.seal(T0 + 20 * MIN);
        check(find(es, 1000) == null, "baseline minute emits nothing");
        eq(35, find(es, 1005).s, "steps in 1005");
        eq(-1, find(es, 1005).a, "accelerometer off");
        eq(-1, find(es, 1005).w, "wear unknown");
    }

    static void stepCounterResetStartsNewBaseline() {
        EpochAggregator a = new EpochAggregator();
        a.onStepCounter(T0, 1000);
        a.onStepCounter(T0 + MIN, 1010);
        a.onStepCounter(T0 + 2 * MIN, 3);   // reboot: counter below the previous value
        a.onStepCounter(T0 + 3 * MIN, 12);  // +9 from the new baseline
        List<Epoch> es = a.seal(T0 + 20 * MIN);
        eq(10, find(es, 1001).s, "before reset");
        check(find(es, 1002) == null || find(es, 1002).s == 0, "reset adds no steps");
        eq(9, find(es, 1003).s, "after reset");
    }

    static void heartRateFilteringAndStats() {
        EpochAggregator a = new EpochAggregator();
        a.onHeartRate(T0 + 1000, 60, true);
        a.onHeartRate(T0 + 2000, 70, true);
        a.onHeartRate(T0 + 3000, 81, true);
        a.onHeartRate(T0 + 4000, 0, true);      // invalid value
        a.onHeartRate(T0 + 5000, 251, true);    // above 250
        a.onHeartRate(T0 + 6000, 90, false);    // no contact / unreliable
        a.onHeartRate(T0 + 7000, -5, true);
        List<Epoch> es = a.seal(T0 + 10 * MIN);
        Epoch e = find(es, 1000);
        eq(3, e.hn, "hn");
        eq(60, e.hl, "hl");
        eq(81, e.hh, "hh");
        eq(703, e.h, "mean 70.33 x 10"); // (60+70+81)/3 = 70.333
    }

    static void minuteWithoutValidHrHasZeros() {
        EpochAggregator a = new EpochAggregator();
        a.onHeartRate(T0, 70, false);
        a.onStepCounter(T0, 10);
        a.onStepCounter(T0 + 1000, 12);
        Epoch e = find(a.seal(T0 + 10 * MIN), 1000);
        eq(0, e.h, "h"); eq(0, e.hn, "hn"); eq(0, e.hl, "hl"); eq(0, e.hh, "hh");
        eq(2, e.s, "steps");
    }

    static void activityCountFormula() {
        EpochAggregator a = new EpochAggregator();
        a.setAccelerometer(T0, true);
        // |a| = 9.80665 exactly: below the dead band, 0.
        a.onAccel(T0 + 100, 0, 0, 9.80665f);
        // |a| = 10.80665: |.. - g| - 0.05 = 0.95 -> 950
        a.onAccel(T0 + 200, 0, 0, 10.80665f);
        // 3-4-0 scaled: |a| = 5 -> |5 - 9.80665| - 0.05 = 4.75665 -> 4757 (sum 5707)
        a.onAccel(T0 + 300, 3, 4, 0);
        // inside the dead band: |a| = 9.8 -> 0.00665 - 0.05 < 0 -> 0
        a.onAccel(T0 + 400, 0, 0, 9.8f);
        Epoch e = find(a.seal(T0 + 10 * MIN), 1000);
        check(Math.abs(e.a - 5707) <= 2, "activity " + e.a);
    }

    static void accelerometerOffSpansGiveMinusOne() {
        EpochAggregator a = new EpochAggregator();
        a.onStepCounter(T0, 100);
        a.setAccelerometer(T0 + 2 * MIN + 10_000, true);   // on inside minute 1002
        a.onAccel(T0 + 2 * MIN + 20_000, 0, 0, 11f);
        a.setAccelerometer(T0 + 5 * MIN, false);           // off at the start of minute 1005
        a.onStepCounter(T0 + MIN, 110);                    // minute 1001: steps, accelerometer off
        a.onStepCounter(T0 + 6 * MIN, 120);                // minute 1006: steps, accelerometer off again
        List<Epoch> es = a.seal(T0 + 20 * MIN);
        eq(-1, find(es, 1001).a, "1001 off");
        check(find(es, 1002).a > 0, "1002 counted");
        eq(0, find(es, 1003).a, "1003 on, nothing moved, still reported");
        eq(0, find(es, 1004).a, "1004 on");
        check(find(es, 1005) == null, "1005 had no on-time and no data");
        eq(-1, find(es, 1006).a, "1006 off");
    }

    static void wearStates() {
        EpochAggregator a = new EpochAggregator();
        a.onWear(T0 + 30_000, true);
        a.onWear(T0 + 3 * MIN + 5000, false);
        a.onStepCounter(T0, 1);
        a.onHeartRate(T0 + 2 * MIN, 70, true);
        a.onHeartRate(T0 + 4 * MIN, 70, true);
        List<Epoch> es = a.seal(T0 + 20 * MIN);
        eq(1, find(es, 1000).w, "on wrist");
        eq(1, find(es, 1002).w, "still on wrist");
        eq(0, find(es, 1003).w, "off wrist in the minute of the change");
        eq(0, find(es, 1004).w, "off wrist carries");
    }

    static void sealingRule() {
        EpochAggregator a = new EpochAggregator();
        a.onHeartRate(T0 + 59_999, 70, true); // minute 1000
        // The minute ended at T0+60000; sealed once now - 2 min >= that end.
        check(a.seal(T0 + MIN + 2 * MIN - 1).isEmpty(), "not yet");
        eq(1, a.seal(T0 + MIN + 2 * MIN).size(), "sealed at end + 2 min");
        check(a.seal(T0 + 30 * MIN).isEmpty(), "never sealed twice");
        // Late data for a sealed minute lands in the oldest unsealed one, not in a duplicate.
        a.onHeartRate(T0 + 10_000, 75, true);
        List<Epoch> es = a.seal(T0 + 40 * MIN);
        eq(1, es.size(), "late sample");
        check(es.get(0).m >= a.sealedUpTo() - 100 && es.get(0).m > 1000, "attributed forward");
    }

    static void sealKeepsPendingMinutes() {
        EpochAggregator a = new EpochAggregator();
        a.onHeartRate(T0, 60, true);
        a.onHeartRate(T0 + 10 * MIN, 62, true);
        List<Epoch> first = a.seal(T0 + 5 * MIN);
        eq(1, first.size(), "only minute 1000");
        List<Epoch> second = a.seal(T0 + 20 * MIN);
        eq(1, second.size(), "minute 1010 later");
        eq(1010, second.get(0).m, "m");
    }

    static void statePersistAndRestore() {
        EpochAggregator a = new EpochAggregator();
        a.onStepCounter(T0, 500);
        a.onStepCounter(T0 + MIN, 520);
        a.seal(T0 + 30 * MIN);
        String st = a.saveState();
        EpochAggregator b = new EpochAggregator();
        b.restoreState(st);
        b.onStepCounter(T0 + 40 * MIN, 530);  // +10, not 530 and not lost
        eq(10, find(b.seal(T0 + 60 * MIN), 1040).s, "steps after restart");
        EpochAggregator c = new EpochAggregator();
        c.restoreState("garbage");
        c.restoreState(null);
        c.onStepCounter(T0, 900);              // first reading: baseline only
        check(c.seal(T0 + 60 * MIN).isEmpty(), "no baseline, no steps");
        eq(0, new EpochAggregator().seal(T0).size(), "empty");
    }

    // ------------------------------------------------------------------ HealthOutbox

    static List<Epoch> epochs(long firstMinute, int n) {
        List<Epoch> l = new ArrayList<>();
        for (int i = 0; i < n; i++) l.add(new Epoch(firstMinute + i, i % 50, 700 + i % 10, 3, 60, 80, i % 2 == 0 ? -1 : 1234, i % 3 - 1));
        return l;
    }

    static File tmp() throws Exception {
        String base = System.getenv("HEALTH_TEST_TMP");
        File root = new File(base != null ? base : System.getProperty("java.io.tmpdir"));
        root.mkdirs();
        return Files.createTempDirectory(root.toPath(), "outbox").toFile();
    }

    static void deleteAll(File f) {
        File[] c = f.listFiles();
        if (c != null) for (File x : c) deleteAll(x);
        f.delete();
    }

    static void outboxEncodeDecodeRoundTrip() {
        List<Epoch> in = epochs(5000, 7);
        String body = HealthOutbox.encode(12, in);
        check(body.startsWith("{\"v\":1,\"seq\":12,\"e\":[[5000,0,700,3,60,80,-1,-1],"), "shape: " + body);
        check(body.endsWith("]]}"), "tail");
        check(HealthOutbox.decode(body).equals(in), "round trip");
        eq(0, HealthOutbox.decode("{\"v\":1,\"seq\":1,\"e\":[]}").size(), "empty");
        boolean threw = false;
        try { HealthOutbox.decode("{\"e\":[[1,2,3]]}"); } catch (IllegalArgumentException e) { threw = true; }
        check(threw, "short row rejected");
    }

    static void outboxSeqPersistsAndSplits() throws Exception {
        File d = tmp();
        try {
            HealthOutbox o = new HealthOutbox(new File(d, "outbox"));
            List<HealthOutbox.Batch> made = o.append(epochs(1, 500));
            eq(3, made.size(), "500 epochs = 240+240+20");
            eq(240, made.get(0).count, "first");
            eq(240, made.get(1).count, "second");
            eq(20, made.get(2).count, "third");
            eq(1, made.get(0).seq, "seq starts at 1");
            eq(3, made.get(2).seq, "seq");
            eq(0, o.append(new ArrayList<Epoch>()).size(), "empty append");
            // A new instance on the same directory continues the numbering.
            HealthOutbox o2 = new HealthOutbox(new File(d, "outbox"));
            eq(4, o2.append(epochs(900, 1)).get(0).seq, "seq persisted");
            List<HealthOutbox.Batch> p = o2.pending();
            eq(4, p.size(), "pending");
            check(p.get(0).seq == 1 && p.get(3).seq == 4, "oldest first");
            check(p.get(0).body.equals(HealthOutbox.encode(1, epochs(1, 500).subList(0, 240))), "exact body");
            // Even if the counter file is lost, numbers on disk are not reused.
            new File(d, "outbox/next-seq").delete();
            eq(5, new HealthOutbox(new File(d, "outbox")).append(epochs(1, 1)).get(0).seq, "no reuse");
        } finally { deleteAll(d); }
    }

    static void outboxAckSemantics() throws Exception {
        File d = tmp();
        try {
            HealthOutbox o = new HealthOutbox(new File(d, "o"));
            o.append(epochs(1, 240 * 4)); // seq 1..4
            o.ack(2);
            List<HealthOutbox.Batch> p = o.pending();
            eq(2, p.size(), "3 and 4 remain");
            eq(3, p.get(0).seq, "oldest remaining");
            o.ack(2);                      // duplicate ack
            o.ack(1);                      // older ack
            eq(2, o.pending().size(), "duplicate/older ack is harmless");
            o.ack(99);                     // ack beyond: everything older goes
            eq(0, o.pending().size(), "all gone");
            eq(5, o.append(epochs(1, 1)).get(0).seq, "numbers keep growing");
        } finally { deleteAll(d); }
    }

    static void outboxInFlightLimitExact() throws Exception {
        File d = tmp();
        try {
            HealthOutbox o = new HealthOutbox(new File(d, "o"));
            o.append(epochs(1, 240 * 12));
            o.nextToSend(8);
            o.ack(3);
            List<HealthOutbox.Batch> b = o.nextToSend(8);
            eq(3, b.size(), "three more");
            eq(9, b.get(0).seq, "next unsent");
            o.resetInFlight();
            eq(8, o.nextToSend(8).size(), "after link loss everything pending is resent");
        } finally { deleteAll(d); }
    }

    static void outboxPrune() throws Exception {
        File d = tmp();
        try {
            HealthOutbox o = new HealthOutbox(new File(d, "o"));
            long now = 100_000L * MIN;
            long dayMin = 24 * 60;
            o.append(epochs(now / MIN - 8 * dayMin, 10));     // seq 1: 8 days old
            o.append(epochs(now / MIN - 7 * dayMin - 1, 10)); // seq 2: newest minute is still < 7 days old? (m+9)
            o.append(epochs(now / MIN - 6 * dayMin, 10));     // seq 3: fresh
            eq(1, o.prune(now), "only the 8-day batch");
            List<HealthOutbox.Batch> p = o.pending();
            eq(2, p.size(), "two left");
            eq(2, p.get(0).seq, "seq 2 kept");
            File junk = new File(d, "o/9.json");
            Files.write(junk.toPath(), "not json".getBytes());
            eq(1, o.prune(now), "corrupt batch is dropped");
        } finally { deleteAll(d); }
    }

    // ------------------------------------------------------------------ SyntheticEpochs

    static void syntheticDeterministicAndSized() {
        List<Epoch> a = SyntheticEpochs.generate("night", 5000, 480);
        List<Epoch> b = SyntheticEpochs.generate("night", 5000, 480);
        eq(480, a.size(), "size");
        eq(5000, a.get(0).m, "first minute");
        eq(5000 + 479, a.get(479).m, "last minute");
        check(a.equals(b), "deterministic for the same input");
        check(!a.get(7).equals(SyntheticEpochs.generate("day", 5000, 480).get(7)), "profiles differ");
        eq(6000, SyntheticEpochs.generate("day", 6000, 1).get(0).m, "start minute");
        boolean threw = false;
        try { SyntheticEpochs.generate("evening", 5000, 10); } catch (IllegalArgumentException e) { threw = true; }
        check(threw, "unknown profile rejected");
        for (int bad : new int[] {0, -1, SyntheticEpochs.MAX_MINUTES + 1}) {
            threw = false;
            try { SyntheticEpochs.generate("night", 5000, bad); } catch (IllegalArgumentException e) { threw = true; }
            check(threw, "minutes rejected: " + bad);
        }
        threw = false;
        try { SyntheticEpochs.generate("night", -1, 10); } catch (IllegalArgumentException e) { threw = true; }
        check(threw, "negative start rejected");
    }

    static void syntheticNightProfile() {
        List<Epoch> es = SyntheticEpochs.generate("night", 10000, 480);
        int bursts = 0, quiet = 0, minH = Integer.MAX_VALUE, maxH = 0;
        for (Epoch e : es) {
            eq(0, e.s, "no steps");
            eq(1, e.w, "on wrist");
            check(e.a >= 0, "accelerometer on: " + e.a);
            check(e.hn > 0 && e.h >= 500 && e.h <= 600, "mean HR 50-60 bpm: " + e.h);
            check(e.hl >= 50 && e.hh <= 60 && e.hl <= e.hh, "HR min/max 50-60: " + e.hl + ".." + e.hh);
            minH = Math.min(minH, e.h);
            maxH = Math.max(maxH, e.h);
            if (e.a == 0) quiet++; else bursts++;
        }
        check(bursts > 0 && bursts <= 30, "a few short wake bursts: " + bursts);
        check(quiet >= es.size() - 30, "activity near zero: quiet=" + quiet);
        check(maxH - minH >= 50, "HR varies slowly and in stretches: " + minH + ".." + maxH);
    }

    static void syntheticDayProfile() {
        List<Epoch> es = SyntheticEpochs.generate("day", 20000, 180);
        int walk = 0, rest = 0;
        for (Epoch e : es) {
            eq(1, e.w, "on wrist");
            eq(-1, e.a, "accelerometer off");
            check(e.s >= 0 && e.s <= 121, "steps in range: " + e.s);
            check(e.hn > 0 && e.h >= 700 && e.h <= 1100, "mean HR 70-110 bpm: " + e.h);
            check(e.hl >= 70 && e.hh <= 110 && e.hl <= e.hh, "HR min/max 70-110: " + e.hl + ".." + e.hh);
            if (e.s > 0) walk++; else rest++;
        }
        check(walk > 0 && rest > 0, "walking bursts and rest: " + walk + "/" + rest);
    }

    static void syntheticOutboxBatches() throws Exception {
        File d = tmp();
        try {
            HealthOutbox o = new HealthOutbox(new File(d, "o"));
            List<Epoch> es = SyntheticEpochs.generate("night", 30000, 500);
            List<HealthOutbox.Batch> made = o.append(es);
            eq(3, made.size(), "500 = 240+240+20");
            int total = 0;
            for (HealthOutbox.Batch b : made) {
                check(b.count > 0 && b.count <= HealthOutbox.MAX_EPOCHS, "batch size: " + b.count);
                eq(b.count, HealthOutbox.decode(b.body).size(), "decode count");
                total += b.count;
            }
            eq(500, total, "all epochs stored");
            eq(1, made.get(0).seq, "seq starts as normal");
            eq(3, made.get(2).seq, "seq");
        } finally { deleteAll(d); }
    }

    // ------------------------------------------------------------------ RestModeTracker

    static void restAfterTwentyIdleMinutes() {
        RestModeTracker t = new RestModeTracker();
        t.advance(100);  // starts counting at 100
        check(t.advance(119) == RestModeTracker.Mode.ACTIVE, "19 min");
        check(t.advance(120) == RestModeTracker.Mode.REST, "20 min");
    }

    static void stepsResetTheIdleRun() {
        RestModeTracker t = new RestModeTracker();
        t.advance(100);
        t.observe(115, 3, -1);              // steps in minute 115 -> run restarts at 116
        check(t.advance(135) == RestModeTracker.Mode.ACTIVE, "19 min since the steps");
        check(t.advance(136) == RestModeTracker.Mode.REST, "20 min since the steps");
    }

    static void restLeftOnTwentyStepsOrOffWrist() {
        RestModeTracker t = new RestModeTracker();
        t.advance(0); t.advance(20);
        check(t.mode() == RestModeTracker.Mode.REST, "rest");
        check(t.observe(21, 19, 1) == RestModeTracker.Mode.REST, "19 steps stay in REST");
        check(t.observe(22, 20, 1) == RestModeTracker.Mode.ACTIVE, "20 steps leave REST");
        t.advance(22); // restarts nothing yet
        check(t.advance(43) == RestModeTracker.Mode.REST, "idle again 20 minutes after the steps");
        check(t.onWear(50, false) == RestModeTracker.Mode.ACTIVE, "off wrist leaves REST");
        check(t.advance(500) == RestModeTracker.Mode.ACTIVE, "never REST while off wrist");
        t.onWear(600, true);
        check(t.advance(619) == RestModeTracker.Mode.ACTIVE, "run restarts when put back on");
        check(t.advance(620) == RestModeTracker.Mode.REST, "and completes");
    }

    static void unknownWearCountsAsOnWrist() {
        RestModeTracker t = new RestModeTracker();
        t.advance(0);
        t.observe(5, 0, -1);
        check(t.advance(20) == RestModeTracker.Mode.REST, "unknown wear");
    }

    // ------------------------------------------------------------------ runner

    static void run(String name, T t) {
        try {
            t.run();
            System.out.println("PASS " + name);
        } catch (Throwable e) {
            failures++;
            System.out.println("FAIL " + name + ": " + e);
            if (System.getenv("MUX_TEST_VERBOSE") != null) e.printStackTrace(System.out);
        }
    }

    public static void main(String[] args) {
        run("aggregator: step delta attributed to the later minute", HealthCoreTest::stepsDeltaAttributedToLaterMinute);
        run("aggregator: step counter reset starts a new baseline", HealthCoreTest::stepCounterResetStartsNewBaseline);
        run("aggregator: heart rate filtering, mean, min, max", HealthCoreTest::heartRateFilteringAndStats);
        run("aggregator: minute without valid heart rate", HealthCoreTest::minuteWithoutValidHrHasZeros);
        run("aggregator: activity count formula", HealthCoreTest::activityCountFormula);
        run("aggregator: accelerometer off gives -1", HealthCoreTest::accelerometerOffSpansGiveMinusOne);
        run("aggregator: wear states", HealthCoreTest::wearStates);
        run("aggregator: sealing rule", HealthCoreTest::sealingRule);
        run("aggregator: seal keeps pending minutes", HealthCoreTest::sealKeepsPendingMinutes);
        run("aggregator: state persist and restore", HealthCoreTest::statePersistAndRestore);
        run("outbox: encode/decode round trip", HealthCoreTest::outboxEncodeDecodeRoundTrip);
        run("outbox: seq persistence and split at 240", HealthCoreTest::outboxSeqPersistsAndSplits);
        run("outbox: ack semantics", HealthCoreTest::outboxAckSemantics);
        run("outbox: in-flight limit", HealthCoreTest::outboxInFlightLimitExact);
        run("outbox: prune after 7 days", HealthCoreTest::outboxPrune);
        run("synthetic: deterministic, sized, validated", HealthCoreTest::syntheticDeterministicAndSized);
        run("synthetic: night profile properties", HealthCoreTest::syntheticNightProfile);
        run("synthetic: day profile properties", HealthCoreTest::syntheticDayProfile);
        run("synthetic: outbox batches at 240", HealthCoreTest::syntheticOutboxBatches);
        run("rest: 20 idle minutes", HealthCoreTest::restAfterTwentyIdleMinutes);
        run("rest: steps reset the idle run", HealthCoreTest::stepsResetTheIdleRun);
        run("rest: left on 20 steps or off wrist", HealthCoreTest::restLeftOnTwentyStepsOrOffWrist);
        run("rest: unknown wear counts as on wrist", HealthCoreTest::unknownWearCountsAsOnWrist);
        System.out.println(failures == 0 ? "ALL PASS" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
