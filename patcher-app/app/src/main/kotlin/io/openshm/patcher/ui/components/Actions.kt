package io.openshm.patcher.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.draw.clip
import io.openshm.patcher.data.Automation
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import io.openshm.patcher.R
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp

/** Which accent a screen's main action uses: phone steps are primary, watch steps tertiary. */
enum class Accent { Primary, Tertiary, Error }

@Composable
private fun Accent.container(): Color =
    when (this) {
        Accent.Primary -> MaterialTheme.colorScheme.primary
        Accent.Tertiary -> MaterialTheme.colorScheme.tertiary
        Accent.Error -> MaterialTheme.colorScheme.error
    }

@Composable
private fun Accent.content(): Color =
    when (this) {
        Accent.Primary -> MaterialTheme.colorScheme.onPrimary
        Accent.Tertiary -> MaterialTheme.colorScheme.onTertiary
        Accent.Error -> MaterialTheme.colorScheme.onError
    }

/** 48 dp icon-only button. [description] is the TalkBack label (matches the canvas aria-label). */
@Composable
fun IconAction(
    icon: ImageVector,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    enabled: Boolean = true,
) {
    IconButton(
        onClick = onClick,
        modifier = modifier.size(48.dp),
        enabled = enabled,
        colors = IconButtonDefaults.iconButtonColors(contentColor = tint),
    ) {
        Icon(icon, contentDescription = description)
    }
}

/**
 * Full-width 56 dp pill button used as the main action of a screen (canvas "Get started", "Build").
 * With [auto] it also continues by itself: in unattended mode a bar fills the pill over
 * the advance time set in Settings and then [onClick] runs once, unless the user touches the screen meanwhile.
 */
@Composable
fun PrimaryAction(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    accent: Accent = Accent.Primary,
    auto: Boolean = false,
) {
    val automation by Automation.state.collectAsState()
    val progress = rememberAutoAdvance(auto && enabled && automation.unattended, onClick)
    PrimaryActionPill(text, onClick, progress, modifier, icon, enabled, accent)
}

/** Pure rendering of [PrimaryAction] for a given countdown [progress] (null: no bar). */
@Composable
internal fun PrimaryActionPill(
    text: String,
    onClick: () -> Unit,
    progress: Float?,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    accent: Accent = Accent.Primary,
) {
    val shape = RoundedCornerShape(28.dp)
    val description = stringResource(R.string.auto_advance_state)
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(shape)
            .autoFill(progress, autoFillColor(accent.content()))
            .semantics { if (progress != null) stateDescription = description },
        shape = shape,
        colors = ButtonDefaults.buttonColors(
            containerColor = accent.container(),
            contentColor = accent.content(),
            // Opaque: the Material defaults are translucent and let the backdrop motifs show through.
            disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(24.dp))
            androidx.compose.foundation.layout.Spacer(Modifier.width(8.dp))
        }
        Text(text, style = MaterialTheme.typography.labelLargeEmphasized)
    }
}

/** Quiet 48 dp text action under the main one ("What will change on my devices?", "Skip for now"). */
@Composable
fun QuietAction(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    accent: Accent = Accent.Primary,
) {
    TextButton(
        onClick = onClick,
        modifier = modifier.fillMaxWidth().heightIn(min = 48.dp),
        shape = RoundedCornerShape(24.dp),
        colors = ButtonDefaults.textButtonColors(contentColor = accent.container()),
    ) {
        Text(text, style = MaterialTheme.typography.labelLarge)
    }
}

/** Small, low-emphasis centered link for a side screen reached from the bottom of a step ("View device logs"). */
@Composable
fun SubtleLink(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
) {
    TextButton(
        onClick = onClick,
        modifier = modifier.fillMaxWidth().heightIn(min = 48.dp),
        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant),
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp))
            androidx.compose.foundation.layout.Spacer(Modifier.width(6.dp))
        }
        Text(text, style = MaterialTheme.typography.labelMedium)
    }
}

/**
 * Text action on a tinted container (primary, secondary or tertiary container): [onColor] is that
 * container's on-colour, so the label keeps its contrast where the default primary would not.
 */
@Composable
fun ContainerTextAction(
    text: String,
    onClick: () -> Unit,
    onColor: Color,
    modifier: Modifier = Modifier,
) {
    TextButton(
        onClick = onClick,
        modifier = modifier,
        colors = ButtonDefaults.textButtonColors(contentColor = onColor),
    ) {
        Text(text, style = MaterialTheme.typography.labelLarge)
    }
}

/** Outlined 48 dp action ("Show log"). */
@Composable
fun OutlinedAction(
    text: String,
    onClick: () -> Unit,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    /** Tints the label, icon and border (the error colour for a destructive action); unspecified keeps the defaults. */
    tint: Color = Color.Unspecified,
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.fillMaxWidth().heightIn(min = 48.dp),
        shape = RoundedCornerShape(24.dp),
        // Disabled colours follow the surrounding content colour, so a disabled action stays legible on tinted cards too.
        colors = ButtonDefaults.outlinedButtonColors(
            contentColor = if (tint == Color.Unspecified) MaterialTheme.colorScheme.primary else tint,
            disabledContentColor = LocalContentColor.current.copy(alpha = 0.38f),
        ),
        border = BorderStroke(
            1.dp,
            when {
                !enabled -> LocalContentColor.current.copy(alpha = 0.12f)
                tint == Color.Unspecified -> MaterialTheme.colorScheme.outline
                else -> tint
            },
        ),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
        androidx.compose.foundation.layout.Spacer(Modifier.width(8.dp))
        Text(text, style = MaterialTheme.typography.labelLarge)
    }
}

/**
 * Split button with the canvas' asymmetric corners (24 dp outside, 6 dp at the split, 2 dp gap):
 * the leading part runs the main action, the trailing chevron expands "more ways".
 */
@Composable
fun SplitAction(
    text: String,
    icon: ImageVector,
    onClick: () -> Unit,
    moreDescription: String,
    expanded: Boolean,
    onToggleMore: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = ButtonDefaults.buttonColors()
    val stateText = stringResource(if (expanded) R.string.state_expanded else R.string.state_collapsed)
    Row(modifier = modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        Button(
            onClick = onClick,
            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
            shape = RoundedCornerShape(topStart = 24.dp, bottomStart = 24.dp, topEnd = 6.dp, bottomEnd = 6.dp),
            colors = colors,
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
            androidx.compose.foundation.layout.Spacer(Modifier.width(8.dp))
            Text(text, style = MaterialTheme.typography.labelLarge)
        }
        Button(
            onClick = onToggleMore,
            modifier = Modifier
                .width(52.dp)
                .heightIn(min = 48.dp)
                .semantics {
                    contentDescription = moreDescription
                    stateDescription = stateText
                },
            shape = RoundedCornerShape(topStart = 6.dp, bottomStart = 6.dp, topEnd = 24.dp, bottomEnd = 24.dp),
            colors = colors,
            contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
        ) {
            Icon(
                Icons.Rounded.KeyboardArrowDown,
                contentDescription = null,
                modifier = Modifier.rotate(if (expanded) 180f else 0f),
            )
        }
    }
}

/**
 * Two or more actions in one row when their labels fit on one line there, else stacked full width in
 * the given order (the first, the main action, on top). In a row the columns are equal when every
 * label fits in an equal share, otherwise each gets its label's width plus an equal part of the rest.
 * The order is reversed in a row so the main action sits at the end, where Material dialogs put the
 * confirming one.
 */
@Composable
fun ActionRow(
    modifier: Modifier = Modifier,
    spacing: androidx.compose.ui.unit.Dp = 8.dp,
    content: @Composable () -> Unit,
) {
    androidx.compose.ui.layout.Layout(content = content, modifier = modifier.fillMaxWidth()) { measurables, constraints ->
        val gap = spacing.roundToPx()
        val width = constraints.maxWidth
        val n = measurables.size
        val free = width - gap * (n - 1).coerceAtLeast(0)
        val natural = if (constraints.hasBoundedWidth) measurables.map { it.maxIntrinsicWidth(constraints.maxHeight) } else emptyList()
        val widths: List<Int>? = when {
            n < 2 || natural.isEmpty() -> null
            natural.all { it <= free / n } -> List(n) { free / n }
            natural.sum() <= free -> {
                val extra = (free - natural.sum()) / n
                natural.map { it + extra }
            }
            else -> null
        }
        if (widths != null) {
            val height = measurables.indices.maxOf { measurables[it].minIntrinsicHeight(widths[it]) }
            val placeables = measurables.mapIndexed { i, m ->
                m.measure(androidx.compose.ui.unit.Constraints.fixed(widths[i], height).let {
                    androidx.compose.ui.unit.Constraints(minWidth = it.minWidth, maxWidth = it.maxWidth, minHeight = height)
                })
            }
            val rowHeight = placeables.maxOf { it.height }
            layout(width, rowHeight) {
                var x = 0
                placeables.reversed().forEach { p ->
                    p.placeRelative(x, (rowHeight - p.height) / 2)
                    x += p.width + gap
                }
            }
        } else {
            val placeables = measurables.map { it.measure(constraints.copy(minWidth = width, minHeight = 0)) }
            val total = placeables.sumOf { it.height } + gap * (placeables.size - 1).coerceAtLeast(0)
            layout(width, total) {
                var y = 0
                placeables.forEach { p ->
                    p.placeRelative(0, y)
                    y += p.height + gap
                }
            }
        }
    }
}
