package io.openshm.patcher

import io.openshm.patcher.adb.AdbException
import io.openshm.patcher.device.HealthPlatformDevMode
import io.openshm.patcher.ui.screens.devmode.EnableResult
import io.openshm.patcher.ui.screens.devmode.attemptEnable
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EnableAttemptTest {
    @Test
    fun enabledModeIsDetected() = runTest {
        assertEquals(EnableResult.Detected, attemptEnable(1_000) { true })
    }

    @Test
    fun tapsWithoutTheModeAreNotYet() = runTest {
        assertEquals(EnableResult.NotYet, attemptEnable(1_000) { false })
    }

    @Test
    fun missingTitleIsReportedAsSuch() = runTest {
        assertEquals(EnableResult.TitleNotFound, attemptEnable(1_000) { throw HealthPlatformDevMode.TitleNotFound() })
    }

    @Test
    fun failedEnableBecomesAnError() = runTest {
        val r = attemptEnable(1_000) { throw IOException("connection reset") }
        assertEquals(R.string.devmode_enable_failed, (r as EnableResult.Failed).messageRes)
    }

    @Test
    fun watchNotFoundUsesTheAsleepMessage() = runTest {
        val r = attemptEnable(1_000) { throw AdbException.Discovery("no service") }
        assertEquals(R.string.watch_error_asleep, (r as EnableResult.Failed).messageRes)
    }

    @Test
    fun hungEnableTimesOutIntoAnError() = runTest {
        val r = async { attemptEnable(500) { awaitCancellation() } }
        runCurrent()
        advanceTimeBy(499)
        assertTrue(!r.isCompleted)
        advanceTimeBy(2)
        val result = r.await()
        assertEquals(R.string.devmode_enable_failed, (result as EnableResult.Failed).messageRes)
    }

    @Test
    fun slowButHealthyEnableIsNotCutOff() = runTest {
        assertEquals(EnableResult.Detected, attemptEnable(60_000) { delay(30_000); true })
    }

    @Test
    fun callerCancellationIsNotAFailure() = runTest {
        val job = async { attemptEnable(60_000) { awaitCancellation() } }
        runCurrent()
        job.cancel()
        try {
            job.await()
            fail("expected cancellation")
        } catch (e: CancellationException) {
            // expected
        }
    }

    @Test
    fun retryAfterAFailureSucceeds() = runTest {
        var calls = 0
        val attempt: suspend () -> Boolean = { if (++calls == 1) throw IOException("down") else true }
        assertTrue(attemptEnable(1_000, attempt) is EnableResult.Failed)
        assertEquals(EnableResult.Detected, attemptEnable(1_000, attempt))
        assertEquals(2, calls)
    }
}
