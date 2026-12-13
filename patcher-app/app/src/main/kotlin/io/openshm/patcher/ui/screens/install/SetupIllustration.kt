package io.openshm.patcher.ui.screens.install

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.openshm.patcher.R
import io.openshm.patcher.device.DebugStep
import io.openshm.patcher.ui.components.Item
import io.openshm.patcher.ui.components.ScreenList
import io.openshm.patcher.ui.components.TouchPoint
import io.openshm.patcher.ui.components.WatchScreen
import io.openshm.patcher.ui.components.WatchText
import io.openshm.patcher.ui.components.watchSlide
import io.openshm.patcher.ui.theme.LocalReducedMotion

/**
 * The phone screen that goes with [step], drawn on an illustrated phone (same look as the watch guide):
 * Developer options with Wireless debugging, the Wireless debugging page with "Pair device with pairing
 * code", or this app's notification with its "Enter code" action. Nothing for the other steps: the step
 * card says it all. It carries no numbering of its own; the step card is the one guide.
 */
@Composable
fun SetupIllustration(step: DebugStep, modifier: Modifier = Modifier) {
    val frame = when (step) {
        DebugStep.TurnOnWirelessDebugging -> 0
        DebugStep.OpenPairingDialog -> 1
        DebugStep.TypeCode -> 2
        else -> return
    }
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { FakePhone(frame, LocalReducedMotion.current) }
}

/** A phone: bezel, dark screen, and the frame of the current step sliding in. */
@Composable
private fun FakePhone(sub: Int, reducedMotion: Boolean) {
    Box(
        // Illustration only: the step card says the same for screen readers.
        Modifier.clearAndSetSemantics { }.size(width = 156.dp, height = 224.dp).clip(RoundedCornerShape(26.dp))
            .background(Color(0xFF2B2C31)).border(3.dp, Color(0xFF55565E), RoundedCornerShape(26.dp)).padding(6.dp),
    ) {
        Box(
            Modifier.fillMaxWidth().size(width = 144.dp, height = 212.dp).clip(RoundedCornerShape(20.dp)).background(WatchScreen.background),
            contentAlignment = Alignment.Center,
        ) {
            AnimatedContent(
                targetState = sub,
                transitionSpec = { watchSlide(reducedMotion, forward = targetState > initialState) },
                label = "selfAdbGuideFrame",
            ) { shown ->
                Box(Modifier.size(width = 144.dp, height = 212.dp), contentAlignment = Alignment.Center) {
                    when (shown) {
                        0 -> ScreenList(
                            R.string.watch_ui_developer,
                            listOf(
                                Item(R.string.watch_ui_adb, toggle = false),
                                Item(R.string.watch_ui_wireless, toggle = false, tap = true),
                            ),
                            reducedMotion,
                        )
                        1 -> ScreenList(
                            R.string.watch_ui_wireless,
                            listOf(
                                Item(R.string.selfadb_guide_ui_pair_code, tap = true),
                                Item(R.string.selfadb_guide_ui_paired),
                            ),
                            reducedMotion,
                        )
                        else -> NotificationFrame(reducedMotion)
                    }
                }
            }
        }
    }
}

/** The heads-up notification of this app with its "Enter code" action, over the pairing dialog. */
@Composable
private fun NotificationFrame(reducedMotion: Boolean) {
    Column(Modifier.width(128.dp), verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(WatchScreen.tile).padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            WatchText(stringResource(R.string.app_name), WatchScreen.accent, 8.sp, FontWeight.SemiBold)
            WatchText(stringResource(R.string.selfadb_enter_code_title), WatchScreen.text, 9.sp, FontWeight.SemiBold)
            Box(contentAlignment = Alignment.CenterEnd) {
                Row(
                    Modifier.clip(CircleShape).background(WatchScreen.accent.copy(alpha = 0.22f)).padding(horizontal = 10.dp, vertical = 3.dp),
                ) { WatchText(stringResource(R.string.selfadb_reply_action), WatchScreen.accent, 9.sp, FontWeight.SemiBold) }
                TouchPoint(reducedMotion, Modifier.padding(end = 2.dp))
            }
        }
    }
}
