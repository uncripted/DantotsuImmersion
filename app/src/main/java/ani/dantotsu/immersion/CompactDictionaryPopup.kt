package ani.dantotsu.immersion

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ani.dantotsu.ui.theme.PoppinsFamily
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Shared Jidoujisho-styled dictionary entry card used by BOTH the Yomitan-style Compact Popup
 * and the Full Dictionary Bottom Sheet.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun JidoujishoMatchCard(
    match: LookupMatch,
    familiarity: WordFamiliarity,
    isMining: Boolean,
    compact: Boolean = false,
    onCycleFamiliarity: () -> Unit,
    onMine: () -> Unit,
) {
    val senses = remember(match) { JidoujishoFormatter.parseSenses(match) }
    val headerTags = remember(match) { JidoujishoFormatter.parseMatchTags(match) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(horizontal = if (compact) 10.dp else 12.dp, vertical = if (compact) 8.dp else 12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.Bottom,
                ) {
                    Text(
                        text = match.term,
                        fontSize = if (compact) 17.sp else 19.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (match.reading.isNotBlank() && match.reading != match.term) {
                        Text(
                            text = match.reading,
                            fontSize = if (compact) 12.sp else 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }

                // Jidoujisho-style badge strip: Familiarity + Frequency + POS/Priority tags + Dict name
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.padding(top = 4.dp),
                ) {
                    val (famBg, famFg, famLabel) = when (familiarity) {
                        WordFamiliarity.UNKNOWN -> Triple(Color(0x33FFB300), Color(0xFFFFB300), "Unknown")
                        WordFamiliarity.LEARNING -> Triple(Color(0x3329B6F6), Color(0xFF29B6F6), "Learning")
                        WordFamiliarity.KNOWN -> Triple(Color(0x3343A047), Color(0xFF66BB6A), "Known")
                        WordFamiliarity.MINED -> Triple(Color(0x3326A69A), Color(0xFF4DB6AC), "Mined")
                    }
                    BadgePill(famLabel, famBg, famFg, onClick = onCycleFamiliarity)

                    match.frequency?.let { freq ->
                        BadgePill(
                            text = "#${freq.display}",
                            bg = MaterialTheme.colorScheme.tertiaryContainer,
                            fg = MaterialTheme.colorScheme.onTertiaryContainer,
                        )
                    }
                    headerTags.forEach { tag ->
                        BadgePill(
                            text = tag,
                            bg = MaterialTheme.colorScheme.secondaryContainer,
                            fg = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                    Text(
                        text = match.dictionaryTitle,
                        fontSize = 10.sp,
                        fontFamily = PoppinsFamily,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.align(Alignment.CenterVertically),
                    )
                }
            }

            FilledTonalButton(
                enabled = !isMining,
                onClick = onMine,
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = if (compact) 10.dp else 14.dp, vertical = 4.dp),
            ) {
                Text(
                    text = if (isMining) "…" else "Mine",
                    fontSize = 12.sp,
                    fontFamily = PoppinsFamily,
                )
            }
        }

        HorizontalDivider(
            modifier = Modifier.padding(vertical = if (compact) 5.dp else 7.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
        )

        val maxSenses = if (compact) 3 else 6
        senses.take(maxSenses).forEachIndexed { idx, sense ->
            Column(modifier = Modifier.padding(bottom = if (compact) 4.dp else 6.dp)) {
                if (sense.posTags.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                        modifier = Modifier.padding(bottom = 3.dp),
                    ) {
                        sense.posTags.forEach { pos ->
                            BadgePill(
                                text = pos,
                                bg = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                                fg = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        }
                    }
                }
                if (sense.definitions.isNotEmpty()) {
                    Text(
                        text = "${idx + 1}. ${sense.definitions.joinToString("; ")}",
                        fontSize = if (compact) 12.5.sp else 13.5.sp,
                        lineHeight = if (compact) 18.sp else 19.sp,
                        fontFamily = PoppinsFamily,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                sense.examples.take(if (compact) 1 else 2).forEach { ex ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.75f))
                            .padding(horizontal = 8.dp, vertical = 5.dp)
                    ) {
                        if (ex.japanese.isNotBlank()) {
                            Text(
                                text = ex.japanese,
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                        if (ex.english.isNotBlank()) {
                            Text(
                                text = ex.english,
                                fontSize = 11.5.sp,
                                fontStyle = FontStyle.Italic,
                                fontFamily = PoppinsFamily,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BadgePill(
    text: String,
    bg: Color,
    fg: Color,
    onClick: (() -> Unit)? = null,
) {
    Text(
        text = text,
        fontSize = 10.sp,
        fontWeight = FontWeight.SemiBold,
        fontFamily = PoppinsFamily,
        color = fg,
        modifier = Modifier
            .clip(RoundedCornerShape(5.dp))
            .background(bg)
            .let { mod -> if (onClick != null) mod.clickable { onClick() } else mod }
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

data class CompactPopupState(
    val sentence: String,
    val startOffset: Int,
    val endOffset: Int,
    val sourceTitle: String?,
    val clipWindow: String?,
    val screenshotPath: String?,
    val resumeOnDismiss: Boolean,
    val bubbleTokens: List<SubtitleToken> = emptyList(),
    val furiganaReadings: List<String> = emptyList(),
    val isFuriganaLookup: Boolean = false,
)

/**
 * Yomitan-style compact floating dictionary popup anchored directly above/below subtitles or
 * tapped manga bubbles — leaves the media visible instead of taking over the whole screen.
 */
@Composable
fun CompactDictionaryPopup(
    state: CompactPopupState,
    onDismiss: () -> Unit,
    onOpenFullSheet: () -> Unit,
    onNotify: (String) -> Unit,
    onSelectToken: ((start: Int, end: Int) -> Unit)? = null,
    onSelectFurigana: ((reading: String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val knownStore = remember(context) { AnkiKnownWordsStore.getInstance(context) }
    val dbRevision by knownStore.revision.collectAsState()

    var loading by remember(state) { mutableStateOf(true) }
    var matches by remember(state) { mutableStateOf<List<LookupMatch>>(emptyList()) }
    var famByTerm by remember(state) { mutableStateOf<Map<String, WordFamiliarity>>(emptyMap()) }
    var miningKey by remember(state) { mutableStateOf<String?>(null) }

    LaunchedEffect(state) {
        loading = true
        val resolvedEnd = if (state.endOffset > state.startOffset) state.endOffset else null
        matches = withContext(Dispatchers.IO) {
            JapaneseLookupEngine.lookupTokenOrOffset(context, state.sentence, state.startOffset, resolvedEnd)
        }
        loading = false
    }

    LaunchedEffect(matches, dbRevision) {
        if (matches.isEmpty()) return@LaunchedEffect
        famByTerm = withContext(Dispatchers.IO) {
            knownStore.resolveFamiliarityWithLemmas(matches.map { it.term })
        }
    }

    Surface(
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
        shadowElevation = 10.dp,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .widthIn(min = 280.dp, max = 460.dp)
            .fillMaxWidth(0.92f)
            .padding(bottom = 8.dp),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val headText = if (state.endOffset > state.startOffset) {
                    state.sentence.substring(
                        state.startOffset.coerceIn(0, state.sentence.length),
                        state.endOffset.coerceIn(state.startOffset, state.sentence.length),
                    )
                } else {
                    matches.firstOrNull()?.term ?: "Lookup"
                }
                Text(
                    text = if (state.isFuriganaLookup) "ルビ · $headText" else headText,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    TextButton(
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        onClick = onOpenFullSheet,
                    ) {
                        Text("Expand", fontSize = 12.sp, fontFamily = PoppinsFamily)
                    }
                    TextButton(
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        onClick = onDismiss,
                    ) {
                        Text("✕", fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }

            // Layout-aware manga bubble token strip for 1-tap switching to neighboring words.
            if (state.bubbleTokens.isNotEmpty() && onSelectToken != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(bottom = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    state.bubbleTokens.forEach { tok ->
                        val selected = !state.isFuriganaLookup &&
                            tok.start == state.startOffset && tok.end == state.endOffset
                        val bg = when {
                            selected -> MaterialTheme.colorScheme.primaryContainer
                            tok.isWord -> MaterialTheme.colorScheme.surfaceContainerHigh
                            else -> Color.Transparent
                        }
                        val fg = when {
                            selected -> MaterialTheme.colorScheme.onPrimaryContainer
                            tok.isWord -> MaterialTheme.colorScheme.onSurface
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        Text(
                            text = tok.text,
                            fontSize = 13.sp,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                            color = fg,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(bg)
                                .let { m ->
                                    if (tok.isWord) m.clickable { onSelectToken(tok.start, tok.end) } else m
                                }
                                .padding(horizontal = if (tok.isWord) 6.dp else 2.dp, vertical = 2.dp),
                        )
                    }
                }
            }

            // Separated furigana pills: kept out of main tokenization, independently lookupable.
            if (state.furiganaReadings.isNotEmpty() && onSelectFurigana != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(bottom = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "ルビ",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    state.furiganaReadings.forEach { reading ->
                        val active = state.isFuriganaLookup && state.sentence == reading
                        BadgePill(
                            text = reading,
                            bg = if (active) MaterialTheme.colorScheme.primaryContainer
                            else MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.7f),
                            fg = if (active) MaterialTheme.colorScheme.onPrimaryContainer
                            else MaterialTheme.colorScheme.onTertiaryContainer,
                            onClick = { onSelectFurigana(reading) },
                        )
                    }
                }
            }

            when {
                loading -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(84.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
                    }
                }
                matches.isEmpty() -> {
                    Text(
                        text = "No dictionary matches found",
                        fontSize = 12.sp,
                        fontFamily = PoppinsFamily,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 14.dp),
                    )
                }
                else -> {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 220.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        itemsIndexed(matches, key = { idx, m -> "${idx}_${m.dictionaryTitle}_${m.term}_${m.reading}" }) { idx, match ->
                            val itemKey = "${idx}_${match.term}"
                            val fam = famByTerm[match.term] ?: WordFamiliarity.UNKNOWN
                            JidoujishoMatchCard(
                                match = match,
                                familiarity = fam,
                                isMining = miningKey == itemKey,
                                compact = true,
                                onCycleFamiliarity = {
                                    val next = when (fam) {
                                        WordFamiliarity.UNKNOWN -> WordFamiliarity.LEARNING
                                        WordFamiliarity.LEARNING -> WordFamiliarity.KNOWN
                                        WordFamiliarity.KNOWN, WordFamiliarity.MINED -> WordFamiliarity.UNKNOWN
                                    }
                                    scope.launch(Dispatchers.IO) {
                                        knownStore.setFamiliarity(match.term, next)
                                        if (match.matchedSurface.isNotBlank() && match.matchedSurface != match.term) {
                                            knownStore.setFamiliarity(match.matchedSurface, next)
                                        }
                                    }
                                },
                                onMine = {
                                    if (miningKey != null) return@JidoujishoMatchCard
                                    miningKey = itemKey
                                    scope.launch(Dispatchers.IO) {
                                        val translation = if (GeminiTranslator.isConfigured()) {
                                            GeminiTranslator.translateSentence(state.sentence, match.term)
                                        } else null
                                        val outcome = AnkiDroidExporter.export(
                                            context,
                                            MinedCard(
                                                expression = match.term,
                                                reading = match.reading,
                                                meaning = match.glossaries.take(4).joinToString("; "),
                                                styledGlossaryHtml = JidoujishoFormatter.toAnkiGlossaryHtml(match),
                                                sentence = state.sentence,
                                                sentenceTranslation = translation,
                                                sourceTitle = state.sourceTitle,
                                                clipWindow = state.clipWindow,
                                                screenshotPath = state.screenshotPath,
                                                frequencyDisplay = match.frequency?.let { "${it.dictionaryTitle} #${it.display}" },
                                            ),
                                        )
                                        withContext(Dispatchers.Main) {
                                            miningKey = null
                                            onNotify(
                                                if (outcome == AnkiExportOutcome.COPIED_TO_CLIPBOARD)
                                                    "AnkiDroid not found — card copied to clipboard"
                                                else "Mined ${match.term} to Anki"
                                            )
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(2.dp))
        }
    }
}
