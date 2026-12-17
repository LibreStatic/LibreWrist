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
import androidx.compose.material.icons.rounded.Watch
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import io.openshm.patcher.device.GreenLightResult
import io.openshm.patcher.device.PpgDumpStatus
import io.openshm.patcher.ui.components.ConsentDialog
import io.openshm.patcher.ui.components.ConsentSection
import io.openshm.patcher.ui.components.OutlinedAction
import io.openshm.patcher.ui.components.TopActions
import io.openshm.patcher.ui.update.UpdateNotice
import kotlin.math.roundToInt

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
    onPpgDumpCheck: () -> Unit = {},
    onGreenTest: () -> Unit = {},
    onGreenTestConfirm: () -> Unit = {},
    onGreenTestDismiss: () -> Unit = {},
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
                val ppgOn = state.ppgDump == PpgDumpStatus.On
                val ppgEnabled = (state.ppgDump == PpgDumpStatus.On || state.ppgDump == PpgDumpStatus.Off) && !state.ppgDumpBusy
                Text(
                    stringResource(R.string.settings_developer_heading),
                    style = MaterialTheme.typography.titleSmall,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp).semantics { heading() },
                )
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
                            color = if (ppgEnabled || ppgOn) colors.onSurface else colors.onSurfaceVariant,
                        )
                        Text(
                            stringResource(if (ppgOn) R.string.settings_ppg_dump_on else R.string.settings_ppg_dump_summary),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                        )
                    }
                    Switch(ppgOn, onCheckedChange = null, enabled = ppgEnabled)
                }
                if (state.ppgDump == PpgDumpStatus.NotPaired) {
                    Text(
                        stringResource(R.string.settings_ppg_dump_pair),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 8.dp),
                    )
                } else {
                    if (state.ppgDump == PpgDumpStatus.Unknown || state.ppgDump == PpgDumpStatus.Unavailable) {
                        Text(
                            stringResource(R.string.settings_ppg_dump_connect),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 8.dp),
                        )
                    }
                    // Always offered with a paired watch: a watch restart clears the option without any event
                    // on this screen, so a shown On or Off can be stale.
                    OutlinedAction(
                        stringResource(R.string.settings_ppg_dump_check),
                        onPpgDumpCheck,
                        Icons.Rounded.Watch,
                        enabled = !state.ppgDumpBusy,
                    )
                }
                if (state.ppgDumpFailed) {
                    Text(
                        stringResource(R.string.settings_ppg_dump_failed),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.error,
                        modifier = Modifier.padding(horizontal = 8.dp),
                    )
                }
                val greenEnabled = state.ppgDump != PpgDumpStatus.NotPaired && !state.greenTestRunning
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .clickable(enabled = greenEnabled, role = Role.Button, onClick = onGreenTest)
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            stringResource(R.string.settings_green_test),
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (greenEnabled) colors.onSurface else colors.onSurfaceVariant,
                        )
                        Text(
                            stringResource(
                                if (state.greenTestRunning) R.string.settings_green_test_running else R.string.settings_green_test_summary,
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                        )
                    }
                    if (state.greenTestRunning) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 3.dp)
                }
                state.greenTestResult?.let { result ->
                    Text(
                        greenTestResultText(result),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (result is GreenLightResult.Works) colors.primary else colors.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 8.dp),
                    )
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
    }
    if (state.greenTestConfirm) {
        ConsentDialog(
            title = stringResource(R.string.settings_green_test_confirm_title),
            lead = stringResource(R.string.settings_green_test_confirm_lead),
            sections = greenTestConsentSections(),
            confirmText = stringResource(R.string.settings_green_test_confirm),
            onConfirm = onGreenTestConfirm,
            onDismiss = onGreenTestDismiss,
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
private fun greenTestResultText(result: GreenLightResult): String = when (result) {
    is GreenLightResult.Works -> stringResource(R.string.settings_green_test_works, result.readings)
    is GreenLightResult.NoSignal -> stringResource(R.string.settings_green_test_no_signal, result.readings - (result.statuses[0] ?: 0))
    GreenLightResult.NoReadings -> stringResource(R.string.settings_green_test_no_readings)
    GreenLightResult.DevModeOff -> stringResource(R.string.settings_green_test_dev_mode)
    GreenLightResult.Busy -> stringResource(R.string.settings_green_test_busy)
    is GreenLightResult.Failed -> stringResource(R.string.settings_green_test_failed_reason, result.reason)
    GreenLightResult.NotPaired -> stringResource(R.string.settings_ppg_dump_pair)
    GreenLightResult.Unavailable -> stringResource(R.string.settings_green_test_unavailable)
}

@Composable
private fun greenTestConsentSections() = listOf(
    ConsentSection(Icons.Rounded.Watch, stringResource(R.string.settings_green_test_restart_head), stringResource(R.string.settings_green_test_restart_body)),
    ConsentSection(Icons.Rounded.MonitorHeart, stringResource(R.string.settings_green_test_apnea_head), stringResource(R.string.settings_green_test_apnea_body)),
    ConsentSection(Icons.Rounded.Schedule, stringResource(R.string.settings_green_test_still_head), stringResource(R.string.settings_green_test_still_body)),
    ConsentSection(Icons.Rounded.HealthAndSafety, stringResource(R.string.settings_green_test_devmode_head), stringResource(R.string.settings_green_test_devmode_body)),
)

@Composable
internal fun ppgDumpConsentSections() = listOf(
    ConsentSection(Icons.Rounded.MonitorHeart, stringResource(R.string.settings_ppg_dump_what_head), stringResource(R.string.settings_ppg_dump_what_body)),
    ConsentSection(Icons.Rounded.HealthAndSafety, stringResource(R.string.settings_ppg_dump_why_head), stringResource(R.string.settings_ppg_dump_why_body)),
    ConsentSection(Icons.Rounded.Visibility, stringResource(R.string.settings_ppg_dump_who_head), stringResource(R.string.settings_ppg_dump_who_body)),
    ConsentSection(Icons.Rounded.Schedule, stringResource(R.string.settings_ppg_dump_how_head), stringResource(R.string.settings_ppg_dump_how_body)),
)
