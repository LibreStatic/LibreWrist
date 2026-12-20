package io.openshm.patcher.ui.screens.install

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.openshm.patcher.R
import io.openshm.patcher.adb.AdbClient
import io.openshm.patcher.adb.GrantApplier
import io.openshm.patcher.adb.GrantTarget
import io.openshm.patcher.build.BuildStorage
import io.openshm.patcher.data.GrantKind
import io.openshm.patcher.device.AdbPhoneInstaller
import io.openshm.patcher.device.AndroidPhoneProbe
import io.openshm.patcher.device.LaunchRequest
import io.openshm.patcher.device.PhoneGrants
import io.openshm.patcher.device.PhoneSettings
import io.openshm.patcher.device.SelfAdbController
import io.openshm.patcher.device.SelfAdbPurpose
import io.openshm.patcher.device.SelfAdbService
import io.openshm.patcher.device.SelfAdbSnapshot
import io.openshm.patcher.device.SessionPhoneInstaller
import io.openshm.patcher.data.AppCatalogue
import io.openshm.patcher.data.Automation
import io.openshm.patcher.data.Device
import io.openshm.patcher.data.InstallConsent
import io.openshm.patcher.data.OutputApp
import io.openshm.patcher.data.PrefsAppliedGrants
import io.openshm.patcher.data.PrefsConsent
import io.openshm.patcher.data.PrefsSetupJournal
import io.openshm.patcher.data.ownSigner
import io.openshm.patcher.data.RebuildScope
import io.openshm.patcher.data.SetupSession
import io.openshm.patcher.device.AdbPurpose
import io.openshm.patcher.device.AdbWatchDevice
import io.openshm.patcher.device.WatchAwake
import io.openshm.patcher.device.WatchKeepAlive
import io.openshm.patcher.device.WatchLink
import io.openshm.patcher.ui.components.CheckStatus
import io.openshm.patcher.ui.screens.selftest.BridgeStatus
import io.openshm.patcher.ui.screens.selftest.ContentResolverBridgeStatus
import io.openshm.patcher.ui.screens.selftest.ContentResolverPhoneBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val TAG = "SelfAdb"
private const val ADB_REREADS = 6
private const val ADB_REREAD_MS = 500L

/** The phone bridge has no launcher icon. This exported screen starts its service. */
private const val PHONE_BRIDGE_ACTIVITY = ".MainActivity"

/** Phases in which the user has to act in Wireless debugging (the stored pairing did not reconnect). */
internal val NEEDS_PAIRING_SCREEN = setOf(SelfAdbPhase.WaitingForService, SelfAdbPhase.Ambiguous, SelfAdbPhase.WaitingForCode)

private val USER_ONLY_ON_PHONE = setOf(GrantKind.Permission, GrantKind.AppOp, GrantKind.BatteryExemption)

/**
 * The install list for one device, in the catalogue `installOrder` (shm-watch, bridge-watch, alarm
 * fork on the watch), each with the grants the catalogue lists for it.
 */
internal fun installItemsFor(device: Device): List<InstallItem> {
    val session = SetupSession.state.value
    return runOutputs()
        .filter { it.device == device }
        .map { out ->
            InstallItem(
                outputId = out.id,
                label = out.label,
                packageName = out.packageName(session.packagePrefix),
                status = CheckStatus.Pending,
                grants = AppCatalogue.current.grantsFor(out.id, session.skippedApps).map {
                    // On the phone the app cannot apply permissions, app ops and the battery exemption; only the user (or self-ADB) can.
                    GrantRow(it, CheckStatus.Pending, manual = device == Device.Phone && it.kind in USER_ONLY_ON_PHONE)
                },
                onboarding = out.userOnboarding,
            )
        }
}

/**
 * The outputs this install run covers on both devices, in install order: the session's, limited to the
 * rebuild scope (a rebuild leaves out the outputs restored from Home: they stay out until installed again).
 */
internal fun runOutputs(): List<OutputApp> {
    val session = SetupSession.state.value
    return AppCatalogue.current.outputs
        .filter { it.id in session.outputIds && RebuildScope.includes(it.id) }
        .filter { RebuildScope.scope == null || it.id !in session.restoredOutputs }
}

/** What the confirmation of this run must cover (see [consentItems]). */
internal fun runConsentItems(): Set<String> {
    val session = SetupSession.state.value
    return consentItems(AppCatalogue.current, runOutputs(), session.packagePrefix, session.skippedApps)
}

/** Keeps [state]'s [InstallUiState.consentCovered] in step with the stored confirmation. */
private fun trackConsent(scope: kotlinx.coroutines.CoroutineScope, application: Application, state: MutableStateFlow<InstallUiState>) {
    InstallConsent.attach(PrefsConsent(application))
    scope.launch {
        InstallConsent.record.collect { record ->
            val covered = record?.covers(runConsentItems()) == true
            state.update { it.copy(consentCovered = covered) }
        }
    }
}

private fun installNotes(application: Application) =
    application.getSharedPreferences("install_notes", android.content.Context.MODE_PRIVATE)

/** The similar apps (another key's) the user already acknowledged on an install step. */
private fun foreignLeftoversSeen(application: Application): Set<String> =
    installNotes(application).getStringSet(KEY_FOREIGN_SEEN, emptySet()).orEmpty().toSet()

private fun dismissForeignLeftovers(application: Application, state: MutableStateFlow<InstallUiState>) {
    val seen = foreignLeftoversSeen(application) + state.value.leftoversForeign
    installNotes(application).edit().putStringSet(KEY_FOREIGN_SEEN, seen).apply()
    state.update { it.copy(leftoversForeignSeen = seen) }
}

private const val KEY_FOREIGN_SEEN = "foreignLeftoversSeen"

/** Records the signer of an output the setup installed, for the revert's signer check. */
private fun journalInstall(application: Application, device: Device, outputId: String) {
    val signer = ownSigner(application) ?: return
    val pkg = AppCatalogue.current.outputs.firstOrNull { it.id == outputId }?.packageName(SetupSession.state.value.packagePrefix) ?: return
    PrefsSetupJournal.get(application).installed(device, pkg, signer)
}

/**
 * Installs the built phone outputs with the platform installer and tracks the access they need; the
 * work is in [PhoneInstallRunner]. Intents for the system screens go out through [launches], which
 * the nav host starts from the activity (the installer's confirmation must come from there).
 */
class InstallPhoneViewModel(application: Application) : AndroidViewModel(application) {
    private val _state = MutableStateFlow(InstallUiState(installItemsFor(Device.Phone)))
    val state: StateFlow<InstallUiState> = _state.asStateFlow()

    private val outgoing = Channel<LaunchRequest>(Channel.BUFFERED)

    /** Screens to start: Settings pages, the app's own setup, the installer's confirmation. */
    val launches: Flow<LaunchRequest> = outgoing.receiveAsFlow()

    private val sessionInstaller = SessionPhoneInstaller(application) { outgoing.trySend(LaunchRequest(it)) }

    private val applied = PrefsAppliedGrants(application)

    /** Read off the main thread, on the first leftover check. */
    private val own by lazy { ownSigner(getApplication()) }

    /** Our signing certificate and the one recorded for [pkg] if the setup installed it under an earlier key. */
    private fun signerCheck(pkg: String): SignerMatch {
        val expected = setOfNotNull(own?.sha256, PrefsSetupJournal.get(getApplication()).read().signer(Device.Phone, pkg)?.sha256)
        return signerMatch(sessionInstaller.signingCertificates(pkg), expected)
    }

    private val runner = PhoneInstallRunner(
        installer = sessionInstaller,
        grants = PhoneGrants(AndroidPhoneProbe(application)),
        build = { BuildStorage(application).record.read() },
        prefix = { SetupSession.state.value.packagePrefix },
        lockPrefix = { SetupSession.update { it.copy(prefixLocked = true) } },
        onInstalled = { id ->
            SetupSession.update { it.copy(restoredOutputs = it.restoredOutputs - id) }
            journalInstall(application, Device.Phone, id)
        },
        log = { Log.w("BridgeStart", it) },
        // only the apps this setup builds: an app the user skipped is not replaced, so its older copies stay
        outputs = AppCatalogue.current.outputs.filter { it.id in SetupSession.state.value.outputIds },
        ownPackage = application.packageName,
        bridgeServiceRunning = { authority ->
            when (val status = ContentResolverBridgeStatus(application).query(authority)) {
                is BridgeStatus.Reading -> status.serviceRunning
                BridgeStatus.Denied, BridgeStatus.ProviderMissing -> false
            }
        },
        applied = applied,
        signerCheck = ::signerCheck,
        consented = { InstallConsent.covers(runConsentItems()) },
        journal = PrefsSetupJournal.get(application),
    )

    init {
        viewModelScope.launch { SelfAdbController.state.collect(::onAdb) }
        trackConsent(viewModelScope, application, _state)
        _state.update { it.copy(leftoversForeignSeen = foreignLeftoversSeen(application)) }
    }

    override fun onCleared() {
        // A connection nobody will take any more closes now instead of waiting for the attempt's limits.
        if (!_state.value.running) SelfAdbController.finishIfOwned(SelfAdbPurpose.PhoneGrants, this)
        super.onCleared()
    }

    fun onEvent(event: InstallEvent) {
        when (event) {
            InstallEvent.Start -> start()
            InstallEvent.Refresh -> viewModelScope.launch(Dispatchers.IO) { runner.refresh(_state) }
            InstallEvent.RemoveLeftovers -> _state.update { if (it.leftoversFound.isNotEmpty() && !it.running) it.copy(confirmingLeftovers = true) else it }
            InstallEvent.CancelRemoveLeftovers -> _state.update { it.copy(confirmingLeftovers = false) }
            InstallEvent.DismissForeignLeftovers -> dismissForeignLeftovers(getApplication(), _state)
            InstallEvent.ConfirmRemoveLeftovers -> removeLeftovers()
            is InstallEvent.AllowGrantAgain -> allowGrantAgain(_state, event.outputId, event.grantName, applied)
            is InstallEvent.OpenGrantSettings -> openSettings(event)
            InstallEvent.OpenUnknownSources -> outgoing.trySend(PhoneSettings.unknownSources(getApplication()))
            is InstallEvent.OpenApp -> openApp(event.outputId)
            InstallEvent.OpenBridge -> openBridge()
            InstallEvent.GrantWithAdb -> startAdb()
            is InstallEvent.SubmitPairingCode -> SelfAdbController.submitCode(event.code)
            InstallEvent.CancelAdb -> SelfAdbController.finish()
            InstallEvent.OpenWirelessDebugging -> outgoing.trySend(PhoneSettings.wirelessDebugging())
            InstallEvent.RequestReinstall -> requestReinstall(_state)
            InstallEvent.CancelReinstall -> cancelReinstall(_state)
            InstallEvent.ConfirmReinstall -> reinstall()
            InstallEvent.AcknowledgeAdbOutcome -> _state.update { it.copy(adbOutcome = null) }
            InstallEvent.InstallWithConfirmation -> installWithConfirmation()
        }
    }

    private fun removeLeftovers() {
        if (_state.value.running || !_state.value.confirmingLeftovers) return
        _state.update { it.copy(running = true, confirmingLeftovers = false) }
        viewModelScope.launch(Dispatchers.IO) { runner.removeLeftoversOnly(_state) }
    }

    private fun reinstall() {
        if (_state.value.running || _state.value.conflict == null) return
        if (Automation.state.value.unattended) {
            startUnattended(PendingInstall.Reinstall)
            return
        }
        _state.update { it.copy(running = true, confirmingReinstall = false) }
        viewModelScope.launch(Dispatchers.IO) { runner.reinstall(_state) }
    }

    private fun start() {
        if (_state.value.running) return
        // Nothing starts before the user confirmed this set of changes on the review screen.
        if (!InstallConsent.covers(runConsentItems())) {
            _state.update { it.copy(consentCovered = false) }
            return
        }
        if (Automation.state.value.unattended) {
            startUnattended(PendingInstall.Install)
            return
        }
        _state.update { it.copy(running = true) }
        viewModelScope.launch(Dispatchers.IO) { runner.run(_state) }
    }

    /**
     * The explicit way out when the phone blocks installs over debugging: the platform installer,
     * with the system's confirmation. Only this tap does it; unattended mode never falls back by itself.
     */
    private fun installWithConfirmation() {
        if (_state.value.running) return
        _state.update { it.copy(running = true, errorRes = null, errorDetail = null, adbInstallRestricted = false) }
        viewModelScope.launch(Dispatchers.IO) { runner.run(_state) }
    }

    /** What unattended mode does once the phone's own ADB session is connected, before the grants. */
    private enum class PendingInstall { Install, Reinstall }

    @Volatile
    private var pending: PendingInstall? = null

    /**
     * Unattended mode installs through the phone's own Wireless debugging session, so the system
     * shows nothing and "Install unknown apps" is not needed. The work starts in [onAdb] once the
     * session is connected; it never falls back to the platform installer.
     */
    private fun startUnattended(action: PendingInstall) {
        pending = action
        if (!SelfAdbController.begin(SelfAdbPurpose.PhoneGrants, this)) {
            pending = null
            return
        }
        _state.update { it.copy(running = true, confirmingReinstall = false, errorRes = null, errorDetail = null, adbOutcome = null, adbInstallRestricted = false) }
        settingsOpened = false
        SelfAdbService.start(getApplication())
    }

    private fun openSettings(event: InstallEvent.OpenGrantSettings) {
        val item = _state.value.items.firstOrNull { it.outputId == event.outputId } ?: return
        val grant = item.grants.firstOrNull { it.grant.name == event.grantName }?.grant ?: return
        val target = PhoneGrants.targetFor(grant)
        outgoing.trySend(PhoneSettings.intentFor(target, item.packageName, PhoneGrants.componentOf(item.packageName, grant)))
    }

    private fun openApp(outputId: String) {
        val item = _state.value.items.firstOrNull { it.outputId == outputId } ?: return
        getApplication<Application>().packageManager.getLaunchIntentForPackage(item.packageName)
            ?.let { outgoing.trySend(LaunchRequest(it)) }
    }

    /**
     * Opens the phone bridge from this screen's activity. The bridge has no launcher entry, so the
     * explicit component is the only way in; the tap is what lets its service start on phones that
     * block a start from the install broadcast.
     */
    private fun openBridge() {
        val out = AppCatalogue.current.outputs.firstOrNull { it.device == Device.Phone && it.statusAuthority != null } ?: return
        val pkg = _state.value.items.firstOrNull { it.outputId == out.id }?.packageName
            ?: out.packageName(SetupSession.state.value.packagePrefix)
        outgoing.trySend(LaunchRequest(Intent().setComponent(ComponentName(pkg, pkg + PHONE_BRIDGE_ACTIVITY))))
    }

    private fun startAdb() {
        if (_state.value.running || !SelfAdbController.begin(SelfAdbPurpose.PhoneGrants, this)) return
        _state.update { it.copy(errorRes = null, errorDetail = null) }
        settingsOpened = false
        SelfAdbService.start(getApplication())
    }

    /**
     * Wireless debugging opens only once the stored pairing could not reconnect: with a pairing
     * that still works the grants are applied without leaving this screen.
     */
    private var settingsOpened = false

    /**
     * Follows [SelfAdbController], which outlives this view model. Once connected, one view model
     * takes the connection and applies the grants; the attempt then ends (and the service stops),
     * also when that work is cancelled.
     */
    private fun onAdb(snapshot: SelfAdbSnapshot) {
        // An attempt of another screen (troubleshooting) is not ours to show or to take.
        // Neither is another copy of this screen's attempt (the step opened twice in the back stack).
        if (snapshot.purpose != null && (snapshot.purpose != SelfAdbPurpose.PhoneGrants || !snapshot.ownedBy(this))) {
            _state.update { it.copy(selfAdb = null) }
            return
        }
        _state.update { it.copy(selfAdb = snapshot.phase) }
        if (snapshot.phase in NEEDS_PAIRING_SCREEN && !settingsOpened) {
            settingsOpened = true
            outgoing.trySend(PhoneSettings.wirelessDebugging())
        }
        if (pending != null && (snapshot.phase == SelfAdbPhase.Failed || snapshot.purpose == null)) {
            // The connection failed or was cancelled before the install started: nothing ran.
            pending = null
            _state.update { it.copy(running = false) }
        }
        if (snapshot.phase == SelfAdbPhase.Failed) {
            if (snapshot.needsNotifications) fail(_state, R.string.install_error_notifications, null)
            else {
                fail(_state, R.string.phone_adb_failed, snapshot.error)
                _state.update { it.copy(adbOutcome = AdbOutcome.Failure(snapshot.error)) }
            }
        }
        if (snapshot.phase == SelfAdbPhase.Granting) {
            val client = SelfAdbController.takeClient(SelfAdbPurpose.PhoneGrants, this) ?: return
            val action = pending
            pending = null
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    if (action != null && !installOverAdb(client, action)) return@launch
                    val ok = runner.grantWithAdb(_state) { pkg, grants ->
                        GrantApplier(client, GrantTarget.PHONE).apply(pkg, grants).also { report ->
                            Log.i(TAG, "grants for $pkg: ${report.outcomes.count { it.applied }} of ${report.outcomes.size} applied")
                        }
                    }
                    _state.value.items.forEach { item ->
                        Log.i(TAG, "after refresh ${item.packageName}: ${item.grants.joinToString { "${it.grant.name}=${it.status}" }}")
                    }
                    var outcome = adbOutcomeOf(ok, _state.value.items, _state.value.errorDetail)
                    // The system persists some grants (the notification listener) a moment after the
                    // shell command returns, so a grant can read as missing right after the run.
                    var rereads = 0
                    while (ok && outcome is AdbOutcome.Failure && rereads++ < ADB_REREADS) {
                        delay(ADB_REREAD_MS)
                        runner.refresh(_state)
                        outcome = adbOutcomeOf(ok, _state.value.items, _state.value.errorDetail)
                    }
                    _state.update { it.copy(adbOutcome = outcome) }
                } catch (e: RuntimeException) {
                    Log.w(TAG, "grant run failed", e)
                    _state.update { it.copy(running = false, adbOutcome = AdbOutcome.Failure(e.toString())) }
                } finally {
                    SelfAdbController.finish()
                }
            }
        }
    }

    /** Xiaomi's "Install via USB" switch, read before any APK is sent. Unknown (shell error) counts as not blocked. */
    private suspend fun isBlockedByPhone(client: AdbClient): Boolean = try {
        adbInstallBlocked(client.shell("getprop persist.security.adbinstall").stdout)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "install pre-check skipped", e)
        false
    }

    /**
     * The install (or the replacement of a copy another key signed) through [client]. True when every
     * app is installed and the grants can follow; otherwise the runner set the error (Retry shows).
     */
    private suspend fun installOverAdb(client: AdbClient, action: PendingInstall): Boolean {
        if (isBlockedByPhone(client)) {
            _state.update { it.copy(running = false, adbInstallRestricted = true) }
            fail(_state, R.string.install_error_adb_restricted, "persist.security.adbinstall=0")
            return false
        }
        runner.installerOverride = AdbPhoneInstaller(client, sessionInstaller)
        try {
            when (action) {
                PendingInstall.Install -> runner.run(_state)
                PendingInstall.Reinstall -> runner.reinstall(_state)
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "install over ADB failed", e)
            _state.update { it.copy(running = false) }
            fail(_state, R.string.phone_adb_failed, e.toString())
            return false
        } finally {
            runner.installerOverride = null
        }
        val items = _state.value.items
        return items.isNotEmpty() && items.all { it.status == CheckStatus.Passed }
    }
}

/** The versionCode and signer digests of the APK at [apk], read by the package manager; null when it cannot. */
@Suppress("DEPRECATION")
internal fun archiveIdentity(application: Application, apk: java.io.File): ApkIdentity? = try {
    val info = application.packageManager.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNING_CERTIFICATES)
    val signers = info?.signingInfo?.apkContentsSigners.orEmpty().map { certificateShortHash(it.toByteArray()) }.toSet()
    if (info == null) null else ApkIdentity(info.longVersionCode, signers)
} catch (e: RuntimeException) {
    null
}

/** Installs the built watch outputs over ADB and applies their grants; the work is in [WatchInstallRunner]. */
class InstallWatchViewModel(application: Application) : AndroidViewModel(application) {
    private val _state = MutableStateFlow(InstallUiState(installItemsFor(Device.Watch)))
    val state: StateFlow<InstallUiState> = _state.asStateFlow()

    private val watchLease = WatchLink.get(application).holder(AdbPurpose.Install)

    private val runner = WatchInstallRunner(
        device = watchLease.let { AdbWatchDevice(it, WatchAwake.forWatch(application, it)) },
        build = { BuildStorage(application).record.read() },
        prefix = { SetupSession.state.value.packagePrefix },
        lockPrefix = { SetupSession.update { it.copy(prefixLocked = true) } },
        onInstalled = { id ->
            SetupSession.update { it.copy(restoredOutputs = it.restoredOutputs - id, forceInstall = it.forceInstall - id) }
            journalInstall(application, Device.Watch, id)
        },
        log = { Log.w("BridgeStart", it) },
        // only the apps this setup builds: an app the user skipped is not replaced, so its older copies stay
        outputs = AppCatalogue.current.outputs.filter { it.id in SetupSession.state.value.outputIds },
        ownPackage = application.packageName,
        startExtras = { out ->
            val session = SetupSession.state.value
            AppCatalogue.current.startSwitches(out, session.watchProfile.sdk, session.skippedApps)
        },
        applied = PrefsAppliedGrants(application),
        ownSignatures = {
            // Our current key, plus the keys recorded for copies the setup installed earlier.
            val journal = PrefsSetupJournal.get(application).read()
            setOfNotNull(ownSigner(application)?.short) + journal.signers.filterKeys { it.startsWith("${Device.Watch.name}:") }.values.map { it.short }
        },
        phoneBridge = {
            val session = SetupSession.state.value
            AppCatalogue.current.outputs
                .firstOrNull { it.device == Device.Phone && it.statusAuthority != null && it.id in session.outputIds }
                ?.statusAuthority(session.packagePrefix)
                ?.let { ContentResolverPhoneBridge.forAuthority(application, it) }
        },
        consented = { InstallConsent.covers(runConsentItems()) },
        journal = PrefsSetupJournal.get(application),
        apkIdentity = { apk -> archiveIdentity(application, apk) },
        forceInstall = { SetupSession.state.value.forceInstall },
    )

    init {
        trackConsent(viewModelScope, application, _state)
        _state.update { it.copy(leftoversForeignSeen = foreignLeftoversSeen(application)) }
        // The keep-alive of the build only matters until the watch install is complete.
        viewModelScope.launch {
            _state.first { it.done }
            WatchKeepAlive.get(application).stop()
        }
    }

    fun onEvent(event: InstallEvent) {
        when (event) {
            InstallEvent.Start -> start()
            InstallEvent.RequestReinstall -> requestReinstall(_state)
            InstallEvent.CancelReinstall -> cancelReinstall(_state)
            InstallEvent.ConfirmReinstall -> reinstall()
            InstallEvent.RemoveLeftovers -> _state.update { if (it.leftoversFound.isNotEmpty() && !it.running) it.copy(confirmingLeftovers = true) else it }
            InstallEvent.CancelRemoveLeftovers -> _state.update { it.copy(confirmingLeftovers = false) }
            InstallEvent.DismissForeignLeftovers -> dismissForeignLeftovers(getApplication(), _state)
            InstallEvent.ConfirmRemoveLeftovers -> removeLeftovers()
            is InstallEvent.AllowGrantAgain -> viewModelScope.launch(Dispatchers.IO) { watchLease.using { runner.allowAgain(_state, event.outputId, event.grantName) } }
            else -> Unit
        }
    }

    private fun removeLeftovers() {
        if (_state.value.running || !_state.value.confirmingLeftovers) return
        _state.update { it.copy(running = true, confirmingLeftovers = false) }
        viewModelScope.launch(Dispatchers.IO) { watchLease.using { runner.removeLeftoversOnly(_state) } }
    }

    private fun reinstall() {
        if (_state.value.running || _state.value.conflict == null) return
        _state.update { it.copy(running = true, confirmingReinstall = false) }
        viewModelScope.launch(Dispatchers.IO) { watchLease.using { runner.reinstall(_state) } }
    }

    private fun start() {
        if (_state.value.running) return
        // Nothing starts before the user confirmed this set of changes on the review screen.
        if (!InstallConsent.covers(runConsentItems())) {
            _state.update { it.copy(consentCovered = false) }
            return
        }
        _state.update { it.copy(running = true) }
        viewModelScope.launch(Dispatchers.IO) { watchLease.using { runner.run(_state) } }
    }

    override fun onCleared() {
        watchLease.close()
        super.onCleared()
    }
}
