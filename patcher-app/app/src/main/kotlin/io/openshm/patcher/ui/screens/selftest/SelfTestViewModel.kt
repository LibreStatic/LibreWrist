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
import io.openshm.patcher.data.ownSigner
import io.openshm.patcher.device.SessionPhoneInstaller
import io.openshm.patcher.ui.screens.install.signerMatch
import android.util.Log
import io.openshm.patcher.device.AdbPurpose
import io.openshm.patcher.device.AdbWatchDevice
import io.openshm.patcher.device.AndroidPhoneProbe
import io.openshm.patcher.device.PhoneGrants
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
        watchOwnSignatures = {
            val journal = PrefsSetupJournal.get(application).read()
            setOfNotNull(ownSigner(application)?.short) + journal.signers.filterKeys { it.startsWith("${Device.Watch.name}:") }.values.map { it.short }
        },
        phoneWearDump = ::readPhoneWearDump,
    )

    private val _state = MutableStateFlow(runner.initial())
    val state: StateFlow<SelfTestUiState> = _state.asStateFlow()

    private var job: Job? = null
    private var saved = false
    private var rerunOnResume = false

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
            SelfTestEvent.Rerun -> start()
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

    /** The screen is in front again; after a fix the checks run once more. */
    fun onResumed() {
        if (rerunOnResume) {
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
            watchLease.using { runner.run(_state) }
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
    private suspend fun readPhoneWearDump(): String? = withContext(Dispatchers.IO) {
        val purpose = SelfAdbPurpose.SelfTest
        if (!SelfAdbController.begin(purpose, this@SelfTestViewModel)) return@withContext null
        try {
            SelfAdbService.start(getApplication())
            val snapshot = withTimeoutOrNull(WEAR_DUMP_WAIT_MS) {
                SelfAdbController.state.first {
                    it.purpose != purpose || !it.active || it.phase == SelfAdbPhase.Granting || it.phase in USER_PHASES
                }
            }
            if (snapshot == null || snapshot.purpose != purpose || snapshot.phase != SelfAdbPhase.Granting) return@withContext null
            val client = SelfAdbController.takeClient(purpose, this@SelfTestViewModel) ?: return@withContext null
            client.shell(WEAR_DUMP_COMMAND).takeIf { it.isSuccess }?.stdout
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            Log.w(TAG, "reading the phone's Wear Data Layer failed: ${e.javaClass.simpleName}")
            null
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
        watchLease.close()
        super.onCleared()
    }

    private companion object {
        const val TAG = "SelfTest"
        const val WEAR_DUMP_WAIT_MS = 20_000L

        /** Phases that need the user (a settings screen or a code): the silent attempt gives up there. */
        val USER_PHASES = setOf(SelfAdbPhase.WaitingForService, SelfAdbPhase.WaitingForCode, SelfAdbPhase.WrongCode, SelfAdbPhase.Ambiguous, SelfAdbPhase.Failed)
    }
}

/** [text] with every occurrence of [prefix] replaced by `<prefix>`; a blank or very short prefix is left alone. */
internal fun hidePackagePrefix(text: String, prefix: String?): String {
    val p = prefix?.trim().orEmpty()
    return if (p.length < 3) text else text.replace(p, "<prefix>")
}
