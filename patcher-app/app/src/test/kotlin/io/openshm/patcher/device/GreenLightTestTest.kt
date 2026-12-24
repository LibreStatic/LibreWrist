package io.openshm.patcher.device

import io.openshm.patcher.adb.ShellResult
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GreenLightTestTest {
    private val pkg = "com.samsung.android.shealthmonitors"
    private val prefix = "shminterop"

    /** A watch whose log shows [lines] (each a message of tag GreenProbe) once [logAfterPolls] polls passed. */
    private class FakeWatch(
        val lines: List<String>,
        val logAfterPolls: Int = 0,
        var paired: Boolean = true,
        var failSet: Boolean = false,
        var bpLog: String = "",
        var pid: String = "1234",
        var pidof: ShellResult? = null,
        var launcher: String = "priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=false\n" +
            "com.samsung.android.shealthmonitors/com.samsung.android.shealthmonitor.main.MainActivity\n",
    ) {
        val commands = mutableListOf<String>()
        val pauses = mutableListOf<Long>()
        var polls = 0
        val test = GreenLightTest(
            paired = { paired },
            watchPackage = { "com.samsung.android.shealthmonitors" },
            nonce = { 4242L },
            pause = { pauses += it },
        ) { command ->
            commands += command
            when {
                command.startsWith("setprop ") -> if (failSet) ShellResult(1, "", "denied") else ShellResult(0, "", "")
                command == "logcat -d -s GreenProbe:I" ->
                    ShellResult(0, if (polls++ >= logAfterPolls) lines.joinToString("\n") { logLine(it) } else "", "")
                command.startsWith("pidof ") && pidof != null -> pidof!!
                command.startsWith("pidof ") -> if (pid.isEmpty()) ShellResult(1, "", "") else ShellResult(0, "$pid\n", "")
                command == "logcat -d --pid=$pid -s BpAdapter:I" -> ShellResult(0, bpLog, "")
                command.startsWith("cmd package resolve-activity") -> ShellResult(0, launcher, "")
                command.startsWith("am ") -> ShellResult(0, "", "")
                else -> error(command)
            }
        }

        fun logLine(message: String) = "12-16 10:00:00.000  1234  1250 I GreenProbe: $message"
    }

    private fun line(text: String) = "PPG_CONTINUOUS[GREEN] standalone 4242 $text"

    @Test fun parsesTheWatchLinesOfOneRunOnly() {
        assertEquals(GreenLightLine.Start, GreenLightTest.parseLine("I GreenProbe: ${line("start")}", "4242"))
        assertEquals(
            GreenLightLine.Done(500, mapOf(0 to 480, -1 to 20)),
            GreenLightTest.parseLine(line("done: n=500 st={0:480,-1:20}"), "4242"),
        )
        assertEquals(GreenLightLine.Done(0, emptyMap()), GreenLightTest.parseLine(line("done: n=0 st={}"), "4242"))
        assertEquals(GreenLightLine.Failed("SDK_POLICY_ERROR"), GreenLightTest.parseLine(line("failed: SDK_POLICY_ERROR"), "4242"))
        assertNull(GreenLightTest.parseLine(line("start"), "42"))
        assertNull(GreenLightTest.parseLine("PPG_CONTINUOUS[GREEN] standalone 4243 start", "4242"))
        assertNull(GreenLightTest.parseLine("PPG_CONTINUOUS[GREEN] green: n=100 min=1 max=2 mean=1.5 st={0:100} mad=1.00", "4242"))
    }

    @Test fun mapsLinesToResults() {
        assertEquals(GreenLightResult.Works(500, 480), GreenLightTest.resultOf(GreenLightLine.Done(500, mapOf(0 to 480, -1 to 20))))
        assertEquals(
            GreenLightResult.NoSignal(500, mapOf(-1 to 500)),
            GreenLightTest.resultOf(GreenLightLine.Done(500, mapOf(-1 to 500))),
        )
        // Exactly half usable is not a majority.
        assertEquals(
            GreenLightResult.NoSignal(10, mapOf(0 to 5, -1 to 5)),
            GreenLightTest.resultOf(GreenLightLine.Done(10, mapOf(0 to 5, -1 to 5))),
        )
        assertEquals(GreenLightResult.NoReadings, GreenLightTest.resultOf(GreenLightLine.Done(0, emptyMap())))
        assertEquals(GreenLightResult.DevModeOff, GreenLightTest.resultOf(GreenLightLine.Failed("SDK_POLICY_ERROR")))
        assertEquals(
            GreenLightResult.Busy,
            GreenLightTest.resultOf(GreenLightLine.Failed("skipped: blood pressure measurement running")),
        )
        assertEquals(
            GreenLightResult.Busy,
            GreenLightTest.resultOf(GreenLightLine.Failed("superseded by blood pressure measurement")),
        )
        assertEquals(GreenLightResult.Failed("unsupported"), GreenLightTest.resultOf(GreenLightLine.Failed("unsupported")))
    }

    private fun stats(mad: String, source: String = "PPG_CONTINUOUS[GREEN]") =
        "$source green: n=100 min=-5972 max=-5492 mean=-5713.0 st={0:100} mad=$mad"

    @Test fun validReadingsWithoutAPulseAreNotAWorkingLight() = runBlocking {
        // The 25 Hz run of #103: every status is 0, and only the first window, where the reading settles, moves.
        val flat = listOf(line("start"), stats("178.06"), stats("29.91"), stats("28.05"), line("done: n=400 st={0:400}"))
        assertEquals(GreenLightResult.Flat(400), FakeWatch(flat).test.run())
        // One movement does not hide it.
        val moved = listOf(line("start"), stats("178.06"), stats("29.91"), stats("900.00"), stats("28.05"), line("done: n=400 st={0:400}"))
        assertEquals(GreenLightResult.Flat(400), FakeWatch(moved).test.run())
        // An even count takes the mean of the two middle values (49.5 here).
        val even = listOf(line("start"), stats("178.00"), stats("28.00"), stats("29.00"), stats("70.00"), stats("80.00"), line("done: n=500 st={0:500}"))
        assertEquals(GreenLightResult.Flat(500), FakeWatch(even).test.run())
        // The working run of #42.
        val pulse = listOf(line("start"), stats("1963.55"), stats("1259.18"), stats("1189.29"), line("done: n=400 st={0:400}"))
        assertEquals(GreenLightResult.Works(400), FakeWatch(pulse).test.run())
        // Unusable statuses stay their own result, however flat the readings are.
        val unusable = listOf(line("start"), stats("31.66"), stats("25.24"), stats("31.01"), line("done: n=400 st={-1:400}"))
        assertEquals(GreenLightResult.NoSignal(400, mapOf(-1 to 400)), FakeWatch(unusable).test.run())
        // Too few statistics to tell.
        val short = listOf(line("start"), stats("178.06"), stats("29.91"), line("done: n=200 st={0:200}"))
        assertEquals(GreenLightResult.Works(200), FakeWatch(short).test.run())
    }

    @Test fun flatReadingsBelongToTheirOwnRunAndPath() = runBlocking {
        // Statistics left in the log by an earlier run are not counted; with these six the run would be flat.
        val earlier = List(6) { stats("29.00") }
        val now = listOf(line("start"), stats("1963.55"), stats("1259.18"), stats("1189.29"), line("done: n=400 st={0:400}"))
        assertEquals(GreenLightResult.Works(400), FakeWatch(earlier + now).test.run())

        val onDemand = "PPG_ON_DEMAND[GREEN]"
        val both = listOf(
            od("start"), line("start"),
            stats("173.90", onDemand), stats("1963.55"), stats("30.03", onDemand), stats("1259.18"), stats("30.47", onDemand), stats("1189.29"),
            od("done: n=2000 st={0:2000}"), line("done: n=400 st={0:400}"),
        )
        val report = FakeWatch(both).test.run(GreenLightMode.Both)
        assertEquals(GreenLightResult.Flat(2000), report[GreenLightSource.OnDemand])
        assertEquals(GreenLightResult.Works(400), report[GreenLightSource.Continuous])
    }

    @Test fun readsTheLauncherFromResolveActivityOutput() {
        val out = "priority=0 preferredOrder=0\n$pkg/.main.MainActivity\n"
        assertEquals(".main.MainActivity", GreenLightTest.parseLauncher(out, pkg))
        assertNull(GreenLightTest.parseLauncher("No activity found\n", pkg))
        assertNull(GreenLightTest.parseLauncher("other.pkg/.Main\n", pkg))
    }

    @Test fun propertyNameFollowsThePackagePrefix() {
        assertEquals("debug.shminterop.green_probe", GreenLightTest.propertyFor("shminterop"))
        assertEquals("debug.io.example.green_probe", GreenLightTest.propertyFor("io.example"))
        assertEquals("debug.io.example.green_probe_mode", GreenLightTest.modePropertyFor("io.example"))
    }

    private fun od(text: String) = "PPG_ON_DEMAND[GREEN] standalone 4242 $text"

    @Test fun parsesTheLinesOfEachGreenPath() {
        assertEquals(GreenLightLine.Start, GreenLightTest.parseLine(od("start"), "4242", GreenLightSource.OnDemand))
        assertNull(GreenLightTest.parseLine(od("start"), "4242"))
        assertNull(GreenLightTest.parseLine(line("start"), "4242", GreenLightSource.OnDemand))
        assertEquals(
            SourcedLine(GreenLightSource.OnDemand, GreenLightLine.Done(2000, mapOf(-1 to 2000))),
            GreenLightTest.parseSourcedLine("I GreenProbe: ${od("done: n=2000 st={-1:2000}")}", "4242"),
        )
        assertEquals(
            SourcedLine(GreenLightSource.Continuous, GreenLightLine.Start),
            GreenLightTest.parseSourcedLine(line("start"), "4242"),
        )
    }

    @Test fun theOnDemandTestSetsItsModeAndReadsItsOwnLines() = runBlocking {
        val watch = FakeWatch(listOf(od("start"), od("done: n=2000 st={-1:2000}")))
        val report = watch.test.run(GreenLightMode.OnDemand)
        assertEquals(GreenLightReport(GreenLightMode.OnDemand, mapOf(GreenLightSource.OnDemand to GreenLightResult.NoSignal(2000, mapOf(-1 to 2000)))), report)
        assertEquals(listOf("setprop debug.$prefix.green_probe_mode on_demand@4242", "setprop debug.$prefix.green_probe 4242"), watch.commands.take(2))
        // Both properties are cleared, the nonce first.
        assertEquals(listOf("setprop debug.$prefix.green_probe ''", "setprop debug.$prefix.green_probe_mode ''"), watch.commands.takeLast(2))
    }

    @Test fun theBothTestWaitsForEveryPath() = runBlocking {
        // The on-demand end comes first; the run goes on until the continuous one arrives too.
        val partial = FakeWatch(listOf(od("start"), line("start"), od("done: n=2000 st={-1:2000}")))
        val timedOut = partial.test.run(GreenLightMode.Both)
        assertEquals(GreenLightResult.NoSignal(2000, mapOf(-1 to 2000)), timedOut[GreenLightSource.OnDemand])
        assertEquals(GreenLightResult.Unavailable, timedOut[GreenLightSource.Continuous])
        assertEquals(4_000L + 14 * 3_000L, partial.pauses.sum())

        val watch = FakeWatch(listOf(od("start"), line("start"), od("done: n=2000 st={-1:2000}"), line("done: n=500 st={-1:500}")))
        val report = watch.test.run(GreenLightMode.Both)
        assertEquals(GreenLightResult.NoSignal(2000, mapOf(-1 to 2000)), report[GreenLightSource.OnDemand])
        assertEquals(GreenLightResult.NoSignal(500, mapOf(-1 to 500)), report[GreenLightSource.Continuous])
        assertEquals(GreenLightResult.NoSignal(500, mapOf(-1 to 500)), report.results.values.last())
        assertNull(report.shared)
        assertEquals("setprop debug.$prefix.green_probe_mode both@4242", watch.commands.first())

        // A BP start supersedes both: one shared result.
        val busy = FakeWatch(listOf(od("start"), line("start"), od("failed: superseded by blood pressure measurement"),
            line("failed: superseded by blood pressure measurement")))
        assertEquals(GreenLightResult.Busy, busy.test.run(GreenLightMode.Both).shared)
    }

    @Test fun oldWatchAppsThatIgnoreTheModeAskForARebuild() = runBlocking {
        // Watch apps without modes run the plain test whatever the phone asks.
        val plain = listOf(line("start"), line("done: n=500 st={0:500}"))
        assertEquals(GreenLightResult.NeedsRebuild, FakeWatch(plain).test.run(GreenLightMode.OnDemand).shared)
        assertEquals(GreenLightResult.NeedsRebuild, FakeWatch(plain).test.run(GreenLightMode.Both).shared)
        // Already at the plain start line for the on-demand test: no need to wait for the end.
        val started = FakeWatch(listOf(line("start")))
        assertEquals(GreenLightResult.NeedsRebuild, started.test.run(GreenLightMode.OnDemand).shared)
        assertEquals(listOf(4_000L), started.pauses)
        // The plain test is unchanged.
        assertEquals(GreenLightResult.Works(500), FakeWatch(plain).test.run())
        // For both, a continuous start alone is not enough to tell: the new driver logs both start lines together.
        assertNull(GreenLightTest.outcome(GreenLightMode.Both, listOf(SourcedLine(GreenLightSource.Continuous, GreenLightLine.Start))))
    }

    @Test fun aRefusedRequestIsNeverTakenForOldWatchApps() = runBlocking {
        // The driver refuses expired, repeated or unknown requests before it picks the paths, with the
        // continuous label and no start line: a rebuild would not fix that, so every path shows the failure.
        for (reason in listOf("expired", "already run", "unknown mode fast")) {
            val refused = listOf(line("failed: $reason"))
            assertEquals(GreenLightResult.Failed(reason), FakeWatch(refused).test.run(GreenLightMode.OnDemand).shared)
            assertEquals(GreenLightResult.Failed(reason), FakeWatch(refused).test.run(GreenLightMode.Both).shared)
        }
    }

    @Test fun aFailedModeSetNeverSendsTheNonce() = runBlocking {
        val watch = FakeWatch(emptyList(), failSet = true)
        assertEquals(GreenLightResult.Unavailable, watch.test.run(GreenLightMode.OnDemand).shared)
        assertEquals(false, watch.commands.any { it == "setprop debug.$prefix.green_probe 4242" })
        assertEquals("setprop debug.$prefix.green_probe ''", watch.commands.dropLast(1).last())
    }

    @Test fun worksWithoutRestartWhenTheDriverIsPolling() = runBlocking {
        val watch = FakeWatch(listOf(line("start")))
        // Start line already there at 4 s; the done line shows up two polls later.
        val withDone = FakeWatch(listOf(line("start"), line("done: n=500 st={0:490,-1:10}")), logAfterPolls = 0)
        assertEquals(GreenLightResult.Works(500, 490), withDone.test.run())
        // The mode first (empty for the plain test), then the nonce.
        assertEquals(listOf("setprop debug.$prefix.green_probe_mode ''", "setprop debug.$prefix.green_probe 4242"), withDone.commands.take(2))
        assertEquals(false, withDone.commands.any { it.startsWith("am ") })
        assertEquals(listOf(4_000L), withDone.pauses)

        // Only a start line: keeps polling every 3 s until the budget is used up.
        assertEquals(GreenLightResult.Unavailable, watch.test.run())
        assertEquals(false, watch.commands.any { it.startsWith("am ") })
        assertEquals(4_000L + 14 * 3_000L, watch.pauses.sum()) // first poll at 4 s, then every 3 s up to 45 s
    }

    @Test fun clearsThePropertyWhenCancelledMidTest() = runBlocking {
        val commands = mutableListOf<String>()
        var waiting = false
        val test = GreenLightTest(
            paired = { true },
            watchPackage = { pkg },
            nonce = { 4242L },
            pause = { waiting = true; awaitCancellation() },
        ) { command ->
            yield() // a real shell suspends, so a cancelled caller would never reach the watch
            commands += command
            ShellResult(0, "", "")
        }
        val job = launch { test.run() }
        while (!waiting) yield()
        job.cancelAndJoin()
        assertEquals(
            listOf(
                "setprop debug.$prefix.green_probe_mode ''",
                "setprop debug.$prefix.green_probe 4242",
                "setprop debug.$prefix.green_probe ''",
                "setprop debug.$prefix.green_probe_mode ''",
            ),
            commands,
        )
    }

    @Test fun aCancellationDuringTheRestartStillReopensTheWatchApp() = runBlocking {
        val commands = mutableListOf<String>()
        var stopping = false
        var cancelled = false
        val launcher = "$pkg/com.samsung.android.shealthmonitor.main.MainActivity\n"
        val test = GreenLightTest(paired = { true }, watchPackage = { pkg }, nonce = { 4242L }, pause = {}) { command ->
            yield()
            commands += command
            if (command.startsWith("am force-stop")) {
                stopping = true
                while (!cancelled) yield() // the caller is cancelled while the app is stopped
            }
            when {
                command.startsWith("pidof ") -> ShellResult(1, "", "")
                command.startsWith("cmd package resolve-activity") -> ShellResult(0, launcher, "")
                else -> ShellResult(0, "", "")
            }
        }
        val job = launch { test.run() }
        while (!stopping) yield()
        job.cancel()
        cancelled = true
        job.join()
        val am = commands.filter { it.startsWith("am ") }
        assertEquals("am force-stop $pkg", am[0])
        assertEquals(true, am.getOrNull(1)?.startsWith("am start") == true)
        // The request is withdrawn before the app reopens, so the reopened app cannot start a probe.
        val clear = "setprop debug.$prefix.green_probe ''"
        assertEquals(true, commands.indexOf(clear) in 0 until commands.indexOfFirst { it.startsWith("am start") })
        assertEquals(clear, commands.dropLast(1).last())
    }

    @Test fun aCancellationDuringTheLaunchNeverStopsTheAppAgain() = runBlocking {
        val commands = mutableListOf<String>()
        var launching = false
        var cancelled = false
        val launcher = "$pkg/com.samsung.android.shealthmonitor.main.MainActivity\n"
        val test = GreenLightTest(paired = { true }, watchPackage = { pkg }, nonce = { 4242L }, pause = {}) { command ->
            yield()
            commands += command
            if (command.startsWith("am start") && !launching) {
                launching = true
                while (!cancelled) yield() // the caller is cancelled while the app starts and may read the nonce
            }
            when {
                command.startsWith("pidof ") -> ShellResult(1, "", "")
                command.startsWith("cmd package resolve-activity") -> ShellResult(0, launcher, "")
                else -> ShellResult(0, "", "")
            }
        }
        val job = launch { test.run() }
        while (!launching) yield()
        job.cancel()
        cancelled = true
        job.join()
        // No second stop: it could end a measurement begun in the new process. The request is withdrawn at the end.
        assertEquals(1, commands.count { it.startsWith("am force-stop") })
        assertEquals(1, commands.count { it.startsWith("am start") })
        assertEquals("setprop debug.$prefix.green_probe ''", commands.dropLast(1).last())
    }

    @Test fun anUnclearProcessLookupNeverRestartsTheWatchApp() = runBlocking {
        // Only "exit 1, no output" means no process; a failed or malformed answer cannot rule out a measurement.
        for (answer in listOf(ShellResult(2, "", "pidof: error"), ShellResult(1, "", "pidof: error"), ShellResult(0, "garbage\n", ""), ShellResult(1, "1234\n", ""))) {
            val watch = FakeWatch(listOf(line("start"), line("done: n=1 st={0:1}")), logAfterPolls = 1, pidof = answer)
            assertEquals(GreenLightResult.Unavailable, watch.test.run())
            assertEquals(false, watch.commands.any { it.startsWith("am ") })
            assertEquals("setprop debug.$prefix.green_probe ''", watch.commands.dropLast(1).last())
        }
    }

    @Test fun aCancellationBeforeTheStopIsSentNeverStopsTheWatchApp() = runBlocking {
        val commands = mutableListOf<String>()
        lateinit var job: Job
        val launcher = "$pkg/com.samsung.android.shealthmonitor.main.MainActivity\n"
        val test = GreenLightTest(paired = { true }, watchPackage = { pkg }, nonce = { 4242L }, pause = {}) { command ->
            commands += command
            when {
                command.startsWith("pidof ") -> { yield(); ShellResult(1, "", "") }
                // The caller is cancelled while the launcher lookup runs, and the lookup still returns normally (no
                // suspension point after it): only the guard before the stop can notice the cancellation.
                command.startsWith("cmd package resolve-activity") -> { job.cancel(); ShellResult(0, launcher, "") }
                else -> ShellResult(0, "", "")
            }
        }
        job = launch { test.run() }
        job.join()
        assertEquals(true, commands.any { it.startsWith("cmd package resolve-activity") })
        assertEquals(false, commands.any { it.startsWith("am ") })
        assertEquals("setprop debug.$prefix.green_probe ''", commands.dropLast(1).last())
    }

    @Test fun neverRestartsTheWatchAppDuringABloodPressureMeasurement() = runBlocking {
        val bp = "12-16 10:00:00.000  1234  1250 I BpAdapter: start: sink=wl@1 ctx=app\n" +
            "12-16 10:00:01.000  1234  1251 I BpAdapter: tracker armed: PPG_ON_DEMAND [GREEN]\n"
        val watch = FakeWatch(listOf(line("start"), line("done: n=1 st={0:1}")), logAfterPolls = 1, bpLog = bp)
        assertEquals(GreenLightResult.Busy, watch.test.run())
        assertEquals(false, watch.commands.any { it.startsWith("am ") })
        assertEquals("setprop debug.$prefix.green_probe ''", watch.commands.dropLast(1).last())

        // No SHM process: a start line left by a killed process does not block the restart.
        val gone = FakeWatch(listOf(line("start"), line("done: n=1 st={0:1}")), logAfterPolls = 1, bpLog = bp, pid = "")
        assertEquals(GreenLightResult.Works(1), gone.test.run())
        assertEquals(true, gone.commands.any { it.startsWith("am force-stop") })
        assertEquals(false, gone.commands.any { it.startsWith("logcat -d --pid") })
    }

    @Test fun neverStopsTheWatchAppWhenItsLauncherCannotBeResolved() = runBlocking {
        val watch = FakeWatch(listOf(line("start"), line("done: n=1 st={0:1}")), logAfterPolls = 1, launcher = "No activity found\n")
        assertEquals(GreenLightResult.Unavailable, watch.test.run())
        assertEquals(false, watch.commands.any { it.startsWith("am ") })
    }

    @Test fun tellsWhetherABloodPressureMeasurementRuns() {
        fun l(m: String) = "12-16 10:00:00.000  1234  1250 I BpAdapter: $m"
        assertEquals(false, GreenLightTest.bloodPressureRunning(""))
        assertEquals(true, GreenLightTest.bloodPressureRunning(l("start: sink=a ctx=b")))
        assertEquals(false, GreenLightTest.bloodPressureRunning(l("start: sink=a ctx=b") + "\n" + l("stop")))
        assertEquals(true, GreenLightTest.bloodPressureRunning(l("stop") + "\n" + l("start: sink=a ctx=b") + "\n" + l("stats: n=100")))
    }

    @Test fun restartsTheWatchAppWhenNoStartLineAppears() = runBlocking {
        val watch = FakeWatch(listOf(line("start"), line("failed: SDK_POLICY_ERROR")), logAfterPolls = 1)
        assertEquals(GreenLightResult.DevModeOff, watch.test.run())
        val am = watch.commands.filter { it.startsWith("am ") }
        assertEquals("am force-stop $pkg", am[0])
        assertEquals(
            "am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n " +
                "$pkg/com.samsung.android.shealthmonitor.main.MainActivity",
            am[1],
        )
    }

    @Test fun reportsThePhasesInOrder() = runBlocking {
        var clock = 0L
        val phases = mutableListOf<GreenLightPhase>()
        val commands = mutableListOf<String>()
        var polls = 0
        val done = "PPG_CONTINUOUS[GREEN] standalone 4242 done: n=10 st={0:10}"
        val start = "PPG_CONTINUOUS[GREEN] standalone 4242 start"
        val test = GreenLightTest(
            paired = { true },
            watchPackage = { pkg },
            nonce = { 4242L },
            pause = { clock += it },
            now = { clock },
        ) { command ->
            commands += command
            if (command == "logcat -d -s GreenProbe:I") {
                // Start at the first read (4 s), nothing new for 21 s, then the result.
                val text = when {
                    polls++ < 8 -> start
                    else -> "$start\n$done"
                }
                ShellResult(0, text.lines().joinToString("\n") { "I GreenProbe: $it" }, "")
            } else {
                ShellResult(0, "", "")
            }
        }
        assertEquals(GreenLightResult.Works(10), test.run { phases += it })
        assertEquals(GreenLightPhase.Preparing, phases[0])
        assertEquals(GreenLightPhase.StartingSensor, phases[1])
        assertEquals(GreenLightPhase.Measuring(0), phases[2])
        assertEquals(GreenLightPhase.Measuring(3_000), phases[3])
        // 21 s after the first start line and still no result line.
        assertEquals(GreenLightPhase.Analyzing, phases.last())
        assertEquals(true, phases.drop(2).dropLast(1).all { it is GreenLightPhase.Measuring })
    }

    @Test fun reportsNoResponseWhenTheWatchNeverStarts() = runBlocking {
        val watch = FakeWatch(emptyList())
        val phases = mutableListOf<GreenLightPhase>()
        assertEquals(GreenLightResult.NoResponse, watch.test.run { phases += it })
        assertEquals(listOf(GreenLightPhase.Preparing, GreenLightPhase.StartingSensor), phases)
        assertEquals("setprop debug.$prefix.green_probe ''", watch.commands.dropLast(1).last())
    }

    @Test fun reportsEachOutcome() = runBlocking {
        assertEquals(
            GreenLightResult.NoReadings,
            FakeWatch(listOf(line("start"), line("done: n=0 st={}"))).test.run(),
        )
        assertEquals(
            GreenLightResult.NoSignal(2000, mapOf(-1 to 2000)),
            FakeWatch(listOf(line("start"), line("done: n=2000 st={-1:2000}"))).test.run(),
        )
        assertEquals(
            GreenLightResult.Busy,
            FakeWatch(listOf(line("start"), line("failed: skipped: blood pressure measurement running"))).test.run(),
        )
        assertEquals(GreenLightResult.NotPaired, FakeWatch(emptyList(), paired = false).test.run())
        assertEquals(GreenLightResult.Unavailable, FakeWatch(emptyList(), failSet = true).test.run())
        // No start line and no launcher: the restart cannot happen.
        assertEquals(GreenLightResult.Unavailable, FakeWatch(emptyList(), launcher = "No activity found\n").test.run())
    }
}
