package ani.dantotsu.immersion

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Interactive clickable subtitle rendered directly over the video player with optional
 * asbplayer-style word familiarity annotations and a live hands-free Auto-Mine pill.
 */
@Composable
fun InteractiveSubtitleOverlay(
    subtitleText: String,
    controlsVisible: Boolean,
    annotationsEnabled: Boolean = false,
    autoMineEnabled: Boolean = false,
    lastAutoMinedLabel: String? = null,
    onToggleAutoMine: (() -> Unit)? = null,
    onTapCharacter: (charIndex: Int) -> Unit,
    onLongPressCharacter: (charIndex: Int) -> Unit,
) {
    val showTogglePill = (onToggleAutoMine != null && controlsVisible) || !lastAutoMinedLabel.isNullOrBlank()
    if (subtitleText.isBlank() && !showTogglePill) return
    val context = LocalContext.current
    val store = remember(context) { AnkiKnownWordsStore.getInstance(context) }
    val dbRevision by store.revision.collectAsState()

    var layoutResult by remember(subtitleText) { mutableStateOf<TextLayoutResult?>(null) }
    var annotatedText by remember(subtitleText) { mutableStateOf(AnnotatedString(subtitleText)) }

    LaunchedEffect(subtitleText, annotationsEnabled, dbRevision) {
        if (!annotationsEnabled || subtitleText.isBlank()) {
            annotatedText = AnnotatedString(subtitleText)
            return@LaunchedEffect
        }
        annotatedText = withContext(Dispatchers.IO) {
            buildAnnotatedSubtitle(context, store, subtitleText)
        }
    }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.padding(
            start = 24.dp,
            end = 24.dp,
            bottom = if (controlsVisible) 88.dp else 22.dp,
        ),
    ) {
        if (showTogglePill) {
            val pillText = lastAutoMinedLabel ?: if (autoMineEnabled) "● Auto-mine ON" else "○ Auto-mine OFF"
            val pillBg = if (autoMineEnabled) Color(0xCC1B5E20) else Color(0xB3222222)
            val pillFg = if (autoMineEnabled) Color(0xFFE8F5E9) else Color(0xFFE0E0E0)
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .padding(bottom = 6.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(pillBg)
                    .let { mod -> if (onToggleAutoMine != null) mod.clickable { onToggleAutoMine() } else mod }
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text(
                    text = pillText,
                    color = pillFg,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }

        if (subtitleText.isNotBlank()) {
            Box(
                modifier = Modifier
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
                    text = annotatedText,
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
    }
}

private fun buildAnnotatedSubtitle(
    context: android.content.Context,
    store: AnkiKnownWordsStore,
    sentence: String,
): AnnotatedString {
    val tokens = JapaneseLookupEngine.tokenize(context, sentence)
    val contentWords = tokens.filter { it.isWord && isAnnotatableContentWord(it.text) }
    val famMap = store.resolveFamiliarityWithLemmas(contentWords.map { it.text })

    return buildAnnotatedString {
        append(sentence)
        for (token in contentWords) {
            val fam = famMap[token.text] ?: WordFamiliarity.UNKNOWN
            val style = when (fam) {
                WordFamiliarity.UNKNOWN -> SpanStyle(
                    color = Color(0xFFFFE082),
                    textDecoration = TextDecoration.Underline,
                )
                WordFamiliarity.LEARNING -> SpanStyle(
                    color = Color(0xFF81D4FA),
                    textDecoration = TextDecoration.Underline,
                )
                WordFamiliarity.MINED -> SpanStyle(
                    color = Color(0xFFA5D6A7),
                )
                WordFamiliarity.KNOWN -> null
            }
            if (style != null) {
                addStyle(style, token.start, token.end)
            }
        }
    }
}

internal fun isAnnotatableContentWord(
    word: String,
    includeKatakana: Boolean = true,
    includeHiragana: Boolean = true,
): Boolean {
    if (JapaneseLookupEngine.isNoiseOrFillerWord(word)) return false
    // Kanji words (any length) stay active regardless of kana-only filters.
    if (JapaneseLookupEngine.hasKanji(word)) return true
    if (JapaneseLookupEngine.isKatakanaOnly(word)) {
        return includeKatakana && word.length >= 2
    }
    if (JapaneseLookupEngine.isHiraganaOnly(word)) {
        return includeHiragana && word.length >= 3
    }
    // Non-kanji mixed-script tokens (e.g. mixed kana) respect both kana filters.
    if (word.length >= 3 && word.any { JapaneseLookupEngine.isHiragana(it) }) {
        return includeHiragana && (!word.any { JapaneseLookupEngine.isKatakana(it) } || includeKatakana)
    }
    return false
}
