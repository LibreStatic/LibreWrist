package io.openshm.patcher.ui.screens.greentest

import io.openshm.patcher.adb.ShellResult
import io.openshm.patcher.device.GreenLightPhase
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
        assertEquals(clear, commands.last())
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
}
