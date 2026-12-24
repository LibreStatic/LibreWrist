package io.openshm.patcher.ui.screens.greentest

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PriorityHigh
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.openshm.patcher.R
import io.openshm.patcher.device.GreenLightMode
import io.openshm.patcher.device.GreenLightPhase
import io.openshm.patcher.device.GreenLightResult
import io.openshm.patcher.device.GreenLightSource
import io.openshm.patcher.device.GreenLightTest
import io.openshm.patcher.ui.components.TopActions
import io.openshm.patcher.ui.theme.PatcherTheme

/** The standalone green light test: progress while it runs, then what it found. */
@Composable
fun GreenTestScreen(
    state: GreenTestUiState,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onDone: () -> Unit,
    onRebuild: () -> Unit,
    modifier: Modifier = Modifier,
    /** Starts one of the extra tests (100 Hz alone, or both paths at once). */
    onRunMode: (GreenLightMode) -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    // The watch only measures while the phone is awake, and the test stops when the app leaves the screen.
    val view = LocalView.current
    DisposableEffect(view, state.running) {
        view.keepScreenOn = state.running
        onDispose { view.keepScreenOn = false }
    }
    BackHandler(enabled = state.running, onBack = onCancel)
    Box(modifier.fillMaxSize().background(colors.surface).windowInsetsPadding(WindowInsets.safeDrawing)) {
        Column(Modifier.fillMaxSize()) {
            TopActions(onBack = if (state.running) onCancel else onDone)
            Column(
                Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                val outcome = state.outcome
                if (outcome == null) {
                    RunningContent(state.mode, state.phase, onCancel)
                } else {
                    FinishedContent(outcome, onRetry, onDone, onRebuild, onRunMode)
                }
            }
        }
    }
}

@Composable
private fun RunningContent(mode: GreenLightMode, phase: GreenLightPhase, onCancel: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    WatchBackIllustration()
    Text(
        stringResource(R.string.green_run_headline),
        style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
        textAlign = TextAlign.Center,
        modifier = Modifier.semantics { heading() },
    )
    modeLabel(mode)?.let {
        Text(it, style = MaterialTheme.typography.titleMedium, color = colors.primary, textAlign = TextAlign.Center)
    }
    val current = when (phase) {
        GreenLightPhase.Preparing -> 0
        GreenLightPhase.StartingSensor -> 1
        is GreenLightPhase.Measuring -> 2
        GreenLightPhase.Analyzing -> 3
    }
    val seconds = when {
        current > 2 -> (GreenLightTest.RUN_MS / 1000).toInt()
        phase is GreenLightPhase.Measuring -> (phase.elapsedMs / 1000).toInt().coerceIn(0, (phase.totalMs / 1000).toInt())
        else -> 0
    }
    val total = ((if (phase is GreenLightPhase.Measuring) phase.totalMs else GreenLightTest.RUN_MS) / 1000).toInt()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        StepRow(stringResource(R.string.green_step_prepare), stepState(0, current))
        StepRow(stringResource(R.string.green_step_start), stepState(1, current))
        StepRow(stringResource(R.string.green_step_measure, seconds, total), stepState(2, current)) {
            if (phase is GreenLightPhase.Measuring) {
                // Updates arrive every few seconds: a linear tween of that length reads as continuous.
                val progress by animateFloatAsState(
                    (phase.elapsedMs.toFloat() / phase.totalMs).coerceIn(0f, 1f),
                    tween(durationMillis = 3_000, easing = LinearEasing),
                    label = "greenTestProgress",
                )
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
            }
        }
        StepRow(stringResource(R.string.green_step_analyze), stepState(3, current))
    }
    Surface(shape = RoundedCornerShape(16.dp), color = colors.surfaceContainerHigh, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Info, contentDescription = null, tint = colors.onSurfaceVariant)
            Text(stringResource(R.string.green_run_note), style = MaterialTheme.typography.bodyMedium)
        }
    }
    OutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.action_cancel)) }
}

private enum class StepState { Done, Current, Pending }

private fun stepState(index: Int, current: Int) = when {
    index < current -> StepState.Done
    index == current -> StepState.Current
    else -> StepState.Pending
}

@Composable
private fun StepRow(text: String, state: StepState, extra: @Composable () -> Unit = {}) {
    val colors = MaterialTheme.colorScheme
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
        Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
            when (state) {
                StepState.Done -> Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = PatcherTheme.status.success)
                StepState.Current -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.5.dp)
                StepState.Pending -> Icon(Icons.Rounded.RadioButtonUnchecked, contentDescription = null, tint = colors.outline)
            }
        }
        Column(Modifier.weight(1f)) {
            Text(
                text,
                style = MaterialTheme.typography.bodyLarge,
                color = if (state == StepState.Pending) colors.onSurfaceVariant else colors.onSurface,
            )
            if (state == StepState.Current) extra()
        }
    }
}

/** The back of a watch with its sensor lit: a dark disc, a green glow and four green diodes around one centre. */
@Composable
private fun WatchBackIllustration(modifier: Modifier = Modifier) {
    val green = Color(0xFF3DDC84)
    Canvas(modifier.size(168.dp)) {
        val centre = Offset(size.width / 2, size.height / 2)
        val radius = size.minDimension / 2
        drawCircle(Brush.radialGradient(listOf(green.copy(alpha = 0.45f), Color.Transparent), centre, radius), radius, centre)
        drawCircle(Color(0xFF26282B), radius * 0.6f, centre)
        drawCircle(Color(0xFF3A3D41), radius * 0.6f, centre, style = androidx.compose.ui.graphics.drawscope.Stroke(radius * 0.04f))
        drawCircle(Brush.radialGradient(listOf(green.copy(alpha = 0.55f), Color.Transparent), centre, radius * 0.38f), radius * 0.38f, centre)
        val diode = radius * 0.07f
        val reach = radius * 0.2f
        for (offset in listOf(Offset(reach, 0f), Offset(-reach, 0f), Offset(0f, reach), Offset(0f, -reach))) {
            drawCircle(green, diode, centre + offset)
        }
    }
}

/** [severity] orders the tones of several results: the worst one colours the card. */
private enum class Tone(val severity: Int) { Success(0), Neutral(1), Warning(2), Error(3) }

/** What one green path found, under its label. */
private data class PathRow(val label: String, val report: Report)

@Composable
private fun sourceLabel(source: GreenLightSource): String = when (source) {
    GreenLightSource.Continuous -> stringResource(R.string.green_label_continuous)
    GreenLightSource.OnDemand -> stringResource(R.string.green_label_on_demand)
}

/** The label of an extra test, or null for the plain one. */
@Composable
private fun modeLabel(mode: GreenLightMode): String? = when (mode) {
    GreenLightMode.Continuous -> null
    GreenLightMode.OnDemand -> stringResource(R.string.green_label_on_demand)
    GreenLightMode.Both -> stringResource(R.string.green_label_both)
}

@Composable
private fun FinishedContent(
    outcome: GreenTestOutcome,
    onRetry: () -> Unit,
    onDone: () -> Unit,
    onRebuild: () -> Unit,
    onRunMode: (GreenLightMode) -> Unit,
) {
    val finished = (outcome as? GreenTestOutcome.Finished)?.report
    // Paths that found different things get a row each; a result they share (or a single path) gets the whole card.
    val rows = if (finished != null && finished.shared == null) {
        finished.results.map { (source, result) -> PathRow(sourceLabel(source), reportFor(result)) }
    } else {
        emptyList()
    }
    val label = finished?.takeIf { it.shared != null }?.let { modeLabel(it.mode) }
    val report = if (rows.isEmpty()) {
        report(outcome)
    } else {
        Report(
            rows.maxBy { it.report.tone.severity }.report.tone,
            stringResource(R.string.green_result_compare_title),
            null,
            rebuild = rows.any { it.report.rebuild },
        )
    }
    val status = PatcherTheme.status
    val colors = MaterialTheme.colorScheme
    val (container, onContainer, icon) = when (report.tone) {
        Tone.Success -> Triple(status.successContainer, status.onSuccessContainer, Icons.Rounded.Check)
        Tone.Warning -> Triple(status.warningContainer, status.onWarningContainer, Icons.Rounded.PriorityHigh)
        Tone.Error -> Triple(colors.errorContainer, colors.onErrorContainer, Icons.Rounded.Close)
        Tone.Neutral -> Triple(colors.surfaceContainerHigh, colors.onSurface, Icons.Rounded.Info)
    }
    Surface(shape = RoundedCornerShape(28.dp), color = container, contentColor = onContainer, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(
                Modifier.size(72.dp).clip(CircleShape).background(onContainer.copy(alpha = 0.12f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(40.dp))
            }
            label?.let { Text(it, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center) }
            Text(
                report.title,
                style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { heading() },
            )
            report.detail?.let { Text(it, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center) }
            for (row in rows) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = onContainer.copy(alpha = 0.08f),
                    contentColor = onContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(row.label, style = MaterialTheme.typography.labelLarge)
                        Text(row.report.title, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold))
                        row.report.detail?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                    }
                }
            }
            if (report.rebuild) {
                Button(onClick = onRebuild, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.dev_update_confirm)) }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = onRetry, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.action_retry)) }
                if (report.rebuild) {
                    OutlinedButton(onClick = onDone, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.action_done)) }
                } else {
                    Button(onClick = onDone, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.action_done)) }
                }
            }
        }
    }
    if (finished != null) MoreTests(onRunMode)
}

/** The extra tests for #42: the 100 Hz path alone, and both paths at once as during a blood pressure measurement. */
@Composable
private fun MoreTests(onRunMode: (GreenLightMode) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            stringResource(R.string.green_more_title),
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
            modifier = Modifier.semantics { heading() },
        )
        Text(stringResource(R.string.green_more_note), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        OutlinedButton(onClick = { onRunMode(GreenLightMode.OnDemand) }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.green_more_on_demand))
        }
        OutlinedButton(onClick = { onRunMode(GreenLightMode.Both) }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.green_more_both))
        }
    }
}

private data class Report(val tone: Tone, val title: String, val detail: String?, val rebuild: Boolean = false)

@Composable
private fun report(outcome: GreenTestOutcome): Report = when (outcome) {
    // Only the phone stops: a probe the watch already started runs to its end, so say so.
    GreenTestOutcome.LeftApp -> Report(
        Tone.Neutral,
        stringResource(R.string.green_result_cancelled_title),
        stringResource(R.string.green_cancelled_left) + "\n\n" + stringResource(R.string.green_cancelled_watch_note),
    )
    GreenTestOutcome.Cancelled -> Report(
        Tone.Neutral,
        stringResource(R.string.green_result_cancelled_title),
        stringResource(R.string.green_cancelled_user) + "\n\n" + stringResource(R.string.green_cancelled_watch_note),
    )
    // Several differing paths are drawn row by row by FinishedContent; here every path shares one result.
    is GreenTestOutcome.Finished -> reportFor(outcome.report.shared ?: GreenLightResult.Unavailable)
}

@Composable
private fun reportFor(result: GreenLightResult): Report = when (result) {
    is GreenLightResult.Works -> Report(
        Tone.Success,
        stringResource(R.string.green_result_works_title),
        stringResource(R.string.green_result_works_detail, result.valid, result.readings),
    )
    is GreenLightResult.NoSignal -> Report(
        Tone.Warning,
        stringResource(R.string.green_result_no_signal_title),
        stringResource(R.string.green_result_no_signal_detail),
    )
    is GreenLightResult.Flat -> Report(
        Tone.Warning,
        stringResource(R.string.green_result_no_signal_title),
        stringResource(R.string.green_result_flat_detail),
    )
    GreenLightResult.NoReadings -> Report(Tone.Warning, stringResource(R.string.settings_green_test_no_readings), null)
    GreenLightResult.DevModeOff -> Report(
        Tone.Warning,
        stringResource(R.string.green_result_dev_mode_title),
        stringResource(R.string.settings_green_test_dev_mode),
    )
    GreenLightResult.Busy -> Report(
        Tone.Warning,
        stringResource(R.string.green_result_busy_title),
        stringResource(R.string.settings_green_test_busy),
    )
    is GreenLightResult.Failed -> Report(
        Tone.Error,
        stringResource(R.string.green_result_failed_title),
        stringResource(R.string.settings_green_test_failed_reason, result.reason),
    )
    GreenLightResult.NoResponse -> Report(
        Tone.Warning,
        stringResource(R.string.green_result_no_response_title),
        stringResource(R.string.green_result_no_response_detail),
        rebuild = true,
    )
    GreenLightResult.NotPaired -> Report(
        Tone.Error,
        stringResource(R.string.dev_watch_not_paired_title),
        stringResource(R.string.dev_watch_not_paired_detail),
    )
    GreenLightResult.Unavailable -> Report(
        Tone.Error,
        stringResource(R.string.green_result_unavailable_title),
        stringResource(R.string.settings_green_test_unavailable),
    )
    GreenLightResult.NeedsRebuild -> Report(
        Tone.Warning,
        stringResource(R.string.green_result_needs_rebuild_title),
        stringResource(R.string.green_result_needs_rebuild_detail),
        rebuild = true,
    )
}
