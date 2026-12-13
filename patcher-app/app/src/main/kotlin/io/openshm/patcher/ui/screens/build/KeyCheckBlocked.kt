package io.openshm.patcher.ui.screens.build

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.openshm.patcher.R
import io.openshm.patcher.ui.components.ActionRow
import io.openshm.patcher.ui.components.OutlinedAction
import io.openshm.patcher.ui.components.PatcherAlertDialog
import io.openshm.patcher.ui.components.PrimaryAction
import io.openshm.patcher.ui.components.QuietAction

/**
 * The Build footer when no signing key exists and the Google account copy could not be checked: try
 * again, import a backup, or (after a confirmation) create a new key. Nothing is chosen automatically.
 */
@Composable
internal fun KeyCheckBlockedFooter(onRetry: () -> Unit, onImport: () -> Unit, onNewKey: () -> Unit) {
    Text(stringResource(R.string.privacy_key_check_title), style = MaterialTheme.typography.titleSmall)
    Text(
        stringResource(R.string.privacy_key_check_body),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    ActionRow {
        PrimaryAction(stringResource(R.string.action_retry), onRetry, icon = Icons.Rounded.Refresh)
        OutlinedAction(stringResource(R.string.privacy_key_check_import), onImport, Icons.Rounded.FileOpen)
    }
    QuietAction(stringResource(R.string.privacy_key_check_new), onNewKey)
}

/** Confirms a new signing key: apps signed with an earlier key cannot be updated with it. */
@Composable
internal fun NewKeyDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    PatcherAlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.Warning, contentDescription = null) },
        title = { Text(stringResource(R.string.privacy_key_check_new)) },
        text = { Text(stringResource(R.string.privacy_key_check_new_confirm), style = MaterialTheme.typography.bodyMedium) },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(stringResource(R.string.privacy_key_check_new)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}
