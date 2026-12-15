package io.openshm.patcher.ui.screens.install

import io.openshm.patcher.R
import io.openshm.patcher.adb.BridgeStart
import io.openshm.patcher.adb.Grant as AdbGrant
import io.openshm.patcher.adb.GrantReport
import io.openshm.patcher.adb.InstallResult
import io.openshm.patcher.adb.SelfAdbState
import io.openshm.patcher.build.BuiltBuild
import io.openshm.patcher.data.AppCatalogue
import io.openshm.patcher.data.Device
import io.openshm.patcher.data.OutputApp
import io.openshm.patcher.device.PackageKind
import io.openshm.patcher.device.PhoneGrants
import io.openshm.patcher.device.PhoneInstaller
import io.openshm.patcher.device.UninstallResult
import io.openshm.patcher.ui.components.CheckStatus
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** The phase of the Wireless debugging fallback the screen shows; null phase means it is not in use. */
internal fun SelfAdbState.toPhase(): SelfAdbPhase? = when (this) {
    SelfAdbState.Idle -> null
    SelfAdbState.WaitingForPairingService -> SelfAdbPhase.WaitingForService
    SelfAdbState.AmbiguousService -> SelfAdbPhase.Ambiguous
    is SelfAdbState.WaitingForCode -> if (lastFailure == null) SelfAdbPhase.WaitingForCode else SelfAdbPhase.WrongCode
    SelfAdbState.Reconnecting -> SelfAdbPhase.Reconnecting
    SelfAdbState.Pairing, SelfAdbState.WaitingForConnectService, SelfAdbState.Connecting -> SelfAdbPhase.Connecting
    is SelfAdbState.Connected -> SelfAdbPhase.Granting
    is SelfAdbState.Failed -> SelfAdbPhase.Failed
}

/**
 * Installs the phone outputs of the last build through the platform installer, one after the
 * other, and keeps the grant rows in step with what the system says. Plain code over
 * [PhoneInstaller] and [PhoneGrants] so it runs in JVM tests; [InstallPhoneViewModel] wraps it.
 *
 * Nothing is uninstalled unless the user confirms it: [reinstall] for a package whose copy another key
 * signed (never a system app, never a package outside the build), and [removeLeftoversOnly] for copies of
 * an earlier prefix that our key signed (never part of a run). A run can be started again after a stop:
 * installed items are not sent again. Grants that only the user can change are not waited for: the run
 * ends once every package is installed, and [refresh] updates the rows when the screen is shown again. A
 * grant [applied] lists that reads as off was turned off by the user and is never applied again by itself.
 */
internal class PhoneInstallRunner(
    installer: PhoneInstaller,
    private val grants: PhoneGrants,
    private val build: () -> BuiltBuild?,
    private val prefix: () -> String,
    private val lockPrefix: () -> Unit,
    private val log: (String) -> Unit = {},
    /** The catalogue outputs, to recognise bridge and Samsung Health+ copies of an earlier prefix; empty turns the cleanup off. */
    private val outputs: List<OutputApp> = emptyList(),
    private val ownPackage: String = "",
    /** Called with the output id once that output is installed (Home's restored outputs forget it). */
    private val onInstalled: (String) -> Unit = {},
    /**
     * True when the phone bridge's status provider reports its service running for this authority.
     * False, or a thrown [IOException] or [RuntimeException], means the service was not seen running.
     * Callers that do not ask leave the row off.
     */
    private val bridgeServiceRunning: (String) -> Boolean = { true },
    /** Pause between status reads after [startBridge] sent the START broadcast, while the service boots. */
    private val bridgeStatusPollMs: Long = BRIDGE_STATUS_POLL_MS,
    /** The grants each output got from earlier runs (see [reconcileGrants]). */
    private val applied: io.openshm.patcher.data.AppliedGrantStore = io.openshm.patcher.data.MemoryAppliedGrants(),
    /** Whether our key signed an installed package; only [SignerMatch.Ours] leftovers are offered for removal. */
    private val signerCheck: (String) -> SignerMatch = { SignerMatch.Unknown },
    /** Whether the stored confirmation covers this run; checked before anything is installed or granted. */
    private val consented: () -> Boolean = { true },
    /** Where removed leftover copies are recorded. */
    private val journal: io.openshm.patcher.data.SetupJournal? = null,
) {
    private val platformInstaller = installer

    /**
     * Replaces the installer for the runs that follow (unattended mode installs through the phone's
     * own ADB session); null goes back to the platform installer given at construction.
     */
    @Volatile
    var installerOverride: PhoneInstaller? = null

    private val installer: PhoneInstaller get() = installerOverride ?: platformInstaller

    private var locked = false
    private var bridgeStartSent = false
    private val refreshLock = ReentrantLock()

    suspend fun run(state: MutableStateFlow<InstallUiState>) {
        if (!consentGate(state, consented)) return
        locked = false
        bridgeStartSent = false
        state.update {
            it.copy(
                running = true, errorRes = null, errorDetail = null, adbInstallRestricted = false, needsUnknownSources = false, conflict = null, confirmingReinstall = false,
                removingLeftovers = emptyList(), leftoversKept = emptyList(), bridgeNeedsOpen = false, confirmingLeftovers = false,
            )
        }
        try {
            walk(state)
            if (bridgeStartSent) awaitBridgeService(state.value.items)
        } finally {
            finishRun(state)
        }
    }

    private suspend fun walk(state: MutableStateFlow<InstallUiState>) {
        if (state.value.items.any { it.status != CheckStatus.Passed } && !installer.canInstallPackages()) {
            state.update { it.copy(needsUnknownSources = true) }
            fail(state, R.string.install_error_unknown_sources)
            return
        }
        val files = resolveBuildFiles(state, build(), prefix()) ?: return
        // Copies of an earlier prefix are not removed here: that is its own action, after its own confirmation.
        for (index in state.value.items.indices) {
            val item = state.value.items[index]
            if (item.status == CheckStatus.Passed) continue
            if (!install(state, index, files.getValue(item.outputId))) return
            startBridge(item)
        }
    }

    /**
     * Copies of a `singleCopy` output under an earlier prefix (found through the notification listeners
     * and launcher apps the phone shows us), user apps only, split by signer: only the ones our key signed
     * may be removed. System packages are never returned. Failures are only logged. Reads go to the
     * platform installer, whatever installs.
     */
    private fun findLeftovers(): LeftoverScan {
        if (outputs.isEmpty()) return LeftoverScan()
        val found = try {
            LeftoverBridges.find(outputs, Device.Phone, prefix(), platformInstaller.ownCandidatePackages(), setOf(ownPackage))
        } catch (e: RuntimeException) {
            log("leftover copies not listed: ${e.javaClass.simpleName}")
            return LeftoverScan()
        }
        val user = found.filter {
            try {
                platformInstaller.packageKind(it) == PackageKind.User
            } catch (e: RuntimeException) {
                log("leftover copy $it not checked: ${e.javaClass.simpleName}")
                false
            }
        }
        return splitBySigner(user) { pkg ->
            try {
                signerCheck(pkg)
            } catch (e: RuntimeException) {
                SignerMatch.Unknown
            }
        }
    }

    /**
     * Removes the bridge and Samsung Health+ copies an earlier prefix left on the phone and our key signed,
     * through the platform installer, so Android asks the user to confirm each one. System packages and
     * packages another key signed are never touched. Failures are only logged.
     */
    private suspend fun removeLeftovers(state: MutableStateFlow<InstallUiState>) {
        val leftovers = findLeftovers().ours
        if (leftovers.isEmpty()) return
        // Shown before the system's confirmation appears, so the user knows what it is about.
        state.update { it.copy(removingLeftovers = leftovers) }
        try {
            for (pkg in leftovers) {
                try {
                    when (val result = platformInstaller.uninstall(pkg)) {
                        UninstallResult.Success -> {
                            log("removed leftover copy $pkg")
                            journal?.removed(Device.Phone, pkg)
                        }
                        is UninstallResult.Failure -> {
                            log("leftover copy $pkg not removed: ${result.message}")
                            keep(state, pkg)
                        }
                    }
                } catch (e: IOException) {
                    log("leftover copy $pkg not removed: ${e.javaClass.simpleName}")
                    keep(state, pkg)
                } catch (e: RuntimeException) {
                    log("leftover copy $pkg not removed: ${e.javaClass.simpleName}")
                    keep(state, pkg)
                }
            }
        } finally {
            state.update { it.copy(removingLeftovers = emptyList()) }
        }
    }

    /** Removes only the leftovers (the confirmed "Remove old copies" action), then re-reads the state. */
    suspend fun removeLeftoversOnly(state: MutableStateFlow<InstallUiState>) {
        state.update { it.copy(running = true, leftoversKept = emptyList(), confirmingLeftovers = false) }
        try {
            removeLeftovers(state)
        } finally {
            finishRun(state)
        }
    }

    private fun keep(state: MutableStateFlow<InstallUiState>, pkg: String) {
        state.update { it.copy(leftoversKept = it.leftoversKept + pkg) }
    }

    /**
     * Starts a bridge once it is installed (clears the stopped state so boot delivery works from
     * then on). The grants the user still has to give do not matter for this. Never fails the run.
     */
    private fun startBridge(item: InstallItem) {
        val out = AppCatalogue.current.outputs.firstOrNull { it.id == item.outputId } ?: return
        val start = out.start ?: return
        val action = out.startAction(prefix()) ?: return
        try {
            installer.startBridge(item.packageName, start.receiver, BridgeStart.requireAction(action))
            bridgeStartSent = true
        } catch (e: RuntimeException) {
            log("start request for ${item.outputId} failed: ${e.javaClass.simpleName}")
        }
    }

    /** True when the package is installed. */
    private suspend fun install(state: MutableStateFlow<InstallUiState>, index: Int, file: File): Boolean {
        val item = state.value.items[index]
        state.update { it.updateItem(index) { i -> i.copy(status = CheckStatus.Running, progress = 0f) } }
        // Hashes both files (tens of MB): off the main thread.
        if (withContext(Dispatchers.IO) { installer.isUpToDate(file, item.packageName) }) {
            // Left from an earlier run (the screen was recreated): same version and key, nothing to send.
            return markInstalled(state, index)
        }
        // A fresh install starts without grants: what earlier runs applied went with the old copy.
        forgetGrantsIfMissing(item)
        val result = try {
            installer.install(file, item.packageName) { fraction ->
                state.update { it.updateItem(index) { i -> i.copy(progress = fraction.coerceIn(0f, 1f)) } }
            }
        } catch (e: IOException) {
            state.update { it.updateItem(index) { i -> i.copy(status = CheckStatus.Failed, progress = null) } }
            fail(state, R.string.install_error_failed, e.message)
            return false
        }
        return when (result) {
            is InstallResult.Success -> markInstalled(state, index)
            is InstallResult.Failure -> {
                state.update { it.updateItem(index) { i -> i.copy(status = CheckStatus.Failed, progress = null) } }
                val detail = listOfNotNull(result.code, result.message.ifBlank { null }).distinct().joinToString(": ")
                val offered = isSignatureConflict(result.code, result.message) && offerReinstall(
                    state, index, Device.Phone,
                    owned = build().owns(item, prefix()),
                    kind = installer.packageKind(item.packageName),
                    detail = detail,
                )
                if (!offered) {
                    fail(state, installFailureRes(result.code), detail)
                    if (result.code == INSTALL_FAILED_USER_RESTRICTED) state.update { it.copy(adbInstallRestricted = true) }
                }
                false
            }
        }
    }

    /**
     * The user confirmed replacing the copy that another key signed: uninstalls it (the system asks
     * once more), then runs again so the install is retried. Does nothing without an offered conflict.
     */
    suspend fun reinstall(state: MutableStateFlow<InstallUiState>) {
        if (!consentGate(state, consented)) return
        state.update { it.copy(running = true) }
        val conflictOutput = state.value.conflict?.outputId
        val removed = try {
            uninstallConflict(
                state,
                owns = { build().owns(it, prefix()) },
                kind = { installer.packageKind(it) },
                uninstall = installer::uninstall,
                ioError = { R.string.install_error_failed },
            )
        } finally {
            state.update { it.copy(running = false) }
        }
        if (removed) {
            // The removed copy took its grants along: none of them counts as turned off by the user.
            conflictOutput?.let { applied.forget(it) }
            run(state)
        }
    }

    private fun forgetGrantsIfMissing(item: InstallItem) {
        val missing = try {
            platformInstaller.packageKind(item.packageName) == PackageKind.Missing
        } catch (e: RuntimeException) {
            false
        }
        if (missing) applied.forget(item.outputId)
    }

    private fun markInstalled(state: MutableStateFlow<InstallUiState>, index: Int): Boolean {
        state.update { it.updateItem(index) { i -> i.copy(status = CheckStatus.Passed, progress = null) } }
        if (!locked) {
            locked = true
            lockPrefix()
        }
        onInstalled(state.value.items[index].outputId)
        return true
    }

    /**
     * Re-reads the grant rows of the installed items from the system and clears the "allow
     * installing" stop once it was given, lists the leftover copies still on the phone, and asks
     * whether the installed phone bridge's service is running. Does nothing while a run is in progress.
     */
    fun refresh(state: MutableStateFlow<InstallUiState>) = refreshLock.withLock {
        if (state.value.running) return
        applyRefresh(state, clearRunning = false)
    }

    /**
     * Ends a run by reading the post-run state (grants, leftovers, bridge service status) and
     * publishing it in the same state update that clears [InstallUiState.running], so completion is
     * never exposed before [InstallUiState.bridgeNeedsOpen] is known.
     */
    private fun finishRun(state: MutableStateFlow<InstallUiState>) = refreshLock.withLock {
        applyRefresh(state, clearRunning = true)
    }

    private fun applyRefresh(state: MutableStateFlow<InstallUiState>, clearRunning: Boolean) {
        val leftovers = findLeftovers()
        val bridgeNeedsOpen = bridgeNeedsOpen(state.value.items)
        state.update { current ->
            if (!clearRunning && current.running) return@update current
            val items = current.items.map { item ->
                if (item.status == CheckStatus.Passed) {
                    item.copy(grants = reconcileGrants(item.outputId, grants.refresh(item.packageName, item.grants), applied))
                } else item
            }
            val allowed = current.needsUnknownSources && installer.canInstallPackages()
            current.copy(
                running = if (clearRunning) false else current.running,
                items = items,
                leftoversFound = leftovers.ours,
                leftoversForeign = leftovers.foreign,
                needsUnknownSources = current.needsUnknownSources && !allowed,
                errorRes = if (allowed) null else current.errorRes,
                errorDetail = if (allowed) null else current.errorDetail,
                bridgeNeedsOpen = bridgeNeedsOpen,
            )
        }
    }

    /**
     * True when the phone bridge is installed and its service was not seen running. A status read
     * that fails counts as not running: the screen then offers to open the bridge. No phone bridge
     * in this setup, or one that is not installed yet, leaves the row off.
     */
    private fun bridgeNeedsOpen(items: List<InstallItem>): Boolean {
        val authority = installedBridgeAuthority(items) ?: return false
        return !bridgeServiceSeenRunning(authority)
    }

    /**
     * Gives a freshly broadcast START a moment to spin up the bridge process and its foreground
     * service before [refresh] decides whether the user still has to open the bridge manually.
     */
    private suspend fun awaitBridgeService(items: List<InstallItem>) {
        val authority = installedBridgeAuthority(items) ?: return
        repeat(BRIDGE_STATUS_POLLS) {
            if (bridgeServiceSeenRunning(authority)) return
            if (bridgeStatusPollMs > 0) delay(bridgeStatusPollMs)
        }
    }

    private fun installedBridgeAuthority(items: List<InstallItem>): String? {
        val bridge = outputs.firstOrNull { it.device == Device.Phone && it.statusAuthority != null } ?: return null
        val item = items.firstOrNull { it.outputId == bridge.id } ?: return null
        if (item.status != CheckStatus.Passed) return null
        return bridge.statusAuthority(prefix())
    }

    private fun bridgeServiceSeenRunning(authority: String): Boolean = try {
        bridgeServiceRunning(authority)
    } catch (e: CancellationException) {
        throw e
    } catch (e: IOException) {
        log("bridge status not read: ${e.javaClass.simpleName}")
        false
    } catch (e: RuntimeException) {
        log("bridge status not read: ${e.javaClass.simpleName}")
        false
    }

    /**
     * Applies the grants that did not pass to the installed items through [apply] (a shell on this
     * phone over Wireless debugging), then re-reads the rows. True when every required one passed.
     */
    suspend fun grantWithAdb(
        state: MutableStateFlow<InstallUiState>,
        apply: suspend (String, List<AdbGrant>) -> GrantReport,
    ): Boolean {
        if (!consentGate(state, consented)) return false
        state.update { it.copy(running = true, errorRes = null, errorDetail = null) }
        var ok = true
        try {
            for (index in state.value.items.indices) {
                if (state.value.items[index].status != CheckStatus.Passed) continue
                if (!applyItemGrants(state, index, apply) { R.string.install_error_grant }) {
                    ok = false
                    break
                }
            }
        } finally {
            finishRun(state)
        }
        return ok
    }

    private companion object {
        const val BRIDGE_STATUS_POLLS = 5
        const val BRIDGE_STATUS_POLL_MS = 200L
    }
}
