package io.openshm.patcher.ui.screens.install

import androidx.annotation.StringRes
import io.openshm.patcher.R
import io.openshm.patcher.adb.AdbException
import io.openshm.patcher.adb.InstallResult
import io.openshm.patcher.build.BuiltBuild
import io.openshm.patcher.data.AppCatalogue
import io.openshm.patcher.data.Device
import io.openshm.patcher.data.OutputApp
import io.openshm.patcher.device.PackageKind
import io.openshm.patcher.device.UninstallResult
import io.openshm.patcher.device.WatchDevice
import io.openshm.patcher.device.toAdbGrant
import io.openshm.patcher.ui.components.CheckStatus
import java.io.File
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** What identifies an APK to the package manager: its versionCode and the short digests of its signing certificates ([certificateShortHash]). */
internal data class ApkIdentity(val versionCode: Long, val signers: Set<String>)

/** Maps a failed ADB call to the message the install and disable screens show. */
@StringRes
internal fun watchErrorRes(e: IOException): Int = when (e) {
    is AdbException.PairingRequired, is AdbException.AuthenticationRejected, is AdbException.RestartRequired ->
        R.string.watch_error_pairing
    is AdbException.Discovery -> R.string.watch_error_asleep
    else -> R.string.watch_error_unreachable
}

/**
 * Installs the watch outputs of the last build, one after the other, and applies each one's grants.
 * Plain code over [WatchDevice] so it runs in JVM tests; [InstallWatchViewModel] only wraps it.
 *
 * Nothing is uninstalled unless the user confirms it: [reinstall] for a package whose copy another key
 * signed (never a system package, never a package outside the build), and [removeLeftoversOnly] for bridge
 * copies of an earlier prefix that our key signed (never part of a run). A run can be started again after a
 * stop: items that are installed are not sent again, nor are packages the watch already has from these exact
 * bytes. Grants are read back first: granted ones are not sent again, and one that an earlier run applied
 * ([applied]) and the watch now reports off was turned off by the user and stays off.
 */
internal class WatchInstallRunner(
    private val device: WatchDevice,
    private val build: () -> BuiltBuild?,
    private val prefix: () -> String,
    private val lockPrefix: () -> Unit,
    private val log: (String) -> Unit = {},
    private val pause: suspend (Long) -> Unit = { delay(it) },
    /** The catalogue outputs, to recognise bridge copies of an earlier prefix; empty turns the cleanup off. */
    private val outputs: List<OutputApp> = emptyList(),
    private val ownPackage: String = "",
    /** Called with the output id once that output is installed (Home's restored outputs forget it). */
    private val onInstalled: (String) -> Unit = {},
    /** The boolean START extras for an output (catalogue `start.switches`), e.g. alarm sync off when its app is skipped. */
    private val startExtras: (OutputApp) -> Map<String, Boolean> = { emptyMap() },
    /** The grants each output got from earlier runs. */
    private val applied: io.openshm.patcher.data.AppliedGrantStore = io.openshm.patcher.data.MemoryAppliedGrants(),
    /** The short signer digests of our key (see [certificateShortHash]); empty leaves every leftover alone. */
    private val ownSignatures: () -> Set<String> = { emptySet() },
    /** The phone bridge, to link the two bridges ([BridgePairer]); null skips the linking. */
    private val phoneBridge: () -> PhoneBridgeLink? = { null },
    /** Whether the stored confirmation covers this run; checked before anything is installed or granted. */
    private val consented: () -> Boolean = { true },
    /** Where the setting values before the first change and the removed leftovers are recorded. */
    private val journal: io.openshm.patcher.data.SetupJournal? = null,
    /** The versionCode and signer digests of a local APK, or null when unreadable (then the app is sent again). */
    private val apkIdentity: (File) -> ApkIdentity? = { null },
    /** True for outputs built from our own code (`from.ownApp`), whose versionCode we bump; vendor-based outputs are false. */
    private val isOwnApp: (String) -> Boolean = { id ->
        AppCatalogue.current.outputs.firstOrNull { it.id == id }?.let { it.inputId == null && it.chinaInputId == null } == true
    },
    /** Outputs a repair wants sent even with the same versionCode and signer (the self-test says the bytes differ); only identical bytes skip them. */
    private val forceInstall: () -> Set<String> = { emptySet() },
) {
    private var locked = false

    suspend fun run(state: MutableStateFlow<InstallUiState>) {
        if (!consentGate(state, consented)) return
        locked = false
        state.update { it.copy(running = true, errorRes = null, errorDetail = null, conflict = null, confirmingReinstall = false, confirmingLeftovers = false, leftoversKept = emptyList()) }
        try {
            device.stayAwake { walk(state) }
        } catch (e: IOException) {
            // A call outside the per-item handlers (grants, bridge start) lost the watch: end the run with a message.
            state.update { s -> s.copy(items = s.items.map { if (it.status == CheckStatus.Running) it.copy(status = CheckStatus.Failed, progress = null) else it }) }
            fail(state, if (e is AdbException) watchErrorRes(e) else R.string.watch_error_unreachable, e.message)
        } finally {
            state.update { it.copy(running = false) }
        }
    }

    private suspend fun walk(state: MutableStateFlow<InstallUiState>) {
        val files = resolveBuildFiles(state, build(), prefix()) ?: return
        // Reaching the watch (and the leftover cleanup) takes seconds: show the first pending item as
        // working right away instead of a screen that seems idle until its upload starts.
        val first = state.value.items.indexOfFirst { it.status != CheckStatus.Passed }
        if (first >= 0) state.update { it.updateItem(first) { item -> item.copy(status = CheckStatus.Running, progress = null) } }
        // Copies of an earlier prefix are only listed here; removing them is its own confirmed action.
        val scan = findLeftovers()
        state.update { it.copy(leftoversFound = scan.ours, leftoversForeign = scan.foreign) }
        for (index in state.value.items.indices) {
            val item = state.value.items[index]
            if (item.status != CheckStatus.Passed) {
                if (!install(state, index, files.getValue(item.outputId))) return
            }
            if (!grant(state, index)) return
            startBridge(state, index)
        }
    }

    /**
     * The bridge copies an earlier prefix left on the watch (they compete with the current bridge for the
     * phone link), user packages only, split by signer: only the ones our key signed may be removed; an
     * unreadable signer counts as another key's. Failures are only logged.
     */
    private suspend fun findLeftovers(): LeftoverScan {
        if (outputs.isEmpty()) return LeftoverScan()
        val candidates = try {
            LeftoverBridges.find(outputs, Device.Watch, prefix(), device.listPackages(), setOf(ownPackage))
                .filter { device.packageKind(it) == PackageKind.User }
        } catch (e: IOException) {
            log("leftover bridges not listed: ${e.javaClass.simpleName}")
            return LeftoverScan()
        } catch (e: UnsupportedOperationException) {
            return LeftoverScan()
        }
        val ours = ownSignatures()
        val found = candidates.associateWith { pkg ->
            try {
                signerMatch(device.signatureHashes(pkg), ours)
            } catch (e: IOException) {
                SignerMatch.Unknown
            } catch (e: IllegalArgumentException) {
                SignerMatch.Unknown
            }
        }
        return splitBySigner(candidates) { found.getValue(it) }
    }

    /**
     * The confirmed "Remove old copies" action: removes the leftover bridges our key signed (companion
     * associations first, then the package, with its data), re-checking each one first. Packages another
     * key signed, system packages and anything outside the leftover list are never touched.
     */
    suspend fun removeLeftoversOnly(state: MutableStateFlow<InstallUiState>) {
        state.update { it.copy(running = true, confirmingLeftovers = false, leftoversKept = emptyList()) }
        try {
            device.stayAwake {
                val scan = findLeftovers()
                state.update { it.copy(removingLeftovers = scan.ours) }
                for (pkg in scan.ours) {
                    val removed = try {
                        dropAssociations(pkg)
                        when (val result = device.uninstall(pkg)) {
                            UninstallResult.Success -> true.also { log("removed leftover bridge $pkg") }
                            is UninstallResult.Failure -> false.also { log("leftover bridge $pkg not removed: ${result.message}") }
                        }
                    } catch (e: IOException) {
                        false.also { log("leftover bridge $pkg not removed: ${e.javaClass.simpleName}") }
                    } catch (e: UnsupportedOperationException) {
                        false.also { log("leftover bridge $pkg not removed: unsupported") }
                    }
                    if (removed) journal?.removed(Device.Watch, pkg) else state.update { it.copy(leftoversKept = it.leftoversKept + pkg) }
                }
                val after = findLeftovers()
                state.update { it.copy(leftoversFound = after.ours, leftoversForeign = after.foreign) }
            }
        } finally {
            state.update { it.copy(running = false, removingLeftovers = emptyList()) }
        }
    }

    private suspend fun dropAssociations(pkg: String) {
        try {
            for (association in device.companionAssociations().filter { it.packageName == pkg }) {
                device.disassociateCompanion(pkg, association.mac)
            }
        } catch (e: IOException) {
            log("companion associations of $pkg not removed: ${e.javaClass.simpleName}")
        } catch (e: UnsupportedOperationException) {
            log("companion associations of $pkg not removed: unsupported")
        }
    }

    /**
     * Starts a bridge once it is installed and granted (clears the stopped state). Never fails the run.
     * The start and the companion link can take most of a minute on a slow watch (it waits for the
     * bridge to reach the phone), so the item shows as working meanwhile instead of a screen that seems idle.
     */
    private suspend fun startBridge(state: MutableStateFlow<InstallUiState>, index: Int) {
        val item = state.value.items[index]
        val out = AppCatalogue.current.outputs.firstOrNull { it.id == item.outputId } ?: return
        val start = out.start ?: return
        val action = out.startAction(prefix()) ?: return
        state.update { it.updateItem(index) { i -> i.copy(status = CheckStatus.Running, progress = null) } }
        try {
            startAndLink(state, item, out, start.receiver, action)
        } finally {
            state.update { it.updateItem(index) { i -> i.copy(status = CheckStatus.Passed) } }
        }
    }

    private suspend fun startAndLink(state: MutableStateFlow<InstallUiState>, item: InstallItem, out: OutputApp, receiver: String, action: String) {
        try {
            device.startBridge(item.packageName, receiver, action, startExtras(out))
        } catch (e: IOException) {
            log("start request for ${item.outputId} failed: ${e.javaClass.simpleName}")
            return
        } catch (e: IllegalArgumentException) {
            log("start request for ${item.outputId} rejected: ${e.javaClass.simpleName}")
            return
        }
        if (out.companionLink) {
            // The bridges pin each other's key first; the companion link then waits for the phone
            // address, which the watch records only after an authenticated session.
            val pairing = BridgePairer(device, phoneBridge(), log, pause).pair(item.packageName)
            state.update { it.copy(bridgeNotice = pairing.noticeRes()) }
            CompanionLinker(device, log, pause).link(item.packageName, receiver, action)
        }
    }

    /** True when the package is installed. */
    private suspend fun install(state: MutableStateFlow<InstallUiState>, index: Int, file: File): Boolean {
        val item = state.value.items[index]
        // No bar until bytes flow: the up-to-date check and install-create come first.
        state.update { it.updateItem(index) { item -> item.copy(status = CheckStatus.Running, progress = null) } }
        val upToDate = try {
            device.isUpToDate(item.packageName, file)
        } catch (e: IOException) {
            false // the install below reports a broken link
        }
        if (upToDate) {
            log("${item.outputId} already installed from this build, not sent again")
            return markInstalled(state, index)
        }
        // Only our own apps: their versionCode changes with every release. A patched vendor app keeps
        // the vendor's versionCode, so a patch change would look up to date. A repair skips this shortcut:
        // the self-test found different bytes, so an unchanged versionCode must not keep the old copy.
        val identity = if (!isOwnApp(item.outputId) || item.outputId in forceInstall()) null else try {
            sameIdentity(item.packageName, file)
        } catch (e: IOException) {
            null // the install below reports a broken link
        }
        if (identity != null) {
            log("${item.outputId} up to date (versionCode ${identity.versionCode}, same signer), not sent again")
            return markInstalled(state, index)
        }
        // A fresh install starts without grants: what earlier runs applied went with the old copy.
        var fresh = false
        try {
            if (device.packageKind(item.packageName) == PackageKind.Missing) {
                applied.forget(item.outputId)
                fresh = true
            }
        } catch (e: IOException) {
            // the install below reports a broken link
        }
        val result = try {
            device.install(file) { fraction ->
                state.update { it.updateItem(index) { item -> item.copy(progress = fraction.coerceIn(0f, 1f)) } }
            }
        } catch (e: IOException) {
            state.update { it.updateItem(index) { item -> item.copy(status = CheckStatus.Failed, progress = null) } }
            fail(state, if (e is AdbException) watchErrorRes(e) else R.string.install_error_failed, e.message)
            return false
        }
        return when (result) {
            is InstallResult.Success -> {
                if (fresh) journal?.freshInstall(Device.Watch, item.packageName)
                markInstalled(state, index)
            }
            is InstallResult.Failure -> {
                state.update { it.updateItem(index) { item -> item.copy(status = CheckStatus.Failed, progress = null) } }
                val detail = listOfNotNull(result.code, result.message).distinct().joinToString(": ")
                val offered = isSignatureConflict(result.code, result.message) && offerReinstall(
                    state, index, Device.Watch,
                    owned = build().owns(item, prefix()),
                    kind = try {
                        device.packageKind(item.packageName)
                    } catch (e: IOException) {
                        PackageKind.System // cannot tell: do not offer a removal
                    },
                    detail = detail,
                )
                if (!offered) fail(state, installFailureRes(result.code), detail)
                false
            }
        }
    }

    /**
     * The APK's identity when the watch copy has the same versionCode and signing certificate; null otherwise or when unsure.
     * Used for our own apps only (see [install]).
     */
    private suspend fun sameIdentity(pkg: String, file: File): ApkIdentity? {
        val local = try {
            apkIdentity(file)
        } catch (e: RuntimeException) {
            null
        } ?: return null
        if (local.signers.isEmpty()) return null
        if (device.installedVersionCode(pkg) != local.versionCode) return null
        val remote = device.signatureHashes(pkg) ?: return null
        return local.takeIf { remote.containsAll(it.signers) }
    }

    private fun markInstalled(state: MutableStateFlow<InstallUiState>, index: Int): Boolean {
        state.update { it.updateItem(index) { item -> item.copy(status = CheckStatus.Passed, progress = null) } }
        if (!locked) {
            locked = true
            lockPrefix()
        }
        onInstalled(state.value.items[index].outputId)
        return true
    }

    /**
     * The user confirmed replacing the copy that another key signed: `pm uninstall` it, then run
     * again so the install is retried. Does nothing without an offered conflict.
     */
    suspend fun reinstall(state: MutableStateFlow<InstallUiState>) {
        if (!consentGate(state, consented)) return
        state.update { it.copy(running = true) }
        val conflictOutput = state.value.conflict?.outputId
        val removed = try {
            uninstallConflict(
                state,
                owns = { build().owns(it, prefix()) },
                kind = device::packageKind,
                uninstall = device::uninstall,
                ioError = ::watchErrorRes,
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

    private suspend fun grant(state: MutableStateFlow<InstallUiState>, index: Int): Boolean {
        readGrants(state, index)
        journalSettings(state.value.items[index])
        val ok = applyItemGrants(state, index, device::applyGrants) { e ->
            if (e is AdbException) watchErrorRes(e) else R.string.install_error_grant
        }
        recordPassed(state, index, applied)
        return ok
    }

    /**
     * Records in the journal the value each setting of [item] has before this run writes it (only the
     * first value is kept, see [io.openshm.patcher.data.SetupJournal.settingChanged]), so the revert can
     * put it back. A setting that cannot be read is not recorded: the revert then asks.
     */
    private suspend fun journalSettings(item: InstallItem) {
        val journal = journal ?: return
        for (row in item.grants) {
            if (row.status == CheckStatus.Passed || row.revoked) continue
            val global = when (row.grant.kind) {
                io.openshm.patcher.data.GrantKind.SecureSetting -> false
                io.openshm.patcher.data.GrantKind.GlobalSetting -> true
                else -> continue
            }
            val key = row.grant.engine?.fields?.get("key") ?: continue
            try {
                val previous = if (global) device.globalSetting(key) else device.secureSetting(key)
                journal.settingChanged(Device.Watch, key, previous)
            } catch (e: IOException) {
                log("setting $key not read before the change: ${e.javaClass.simpleName}")
            } catch (e: UnsupportedOperationException) {
                Unit
            }
        }
    }

    /**
     * Reads the current state of item [index]'s grants before anything is applied (see [seedGrants]). A
     * watch that cannot read them leaves the rows as they are: applying a grant twice changes nothing.
     */
    private suspend fun readGrants(state: MutableStateFlow<InstallUiState>, index: Int) {
        val item = state.value.items[index]
        val mapped = item.grants.map { row ->
            try {
                row.grant.toAdbGrant()
            } catch (e: IllegalArgumentException) {
                null
            }
        }
        val known = mapped.filterNotNull()
        if (known.isEmpty()) return
        val checks = try {
            device.checkGrants(item.packageName, known)
        } catch (e: IOException) {
            log("grants of ${item.outputId} not read back: ${e.javaClass.simpleName}")
            null
        } catch (e: IllegalArgumentException) {
            null
        } ?: return
        var n = 0
        val states = mapped.map { grant -> if (grant == null) null else checks.getOrNull(n++)?.state }
        val recorded = applied.applied(item.outputId)
        state.update { s -> s.updateItem(index) { i -> i.copy(grants = seedGrants(i.grants, states, recorded)) } }
    }

    /**
     * "Allow again" for a grant the user had turned off: forgets that it was turned off and applies it
     * (with the other rows of that app that are still open). Does nothing while a run is in progress.
     */
    suspend fun allowAgain(state: MutableStateFlow<InstallUiState>, outputId: String, grantName: String) {
        if (state.value.running || !consentGate(state, consented)) return
        val index = allowGrantAgain(state, outputId, grantName, applied)
        if (index < 0 || state.value.items[index].status != CheckStatus.Passed) return
        state.update { it.copy(running = true, errorRes = null, errorDetail = null) }
        try {
            device.stayAwake {
                applyItemGrants(state, index, device::applyGrants) { e -> if (e is AdbException) watchErrorRes(e) else R.string.install_error_grant }
            }
            recordPassed(state, index, applied)
        } finally {
            state.update { it.copy(running = false) }
        }
    }
}
