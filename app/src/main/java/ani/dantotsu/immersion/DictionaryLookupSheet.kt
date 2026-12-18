package ani.dantotsu.immersion

import android.content.DialogInterface
import android.os.Bundle
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ani.dantotsu.R
import ani.dantotsu.copyToClipboard
import ani.dantotsu.settings.saving.PrefManager
import ani.dantotsu.settings.saving.PrefName
import ani.dantotsu.snackString
import ani.dantotsu.ui.components.ComposeBottomSheetFragment
import ani.dantotsu.ui.theme.PoppinsFamily
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Clean tokenized Japanese dictionary lookup, familiarity tagging, and Anki mining sheet
 * for anime subtitles and manga OCR.
 */
class DictionaryLookupSheet : ComposeBottomSheetFragment() {

    override val opensOverImmersiveScreen: Boolean get() = true

    var onDismissCallback: (() -> Unit)? = null

    override fun onDismiss(dialog: DialogInterface) {
        super.onDismiss(dialog)
        onDismissCallback?.invoke()
    }

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val coroutineScope = rememberCoroutineScope()
        val knownStore = remember(context) { AnkiKnownWordsStore.getInstance(context) }
        val dbRevision by knownStore.revision.collectAsState()

        val sentence = arguments?.getString(ARG_SENTENCE).orEmpty()
        val initialStart = arguments?.getInt(ARG_START_OFFSET, 0) ?: 0
        val initialEnd = arguments?.getInt(ARG_END_OFFSET, -1) ?: -1
        val sourceTitle = arguments?.getString(ARG_SOURCE_TITLE)
        val clipWindow = arguments?.getString(ARG_CLIP_WINDOW)
        val screenshotPath = arguments?.getString(ARG_SCREENSHOT_PATH)

        var startOffset by remember(sentence) {
            mutableIntStateOf(initialStart.coerceIn(0, (sentence.length - 1).coerceAtLeast(0)))
        }
        var endOffset by remember(sentence) {
            mutableIntStateOf(if (initialEnd > initialStart) initialEnd.coerceAtMost(sentence.length) else -1)
        }
        var loading by remember { mutableStateOf(true) }
        var matches by remember { mutableStateOf<List<LookupMatch>>(emptyList()) }
        var familiarityByTerm by remember { mutableStateOf<Map<String, WordFamiliarity>>(emptyMap()) }
        var miningKey by remember { mutableStateOf<String?>(null) }

        LaunchedEffect(sentence, startOffset, endOffset) {
            loading = true
            val resolvedEnd = if (endOffset > startOffset) endOffset else null
            matches = withContext(Dispatchers.IO) {
                JapaneseLookupEngine.lookupTokenOrOffset(context, sentence, startOffset, resolvedEnd)
            }
            if (endOffset <= startOffset && matches.isNotEmpty()) {
                val len = matches.first().matchedSurface.length.coerceAtLeast(1)
                endOffset = (startOffset + len).coerceAtMost(sentence.length)
            }
            loading = false
        }

        LaunchedEffect(matches, dbRevision) {
            if (matches.isEmpty()) return@LaunchedEffect
            familiarityByTerm = withContext(Dispatchers.IO) {
                knownStore.getFamiliarityBatch(matches.map { it.term })
            }
        }

        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = getString(R.string.immersion_lookup_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontFamily = PoppinsFamily,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = {
                            copyToClipboard(sentence, false)
                            snackString(getString(R.string.immersion_copied), activity)
                        }) {
                            Text(getString(R.string.immersion_copy), fontFamily = PoppinsFamily)
                        }
                        TextButton(onClick = {
                            DictionaryManagerSheet().show(parentFragmentManager, "DictionaryManagerSheet")
                        }) {
                            Text(getString(R.string.immersion_dictionaries_short), fontFamily = PoppinsFamily)
                        }
                    }
                }

                // Natural inline sentence: tap any word to snap to its full token; long-press for exact char.
                if (sentence.isNotBlank()) {
                    var sentenceLayout by remember(sentence) { mutableStateOf<TextLayoutResult?>(null) }
                    val highlightBg = MaterialTheme.colorScheme.primaryContainer
                    val highlightFg = MaterialTheme.colorScheme.onPrimaryContainer
                    val hlStart = startOffset.coerceIn(0, sentence.length)
                    val hlEnd = (if (endOffset > hlStart) endOffset else (hlStart + 1)).coerceIn(hlStart, sentence.length)

                    val annotated = remember(sentence, hlStart, hlEnd, highlightBg, highlightFg) {
                        buildAnnotatedString {
                            append(sentence)
                            if (hlEnd > hlStart) {
                                addStyle(
                                    SpanStyle(
                                        background = highlightBg,
                                        color = highlightFg,
                                        fontWeight = FontWeight.Bold,
                                    ),
                                    hlStart,
                                    hlEnd,
                                )
                            }
                        }
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                            .pointerInput(sentence) {
                                detectTapGestures(
                                    onTap = { pos ->
                                        val tapped = sentenceLayout?.getOffsetForPosition(pos) ?: return@detectTapGestures
                                        val snap = PrefManager.getVal<Boolean>(PrefName.ImmersionSubtitleSnapToToken)
                                        coroutineScope.launch(Dispatchers.IO) {
                                            val (s, e) = JapaneseLookupEngine.resolveLookupSpan(context, sentence, tapped, snap)
                                            withContext(Dispatchers.Main) {
                                                startOffset = s
                                                endOffset = e
                                            }
                                        }
                                    },
                                    onLongPress = { pos ->
                                        if (!PrefManager.getVal<Boolean>(PrefName.ImmersionSubtitleLongPressExact)) return@detectTapGestures
                                        val tapped = sentenceLayout?.getOffsetForPosition(pos) ?: return@detectTapGestures
                                        startOffset = tapped.coerceIn(0, (sentence.length - 1).coerceAtLeast(0))
                                        endOffset = -1
                                    },
                                )
                            }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Text(
                            text = annotated,
                            fontSize = 18.sp,
                            lineHeight = 26.sp,
                            color = MaterialTheme.colorScheme.onSurface,
                            onTextLayout = { sentenceLayout = it },
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))

                when {
                    loading -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(140.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(28.dp))
                        }
                    }
                    matches.isEmpty() -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 28.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = getString(R.string.immersion_lookup_no_results),
                                style = MaterialTheme.typography.bodyMedium,
                                fontFamily = PoppinsFamily,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    else -> {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 360.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            itemsIndexed(matches, key = { idx, m -> "${idx}_${m.dictionaryTitle}_${m.term}_${m.reading}" }) { idx, match ->
                                val itemKey = "${idx}_${match.term}"
                                val fam = familiarityByTerm[match.term] ?: WordFamiliarity.UNKNOWN
                                MatchCard(
                                    match = match,
                                    familiarity = fam,
                                    isMining = miningKey == itemKey,
                                    onCycleFamiliarity = {
                                        val next = when (fam) {
                                            WordFamiliarity.UNKNOWN -> WordFamiliarity.LEARNING
                                            WordFamiliarity.LEARNING -> WordFamiliarity.KNOWN
                                            WordFamiliarity.KNOWN, WordFamiliarity.MINED -> WordFamiliarity.UNKNOWN
                                        }
                                        coroutineScope.launch(Dispatchers.IO) {
                                            knownStore.setFamiliarity(match.term, next)
                                            if (match.matchedSurface.isNotBlank() && match.matchedSurface != match.term) {
                                                knownStore.setFamiliarity(match.matchedSurface, next)
                                            }
                                        }
                                    },
                                    onMine = {
                                        if (miningKey != null) return@MatchCard
                                        miningKey = itemKey
                                        coroutineScope.launch(Dispatchers.IO) {
                                            val translation = if (GeminiTranslator.isConfigured()) {
                                                GeminiTranslator.translateSentence(sentence, match.term)
                                            } else null
                                            val outcome = AnkiDroidExporter.export(
                                                context,
                                                MinedCard(
                                                    expression = match.term,
                                                    reading = match.reading,
                                                    meaning = match.glossaries.take(4).joinToString("; "),
                                                    sentence = sentence,
                                                    sentenceTranslation = translation,
                                                    sourceTitle = sourceTitle,
                                                    clipWindow = clipWindow,
                                                    screenshotPath = screenshotPath,
                                                ),
                                            )
                                            withContext(Dispatchers.Main) {
                                                miningKey = null
                                                val msg = when (outcome) {
                                                    AnkiExportOutcome.ADDED_DIRECTLY -> getString(R.string.immersion_mined_ok)
                                                    AnkiExportOutcome.OPENED_ANKIDROID_INTENT -> getString(R.string.immersion_mined_ok)
                                                    AnkiExportOutcome.COPIED_TO_CLIPBOARD -> getString(R.string.immersion_mined_clipboard)
                                                }
                                                snackString(msg, activity)
                                            }
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun MatchCard(
        match: LookupMatch,
        familiarity: WordFamiliarity,
        isMining: Boolean,
        onCycleFamiliarity: () -> Unit,
        onMine: () -> Unit,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .padding(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        Text(
                            text = match.term,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        if (match.reading.isNotBlank() && match.reading != match.term) {
                            Text(
                                text = match.reading,
                                fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(top = 2.dp),
                    ) {
                        val famLabel = when (familiarity) {
                            WordFamiliarity.UNKNOWN -> "Unknown"
                            WordFamiliarity.LEARNING -> "Learning"
                            WordFamiliarity.KNOWN -> "Known"
                            WordFamiliarity.MINED -> "Mined"
                        }
                        Text(
                            text = famLabel,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = PoppinsFamily,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(MaterialTheme.colorScheme.secondaryContainer)
                                .clickable { onCycleFamiliarity() }
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                        Text(
                            text = listOf(match.dictionaryTitle, match.tags).filter { it.isNotBlank() }.joinToString(" • "),
                            fontSize = 11.sp,
                            fontFamily = PoppinsFamily,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                FilledTonalButton(
                    enabled = !isMining,
                    onClick = onMine,
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Text(
                        text = if (isMining) getString(R.string.immersion_mining) else getString(R.string.immersion_mine),
                        fontSize = 12.sp,
                        fontFamily = PoppinsFamily,
                    )
                }
            }
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 6.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
            )
            match.glossaries.take(6).forEachIndexed { idx, gloss ->
                val cleaned = formatGlossaryForDisplay(gloss)
                if (cleaned.isNotBlank()) {
                    Text(
                        text = "${idx + 1}. $cleaned",
                        fontSize = 13.sp,
                        fontFamily = PoppinsFamily,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(bottom = 3.dp),
                    )
                }
            }
        }
    }

    private fun formatGlossaryForDisplay(raw: String): String {
        return raw
            .replace(Regex("""\s+forms\s+Ø.*$"""), "")
            .replace(Regex("""\s+JMdict\s*\|\s*Tatoeba.*$"""), "")
            .replace(Regex("""\s+JMdict\s*$"""), "")
            .trim()
    }

    companion object {
        private const val ARG_SENTENCE = "sentence"
        private const val ARG_START_OFFSET = "start_offset"
        private const val ARG_END_OFFSET = "end_offset"
        private const val ARG_SOURCE_TITLE = "source_title"
        private const val ARG_CLIP_WINDOW = "clip_window"
        private const val ARG_SCREENSHOT_PATH = "screenshot_path"

        fun newInstance(
            sentence: String,
            startOffset: Int = 0,
            endOffset: Int = -1,
            sourceTitle: String? = null,
            clipWindow: String? = null,
            screenshotPath: String? = null,
        ): DictionaryLookupSheet =
            DictionaryLookupSheet().apply {
                arguments = Bundle().apply {
                    putString(ARG_SENTENCE, sentence)
                    putInt(ARG_START_OFFSET, startOffset)
                    putInt(ARG_END_OFFSET, endOffset)
                    if (!sourceTitle.isNullOrBlank()) putString(ARG_SOURCE_TITLE, sourceTitle)
                    if (!clipWindow.isNullOrBlank()) putString(ARG_CLIP_WINDOW, clipWindow)
                    if (!screenshotPath.isNullOrBlank()) putString(ARG_SCREENSHOT_PATH, screenshotPath)
                }
            }
    }
}
