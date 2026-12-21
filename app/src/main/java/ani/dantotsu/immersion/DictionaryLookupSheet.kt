package ani.dantotsu.immersion

import android.content.DialogInterface
import android.os.Bundle
import android.view.View
import androidx.compose.foundation.background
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.android.material.bottomsheet.BottomSheetBehavior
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
 * Full-sheet Japanese dictionary lookup, familiarity tagging, and Anki mining sheet
 * rendered with Jidoujisho-grade styling.
 */
class DictionaryLookupSheet : ComposeBottomSheetFragment() {
    /**
     * Set by the manga reader: reads the tapped bubble again with the given OCR engine and returns
     * the new text (null when nothing was read). Not kept across recreation, so the button hides then.
     */
    var onRerunOcr: (suspend (engine: Int) -> String?)? = null


    override val opensOverImmersiveScreen: Boolean get() = true

    var onDismissCallback: (() -> Unit)? = null
    var onExtractAudio: ((startMs: Long, endMs: Long) -> String?)? = null

    override fun onStart() {
        super.onStart()
        // Prevent BottomSheetBehavior from stealing vertical scroll gestures and dragging the
        // entire sheet box when scrolling up/down through Jitendex definitions.
        val sheet = dialog?.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
        if (sheet != null) {
            runCatching {
                BottomSheetBehavior.from(sheet).apply {
                    state = BottomSheetBehavior.STATE_EXPANDED
                    skipCollapsed = true
                    isDraggable = false
                }
            }
        }
    }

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

        val argSentence = arguments?.getString(ARG_SENTENCE).orEmpty()
        var sentence by remember { mutableStateOf(argSentence) }
        var translation by remember(sentence) { mutableStateOf<String?>(null) }
        var translating by remember { mutableStateOf(false) }
        var rerunning by remember { mutableStateOf(false) }
        var engineMenuOpen by remember { mutableStateOf(false) }
        val rerun = onRerunOcr
        val initialStart = arguments?.getInt(ARG_START_OFFSET, 0) ?: 0
        val initialEnd = arguments?.getInt(ARG_END_OFFSET, -1) ?: -1
        val sourceTitle = arguments?.getString(ARG_SOURCE_TITLE)
        val clipWindow = arguments?.getString(ARG_CLIP_WINDOW)
        val screenshotPath = arguments?.getString(ARG_SCREENSHOT_PATH)
        val audioStartMs = arguments?.getLong(ARG_AUDIO_START_MS, -1L) ?: -1L
        val audioEndMs = arguments?.getLong(ARG_AUDIO_END_MS, -1L) ?: -1L

        var startOffset by remember {
            mutableIntStateOf(initialStart.coerceIn(0, (sentence.length - 1).coerceAtLeast(0)))
        }
        var endOffset by remember {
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
                knownStore.resolveFamiliarityWithLemmas(matches.map { it.term })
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

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        enabled = !translating && sentence.isNotBlank(),
                        onClick = {
                            if (!GeminiTranslator.hasApiKey()) {
                                snackString(getString(R.string.immersion_translate_needs_key), activity)
                                return@TextButton
                            }
                            translating = true
                            val focus = if (endOffset > startOffset) sentence.substring(startOffset, endOffset.coerceAtMost(sentence.length)) else null
                            val refresh = !translation.isNullOrBlank()
                            coroutineScope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    runCatching { GeminiTranslator.translateSentence(sentence, focus, forceRefresh = refresh) }.getOrNull()
                                }
                                translating = false
                                if (result.isNullOrBlank()) {
                                    snackString(getString(R.string.immersion_translate_failed), activity)
                                } else {
                                    translation = result.trim()
                                }
                            }
                        },
                    ) {
                        Text(
                            getString(if (translating) R.string.immersion_translating else R.string.immersion_translate),
                            fontFamily = PoppinsFamily,
                        )
                    }
                    if (rerun != null) {
                        Box {
                            TextButton(enabled = !rerunning, onClick = { engineMenuOpen = true }) {
                                Text(
                                    getString(if (rerunning) R.string.immersion_rerun_ocr_running else R.string.immersion_rerun_ocr),
                                    fontFamily = PoppinsFamily,
                                )
                            }
                            DropdownMenu(expanded = engineMenuOpen, onDismissRequest = { engineMenuOpen = false }) {
                                rerunEngines().forEach { (engine, label) ->
                                    DropdownMenuItem(
                                        text = { Text(getString(label), fontFamily = PoppinsFamily) },
                                        onClick = {
                                            engineMenuOpen = false
                                            rerunning = true
                                            coroutineScope.launch {
                                                val newText = runCatching { rerun(engine) }.getOrNull()
                                                rerunning = false
                                                if (newText.isNullOrBlank()) {
                                                    snackString(getString(R.string.immersion_rerun_ocr_empty), activity)
                                                } else {
                                                    sentence = newText
                                                    startOffset = 0
                                                    endOffset = -1
                                                }
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }
                }

                translation?.let { text ->
                    Text(
                        text = text,
                        style = MaterialTheme.typography.bodyMedium,
                        fontFamily = PoppinsFamily,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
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
                        val screenH = LocalConfiguration.current.screenHeightDp
                        val maxSheetListH = (screenH * 0.56f).coerceIn(220f, 460f).dp
                        val scrollState = rememberScrollState()
                        LaunchedEffect(startOffset, endOffset) { scrollState.scrollTo(0) }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = maxSheetListH)
                                .clipToBounds()
                                .verticalScroll(scrollState),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            matches.forEachIndexed { idx, match ->
                                val itemKey = "${idx}_${match.term}"
                                val fam = familiarityByTerm[match.term] ?: WordFamiliarity.UNKNOWN
                                JidoujishoMatchCard(
                                    match = match,
                                    familiarity = fam,
                                    isMining = miningKey == itemKey,
                                    compact = false,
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
                                        if (miningKey != null) return@JidoujishoMatchCard
                                        miningKey = itemKey
                                        coroutineScope.launch(Dispatchers.IO) {
                                            val audioPath = if (audioEndMs > audioStartMs && audioStartMs >= 0L) {
                                                runCatching { onExtractAudio?.invoke(audioStartMs, audioEndMs) }.getOrNull()
                                            } else null
                                            val resolvedTranslation = translation?.takeIf { it.isNotBlank() }
                                                ?: if (GeminiTranslator.isConfigured()) {
                                                    GeminiTranslator.translateSentence(sentence, match.term)
                                                } else null
                                            val outcome = AnkiDroidExporter.export(
                                                context,
                                                MinedCard(
                                                    expression = match.term,
                                                    reading = match.reading,
                                                    meaning = match.glossaries.take(4).joinToString("; "),
                                                    styledGlossaryHtml = JidoujishoFormatter.toAnkiGlossaryHtml(match),
                                                    sentence = sentence,
                                                    sentenceTranslation = resolvedTranslation,
                                                    sourceTitle = sourceTitle,
                                                    clipWindow = clipWindow,
                                                    screenshotPath = screenshotPath,
                                                    sentenceAudioPath = audioPath,
                                                    frequencyDisplay = match.frequency?.let { "${it.dictionaryTitle} #${it.display}" },
                                                    matchedSurface = match.matchedSurface,
                                                    dictionaryTitle = match.dictionaryTitle,
                                                    tags = match.tags,
                                                    frequencyRank = match.frequency?.rank,
                                                ),
                                            )
                                            withContext(Dispatchers.Main) {
                                                miningKey = null
                                                if (translation.isNullOrBlank() && !resolvedTranslation.isNullOrBlank()) {
                                                    translation = resolvedTranslation
                                                }
                                                val msg = when (outcome) {
                                                    AnkiExportOutcome.ADDED_DIRECTLY -> getString(R.string.immersion_mined_ok)
                                                    AnkiExportOutcome.OPENED_ANKIDROID_INTENT -> getString(R.string.immersion_mined_ok)
                                                    AnkiExportOutcome.COPIED_TO_CLIPBOARD -> getString(R.string.immersion_mined_clipboard)
                                                    AnkiExportOutcome.NEEDS_PERMISSION -> getString(R.string.immersion_mined_needs_permission)
                                                    AnkiExportOutcome.FAILED -> getString(R.string.immersion_mined_failed)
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

    companion object {
        private const val ARG_SENTENCE = "sentence"
        private const val ARG_START_OFFSET = "start_offset"
        private const val ARG_END_OFFSET = "end_offset"
        private const val ARG_SOURCE_TITLE = "source_title"
        private const val ARG_CLIP_WINDOW = "clip_window"
        private const val ARG_SCREENSHOT_PATH = "screenshot_path"
        private const val ARG_AUDIO_START_MS = "audio_start_ms"
        private const val ARG_AUDIO_END_MS = "audio_end_ms"

        /** OCR engines offered by Rerun OCR, with their labels; the fast page OCR is left out. */
        private fun rerunEngines(): List<Pair<Int, Int>> = listOf(
            ImmersionOcrHelper.ENGINE_ENHANCED_CROP to R.string.immersion_ocr_engine_enhanced,
            ImmersionOcrHelper.ENGINE_GOOGLE_LENS to R.string.immersion_ocr_engine_google_lens,
            ImmersionOcrHelper.ENGINE_MANGA_OCR to R.string.immersion_ocr_engine_manga_ocr,
            ImmersionOcrHelper.ENGINE_GEMINI_FLASH to R.string.immersion_ocr_engine_gemini_flash,
            ImmersionOcrHelper.ENGINE_GEMINI_FLASH_LITE to R.string.immersion_ocr_engine_gemini_lite,
        )

        fun newInstance(
            sentence: String,
            startOffset: Int = 0,
            endOffset: Int = -1,
            sourceTitle: String? = null,
            clipWindow: String? = null,
            screenshotPath: String? = null,
            audioStartMs: Long = -1L,
            audioEndMs: Long = -1L,
        ): DictionaryLookupSheet =
            DictionaryLookupSheet().apply {
                arguments = Bundle().apply {
                    putString(ARG_SENTENCE, sentence)
                    putInt(ARG_START_OFFSET, startOffset)
                    putInt(ARG_END_OFFSET, endOffset)
                    if (!sourceTitle.isNullOrBlank()) putString(ARG_SOURCE_TITLE, sourceTitle)
                    if (!clipWindow.isNullOrBlank()) putString(ARG_CLIP_WINDOW, clipWindow)
                    if (!screenshotPath.isNullOrBlank()) putString(ARG_SCREENSHOT_PATH, screenshotPath)
                    putLong(ARG_AUDIO_START_MS, audioStartMs)
                    putLong(ARG_AUDIO_END_MS, audioEndMs)
                }
            }
    }
}
