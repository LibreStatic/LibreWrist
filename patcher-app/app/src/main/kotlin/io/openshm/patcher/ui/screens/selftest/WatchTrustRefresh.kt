package io.openshm.patcher.ui.screens.selftest

import io.openshm.patcher.data.Device
import io.openshm.patcher.data.SetupJournal
import io.openshm.patcher.data.SetupJournalState
import java.io.IOException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** The codeless helper app the repair installs on the watch for a moment (`patcher-app/trust-refresh`). */
internal const val TRUST_HELPER_PACKAGE = "io.openshm.trustrefresh"

/** The helper's own app label, as its manifest has it. */
internal const val TRUST_HELPER_LABEL = "LibreWrist link helper"

/**
 * The signers recorded for apps the setup installed on the watch, as dumpsys package prints them there. The one
 * recorded for the helper vouches only for the helper itself ([pkg]): a repair is no proof about any other app.
 */
internal fun SetupJournalState.watchSignatures(pkg: String? = null): Set<String> {
    val helper = SetupJournalState.key(Device.Watch, TRUST_HELPER_PACKAGE)
    return signers.filterKeys { it.startsWith("${Device.Watch.name}:") && (it != helper || pkg == TRUST_HELPER_PACKAGE) }
        .values.mapTo(mutableSetOf()) { it.short }
}

/**
 * Clears the journal but the helper's signer, which goes only when the helper does: a helper the revert could not
 * verify may still be on the watch, and after a key change nothing else shows that it is ours.
 */
internal fun SetupJournal.clearButHelper() {
    val signer = read().signer(Device.Watch, TRUST_HELPER_PACKAGE)
    clear()
    signer?.let { installed(Device.Watch, TRUST_HELPER_PACKAGE, it) }
}

/** Why the repair of the watch settings link stopped. */
internal enum class TrustRefreshProblem {
    /** Nothing changed: the watch could not be reached, or this phone's state could not be read. */
    Unreachable,

    /** Nothing changed: the helper APK could not be built and signed. */
    Prepare,

    /** Nothing changed: an app that is not known to be ours has the helper's name ([TrustHelper.Foreign]). */
    NotOurs,

    /** The watch did not take the helper. */
    Install,
}

/** What the watch has under [TRUST_HELPER_PACKAGE]. */
internal enum class TrustHelper {
    Absent,

    /** An earlier repair left it: our key signed it. */
    Ours,

    /** Another key signed it, or its signer cannot be read: never removed. */
    Foreign,
}

/** How a [WatchTrustRefresh.run] ended. */
internal sealed interface TrustRefreshResult {
    /** The phone has processed the watch's data and the helper is gone. */
    data object Fixed : TrustRefreshResult

    /** Processed, but the helper could not be removed from the watch. */
    data object FixedButHelperLeft : TrustRefreshResult

    /** The phone did not process it within the waits; [helperLeft] says whether the helper is still on the watch. */
    data class NotYet(val helperLeft: Boolean) : TrustRefreshResult

    /**
     * No repair was completed, and the watch may have changed: a left helper was removed, or one may still be there.
     * Only running the checks again tells what is on the watch now.
     */
    data object Recheck : TrustRefreshResult

    data class Stopped(val problem: TrustRefreshProblem) : TrustRefreshResult
}

/**
 * The steps of the "repair watch settings" fix, over injected actions so it runs in JVM tests. Google Play services
 * on the watch resends its trusted-peers list only when the content changes: installing an app that declares a
 * trusted peer changes it, and the phone then processes the list. Removing the app changes it back, which sends it
 * once more. The helper never stays on the watch: once its install was attempted it is looked for and uninstalled,
 * also after a failure or a cancellation. An app under its name that our key did not sign is never uninstalled.
 */
internal class WatchTrustRefresh(
    /** The state before anything changes; [IOException] when the watch cannot be reached. */
    private val readState: suspend () -> WearTrustState,
    /** True when the phone has processed the watch's data by now. */
    private val phoneProcessed: suspend () -> Boolean,
    /** [IOException] when it cannot be told: a failed query never counts as an absent helper. */
    private val helperOnWatch: suspend () -> TrustHelper,
    /** Builds and signs the helper APK; true on success. */
    private val prepare: suspend () -> Boolean,
    /** Installs the prepared helper; true on success. */
    private val install: suspend () -> Boolean,
    /** Uninstalls the helper; true only when it is known to be gone. */
    private val uninstall: suspend () -> Boolean,
    /** Short facts only; never dumps. */
    private val log: (String) -> Unit = {},
    private val pause: suspend (Long) -> Unit = { delay(it) },
    /** Called when the wait for the phone starts, so the screen can say so. */
    private val onWaiting: () -> Unit = {},
) {
    suspend fun run(): TrustRefreshResult {
        val state: WearTrustState
        val before: TrustHelper
        try {
            state = readState()
            if (state != WearTrustState.Processed && state != WearTrustState.Missing) {
                log("watch settings repair: state $state")
                return stop(TrustRefreshProblem.Unreachable)
            }
            before = helperOnWatch()
        } catch (e: IOException) {
            log("watch settings repair: state not read: ${e.javaClass.simpleName}")
            return stop(TrustRefreshProblem.Unreachable)
        }
        if (state == WearTrustState.Processed) {
            return if (before != TrustHelper.Ours || removeHelper()) TrustRefreshResult.Fixed else TrustRefreshResult.FixedButHelperLeft
        }
        // It would block the install, and the cleanup after that must not remove an app that is not ours.
        if (before == TrustHelper.Foreign) return stop(TrustRefreshProblem.NotOurs)
        val prepared = try {
            prepare()
        } catch (e: IOException) {
            log("watch settings repair: helper not prepared: ${e.javaClass.simpleName}")
            false
        }
        if (!prepared) return stop(TrustRefreshProblem.Prepare)
        // An earlier helper may be signed with an earlier key, which an install cannot replace.
        if (before == TrustHelper.Ours && !removeHelper()) return TrustRefreshResult.Recheck

        var installed = false
        var processed = false
        var removed = false
        try {
            installed = attempt("install", install) || attempt("install", install)
            if (installed) {
                onWaiting()
                processed = awaitProcessed(WAIT_MS)
            }
        } finally {
            removed = withContext(NonCancellable) { removeHelper() }
        }
        // A lost connection can hide an install that did land, so a helper that may be left is looked for.
        if (!installed) return if (removed) stop(TrustRefreshProblem.Install) else TrustRefreshResult.Recheck
        // The uninstall changes the list again, so the watch sends it once more.
        if (!processed) processed = awaitProcessed(AFTER_UNINSTALL_WAIT_MS)
        log("watch settings repair: processed=$processed, helper removed=$removed")
        return when {
            !processed -> TrustRefreshResult.NotYet(helperLeft = !removed)
            removed -> TrustRefreshResult.Fixed
            else -> TrustRefreshResult.FixedButHelperLeft
        }
    }

    /** Only removes a helper that an earlier repair left on the watch. */
    suspend fun removeLeftover(): TrustRefreshResult {
        val before = try {
            helperOnWatch()
        } catch (e: IOException) {
            log("watch settings repair: helper not looked for: ${e.javaClass.simpleName}")
            return stop(TrustRefreshProblem.Unreachable)
        }
        if (before == TrustHelper.Ours) removeHelper()
        return TrustRefreshResult.Recheck
    }

    /** True only when the helper is known to be gone. */
    private suspend fun removeHelper(): Boolean = attempt("uninstall", ::removeVerified) || attempt("uninstall", ::removeVerified)

    /** Looks again right before each uninstall: another installer may have put its own app under the name meanwhile. */
    private suspend fun removeVerified(): Boolean = when (helperOnWatch()) {
        TrustHelper.Absent -> true
        TrustHelper.Ours -> uninstall()
        TrustHelper.Foreign -> false
    }

    private suspend fun attempt(name: String, action: suspend () -> Boolean): Boolean = try {
        action()
    } catch (e: IOException) {
        log("watch settings repair: $name failed: ${e.javaClass.simpleName}")
        false
    }

    private suspend fun awaitProcessed(limit: Long): Boolean {
        var waited = 0L
        while (waited < limit) {
            pause(POLL_MS)
            waited += POLL_MS
            val processed = try {
                phoneProcessed()
            } catch (e: IOException) {
                false
            }
            if (processed) return true
        }
        return false
    }

    private fun stop(problem: TrustRefreshProblem): TrustRefreshResult.Stopped {
        log("watch settings repair stopped: $problem")
        return TrustRefreshResult.Stopped(problem)
    }

    companion object {
        const val POLL_MS = 5_000L
        const val WAIT_MS = 60_000L
        const val AFTER_UNINSTALL_WAIT_MS = 30_000L
    }
}
