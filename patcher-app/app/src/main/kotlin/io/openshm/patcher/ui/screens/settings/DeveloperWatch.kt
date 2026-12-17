package io.openshm.patcher.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Hotel
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.HealthAndSafety
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material.icons.rounded.Watch
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.openshm.patcher.R
import io.openshm.patcher.device.UnreachableReason
import io.openshm.patcher.device.WatchCheck
import io.openshm.patcher.ui.components.PatcherAlertDialog
import io.openshm.patcher.ui.theme.PatcherTheme

/** What the status card of the developer options asks the screen to do. */
internal class WatchActions(
    val onRetry: () -> Unit,
    val onHowTo: () -> Unit,
    val onPair: () -> Unit,
    val onDevices: () -> Unit,
)

/** The first block of the developer options: connecting, what went wrong with the connection, or the connected watch. */
@Composable
internal fun WatchStatusCard(watch: WatchUi, actions: WatchActions, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val status = PatcherTheme.status
    when (watch) {
        WatchUi.Checking -> StatusCard(
            container = colors.primaryContainer,
            content = colors.onPrimaryContainer,
            title = stringResource(R.string.dev_watch_checking_title),
            detail = stringResource(R.string.dev_watch_checking_detail),
            modifier = modifier,
            leading = { CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp) },
            below = { LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 12.dp)) },
        )
        is WatchUi.Result -> when (val check = watch.check) {
            WatchCheck.NotPaired -> PairCard(R.string.dev_watch_not_paired_detail, actions, modifier)
            is WatchCheck.Unreachable -> when (check.reason) {
                UnreachableReason.NeedsPairing -> PairCard(R.string.dev_watch_needs_pairing_detail, actions, modifier)
                UnreachableReason.WrongDevice -> DevicesCard(R.string.dev_watch_wrong_device_title, R.string.dev_watch_wrong_device_detail, actions, modifier)
                UnreachableReason.KeyUnreadable -> DevicesCard(R.string.dev_watch_key_title, R.string.dev_watch_key_detail, actions, modifier)
                UnreachableReason.NotFound, UnreachableReason.Other -> StatusCard(
                    container = colors.errorContainer,
                    content = colors.onErrorContainer,
                    title = stringResource(R.string.dev_watch_unreachable_title),
                    detail = stringResource(R.string.dev_watch_unreachable_detail),
                    modifier = modifier,
                    leading = { Icon(Icons.Rounded.Warning, contentDescription = null, modifier = Modifier.size(28.dp)) },
                    below = {
                        Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Button(
                                onClick = actions.onRetry,
                                colors = ButtonDefaults.buttonColors(containerColor = colors.error, contentColor = colors.onError),
                            ) { Text(stringResource(R.string.dev_watch_retry)) }
                            TextButton(onClick = actions.onHowTo, colors = ButtonDefaults.textButtonColors(contentColor = colors.onErrorContainer)) {
                                Text(stringResource(R.string.dev_watch_howto))
                            }
                        }
                    },
                )
            }
            is WatchCheck.Connected -> StatusCard(
                container = status.successContainer,
                content = status.onSuccessContainer,
                title = check.model?.let { stringResource(R.string.dev_watch_connected, it) }
                    ?: stringResource(R.string.dev_watch_connected_generic),
                detail = when {
                    check.appsInstalled && check.greenTestSupported != false -> stringResource(R.string.dev_watch_apps_compatible)
                    check.appsInstalled -> stringResource(R.string.dev_watch_apps_installed)
                    else -> null
                },
                modifier = modifier,
                leading = { Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = status.success, modifier = Modifier.size(28.dp)) },
                below = {
                    TextButton(onClick = actions.onRetry, colors = ButtonDefaults.textButtonColors(contentColor = status.onSuccessContainer)) {
                        Text(stringResource(R.string.dev_watch_check_again))
                    }
                },
            )
        }
    }
}

@Composable
private fun PairCard(detail: Int, actions: WatchActions, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    StatusCard(
        container = colors.primaryContainer,
        content = colors.onPrimaryContainer,
        title = stringResource(R.string.dev_watch_not_paired_title),
        detail = stringResource(detail),
        modifier = modifier,
        leading = { Icon(Icons.Rounded.Link, contentDescription = null, modifier = Modifier.size(28.dp)) },
        below = {
            Button(onClick = actions.onPair, modifier = Modifier.padding(top = 8.dp).fillMaxWidth()) {
                Text(stringResource(R.string.dev_watch_pair))
            }
        },
    )
}

@Composable
private fun DevicesCard(title: Int, detail: Int, actions: WatchActions, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    StatusCard(
        container = colors.errorContainer,
        content = colors.onErrorContainer,
        title = stringResource(title),
        detail = stringResource(detail),
        modifier = modifier,
        leading = { Icon(Icons.Rounded.Warning, contentDescription = null, modifier = Modifier.size(28.dp)) },
        below = {
            Button(
                onClick = actions.onDevices,
                modifier = Modifier.padding(top = 8.dp).fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = colors.error, contentColor = colors.onError),
            ) { Text(stringResource(R.string.dev_watch_open_devices)) }
        },
    )
}

@Composable
private fun StatusCard(
    container: Color,
    content: Color,
    title: String,
    detail: String?,
    modifier: Modifier = Modifier,
    leading: @Composable () -> Unit,
    below: @Composable () -> Unit = {},
) {
    Surface(shape = RoundedCornerShape(24.dp), color = container, contentColor = content, modifier = modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Box(Modifier.size(28.dp).padding(top = 2.dp), contentAlignment = Alignment.Center) { leading() }
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold))
                if (detail != null) Text(detail, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 2.dp))
                below()
            }
        }
    }
}

/** The amber card shown over a connected watch whose apps are missing or too old for the tests; [onAction] opens the update dialog. */
@Composable
internal fun WatchAppsWarning(connected: WatchCheck.Connected, onAction: () -> Unit, modifier: Modifier = Modifier) {
    if (connected.appsInstalled && connected.greenTestSupported != false) return
    val status = PatcherTheme.status
    val missing = !connected.appsInstalled
    Surface(shape = RoundedCornerShape(24.dp), color = status.warningContainer, contentColor = status.onWarningContainer, modifier = modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Warning, contentDescription = null, tint = status.warning)
                Text(
                    stringResource(if (missing) R.string.dev_watch_no_apps_title else R.string.dev_watch_old_apps_title),
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                )
            }
            Button(
                onClick = onAction,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = status.warning, contentColor = status.warningContainer),
            ) {
                Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(20.dp))
                Text(
                    stringResource(if (missing) R.string.dev_watch_no_apps_action else R.string.dev_watch_old_apps_action),
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
        }
    }
}

/** "Update the watch apps": the tests need the apps built by this app, from 0.13.30; sends the user to the build flow. */
@Composable
internal fun UpdateWatchAppsDialog(missing: Boolean, onRebuild: () -> Unit, onDismiss: () -> Unit) {
    PatcherAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.dev_update_title)) },
        text = { Text(stringResource(if (missing) R.string.dev_update_text_missing else R.string.dev_update_text_old)) },
        confirmButton = { TextButton(onClick = onRebuild) { Text(stringResource(R.string.dev_update_confirm)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.update_action_later)) } },
    )
}

/** What the green light test does and needs, before it starts. */
@Composable
internal fun GreenTestSheet(onStart: () -> Unit, onDismiss: () -> Unit) {
    val tips = listOf(
        Icons.Rounded.Watch to R.string.dev_green_tip_snug,
        Icons.Rounded.Hotel to R.string.dev_green_tip_sleep,
        Icons.Rounded.Refresh to R.string.dev_green_tip_app,
        Icons.Rounded.HealthAndSafety to R.string.dev_green_tip_devmode,
    )
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        // Scrollable: with a large font or a short window the action button must stay reachable.
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                stringResource(R.string.dev_green_sheet_title),
                style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                modifier = Modifier.semantics { heading() },
            )
            Text(stringResource(R.string.dev_green_sheet_lead), style = MaterialTheme.typography.bodyLarge)
            for ((icon, text) in tips) TipRow(icon, stringResource(text))
            Button(onClick = onStart, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.dev_green_start)) }
            TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.action_cancel)) }
        }
    }
}

@Composable
private fun TipRow(icon: ImageVector, text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
    }
}

/** The steps that make the watch reachable. */
@Composable
internal fun HowToConnectSheet(onRetry: () -> Unit, onDismiss: () -> Unit) {
    val steps = listOf(R.string.dev_howto_step1, R.string.dev_howto_step2, R.string.dev_howto_step3)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        // Scrollable: with a large font or a short window the action button must stay reachable.
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                stringResource(R.string.dev_howto_title),
                style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                modifier = Modifier.semantics { heading() },
            )
            steps.forEachIndexed { index, step ->
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(32.dp).background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("${index + 1}", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onPrimaryContainer)
                    }
                    Text(stringResource(step), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                }
            }
            Button(onClick = onRetry, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.dev_howto_retry)) }
        }
    }
}
