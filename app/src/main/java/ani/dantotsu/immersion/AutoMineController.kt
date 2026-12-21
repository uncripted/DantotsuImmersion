package ani.dantotsu.immersion

import android.content.Context
import android.graphics.Bitmap
import ani.dantotsu.settings.saving.PrefManager
import ani.dantotsu.settings.saving.PrefName
import ani.dantotsu.util.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale

data class ExpandedSentenceContext(
    val sentence: String,
    val startMs: Long,
    val endMs: Long,
    val clipWindow: String,
    val wasExpanded: Boolean,
    val attachedLineCount: Int,
)

/**
 * Smart context-buffered hands-free auto-miner & shared low-context detector:
 * - Maintains a sliding ring buffer of prior subtitle lines with start/end timestamps (zero re-recording/looping).
 * - Automatically detects low-context/short sentences (for BOTH auto-mining and manual mining)
 *   and attaches prior 1–3 cached sentences plus the entire combined sentence audio span.
 * - Filters out filler interjections ('さ', 'あー', etc.), respects conjugated lemmas in Anki,
 *   enforces configurable unknown-word grouping (1..N unknown words mined together), and
 *   filters ultra-rare words above the configured frequency threshold (e.g. > 50,000).
 */
class AutoMineController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val extractAudio: ((startMs: Long, endMs: Long) -> String?)? = null,
    private val resolvePriorCues: ((beforeMs: Long, currentSentence: String, maxLines: Int, maxLookbackMs: Long) -> List<Triple<String, Long, Long>>)? = null,
) {
    private data class BufferedLine(
        val text: String,
        val startMs: Long,
        var endMs: Long,
        /** True when the times come from the subtitle file rather than from when the line was seen. */
        val exact: Boolean = false,
    )

    private data class PendingShortCandidate(
        val sentence: String,
        val priorLines: List<BufferedLine>,
        val startMs: Long,
        val endMs: Long,
        val sourceTitle: String?,
        val screenshotPath: String?,
        val unknownTargets: List<Pair<SubtitleToken, LookupMatch>>,
        val job: Job,
    )

    private val _lastAutoMinedLabel = MutableStateFlow<String?>(null)
    val lastAutoMinedLabel: StateFlow<String?> = _lastAutoMinedLabel.asStateFlow()

    private val recentBuffer = ArrayDeque<BufferedLine>()
    private var pendingShort: PendingShortCandidate? = null
    private var lastProcessedSentence: String = ""
    private var lastMineTimestampMs: Long = 0L
    private var badgeClearJob: Job? = null

    /**
     * Expands a short/low-context subtitle line using cached prior lines from the ring buffer.
     * Used by BOTH manual mining (tap subtitle -> popup/sheet) and hands-free auto-mining.
     */
    fun expandContextForManualMine(
        sentence: String,
        positionMs: Long,
        cueTiming: Pair<Long, Long>? = null,
    ): ExpandedSentenceContext {
        val clean = sentence.trim()
        val buffered = recentBuffer.lastOrNull { it.text == clean }
        val (estStartMs, estEndMs) = when {
            cueTiming != null -> padClip(cueTiming.first, cueTiming.second)
            buffered?.exact == true -> padClip(buffered.startMs, buffered.endMs)
            else -> {
                val start = buffered?.startMs ?: (positionMs - 1500L).coerceAtLeast(0L)
                start to (positionMs + 2500L).coerceAtLeast(start + 2000L)
            }
        }

        if (!PrefManager.getVal<Boolean>(PrefName.ImmersionAutoContextExpand)) {
            return ExpandedSentenceContext(
                sentence = clean,
                startMs = estStartMs,
                endMs = estEndMs,
                clipWindow = formatClipRange(estStartMs, estEndMs),
                wasExpanded = false,
                attachedLineCount = 0,
            )
        }

        val tokens = runCatching {
            JapaneseLookupEngine.tokenize(context, clean)
                .count { it.isWord && isAnnotatableContentWord(it.text) }
        }.getOrDefault(countJapaneseChars(clean) / 3)

        val anchorStartMs = cueTiming?.first ?: buffered?.startMs ?: estStartMs
        val priorSnapshot = buildPriorSnapshot(clean, anchorStartMs, recentBuffer.toList())
        if (!isTooShortForContext(clean, tokens) || priorSnapshot.isEmpty()) {
            return ExpandedSentenceContext(
                sentence = clean,
                startMs = estStartMs,
                endMs = estEndMs,
                clipWindow = formatClipRange(estStartMs, estEndMs),
                wasExpanded = false,
                attachedLineCount = 0,
            )
        }

        val attached = selectPriorLines(priorSnapshot, clean, anchorStartMs)
        if (attached.isEmpty()) {
            return ExpandedSentenceContext(
                sentence = clean,
                startMs = estStartMs,
                endMs = estEndMs,
                clipWindow = formatClipRange(estStartMs, estEndMs),
                wasExpanded = false,
                attachedLineCount = 0,
            )
        }

        val combined = buildContextSentence(attached.joinToString(" ") { it.text }, clean, "")
        val combinedStart = priorLineClipStart(attached.first()).coerceAtMost(estStartMs)
        return ExpandedSentenceContext(
            sentence = combined,
            startMs = combinedStart,
            endMs = estEndMs,
            clipWindow = formatClipRange(combinedStart, estEndMs),
            wasExpanded = true,
            attachedLineCount = attached.size,
        )
    }

    fun onSubtitleLine(
        sentence: String,
        positionMs: Long,
        cueTiming: Pair<Long, Long>? = null,
        sourceTitle: String?,
        captureFrame: (onResult: (Bitmap?) -> Unit) -> Unit,
    ) {
        val clean = sentence.trim()
        if (clean.isEmpty()) {
            // Update the end timestamp of the active subtitle line when it disappears.
            recentBuffer.lastOrNull()?.let { last ->
                if (!last.exact && positionMs > last.startMs) {
                    last.endMs = maxOf(last.endMs, positionMs)
                }
            }
            return
        }
        if (clean == lastProcessedSentence) return

        // Close out the previous line's endMs using the new line's start timestamp.
        recentBuffer.lastOrNull()?.let { prev ->
            if (!prev.exact && positionMs > prev.startMs && positionMs - prev.startMs < 15_000L) {
                prev.endMs = positionMs
            }
        }
        lastProcessedSentence = clean

        // If a prior short sentence was waiting to peek the next line for extra context, flush it now!
        pendingShort?.let { pending ->
            pendingShort = null
            pending.job.cancel()
            val combined = buildContextSentence(
                pending.priorLines.joinToString(" ") { it.text },
                pending.sentence,
                clean,
            )
            val audioStart = pending.priorLines.firstOrNull()?.let { priorLineClipStart(it) } ?: pending.startMs
            val nextEndMs = if (cueTiming != null) {
                padClip(cueTiming.first, cueTiming.second).second
            } else {
                positionMs + 2600L
            }
            val audioEnd = nextEndMs.coerceAtLeast(pending.endMs)
            scope.launch(Dispatchers.IO) {
                finalizeMineBatch(
                    contextSentence = combined,
                    audioStartMs = audioStart,
                    audioEndMs = audioEnd,
                    sourceTitle = pending.sourceTitle,
                    screenshotPath = pending.screenshotPath,
                    targets = pending.unknownTargets,
                )
            }
        }

        // Snapshot prior lines BEFORE pushing current line into the buffer.
        val bufferSnapshot = recentBuffer.map { it.copy() }
        val estEndMs = cueTiming?.second ?: (positionMs + 2600L).coerceAtLeast(positionMs + 1200L)
        val lineStart = cueTiming?.first ?: positionMs.coerceAtLeast(0L)
        val priorSnapshot = buildPriorSnapshot(clean, lineStart, bufferSnapshot)
        recentBuffer.addLast(BufferedLine(clean, lineStart, estEndMs, exact = cueTiming != null))
        while (recentBuffer.size > MAX_BUFFER_LINES) {
            recentBuffer.removeFirst()
        }

        if (!PrefManager.getVal<Boolean>(PrefName.ImmersionAnnotationsEnabled) ||
            !PrefManager.getVal<Boolean>(PrefName.ImmersionAutoMineEnabled)
        ) return

        val now = System.currentTimeMillis()
        if (now - lastMineTimestampMs < COOLDOWN_MS) return

        scope.launch(Dispatchers.IO) {
            try {
                val store = AnkiKnownWordsStore.getInstance(context)
                val maxUnknowns = PrefManager.getVal<Int>(PrefName.ImmersionAutoMineMaxUnknowns).coerceIn(1, 5)
                val maxFreqRank = PrefManager.getVal<Int>(PrefName.ImmersionAutoMineMaxFreq).coerceAtLeast(0)
                val includeKatakana = PrefManager.getVal<Boolean>(PrefName.ImmersionAutoMineIncludeKatakana)
                val includeHiragana = PrefManager.getVal<Boolean>(PrefName.ImmersionAutoMineIncludeHiragana)

                val allTokens = JapaneseLookupEngine.tokenize(context, clean)
                val allContentCount = allTokens.count { it.isWord && isAnnotatableContentWord(it.text) }
                val mineableTokens = allTokens.filter {
                    it.isWord && isAnnotatableContentWord(
                        it.text,
                        includeKatakana = includeKatakana,
                        includeHiragana = includeHiragana,
                    )
                }
                if (mineableTokens.isEmpty()) return@launch

                val famMap = store.resolveFamiliarityWithLemmas(mineableTokens.map { it.text })
                val unknownTokens = mineableTokens
                    .filter { (famMap[it.text] ?: WordFamiliarity.UNKNOWN) == WordFamiliarity.UNKNOWN }
                    .distinctBy { it.text }

                // Respect unknown-word threshold: skip 0 unknowns or dense sentences above maxUnknowns.
                if (unknownTokens.isEmpty() || unknownTokens.size > maxUnknowns) return@launch

                // Resolve dictionary entries + check base-lemma familiarity & frequency rarity cap.
                val qualifying = mutableListOf<Pair<SubtitleToken, LookupMatch>>()
                val seenTerms = HashSet<String>()
                for (tok in unknownTokens) {
                    val matches = JapaneseLookupEngine.lookupTokenOrOffset(context, clean, tok.start, tok.end)
                    val best = matches.firstOrNull() ?: continue
                    if (!seenTerms.add(best.term)) continue

                    // Check base dictionary headword familiarity (conjugations/derivatives already in Anki).
                    val baseFam = store.resolveFamiliarityWithLemmas(listOf(best.term))[best.term] ?: WordFamiliarity.UNKNOWN
                    if (baseFam != WordFamiliarity.UNKNOWN) {
                        store.setFamiliarity(tok.text, baseFam)
                        continue
                    }

                    // Frequency rarity gate (e.g. skip ultra-niche words ranked > 50,000 when freq dict loaded).
                    val freqRank = best.frequency?.rank
                    if (maxFreqRank > 0 && freqRank != null && freqRank > maxFreqRank) {
                        continue
                    }

                    qualifying.add(tok to best)
                }

                if (qualifying.isEmpty()) return@launch
                lastMineTimestampMs = System.currentTimeMillis()

                captureFrame { frame ->
                    scope.launch(Dispatchers.IO) {
                        val shotPath = if (frame != null) {
                            try {
                                AnkiDroidExporter.saveScreenshot(context, frame)
                            } finally {
                                frame.recycle()
                            }
                        } else null

                        val expandEnabled = PrefManager.getVal<Boolean>(PrefName.ImmersionAutoContextExpand)
                        val isShort = expandEnabled && isTooShortForContext(clean, allContentCount)
                        val attachedPrior = if (isShort) selectPriorLines(priorSnapshot, clean, lineStart) else emptyList()
                        val (lineStartMs, lineEndMs) = if (cueTiming != null) {
                            padClip(cueTiming.first, cueTiming.second)
                        } else {
                            (positionMs - 300L).coerceAtLeast(0L) to estEndMs
                        }

                        if (isShort && attachedPrior.isEmpty()) {
                            // No recent prior line available — wait briefly to include the next line from the buffer.
                            val timeoutJob = scope.launch(Dispatchers.IO) {
                                delay(NEXT_LINE_PEEK_MS)
                                val stillPending = pendingShort
                                if (stillPending != null && stillPending.sentence == clean) {
                                    pendingShort = null
                                    finalizeMineBatch(
                                        contextSentence = clean,
                                        audioStartMs = lineStartMs,
                                        audioEndMs = lineEndMs,
                                        sourceTitle = sourceTitle,
                                        screenshotPath = shotPath,
                                        targets = qualifying,
                                    )
                                }
                            }
                            pendingShort = PendingShortCandidate(
                                sentence = clean,
                                priorLines = attachedPrior,
                                startMs = lineStartMs,
                                endMs = lineEndMs,
                                sourceTitle = sourceTitle,
                                screenshotPath = shotPath,
                                unknownTargets = qualifying,
                                job = timeoutJob,
                            )
                        } else {
                            val priorText = attachedPrior.joinToString(" ") { it.text }
                            val richSentence = buildContextSentence(priorText, clean, "")
                            val combinedStart = attachedPrior.firstOrNull()?.let { priorLineClipStart(it) }
                                ?.coerceAtMost(lineStartMs) ?: lineStartMs
                            finalizeMineBatch(
                                contextSentence = richSentence,
                                audioStartMs = combinedStart,
                                audioEndMs = lineEndMs,
                                sourceTitle = sourceTitle,
                                screenshotPath = shotPath,
                                targets = qualifying,
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                Logger.log("AutoMineController: auto-mine skipped (${e.message})")
            }
        }
    }

    private fun finalizeMineBatch(
        contextSentence: String,
        audioStartMs: Long,
        audioEndMs: Long,
        sourceTitle: String?,
        screenshotPath: String?,
        targets: List<Pair<SubtitleToken, LookupMatch>>,
    ) {
        if (targets.isEmpty()) return
        val store = AnkiKnownWordsStore.getInstance(context)
        val clipWindow = formatClipRange(audioStartMs, audioEndMs)
        val audioPath = runCatching {
            extractAudio?.invoke(audioStartMs, audioEndMs)
        }.getOrNull()
        val focusSummary = targets.joinToString(", ") { it.second.term }
        val translation = if (GeminiTranslator.isConfigured()) {
            GeminiTranslator.translateSentence(contextSentence, focusSummary)
        } else null

        val minedWords = mutableListOf<String>()
        for ((tok, match) in targets) {
            val card = MinedCard(
                expression = match.term,
                reading = match.reading,
                meaning = match.glossaries.take(4).joinToString("; "),
                styledGlossaryHtml = JidoujishoFormatter.toAnkiGlossaryHtml(match),
                sentence = contextSentence,
                sentenceTranslation = translation,
                sourceTitle = sourceTitle,
                clipWindow = clipWindow,
                screenshotPath = screenshotPath,
                sentenceAudioPath = audioPath,
                frequencyDisplay = match.frequency?.let { "${it.dictionaryTitle} #${it.display}" },
                matchedSurface = match.matchedSurface.ifBlank { tok.text },
                dictionaryTitle = match.dictionaryTitle,
                tags = match.tags,
                frequencyRank = match.frequency?.rank,
            )
            AnkiDroidExporter.export(context, card, allowInteractiveFallback = false)
            if (tok.text != match.term) {
                store.setFamiliarity(tok.text, WordFamiliarity.MINED)
            }
            minedWords.add(match.term)
        }
        if (minedWords.isNotEmpty()) {
            showTransientLabel("Auto-mined: ${minedWords.joinToString(" · ")}")
        }
    }

    private fun countJapaneseChars(sentence: String): Int = sentence.count {
        it in '\u3040'..'\u309F' || it in '\u30A0'..'\u30FF' || it in '\u4E00'..'\u9FFF'
    }

    private fun isTooShortForContext(sentence: String, contentWordCount: Int): Boolean {
        val trimmed = sentence.trim()
        val minChars = PrefManager.getVal<Int>(PrefName.ImmersionContextMinChars).coerceIn(4, 30)
        val jpChars = countJapaneseChars(trimmed)
        if (jpChars < minChars || contentWordCount < 3) return true
        // Trailing ellipses or dangling connectors indicate the line is a continuation/fragment.
        val tailChars = setOf('…', '・', '、', ',', 'て', 'で', 'が', 'を', 'は', 'に', 'の')
        if (trimmed.lastOrNull() in tailChars) return true
        return trimmed.endsWith("けど") || trimmed.endsWith("から") || trimmed.endsWith("のに")
    }

    /** Lead-in and tail around a line's own times, so the first and last syllables are not clipped. */
    private fun padClip(startMs: Long, endMs: Long): Pair<Long, Long> =
        (startMs - CLIP_PAD_MS).coerceAtLeast(0L) to (endMs + CLIP_PAD_MS)

    /** Where the clip starts when it begins with an earlier line: a seen-at time lags the real start more. */
    private fun priorLineClipStart(line: BufferedLine): Long =
        (line.startMs - if (line.exact) CLIP_PAD_MS else 700L).coerceAtLeast(0L)

    /**
     * Prefers exact cues parsed from the active subtitle file when available (accurate even right
     * after seeking or changing sub-delay), falling back to the live ring buffer.
     */
    private fun buildPriorSnapshot(
        currentSentence: String,
        anchorStartMs: Long,
        bufferedFallback: List<BufferedLine>,
    ): List<BufferedLine> {
        val maxLines = PrefManager.getVal<Int>(PrefName.ImmersionContextMaxLines).coerceIn(1, 6)
        val maxLookbackMs = PrefManager.getVal<Int>(PrefName.ImmersionContextMaxLookbackSec).coerceIn(10, 90) * 1000L
        val parsed = runCatching {
            resolvePriorCues?.invoke(anchorStartMs, currentSentence, maxLines, maxLookbackMs)
        }.getOrNull().orEmpty()
        if (parsed.isNotEmpty()) {
            return parsed.map { (text, startMs, endMs) ->
                BufferedLine(text = text, startMs = startMs, endMs = endMs, exact = true)
            }
        }
        return bufferedFallback.filter { it.text != currentSentence && it.startMs <= anchorStartMs }
    }

    private fun selectPriorLines(
        priorLines: List<BufferedLine>,
        currentSentence: String,
        currentPosMs: Long,
    ): List<BufferedLine> {
        if (priorLines.isEmpty()) return emptyList()
        val maxLines = PrefManager.getVal<Int>(PrefName.ImmersionContextMaxLines).coerceIn(1, 6)
        val maxLookbackMs = PrefManager.getVal<Int>(PrefName.ImmersionContextMaxLookbackSec).coerceIn(10, 90) * 1000L
        val maxGapMs = PrefManager.getVal<Int>(PrefName.ImmersionContextMaxGapSec).coerceIn(3, 30) * 1000L
        val targetMinChars = (PrefManager.getVal<Int>(PrefName.ImmersionContextMinChars).coerceIn(4, 30) * 1.5f).toInt()
        val candidates = priorLines
            .filter { currentPosMs <= 0L || (currentPosMs - it.startMs) in 0L..maxLookbackMs }
            .takeLast(maxLines)
        if (candidates.isEmpty()) return emptyList()

        val selected = mutableListOf<BufferedLine>()
        var combinedChars = countJapaneseChars(currentSentence)
        var nextLineStart = currentPosMs
        for (i in candidates.lastIndex downTo 0) {
            val line = candidates[i]
            // Stop walking back across a long silence/scene change.
            if (nextLineStart > 0L && (nextLineStart - line.endMs) > maxGapMs) {
                break
            }
            selected.add(0, line)
            combinedChars += countJapaneseChars(line.text)
            nextLineStart = line.startMs
            if (combinedChars >= targetMinChars && selected.size >= 1) {
                break
            }
        }
        return selected
    }

    private fun buildContextSentence(prior: String, current: String, next: String): String =
        listOf(prior, current, next).map { it.trim() }.filter { it.isNotBlank() }.joinToString(" ")

    private fun showTransientLabel(label: String) {
        _lastAutoMinedLabel.value = label
        badgeClearJob?.cancel()
        badgeClearJob = scope.launch {
            delay(3800L)
            _lastAutoMinedLabel.value = null
        }
    }

    companion object {
        private const val COOLDOWN_MS = 2500L
        private const val CLIP_PAD_MS = 250L
        private const val MAX_BUFFER_LINES = 10
        private const val NEXT_LINE_PEEK_MS = 2400L
        private const val MAX_CONTEXT_LOOKBACK_MS = 35_000L
        private const val MAX_LINE_GAP_MS = 15_000L

        fun formatClipWindow(positionMs: Long): String {
            if (positionMs <= 0L) return ""
            val start = (positionMs - 1500L).coerceAtLeast(0L)
            val end = positionMs + 3000L
            return formatClipRange(start, end)
        }

        fun formatClipRange(startMs: Long, endMs: Long): String {
            if (endMs <= 0L) return ""
            return "${formatMs(startMs.coerceAtLeast(0L))}–${formatMs(endMs.coerceAtLeast(startMs))}"
        }

        private fun formatMs(ms: Long): String {
            val totalSec = ms / 1000L
            val min = totalSec / 60L
            val sec = totalSec % 60L
            return String.format(Locale.ROOT, "%02d:%02d", min, sec)
        }
    }
}
