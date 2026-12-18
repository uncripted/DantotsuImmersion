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

/**
 * Smart context-buffered hands-free auto-miner:
 * - Maintains a sliding ring buffer of prior subtitle lines (zero re-recording/looping).
 * - Automatically expands short sentences (< 10 chars or < 3 words) with prior 1-2 sentences
 *   (and peeks the next sentence briefly if still short) so every card has rich context.
 * - Filters out filler interjections ('さ', 'あー', etc.), respects conjugated lemmas in Anki,
 *   enforces configurable unknown-word grouping (1..N unknown words mined together), and
 *   filters ultra-rare words above the configured frequency threshold (e.g. > 50,000).
 */
class AutoMineController(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    private data class BufferedLine(
        val text: String,
        val positionMs: Long,
    )

    private data class PendingShortCandidate(
        val sentence: String,
        val priorContext: String,
        val positionMs: Long,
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

    fun onSubtitleLine(
        sentence: String,
        positionMs: Long,
        sourceTitle: String?,
        captureFrame: (onResult: (Bitmap?) -> Unit) -> Unit,
    ) {
        val clean = sentence.trim()
        if (clean.isEmpty() || clean == lastProcessedSentence) return
        lastProcessedSentence = clean

        // If a prior short sentence was waiting to peek the next line for extra context, flush it now!
        pendingShort?.let { pending ->
            pendingShort = null
            pending.job.cancel()
            val combined = buildContextSentence(pending.priorContext, pending.sentence, clean)
            scope.launch(Dispatchers.IO) {
                finalizeMineBatch(
                    contextSentence = combined,
                    positionMs = pending.positionMs,
                    sourceTitle = pending.sourceTitle,
                    screenshotPath = pending.screenshotPath,
                    targets = pending.unknownTargets,
                )
            }
        }

        // Snapshot prior lines BEFORE pushing current line into the buffer.
        val priorSnapshot = recentBuffer.toList()
        recentBuffer.addLast(BufferedLine(clean, positionMs))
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

                val contentTokens = JapaneseLookupEngine.tokenize(context, clean)
                    .filter { it.isWord && isAnnotatableContentWord(it.text) }
                if (contentTokens.isEmpty()) return@launch

                val famMap = store.resolveFamiliarityWithLemmas(contentTokens.map { it.text })
                val unknownTokens = contentTokens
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

                        val isShort = isTooShortForContext(clean, contentTokens.size)
                        val priorContext = if (isShort) selectPriorContext(priorSnapshot, positionMs) else ""

                        if (isShort && priorContext.isBlank()) {
                            // No recent prior line available — wait briefly to include the next line from the buffer.
                            val timeoutJob = scope.launch(Dispatchers.IO) {
                                delay(NEXT_LINE_PEEK_MS)
                                val stillPending = pendingShort
                                if (stillPending != null && stillPending.sentence == clean) {
                                    pendingShort = null
                                    finalizeMineBatch(
                                        contextSentence = clean,
                                        positionMs = positionMs,
                                        sourceTitle = sourceTitle,
                                        screenshotPath = shotPath,
                                        targets = qualifying,
                                    )
                                }
                            }
                            pendingShort = PendingShortCandidate(
                                sentence = clean,
                                priorContext = priorContext,
                                positionMs = positionMs,
                                sourceTitle = sourceTitle,
                                screenshotPath = shotPath,
                                unknownTargets = qualifying,
                                job = timeoutJob,
                            )
                        } else {
                            val richSentence = buildContextSentence(priorContext, clean, "")
                            finalizeMineBatch(
                                contextSentence = richSentence,
                                positionMs = positionMs,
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
        positionMs: Long,
        sourceTitle: String?,
        screenshotPath: String?,
        targets: List<Pair<SubtitleToken, LookupMatch>>,
    ) {
        if (targets.isEmpty()) return
        val store = AnkiKnownWordsStore.getInstance(context)
        val clipWindow = formatClipWindow(positionMs)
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

    private fun isTooShortForContext(sentence: String, contentWordCount: Int): Boolean {
        val jpChars = sentence.count {
            it in '\u3040'..'\u309F' || it in '\u30A0'..'\u30FF' || it in '\u4E00'..'\u9FFF'
        }
        return jpChars < 10 || contentWordCount < 3
    }

    private fun selectPriorContext(priorLines: List<BufferedLine>, currentPosMs: Long): String {
        if (priorLines.isEmpty()) return ""
        // Pull up to 2 recent lines within the last 12 seconds so context stays strictly relevant.
        val recent = priorLines
            .filter { currentPosMs <= 0L || (currentPosMs - it.positionMs) in 0L..12_000L }
            .takeLast(2)
        if (recent.isEmpty()) return ""
        val last = recent.last().text
        return if (last.length < 14 && recent.size >= 2) {
            "${recent[recent.size - 2].text} $last"
        } else {
            last
        }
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
        private const val MAX_BUFFER_LINES = 4
        private const val NEXT_LINE_PEEK_MS = 2400L

        fun formatClipWindow(positionMs: Long): String {
            if (positionMs <= 0L) return ""
            val start = (positionMs - 1500L).coerceAtLeast(0L)
            val end = positionMs + 3000L
            return "${formatMs(start)}–${formatMs(end)}"
        }

        private fun formatMs(ms: Long): String {
            val totalSec = ms / 1000L
            val min = totalSec / 60L
            val sec = totalSec % 60L
            return String.format(Locale.ROOT, "%02d:%02d", min, sec)
        }
    }
}
