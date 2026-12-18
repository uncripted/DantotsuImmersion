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
 * Hands-free asbplayer-style auto-miner.
 * Watches live subtitles during playback, detects unknown Japanese words against AnkiKnownWordsStore,
 * captures a screenshot + clip timestamp + Gemini sentence translation, and exports to Anki silently.
 */
class AutoMineController(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    private val _lastAutoMinedLabel = MutableStateFlow<String?>(null)
    val lastAutoMinedLabel: StateFlow<String?> = _lastAutoMinedLabel.asStateFlow()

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
        if (!PrefManager.getVal<Boolean>(PrefName.ImmersionAnnotationsEnabled) ||
            !PrefManager.getVal<Boolean>(PrefName.ImmersionAutoMineEnabled)
        ) return

        val now = System.currentTimeMillis()
        if (now - lastMineTimestampMs < COOLDOWN_MS) return
        lastProcessedSentence = clean

        scope.launch(Dispatchers.IO) {
            try {
                val store = AnkiKnownWordsStore.getInstance(context)
                val tokens = JapaneseLookupEngine.tokenize(context, clean)
                    .filter { it.isWord && isAnnotatableContentWord(it.text) }
                if (tokens.isEmpty()) return@launch

                val famMap = store.getFamiliarityBatch(tokens.map { it.text })
                val unknownToken = tokens.firstOrNull { (famMap[it.text] ?: WordFamiliarity.UNKNOWN) == WordFamiliarity.UNKNOWN }
                    ?: return@launch

                // Look up dictionary definition first; skip tokens that aren't real dictionary words.
                val matches = JapaneseLookupEngine.lookupTokenOrOffset(
                    context,
                    clean,
                    unknownToken.start,
                    unknownToken.end,
                )
                val best = matches.firstOrNull() ?: return@launch

                // Double-check base dictionary headword isn't already known or mined.
                if (store.getFamiliarity(best.term) != WordFamiliarity.UNKNOWN) {
                    store.setFamiliarity(unknownToken.text, store.getFamiliarity(best.term))
                    return@launch
                }

                lastMineTimestampMs = System.currentTimeMillis()
                val clipWindow = formatClipWindow(positionMs)
                val translation = if (GeminiTranslator.isConfigured()) {
                    GeminiTranslator.translateSentence(clean, best.term)
                } else null

                captureFrame { frame ->
                    scope.launch(Dispatchers.IO) {
                        val shotPath = if (frame != null) {
                            try {
                                AnkiDroidExporter.saveScreenshot(context, frame)
                            } finally {
                                frame.recycle()
                            }
                        } else null

                        val card = MinedCard(
                            expression = best.term,
                            reading = best.reading,
                            meaning = best.glossaries.take(4).joinToString("; "),
                            sentence = clean,
                            sentenceTranslation = translation,
                            sourceTitle = sourceTitle,
                            clipWindow = clipWindow,
                            screenshotPath = shotPath,
                        )
                        AnkiDroidExporter.export(context, card, allowInteractiveFallback = false)
                        if (unknownToken.text != best.term) {
                            store.setFamiliarity(unknownToken.text, WordFamiliarity.MINED)
                        }
                        showTransientLabel("Auto-mined: ${best.term}")
                    }
                }
            } catch (e: Exception) {
                Logger.log("AutoMineController: auto-mine skipped (${e.message})")
            }
        }
    }

    private fun showTransientLabel(label: String) {
        _lastAutoMinedLabel.value = label
        badgeClearJob?.cancel()
        badgeClearJob = scope.launch {
            delay(3500L)
            _lastAutoMinedLabel.value = null
        }
    }

    companion object {
        private const val COOLDOWN_MS = 2500L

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
