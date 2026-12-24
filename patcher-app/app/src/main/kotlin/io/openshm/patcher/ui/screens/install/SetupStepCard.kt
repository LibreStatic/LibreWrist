package io.openshm.patcher.ui.screens.install

import android.os.Build
import androidx.annotation.StringRes
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import io.openshm.patcher.R
import io.openshm.patcher.data.Automation
import io.openshm.patcher.device.DebugSetupState
import io.openshm.patcher.device.DebugStep
import io.openshm.patcher.device.SetupProbe
import io.openshm.patcher.device.guide.openAboutPhone
import io.openshm.patcher.ui.components.InstructionText
import io.openshm.patcher.ui.components.OutlinedAction
import io.openshm.patcher.ui.guide.BubbleTail
import io.openshm.patcher.ui.guide.GuideColors
import io.openshm.patcher.ui.guide.GuidePet
import io.openshm.patcher.ui.guide.PetMood
import io.openshm.patcher.ui.guide.TicBubble
import io.openshm.patcher.ui.theme.LocalReducedMotion

/** Fixed settings for previews and tests; null (the app) reads the phone's own. */
val LocalDebugSetupState = staticCompositionLocalOf<DebugSetupState?> { null }

/** The phone's debugging settings, read again each time the screen comes back (from Settings, say). */
@Composable
fun rememberDebugStep(phase: SelfAdbPhase?): DebugStep {
    val fixed = LocalDebugSetupState.current
    val context = LocalContext.current
    var read by remember { mutableStateOf(fixed ?: SetupProbe.read(context)) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { if (fixed == null) read = SetupProbe.read(context) }
    return SetupProbe.nextStep(fixed ?: read, phase)
}

/**
 * The guided Wireless debugging setup on the app's own screen: the step card (the one guide), then the
 * phone screen that goes with the step. [compact] leaves the illustration out. [blockedWayOut] ends the
 * blocked text with what the user can do instead on this screen. [showAlreadyPaired] adds the note that a
 * phone paired before connects by itself (before an attempt starts).
 */
@Composable
fun SetupGuide(
    step: DebugStep,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    @StringRes blockedWayOut: Int? = null,
    showAlreadyPaired: Boolean = false,
) {
    val context = LocalContext.current
    val showTic = Automation.state.collectAsState().value.guidePet
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SetupStepCard(step, showTic, onOpenAboutPhone = { openAboutPhone(context) }, blockedWayOut = blockedWayOut)
        if (!compact) SetupIllustration(step)
        if (showAlreadyPaired && step != DebugStep.Blocked) {
            InstructionText(
                stringResource(R.string.selfadb_guide_already),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** The Wireless debugging buttons only help once Developer options are visible and debugging is allowed. */
fun DebugStep.wirelessActionsUseful(): Boolean = this != DebugStep.Blocked && this != DebugStep.UnlockDeveloperOptions

/**
 * What to do next, with how far along the setup is. With [showTic], Tic says it in a speech bubble;
 * otherwise it is plain text. The unlock step carries the button to About phone; [blockedWayOut] is appended
 * to the blocked text.
 */
@Composable
fun SetupStepCard(
    step: DebugStep,
    showTic: Boolean,
    onOpenAboutPhone: () -> Unit,
    modifier: Modifier = Modifier,
    @StringRes blockedWayOut: Int? = null,
) {
    val colors = MaterialTheme.colorScheme
    val wayOut = blockedWayOut?.takeIf { step == DebugStep.Blocked }?.let { " " + stringResource(it) }.orEmpty()
    val text = stringResource(SetupProbe.cardText(step)) + wayOut
    Surface(modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp), color = colors.surfaceContainerHigh) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.setup_step_heading),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
                if (step != DebugStep.Blocked) ProgressDots(step.position, DebugStep.COUNT)
            }
            if (showTic) {
                val petDescription = stringResource(R.string.guide_ui_pet_description)
                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    GuidePet(
                        step.mood(),
                        Modifier.size(width = 56.dp, height = 73.dp).semantics { contentDescription = petDescription },
                    )
                    TicBubble(
                        text,
                        BubbleTail.SideLeft,
                        GuideColors(dark = colors.surface.luminance() < 0.5f),
                        Modifier.weight(1f),
                    )
                }
            } else {
                InstructionText(text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.fillMaxWidth())
            }
            val offerUnlock = SetupProbe.offerUnlock(step, Build.VERSION.SDK_INT)
            if (offerUnlock) {
                InstructionText(stringResource(R.string.setup_step_unlock_hint), style = MaterialTheme.typography.bodySmall)
            }
            if (step == DebugStep.UnlockDeveloperOptions || offerUnlock) {
                OutlinedAction(stringResource(R.string.setup_step_unlock_action), onOpenAboutPhone, Icons.Outlined.Info)
            }
        }
    }
}

private fun DebugStep.mood(): PetMood = when (this) {
    DebugStep.Blocked -> PetMood.Sad
    DebugStep.Connected -> PetMood.Happy
    DebugStep.UnlockDeveloperOptions, DebugStep.OpenPairingDialog -> PetMood.Point
    else -> PetMood.Talk
}

/** [count] dots, the first [position] filled and the current one stretched. Read out as "Step x of y". */
@Composable
private fun ProgressDots(position: Int, count: Int) {
    val colors = MaterialTheme.colorScheme
    val description = stringResource(R.string.setup_progress_cd, position, count)
    val still = LocalReducedMotion.current
    Row(
        Modifier.clearAndSetSemantics { contentDescription = description },
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(count) { index ->
            val current = index + 1 == position
            val target = if (current) 22.dp else 8.dp
            val width by animateDpAsState(target, label = "dot")
            Box(
                Modifier.height(8.dp).width(if (still) target else width).clip(CircleShape)
                    .background(if (index < position) colors.primary else colors.outlineVariant),
            )
        }
    }
}
