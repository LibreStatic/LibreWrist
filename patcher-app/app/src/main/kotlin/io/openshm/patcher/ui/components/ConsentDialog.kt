package io.openshm.patcher.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.openshm.patcher.R

/** One block of a [ConsentDialog]: a small icon, a short bold heading and one or two plain lines. */
data class ConsentSection(val icon: ImageVector, val heading: String, val body: String)

/**
 * A permission pop-up for sensitive choices: title, one lead sentence and a scrollable list of short
 * sections in plain language, then Cancel and a confirm button. The body scrolls so it fits small
 * screens and folded displays.
 */
@Composable
fun ConsentDialog(
    title: String,
    lead: String,
    sections: List<ConsentSection>,
    confirmText: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    icon: ImageVector? = null,
) {
    PatcherAlertDialog(
        onDismissRequest = onDismiss,
        icon = icon?.let { { Icon(it, contentDescription = null) } },
        title = { Text(title) },
        text = { ConsentBody(lead, sections) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(confirmText) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

/** The scrollable lead and sections of a [ConsentDialog]. */
@Composable
fun ConsentBody(lead: String, sections: List<ConsentSection>, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Column(modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(lead, style = MaterialTheme.typography.bodyMedium)
        for (section in sections) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(
                    section.icon,
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.padding(top = 2.dp).size(20.dp),
                )
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(section.heading, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold))
                    Text(section.body, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                }
            }
        }
    }
}
