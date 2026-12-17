package shminterop.bp;

import com.samsung.android.hardware.sensormanager.SemBpManualSensorEvent;
import com.samsung.android.hardware.sensormanager.SemSensorEvent;
import com.samsung.android.hardware.sensormanager.SemSensorListener;
import shminterop.hsdk.PpgBatch;
import shminterop.hsdk.HealthError;
import shminterop.hsdk.PpgSample;
import shminterop.hsdk.PpgTracker;
import shminterop.hsdk.PpgWireDump;
import shminterop.spo2.SysProp;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Plain main-based tests of the BpAdapter repackaging layer (run-tests.sh only): the green ADC
 * count passed through unchanged into a "green_raw" bundle, one event per sample, the
 * sink/running guards, and the flatline keepalive that feeds the pipeline while no real data
 * flows (and goes quiet as soon as it does). Android and vendor types come from the behavioural
 * doubles in the test tree; PpgTracker is a shadow, so nothing here touches the real service.
 * Exits non-zero on failure.
 */
public final class BpAdapterTest {
    private static int failures;

    public static void main(String[] args) throws Exception {
        deliverPassesGreenThrough();
        oneEventPerSample();
        guardsSwallowDelivery();
        keepaliveFlatlineStopsOnRealData();
        statsLineFormat();
        wireDumpOnlyWhenPropertyIsOne();
        greenProbeStats();
        standaloneGreenProbe();
        reset();
        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static void statsLineFormat() {
        BpAdapter.Window w = new BpAdapter.Window();
        // green 10, -10, 10 (steps of 20), status -1; red/IR with a normal and an error status.
        int[] g = {10, -10, 10};
        for (int i = 0; i < 3; i++) {
            w.add(new PpgSample(1000L + i, g[i], -1, 100 + i, i == 0 ? 0 : -1, -5 + i, -1));
        }
        String line = BpAdapter.formatStats(3, -10, 10, 10, 3, 42L, w);
        eq("stats: n=3 min=-10 max=10 mean=3.3 adc abnormal=3/3 (last real 42 ms ago)"
                + " gstat={-1:3} red=[100..102] st={0:1,-1:2} ir=[-5..-3] st={-1:3} mad=20.00", line,
                "stats line keeps the old prefix and appends the new fields");

        BpAdapter.StatusCounts c = new BpAdapter.StatusCounts();
        for (int i = 0; i < 8; i++) c.add(i);
        c.add(0);
        eq("{0:2,1:1,2:1,3:1,4:1,5:1,other:2}", c.toString(), "distinct values capped, overflow counted");

        w.reset();
        eq("", w.format(), "empty window adds nothing");
    }

    static void greenProbeStats() {
        GreenProbe.Stats st = new GreenProbe.Stats(GreenProbe.SOURCE);
        String line = null;
        for (int i = 0; i < GreenProbe.WINDOW; i++) {
            String l = st.addSample(i % 2 == 0 ? 1000 : 1010, 0);
            if (l != null) line = l;
            if (i < GreenProbe.WINDOW - 1) check(l == null, "no line before a full window");
        }
        eq("PPG_CONTINUOUS[GREEN] green: n=100 min=1000 max=1010 mean=1005.0 st={0:100} mad=10.00", line,
                "one stats line per window");
        int emitted = 1;
        for (int i = 0; i < GreenProbe.WINDOW * (GreenProbe.MAX_LINES + 5); i++) {
            if (st.addSample(0, -1) != null) emitted++;
        }
        eq(GreenProbe.MAX_LINES, emitted, "stats lines are capped per measurement");

    }

    static PpgTracker lastTracker() {
        return PpgTracker.instances.get(PpgTracker.instances.size() - 1);
    }

    static void standaloneGreenProbe() throws Exception {
        reset();
        final List<String> failures1 = new CopyOnWriteArrayList<String>();
        GreenProbe.Run.Callback cb = new GreenProbe.Run.Callback() {
            @Override public void onFailed(String reason) { failures1.add(reason); }
        };

        // Refused while a BP measurement runs, and nothing is opened.
        int created = PpgTracker.instances.size();
        BpAdapter.running.set(true);
        check(BpAdapter.startStandaloneGreenProbe(null, cb) == null, "standalone refused while BP runs");
        eq(created, PpgTracker.instances.size(), "no tracker opened for a refused standalone run");
        BpAdapter.running.set(false);

        // Runs when idle; counts the status histogram over the run; its own stop ends it quietly.
        GreenProbe.Run run = BpAdapter.startStandaloneGreenProbe(null, cb);
        check(run != null, "standalone starts when idle");
        PpgTracker first = lastTracker();
        check(first.started && !first.stopped, "standalone tracker is open");
        GreenProbe.Conn conn = new GreenProbe.Conn(new GreenProbe.Stats(GreenProbe.SOURCE), run);
        conn.onBatch(new PpgBatch(new PpgSample[] {
                new PpgSample(1L, 10, 0, 0, 0, 0, 0), new PpgSample(2L, 11, -1, 0, 0, 0, 0),
                new PpgSample(3L, 12, 0, 0, 0, 0, 0)}));
        eq(3, run.count(), "run counts samples");
        eq("{0:2,-1:1}", run.histogram(), "run aggregates the status histogram");
        eq("PPG_CONTINUOUS[GREEN] standalone n1 done: n=3 st={0:2,-1:1}", GreenProbeDriver.endLine("n1", run),
                "end line of a finished run");
        GreenProbe.stop(run);
        check(first.stopped, "stop(run) stops its own probe");
        check(run.failure() == null && failures1.isEmpty(), "own stop is not a failure");

        // An HTS error ends the run with its name, once.
        run = BpAdapter.startStandaloneGreenProbe(null, cb);
        new GreenProbe.Conn(new GreenProbe.Stats(GreenProbe.SOURCE), run).onError(HealthError.SDK_POLICY_ERROR);
        new GreenProbe.Conn(new GreenProbe.Stats(GreenProbe.SOURCE), run).onUnsupported();
        eq("SDK_POLICY_ERROR", run.failure(), "first failure wins");
        eq(1, failures1.size(), "callback fires once");
        GreenProbe.stop(run);

        // BP starting meanwhile supersedes the run (host: no app context, so only the guard runs).
        failures1.clear();
        run = BpAdapter.startStandaloneGreenProbe(null, cb);
        PpgTracker standalone = lastTracker();
        Recorder recorder = new Recorder();
        BpAdapter.start(recorder, BpAdapter.TYPE_BP);
        eq(GreenProbe.SUPERSEDED, run.failure(), "BP start supersedes the standalone run");
        eq(1, failures1.size(), "superseded callback fires");
        check(standalone.stopped, "standalone tracker stopped by BP start");
        eq("PPG_CONTINUOUS[GREEN] standalone n2 failed: superseded by blood pressure measurement",
                GreenProbeDriver.endLine("n2", run), "end line of a superseded run");
        BpAdapter.stop(recorder, BpAdapter.TYPE_BP);

        // The run's timer must not stop a probe BP started afterwards.
        reset();
        run = BpAdapter.startStandaloneGreenProbe(null, cb);
        GreenProbe.start(null); // what BpAdapter.start does with the diagnostic channels
        PpgTracker bpProbe = lastTracker();
        GreenProbe.stop(run);
        check(!bpProbe.stopped, "stop(run) leaves the BP-side probe running");
        GreenProbe.stop();
        check(bpProbe.stopped, "plain stop ends the BP-side probe");
        reset();

        // Both green paths at once: one run per source, one tracker per source type, stopped together.
        failures1.clear();
        int before = PpgTracker.instances.size();
        List<GreenProbe.Run> runs = BpAdapter.startStandaloneGreenProbe(null,
                java.util.Arrays.asList(GreenProbe.Source.ON_DEMAND, GreenProbe.Source.CONTINUOUS), cb);
        check(runs != null && runs.size() == 2, "one run per source");
        eq(before + 2, PpgTracker.instances.size(), "one tracker per source");
        PpgTracker onDemand = PpgTracker.instances.get(before);
        PpgTracker continuous = PpgTracker.instances.get(before + 1);
        eq(GreenProbe.Source.ON_DEMAND, runs.get(0).source, "first run is on-demand");
        eq(java.util.Collections.singletonList(shminterop.hsdk.ServiceProtocol.TRACKER_PPG_CONTINUOUS), PpgTracker.lastPreferred,
                "second tracker asks for PPG_CONTINUOUS");
        new GreenProbe.Conn(new GreenProbe.Stats(GreenProbe.Source.ON_DEMAND.label), runs.get(0)).onBatch(
                new PpgBatch(new PpgSample[] {new PpgSample(1L, 10, -1, 0, 0, 0, 0)}));
        eq("PPG_ON_DEMAND[GREEN] standalone n3 done: n=1 st={-1:1}", GreenProbeDriver.endLine("n3", runs.get(0)),
                "on-demand end line carries its own label");
        eq("PPG_CONTINUOUS[GREEN] standalone n3 done: n=0 st={}", GreenProbeDriver.endLine("n3", runs.get(1)),
                "continuous end line of the same run");
        GreenProbe.stop(runs.get(1));
        check(onDemand.stopped && continuous.stopped, "stop with any run of the group stops every tracker");
        check(failures1.isEmpty(), "own stop is not a failure");

        // A BP start supersedes both, the on-demand one included, before taking PPG_ON_DEMAND itself.
        runs = BpAdapter.startStandaloneGreenProbe(null,
                java.util.Arrays.asList(GreenProbe.Source.ON_DEMAND, GreenProbe.Source.CONTINUOUS), cb);
        onDemand = PpgTracker.instances.get(PpgTracker.instances.size() - 2);
        continuous = lastTracker();
        BpAdapter.start(recorder, BpAdapter.TYPE_BP);
        eq(GreenProbe.SUPERSEDED, runs.get(0).failure(), "BP start supersedes the on-demand run");
        eq(GreenProbe.SUPERSEDED, runs.get(1).failure(), "BP start supersedes the continuous run");
        eq(2, failures1.size(), "superseded callback fires once per run");
        check(onDemand.stopped && continuous.stopped, "both standalone trackers stopped by BP start");
        check(BpAdapter.startStandaloneGreenProbe(null,
                java.util.Collections.singletonList(GreenProbe.Source.ON_DEMAND), cb) == null,
                "no on-demand run while BP measures");
        BpAdapter.stop(recorder, BpAdapter.TYPE_BP);

        // The apnea release path stops the standalone trackers too.
        runs = BpAdapter.startStandaloneGreenProbe(null, java.util.Collections.singletonList(GreenProbe.Source.ON_DEMAND), cb);
        onDemand = lastTracker();
        BpAdapter.RELEASE_FOR_SPO2.run();
        check(onDemand.stopped, "release for the apnea recording stops the on-demand probe");
        reset();
    }

    static void wireDumpOnlyWhenPropertyIsOne() {
        try {
            for (String v : new String[] {"", "0", "true", "2"}) {
                setProp(v);
                PpgWireDump.disarm();
                check(!BpAdapter.armWireDump(), "armWireDump reports off for property '" + v + "'");
                check(!PpgWireDump.isArmed(), "dump not armed for property '" + v + "'");
            }
            setProp("1");
            check(BpAdapter.armWireDump(), "armWireDump reports on for property '1'");
            check(PpgWireDump.isArmed(), "dump armed for property '1'");
            eq("[GREEN]", BpAdapter.channelsFor(false).toString(), "normal BP tracker requests green only");
            eq("[GREEN, RED, IR]", BpAdapter.channelsFor(true).toString(),
                    "diagnostic BP tracker also requests red and IR");
            check(BpAdapter.retryWithGreenOnly(HealthError.SDK_POLICY_ERROR, BpAdapter.channelsFor(true)),
                    "a policy refusal of the diagnostic tracker retries with green only");
            check(!BpAdapter.retryWithGreenOnly(HealthError.SDK_POLICY_ERROR, BpAdapter.channelsFor(false)),
                    "a policy refusal of the green-only tracker does not retry");
            check(!BpAdapter.retryWithGreenOnly(HealthError.PERMISSION_ERROR, BpAdapter.channelsFor(true)),
                    "a permission error does not retry");
            BpAdapter.running.set(true);
            BpAdapter.retriedMeasurement = -1;
            int stale = BpAdapter.measurement.get() - 1;
            BpAdapter.onTrackerError(HealthError.SDK_POLICY_ERROR, stale, BpAdapter.channelsFor(true));
            check(BpAdapter.retriedMeasurement == -1, "an error from an earlier measurement starts no retry");
            int before = BpAdapter.measurement.get();
            BpAdapter.RELEASE_FOR_SPO2.run();
            check(BpAdapter.measurement.get() != before, "the apnea recording's release invalidates a pending retry");
            BpAdapter.running.set(false);
            setProp("0");
            BpAdapter.armWireDump();
            check(!PpgWireDump.isArmed(), "a later start with the property off disarms the dump");
            setProp("1");
            BpAdapter.armWireDump();
            BpAdapter.RELEASE_FOR_SPO2.run();
            check(!PpgWireDump.isArmed(), "the apnea recording taking the sensor back disarms the dump");
        } finally {
            PpgWireDump.disarm();
            SysProp.setSourceForTest(new SysProp.Source() {
                @Override public String get(String key) { return ""; }
            });
        }
    }

    static void setProp(final String value) {
        SysProp.setSourceForTest(new SysProp.Source() {
            @Override public String get(String key) {
                return BpAdapter.PPG_DUMP_PROP.equals(key) ? value : "";
            }
        });
    }

    // ---------------------------------------------------------------- helpers

    static void check(boolean ok, String what) {
        if (!ok) {
            failures++;
            System.out.println("FAIL: " + what);
        }
    }

    static void eq(Object expected, Object actual, String what) {
        check(expected == null ? actual == null : expected.equals(actual),
                what + " expected=" + expected + " actual=" + actual);
    }

    /** Records the events the adapter repackages; called from binder and keepalive threads. */
    static final class Recorder implements SemSensorListener {
        final List<SemBpManualSensorEvent> events = new CopyOnWriteArrayList<SemBpManualSensorEvent>();

        @Override public void onEventChanged(SemSensorEvent event) {
            events.add((SemBpManualSensorEvent) event);
        }

        @Override public void onStatusChanged(int status, String s) {
        }
    }

    static PpgBatch batch(int... adcValues) {
        PpgSample[] samples = new PpgSample[adcValues.length];
        for (int i = 0; i < adcValues.length; i++) {
            samples[i] = new PpgSample(1000L + i * 10L, adcValues[i],
                    adcValues[i] < 0 ? PpgBatch.STATUS_ERROR : PpgBatch.STATUS_NORMAL);
        }
        return new PpgBatch(samples);
    }

    /** Back to the idle state, whatever a previous test left behind. */
    static void reset() {
        BpAdapter.stopKeepalive();
        BpAdapter.stopTracker();
        BpAdapter.sink = null;
        BpAdapter.running.set(false);
        BpAdapter.everReal.set(false);
        BpAdapter.hiddenApiCauseLogged.set(false);
        BpAdapter.lastRealMs = 0L;
        synchronized (BpAdapter.DELIVERY_LOCK) {
            BpAdapter.resetStats();
        }
    }

    // ---------------------------------------------------------------- tests

    static void deliverPassesGreenThrough() {
        reset();
        Recorder recorder = new Recorder();
        BpAdapter.sink = recorder;
        BpAdapter.running.set(true);
        BpAdapter.deliver(500);
        eq(1, recorder.events.size(), "deliver emits one event");
        if (!recorder.events.isEmpty()) {
            SemBpManualSensorEvent event = recorder.events.get(0);
            eq(500, event.getGreenRaw(), "green_raw round trip");
            eq(500, event.getBundle().getInt(BpAdapter.GREEN_RAW_KEY),
                    "bundle carries the value under the consumer key");
        }
    }

    static void oneEventPerSample() {
        reset();
        Recorder recorder = new Recorder();
        BpAdapter.sink = recorder;
        BpAdapter.running.set(true);
        // One sample per delivery with a per-sample quality flag (4.4): the middle sample is
        // flagged abnormal and is still fed, like the vendor HAL path does.
        new BpAdapter.Conn(BpAdapter.measurement.get(), BpAdapter.GREEN_ONLY).onBatch(batch(111, -222, 333));
        eq(3, recorder.events.size(), "one event per sample");
        if (recorder.events.size() == 3) {
            eq(111, recorder.events.get(0).getGreenRaw(), "sample 0 adc");
            eq(-222, recorder.events.get(1).getGreenRaw(), "sample 1 adc (kept, abnormal)");
            eq(333, recorder.events.get(2).getGreenRaw(), "sample 2 adc");
        }
        check(BpAdapter.everReal.get(), "everReal after a real batch");
        synchronized (BpAdapter.DELIVERY_LOCK) {
            eq(3, BpAdapter.statN, "statN counts fed samples");
            eq(1, BpAdapter.statBad, "statBad counts abnormal samples");
        }

        // An empty or null batch delivers nothing.
        int before = recorder.events.size();
        new BpAdapter.Conn(BpAdapter.measurement.get(), BpAdapter.GREEN_ONLY).onBatch(new PpgBatch(new PpgSample[0]));
        new BpAdapter.Conn(BpAdapter.measurement.get(), BpAdapter.GREEN_ONLY).onBatch(null);
        eq(before, recorder.events.size(), "empty and null batches deliver nothing");
    }

    static void guardsSwallowDelivery() {
        reset();
        BpAdapter.sink = null;
        BpAdapter.running.set(true);
        BpAdapter.deliver(7); // no sink: must be a no-op, not a crash

        Recorder recorder = new Recorder();
        BpAdapter.sink = recorder;
        BpAdapter.running.set(false);
        new BpAdapter.Conn(BpAdapter.measurement.get(), BpAdapter.GREEN_ONLY).onBatch(batch(1, 2));
        BpAdapter.deliver(7);
        eq(0, recorder.events.size(), "nothing is delivered while stopped");
    }

    static void keepaliveFlatlineStopsOnRealData() throws Exception {
        reset();
        Recorder recorder = new Recorder();
        // Host path: no ActivityThread, so start() runs with the tracker == null, exactly the
        // "service missing" case; the keepalive is the only feed.
        BpAdapter.start(recorder, BpAdapter.TYPE_BP);
        check(BpAdapter.tracker == null, "no tracker on the host");
        check(BpAdapter.keepalive != null, "keepalive armed");

        long deadline = System.currentTimeMillis() + 5000L;
        while (recorder.events.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20L);
        }
        check(!recorder.events.isEmpty(), "flatline arrives while the service is missing");
        for (SemBpManualSensorEvent event : recorder.events) {
            eq(0, event.getGreenRaw(), "flatline is green_raw=0");
        }
        int seen = recorder.events.size();

        // Real data: the flatline must stop, not interleave.
        new BpAdapter.Conn(BpAdapter.measurement.get(), BpAdapter.GREEN_ONLY).onBatch(batch(555));
        Thread.sleep(400L); // several keepalive ticks
        eq(seen + 1, recorder.events.size(), "keepalive goes quiet once real data flows");

        // A non-BP registration never touches the state.
        BpAdapter.start(new Recorder(), 27);
        check(BpAdapter.sink == recorder, "start ignores non-BP types");
        check(BpAdapter.keepalive != null, "non-BP start does not reset the keepalive");

        BpAdapter.stop(recorder, BpAdapter.TYPE_BP);
        int afterStop = recorder.events.size();
        Thread.sleep(250L);
        eq(afterStop, recorder.events.size(), "stop ends all deliveries");
        check(BpAdapter.keepalive == null, "keepalive is down after stop");
        BpAdapter.stop(recorder, 27); // ignored, must not resurrect anything
        check(!BpAdapter.running.get(), "stays stopped");
    }
}
