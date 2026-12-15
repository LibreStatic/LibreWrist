package io.openshm.patcher.ui.screens.devices

import android.text.format.DateUtils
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Watch
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.openshm.patcher.R
import io.openshm.patcher.adb.AdbRole
import io.openshm.patcher.ui.components.DeviceBadge
import io.openshm.patcher.ui.components.InstructionText
import io.openshm.patcher.ui.components.NoteRow
import io.openshm.patcher.ui.components.OutlinedAction
import io.openshm.patcher.ui.components.PackageId
import io.openshm.patcher.ui.components.PatcherAlertDialog
import io.openshm.patcher.ui.components.QuietAction
import io.openshm.patcher.ui.components.SectionTitle
import io.openshm.patcher.ui.components.TopActions

/**
 * Settings > Devices: the paired watch and this phone. Three separate actions per device, each with
 * its own wording: Disconnect (closes the connection, keeps the pairing), Forget on this phone (deletes
 * LibreWrist's key and record) and Remove access on the device (instructions; only the device can do it).
 */
@Composable
fun DevicesScreen(
    state: DevicesUiState,
    onEvent: (DevicesEvent) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    /** Opens the self-test (its Data Layer row checks the watch's Health Monitor against this phone). */
    onSelfTest: () -> Unit = {},
    /** Opens the watch troubleshooting screen. */
    onWatchTroubleshoot: () -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val message = state.message?.let { stringResource(it) }
    // A toast, like Settings: clearing the message restarts this effect.
    LaunchedEffect(message) {
        if (message == null) return@LaunchedEffect
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        onEvent(DevicesEvent.MessageShown)
    }
    Box(modifier.fillMaxSize().background(colors.surface).windowInsetsPadding(WindowInsets.safeDrawing)) {
        Column(Modifier.fillMaxSize()) {
            TopActions(onBack = onBack)
            Column(
                Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    stringResource(R.string.devices_title),
                    style = MaterialTheme.typography.displaySmall.copy(fontWeight = FontWeight.Bold),
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    stringResource(R.string.devices_intro),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                )
                DeviceSection(state.watch, state, onEvent, onSelfTest, onWatchTroubleshoot)
                DeviceSection(state.phone, state, onEvent)
                if (!state.isolationAvailable) NoteRow(Icons.Rounded.Info, stringResource(R.string.devices_isolation_unavailable))
                NoteRow(Icons.Rounded.Info, stringResource(R.string.devices_android_note))
            }
        }
    }
    when (val dialog = state.dialog) {
        is DevicesDialog.Forget -> ForgetDialog(dialog.role, state, onEvent)
        is DevicesDialog.RemoveAccess -> RemoveAccessDialog(dialog.role, onEvent)
        is DevicesDialog.ReplaceKey -> PatcherAlertDialog(
            onDismissRequest = { onEvent(DevicesEvent.Dismiss) },
            title = { Text(stringResource(R.string.devices_replace_title)) },
            text = { Text(stringResource(R.string.devices_replace_body)) },
            confirmButton = {
                TextButton(onClick = { onEvent(DevicesEvent.ConfirmReplaceKey) }) { Text(stringResource(R.string.devices_replace_confirm)) }
            },
            dismissButton = { TextButton(onClick = { onEvent(DevicesEvent.Dismiss) }) { Text(stringResource(R.string.devices_cancel)) } },
        )
        null -> Unit
    }
}

@Composable
private fun DeviceSection(
    card: DeviceCard,
    state: DevicesUiState,
    onEvent: (DevicesEvent) -> Unit,
    onSelfTest: () -> Unit = {},
    onWatchTroubleshoot: () -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    val onWatch = card.role == AdbRole.Watch
    Column {
        SectionTitle(stringResource(if (onWatch) R.string.devices_watch_title else R.string.devices_phone_title))
        Surface(shape = RoundedCornerShape(20.dp), color = colors.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    DeviceBadge(onWatch, if (onWatch) Icons.Rounded.Watch else Icons.Rounded.PhoneAndroid)
                    Column(Modifier.weight(1f)) {
                        Text(
                            card.model ?: stringResource(if (onWatch) R.string.devices_watch_title else R.string.devices_phone_title),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            stringResource(statusText(card.status)),
                            style = MaterialTheme.typography.bodyMedium,
                            color = statusColor(card.status),
                        )
                    }
                }
                // The next step for a replaced watch: pairing it is what makes it the watch.
                if (card.status == DeviceStatus.WrongDevice) Detail(stringResource(R.string.devices_error_wrong_watch))
                card.serialTail?.let { Detail(stringResource(R.string.devices_serial_tail, it)) }
                card.lastActivityAt?.let {
                    val ago = DateUtils.getRelativeTimeSpanString(it, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()
                    Detail(stringResource(R.string.devices_last_used, ago))
                }
                if (card.operations.isNotEmpty()) {
                    Detail(stringResource(R.string.devices_operations, card.operations.map { stringResource(it) }.joinToString(", ")))
                }
                KeyLines(card)
                if (!onWatch && card.sharedKey && state.isolationAvailable) SharedKeyNote(state, onEvent)
                if (card.status == DeviceStatus.KeyUnreadable) {
                    OutlinedAction(
                        stringResource(R.string.devices_action_replace_key),
                        { onEvent(DevicesEvent.AskReplaceKey(card.role)) },
                        Icons.Rounded.Key,
                    )
                }
                if (card.busy) Detail(stringResource(R.string.devices_busy))
                OutlinedAction(
                    stringResource(R.string.devices_action_disconnect),
                    { onEvent(DevicesEvent.Disconnect(card.role)) },
                    Icons.Rounded.LinkOff,
                    enabled = card.canDisconnect && !card.busy,
                )
                OutlinedAction(
                    stringResource(R.string.devices_action_forget),
                    { onEvent(DevicesEvent.AskForget(card.role)) },
                    Icons.Rounded.Delete,
                    enabled = card.canForget && !card.busy,
                    tint = if (card.canForget && !card.busy) colors.error else Color.Unspecified,
                )
                QuietAction(stringResource(R.string.devices_action_remove_access), { onEvent(DevicesEvent.AskRemoveAccess(card.role)) })
                // Shown for any paired watch: the view model does not know whether a watch Health Monitor is in the setup.
                if (onWatch && card.status != DeviceStatus.NotPaired) {
                    QuietAction(stringResource(R.string.devices_action_check_health_monitor), onSelfTest)
                    QuietAction(stringResource(R.string.devices_action_watch_troubleshoot), onWatchTroubleshoot)
                }
            }
        }
    }
}

@Composable
private fun KeyLines(card: DeviceCard) {
    val md5 = card.keyMd5
    if (md5 == null) {
        Detail(stringResource(R.string.devices_key_none))
        return
    }
    var open by rememberSaveable(card.role) { mutableStateOf(false) }
    Column(
        Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.devices_key_details)) { open = !open },
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Detail(stringResource(R.string.devices_key_line))
        PackageId(md5, maxLines = 2)
        if (open) {
            card.keySha256?.let {
                Detail(stringResource(R.string.devices_key_sha256))
                PackageId(it.chunked(4).joinToString(" "), maxLines = 4)
            }
            Detail(stringResource(R.string.devices_key_md5_hint))
        } else {
            Text(
                stringResource(R.string.devices_key_details),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun SharedKeyNote(state: DevicesUiState, onEvent: (DevicesEvent) -> Unit) {
    if (state.separateRequested) {
        Detail(stringResource(R.string.devices_separate_requested))
        QuietAction(stringResource(R.string.devices_separate_cancel), { onEvent(DevicesEvent.RequestSeparateKey(false)) })
    } else {
        Detail(stringResource(R.string.devices_shared_key_note))
        QuietAction(stringResource(R.string.devices_separate_now), { onEvent(DevicesEvent.RequestSeparateKey(true)) })
    }
}

@Composable
private fun Detail(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun ForgetDialog(role: AdbRole, state: DevicesUiState, onEvent: (DevicesEvent) -> Unit) {
    val shared = if (role == AdbRole.Watch) state.watch.sharedKey else state.phone.sharedKey
    PatcherAlertDialog(
        onDismissRequest = { onEvent(DevicesEvent.Dismiss) },
        title = { Text(stringResource(if (role == AdbRole.Watch) R.string.devices_forget_title_watch else R.string.devices_forget_title_phone)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(if (role == AdbRole.Phone && shared) R.string.devices_forget_shared_phone else R.string.devices_forget_body))
                if (role == AdbRole.Watch && shared) Text(stringResource(R.string.devices_forget_shared_watch))
            }
        },
        confirmButton = {
            TextButton(onClick = { onEvent(DevicesEvent.ConfirmForget) }) {
                Text(stringResource(R.string.devices_forget_confirm), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = { onEvent(DevicesEvent.Dismiss) }) { Text(stringResource(R.string.devices_cancel)) } },
    )
}

@Composable
private fun RemoveAccessDialog(role: AdbRole, onEvent: (DevicesEvent) -> Unit) {
    PatcherAlertDialog(
        onDismissRequest = { onEvent(DevicesEvent.Dismiss) },
        title = { Text(stringResource(R.string.devices_remove_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                InstructionText(stringResource(if (role == AdbRole.Watch) R.string.devices_remove_watch_steps else R.string.devices_remove_phone_steps))
                Text(stringResource(R.string.devices_remove_note), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            if (role == AdbRole.Phone) {
                TextButton(onClick = { onEvent(DevicesEvent.OpenWirelessDebugging) }) {
                    Text(stringResource(R.string.devices_open_wireless_debugging))
                }
            } else {
                TextButton(onClick = { onEvent(DevicesEvent.Dismiss) }) { Text(stringResource(R.string.devices_close)) }
            }
        },
        dismissButton = if (role == AdbRole.Phone) {
            { TextButton(onClick = { onEvent(DevicesEvent.Dismiss) }) { Text(stringResource(R.string.devices_close)) } }
        } else {
            null
        },
    )
}

private fun statusText(status: DeviceStatus): Int = when (status) {
    DeviceStatus.NotPaired -> R.string.devices_status_not_paired
    DeviceStatus.NotConnected -> R.string.devices_status_not_connected
    DeviceStatus.Connecting -> R.string.devices_status_connecting
    DeviceStatus.Connected -> R.string.devices_status_connected
    DeviceStatus.NeedsPairing -> R.string.devices_status_needs_pairing
    DeviceStatus.WrongDevice -> R.string.devices_status_wrong_device
    DeviceStatus.KeyUnreadable -> R.string.devices_status_key_unreadable
}

@Composable
private fun statusColor(status: DeviceStatus): Color = when (status) {
    DeviceStatus.Connected -> MaterialTheme.colorScheme.primary
    DeviceStatus.WrongDevice, DeviceStatus.KeyUnreadable, DeviceStatus.NeedsPairing -> MaterialTheme.colorScheme.error
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}
