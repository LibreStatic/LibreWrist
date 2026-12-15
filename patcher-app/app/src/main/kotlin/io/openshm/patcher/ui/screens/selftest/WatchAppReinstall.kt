package io.openshm.patcher.ui.screens.selftest

import io.openshm.patcher.ui.screens.install.SignerMatch
import java.io.IOException
import kotlinx.coroutines.delay

/** Why the self-test's reinstall of the watch app stopped. */
enum class ReinstallProblem {
    /** Nothing changed: the built APK is missing, changed or not the one recorded. */
    BuildFile,

    /** Nothing changed: the package is not installed on the watch as a user app. */
    NotUserApp,

    /** Nothing changed: our key did not sign the installed copy (or its signer cannot be read). */
    Signer,

    /** Nothing changed: the watch could not be reached or read. */
    Unreachable,

    /** The uninstall failed; the app is still installed. */
    Uninstall,

    /** The app was uninstalled (data kept) and the install failed twice: "Install on your watch" must run again. */
    Install,

    /** Reinstalled, but new access needs the install step's review first (the stored confirmation does not cover it). */
    GrantsReview,

    /** Reinstalled, but some access (app ops, battery allow-list) could not be applied again. */
    GrantsFailed,
}

/** What re-applying the watch app's access after the install came to. */
enum class GrantsResult { Applied, NeedsReview, Failed }

/** How a [WatchAppReinstall.run] ended. */
sealed interface ReinstallResult {
    /** The phone's Wear Data Layer sees the watch app again. */
    data object Seen : ReinstallResult

    /** Reinstalled, but the phone did not see it within the wait; the checks run again anyway. */
    data object NotSeenYet : ReinstallResult

    data class Stopped(val problem: ReinstallProblem) : ReinstallResult
}

/**
 * The steps of the "reinstall the watch app" fix, over injected actions so it runs in JVM tests. Google Play
 * services deletes an app's Wear capability items when the app is uninstalled (`-k` keeps its data), and
 * the reinstall publishes them again with new sequence numbers, which a phone that missed the old ones then
 * receives. Nothing is uninstalled unless every precondition holds: the built APK is the recorded one, the
 * package is a user app on the watch and our key signed it.
 */
class WatchAppReinstall(
    /** True when the recorded build file exists and its SHA-256 matches the record. */
    private val buildFileIntact: suspend () -> Boolean,
    /** True when the package is installed on the watch as a user app (not missing, not a system package). */
    private val isUserApp: suspend () -> Boolean,
    /** Who signed the copy on the watch. */
    private val signer: suspend () -> SignerMatch,
    /** `pm uninstall -k --user 0`; true on success. */
    private val uninstallKeepData: suspend () -> Boolean,
    /** Reads which access is granted now, before the uninstall (the reinstall resets app ops and the battery allow-list); failures are ignored. */
    private val rememberGrants: suspend () -> Unit = {},
    /** Installs the built APK; true on success. */
    private val install: suspend () -> Boolean,
    /** Applies the access the app had again, within the stored confirmation; runs right after a successful install. */
    private val reapplyGrants: suspend () -> GrantsResult,
    /** True when the phone's Wear Data Layer sees the watch app ([classifyWearDataLayer] says Seen). */
    private val phoneSeesWatch: suspend () -> Boolean,
    /** Short facts only; never dumps. */
    private val log: (String) -> Unit = {},
    private val pause: suspend (Long) -> Unit = { delay(it) },
    /** Called when the wait for the phone starts, so the screen can say so. */
    private val onWaiting: () -> Unit = {},
) {
    suspend fun run(): ReinstallResult {
        try {
            if (!buildFileIntact()) return stop(ReinstallProblem.BuildFile)
            if (!isUserApp()) return stop(ReinstallProblem.NotUserApp)
            if (signer() != SignerMatch.Ours) return stop(ReinstallProblem.Signer)
        } catch (e: IOException) {
            log("reinstall preconditions not read: ${e.javaClass.simpleName}")
            return stop(ReinstallProblem.Unreachable)
        }
        try {
            rememberGrants()
        } catch (e: IOException) {
            log("reinstall: access not read before the uninstall: ${e.javaClass.simpleName}")
        }
        val removed = try {
            uninstallKeepData()
        } catch (e: IOException) {
            log("reinstall uninstall failed: ${e.javaClass.simpleName}")
            false
        }
        if (!removed) return stop(ReinstallProblem.Uninstall)
        // Once the app is gone it must come back: one more try before telling the user to install again.
        if (!(attemptInstall() || attemptInstall())) return stop(ReinstallProblem.Install)
        val grants = try {
            reapplyGrants()
        } catch (e: IOException) {
            log("reinstall: access not applied again: ${e.javaClass.simpleName}")
            GrantsResult.Failed
        }
        when (grants) {
            GrantsResult.Applied -> Unit
            GrantsResult.NeedsReview -> return stop(ReinstallProblem.GrantsReview)
            GrantsResult.Failed -> return stop(ReinstallProblem.GrantsFailed)
        }
        onWaiting()
        var waited = 0L
        while (waited < WAIT_MS) {
            pause(POLL_MS)
            waited += POLL_MS
            val seen = try {
                phoneSeesWatch()
            } catch (e: IOException) {
                false
            }
            if (seen) return ReinstallResult.Seen.also { log("reinstall: the phone sees the watch app after ${waited / 1000} s") }
        }
        log("reinstall: the phone did not see the watch app within ${WAIT_MS / 1000} s")
        return ReinstallResult.NotSeenYet
    }

    private suspend fun attemptInstall(): Boolean = try {
        install()
    } catch (e: IOException) {
        log("reinstall install failed: ${e.javaClass.simpleName}")
        false
    }

    private fun stop(problem: ReinstallProblem): ReinstallResult.Stopped {
        log("reinstall stopped: $problem")
        return ReinstallResult.Stopped(problem)
    }

    companion object {
        const val POLL_MS = 5_000L
        const val WAIT_MS = 60_000L
    }
}
