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
                    val lensBubble = lines?.let { bubbleFromLensLines(it, filterFurigana, bubble.isVertical) }
                    val lensText = lensBubble?.mainText?.trim().orEmpty()
                    if (lensText.isNotEmpty()) {
                        Logger.log("MangaOCR: Google Lens refined '${bubble.mainText}' -> '$lensText'")
                        return@withContext lensText
                    }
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

            // Option 1: Gentle 2x upscale + mild contrast cleanup + ML Kit (preserving bubble orientation) + furigana kanji fix
            val enhanced = buildEnhancedOcrCrop(rawCrop, minShortSide = 360, maxLongSide = 1200, contrast = 1.10f, grayscale = false)
            try {
                val cropBubbles = recognizeMangaPage(
                    enhanced, filterFurigana, forceVertical = bubble.isVertical, singleBubble = true,
                )
                val cropText = cropBubbles.joinToString("") { it.mainText }.trim()
                val combinedFurigana = (bubble.furigana.map { it.reading } +
                    cropBubbles.flatMap { b -> b.furigana.map { it.reading } }).distinct()

                val origFixed = correctKanjiWithFurigana(context, bubble.mainText, combinedFurigana)
                val cropFixed = if (cropText.isNotBlank()) {
                    correctKanjiWithFurigana(context, cropText, combinedFurigana)
                } else ""

                // Only replace the original reading if the crop reading is substantially cleaner
                // (higher multi-character dictionary word score, no stray OCR garbage, similar length).
                val origScore = scoreJapaneseReadability(context, origFixed)
                val cropScore = if (cropFixed.isNotBlank()) scoreJapaneseReadability(context, cropFixed) else Int.MIN_VALUE
                val best = if (cropFixed.isNotBlank() &&
                    cropFixed.length in (origFixed.length * 0.85f).toInt()..(origFixed.length * 1.15f + 1).toInt() &&
                    cropScore >= origScore + 12
                ) {
                    cropFixed
                } else {
                    origFixed
                }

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
     * Gemini 2.5 Flash Vision, or Gemini 2.5 Flash-Lite Vision with automatic local fallback).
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
    private fun scoreJapaneseReadability(context: Context, text: String): Int {
        if (text.isBlank()) return Int.MIN_VALUE / 2
        val store = runCatching { YomitanDictionaryStore.getInstance(context) }.getOrNull()
        val tokens = JapaneseLookupEngine.tokenize(context, text)
        var score = 0
        for (tok in tokens) {
            if (!tok.isWord) {
                // Penalize stray ASCII / OCR noise punctuation like ':', ';', '.', ','
                if (tok.text.any { it in ":;.,|/\\@#\$%^&*" }) score -= 12
                continue
            }
            val len = tok.text.length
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

        // Order text by manga reading order:
        // - Vertical (縦書き): columns Right-to-Left, glyphs Top-to-Bottom
        // - Horizontal (横書き): lines Top-to-Bottom, glyphs Left-to-Right
        // ML Kit often splits one column into several line fragments (for example at small kana
        // like ゃ, which sit off-centre), so fragments are first merged into columns/rows by overlap.
        // Sorting raw fragments by their centre instead scrambles text (なっちゃう -> にゃう…なっち).
        val textBuilder = StringBuilder()
        val charBoxes = mutableListOf<OcrCharBox>()
        var unionLeft = Int.MAX_VALUE
        var unionTop = Int.MAX_VALUE
        var unionRight = Int.MIN_VALUE
        var unionBottom = Int.MIN_VALUE

        for (track in groupIntoReadingTracks(mainLines, isVertical)) {
            val orderedGlyphs = if (isVertical) {
                track.sortedBy { it.rect.centerY() }
            } else {
                track.sortedBy { it.rect.centerX() }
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

            val anchorIdx = charBoxes.minByOrNull { cb ->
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
     * Merges line fragments that share a column (vertical) or row (horizontal) and returns the
     * glyphs of each, in reading order: columns right-to-left, rows top-to-bottom.
     */
    /**
     * Turns Google Lens lines from a single-bubble crop into a [MangaOcrBubble] using the same
     * reading-order and furigana logic as ML Kit, ignoring the order Lens returned them in.
     */
    private fun bubbleFromLensLines(
        lines: List<GoogleLensOcr.LensLine>,
        filterFurigana: Boolean,
        forceVertical: Boolean?,
    ): MangaOcrBubble? {
        val rawLines = lines.mapNotNull { line ->
            val vertical = line.rect.height() > line.rect.width() * 1.15f
            val glyphs = mutableListOf<RawGlyph>()
            for (word in line.words) appendInterpolatedGlyphs(glyphs, word.text, word.rect, vertical)
            if (glyphs.isEmpty()) null else RawLine(text = line.text, rect = Rect(line.rect), glyphs = glyphs)
        }
        if (rawLines.isEmpty()) return null
        return assembleBubble(rawLines, filterFurigana, forceVertical)
    }

    private fun groupIntoReadingTracks(lines: List<RawLine>, isVertical: Boolean): List<List<RawGlyph>> {
        class Track(var start: Int, var end: Int, val glyphs: MutableList<RawGlyph>)

        fun span(r: Rect) = if (isVertical) r.left to r.right else r.top to r.bottom
        val tracks = mutableListOf<Track>()
        val sorted = if (isVertical) {
            lines.sortedByDescending { it.rect.width() }
        } else {
            lines.sortedByDescending { it.rect.height() }
        }
        for (line in sorted) {
            val (s, e) = span(line.rect)
            val thickness = (e - s).coerceAtLeast(1)
            val host = tracks.maxByOrNull { t -> min(e, t.end) - max(s, t.start) }
            val overlap = host?.let { min(e, it.end) - max(s, it.start) } ?: 0
            if (host != null && overlap >= min(thickness, host.end - host.start) * 0.5f) {
                host.start = min(host.start, s)
                host.end = max(host.end, e)
                host.glyphs.addAll(line.glyphs)
            } else {
                tracks.add(Track(s, e, line.glyphs.toMutableList()))
            }
        }
        return if (isVertical) {
            tracks.sortedByDescending { it.start + it.end }.map { it.glyphs }
        } else {
            tracks.sortedBy { it.start + it.end }.map { it.glyphs }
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
