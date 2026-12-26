package io.openshm.patcher.ui.screens.install

import android.app.Application
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Undo
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.openshm.patcher.R
import io.openshm.patcher.build.BuildStorage
import io.openshm.patcher.data.AppCatalogue
import io.openshm.patcher.data.Device
import io.openshm.patcher.data.Grant
import io.openshm.patcher.data.GrantKind
import io.openshm.patcher.data.InstallConsent
import io.openshm.patcher.data.LoadedCatalogue
import io.openshm.patcher.data.PrefsAppliedGrants
import io.openshm.patcher.data.PrefsConsent
import io.openshm.patcher.data.SetupSession
import io.openshm.patcher.device.AndroidPhoneProbe
import io.openshm.patcher.device.PackageKind
import io.openshm.patcher.device.PhoneGrants
import io.openshm.patcher.device.SessionPhoneInstaller
import io.openshm.patcher.ui.components.CheckStatus
import io.openshm.patcher.ui.components.NoteRow
import io.openshm.patcher.ui.components.PrimaryAction
import io.openshm.patcher.ui.components.SectionTitle
import io.openshm.patcher.ui.components.SinglePaneMaxWidth
import io.openshm.patcher.ui.components.TopActions
import io.openshm.patcher.ui.components.WavyBusyProgress
import io.openshm.patcher.ui.screens.welcome.AppChange
import io.openshm.patcher.ui.screens.welcome.ChangesContent
import io.openshm.patcher.ui.screens.welcome.DeviceChanges
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/*
 * The review screen: one per install run, covering the phone and the watch, between the build and the
 * installs. Its confirm button is the one confirmation of the run's set of changes; it never fires by
 * itself, not even in unattended mode. System confirmations (Android's installer) still come on top.
 */

data class ReviewUiState(
    val plan: InstallPlan? = null,
    val changes: List<DeviceChanges> = emptyList(),
    /** Consent items the last confirmation did not cover (everything on a first run). */
    val newItems: Set<String> = emptySet(),
    /** An earlier plan was confirmed: only what is new is marked. */
    val update: Boolean = false,
    val confirmed: Boolean = false,
)

/** The review cards of [plan]; [newItems] marks what the last confirmation did not cover. */
internal fun reviewChanges(plan: InstallPlan, newItems: Set<String>, catalogue: LoadedCatalogue): List<DeviceChanges> =
    Device.entries.map { device ->
        DeviceChanges(
            device = device,
            apps = plan.apps.filter { it.device == device }.map { app ->
                AppChange(
                    outputId = app.outputId,
                    label = app.output.label,
                    packageName = app.packageName,
                    grants = app.grants.map { it.grant },
                    purpose = app.output.purpose,
                    icon = catalogue.appOf(app.outputId)?.icon.orEmpty(),
                    installedVersion = app.installedVersion,
                    newVersion = app.newVersion,
                    installed = app.installed,
                    grantStatus = app.grants.associate { grantKey(it.grant) to it.status },
                    newGrants = app.grants.map { grantKey(it.grant) }.filter { "grant:${app.outputId}:$it" in newItems }.toSet(),
                    isNew = newItems.any { it.startsWith("app:${device.name}:${app.outputId}:") },
                )
            },
            disables = plan.disables.filter { it.device == device },
        )
    }

class ReviewViewModel(application: Application) : AndroidViewModel(application) {
    private val _state = MutableStateFlow(ReviewUiState())
    val state: StateFlow<ReviewUiState> = _state.asStateFlow()

    init {
        InstallConsent.attach(PrefsConsent(application))
        viewModelScope.launch(Dispatchers.IO) { load() }
    }

    private fun load() {
        val app = getApplication<Application>()
        val catalogue = AppCatalogue.current
        val session = SetupSession.state.value
        val outputs = runOutputs()
        val installer = SessionPhoneInstaller(app) {}
        val phoneGrants = PhoneGrants(AndroidPhoneProbe(app))
        val built = BuildStorage(app).record.read()?.takeIf { it.prefix == session.packagePrefix }
        val readGrants = HashMap<String, Map<Grant, CheckStatus>>()
        val facts = object : PlanFacts {
            override fun installed(device: Device, packageName: String): Boolean? =
                if (device == Device.Phone) installer.packageKind(packageName) != PackageKind.Missing else null

            override fun installedVersion(device: Device, packageName: String): String? =
                if (device == Device.Phone) installer.installedVersionName(packageName) else null

            override fun newVersion(outputId: String): String? =
                built?.outputs?.firstOrNull { it.outputId == outputId }?.path?.let { installer.archiveVersionName(File(it)) }

            override fun granted(device: Device, packageName: String, grant: Grant): Boolean? {
                if (device != Device.Phone || grant.kind == GrantKind.SecureSetting || grant.kind == GrantKind.GlobalSetting) return null
                val rows = readGrants.getOrPut(packageName) {
                    val all = outputs.firstOrNull { it.packageName(session.packagePrefix) == packageName }
                        ?.let { catalogue.grantsFor(it.id, session.skippedApps, session.disabledPatches) }.orEmpty()
                    phoneGrants.refresh(packageName, all.map { GrantRow(it, CheckStatus.Pending) }).associate { it.grant to it.status }
                }
                return rows[grant]?.let { it == CheckStatus.Passed }
            }
        }
        val applied = PrefsAppliedGrants(app)
        val plan = buildPlan(catalogue, outputs, session.packagePrefix, session.skippedApps, facts, session.disabledPatches, applied::applied)
        val record = InstallConsent.record.value
        val newItems = newSinceConsent(record, plan.consentItems)
        _state.update {
            it.copy(plan = plan, changes = reviewChanges(plan, reviewMarks(record, newItems), catalogue), newItems = newItems, update = record?.intact == true)
        }
    }

    /** The user confirmed: this exact set of changes may run, also unattended, until it changes. */
    fun confirm() {
        val plan = _state.value.plan ?: return
        InstallConsent.confirm(plan.consentItems)
        _state.update { it.copy(confirmed = true) }
    }
}

/**
 * The review of one install run. [onConfirmed] runs after the confirmation was stored; the button never
 * advances on a countdown.
 */
@Composable
fun InstallReviewScreen(state: ReviewUiState, onConfirm: () -> Unit, onBack: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).windowInsetsPadding(WindowInsets.safeDrawing)) {
        TopActions(onBack = onBack, modifier = Modifier.padding(top = 8.dp))
        val plan = state.plan
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
            if (plan == null) {
                Column(Modifier.widthIn(max = SinglePaneMaxWidth).fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.review_title), style = MaterialTheme.typography.headlineSmall)
                    Text(stringResource(R.string.review_loading), style = MaterialTheme.typography.bodyMedium)
                    WavyBusyProgress()
                }
            } else {
                ChangesContent(
                    state.changes,
                    Modifier.widthIn(max = SinglePaneMaxWidth).fillMaxWidth(),
                    title = stringResource(R.string.review_title),
                    intro = stringResource(if (state.update) R.string.review_intro_update else R.string.review_intro),
                    trailing = { ReviewNotes(plan) },
                )
            }
        }
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = SinglePaneMaxWidth).fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp)) {
                // Never `auto`: this is the confirmation itself.
                PrimaryAction(stringResource(R.string.review_confirm), onConfirm, enabled = plan != null)
            }
        }
    }
}

/** Settings that change, what happens to data, and what can be undone later. */
@Composable
private fun ReviewNotes(plan: InstallPlan) {
    Column(Modifier.padding(horizontal = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (plan.devMode || plan.systemWide.isNotEmpty()) {
            SectionTitle(stringResource(R.string.review_settings_title))
            if (plan.systemWide.isNotEmpty()) NoteRow(Icons.Rounded.Settings, stringResource(R.string.review_settings_system_wide))
            if (plan.devMode) NoteRow(Icons.Rounded.Settings, stringResource(R.string.review_settings_devmode))
        }
        SectionTitle(stringResource(R.string.review_data_title))
        NoteRow(Icons.Rounded.Inventory2, stringResource(R.string.review_data_body))
        SectionTitle(stringResource(R.string.review_undo_title))
        val undo = undoNotes(plan).map { stringResource(it) }
        NoteRow(Icons.Rounded.Undo, undo.joinToString(" "))
        NoteRow(Icons.Rounded.Undo, stringResource(if (plan.devMode) R.string.review_undo_manual else R.string.review_undo_manual_pairing))
    }
}

/**
 * What the review marks as new: only what an intact earlier confirmation did not cover. Without one (a
 * first install, or the first review after updating LibreWrist) nothing is marked: everything would be.
 */
internal fun reviewMarks(record: ConsentRecord?, newItems: Set<String>): Set<String> = if (record?.intact == true) newItems else emptySet()

/** The sentences about undoing [plan] later, only those that apply to it. */
internal fun undoNotes(plan: InstallPlan): List<Int> = buildList {
    add(R.string.review_undo_apps)
    if (plan.disables.isNotEmpty()) add(R.string.review_undo_stock)
    if (plan.systemWide.isNotEmpty()) add(R.string.review_undo_exemption)
}
