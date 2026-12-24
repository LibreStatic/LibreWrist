package io.openshm.patcher.ui.screens.selftest

import android.app.Application
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.openshm.patcher.BuildConfig
import io.openshm.patcher.build.BuildController
import io.openshm.patcher.build.BuildStorage
import io.openshm.patcher.data.AppCatalogue
import io.openshm.patcher.data.SetupSession
import io.openshm.patcher.data.Device
import io.openshm.patcher.data.PrefsSetupJournal
import io.openshm.patcher.data.TrustHelperSigners
import io.openshm.patcher.data.signerOf
import io.openshm.patcher.data.ownSigner
import io.openshm.patcher.data.signingKeyStore
import io.openshm.patcher.engine.Patcher
import io.openshm.patcher.device.SessionPhoneInstaller
import io.openshm.patcher.ui.screens.install.SignerMatch
import io.openshm.patcher.ui.screens.install.signerMatch
import android.util.Log
import io.openshm.patcher.R
import io.openshm.patcher.adb.InstallResult
import io.openshm.patcher.device.PackageKind
import io.openshm.patcher.device.UninstallResult
import java.io.File
import io.openshm.patcher.adb.GrantState
import io.openshm.patcher.device.AdbPurpose
import io.openshm.patcher.device.AdbWatchDevice
import io.openshm.patcher.device.AndroidPhoneProbe
import io.openshm.patcher.device.PhoneGrants
import io.openshm.patcher.device.SelfAdbTrust
import io.openshm.patcher.device.SetupProbe
import io.openshm.patcher.device.SelfAdbController
import io.openshm.patcher.device.SelfAdbPurpose
import io.openshm.patcher.device.SelfAdbService
import io.openshm.patcher.ui.screens.install.SelfAdbPhase
import java.io.IOException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import io.openshm.patcher.device.WatchLink
import io.openshm.patcher.device.toAdbGrant
import io.openshm.patcher.ui.components.CheckStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Wires the real device, build and storage into [SelfTestRunner], starts a run when the screen opens
 * and keeps the last finished result for Home. The checks themselves are in the runner.
 */
class SelfTestViewModel(application: Application) : AndroidViewModel(application) {
    private val session = SetupSession.state.value
    private val catalogue = AppCatalogue.current
    private val record: SelfTestRecord = PrefsSelfTestRecord(application)
    private val manualAnswers: ManualAnswersStore = PrefsManualAnswersStore(application)

    private val watchLease = WatchLink.get(application).holder(AdbPurpose.SelfTest)

    /** The grants earlier install runs applied: the self-test and its fix leave the ones turned off since alone. */
    private val appliedGrants = io.openshm.patcher.data.PrefsAppliedGrants(application)

    private val runner = SelfTestRunner(
        catalogue = catalogue,
        outputIds = session.activeOutputIds,
        prefix = session.packagePrefix,
        build = { BuildStorage(application).record.read() },
        signingCertSha256 = { signingCertificateOrNull(application) },
        packages = AndroidPackageInspector(application),
        hasher = FileSha256(),
        phoneGrants = PhoneGrants(AndroidPhoneProbe(application)),
        bridge = ContentResolverBridgeStatus(application),
        watch = LinkWatchShell(WatchLink.get(application), watchLease),
        io = Dispatchers.IO,
        phoneBuild = { Build.FINGERPRINT },
        manualAnswers = manualAnswers,
        logFailure = { message, e -> Log.w(TAG, message, e) },
        skippedApps = session.skippedApps,
        applied = appliedGrants::applied,
        phoneLeftoverSigner = { pkg ->
            // Our current certificate, or the one recorded for a copy the setup installed under an earlier key.
            val expected = setOfNotNull(ownSigner(application)?.sha256, PrefsSetupJournal.get(application).read().signer(Device.Phone, pkg)?.sha256)
            signerMatch(SessionPhoneInstaller(application) {}.signingCertificates(pkg), expected)
        },
        watchOwnSignatures = ::watchOwnSignatures,
        phoneWearDump = ::readPhoneWearDump,
    )

    private val _state = MutableStateFlow(runner.initial())
    val state: StateFlow<SelfTestUiState> = _state.asStateFlow()

    private var job: Job? = null
    private var saved = false
    private var rerunOnResume = false
    private var reinstalling = false
    private var refreshingTrust = false

    /** A repair is changing the watch: no run, navigation result or other fix may cancel it. */
    private val repairing get() = reinstalling || refreshingTrust

    /** A reinstall of the watch app ran past its uninstall in this session: another one is no longer offered. */
    private var reinstallTried = false

    /** The serial of the watch whose settings repair ran in this session: its row, still missing, says it was not enough. */
    private var trustRefreshTriedOn: String? = null

    init {
        io.openshm.patcher.data.InstallConsent.attach(io.openshm.patcher.data.PrefsConsent(application))
        start()
    }

    fun onEvent(event: SelfTestEvent) {
        when (event) {
            is SelfTestEvent.Answer -> {
                _state.update { it.answer(event.yes) }
                updateManualAnswers(event.yes)
                saveIfFinished()
            }
            SelfTestEvent.AskAgain -> _state.update { it.askAgain() }
            SelfTestEvent.Rerun -> if (!repairing) start()
            SelfTestEvent.ConfirmReinstall -> reinstallWatchApp()
            SelfTestEvent.DismissReinstall -> _state.update { it.copy(confirmingReinstall = false) }
            SelfTestEvent.ConfirmTrustRefresh -> refreshWatchTrust()
            SelfTestEvent.DismissTrustRefresh -> _state.update { it.copy(confirmingTrustRefresh = false) }
            // Handled by the screen host: they need navigation and the activity.
            is SelfTestEvent.Fix, SelfTestEvent.Share -> Unit
        }
    }

    /**
     * Where the Fix button of [rowId] leads, or null. The screen is tested again when the user comes
     * back. Watch access is repaired here instead: the grants are applied again and the test reruns.
     */
    fun fixFor(rowId: String): SelfTestFix? {
        val row = _state.value.sections.flatMap { it.rows }.firstOrNull { it.id == rowId } ?: return null
        if (row.status != CheckStatus.Failed && row.status != CheckStatus.Warning) return null
        val fix = row.fix ?: return null
        // A repair is changing the watch: no other fix may change it, or pair another watch, in the meantime.
        if (repairing) return null
        if (fix == SelfTestFix.ReinstallWatchApp) {
            // Asked first, and only while no run is under way; never navigates.
            if (rowId == WEAR_ROW_ID && !_state.value.running && runner.wearWatchOutput() != null) {
                _state.update { it.copy(confirmingReinstall = true) }
            }
            return null
        }
        if (fix == SelfTestFix.RefreshWatchTrust) {
            if (rowId == WATCH_SETTINGS_ROW_ID && !_state.value.running) {
                _state.update { it.copy(confirmingTrustRefresh = true) }
            }
            return null
        }
        if (fix == SelfTestFix.RemoveTrustHelper) {
            // Only takes away LibreWrist's own helper, as the row says, so there is nothing to confirm.
            if (rowId == WATCH_LEFTOVERS_ROW_ID) refreshWatchTrust(removeOnly = true)
            return null
        }
        if (fix == SelfTestFix.WatchGrants) {
            val outputId = outputOfWatchGrantsRow(rowId) ?: return null
            val plan = watchGrantFix(
                outputId,
                catalogue.grantsFor(outputId, session.skippedApps),
                io.openshm.patcher.data.InstallConsent::covers,
                appliedGrants.applied(outputId),
            )
            if (plan.needsReview) {
                // New access goes through the review first, as in the install.
                rerunOnResume = true
                return SelfTestFix.Review
            }
            applyWatchGrants(rowId, outputId, plan.apply)
            return null
        }
        rerunOnResume = true
        return fix
    }

    private fun applyWatchGrants(rowId: String, outputId: String, toApply: List<io.openshm.patcher.data.Grant>) {
        val out = catalogue.outputs.firstOrNull { it.id == outputId } ?: return
        job?.cancel()
        _state.update { it.withRow(rowId) { row -> row.copy(status = CheckStatus.Running, detail = null) } }
        job = viewModelScope.launch {
            val pkg = out.packageName(session.packagePrefix)
            val grants = toApply.mapNotNull { grant ->
                try {
                    grant to grant.toAdbGrant()
                } catch (e: IllegalArgumentException) {
                    null
                }
            }
            try {
                val report = watchLease.using { AdbWatchDevice(watchLease).applyGrants(pkg, grants.map { it.second }) }
                Log.i(TAG, "watch grants for $pkg: $report")
                // Recorded like the install does, so a grant turned off later is recognised.
                val passed = report.outcomes.filter { it.applied }.mapNotNull { o -> grants.firstOrNull { it.second == o.grant }?.first }
                appliedGrants.record(outputId, passed.mapTo(mutableSetOf()) { io.openshm.patcher.ui.screens.install.grantKey(it) })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "watch grants for $pkg failed", e)
            }
            start()
        }
    }

    /** Our signer digests for [pkg] as dumpsys package prints them on the watch: the current key plus earlier recorded ones. */
    private suspend fun watchOwnSignatures(pkg: String): Set<String> = withContext(Dispatchers.IO) {
        val earlier = if (pkg == TRUST_HELPER_PACKAGE) TrustHelperSigners(getApplication<Application>()).read()
        else PrefsSetupJournal.get(getApplication()).read().signers.filterKeys { it.startsWith("${Device.Watch.name}:") }.values.map { it.short }
        setOfNotNull(ownSigner(getApplication())?.short) + earlier
    }

    /**
     * The confirmed "reinstall on the watch" fix of the Wear Data Layer row: `pm uninstall -k` and install of the
     * last build (see [WatchAppReinstall]), then the phone is polled and the checks run again. Nothing is changed
     * unless the build file, the package and its signer check out. The row shows as running meanwhile, which
     * also keeps Rerun and a second Fix from starting anything else.
     */
    private fun reinstallWatchApp() {
        _state.update { it.copy(confirmingReinstall = false) }
        val out = runner.wearWatchOutput() ?: return
        if (repairing || _state.value.running) return
        reinstalling = true
        val application = getApplication<Application>()
        val pkg = out.packageName(session.packagePrefix)
        _state.update { it.withRow(WEAR_ROW_ID) { row -> row.copy(status = CheckStatus.Running, detail = SelfTestText(R.string.selftest_reinstall_progress)) } }
        job = viewModelScope.launch {
            var result: ReinstallResult = ReinstallResult.Stopped(ReinstallProblem.Unreachable)
            try {
                result = withTimeoutOrNull(REINSTALL_LIMIT_MS) {
                    watchLease.using {
                        val device = AdbWatchDevice(watchLease)
                        val record = BuildStorage(application).record.read()
                            ?.takeIf { it.prefix == session.packagePrefix }?.outputs?.firstOrNull { it.outputId == out.id }
                        val apk = record?.let { File(it.path) }
                        val grants = catalogue.grantsFor(out.id, session.skippedApps).mapNotNull { g ->
                            try { g to g.toAdbGrant() } catch (e: IllegalArgumentException) { null }
                        }
                        var grantedBefore: Set<String>? = null
                        WatchAppReinstall(
                            buildFileIntact = {
                                record != null && apk != null && withContext(Dispatchers.IO) {
                                    apk.isFile && FileSha256().sha256(apk.path).equals(record.sha256, ignoreCase = true)
                                }
                            },
                            isUserApp = { device.packageKind(pkg) == PackageKind.User },
                            signer = { signerMatch(device.signatureHashes(pkg), watchOwnSignatures(pkg)) },
                            uninstallKeepData = { device.uninstallKeepData(pkg) == UninstallResult.Success },
                            rememberGrants = {
                                val checks = device.checkGrants(pkg, grants.map { it.second })
                                grantedBefore = checks?.withIndex()?.filter { it.value.state == GrantState.Granted }
                                    ?.mapTo(mutableSetOf()) { io.openshm.patcher.ui.screens.install.grantKey(grants[it.index].first) }
                            },
                            install = { apk != null && device.install(apk) {} is InstallResult.Success },
                            reapplyGrants = {
                                // What was granted before comes back; what the user had turned off stays off; new access needs the stored confirmation.
                                val recorded = appliedGrants.applied(out.id)
                                val before = grantedBefore
                                fun key(g: io.openshm.patcher.data.Grant) = io.openshm.patcher.ui.screens.install.grantKey(g)
                                val open = grants.filter { key(it.first) !in recorded && (before == null || key(it.first) !in before) }
                                if (open.any { !io.openshm.patcher.data.InstallConsent.covers(setOf("grant:${out.id}:${key(it.first)}")) }) {
                                    GrantsResult.NeedsReview
                                } else {
                                    val toApply = grants.filter { before == null || key(it.first) in before || it in open }
                                    if (toApply.isEmpty() || device.applyGrants(pkg, toApply.map { it.second }).ok) GrantsResult.Applied else GrantsResult.Failed
                                }
                            },
                            phoneSeesWatch = { phoneSeesWatchApp(pkg) },
                            log = { Log.i(TAG, it) },
                            onWaiting = { _state.update { s -> s.withRow(WEAR_ROW_ID) { row -> row.copy(detail = SelfTestText(R.string.selftest_reinstall_waiting)) } } },
                        ).run()
                    }
                } ?: ReinstallResult.NotSeenYet
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "reinstall of $pkg on the watch failed: ${e.javaClass.simpleName}")
            } finally {
                reinstalling = false
            }
            val stopped = result as? ReinstallResult.Stopped
            if (stopped == null || stopped.problem in AFTER_UNINSTALL) reinstallTried = true
            if (stopped == null) {
                start()
            } else {
                _state.update { it.withRow(WEAR_ROW_ID) { row -> row.copy(status = CheckStatus.Failed, detail = SelfTestText(stopped.problem.errorRes()), fix = stopped.problem.fixAfter()) } }
                saveIfFinished()
            }
        }
    }

    /**
     * The confirmed repair of the watch settings row (see [WatchTrustRefresh]): the bundled helper is signed with the
     * user's key, installed on the watch, waited for and uninstalled, then the checks run again. Same guards as
     * [reinstallWatchApp]; running past the limit still uninstalls the helper. [removeOnly] installs nothing and only
     * removes a helper that an interrupted repair left; its progress shows in the row that reports it.
     */
    private fun refreshWatchTrust(removeOnly: Boolean = false) {
        _state.update { it.copy(confirmingTrustRefresh = false) }
        if (repairing || _state.value.running) return
        refreshingTrust = true
        _state.update { it.copy(keepScreenOn = true) }
        val application = getApplication<Application>()
        val rowId = if (removeOnly) WATCH_LEFTOVERS_ROW_ID else WATCH_SETTINGS_ROW_ID
        val progress = SelfTestText(if (removeOnly) R.string.leftover_removing_title else R.string.selftest_trust_progress)
        _state.update { it.withRow(rowId) { row -> row.copy(status = CheckStatus.Running, detail = progress) } }
        job = viewModelScope.launch {
            val dir = File(application.cacheDir, "trust-refresh")
            var result: TrustRefreshResult = TrustRefreshResult.Stopped(TrustRefreshProblem.Unreachable)
            var serial: String? = null
            try {
                // A repair of a screen that was left may still be removing its helper: this one starts after that.
                trustRefreshRuns.withLock {
                    try {
                        result = withTimeoutOrNull(TRUST_REFRESH_LIMIT_MS) {
                            watchLease.using {
                                val device = AdbWatchDevice(watchLease)
                                val apk = File(dir, "helper.apk")
                                var watchNodes = emptySet<String>()
                                // Every step is for the watch the repair started with: another one paired meanwhile ends it.
                                suspend fun sameWatch() {
                                    val now = watchSerial()
                                    if (serial == null) serial = now
                                    if (now != serial) throw IOException("another watch is connected")
                                }
                                suspend fun phoneState() = classifyWearTrust(
                                    (readPhoneWearDump() as? PhoneWearRead.Read)?.let { parseWearDataLayerDump(it.dump.text) },
                                    watchNodes,
                                )
                                // Throws when the query fails.
                                suspend fun helperListed(): Boolean {
                                    sameWatch()
                                    return TRUST_HELPER_PACKAGE in device.listPackages()
                                }
                                WatchTrustRefresh(
                                    readState = {
                                        sameWatch()
                                        watchNodes = readWatchNodeIds { command -> watchLease.client().shell(command).takeIf { it.isSuccess }?.stdout }
                                        phoneState()
                                    },
                                    phoneProcessed = { phoneState() == WearTrustState.Processed },
                                    helperOnWatch = {
                                        if (!helperListed()) TrustHelper.Absent
                                        else if (signerMatch(device.signatureHashes(TRUST_HELPER_PACKAGE), watchOwnSignatures(TRUST_HELPER_PACKAGE)) == SignerMatch.Ours) TrustHelper.Ours
                                        else TrustHelper.Foreign
                                    },
                                    prepare = { prepareTrustHelper(dir, apk) },
                                    install = {
                                        sameWatch()
                                        device.install(apk) {} is InstallResult.Success
                                    },
                                    uninstall = { sameWatch(); device.uninstall(TRUST_HELPER_PACKAGE) == UninstallResult.Success || !helperListed() },
                                    log = { Log.i(TAG, it) },
                                    onWaiting = { _state.update { s -> s.withRow(WATCH_SETTINGS_ROW_ID) { row -> row.copy(detail = SelfTestText(R.string.selftest_trust_waiting)) } } },
                                ).let { if (removeOnly) it.removeLeftover() else it.run() }
                            }
                        } ?: TrustRefreshResult.Recheck
                    } finally {
                        dir.deleteRecursively()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "watch settings repair failed: ${e.javaClass.simpleName}")
                // The repair handles its own connection errors, so an IOException came before it changed anything.
                if (e !is IOException) result = TrustRefreshResult.Recheck
            } finally {
                refreshingTrust = false
                _state.update { it.copy(keepScreenOn = false) }
            }
            val stopped = result as? TrustRefreshResult.Stopped
            if (stopped == null) {
                if (!removeOnly) trustRefreshTriedOn = serial.takeIf { result is TrustRefreshResult.NotYet }
                start()
            } else {
                _state.update {
                    it.withRow(rowId) { row ->
                        row.copy(status = CheckStatus.Warning, detail = SelfTestText(stopped.problem.errorRes()), fix = if (removeOnly) SelfTestFix.RemoveTrustHelper else SelfTestFix.RefreshWatchTrust)
                    }
                }
                saveIfFinished()
            }
        }
    }

    /** The connected watch's serial; [IOException] when it cannot be read, as no two unknown watches count as the same. */
    private suspend fun watchSerial(): String =
        watchLease.client().shell("getprop ro.serialno").takeIf { it.isSuccess }?.stdout?.trim()?.ifEmpty { null }
            ?: throw IOException("the watch's serial cannot be read")

    /** [watchSerial], or null when no watch answers or it cannot be read. */
    private suspend fun connectedWatchSerial(): String? = try {
        watchSerial()
    } catch (e: IOException) {
        null
    }

    /** Writes the bundled helper, signed with the user's key, to [apk]; false when that fails. */
    private suspend fun prepareTrustHelper(dir: File, apk: File): Boolean = withContext(Dispatchers.IO) {
        try {
            val application = getApplication<Application>()
            dir.mkdirs()
            val unsigned = File(dir, "unsigned.apk")
            application.assets.open(TRUST_HELPER_ASSET).use { input -> unsigned.outputStream().use { input.copyTo(it) } }
            val key = signingKeyStore(application).load()
            // Recorded before the install, so a helper left behind is still ours after a key change.
            if (!TrustHelperSigners(application).record(signerOf(key.certificates.first().encoded).short)) throw IOException("signer not recorded")
            Patcher.signStandalone(unsigned, apk, key, TRUST_HELPER_MIN_SDK)
            true
        } catch (e: Exception) {
            Log.w(TAG, "preparing the watch helper failed: ${e.javaClass.simpleName}")
            false
        }
    }

    /** True when the phone's Wear Data Layer now sees [pkg]'s capabilities from the watch. */
    private suspend fun phoneSeesWatchApp(pkg: String): Boolean {
        val phone = (readPhoneWearDump() as? PhoneWearRead.Read)?.let { parseWearDataLayerDump(it.dump.text) }
        val watch = try {
            watchLease.client().shell(WEAR_DUMP_COMMAND).takeIf { it.isSuccess }?.let { parseWearDataLayerDump(it.stdout) }
        } catch (e: IOException) {
            null
        }
        return classifyWearDataLayer(pkg, phone, watch) == WearDataLayerVerdict.Seen
    }

    /** The screen is in front again; after a fix the checks run once more. */
    fun onResumed() {
        if (rerunOnResume && !repairing) {
            rerunOnResume = false
            start()
        }
    }

    /**
     * The text "Share report" sends: versions, ids, results and the engine log summary only. [hidePrefix]
     * (on in the preview by default) replaces the package prefix, a stable identifier of the user's builds.
     */
    fun reportText(hidePrefix: Boolean): String {
        val text = buildReportText()
        return if (hidePrefix) hidePackagePrefix(text, session.packagePrefix) else text
    }

    private fun buildReportText(): String {
        val app = getApplication<Application>()
        val header = ReportHeader(
            appVersion = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
            catalogueSerial = catalogue.serial,
            inputs = catalogue.inputs.filter { it.id in session.inputIds }.map { "${it.id} ${it.label} ${it.versionName}" },
            packages = catalogue.outputs.filter { it.id in session.activeOutputIds }.map { "${it.id} ${it.packageName(session.packagePrefix)}" },
        )
        return buildSelfTestReport(
            header, _state.value,
            sectionTitle = { app.getString(it) },
            rowText = { app.getString(it.res, *it.args.toTypedArray()) },
            engineLog = engineLogSummary(BuildController.state.value.log),
        )
    }

    private fun start() {
        job?.cancel()
        saved = false
        _state.value = runner.initial()
        job = viewModelScope.launch {
            val trustRefreshTried = watchLease.using {
                runner.run(_state)
                trustRefreshTriedOn != null && trustRefreshTriedOn == connectedWatchSerial()
            }
            _state.update { applyTrustRefreshFallback(applyReinstallFallback(it, reinstallTried), trustRefreshTried) }
            saveIfFinished()
        }
    }

    /** A "no" forgets the stored answers; the last "yes" that leaves every question passed remembers them. */
    private fun updateManualAnswers(yes: Boolean) {
        if (!yes) {
            manualAnswers.clear()
            return
        }
        val current = _state.value
        val fingerprint = current.manualFingerprint ?: return
        val human = current.sections.flatMap { it.rows }.filter { it.isHuman }
        if (!current.manualReused && human.isNotEmpty() && human.all { it.status == CheckStatus.Passed }) manualAnswers.save(fingerprint)
    }

    /**
     * The Wear Data Layer dump of this phone, over its own Wireless debugging and only when that connects by
     * itself: it never opens settings or asks for a code. Null when another attempt is under way, the user would
     * have to act, it fails or takes over [WEAR_DUMP_WAIT_MS].
     */
    private suspend fun readPhoneWearDump(): PhoneWearRead = withContext(Dispatchers.IO) {
        val purpose = SelfAdbPurpose.SelfTest
        val other = PhoneWearRead.Missed(PhoneAdbMiss.Other)
        if (!SelfAdbController.begin(purpose, this@SelfTestViewModel)) return@withContext other
        try {
            SelfAdbService.start(getApplication())
            val snapshot = withTimeoutOrNull(WEAR_DUMP_WAIT_MS) {
                SelfAdbController.state.first {
                    it.purpose != purpose || !it.active || it.phase == SelfAdbPhase.Granting || it.phase in USER_PHASES
                }
            }
            if (snapshot == null || snapshot.purpose != purpose) return@withContext other
            if (snapshot.phase != SelfAdbPhase.Granting) {
                return@withContext if (snapshot.phase in PAIRING_PHASES) PhoneWearRead.Missed(pairingMiss(SetupProbe.read(getApplication()), SelfAdbTrust.isTrusted(getApplication()))) else other
            }
            val client = SelfAdbController.takeClient(purpose, this@SelfTestViewModel) ?: return@withContext other
            // The dump is only parsed in memory, never logged. Output counts even on a non-zero exit: dumpsys
            // prints "No services match" when the service is absent, and that must not look like a failed adb.
            readWearDumpWithFallback { command ->
                safeWearShell(command, { e -> Log.w(TAG, "reading the phone's Wear Data Layer failed: ${e.javaClass.simpleName}") }) { client.shell(it).stdout }
            }?.let { PhoneWearRead.Read(it) } ?: other
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            Log.w(TAG, "reading the phone's Wear Data Layer failed: ${e.javaClass.simpleName}")
            other
        } catch (e: IllegalStateException) {
            // Android refuses to start the foreground service while this app is in the background.
            Log.w(TAG, "reading the phone's Wear Data Layer not possible now: ${e.javaClass.simpleName}")
            other
        } finally {
            SelfAdbController.finishIfOwned(purpose, this@SelfTestViewModel)
        }
    }

    private fun saveIfFinished() {
        val result = _state.value.result(System.currentTimeMillis()) ?: return
        if (saved) return
        saved = true
        record.save(result)
    }

    override fun onCleared() {
        // A cancelled repair still has to remove its helper over this lease: close it once the job has ended.
        job?.invokeOnCompletion { watchLease.close() } ?: watchLease.close()
        super.onCleared()
    }

    private companion object {
        const val TAG = "SelfTest"
        const val WEAR_DUMP_WAIT_MS = 20_000L

        /** Problems that can only arise once the app was uninstalled. */
        val AFTER_UNINSTALL = setOf(ReinstallProblem.Install, ReinstallProblem.GrantsReview, ReinstallProblem.GrantsFailed)

        /** Upper bound of a whole reinstall (uninstall, two installs, the wait for the phone, each phone read). */
        const val REINSTALL_LIMIT_MS = 15 * 60_000L

        /** Upper bound of the whole watch settings repair; the helper is uninstalled even past it. */
        const val TRUST_REFRESH_LIMIT_MS = 10 * 60_000L
        const val TRUST_HELPER_ASSET = "owncode/tools/trust-refresh.apk"
        const val TRUST_HELPER_MIN_SDK = 30

        /** Phases that need the user (a settings screen or a code): the silent attempt gives up there. */
        /** The attempt stopped to ask the user for pairing (or for Wireless debugging to be turned on). */
        val PAIRING_PHASES = setOf(SelfAdbPhase.WaitingForService, SelfAdbPhase.WaitingForCode, SelfAdbPhase.WrongCode, SelfAdbPhase.Ambiguous)

        val USER_PHASES = setOf(SelfAdbPhase.WaitingForService, SelfAdbPhase.WaitingForCode, SelfAdbPhase.WrongCode, SelfAdbPhase.Ambiguous, SelfAdbPhase.Failed)
    }
}

private fun ReinstallProblem.errorRes(): Int = when (this) {
    ReinstallProblem.BuildFile -> R.string.selftest_reinstall_error_build
    ReinstallProblem.NotUserApp -> R.string.selftest_reinstall_error_not_user_app
    ReinstallProblem.Signer -> R.string.selftest_reinstall_error_signer
    ReinstallProblem.Unreachable -> R.string.selftest_reinstall_error_unreachable
    ReinstallProblem.Uninstall -> R.string.selftest_reinstall_error_uninstall
    ReinstallProblem.Install -> R.string.selftest_reinstall_error_install
    ReinstallProblem.GrantsReview -> R.string.selftest_reinstall_error_grants_review
    ReinstallProblem.GrantsFailed -> R.string.selftest_reinstall_error_grants
}

/** The Fix the row offers after a stopped reinstall: the same one again, or the install screen once the app is gone. */
private fun ReinstallProblem.fixAfter(): SelfTestFix = when (this) {
    ReinstallProblem.Install, ReinstallProblem.GrantsReview, ReinstallProblem.GrantsFailed -> SelfTestFix.InstallWatch
    ReinstallProblem.BuildFile -> SelfTestFix.Build
    else -> SelfTestFix.ReinstallWatchApp
}

/** Held by the one watch settings repair that runs in this process, until its helper and its files are cleaned up. */
private val trustRefreshRuns = Mutex()

private fun TrustRefreshProblem.errorRes(): Int = when (this) {
    TrustRefreshProblem.Unreachable -> R.string.selftest_trust_error_unreachable
    TrustRefreshProblem.Prepare -> R.string.selftest_trust_error_prepare
    TrustRefreshProblem.NotOurs -> R.string.selftest_trust_error_not_ours
    TrustRefreshProblem.Install -> R.string.selftest_trust_error_install
}

/** [text] with every occurrence of [prefix] replaced by `<prefix>`; a blank or very short prefix is left alone. */
internal fun hidePackagePrefix(text: String, prefix: String?): String {
    val p = prefix?.trim().orEmpty()
    return if (p.length < 3) text else text.replace(p, "<prefix>")
}
