package shminterop.shmbridge.watch;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

/**
 * Host (JVM) tests of the pure workout classes: {@link WorkoutSession}, {@link WorkoutCodec} and
 * {@link WorkoutStore}. No JUnit: main() runs each test and prints PASS/FAIL. Values here are made up.
 */
public final class WorkoutCoreTest {

    interface T { void run() throws Exception; }

    static final long SEC = 1000L;
    static final long MIN = 60 * SEC;
    static final long T0 = 1_700_000_000_000L;

    static int failures;

    static void check(boolean cond, String what) {
        if (!cond) throw new AssertionError(what);
    }

    static void eq(long expected, long actual, String what) {
        if (expected != actual) throw new AssertionError(what + ": expected " + expected + ", got " + actual);
    }

    static void near(double expected, double actual, String what) {
        if (Math.abs(expected - actual) > 1e-9) {
            throw new AssertionError(what + ": expected " + expected + ", got " + actual);
        }
    }

    static WorkoutSession fresh() { return new WorkoutSession(WorkoutStore.newId(), "running", T0); }

    // ------------------------------------------------------------------ clock conversion

    static void bootConversion() {
        // The device booted 3 h ago; a data point stamped 2 h 59 min 30 s after boot is 30 s ago.
        long now = T0 + 3 * 60 * MIN;
        long elapsed = 3 * 60 * MIN;
        long boot = WorkoutSession.bootEpochMs(now, elapsed);
        eq(T0, boot, "boot instant");
        eq(now - 30 * SEC, WorkoutSession.wallClockMs(boot, elapsed - 30 * SEC), "wall clock of a data point");
        eq(T0, WorkoutSession.wallClockMs(boot, 0), "zero from boot is the boot instant");
    }

    // ------------------------------------------------------------------ summary

    static void summaryMath() {
        WorkoutSession s = fresh();
        s.gps = true;
        double[] bpm = {120, 140, 160, 100};
        for (int i = 0; i < bpm.length; i++) check(s.addHeartRate(T0 + (i + 1) * SEC, bpm[i]), "hr accepted");
        s.addLocation(T0 + 1 * SEC, 10.0, 20.0, 100.0, 5.0);
        s.addLocation(T0 + 2 * SEC, 10.001, 20.001, 112.5, 4.0);
        s.addLocation(T0 + 3 * SEC, 10.002, 20.002, 95.0, Double.NaN);
        s.addSpeed(T0 + 1 * SEC, 2.0);
        s.addSpeed(T0 + 2 * SEC, 4.0);
        s.addSpeed(T0 + 3 * SEC, 3.0);
        s.addAltitude(90.0);
        s.setDistanceM(100);
        s.setCaloriesKcal(7.5);
        s.setSteps(130);
        s.setElevationGainM(17.5);
        s.setElevationLossM(22.5);
        s.finish(T0 + 50 * SEC, WorkoutSession.END_USER);
        WorkoutSession.Summary m = s.summary(0);
        eq(T0, m.startMs, "start");
        eq(T0 + 50 * SEC, m.endMs, "end");
        eq(50 * SEC, m.activeMs, "active duration without pauses");
        near(130, m.hrMean, "hr mean");
        near(160, m.hrMax, "hr max");
        near(100, m.hrMin, "hr min");
        near(100.0 / 50.0, m.speedMean, "mean speed = distance / active time");
        near(4.0, m.speedMax, "max speed");
        near(90.0, m.altMin, "alt min");
        near(112.5, m.altMax, "alt max");
        near(100, m.distanceM, "distance");
        near(7.5, m.caloriesKcal, "calories");
        near(130, m.steps, "steps");
        near(17.5, m.elevGainM, "gain");
        near(22.5, m.elevLossM, "loss");
        eq(3, m.locCount, "location count");
    }

    static void summaryOfNothing() {
        WorkoutSession s = fresh();
        s.finish(T0 + 10 * SEC, WorkoutSession.END_USER);
        WorkoutSession.Summary m = s.summary(0);
        check(Double.isNaN(m.hrMean) && Double.isNaN(m.speedMax) && Double.isNaN(m.distanceM)
                && Double.isNaN(m.altMin), "unrecorded values are NaN");
        eq(10 * SEC, m.activeMs, "active");
    }

    static void meanSpeedFallsBackToSamples() {
        WorkoutSession s = fresh();
        s.addSpeed(T0 + SEC, 2.0);
        s.addSpeed(T0 + 2 * SEC, 4.0);
        s.finish(T0 + 10 * SEC, WorkoutSession.END_USER);
        near(3.0, s.summary(0).speedMean, "mean of the samples without a distance");
    }

    static void inProgressSummaryUsesNow() {
        WorkoutSession s = fresh();
        eq(30 * SEC, s.summary(T0 + 30 * SEC).activeMs, "active until now");
        eq(T0 + 30 * SEC, s.summary(T0 + 30 * SEC).endMs, "end is now");
    }

    // ------------------------------------------------------------------ pauses

    static void pausesAreExcluded() {
        WorkoutSession s = fresh();
        s.onPaused(T0 + 10 * SEC);
        check(s.isPaused(), "paused");
        s.onPaused(T0 + 12 * SEC); // duplicate report: ignored
        s.onResumed(T0 + 20 * SEC);
        check(!s.isPaused(), "resumed");
        s.onResumed(T0 + 21 * SEC); // duplicate: ignored
        s.onPaused(T0 + 30 * SEC);
        s.onResumed(T0 + 35 * SEC);
        s.finish(T0 + 60 * SEC, WorkoutSession.END_USER);
        eq(2, s.pauses.size(), "two pauses");
        eq(60 * SEC - 10 * SEC - 5 * SEC, s.summary(0).activeMs, "active excludes both pauses");
    }

    static void endWhilePausedClosesThePause() {
        WorkoutSession s = fresh();
        s.onPaused(T0 + 20 * SEC);
        eq(20 * SEC, s.summary(T0 + 50 * SEC).activeMs, "open pause lasts until now");
        s.finish(T0 + 40 * SEC, WorkoutSession.END_AUTO);
        check(!s.isPaused(), "pause closed by the end");
        eq(20 * SEC, s.summary(0).activeMs, "active stops at the pause");
        s.finish(T0 + 99 * SEC, WorkoutSession.END_USER);
        eq(T0 + 40 * SEC, s.endMs, "a finished session is not finished again");
    }

    static void healthServicesCheckpointIsAuthoritative() {
        WorkoutSession s = fresh();
        s.onPaused(T0 + 100 * SEC);
        s.onResumed(T0 + 130 * SEC);
        // Health Services says 90 s were active at +100 s (our own clock would have said 100 s).
        s.setActiveCheckpoint(T0 + 100 * SEC, 90 * SEC);
        s.finish(T0 + 200 * SEC, WorkoutSession.END_USER);
        // 90 s at the checkpoint, then paused 100..130, then active 130..200 = 70 s.
        eq(90 * SEC + 70 * SEC, s.summary(0).activeMs, "checkpoint plus later active time");
        s.setActiveCheckpoint(T0 + 50 * SEC, 1 * SEC); // older: ignored
        eq(160 * SEC, s.summary(0).activeMs, "an older checkpoint does not replace the newer one");
    }

    // ------------------------------------------------------------------ samples

    static void samplesMustAdvanceAndBeValid() {
        WorkoutSession s = fresh();
        check(s.addHeartRate(T0 + 1000, 100), "first");
        check(!s.addHeartRate(T0 + 1000, 101), "same time: dropped");
        check(!s.addHeartRate(T0 + 500, 101), "older: dropped");
        check(!s.addHeartRate(T0 + 2000, 0), "zero heart rate: dropped");
        check(!s.addHeartRate(T0 + 2000, 400), "implausible heart rate: dropped");
        check(s.addHeartRate(T0 + 2000, 101), "next");
        eq(2, s.hr.size(), "two kept");
        check(!s.addLocation(T0 + 1, 91, 0, 0, 1), "latitude out of range");
        check(!s.addLocation(T0 + 1, 0, 181, 0, 1), "longitude out of range");
        check(s.addLocation(T0 + 1, 0, 0, Double.NaN, Double.NaN), "unknown altitude is fine");
        check(Double.isNaN(s.altMin), "NaN altitude does not set the minimum");
        check(!s.addSpeed(T0 + 1, -1), "negative speed");
        s.setDistanceM(Double.NaN);
        s.setDistanceM(-5);
        check(Double.isNaN(s.distanceM), "invalid totals are ignored");
        s.setDistanceM(10);
        s.setDistanceM(12);
        near(12, s.distanceM, "latest total wins");
    }

    // ------------------------------------------------------------------ codec

    static WorkoutSession rich() {
        WorkoutSession s = new WorkoutSession(WorkoutStore.newId(), "cycling", T0);
        s.gps = true;
        s.note("heart_rate_permission_missing");
        s.note("heart_rate_permission_missing");
        s.note("unsupported:\"x\"\\y");
        s.addHeartRate(T0 + SEC, 111);
        s.addHeartRate(T0 + 2 * SEC, 123.5);
        s.addLocation(T0 + SEC, 47.123456789, -122.987654321, 33.25, 4.5);
        s.addLocation(T0 + 2 * SEC, -33.5, 151.2, Double.NaN, Double.NaN);
        s.addSpeed(T0 + SEC, 5.25);
        s.setDistanceM(1234.5);
        s.setCaloriesKcal(55.5);
        s.setSteps(0);
        s.setElevationGainM(12);
        s.addAltitude(30.5);
        s.onPaused(T0 + 5 * SEC);
        s.onResumed(T0 + 8 * SEC);
        s.onPaused(T0 + 20 * SEC); // open at the checkpoint
        s.setActiveCheckpoint(T0 + 20 * SEC, 17 * SEC);
        s.updatedMs = T0 + 21 * SEC;
        return s;
    }

    static void sameAs(WorkoutSession a, WorkoutSession b) {
        check(a.id.equals(b.id) && a.sport.equals(b.sport) && a.status.equals(b.status), "identity");
        eq(a.startMs, b.startMs, "start");
        eq(a.endMs, b.endMs, "end");
        check(java.util.Objects.equals(a.endReason, b.endReason), "end reason");
        eq(a.updatedMs, b.updatedMs, "updated");
        check(a.gps == b.gps && a.flags.equals(b.flags), "gps and flags");
        eq(a.checkpointAtMs, b.checkpointAtMs, "checkpoint time");
        eq(a.checkpointActiveMs, b.checkpointActiveMs, "checkpoint active");
        eq(a.pauses.size(), b.pauses.size(), "pause count");
        for (int i = 0; i < a.pauses.size(); i++) {
            check(java.util.Arrays.equals(a.pauses.get(i), b.pauses.get(i)), "pause " + i);
        }
        for (String name : new String[] {"hr", "loc", "speed"}) {
            List<double[]> x = name.equals("hr") ? a.hr : name.equals("loc") ? a.loc : a.speed;
            List<double[]> y = name.equals("hr") ? b.hr : name.equals("loc") ? b.loc : b.speed;
            eq(x.size(), y.size(), name + " size");
            for (int i = 0; i < x.size(); i++) {
                check(java.util.Arrays.equals(x.get(i), y.get(i)), name + " row " + i);
            }
        }
        double[] ta = {a.distanceM, a.caloriesKcal, a.steps, a.elevGainM, a.elevLossM, a.altMin, a.altMax};
        double[] tb = {b.distanceM, b.caloriesKcal, b.steps, b.elevGainM, b.elevLossM, b.altMin, b.altMax};
        for (int i = 0; i < ta.length; i++) {
            check(Double.doubleToLongBits(ta[i]) == Double.doubleToLongBits(tb[i]), "total " + i);
        }
    }

    static void codecRoundTrip() {
        WorkoutSession s = rich();
        String json = WorkoutCodec.encode(s);
        check(json.startsWith("{\"schema\":1,"), "schema version first");
        check(!json.contains("\"summary\""), "no summary while in progress");
        sameAs(s, WorkoutCodec.decode(json));
        s.finish(T0 + 30 * SEC, WorkoutSession.END_USER);
        String done = WorkoutCodec.encode(s);
        check(done.contains("\"summary\":{"), "finished carries a summary");
        WorkoutSession back = WorkoutCodec.decode(done);
        sameAs(s, back);
        eq(s.summary(0).activeMs, back.summary(0).activeMs, "summary recomputed the same");
    }

    static void codecRejectsGarbage() {
        String[] bad = {"", "[]", "{", "{\"schema\":2,\"id\":\"a\",\"sport\":\"x\",\"status\":\"finished\",\"start\":1}",
            "{\"schema\":1,\"sport\":\"x\",\"status\":\"finished\",\"start\":1}",
            "{\"schema\":1,\"id\":\"a\",\"sport\":\"x\",\"status\":\"weird\",\"start\":1}",
            WorkoutCodec.encode(rich()) + "x"};
        for (String j : bad) {
            try {
                WorkoutCodec.decode(j);
                throw new AssertionError("accepted: " + j);
            } catch (IllegalArgumentException expected) {
                // fine
            }
        }
    }

    // ------------------------------------------------------------------ store

    static File tmpDir() throws Exception {
        String base = System.getenv("HEALTH_TEST_TMP");
        File d = base != null ? new File(base, "workouts-" + System.nanoTime())
                : Files.createTempDirectory("workouts").toFile();
        return d;
    }

    static void storeAtomicWriteAndLoad() throws Exception {
        File dir = tmpDir();
        WorkoutStore st = new WorkoutStore(new File(dir, "workouts")); // created on first write
        WorkoutSession s = rich();
        st.save(s, T0 + 60 * SEC);
        eq(T0 + 60 * SEC, s.updatedMs, "save stamps updated");
        File f = new File(dir, "workouts/" + s.id + ".json");
        check(f.isFile(), "file named after the id");
        String[] names = new File(dir, "workouts").list();
        eq(1, names.length, "no temporary file left behind");
        sameAs(s, st.load(s.id));
        s.addHeartRate(T0 + 3 * SEC, 130);
        st.save(s, T0 + 120 * SEC);
        eq(3, st.load(s.id).hr.size(), "second save replaces the first");
        check(st.load(WorkoutStore.newId()) == null, "missing file loads as null");
        check(st.load("../etc/passwd") == null, "path-like id never reads a file");
        try {
            st.delete("../etc/passwd");
            throw new AssertionError("path-like id accepted");
        } catch (IllegalArgumentException expected) {
            // ids are UUIDs only
        }
    }

    static void leftoverTemporaryFileDoesNotHideTheCheckpoint() throws Exception {
        File dir = tmpDir();
        WorkoutStore st = new WorkoutStore(dir);
        WorkoutSession s = rich();
        st.save(s, T0 + 60 * SEC);
        // A crash between writing the temporary file and the rename leaves a half-written .tmp behind.
        Files.write(new File(dir, s.id + ".json.tmp").toPath(), "{\"schema\":1,\"id".getBytes(StandardCharsets.UTF_8));
        eq(1, st.ids().size(), "the temporary file is not a session");
        sameAs(s, st.load(s.id));
    }

    static void leftoversAreClosedAsFinished() throws Exception {
        WorkoutStore st = new WorkoutStore(tmpDir());
        WorkoutSession crashed = rich(); // paused at its last checkpoint, last sample at T0 + 2 s
        st.save(crashed, T0 + 21 * SEC);
        WorkoutSession running = new WorkoutSession(WorkoutStore.newId(), "walking", T0 + 100 * SEC);
        st.save(running, T0 + 110 * SEC);
        WorkoutSession done = fresh();
        done.finish(T0 + 5 * SEC, WorkoutSession.END_USER);
        st.save(done, T0 + 5 * SEC);
        eq(2, st.inProgress().size(), "two in progress");

        eq(1, st.finishLeftovers(running.id, T0 + 500 * SEC), "all but the kept one are closed");
        WorkoutSession c = st.load(crashed.id);
        check(c.status.equals(WorkoutSession.FINISHED), "closed");
        check(WorkoutSession.END_RECOVERED.equals(c.endReason), "reason recovered");
        eq(T0 + 21 * SEC, c.endMs, "ends at its last activity (the checkpoint write)");
        check(!c.isPaused(), "the open pause is closed");
        eq(17 * SEC, c.summary(0).activeMs, "active time of the checkpoint survives");
        check(st.load(running.id).status.equals(WorkoutSession.IN_PROGRESS), "the kept one stays open");
        eq(T0 + 5 * SEC, st.load(done.id).endMs, "finished sessions are untouched");

        eq(1, st.finishLeftovers(null, T0 + 600 * SEC), "nothing kept: the last one is closed");
        eq(0, st.inProgress().size(), "none in progress");
    }

    static void corruptFilesAreSkipped() throws Exception {
        File dir = tmpDir();
        WorkoutStore st = new WorkoutStore(dir);
        WorkoutSession s = rich();
        st.save(s, T0 + 60 * SEC);
        Files.write(new File(dir, WorkoutStore.newId() + ".json").toPath(), "not json".getBytes(StandardCharsets.UTF_8));
        eq(2, st.ids().size(), "both listed");
        eq(1, st.inProgress().size(), "the corrupt one is skipped");
        eq(1, st.finishLeftovers(null, T0 + 70 * SEC), "recovery ignores it");
    }

    // ------------------------------------------------------------------ main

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
        run("clock: boot instant and wall-clock conversion", WorkoutCoreTest::bootConversion);
        run("summary: math", WorkoutCoreTest::summaryMath);
        run("summary: nothing recorded", WorkoutCoreTest::summaryOfNothing);
        run("summary: mean speed falls back to samples", WorkoutCoreTest::meanSpeedFallsBackToSamples);
        run("summary: in progress ends now", WorkoutCoreTest::inProgressSummaryUsesNow);
        run("pauses: excluded from the active duration", WorkoutCoreTest::pausesAreExcluded);
        run("pauses: ending while paused", WorkoutCoreTest::endWhilePausedClosesThePause);
        run("pauses: Health Services checkpoint is authoritative", WorkoutCoreTest::healthServicesCheckpointIsAuthoritative);
        run("samples: ordering and validation", WorkoutCoreTest::samplesMustAdvanceAndBeValid);
        run("codec: round trip", WorkoutCoreTest::codecRoundTrip);
        run("codec: rejects garbage", WorkoutCoreTest::codecRejectsGarbage);
        run("store: atomic write and load", WorkoutCoreTest::storeAtomicWriteAndLoad);
        run("store: leftover temporary file", WorkoutCoreTest::leftoverTemporaryFileDoesNotHideTheCheckpoint);
        run("store: leftovers closed as finished", WorkoutCoreTest::leftoversAreClosedAsFinished);
        run("store: corrupt files skipped", WorkoutCoreTest::corruptFilesAreSkipped);
        System.out.println(failures == 0 ? "ALL PASS" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
