package io.openshm.patcher.ui.screens.devmode

import androidx.annotation.StringRes
import io.openshm.patcher.R
import io.openshm.patcher.adb.AdbException
import io.openshm.patcher.device.HealthPlatformDevMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

/** How one "turn it on for me" attempt ended. */
internal sealed interface EnableResult {
    data object Detected : EnableResult

    /** The taps ran but the mode is not shown. */
    data object NotYet : EnableResult

    /** The settings screen did not show its title. */
    data object TitleNotFound : EnableResult

    /** The attempt failed or took too long; [messageRes] is shown on the screen and [detail] goes to logcat. */
    data class Failed(@StringRes val messageRes: Int, val detail: String) : EnableResult
}

/**
 * Runs [attempt] (true when the mode is shown at the end) for at most [timeoutMs] and turns every
 * failure, including a hang, into a [EnableResult.Failed] the screen shows at once. Cancellation by the
 * caller is not a failure and is rethrown.
 */
internal suspend fun attemptEnable(timeoutMs: Long, attempt: suspend () -> Boolean): EnableResult =
    try {
        if (withTimeout(timeoutMs) { attempt() }) EnableResult.Detected else EnableResult.NotYet
    } catch (e: TimeoutCancellationException) {
        EnableResult.Failed(R.string.devmode_enable_failed, "timed out after $timeoutMs ms")
    } catch (e: CancellationException) {
        throw e
    } catch (e: HealthPlatformDevMode.TitleNotFound) {
        EnableResult.TitleNotFound
    } catch (e: AdbException.Discovery) {
        EnableResult.Failed(R.string.watch_error_asleep, "${e.javaClass.simpleName}: ${e.message}")
    } catch (e: Exception) {
        EnableResult.Failed(R.string.devmode_enable_failed, "${e.javaClass.simpleName}: ${e.message}")
    }
