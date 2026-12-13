package io.openshm.patcher.ui.screens.signingkey

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.openshm.patcher.R
import io.openshm.patcher.ui.screens.build.cloudNoticeText
import io.openshm.patcher.data.CloudChoice
import io.openshm.patcher.ui.components.ContainerTextAction
import io.openshm.patcher.ui.components.PatcherAlertDialog

/**
 * The optional Google account copy: a switch that shows the user's choice, a line with what is stored,
 * a delete action when some copy exists, and the one-time notice for copies earlier versions made.
 * Hidden when Play services cannot be used and nothing is known about a copy.
 */
@Composable
internal fun CloudCopySection(state: SigningKeyUiState, onEvent: (SigningKeyEvent) -> Unit) {
    if (!state.cloudAvailable) return
    val colors = MaterialTheme.colorScheme
    val on = state.cloudChoice == CloudChoice.Allowed
    if (state.cloudNotice) {
        Surface(shape = RoundedCornerShape(20.dp), color = colors.secondaryContainer, contentColor = colors.onSecondaryContainer) {
            Column(Modifier.fillMaxWidth().padding(start = 16.dp, top = 12.dp, end = 4.dp, bottom = 4.dp)) {
                Text(stringResource(cloudNoticeText(state.cloudNoticeRestored)), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(end = 12.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    ContainerTextAction(stringResource(R.string.privacy_cloud_delete), { onEvent(SigningKeyEvent.AskDeleteCloudCopy) }, colors.onSecondaryContainer)
                    ContainerTextAction(stringResource(R.string.privacy_cloud_notice_keep), { onEvent(SigningKeyEvent.KeepCloudNotice) }, colors.onSecondaryContainer)
                }
            }
        }
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .toggleable(on, enabled = !state.busy, role = Role.Switch) { onEvent(SigningKeyEvent.SetCloudCopy(it)) }
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.privacy_cloud_switch), style = MaterialTheme.typography.bodyLarge)
            Text(stringResource(cloudSubtitle(state)), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
        Switch(on, onCheckedChange = null, enabled = !state.busy)
    }
    if (state.cloudStored && !on) {
        TextButton(onClick = { onEvent(SigningKeyEvent.AskDeleteCloudCopy) }, enabled = !state.busy) {
            Icon(Icons.Rounded.DeleteOutline, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
            Text(stringResource(R.string.privacy_cloud_delete))
        }
    }
}

/** The line under the switch: what is stored, in plain words. */
internal fun cloudSubtitle(state: SigningKeyUiState): Int = when {
    state.cloudChoice != CloudChoice.Allowed -> if (state.cloudStored) R.string.privacy_cloud_state_off_stored else R.string.privacy_cloud_state_off
    state.cloud == CloudStatus.Saved -> R.string.privacy_cloud_state_saved
    state.cloud == CloudStatus.LocalOnly -> R.string.key_backup_cloud_local_only
    state.cloud == CloudStatus.Differs -> R.string.privacy_cloud_state_differs
    else -> R.string.privacy_cloud_state_pending
}

/** Confirms deleting the copy; warns when it holds a different key than the one on this phone. */
@Composable
internal fun DeleteCloudCopyDialog(otherKey: Boolean, onEvent: (SigningKeyEvent) -> Unit) {
    PatcherAlertDialog(
        onDismissRequest = { onEvent(SigningKeyEvent.DismissDeleteCloudCopy) },
        icon = { Icon(Icons.Rounded.DeleteOutline, contentDescription = null) },
        title = { Text(stringResource(R.string.privacy_cloud_off_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.privacy_cloud_off_body), style = MaterialTheme.typography.bodyMedium)
                if (otherKey) {
                    Text(stringResource(R.string.privacy_cloud_off_other_key), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onEvent(SigningKeyEvent.ConfirmDeleteCloudCopy) }) { Text(stringResource(R.string.privacy_cloud_off_confirm)) }
        },
        dismissButton = {
            TextButton(onClick = { onEvent(SigningKeyEvent.DismissDeleteCloudCopy) }) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}
