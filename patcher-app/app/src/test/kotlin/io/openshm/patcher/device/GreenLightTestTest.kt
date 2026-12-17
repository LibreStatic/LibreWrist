package io.openshm.patcher.device

import io.openshm.patcher.adb.ShellResult
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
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

    @Test fun readsTheLauncherFromResolveActivityOutput() {
        val out = "priority=0 preferredOrder=0\n$pkg/.main.MainActivity\n"
        assertEquals(".main.MainActivity", GreenLightTest.parseLauncher(out, pkg))
        assertNull(GreenLightTest.parseLauncher("No activity found\n", pkg))
        assertNull(GreenLightTest.parseLauncher("other.pkg/.Main\n", pkg))
    }

    @Test fun propertyNameFollowsThePackagePrefix() {
        assertEquals("debug.shminterop.green_probe", GreenLightTest.propertyFor("shminterop"))
        assertEquals("debug.io.example.green_probe", GreenLightTest.propertyFor("io.example"))
    }

    @Test fun worksWithoutRestartWhenTheDriverIsPolling() = runBlocking {
        val watch = FakeWatch(listOf(line("start")))
        // Start line already there at 4 s; the done line shows up two polls later.
        val withDone = FakeWatch(listOf(line("start"), line("done: n=500 st={0:490,-1:10}")), logAfterPolls = 0)
        assertEquals(GreenLightResult.Works(500, 490), withDone.test.run())
        assertEquals("setprop debug.$prefix.green_probe 4242", withDone.commands.first())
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
        assertEquals(listOf("setprop debug.$prefix.green_probe 4242", "setprop debug.$prefix.green_probe ''"), commands)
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
        assertEquals(clear, commands.last())
    }

    @Test fun aCancellationDuringTheLaunchClosesAndReopensWithoutTheNonce() = runBlocking {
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
        val clear = "setprop debug.$prefix.green_probe ''"
        val am = commands.filter { it.startsWith("am ") }
        assertEquals(listOf("am force-stop $pkg", "am force-stop $pkg"), am.filter { it.startsWith("am force-stop") })
        assertEquals(2, am.count { it.startsWith("am start") })
        // After the first launch: withdraw, close, then reopen, so the last start finds no nonce.
        val firstStart = commands.indexOfFirst { it.startsWith("am start") }
        val lastStart = commands.indexOfLast { it.startsWith("am start") }
        val withdraw = commands.indexOf(clear)
        assertEquals(true, withdraw in firstStart until lastStart)
        assertEquals(true, commands.lastIndexOf("am force-stop $pkg") in withdraw until lastStart)
        assertEquals(clear, commands.last())
    }

    @Test fun theLaunchRecoveryNeverStopsAMeasurementOfTheReopenedApp() = runBlocking {
        val commands = mutableListOf<String>()
        var launching = false
        var cancelled = false
        val launcher = "$pkg/com.samsung.android.shealthmonitor.main.MainActivity\n"
        val bp = "12-16 10:00:00.000  4321  4330 I BpAdapter: start: sink=wl@1 ctx=app\n"
        val test = GreenLightTest(paired = { true }, watchPackage = { pkg }, nonce = { 4242L }, pause = {}) { command ->
            yield()
            commands += command
            if (command.startsWith("am start") && !launching) {
                launching = true
                while (!cancelled) yield()
            }
            when {
                // Before the launch no app runs; the reopened one (pid 4321) has started a measurement.
                command.startsWith("pidof ") -> if (launching) ShellResult(0, "4321\n", "") else ShellResult(1, "", "")
                command.startsWith("logcat -d --pid=4321") -> ShellResult(0, bp, "")
                command.startsWith("cmd package resolve-activity") -> ShellResult(0, launcher, "")
                else -> ShellResult(0, "", "")
            }
        }
        val job = launch { test.run() }
        while (!launching) yield()
        job.cancel()
        cancelled = true
        job.join()
        // One stop and one start only: the request is withdrawn, the measurement left alone.
        assertEquals(1, commands.count { it.startsWith("am force-stop") })
        assertEquals(1, commands.count { it.startsWith("am start") })
        assertEquals("setprop debug.$prefix.green_probe ''", commands.last())
    }

    @Test fun neverRestartsTheWatchAppDuringABloodPressureMeasurement() = runBlocking {
        val bp = "12-16 10:00:00.000  1234  1250 I BpAdapter: start: sink=wl@1 ctx=app\n" +
            "12-16 10:00:01.000  1234  1251 I BpAdapter: tracker armed: PPG_ON_DEMAND [GREEN]\n"
        val watch = FakeWatch(listOf(line("start"), line("done: n=1 st={0:1}")), logAfterPolls = 1, bpLog = bp)
        assertEquals(GreenLightResult.Busy, watch.test.run())
        assertEquals(false, watch.commands.any { it.startsWith("am ") })
        assertEquals("setprop debug.$prefix.green_probe ''", watch.commands.last())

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
        assertEquals("setprop debug.$prefix.green_probe ''", watch.commands.last())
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
