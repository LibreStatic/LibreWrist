package io.openshm.patcher.ui.screens.greentest

import io.openshm.patcher.adb.ShellResult
import io.openshm.patcher.device.GreenLightMode
import io.openshm.patcher.device.GreenLightPhase
import io.openshm.patcher.device.GreenLightReport
import io.openshm.patcher.device.GreenLightSource
import io.openshm.patcher.device.GreenLightResult
import io.openshm.patcher.device.GreenLightTest
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test

class GreenTestRunTest {
    private val pkg = "com.samsung.android.shealthmonitors"
    private val clear = "setprop debug.shminterop.green_probe ''"

    private fun test(commands: MutableList<String>, pause: suspend (Long) -> Unit, log: String = "") = GreenLightTest(
        paired = { true },
        watchPackage = { pkg },
        nonce = { 4242L },
        pause = pause,
    ) { command ->
        yield() // a real shell suspends
        commands += command
        ShellResult(0, if (command == "logcat -d -s GreenProbe:I") log else "", "")
    }

    @Test fun cancellingStopsTheTestAndStillClearsTheWatchProperty() = runBlocking {
        val commands = mutableListOf<String>()
        var waiting = false
        val run = GreenTestRun(this, test(commands, { waiting = true; awaitCancellation() }))
        run.start()
        while (!waiting) yield()
        assertEquals(GreenLightPhase.StartingSensor, run.state.value.phase)
        run.cancel(GreenTestOutcome.Cancelled)
        assertEquals(GreenTestOutcome.Cancelled, run.state.value.outcome)
        coroutineContext.job.children.forEach { it.join() }
        // The nonce is cleared first, then the mode.
        assertEquals(clear, commands.dropLast(1).last())
        assertEquals("setprop debug.shminterop.green_probe_mode ''", commands.last())
        // The cancelled run does not overwrite the outcome afterwards.
        assertEquals(GreenTestOutcome.Cancelled, run.state.value.outcome)
    }

    @Test fun leavingTheAppIsItsOwnOutcome() = runBlocking {
        var waiting = false
        val run = GreenTestRun(this, test(mutableListOf(), { waiting = true; awaitCancellation() }))
        run.start()
        while (!waiting) yield()
        run.cancel(GreenTestOutcome.LeftApp)
        assertEquals(GreenTestOutcome.LeftApp, run.state.value.outcome)
        coroutineContext.job.children.forEach { it.join() }
    }

    @Test fun aFinishedTestKeepsItsResultAndCanRunAgain() = runBlocking {
        val log = "I GreenProbe: PPG_CONTINUOUS[GREEN] standalone 4242 start\n" +
            "I GreenProbe: PPG_CONTINUOUS[GREEN] standalone 4242 done: n=10 st={0:9,-1:1}"
        val commands = mutableListOf<String>()
        val run = GreenTestRun(this, test(commands, {}, log))
        run.start()
        coroutineContext.job.children.forEach { it.join() }
        assertEquals(GreenTestOutcome.Finished(GreenLightResult.Works(10, 9)), run.state.value.outcome)
        // Cancelling after the end changes nothing.
        run.cancel(GreenTestOutcome.Cancelled)
        assertEquals(GreenTestOutcome.Finished(GreenLightResult.Works(10, 9)), run.state.value.outcome)
        run.start()
        assertEquals(true, run.state.value.running)
        coroutineContext.job.children.forEach { it.join() }
        assertEquals(2, commands.count { it.startsWith("setprop") && !it.endsWith("''") })
    }

    @Test fun aNewRunWaitsForTheCancelledRunsCleanupEvenFromAnotherScreen() = runBlocking {
        val log = "I GreenProbe: PPG_CONTINUOUS[GREEN] standalone 4242 start\n" +
            "I GreenProbe: PPG_CONTINUOUS[GREEN] standalone 4242 done: n=10 st={0:9,-1:1}"
        val commands = mutableListOf<String>()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var waiting = false
        // The first screen's runner: its clear is held behind the gate.
        val firstTest = GreenLightTest(paired = { true }, watchPackage = { pkg }, nonce = { 4242L }, pause = {
            waiting = true
            awaitCancellation()
        }) { command ->
            yield()
            if (command == clear) gate.await()
            commands += command
            ShellResult(0, "", "")
        }
        val first = GreenTestRun(this, firstTest)
        first.start()
        while (!waiting) yield()
        first.cancel(GreenTestOutcome.Cancelled)
        // A new screen (another runner, another GreenLightTest) starts at once.
        val second = GreenTestRun(this, test(commands, {}, log))
        second.start()
        repeat(50) { yield() }
        // While the first clear is held, the second request must not have been sent.
        assertEquals(1, commands.count { it.startsWith("setprop") && !it.endsWith("''") })
        gate.complete(Unit)
        coroutineContext.job.children.forEach { it.join() }
        val sets = commands.withIndex().filter { it.value.startsWith("setprop") && !it.value.endsWith("''") }.map { it.index }
        assertEquals(2, sets.size)
        assertEquals(true, commands.indexOf(clear) < sets[1])
        assertEquals(GreenTestOutcome.Finished(GreenLightResult.Works(10, 9)), second.state.value.outcome)
        assertEquals(GreenTestOutcome.Cancelled, first.state.value.outcome)
    }

    @Test fun aCancelledRunThatReturnsNormallyDoesNotOverwriteTheRetry() = runBlocking {
        val start = "I GreenProbe: PPG_CONTINUOUS[GREEN] standalone 4242 start\n"
        val works = start + "I GreenProbe: PPG_CONTINUOUS[GREEN] standalone 4242 done: n=10 st={0:9,-1:1}"
        val noSignal = start + "I GreenProbe: PPG_CONTINUOUS[GREEN] standalone 4242 done: n=10 st={0:1,-1:9}"
        var release: (() -> Unit)? = null
        var sets = 0
        var clears = 0
        val test = GreenLightTest(paired = { true }, watchPackage = { pkg }, nonce = { 4242L }, pause = {}) { command ->
            yield()
            if (command == clear && ++clears == 1) {
                // The first run's clear is slow and cannot be cancelled; the run then returns its result normally.
                kotlin.coroutines.suspendCoroutine<Unit> { c -> release = { c.resumeWith(Result.success(Unit)) } }
            }
            if (command.startsWith("setprop") && !command.endsWith("''")) sets++
            ShellResult(0, if (command == "logcat -d -s GreenProbe:I") (if (sets == 1) works else noSignal) else "", "")
        }
        val run = GreenTestRun(this, test)
        run.start()
        while (release == null) yield()
        run.cancel(GreenTestOutcome.Cancelled)
        run.start() // retry while the first run is still clearing
        assertEquals(true, run.state.value.running)
        release?.invoke()
        coroutineContext.job.children.forEach { it.join() }
        // Only the retry's own result is shown, never the first run's Works.
        assertEquals(GreenTestOutcome.Finished(GreenLightResult.NoSignal(10, mapOf(0 to 1, -1 to 9))), run.state.value.outcome)
    }

    @Test fun anExtraTestKeepsItsModeForTheRetry() = runBlocking {
        val log = "I GreenProbe: PPG_ON_DEMAND[GREEN] standalone 4242 start\n" +
            "I GreenProbe: PPG_ON_DEMAND[GREEN] standalone 4242 done: n=10 st={-1:10}"
        val commands = mutableListOf<String>()
        val run = GreenTestRun(this, test(commands, {}, log))
        run.start(GreenLightMode.OnDemand)
        assertEquals(GreenLightMode.OnDemand, run.state.value.mode)
        coroutineContext.job.children.forEach { it.join() }
        val expected = GreenTestOutcome.Finished(
            GreenLightReport(GreenLightMode.OnDemand, mapOf(GreenLightSource.OnDemand to GreenLightResult.NoSignal(10, mapOf(-1 to 10)))),
        )
        assertEquals(expected, run.state.value.outcome)
        run.retry()
        coroutineContext.job.children.forEach { it.join() }
        assertEquals(2, commands.count { it == "setprop debug.shminterop.green_probe_mode on_demand@4242" })
        assertEquals(expected, run.state.value.outcome)
    }
}
