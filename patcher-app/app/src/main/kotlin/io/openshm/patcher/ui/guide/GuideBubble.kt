package io.openshm.patcher.ui.guide

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.openshm.patcher.ui.components.parseInstructionInline

/** Which side of the bubble its tail points out of, toward Tic. [Keyboard] is only used by the guide build's overlay. */
internal enum class BubbleTail { BottomRight, BottomLeft, TopRight, TopLeft, SideRight, SideLeft, Keyboard }

/** Bubble colors of the design, for the light and dark scheme; the last three only colour the guide build's overlay. */
internal class GuideColors(dark: Boolean) {
    val bubble = if (dark) Color(0xFF262838) else Color.White
    val bubbleText = if (dark) Color(0xFFECEBF5) else Color(0xFF1A1B23)
    val emphasis = if (dark) Color(0xFFB9C3FF) else Color(0xFF2F46C9)
    val ripple = if (dark) Color(0xFFE0E2E8) else Color(0xFF181C20)
    val controlling = if (dark) Color(0xFFF2B8B5) else Color(0xFFB3261E)
    val onControlling = if (dark) Color(0xFF601410) else Color.White
}

/**
 * The speech bubble: 2.5 dp bezel border, rounded 20, with a tail toward Tic. [text] may set words in
 * `**bold**`; they are drawn in the emphasis color. The tail is drawn over the body so the join is seamless.
 */
@Composable
internal fun TicBubble(
    text: String,
    tail: BubbleTail,
    colors: GuideColors,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(20.dp)
    val styled = remember(text, colors.emphasis) {
        parseInstructionInline(text, SpanStyle(fontWeight = FontWeight.SemiBold, color = colors.emphasis))
    }
    Box(
        modifier.drawWithContent {
            drawContent()
            drawTail(tail, colors.bubble)
        },
    ) {
        Column(
            Modifier
                .shadow(4.dp, shape, clip = false)
                .background(colors.bubble, shape)
                .border(2.5.dp, PetBezel, shape)
                .padding(start = 14.dp, end = 14.dp, top = 11.dp, bottom = 12.dp),
        ) {
            Text(styled, style = TextStyle(fontSize = 15.sp, lineHeight = 20.sp, color = colors.bubbleText))
        }
    }
}

/** A 16 dp square turned 45 degrees (or more), with the border on two of its sides only. */
internal fun DrawScope.drawTail(tail: BubbleTail, fill: Color) {
    val d = density
    val b = 2.5f * d
    val q = 16f * d
    val w = size.width
    val h = size.height
    val (x, y, deg) = when (tail) {
        BubbleTail.BottomRight -> Triple(w - b - 34 * d - q, h - b + 9.5f * d - q, 45f)
        BubbleTail.BottomLeft -> Triple(b + 34 * d, h - b + 9.5f * d - q, 45f)
        BubbleTail.TopRight -> Triple(w - b - 34 * d - q, b - 9.5f * d, -135f)
        BubbleTail.TopLeft -> Triple(b + 34 * d, b - 9.5f * d, -135f)
        BubbleTail.SideRight -> Triple(w - b + 10 * d - q, b + 30 * d, -45f)
        BubbleTail.SideLeft -> Triple(b - 10 * d, b + 30 * d, 135f)
        BubbleTail.Keyboard -> Triple(w - b + 10 * d - q, h - b - 34 * d - q, -45f)
    }
    rotate(deg, Offset(x + q / 2, y + q / 2)) {
        drawRect(fill, Offset(x, y), Size(q, q))
        drawRect(PetBezel, Offset(x + q - b, y), Size(b, q))
        drawRect(PetBezel, Offset(x, y + q - b), Size(q, b))
    }
}
