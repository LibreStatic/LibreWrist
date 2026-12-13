package io.openshm.patcher.ui.screens.selftest

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.openshm.patcher.R
import io.openshm.patcher.ui.components.PatcherAlertDialog
import io.openshm.patcher.ui.theme.PatcherTheme

/**
 * Shows the self-test report before it goes to the share sheet, with "Hide package prefix" on by default.
 * Nothing leaves the app until the user picks an app in the system chooser.
 */
@Composable
fun ReportPreviewDialog(textFor: (hidePrefix: Boolean) -> String, onShare: (String) -> Unit, onDismiss: () -> Unit) {
    var hidePrefix by remember { mutableStateOf(true) }
    val text = remember(hidePrefix) { textFor(hidePrefix) }
    PatcherAlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.Share, contentDescription = null) },
        title = { Text(stringResource(R.string.privacy_report_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.privacy_report_hint), style = MaterialTheme.typography.bodyMedium)
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                        .toggleable(hidePrefix, role = Role.Switch) { hidePrefix = it }.padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.privacy_report_hide_prefix), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                    Switch(hidePrefix, onCheckedChange = null)
                }
                Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainerLowest) {
                    Text(
                        text,
                        style = PatcherTheme.text.mono,
                        modifier = Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState()).padding(8.dp),
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = { onShare(text) }) { Text(stringResource(R.string.action_share_report)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}
