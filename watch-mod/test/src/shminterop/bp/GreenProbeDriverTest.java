package shminterop.bp;

/** Plain main-based tests of the pure logic of GreenProbeDriver (run-tests.sh only). */
public final class GreenProbeDriverTest {
    private static int failures;

    public static void main(String[] args) {
        nonceChanges();
        lines();
        modes();
        wakeLock();
        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static void eq(Object expected, Object actual, String what) {
        if (!(expected == null ? actual == null : expected.equals(actual))) {
            failures++;
            System.out.println("FAIL: " + what + " expected=" + expected + " actual=" + actual);
        }
    }

    static void nonceChanges() {
        GreenProbeDriver.Tracker t = new GreenProbeDriver.Tracker();
        eq(null, t.onValue(""), "initial empty value runs nothing");
        eq("123", t.onValue("123"), "new nonce runs");
        eq(null, t.onValue("123"), "same nonce does not run again");
        eq("456", t.onValue(" 456 "), "another nonce runs, trimmed");
        eq(null, t.onValue(""), "cleared value runs nothing");
        eq("456", t.onValue("456"), "same nonce after a clear counts as new");
        eq(true, GreenProbeDriver.fresh("1000000", 1000000 + 120_000L), "a request 2 min old still runs");
        eq(false, GreenProbeDriver.fresh("1000000", 1000000 + 120_001L), "an older request is stale");
        eq(true, GreenProbeDriver.fresh("1000000", 1000000 - 60_000L), "small clock skew is tolerated");
        eq(false, GreenProbeDriver.fresh("abc", 0L), "a non-numeric nonce never runs");
        try {
            java.io.File dir = java.nio.file.Files.createTempDirectory(
                    java.nio.file.Paths.get(System.getProperty("test.tmp", ".")), "greenprobe").toFile();
            eq(true, GreenProbeDriver.claim(dir, "111"), "first claim of a nonce runs");
            eq(false, GreenProbeDriver.claim(dir, "111"), "the same nonce in a new process does not run again");
            eq(true, GreenProbeDriver.claim(dir, "222"), "a new nonce runs");
            eq(false, GreenProbeDriver.claim(new java.io.File(dir, "missing"), "333"), "an unwritable record refuses the run");
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
        eq(null, t.onValue(null), "null is empty");

        GreenProbeDriver.Tracker first = new GreenProbeDriver.Tracker();
        eq("77", first.onValue("77"), "the initial non-empty value runs");
    }

    static void lines() {
        eq("PPG_CONTINUOUS[GREEN] standalone 9 start", GreenProbeDriver.startLine("9"), "start line");
        eq("PPG_CONTINUOUS[GREEN] standalone 9 done: n=500 st={0:480,-1:20}",
                GreenProbeDriver.doneLine("9", 500, "{0:480,-1:20}"), "done line");
        eq("PPG_CONTINUOUS[GREEN] standalone 9 done: n=0 st={}",
                GreenProbeDriver.doneLine("9", 0, "{}"), "done line without readings");
        eq("PPG_CONTINUOUS[GREEN] standalone 9 failed: SDK_POLICY_ERROR",
                GreenProbeDriver.failedLine("9", "SDK_POLICY_ERROR"), "failed line");
        eq("PPG_CONTINUOUS[GREEN] standalone 9 failed: skipped: blood pressure measurement running",
                GreenProbeDriver.failedLine("9", GreenProbeDriver.SKIPPED_BP), "skipped line");
    }

    static void modes() {
        eq(java.util.Collections.singletonList(GreenProbe.Source.CONTINUOUS), GreenProbeDriver.sourcesFor(""),
                "no mode is the continuous test (old phones)");
        eq(java.util.Collections.singletonList(GreenProbe.Source.CONTINUOUS), GreenProbeDriver.sourcesFor(null),
                "null mode is the continuous test");
        eq(java.util.Collections.singletonList(GreenProbe.Source.CONTINUOUS), GreenProbeDriver.sourcesFor(" continuous "),
                "continuous mode, trimmed");
        eq(java.util.Collections.singletonList(GreenProbe.Source.ON_DEMAND), GreenProbeDriver.sourcesFor("on_demand"),
                "on-demand mode");
        eq(java.util.Arrays.asList(GreenProbe.Source.ON_DEMAND, GreenProbe.Source.CONTINUOUS),
                GreenProbeDriver.sourcesFor("both"), "both opens on-demand then continuous");
        eq(null, GreenProbeDriver.sourcesFor("BOTH"), "modes are case-sensitive");
        eq(null, GreenProbeDriver.sourcesFor("fast"), "an unknown mode runs nothing");
        eq(java.util.Collections.singletonList(GreenProbe.Source.ON_DEMAND), GreenProbeDriver.sourcesFor("on_demand@9", "9"),
                "a mode bound to this request");
        eq(java.util.Collections.singletonList(GreenProbe.Source.CONTINUOUS), GreenProbeDriver.sourcesFor("both@8", "9"),
                "a mode left by another request is ignored");
        eq(null, GreenProbeDriver.sourcesFor("fast@9", "9"), "an unknown bound mode runs nothing");
        eq("PPG_ON_DEMAND[GREEN] standalone 9 start", GreenProbeDriver.startLine(GreenProbe.Source.ON_DEMAND, "9"),
                "on-demand start line");
        eq("PPG_ON_DEMAND[GREEN] standalone 9 done: n=2000 st={-1:2000}",
                GreenProbeDriver.doneLine(GreenProbe.Source.ON_DEMAND, "9", 2000, "{-1:2000}"), "on-demand done line");
        eq("PPG_ON_DEMAND[GREEN] standalone 9 failed: SDK_POLICY_ERROR",
                GreenProbeDriver.failedLine(GreenProbe.Source.ON_DEMAND, "9", "SDK_POLICY_ERROR"), "on-demand failed line");
        eq("PPG_CONTINUOUS[GREEN] standalone 9 failed: unknown mode fast",
                GreenProbeDriver.failedLine("9", GreenProbeDriver.UNKNOWN_MODE + "fast"), "unknown mode line");
    }

    static void wakeLock() {
        final android.os.PowerManager pm = new android.os.PowerManager();
        android.content.Context ctx = new android.content.Context() {
            @Override public Object getSystemService(String name) {
                return android.content.Context.POWER_SERVICE.equals(name) ? pm : null;
            }
        };
        android.os.PowerManager.WakeLock wl = GreenProbeDriver.holdWakeLock(ctx, 35_000L);
        eq(true, wl != null && wl.isHeld(), "the run holds a wake lock");
        eq(android.os.PowerManager.PARTIAL_WAKE_LOCK, wl.level, "a partial wake lock (the screen may turn off)");
        eq(false, wl.referenceCounted, "not reference-counted");
        eq(35_000L, wl.timeoutMs, "with a timeout as a safety net");
        GreenProbeDriver.release(wl);
        eq(false, wl.isHeld(), "released after the run");
        GreenProbeDriver.release(null); // no lock: nothing to do, no throw
        eq(null, GreenProbeDriver.holdWakeLock(new android.content.Context(), 1000L), "no PowerManager: no lock, no throw");
    }
}
