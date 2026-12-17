package io.openshm.patcher.ui.screens.settings

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.HealthAndSafety
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.Update
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.openshm.patcher.R
import io.openshm.patcher.data.ADVANCE_SECONDS_MAX
import io.openshm.patcher.data.ADVANCE_SECONDS_MIN
import io.openshm.patcher.device.WatchCheck
import io.openshm.patcher.ui.components.ConsentDialog
import io.openshm.patcher.ui.components.ConsentSection
import io.openshm.patcher.ui.components.OutlinedAction
import io.openshm.patcher.ui.components.TopActions
import io.openshm.patcher.ui.update.UpdateNotice
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/** App settings: the unattended-mode wait between steps, the update check, the signing key, the developer options and the installed version. */
@Composable
fun SettingsScreen(
    state: SettingsUiState,
    notice: UpdateNotice?,
    onNoticeShown: () -> Unit,
    onAutoCheck: (Boolean) -> Unit,
    onAdvanceSeconds: (Int) -> Unit,
    onCheckNow: () -> Unit,
    onSigningKey: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onCatalogueAutoCheck: (Boolean) -> Unit = {},
    onDevices: () -> Unit = {},
    onPpgDump: (Boolean) -> Unit = {},
    onPpgDumpConfirm: () -> Unit = {},
    onPpgDumpDismiss: () -> Unit = {},
    onSnackbarShown: () -> Unit = {},
    onWatchCheck: () -> Unit = {},
    onPairWatch: () -> Unit = {},
    onRebuildWatchApps: () -> Unit = {},
    onGreenTestStart: () -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val upToDate = stringResource(R.string.settings_up_to_date)
    val failed = stringResource(R.string.settings_check_failed)
    // A toast, not a snackbar: clearing the notice restarts this effect, which would cancel a snackbar at once.
    LaunchedEffect(notice) {
        val text = when (notice) {
            UpdateNotice.UpToDate -> upToDate
            UpdateNotice.CheckFailed -> failed
            null -> return@LaunchedEffect
        }
        Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
        onNoticeShown()
    }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val ppgOnText = stringResource(R.string.dev_ppg_snackbar_on)
    val ppgOffText = stringResource(R.string.dev_ppg_snackbar_off)
    // Taking the message clears it, which restarts this effect: the snackbar runs in its own scope so that does not cancel it.
    LaunchedEffect(state.ppgSnackbar) {
        val on = state.ppgSnackbar ?: return@LaunchedEffect
        onSnackbarShown()
        scope.launch { snackbar.showSnackbar(if (on) ppgOnText else ppgOffText) }
    }
    var howTo by rememberSaveable { mutableStateOf(false) }
    var updateDialog by rememberSaveable { mutableStateOf(false) }
    var greenSheet by rememberSaveable { mutableStateOf(false) }
    val watchCheck = (state.watch as? WatchUi.Result)?.check
    val connected = watchCheck as? WatchCheck.Connected
    Box(modifier.fillMaxSize().background(colors.surface).windowInsetsPadding(WindowInsets.safeDrawing)) {
        Column(Modifier.fillMaxSize()) {
            TopActions(onBack = onBack)
            Column(
                Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    stringResource(R.string.action_settings),
                    style = MaterialTheme.typography.displaySmall.copy(fontWeight = FontWeight.Bold),
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    stringResource(R.string.automation_unattended_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = colors.primary,
                    modifier = Modifier.semantics { heading() },
                )
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.settings_advance_wait),
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        pluralStringResource(R.plurals.settings_advance_seconds, state.advanceSeconds, state.advanceSeconds),
                        style = MaterialTheme.typography.bodyLarge,
                        color = colors.onSurfaceVariant,
                    )
                }
                Slider(
                    value = state.advanceSeconds.toFloat(),
                    onValueChange = { onAdvanceSeconds(it.roundToInt()) },
                    valueRange = ADVANCE_SECONDS_MIN.toFloat()..ADVANCE_SECONDS_MAX.toFloat(),
                    steps = ADVANCE_SECONDS_MAX - ADVANCE_SECONDS_MIN - 1,
                    // One stop per second, but 57 tick marks would only be noise.
                    colors = SliderDefaults.colors(activeTickColor = Color.Transparent, inactiveTickColor = Color.Transparent),
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
                Text(
                    stringResource(R.string.settings_advance_explainer),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
                Text(
                    stringResource(R.string.settings_updates_heading),
                    style = MaterialTheme.typography.titleSmall,
                    color = colors.primary,
                    modifier = Modifier.padding(top = 8.dp).semantics { heading() },
                )
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .toggleable(state.autoCheck, enabled = state.updatesAvailable, role = Role.Switch, onValueChange = onAutoCheck)
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.settings_auto_check),
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (state.updatesAvailable) colors.onSurface else colors.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(state.autoCheck && state.updatesAvailable, onCheckedChange = null, enabled = state.updatesAvailable)
                }
                Text(
                    stringResource(if (state.updatesAvailable) R.string.settings_updates_explainer else R.string.settings_updates_unavailable),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
                OutlinedAction(
                    stringResource(if (state.checking) R.string.settings_checking else R.string.settings_check_now),
                    onCheckNow,
                    Icons.Rounded.Update,
                    enabled = state.updatesAvailable && !state.checking,
                )
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .toggleable(state.catalogueAutoCheck, role = Role.Switch, onValueChange = onCatalogueAutoCheck)
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.privacy_settings_catalogue_check), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                    Switch(state.catalogueAutoCheck, onCheckedChange = null)
                }
                Text(
                    stringResource(R.string.privacy_settings_catalogue_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .clickable(role = Role.Button, onClick = onSigningKey)
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(Icons.Rounded.Key, contentDescription = null, tint = colors.onSurfaceVariant)
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.home_menu_signing_key), style = MaterialTheme.typography.bodyLarge)
                        Text(
                            stringResource(R.string.settings_signing_key_summary),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .clickable(role = Role.Button, onClick = onDevices)
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(Icons.Rounded.Devices, contentDescription = null, tint = colors.onSurfaceVariant)
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.devices_title), style = MaterialTheme.typography.bodyLarge)
                        Text(
                            stringResource(R.string.devices_settings_summary),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
                WatchStatusCard(
                    state.watch,
                    WatchActions(
                        onRetry = onWatchCheck,
                        onHowTo = { howTo = true },
                        onPair = onPairWatch,
                        onDevices = onDevices,
                    ),
                    Modifier.padding(top = 8.dp),
                )
                if (connected != null) WatchAppsWarning(connected, onAction = { updateDialog = true })
                Text(
                    stringResource(R.string.settings_developer_heading),
                    style = MaterialTheme.typography.titleSmall,
                    color = colors.primary,
                    modifier = Modifier.semantics { heading() },
                )
                val ppgOn = connected?.ppgDump == true
                // An unreadable option (null) stays off limits: it may already be on.
                val ppgEnabled = connected?.ppgDump != null && !state.ppgDumpBusy
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .toggleable(ppgOn, enabled = ppgEnabled, role = Role.Switch, onValueChange = onPpgDump)
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            stringResource(R.string.settings_ppg_dump),
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (ppgEnabled) colors.onSurface else colors.onSurface.copy(alpha = 0.38f),
                        )
                        Text(
                            stringResource(if (ppgOn) R.string.settings_ppg_dump_on else R.string.settings_ppg_dump_summary),
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (ppgEnabled) colors.onSurfaceVariant else colors.onSurfaceVariant.copy(alpha = 0.38f),
                        )
                    }
                    Switch(ppgOn, onCheckedChange = null, enabled = ppgEnabled)
                }
                if (state.ppgDumpFailed) {
                    Text(
                        stringResource(R.string.settings_ppg_dump_failed),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.error,
                        modifier = Modifier.padding(horizontal = 8.dp),
                    )
                }
                val greenEnabled = connected != null && connected.appsInstalled && connected.greenTestSupported != false
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            stringResource(R.string.settings_green_test),
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (greenEnabled) colors.onSurface else colors.onSurface.copy(alpha = 0.38f),
                        )
                        Text(
                            stringResource(R.string.settings_green_test_summary),
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (greenEnabled) colors.onSurfaceVariant else colors.onSurfaceVariant.copy(alpha = 0.38f),
                        )
                    }
                    FilledTonalButton(onClick = { greenSheet = true }, enabled = greenEnabled) {
                        Text(stringResource(R.string.dev_green_test_button))
                    }
                }
                if (connected == null) {
                    Row(
                        Modifier.padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(Icons.Rounded.Info, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
                        Text(
                            stringResource(R.string.dev_options_need_watch),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
                Text(
                    stringResource(R.string.settings_version_label),
                    style = MaterialTheme.typography.titleSmall,
                    color = colors.primary,
                    modifier = Modifier.padding(top = 8.dp).semantics { heading() },
                )
                Text(
                    stringResource(R.string.settings_version_value, state.versionName, state.versionCode),
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
            }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(16.dp))
    }
    if (howTo) {
        HowToConnectSheet(onRetry = { howTo = false; onWatchCheck() }, onDismiss = { howTo = false })
    }
    if (greenSheet) {
        GreenTestSheet(onStart = { greenSheet = false; onGreenTestStart() }, onDismiss = { greenSheet = false })
    }
    if (updateDialog) {
        UpdateWatchAppsDialog(
            missing = connected?.appsInstalled == false,
            onRebuild = { updateDialog = false; onRebuildWatchApps() },
            onDismiss = { updateDialog = false },
        )
    }
    if (state.ppgDumpConfirm) {
        ConsentDialog(
            title = stringResource(R.string.settings_ppg_dump_confirm_title),
            lead = stringResource(R.string.settings_ppg_dump_confirm_lead),
            sections = ppgDumpConsentSections(),
            confirmText = stringResource(R.string.settings_ppg_dump_confirm),
            onConfirm = onPpgDumpConfirm,
            onDismiss = onPpgDumpDismiss,
        )
    }
}

@Composable
internal fun ppgDumpConsentSections() = listOf(
    ConsentSection(Icons.Rounded.MonitorHeart, stringResource(R.string.settings_ppg_dump_what_head), stringResource(R.string.settings_ppg_dump_what_body)),
    ConsentSection(Icons.Rounded.HealthAndSafety, stringResource(R.string.settings_ppg_dump_why_head), stringResource(R.string.settings_ppg_dump_why_body)),
    ConsentSection(Icons.Rounded.Visibility, stringResource(R.string.settings_ppg_dump_who_head), stringResource(R.string.settings_ppg_dump_who_body)),
    ConsentSection(Icons.Rounded.Schedule, stringResource(R.string.settings_ppg_dump_how_head), stringResource(R.string.settings_ppg_dump_how_body)),
)
