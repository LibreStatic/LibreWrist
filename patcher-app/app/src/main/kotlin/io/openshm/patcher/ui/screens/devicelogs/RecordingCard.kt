package io.openshm.patcher.ui.screens.devicelogs

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FiberManualRecord
import androidx.compose.material.icons.rounded.MoreTime
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.openshm.patcher.R
import io.openshm.patcher.device.CaptureStopReason
import io.openshm.patcher.device.logs.CaptureWindow
import io.openshm.patcher.ui.components.ActionRow
import io.openshm.patcher.ui.components.OutlinedAction
import io.openshm.patcher.ui.components.PrimaryAction
import kotlinx.coroutines.delay

/**
 * Start and stop of a recording. Idle: what is recorded and kept (two short lines), the "Include health data"
 * switch (off by default; turning it on asks in a pop-up, see [HealthConsentDialog]) and Start. Recording: the time left, "+30 min" while the limit allows, and Stop.
 */
@Composable
internal fun RecordingCard(state: DeviceLogsUiState, onEvent: (DeviceLogsEvent) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val logs = state.logs
    Surface(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        shape = RoundedCornerShape(20.dp),
        color = if (logs.capturing) colors.tertiaryContainer else colors.surfaceContainerHigh,
        contentColor = if (logs.capturing) colors.onTertiaryContainer else colors.onSurface,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (logs.capturing) {
                val deadline = logs.deadlineMillis
                val now by produceState(System.currentTimeMillis(), deadline) {
                    while (true) {
                        value = System.currentTimeMillis()
                        delay(1_000)
                    }
                }
                val left = deadline?.let { CaptureWindow.remaining(it, now) / 1000 } ?: 0L
                // The theme's error colour is a pale pink in dark mode, too faint on the light container; use the
                // error red that contrasts with the container instead.
                val recordRed = if (colors.tertiaryContainer.luminance() > 0.5f) Color(0xFFB3261E) else Color(0xFFF2B8B5)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Rounded.FiberManualRecord, contentDescription = null, tint = recordRed)
                    Text(
                        stringResource(R.string.privacy_logs_recording_left, DateUtils.formatElapsedTime(left)),
                        style = MaterialTheme.typography.titleSmall,
                    )
                }
                ActionRow {
                    PrimaryAction(stringResource(R.string.device_logs_stop), { onEvent(DeviceLogsEvent.ToggleCapture) }, icon = Icons.Rounded.Stop)
                    OutlinedAction(
                        stringResource(R.string.privacy_logs_extend), { onEvent(DeviceLogsEvent.Extend) }, Icons.Rounded.MoreTime,
                        enabled = logs.canExtend,
                        // The card's on-colour: the default primary label is light on light here.
                        tint = colors.onTertiaryContainer,
                    )
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(stringResource(R.string.privacy_logs_intro_body), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    Text(stringResource(R.string.privacy_logs_intro_limits), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                if (logs.stopReason == CaptureStopReason.TimedOut) {
                    Text(stringResource(R.string.privacy_logs_timed_out), style = MaterialTheme.typography.bodySmall)
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .toggleable(state.includeHealth, role = Role.Switch) { onEvent(DeviceLogsEvent.SetIncludeHealth(it)) }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.privacy_logs_include_health), style = MaterialTheme.typography.bodyLarge)
                        Text(stringResource(R.string.privacy_logs_include_health_hint), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                    Switch(state.includeHealth, onCheckedChange = null)
                }
                PrimaryAction(stringResource(R.string.privacy_logs_start), { onEvent(DeviceLogsEvent.ToggleCapture) }, icon = Icons.Rounded.PlayArrow)
            }
        }
    }
}
