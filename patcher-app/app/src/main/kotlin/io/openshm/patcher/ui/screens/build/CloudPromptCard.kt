package io.openshm.patcher.ui.screens.build

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.openshm.patcher.R
import io.openshm.patcher.ui.components.ContainerTextAction

/** The one-time notice text: a copy restored into a new install, or one an earlier version made without asking. */
internal fun cloudNoticeText(restored: Boolean): Int =
    if (restored) R.string.privacy_cloud_notice_restored else R.string.privacy_cloud_notice

/** What the Google account row on the done screen can do. */
data class CloudPromptActions(
    val onKeep: () -> Unit = {},
    val onDecline: () -> Unit = {},
    val onNoticeSeen: () -> Unit = {},
)

/**
 * The one-time Google account question (or the notice about an existing copy: made by an earlier version,
 * or the one the key was just restored from). It never
 * answers by itself: leaving the screen without a tap keeps the question for the next build.
 */
@Composable
internal fun CloudPromptCard(prompt: CloudPrompt, actions: CloudPromptActions, onManage: () -> Unit) {
    if (prompt == CloudPrompt.Hidden) return
    val colors = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(28.dp), color = colors.surfaceContainerHigh, contentColor = colors.onSurface) {
        Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 16.dp, bottom = 8.dp)) {
            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(Icons.Rounded.CloudUpload, contentDescription = null)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (prompt == CloudPrompt.Ask) {
                        Text(stringResource(R.string.privacy_cloud_ask_title), style = MaterialTheme.typography.titleSmall)
                        Text(stringResource(R.string.privacy_cloud_ask_body), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    } else {
                        Text(stringResource(cloudNoticeText(prompt == CloudPrompt.RestoredNotice)), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                if (prompt == CloudPrompt.Ask) {
                    ContainerTextAction(stringResource(R.string.privacy_cloud_ask_no), actions.onDecline, colors.primary)
                    ContainerTextAction(stringResource(R.string.privacy_cloud_ask_keep), actions.onKeep, colors.primary)
                } else {
                    ContainerTextAction(stringResource(R.string.privacy_cloud_manage), onManage, colors.primary)
                    ContainerTextAction(stringResource(R.string.privacy_cloud_notice_keep), actions.onNoticeSeen, colors.primary)
                }
            }
        }
    }
}
