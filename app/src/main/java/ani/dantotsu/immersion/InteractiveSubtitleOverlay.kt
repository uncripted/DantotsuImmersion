package ani.dantotsu.immersion

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Interactive clickable subtitle rendered directly over the video player.
 * Tapping a word consumes the touch (preventing player controls from toggling) and triggers
 * tokenized dictionary lookup; long-pressing looks up from the exact tapped character offset.
 */
@Composable
fun InteractiveSubtitleOverlay(
    subtitleText: String,
    controlsVisible: Boolean,
    onTapCharacter: (charIndex: Int) -> Unit,
    onLongPressCharacter: (charIndex: Int) -> Unit,
) {
    if (subtitleText.isBlank()) return
    var layoutResult by remember(subtitleText) { mutableStateOf<TextLayoutResult?>(null) }

    Box(
        modifier = Modifier
            .padding(
                start = 24.dp,
                end = 24.dp,
                bottom = if (controlsVisible) 88.dp else 22.dp,
            )
            .clip(RoundedCornerShape(10.dp))
            .background(Color.Black.copy(alpha = 0.62f))
            .pointerInput(subtitleText) {
                detectTapGestures(
                    onTap = { pos ->
                        val idx = layoutResult?.getOffsetForPosition(pos) ?: 0
                        onTapCharacter(idx.coerceIn(0, (subtitleText.length - 1).coerceAtLeast(0)))
                    },
                    onLongPress = { pos ->
                        val idx = layoutResult?.getOffsetForPosition(pos) ?: 0
                        onLongPressCharacter(idx.coerceIn(0, (subtitleText.length - 1).coerceAtLeast(0)))
                    },
                )
            }
            .padding(horizontal = 14.dp, vertical = 8.dp),
    ) {
        Text(
            text = subtitleText,
            color = Color.White,
            fontSize = 20.sp,
            lineHeight = 27.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
            style = TextStyle(
                shadow = Shadow(
                    color = Color.Black.copy(alpha = 0.9f),
                    offset = Offset(1.5f, 1.5f),
                    blurRadius = 3f,
                )
            ),
            onTextLayout = { layoutResult = it },
        )
    }
}
