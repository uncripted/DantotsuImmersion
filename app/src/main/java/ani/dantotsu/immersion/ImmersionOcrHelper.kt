package ani.dantotsu.immersion

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import ani.dantotsu.settings.saving.PrefManager
import ani.dantotsu.settings.saving.PrefName
import ani.dantotsu.util.Logger
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class OcrTextBlock(
    val text: String,
    val boundingBox: Rect,
)

data class OcrCharBox(
    val charIndex: Int,
    val rect: Rect,
)

data class MangaFuriganaSpan(
    val reading: String,
    val boundingBox: Rect,
    val anchorCharIndex: Int = 0,
)

data class MangaOcrBubble(
    val mainText: String,
    val boundingBox: Rect,
    val isVertical: Boolean,
    val charBoxes: List<OcrCharBox>,
    val furigana: List<MangaFuriganaSpan> = emptyList(),
)

/**
 * On-device Japanese OCR helper backed by ML Kit Japanese Text Recognition.
 * Provides layout-aware manga speech-bubble reconstruction (vertical top-down RTL and
 * horizontal LTR top-down) with furigana detection/separation so ruby kana never corrupts
 * main-text tokenization while remaining separately lookupable as normal words.
 */
object ImmersionOcrHelper {

    private val recognizer by lazy {
        TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
    }

    suspend fun recognizeBlocks(bitmap: Bitmap): List<OcrTextBlock> = suspendCancellableCoroutine { cont ->
        val image = InputImage.fromBitmap(bitmap, 0)
        recognizer.process(image)
            .addOnSuccessListener { visionText ->
                val blocks = visionText.textBlocks.mapNotNull { block ->
                    val rect = block.boundingBox ?: return@mapNotNull null
                    val cleaned = block.text.replace("\n", "").trim()
                    if (cleaned.isEmpty()) return@mapNotNull null
                    OcrTextBlock(text = cleaned, boundingBox = rect)
                }
                if (cont.isActive) cont.resume(blocks)
            }
            .addOnFailureListener {
                if (cont.isActive) cont.resume(emptyList())
            }
    }

    /**
     * Layout-aware & furigana-aware manga page OCR.
     * Reconstructs Japanese speech bubbles in proper manga reading order (vertical columns
     * top-to-bottom, right-to-left; horizontal lines left-to-right, top-to-bottom), filters
     * ruby furigana out of [MangaOcrBubble.mainText] when [filterFurigana] is true, and keeps
     * every furigana span separately tappable in [MangaOcrBubble.furigana].
     */
    suspend fun recognizeMangaPage(
        bitmap: Bitmap,
        filterFurigana: Boolean = true,
        forceVertical: Boolean? = null,
        singleBubble: Boolean = false,
    ): List<MangaOcrBubble> = suspendCancellableCoroutine { cont ->
        val image = InputImage.fromBitmap(bitmap, 0)
        recognizer.process(image)
            .addOnSuccessListener { visionText ->
                val bubbles = buildLayoutAwareBubbles(visionText, filterFurigana, forceVertical, singleBubble)
                if (cont.isActive) cont.resume(bubbles)
            }
            .addOnFailureListener {
                if (cont.isActive) cont.resume(emptyList())
            }
    }

    /** Katakana that ML Kit returns for the kanji of the same shape. */
    private val KANJI_LOOKALIKE_KANA = mapOf(
        'カ' to '力', 'ロ' to '口', 'エ' to '工', 'ニ' to '二', 'ハ' to '八', 'タ' to '夕', 'ト' to '卜',
    )

    /** The lookalikes common enough as kanji to fix without a ruby to confirm them. */
    private val UNRUBIED_LOOKALIKE_FIXES = mapOf('カ' to '力', 'ロ' to '口', 'エ' to '工', 'ニ' to '二')

    const val ENGINE_MLKIT_FAST = 0
    const val ENGINE_ENHANCED_CROP = 1
    const val ENGINE_GEMINI_FLASH = 2
    const val ENGINE_GEMINI_FLASH_LITE = 3
    const val ENGINE_GOOGLE_LENS = 4

    /**
     * Refines a tapped manga speech bubble using the user's selected [PrefName.ImmersionMangaOcrEngine]:
     * - [ENGINE_MLKIT_FAST]: returns [bubble.mainText] immediately.
     * - [ENGINE_ENHANCED_CROP]: crops the bubble, upscales 2.5x with grayscale contrast cleanup,
     *   re-runs ML Kit on the clean zoomed crop, and applies offline furigana+dictionary kanji typo correction.
     * - [ENGINE_GEMINI_FLASH] / [ENGINE_GEMINI_FLASH_LITE]: sends ONLY the tiny cropped bubble
     *   to Gemini Vision for near-100% accuracy, falling back to [ENGINE_ENHANCED_CROP] if offline/unconfigured.
     */
    suspend fun refineMangaBubble(
        context: Context,
        pageBitmap: Bitmap,
        bubble: MangaOcrBubble,
        filterFurigana: Boolean = true,
        engine: Int = PrefManager.getVal(PrefName.ImmersionMangaOcrEngine),
    ): String = withContext(Dispatchers.IO) {
        if (engine == ENGINE_MLKIT_FAST || pageBitmap.isRecycled) {
            return@withContext bubble.mainText
        }

        val padX = (bubble.boundingBox.width() * 0.14f).toInt().coerceIn(14, 48)
        val padY = (bubble.boundingBox.height() * 0.14f).toInt().coerceIn(14, 48)
        val left = (bubble.boundingBox.left - padX).coerceIn(0, (pageBitmap.width - 1).coerceAtLeast(0))
        val top = (bubble.boundingBox.top - padY).coerceIn(0, (pageBitmap.height - 1).coerceAtLeast(0))
        val right = (bubble.boundingBox.right + padX).coerceIn(left + 1, pageBitmap.width)
        val bottom = (bubble.boundingBox.bottom + padY).coerceIn(top + 1, pageBitmap.height)

        val rawCrop = runCatching {
            Bitmap.createBitmap(pageBitmap, left, top, (right - left).coerceAtLeast(1), (bottom - top).coerceAtLeast(1))
        }.getOrNull() ?: return@withContext bubble.mainText

        try {
            // Google Lens on the cropped bubble. Lens's own text order is not used: its line boxes
            // go through the same manga layout code as ML Kit (columns right-to-left, furigana
            // split off by size), so vertical bubbles and ruby are handled the same way.
            if (engine == ENGINE_GOOGLE_LENS) {
                val lensInput = buildEnhancedOcrCrop(rawCrop, minShortSide = 480, maxLongSide = 1600, contrast = 1f, grayscale = false)
                try {
                    val lines = GoogleLensOcr.recognize(lensInput)
                    lines?.forEach { l ->
                        Logger.log("MangaOCR: Lens line '${l.text}' ${l.rect.toShortString()} words=${l.words.joinToString("|") { "${it.text}${it.rect.toShortString()}" }}")
                    }
                    val lensBubble = lines?.let { bubbleFromLensLines(it, filterFurigana, bubble.isVertical) }
                    val lensText = lensBubble?.let { correctWithAnchoredFurigana(context, it) }?.trim().orEmpty()
                    if (lensText.isNotEmpty()) {
                        Logger.log("MangaOCR: Google Lens refined '${bubble.mainText}' -> '$lensText'")
                        return@withContext lensText
                    }
                    Logger.log("MangaOCR: Google Lens returned nothing, using Enhanced Crop")
                } finally {
                    if (lensInput !== rawCrop) lensInput.recycle()
                }
            }

            // Option 2: Gemini Vision on the tiny cropped speech bubble
            if (engine == ENGINE_GEMINI_FLASH || engine == ENGINE_GEMINI_FLASH_LITE) {
                if (GeminiTranslator.hasApiKey()) {
                    val model = if (engine == ENGINE_GEMINI_FLASH_LITE) {
                        GeminiTranslator.MODEL_FLASH_LITE
                    } else {
                        GeminiTranslator.MODEL_FLASH
                    }
                    val geminiText = GeminiTranslator.ocrImage(rawCrop, isMangaBubble = true, model = model)
                    if (!geminiText.isNullOrBlank()) {
                        Logger.log("MangaOCR: Gemini ($model) refined '${bubble.mainText}' -> '$geminiText'")
                        return@withContext geminiText
                    }
                }
            }

            // Option 1: upscale + mild contrast cleanup + ML Kit (preserving bubble orientation) + furigana kanji fix.
            // Scale from the glyph size rather than the crop size: ML Kit misreads dense kanji below
            // about 40px, and on a full page they are often only 20px, so aim for ~56px glyphs.
            val glyphSide = bubble.charBoxes
                .map { min(it.rect.width(), it.rect.height()) }
                .filter { it > 0 }
                .sorted()
                .let { if (it.isEmpty()) 0 else it[it.size / 2] }
            val glyphScale = if (glyphSide > 0) (56f / glyphSide).coerceIn(1f, 3f) else 1f
            val minShort = max(360, (min(rawCrop.width, rawCrop.height) * glyphScale).toInt())
            val enhanced = buildEnhancedOcrCrop(rawCrop, minShortSide = minShort, maxLongSide = 1600, contrast = 1.10f, grayscale = false)
            try {
                val cropBubbles = recognizeMangaPage(
                    enhanced, filterFurigana, forceVertical = bubble.isVertical, singleBubble = true,
                )
                val cropText = cropBubbles.joinToString("") { it.mainText }.trim()
                val combinedFurigana = (bubble.furigana.map { it.reading } +
                    cropBubbles.flatMap { b -> b.furigana.map { it.reading } }).distinct()

                val origFixed = correctKanjiWithFurigana(context, correctWithAnchoredFurigana(context, bubble), combinedFurigana)
                val cropFixed = if (cropText.isNotBlank()) {
                    // Each crop bubble carries its own ruby anchors, so fix those first as well.
                    val anchored = cropBubbles.joinToString("") { correctWithAnchoredFurigana(context, it) }.trim()
                    correctKanjiWithFurigana(context, anchored, combinedFurigana)
                } else ""

                // Only replace the original reading if the crop reading is substantially cleaner
                // (higher multi-character dictionary word score, no stray OCR garbage, similar length).
                // A ruby reading left in the main text (おれたち read as a column instead of as the
                // ruby of 俺達) is a known word but wrong text, so it costs instead of scoring.
                val origScore = scoreJapaneseReadability(context, origFixed, combinedFurigana)
                val cropScore = if (cropFixed.isNotBlank()) scoreJapaneseReadability(context, cropFixed, combinedFurigana) else Int.MIN_VALUE
                // The zoomed crop often finds a column the full-page pass dropped (a whole 俺達が
                // column, or a short もっと), so a longer crop reading may win when it also scores
                // higher; a shorter one must score clearly higher, since it may have lost text.
                val lenRatio = if (origFixed.isEmpty()) Float.MAX_VALUE else cropFixed.length.toFloat() / origFixed.length
                val best = when {
                    cropFixed.isBlank() -> origFixed
                    lenRatio in 0.85f..1.15f && cropScore >= origScore + 12 -> cropFixed
                    lenRatio > 1.15f && lenRatio <= 1.8f && cropScore > origScore -> cropFixed
                    else -> origFixed
                }
                Logger.log("MangaOCR: refine page='${bubble.mainText}' crop='$cropText' -> '$best' (origScore=$origScore, cropScore=$cropScore)")

                if (best != bubble.mainText) {
                    Logger.log("MangaOCR: Enhanced crop refined '${bubble.mainText}' -> '$best' (rubies=$combinedFurigana, origScore=$origScore, cropScore=$cropScore)")
                }
                best
            } finally {
                if (enhanced !== rawCrop) enhanced.recycle()
            }
        } finally {
            if (rawCrop !== pageBitmap) rawCrop.recycle()
        }
    }

    /**
     * Crops the bottom 32% of a video frame (typical subtitle band) and runs Japanese OCR using
     * the user's selected [PrefName.ImmersionSubtitleOcrEngine] (Standard ML Kit, Enhanced Crop,
     * Gemini 3.8 Flash Vision, or Gemini 3.5 Flash-Lite Vision with automatic local fallback).
     */
    suspend fun recognizeSubtitleBand(
        frame: Bitmap,
        engine: Int = PrefManager.getVal(PrefName.ImmersionSubtitleOcrEngine),
    ): String = withContext(Dispatchers.IO) {
        val top = (frame.height * 0.66f).toInt().coerceIn(0, (frame.height - 1).coerceAtLeast(0))
        val height = (frame.height - top).coerceAtLeast(1)
        val cropped = Bitmap.createBitmap(frame, 0, top, frame.width, height)
        try {
            if (engine == ENGINE_GEMINI_FLASH || engine == ENGINE_GEMINI_FLASH_LITE) {
                if (GeminiTranslator.hasApiKey()) {
                    val model = if (engine == ENGINE_GEMINI_FLASH_LITE) {
                        GeminiTranslator.MODEL_FLASH_LITE
                    } else {
                        GeminiTranslator.MODEL_FLASH
                    }
                    val geminiText = GeminiTranslator.ocrImage(cropped, isMangaBubble = false, model = model)
                    if (!geminiText.isNullOrBlank()) {
                        Logger.log("SubtitleOCR: Gemini ($model) -> '$geminiText'")
                        return@withContext geminiText
                    }
                }
            }

            if (engine == ENGINE_GOOGLE_LENS) {
                val lensText = GoogleLensOcr.recognize(cropped)
                    ?.sortedBy { it.rect.top }
                    ?.joinToString(" ") { it.text }
                    ?.trim()
                if (!lensText.isNullOrBlank()) {
                    Logger.log("SubtitleOCR: Google Lens -> '$lensText'")
                    return@withContext lensText
                }
            }

            if (engine == ENGINE_MLKIT_FAST) {
                return@withContext recognizeBlocks(cropped).joinToString(" ") { it.text }.trim()
            }

            // Enhanced subtitle band crop: 2x upscale + mild contrast boost for crisp anime sub strokes
            val enhanced = buildEnhancedOcrCrop(cropped, minShortSide = 360, maxLongSide = 1920, contrast = 1.25f, grayscale = false)
            try {
                recognizeBlocks(enhanced).joinToString(" ") { it.text }.trim()
            } finally {
                if (enhanced !== cropped) enhanced.recycle()
            }
        } finally {
            if (cropped !== frame) cropped.recycle()
        }
    }

    /**
     * Upscales small crops and applies contrast (+ optional grayscale) so dense Japanese kanji
     * strokes stand out cleanly from manga screentones or low-res video frames.
     */
    private fun buildEnhancedOcrCrop(
        src: Bitmap,
        minShortSide: Int,
        maxLongSide: Int,
        contrast: Float,
        grayscale: Boolean,
    ): Bitmap {
        val shortSide = min(src.width, src.height).coerceAtLeast(1)
        val longSide = max(src.width, src.height).coerceAtLeast(1)
        val desiredScale = (minShortSide.toFloat() / shortSide.toFloat()).coerceIn(1f, 3.0f)
        val maxScale = (maxLongSide.toFloat() / longSide.toFloat()).coerceAtLeast(1f)
        val scale = min(desiredScale, maxScale)

        val outW = (src.width * scale).toInt().coerceAtLeast(1)
        val outH = (src.height * scale).toInt().coerceAtLeast(1)

        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val cm = ColorMatrix()
        if (grayscale) {
            cm.setSaturation(0f)
        }
        val translate = (-0.5f * contrast + 0.5f) * 255f
        val contrastMatrix = ColorMatrix(
            floatArrayOf(
                contrast, 0f, 0f, 0f, translate,
                0f, contrast, 0f, 0f, translate,
                0f, 0f, contrast, 0f, translate,
                0f, 0f, 0f, 1f, 0f,
            )
        )
        cm.postConcat(contrastMatrix)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(cm)
        }
        canvas.drawBitmap(src, null, Rect(0, 0, outW, outH), paint)
        return out
    }

    /**
     * Offline furigana- & dictionary-guided kanji typo fixer:
     * When ML Kit misreads a kanji inside a compound (e.g. `悪滝` instead of `悪魔`) while the
     * bubble has a matching furigana reading (`あくま`), looks up `あくま` in the user's offline
     * Yomitan dictionary and replaces the invalid kanji compound with the valid dictionary word
     * when they share the same length and differ by only 1 character.
     */
    private fun correctKanjiWithFurigana(
        context: Context,
        text: String,
        furiganaReadings: List<String>,
    ): String {
        if (text.isBlank() || furiganaReadings.isEmpty()) return text
        val store = runCatching { YomitanDictionaryStore.getInstance(context) }.getOrNull() ?: return text
        if (!store.hasEnabledDictionaries()) return text

        var result = text
        val kanjiRunRegex = Regex("""[\u4E00-\u9FFF々ヶ]{2,4}""")
        val runs = kanjiRunRegex.findAll(result).map { it.value }.distinct().toList()
        if (runs.isEmpty()) return result

        for (run in runs) {
            // Skip valid dictionary words
            if (store.lookupExact(listOf(run), limit = 1).isNotEmpty()) continue

            // Search furigana readings for a same-length kanji word at edit distance 1
            var bestReplacement: String? = null
            for (reading in furiganaReadings) {
                if (reading.length < 2) continue
                val candidates = store.lookupExact(listOf(reading), limit = 15)
                val match = candidates.firstOrNull { entry ->
                    val term = entry.term
                    term.length == run.length &&
                        term.all { ch -> ch in '\u4E00'..'\u9FFF' || ch == '々' || ch == 'ヶ' } &&
                        hammingDistance(term, run) == 1
                }
                if (match != null) {
                    bestReplacement = match.term
                    break
                }
            }
            if (bestReplacement != null) {
                result = result.replace(run, bestReplacement)
            }
        }
        return result
    }

    /**
     * Scores a Japanese OCR candidate by how many of its characters form real dictionary words
     * (penalizing garbled non-dictionary kanji compounds), so enhanced-crop re-OCR never downgrades
     * a clean full-page recognition.
     */
    private fun scoreJapaneseReadability(
        context: Context,
        text: String,
        rubyReadings: List<String> = emptyList(),
    ): Int {
        if (text.isBlank()) return Int.MIN_VALUE / 2
        val store = runCatching { YomitanDictionaryStore.getInstance(context) }.getOrNull()
        val tokens = JapaneseLookupEngine.tokenize(context, text)
        val leakedRubies = rubyReadings.filter { it.length >= 2 }.toSet()
        var score = 0
        for (tok in tokens) {
            if (!tok.isWord) {
                // Penalize stray ASCII / OCR noise punctuation like ':', ';', '.', ','
                if (tok.text.any { it in ":;.,|/\\@#\$%^&*" }) score -= 12
                continue
            }
            val len = tok.text.length
            if (tok.text in leakedRubies) {
                score -= len * len * 6
                continue
            }
            val hasKanji = tok.text.any { it in '\u4E00'..'\u9FFF' }
            if (store != null && store.hasEnabledDictionaries()) {
                val found = store.lookupExact(listOf(tok.text), limit = 1).isNotEmpty()
                score += when {
                    found && len >= 2 -> len * len * 6
                    found -> 2
                    hasKanji && len >= 2 -> -10
                    else -> -2
                }
            } else {
                score += if (len >= 2) len * len * 3 else 1
            }
        }
        return score
    }

    /**
     * Uses each furigana span's anchor (the main character the ruby sits beside) to fix the kanji
     * it annotates, including single kanji that [correctKanjiWithFurigana] skips: ML Kit reading
     * 力 as 方 beside the ruby ちから gives 方, a valid word that only the ruby can show is wrong.
     * The kanji run around the anchor is kept when some part of it holding the anchor already has
     * the ruby as a dictionary reading. Otherwise the part is replaced by the highest-scored
     * all-kanji dictionary term with that reading and the same length, differing in at most half
     * its characters (one for one or two kanji).
     */
    private fun correctWithAnchoredFurigana(context: Context, bubble: MangaOcrBubble): String {
        val text = bubble.mainText
        if (text.isBlank() || bubble.furigana.isEmpty()) return text
        val store = runCatching { YomitanDictionaryStore.getInstance(context) }.getOrNull() ?: return text
        if (!runCatching { store.hasEnabledDictionaries() }.getOrDefault(false)) return text

        fun isKanji(c: Char) = c in '一'..'鿿' || c in '㐀'..'䶿' || c == '々' || c == 'ヶ'
        // Kana that ML Kit returns for kanji of the same shape (力 -> カ, 口 -> ロ). They count as
        // part of a kanji run here so the ruby beside them can still correct them.
        fun isKanjiLike(c: Char) = isKanji(c) || c in KANJI_LOOKALIKE_KANA
        fun isHiragana(c: Char) = c in 'ぁ'..'ゖ'
        fun lookup(term: String) =
            runCatching { store.lookupExact(listOf(term), limit = 30) }.getOrDefault(emptyList())

        val chars = text.toCharArray()
        for (span in bubble.furigana) {
            val reading = span.reading
            if (reading.length < 2 || !isPureKanaRuby(reading)) continue
            // The anchor is the nearest main character; step to an adjacent kanji when it is kana.
            var anchor = span.anchorCharIndex.coerceIn(0, chars.size - 1)
            if (!isKanjiLike(chars[anchor])) {
                anchor = listOf(anchor - 1, anchor + 1).firstOrNull { it in chars.indices && isKanjiLike(chars[it]) } ?: continue
            }
            var runStart = anchor
            while (runStart > 0 && isKanjiLike(chars[runStart - 1])) runStart--
            var runEnd = anchor + 1
            while (runEnd < chars.size && isKanjiLike(chars[runEnd])) runEnd++

            // Every part of the run that holds the anchor, longest first.
            val parts = (runEnd - runStart downTo 1).flatMap { len ->
                (max(runStart, anchor - len + 1)..min(anchor, runEnd - len)).map { s -> s to len }
            }

            // Ruby covers only the kanji, so a verb or adjective needs its kana ending added to
            // match the dictionary: のぞ over 望 before む is the reading のぞむ of 望む.
            fun okuriganaAfter(end: Int): List<String> {
                val out = mutableListOf("")
                var i = end
                while (i < chars.size && i < end + 3 && isHiragana(chars[i])) {
                    out.add(String(chars, end, i - end + 1))
                    i++
                }
                // The text shows a conjugated form (払わねえ) and the dictionary only the plain form
                // (払う): try the plain endings the first kana can come from.
                val next = chars.getOrNull(end)
                if (next != null && isHiragana(next)) {
                    uRowOf(next)?.let { out.add(it.toString()) }
                    out.add("る"); out.add("い"); out.add("う")
                    // Sound changes: 払った / 待った (う, つ, る), 読んだ (む, ぬ, ぶ).
                    if (next == 'っ') out.add("つ")
                    if (next == 'ん') { out.add("む"); out.add("ぬ"); out.add("ぶ") }
                }
                return out.distinct()
            }

            // Small ruby kana often lose their voicing mark (のぞ read as のそ), so the ruby as read
            // is tried first, then with one mark restored.
            val readings = rubyReadingVariants(reading)

            fun matchesRuby(s: Int, len: Int): Boolean {
                val part = String(chars, s, len)
                if (part.any { it in KANJI_LOOKALIKE_KANA }) return false
                return okuriganaAfter(s + len).any { okuri ->
                    lookup(part + okuri).any { e -> e.term == part + okuri && readings.any { e.reading == it + okuri } }
                }
            }
            if (parts.any { (s, len) -> matchesRuby(s, len) }) continue

            // A run that is already a real compound (今月) was read correctly; a ruby that does not
            // fit it belongs to other text, so it must not rewrite part of it (今月 -> 腹月).
            val wholeRun = String(chars, runStart, runEnd - runStart)
            if (wholeRun.length >= 2 && wholeRun.none { it in KANJI_LOOKALIKE_KANA } &&
                lookup(wholeRun).any { it.term == wholeRun }
            ) continue

            // The anchor is only the nearest character, so a ruby can land one column off (かせ
            // over 稼 anchoring on 強 beside it). When a kanji close by already carries this ruby,
            // the ruby is that kanji's and nothing here is wrong.
            val nearby = (max(0, runStart - 6) until min(chars.size, runEnd + 6))
                .filter { it !in runStart until runEnd && isKanji(chars[it]) }
            if (nearby.any { i -> (1..3).any { len -> i + len <= chars.size && (i until i + len).all { isKanji(chars[it]) } && matchesRuby(i, len) } }) {
                continue
            }

            fixRun@ for ((s, len) in parts) {
                val part = String(chars, s, len)
                val maxDiff = max(1, len / 2)
                for (r in readings) {
                    for (okuri in okuriganaAfter(s + len)) {
                        val match = lookup(r + okuri)
                            .filter { it.reading == r + okuri && it.term.endsWith(okuri) }
                            .map { it.term.dropLast(okuri.length) }
                            .firstOrNull { k ->
                                k.length == len && k.all(::isKanji) && hammingDistance(k, part) <= maxDiff
                            } ?: continue
                        Logger.log("MangaOCR: ruby '$reading' fixed '$part$okuri' -> '$match$okuri'")
                        match.toCharArray().copyInto(chars, s)
                        break@fixRun
                    }
                }
            }
        }
        // A lone kanji-shaped katakana between kanji, or before の/が/を and similar, with no ruby to
        // check against is still almost always the kanji (悪魔のカ -> 悪魔の力).
        for (i in chars.indices) {
            val kanji = UNRUBIED_LOOKALIKE_FIXES[chars[i]] ?: continue
            val prev = chars.getOrNull(i - 1)
            val next = chars.getOrNull(i + 1)
            val prevKatakana = prev != null && prev in 'ァ'..'ヺ'
            val nextKatakana = next != null && (next in 'ァ'..'ヺ' || next == 'ー')
            if (prevKatakana || nextKatakana) continue
            val nearKanji = (prev != null && isKanji(prev)) || (next != null && isKanji(next)) ||
                prev == 'の' || prev == 'な'
            if (nearKanji) chars[i] = kanji
        }
        return String(chars)
    }

    /** The う-row kana of the same row as [c] (わ -> う, か -> く, ま -> む), the godan dictionary ending. */
    private fun uRowOf(c: Char): Char? {
        val rows = listOf("わいうえお", "かきくけこ", "がぎぐげご", "さしすせそ", "たちつてと", "なにぬねの", "ばびぶべぼ", "まみむめも", "らりるれろ")
        for (row in rows) if (c in row) return row[2]
        return null
    }

    /** The ruby as read, then each version with one voicing mark added (のそ -> のぞ, はん -> ばん, ぱん). */
    private fun rubyReadingVariants(reading: String): List<String> {
        val out = linkedSetOf(reading)
        for (i in reading.indices) {
            val c = reading[i]
            val voiced = mutableListOf<Char>()
            if (c in "かきくけこさしすせそたちつてとはひふへほカキクケコサシスセソタチツテトハヒフヘホ") voiced.add(c + 1)
            if (c in "はひふへほハヒフヘホ") voiced.add(c + 2)
            for (v in voiced) out.add(reading.substring(0, i) + v + reading.substring(i + 1))
        }
        return out.toList()
    }

    private fun hammingDistance(a: String, b: String): Int {
        if (a.length != b.length) return Int.MAX_VALUE
        var diff = 0
        for (i in a.indices) {
            if (a[i] != b[i]) diff++
        }
        return diff
    }

    private data class RawGlyph(
        val ch: Char,
        val rect: Rect,
    )

    private data class RawLine(
        val text: String,
        val rect: Rect,
        val glyphs: List<RawGlyph>,
    )

    private fun buildLayoutAwareBubbles(
        visionText: Text,
        filterFurigana: Boolean,
        forceVertical: Boolean? = null,
        singleBubble: Boolean = false,
    ): List<MangaOcrBubble> {
        val rawLines = mutableListOf<RawLine>()
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val rect = line.boundingBox ?: continue
                val cleanText = line.text.filterNot { it.isWhitespace() }
                if (cleanText.isEmpty()) continue
                val glyphs = extractGlyphs(line, rect)
                if (glyphs.isEmpty()) continue
                rawLines.add(RawLine(text = cleanText, rect = rect, glyphs = glyphs))
            }
        }
        if (rawLines.isEmpty()) return emptyList()

        // A tapped-bubble crop holds one bubble: keep all its columns together so they are read
        // in order, instead of splitting them into clusters and joining those by length.
        val clusters = if (singleBubble) listOf(rawLines) else clusterLinesIntoBubbles(rawLines)
        return clusters.mapNotNull { cluster ->
            assembleBubble(cluster, filterFurigana, forceVertical)
        }
    }

    private fun extractGlyphs(line: Text.Line, lineRect: Rect): List<RawGlyph> {
        val out = mutableListOf<RawGlyph>()
        val isLineVertical = lineRect.height() > lineRect.width() * 1.15f

        for (element in line.elements) {
            val symbols = element.symbols
            if (symbols.isNotEmpty()) {
                for (sym in symbols) {
                    val sText = sym.text.filterNot { it.isWhitespace() }
                    val sRect = sym.boundingBox ?: element.boundingBox ?: lineRect
                    if (sText.isEmpty()) continue
                    if (sText.length == 1) {
                        out.add(RawGlyph(sText[0], sRect))
                    } else {
                        appendInterpolatedGlyphs(out, sText, sRect, isLineVertical)
                    }
                }
            } else {
                val eText = element.text.filterNot { it.isWhitespace() }
                val eRect = element.boundingBox ?: lineRect
                if (eText.isNotEmpty()) {
                    appendInterpolatedGlyphs(out, eText, eRect, isLineVertical)
                }
            }
        }
        if (out.isEmpty()) {
            val clean = line.text.filterNot { it.isWhitespace() }
            appendInterpolatedGlyphs(out, clean, lineRect, isLineVertical)
        }
        return out
    }

    private fun appendInterpolatedGlyphs(
        out: MutableList<RawGlyph>,
        text: String,
        rect: Rect,
        vertical: Boolean,
    ) {
        val n = text.length
        if (n == 0) return
        if (n == 1) {
            out.add(RawGlyph(text[0], Rect(rect)))
            return
        }
        for (i in 0 until n) {
            val sub = if (vertical) {
                val top = rect.top + (rect.height() * i) / n
                val bottom = rect.top + (rect.height() * (i + 1)) / n
                Rect(rect.left, top, rect.right, max(top + 1, bottom))
            } else {
                val left = rect.left + (rect.width() * i) / n
                val right = rect.left + (rect.width() * (i + 1)) / n
                Rect(left, rect.top, max(left + 1, right), rect.bottom)
            }
            out.add(RawGlyph(text[i], sub))
        }
    }

    /**
     * Groups ML Kit lines into speech-bubble clusters by spatial proximity so separate bubbles
     * never concatenate into one sentence while adjacent columns + their furigana stay together.
     */
    private fun clusterLinesIntoBubbles(lines: List<RawLine>): List<List<RawLine>> {
        val n = lines.size
        if (n <= 1) return listOf(lines)

        // Median character thickness across page gives a resolution-independent proximity scale.
        val charSizes = lines.map { line ->
            val shortSide = min(line.rect.width(), line.rect.height()).coerceAtLeast(8)
            shortSide
        }.sorted()
        val medianChar = charSizes[charSizes.size / 2].toFloat().coerceAtLeast(14f)

        val visited = BooleanArray(n)
        val clusters = mutableListOf<List<RawLine>>()

        for (i in 0 until n) {
            if (visited[i]) continue
            val queue = ArrayDeque<Int>()
            val group = mutableListOf<RawLine>()
            visited[i] = true
            queue.add(i)

            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                val a = lines[cur]
                group.add(a)
                val aThick = min(a.rect.width(), a.rect.height()).coerceAtLeast(10).toFloat()

                for (j in 0 until n) {
                    if (visited[j]) continue
                    val b = lines[j]
                    val bThick = min(b.rect.width(), b.rect.height()).coerceAtLeast(10).toFloat()
                    val refScale = max(medianChar, max(aThick, bThick))

                    val dx = rectGap(a.rect.left, a.rect.right, b.rect.left, b.rect.right)
                    val dy = rectGap(a.rect.top, a.rect.bottom, b.rect.top, b.rect.bottom)

                    // Vertical columns sit close horizontally and overlap vertically;
                    // horizontal lines sit close vertically and overlap horizontally.
                    val closeHorizontalNeighbor = dx <= refScale * 1.45f && dy <= refScale * 0.9f
                    val closeVerticalNeighbor = dy <= refScale * 1.45f && dx <= refScale * 0.9f
                    if (closeHorizontalNeighbor || closeVerticalNeighbor) {
                        visited[j] = true
                        queue.add(j)
                    }
                }
            }
            clusters.add(group)
        }
        return clusters
    }

    private fun rectGap(aStart: Int, aEnd: Int, bStart: Int, bEnd: Int): Float {
        return when {
            aEnd < bStart -> (bStart - aEnd).toFloat()
            bEnd < aStart -> (aStart - bEnd).toFloat()
            else -> 0f
        }
    }

    private fun assembleBubble(
        cluster: List<RawLine>,
        filterFurigana: Boolean,
        forceVertical: Boolean? = null,
    ): MangaOcrBubble? {
        if (cluster.isEmpty()) return null

        val isVertical = forceVertical ?: detectVerticalLayout(cluster)

        // Separate furigana ruby lines from main text lines when enabled.
        val mainLines: List<RawLine>
        val furiganaLines: List<RawLine>

        if (filterFurigana && cluster.size >= 2) {
            val (main, furi) = splitFuriganaLines(cluster, isVertical)
            mainLines = if (main.isNotEmpty()) main else cluster
            furiganaLines = if (main.isNotEmpty()) furi else emptyList()
        } else {
            mainLines = cluster
            furiganaLines = emptyList()
        }

        // Order lines by manga reading order:
        // - Vertical (縦書き): columns Right-to-Left, glyphs Top-to-Bottom
        // - Horizontal (横書き): lines Top-to-Bottom, glyphs Left-to-Right
        // ML Kit often splits one column into several lines, and a piece that starts with small
        // kana (ゃ, っ) sits a little to the right. Sorting pieces by centre alone then puts the end
        // of a column before its start (なっちゃうん -> ゃうん + なっち), so pieces that share a
        // column are grouped first and read top-down inside the group.
        val orderedMain = groupIntoColumns(mainLines, isVertical).flatMap { column ->
            if (isVertical) column.sortedBy { it.rect.top } else column.sortedBy { it.rect.left }
        }

        val textBuilder = StringBuilder()
        val charBoxes = mutableListOf<OcrCharBox>()
        var unionLeft = Int.MAX_VALUE
        var unionTop = Int.MAX_VALUE
        var unionRight = Int.MIN_VALUE
        var unionBottom = Int.MIN_VALUE

        for (line in orderedMain) {
            val orderedGlyphs = if (isVertical) {
                line.glyphs.sortedBy { it.rect.centerY() }
            } else {
                line.glyphs.sortedBy { it.rect.centerX() }
            }
            for (g in orderedGlyphs) {
                val idx = textBuilder.length
                textBuilder.append(g.ch)
                charBoxes.add(OcrCharBox(charIndex = idx, rect = g.rect))
                unionLeft = min(unionLeft, g.rect.left)
                unionTop = min(unionTop, g.rect.top)
                unionRight = max(unionRight, g.rect.right)
                unionBottom = max(unionBottom, g.rect.bottom)
            }
        }

        val mainText = textBuilder.toString().trim()
        if (mainText.isEmpty() || unionLeft >= unionRight || unionTop >= unionBottom) return null

        // Build separately clickable furigana annotations with exact bounding boxes & nearest anchor.
        val furiganaSpans = furiganaLines.mapNotNull { fl ->
            val orderedFuri = if (isVertical) {
                fl.glyphs.sortedBy { it.rect.centerY() }
            } else {
                fl.glyphs.sortedBy { it.rect.centerX() }
            }
            val reading = orderedFuri.map { it.ch }.joinToString("").trim()
            if (reading.isEmpty()) return@mapNotNull null

            // Ruby sits to the RIGHT of its vertical column (above a horizontal line), so only text
            // on that side can be its host. Taking the nearest character from either side let a
            // ruby between two columns land on the wrong one (はら over 払 anchored on 今).
            val hostSide = charBoxes.filter { cb ->
                if (isVertical) cb.rect.centerX() < fl.rect.centerX() else cb.rect.centerY() > fl.rect.centerY()
            }.ifEmpty { charBoxes }
            // Of that side, only the closest column (row) hosts it; inside it the glyph whose span
            // overlaps the ruby most is the one it annotates.
            val nearestLine = if (isVertical) hostSide.maxOf { it.rect.centerX() } else hostSide.minOf { it.rect.centerY() }
            val hostLine = hostSide.filter { cb ->
                val c = if (isVertical) cb.rect.centerX() else cb.rect.centerY()
                val size = if (isVertical) cb.rect.width() else cb.rect.height()
                abs(c - nearestLine) <= max(size, 1) * 0.6f
            }.ifEmpty { hostSide }
            val overlapped = hostLine.maxByOrNull { cb ->
                if (isVertical) min(cb.rect.bottom, fl.rect.bottom) - max(cb.rect.top, fl.rect.top)
                else min(cb.rect.right, fl.rect.right) - max(cb.rect.left, fl.rect.left)
            }
            val anchorIdx = overlapped?.charIndex ?: hostLine.minByOrNull { cb ->
                val dx = (cb.rect.centerX() - fl.rect.centerX()).toLong()
                val dy = (cb.rect.centerY() - fl.rect.centerY()).toLong()
                dx * dx + dy * dy
            }?.charIndex ?: 0

            MangaFuriganaSpan(
                reading = reading,
                boundingBox = Rect(fl.rect),
                anchorCharIndex = anchorIdx,
            )
        }

        return MangaOcrBubble(
            mainText = mainText,
            boundingBox = Rect(unionLeft, unionTop, unionRight, unionBottom),
            isVertical = isVertical,
            charBoxes = charBoxes,
            furigana = furiganaSpans,
        )
    }

    /**
     * Turns Google Lens lines from a single-bubble crop into a [MangaOcrBubble] using the same
     * reading-order and furigana logic as ML Kit, ignoring the order Lens returned them in.
     */
    private fun bubbleFromLensLines(
        lines: List<GoogleLensOcr.LensLine>,
        filterFurigana: Boolean,
        forceVertical: Boolean?,
    ): MangaOcrBubble? {
        // Lens sometimes adds a phantom line read across the tops of several vertical columns
        // (殺 + the top of the next column as 汁), which mixes two columns into one. A line that
        // runs against the bubble's direction and crosses two or more real lines is dropped.
        fun isVert(r: Rect) = r.height() > r.width() * 1.15f
        fun isHoriz(r: Rect) = r.width() > r.height() * 1.15f
        val verticalBubble = forceVertical ?: (lines.count { isVert(it.rect) } >= lines.count { isHoriz(it.rect) })
        val kept = lines.filterNot { line ->
            val against = if (verticalBubble) isHoriz(line.rect) else isVert(line.rect)
            against && line.text.length >= 2 && lines.count { other ->
                other !== line && (if (verticalBubble) isVert(other.rect) else isHoriz(other.rect)) &&
                    Rect.intersects(other.rect, line.rect)
            } >= 2
        }.ifEmpty { lines }
        if (kept.size != lines.size) {
            Logger.log("MangaOCR: dropped Lens cross line(s) ${(lines - kept.toSet()).joinToString { "'${it.text}'" }}")
        }
        val rawLines = kept.mapNotNull { line ->
            val vertical = line.rect.height() > line.rect.width() * 1.15f
            val glyphs = mutableListOf<RawGlyph>()
            for (word in line.words) appendInterpolatedGlyphs(glyphs, word.text, word.rect, vertical)
            if (glyphs.isEmpty()) null else RawLine(text = line.text, rect = Rect(line.rect), glyphs = glyphs)
        }
        if (rawLines.isEmpty()) return null
        return assembleBubble(rawLines, filterFurigana, forceVertical)
    }

    /**
     * Groups line pieces that share one column (vertical) or one row (horizontal): pieces whose
     * cross-axis ranges overlap by at least 40% of the narrower piece. Groups come back in reading
     * order: right-to-left for vertical text, top-to-bottom for horizontal text.
     */
    private fun groupIntoColumns(lines: List<RawLine>, isVertical: Boolean): List<List<RawLine>> {
        fun start(l: RawLine) = if (isVertical) l.rect.left else l.rect.top
        fun end(l: RawLine) = if (isVertical) l.rect.right else l.rect.bottom

        val groups = mutableListOf<MutableList<RawLine>>()
        val sorted = if (isVertical) lines.sortedByDescending { it.rect.centerX() } else lines.sortedBy { it.rect.centerY() }
        for (line in sorted) {
            val target = groups.firstOrNull { group ->
                group.any { other ->
                    val overlap = min(end(line), end(other)) - max(start(line), start(other))
                    val narrower = min(end(line) - start(line), end(other) - start(other)).coerceAtLeast(1)
                    overlap >= narrower * 0.4f
                }
            }
            if (target != null) target.add(line) else groups.add(mutableListOf(line))
        }
        return if (isVertical) {
            groups.sortedByDescending { g -> g.sumOf { it.rect.centerX() } / g.size }
        } else {
            groups.sortedBy { g -> g.sumOf { it.rect.centerY() } / g.size }
        }
    }

    private fun detectVerticalLayout(lines: List<RawLine>): Boolean {
        var verticalScore = 0
        var horizontalScore = 0
        for (line in lines) {
            val w = line.rect.width().coerceAtLeast(1)
            val h = line.rect.height().coerceAtLeast(1)
            when {
                h > w * 1.15f -> verticalScore += max(1, line.text.length)
                w > h * 1.15f -> horizontalScore += max(1, line.text.length)
            }
        }
        if (verticalScore != horizontalScore) return verticalScore > horizontalScore

        // Tie-breaker for single-character columns: check whether centers spread horizontally or vertically.
        if (lines.size >= 2) {
            val xSpan = (lines.maxOf { it.rect.centerX() } - lines.minOf { it.rect.centerX() })
            val ySpan = (lines.maxOf { it.rect.centerY() } - lines.minOf { it.rect.centerY() })
            if (xSpan != ySpan) return xSpan > ySpan
        }
        // Default Japanese manga orientation is vertical.
        return lines.any { containsJapaneseChars(it.text) }
    }

    /**
     * Separates ruby furigana lines from main text lines inside a speech bubble:
     * - Vertical text: narrow pure-kana column immediately to the RIGHT of a main column.
     * - Horizontal text: short pure-kana line immediately ABOVE a main line.
     */
    private fun splitFuriganaLines(
        lines: List<RawLine>,
        isVertical: Boolean,
    ): Pair<List<RawLine>, List<RawLine>> {
        fun thickness(l: RawLine): Float =
            (if (isVertical) l.rect.width() else l.rect.height()).coerceAtLeast(1).toFloat()

        // Estimate main text thickness primarily from kanji-bearing lines (never furigana),
        // falling back to the 75th percentile thickness across all lines in the bubble.
        val kanjiThicknesses = lines.filter { containsKanji(it.text) }.map { thickness(it) }.sorted()
        val allThicknesses = lines.map { thickness(it) }.sorted()
        val mainThickness = if (kanjiThicknesses.isNotEmpty()) {
            kanjiThicknesses[kanjiThicknesses.size / 2]
        } else {
            allThicknesses[((allThicknesses.size - 1) * 3) / 4]
        }.coerceAtLeast(10f)

        val furiganaIndices = HashSet<Int>()

        for (i in lines.indices) {
            val candidate = lines[i]
            if (!isPureKanaRuby(candidate.text)) continue
            val candThick = thickness(candidate)
            if (candThick > mainThickness * 0.68f) continue

            val hasHostMainLine = lines.indices.any { j ->
                if (j == i) return@any false
                val host = lines[j]
                val hostThick = thickness(host)
                // Host must be noticeably thicker than the ruby line (main body text).
                if (hostThick < candThick * 1.32f) return@any false
                if (!containsKanji(host.text) && hostThick < mainThickness * 0.85f) return@any false

                if (isVertical) {
                    // Ruby sits immediately to the RIGHT of a vertical main column and overlaps vertically.
                    val isToRight = candidate.rect.centerX() > host.rect.centerX()
                    val horizGap = (candidate.rect.left - host.rect.right).toFloat()
                    val overlapY = min(candidate.rect.bottom, host.rect.bottom) -
                        max(candidate.rect.top, host.rect.top)
                    isToRight &&
                        horizGap <= mainThickness * 1.25f &&
                        horizGap >= -mainThickness * 0.35f &&
                        overlapY >= -mainThickness * 0.35f
                } else {
                    // Ruby sits immediately ABOVE a horizontal main line and overlaps horizontally.
                    val isAbove = candidate.rect.centerY() < host.rect.centerY()
                    val vertGap = (host.rect.top - candidate.rect.bottom).toFloat()
                    val overlapX = min(candidate.rect.right, host.rect.right) -
                        max(candidate.rect.left, host.rect.left)
                    isAbove &&
                        vertGap <= mainThickness * 1.25f &&
                        vertGap >= -mainThickness * 0.35f &&
                        overlapX >= -mainThickness * 0.35f
                }
            }
            if (hasHostMainLine) {
                furiganaIndices.add(i)
            }
        }

        val main = mutableListOf<RawLine>()
        val furi = mutableListOf<RawLine>()
        for (i in lines.indices) {
            if (i in furiganaIndices) furi.add(lines[i]) else main.add(lines[i])
        }
        return main to furi
    }

    private fun isPureKanaRuby(text: String): Boolean {
        if (text.isBlank()) return false
        var kanaCount = 0
        for (c in text) {
            when {
                c in '\u3041'..'\u3096' || c in '\u30A1'..'\u30FA' -> kanaCount++
                c == 'ー' || c == 'ゝ' || c == 'ゞ' || c == 'ヽ' || c == 'ヾ' || c == '・' -> {}
                else -> return false
            }
        }
        return kanaCount > 0
    }

    private fun containsKanji(text: String): Boolean {
        return text.any { c -> c in '\u4E00'..'\u9FFF' || c in '\u3400'..'\u4DBF' || c == '々' }
    }

    private fun containsJapaneseChars(text: String): Boolean {
        return text.any { c ->
            c in '\u3040'..'\u309F' || c in '\u30A0'..'\u30FF' || c in '\u4E00'..'\u9FFF'
        }
    }
}
