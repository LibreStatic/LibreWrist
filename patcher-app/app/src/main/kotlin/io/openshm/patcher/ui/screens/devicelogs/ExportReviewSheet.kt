package io.openshm.patcher.ui.screens.devicelogs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.SaveAlt
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.openshm.patcher.R
import io.openshm.patcher.device.logs.LogExport
import io.openshm.patcher.ui.components.PrimaryAction

/**
 * What an export will contain, before anything is written: line counts, "Hide personal details" (on by
 * default), "Include health data" (only when the recording kept it), and a preview of the first and last
 * lines exactly as they will be saved. Saving goes through the system file picker; nothing is sent.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ExportReviewSheet(review: ExportReviewState, healthCaptured: Boolean, onEvent: (DeviceLogsEvent) -> Unit) {
    ModalBottomSheet(
        onDismissRequest = { onEvent(DeviceLogsEvent.CloseExport) },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(Modifier.padding(start = 24.dp, end = 24.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.privacy_export_title), style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() })
            val preview = review.preview
            if (preview != null) {
                val watch = preview.firstOrNull { it.title == "WATCH" }?.lineCount ?: 0L
                val phone = preview.firstOrNull { it.title == "PHONE" }?.lineCount ?: 0L
                Text(
                    stringResource(R.string.privacy_export_counts, watch.toInt(), phone.toInt()),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            SwitchRow(R.string.privacy_export_redact, R.string.privacy_export_redact_hint, review.redact) { onEvent(DeviceLogsEvent.SetRedact(it)) }
            if (healthCaptured) {
                SwitchRow(R.string.privacy_logs_include_health, R.string.privacy_logs_include_health_hint, review.includeHealth) {
                    onEvent(DeviceLogsEvent.SetExportHealth(it))
                }
            }
            Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainerLowest) {
                if (preview == null) {
                    Box(Modifier.fillMaxWidth().heightIn(min = 120.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                } else {
                    PreviewLines(preview)
                }
            }
            PrimaryAction(stringResource(R.string.privacy_export_save), { onEvent(DeviceLogsEvent.SaveExport) }, icon = Icons.Rounded.SaveAlt, enabled = preview != null)
        }
    }
}

@Composable
private fun SwitchRow(title: Int, hint: Int, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).toggleable(checked, role = Role.Switch, onValueChange = onChange).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(title), style = MaterialTheme.typography.bodyLarge)
            Text(stringResource(hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked, onCheckedChange = null)
    }
}

/** The preview: per section its first and last lines, with a marker for the lines in between. */
@Composable
private fun PreviewLines(preview: List<LogExport.SectionPreview>) {
    val style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp)
    val rows = buildList {
        for (section in preview) {
            add("===== ${section.title} (${section.label ?: "unknown"}) =====")
            if (section.lineCount == 0L) add(LogExport.NOT_CONNECTED)
            addAll(section.head)
            val hidden = section.lineCount - section.head.size - section.tail.size
            if (hidden > 0) add("… ($hidden)")
            addAll(section.tail)
        }
    }
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp), contentPadding = PaddingValues(8.dp)) {
        items(rows) { Text(it, style = style, color = MaterialTheme.colorScheme.onSurface) }
    }
}
