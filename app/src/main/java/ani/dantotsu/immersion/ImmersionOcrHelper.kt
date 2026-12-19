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
 * Refined OCR result for a tapped speech bubble, carrying optional crop-space [bubble] geometry
 * so callers can spatially map the user's tap point onto the refined `charBoxes` instead of
 * guessing by character-offset ratio.
 */
data class RefinedBubbleResult(
    val text: String,
    val bubble: MangaOcrBubble? = null,
    val cropLeft: Int = 0,
    val cropTop: Int = 0,
    val scaleX: Float = 1f,
    val scaleY: Float = 1f,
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
        keepInsideRect: Rect? = null,
    ): List<MangaOcrBubble> = suspendCancellableCoroutine { cont ->
        val image = InputImage.fromBitmap(bitmap, 0)
        recognizer.process(image)
            .addOnSuccessListener { visionText ->
                val bubbles = buildLayoutAwareBubbles(
                    visionText = visionText,
                    filterFurigana = filterFurigana,
                    forceVertical = forceVertical,
                    singleBubble = singleBubble,
                    keepInsideRect = keepInsideRect,
                    bitmap = bitmap,
                )
                if (cont.isActive) cont.resume(bubbles)
            }
            .addOnFailureListener {
                if (cont.isActive) cont.resume(emptyList())
            }
    }

    /**
     * Full-page Google Lens detection: reads the whole page with Lens (one request per page) and
     * groups its lines into bubbles, so columns ML Kit misses on stylised or colour pages (a
     * whole 嫌い!! column) are still found and tappable. Lines Lens puts in one paragraph always
     * share a bubble; otherwise the same local-scale and balloon-border clustering as ML Kit is
     * used. Returns null when Lens is unreachable, so the caller can fall back to ML Kit.
     */
    suspend fun recognizeMangaPageWithLens(
        bitmap: Bitmap,
        filterFurigana: Boolean = true,
    ): List<MangaOcrBubble>? = withContext(Dispatchers.IO) {
        val lines = GoogleLensOcr.recognize(bitmap) ?: return@withContext null
        val proxies = lines.map { RawLine(text = it.text, rect = Rect(it.rect), glyphs = emptyList()) }
        val clusters = clusterLinesIntoBubbles(proxies, bitmap, groups = lines.map { it.paragraph })
        val byProxy = java.util.IdentityHashMap<RawLine, GoogleLensOcr.LensLine>()
        proxies.forEachIndexed { i, proxy -> byProxy[proxy] = lines[i] }
        val bubbles = clusters.mapNotNull { cluster ->
            bubbleFromLensLines(cluster.mapNotNull { byProxy[it] }, filterFurigana, null)
        }
        Logger.log("MangaOCR: full-page Lens found ${lines.size} line(s) in ${bubbles.size} bubble(s): " +
            bubbles.joinToString(" / ") { it.mainText })
        bubbles
    }

    /** Katakana that ML Kit returns for the kanji of the same shape. */
    private val KANJI_LOOKALIKE_KANA = mapOf(
        'カ' to '力', 'ロ' to '口', 'エ' to '工', 'ニ' to '二', 'ハ' to '八', 'タ' to '夕', 'ト' to '卜',
    )

    /** The lookalikes common enough as kanji to fix without a ruby to confirm them. */
    private val UNRUBIED_LOOKALIKE_FIXES = mapOf('カ' to '力', 'ロ' to '口', 'エ' to '工', 'ニ' to '二')

    /** Marks a glyph the ghost-Latin clean-up removes. */
    private const val DROP_CHAR = '\u0000'

    const val ENGINE_MLKIT_FAST = 0
    const val ENGINE_ENHANCED_CROP = 1
    const val ENGINE_GEMINI_FLASH = 2
    const val ENGINE_GEMINI_FLASH_LITE = 3
    const val ENGINE_GOOGLE_LENS = 4
    /** Offline Manga-OCR (downloaded ONNX model); falls back to Enhanced Crop when not installed. */
    const val ENGINE_MANGA_OCR = 5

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
    ): String = refineMangaBubbleDetailed(context, pageBitmap, bubble, filterFurigana, engine).text

    suspend fun refineMangaBubbleDetailed(
        context: Context,
        pageBitmap: Bitmap,
        bubble: MangaOcrBubble,
        filterFurigana: Boolean = true,
        engine: Int = PrefManager.getVal(PrefName.ImmersionMangaOcrEngine),
    ): RefinedBubbleResult = withContext(Dispatchers.IO) {
        if (engine == ENGINE_MLKIT_FAST || pageBitmap.isRecycled) {
            return@withContext RefinedBubbleResult(text = bubble.mainText, bubble = bubble)
        }

        // Include the bubble's own furigana spans in the keep region so ruby belonging to this
        // bubble is never clipped out while neighboring bubbles in the crop margin are discarded.
        val origUnion = Rect(bubble.boundingBox)
        for (furi in bubble.furigana) {
            origUnion.union(furi.boundingBox)
        }
        // Grow the region to the whole speech balloon, so a column or ruby that page OCR missed
        // or split into another cluster is still read, while text outside the balloon is not.
        val balloonFill = findBalloon(pageBitmap, bubble.boundingBox)
        balloonFill?.let { fill ->
            Logger.log("MangaOCR: balloon ${fill.rect.toShortString()} ink ${fill.ink?.toShortString()} around text ${bubble.boundingBox.toShortString()}")
            origUnion.union(fill.rect)
        }

        val padX = (origUnion.width() * 0.14f).toInt().coerceIn(14, 48)
        val padY = (origUnion.height() * 0.14f).toInt().coerceIn(14, 48)
        val left = (origUnion.left - padX).coerceIn(0, (pageBitmap.width - 1).coerceAtLeast(0))
        val top = (origUnion.top - padY).coerceIn(0, (pageBitmap.height - 1).coerceAtLeast(0))
        val right = (origUnion.right + padX).coerceIn(left + 1, pageBitmap.width)
        val bottom = (origUnion.bottom + padY).coerceIn(top + 1, pageBitmap.height)

        val rawCrop = runCatching {
            Bitmap.createBitmap(pageBitmap, left, top, (right - left).coerceAtLeast(1), (bottom - top).coerceAtLeast(1))
        }.getOrNull() ?: return@withContext RefinedBubbleResult(text = bubble.mainText, bubble = bubble)

        val origInCrop = Rect(
            (origUnion.left - left).coerceIn(0, rawCrop.width),
            (origUnion.top - top).coerceIn(0, rawCrop.height),
            (origUnion.right - left).coerceIn(0, rawCrop.width),
            (origUnion.bottom - top).coerceIn(0, rawCrop.height),
        )

        try {
            // Google Lens on the cropped bubble. Keep the padding for recognition context, then
            // filter returned lines to the original bubble region so neighbor bubbles are dropped.
            if (engine == ENGINE_GOOGLE_LENS) {
                val lensInput = buildEnhancedOcrCrop(rawCrop, minShortSide = 480, maxLongSide = 1600, contrast = 1f, grayscale = false)
                try {
                    val lensScaleX = lensInput.width.toFloat() / rawCrop.width.coerceAtLeast(1)
                    val lensScaleY = lensInput.height.toFloat() / rawCrop.height.coerceAtLeast(1)
                    val origInLens = scaleRect(origInCrop, lensScaleX, lensScaleY)
                    val lines = GoogleLensOcr.recognize(lensInput)
                    lines?.forEach { l ->
                        Logger.log("MangaOCR: Lens line '${l.text}' ${l.rect.toShortString()} words=${l.words.joinToString("|") { "${it.text}${it.rect.toShortString()}" }}")
                    }
                    val filteredLines = lines?.filter { isLineInsideRegion(it.rect, origInLens) }
                        ?.ifEmpty { lines }
                    val lensBubble = filteredLines?.let { bubbleFromLensLines(it, filterFurigana, bubble.isVertical) }
                    val lensText = lensBubble?.let { correctWithAnchoredFurigana(context, it) }?.trim().orEmpty()
                    if (lensText.isNotEmpty()) {
                        Logger.log("MangaOCR: Google Lens refined '${bubble.mainText}' -> '$lensText'")
                        val spatialBubble = lensBubble?.takeIf { it.mainText.length == lensText.length }
                            ?.copy(mainText = lensText)
                        return@withContext RefinedBubbleResult(
                            text = lensText,
                            bubble = spatialBubble,
                            cropLeft = left,
                            cropTop = top,
                            scaleX = lensScaleX,
                            scaleY = lensScaleY,
                        )
                    }
                    Logger.log("MangaOCR: Google Lens returned nothing, using Enhanced Crop")
                } finally {
                    if (lensInput !== rawCrop) lensInput.recycle()
                }
            }

            // Offline Manga-OCR reads everything in its crop and does best on a tight text crop
            // (a whole balloon with empty space around small text came back as a lone … or with
            // ghost marks). It gets the ink inside the balloon, which also holds columns page OCR
            // missed, else the bubble's own text box; both with a thin margin.
            if (engine == ENGINE_MANGA_OCR && MangaOcrOnnx.isInstalled(context)) {
                val textArea = Rect(balloonFill?.ink ?: bubble.boundingBox)
                if (balloonFill?.ink == null) {
                    bubble.furigana.forEach { textArea.union(it.boundingBox) }
                    // Narration without a balloon: take in neighbouring columns page OCR missed.
                    extendByAdjacentInk(pageBitmap, textArea, bubble)
                }
                val margin = max(4, (min(textArea.width(), textArea.height()) * 0.08f).toInt())
                val tight = Rect(
                    (textArea.left - margin).coerceAtLeast(0),
                    (textArea.top - margin).coerceAtLeast(0),
                    (textArea.right + margin).coerceAtMost(pageBitmap.width),
                    (textArea.bottom + margin).coerceAtMost(pageBitmap.height),
                )
                val tightCrop = runCatching {
                    Bitmap.createBitmap(pageBitmap, tight.left, tight.top, tight.width().coerceAtLeast(1), tight.height().coerceAtLeast(1))
                }.getOrNull()
                if (tightCrop != null) {
                    val text = try {
                        mangaOcrInPieces(context, tightCrop, bubble.isVertical)?.let { sanitizeJapaneseOcrText(it, bubble.isVertical) }
                    } finally {
                        if (tightCrop !== pageBitmap) tightCrop.recycle()
                    }
                    if (!text.isNullOrBlank()) {
                        Logger.log("MangaOCR: Manga-OCR refined '${bubble.mainText}' -> '$text'")
                        return@withContext RefinedBubbleResult(text = text, bubble = null)
                    }
                }
                Logger.log("MangaOCR: Manga-OCR returned nothing, using Enhanced Crop")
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
                        ?.let { sanitizeJapaneseOcrText(it, bubble.isVertical) }
                    if (!geminiText.isNullOrBlank()) {
                        Logger.log("MangaOCR: Gemini ($model) refined '${bubble.mainText}' -> '$geminiText'")
                        return@withContext RefinedBubbleResult(text = geminiText, bubble = null)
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
                val enhScaleX = enhanced.width.toFloat() / rawCrop.width.coerceAtLeast(1)
                val enhScaleY = enhanced.height.toFloat() / rawCrop.height.coerceAtLeast(1)
                val origInEnh = scaleRect(origInCrop, enhScaleX, enhScaleY)

                // Keep crop padding for OCR context, but DO NOT force singleBubble=true — filter
                // lines to the original bubble region and let local-scale + dark-border clustering
                // prevent neighboring bubbles caught in the margin from bleeding into the result.
                val cropBubbles = recognizeMangaPage(
                    bitmap = enhanced,
                    filterFurigana = filterFurigana,
                    forceVertical = bubble.isVertical,
                    singleBubble = false,
                    keepInsideRect = origInEnh,
                )
                val primaryCropBubble = cropBubbles.maxByOrNull { overlapArea(it.boundingBox, origInEnh) }
                    ?: cropBubbles.maxByOrNull { it.mainText.length }
                val targetCropBubbles = if (cropBubbles.size <= 1) {
                    cropBubbles
                } else {
                    cropBubbles.filter { isLineInsideRegion(it.boundingBox, origInEnh) }
                        .ifEmpty { listOfNotNull(primaryCropBubble) }
                }

                val cropText = targetCropBubbles.joinToString("") { it.mainText }.trim()
                val combinedFurigana = (bubble.furigana.map { it.reading } +
                    targetCropBubbles.flatMap { b -> b.furigana.map { it.reading } }).distinct()

                val origFixed = correctKanjiWithFurigana(context, correctWithAnchoredFurigana(context, bubble), combinedFurigana)
                val cropFixed = if (cropText.isNotBlank()) {
                    // Each crop bubble carries its own ruby anchors, so fix those first as well.
                    val anchored = targetCropBubbles.joinToString("") { correctWithAnchoredFurigana(context, it) }.trim()
                    correctKanjiWithFurigana(context, anchored, combinedFurigana)
                } else ""

                val origScore = scoreJapaneseReadability(context, origFixed, combinedFurigana)
                val cropScore = if (cropFixed.isNotBlank()) scoreJapaneseReadability(context, cropFixed, combinedFurigana) else Int.MIN_VALUE
                val lenRatio = if (origFixed.isEmpty()) Float.MAX_VALUE else cropFixed.length.toFloat() / origFixed.length
                val useCrop = when {
                    cropFixed.isBlank() -> false
                    lenRatio in 0.85f..1.15f && cropScore >= origScore + 12 -> true
                    lenRatio > 1.15f && lenRatio <= 1.8f && cropScore > origScore -> true
                    else -> false
                }
                val best = if (useCrop) cropFixed else origFixed
                Logger.log("MangaOCR: refine page='${bubble.mainText}' crop='$cropText' -> '$best' (origScore=$origScore, cropScore=$cropScore)")

                if (best != bubble.mainText) {
                    Logger.log("MangaOCR: Enhanced crop refined '${bubble.mainText}' -> '$best' (rubies=$combinedFurigana, origScore=$origScore, cropScore=$cropScore)")
                }
                if (useCrop) {
                    val spatialBubble = if (targetCropBubbles.size == 1) {
                        targetCropBubbles.first().takeIf { it.mainText.length == best.length }
                            ?.copy(mainText = best)
                    } else {
                        null
                    }
                    RefinedBubbleResult(
                        text = best,
                        bubble = spatialBubble,
                        cropLeft = left,
                        cropTop = top,
                        scaleX = enhScaleX,
                        scaleY = enhScaleY,
                    )
                } else {
                    val spatialBubble = bubble.takeIf { it.mainText.length == best.length }
                        ?.copy(mainText = best)
                    RefinedBubbleResult(text = best, bubble = spatialBubble)
                }
            } finally {
                if (enhanced !== rawCrop) enhanced.recycle()
            }
        } finally {
            if (rawCrop !== pageBitmap) rawCrop.recycle()
        }
    }

    /**
     * Finds the speech balloon around [textRect]: flood-fills the light interior from the light
     * pixels between the detected glyphs and returns the filled area's bounds. Page OCR often
     * misses a whole column (a dark or stylised one) or splits off its furigana, so the balloon,
     * not the detected text, tells which text belongs to the tapped bubble. Returns null when the
     * fill escapes the search window (text over art or a balloon without an outline), so callers
     * fall back to the detected text box.
     */
    /**
     * Grows [area] (narration text on a light background, outside any balloon) over neighbouring
     * columns (rows, for horizontal text) of ink that page OCR did not detect, like 最近 beside
     * はじめてわかったんじゃ. A strip one column pitch wide next to the area is taken when it is
     * mostly light with some dark ink, as a text column on paper is; at most three strips a side.
     */
    private fun extendByAdjacentInk(bitmap: Bitmap, area: Rect, bubble: MangaOcrBubble) {
        val sizes = bubble.charBoxes.map { min(it.rect.width(), it.rect.height()) }.filter { it > 0 }.sorted()
        val charSize = sizes.getOrNull(sizes.size / 2) ?: return
        val pitch = (charSize * 1.5f).toInt().coerceAtLeast(6)
        fun lum(c: Int) = (((c shr 16) and 0xFF) * 299 + ((c shr 8) and 0xFF) * 587 + (c and 0xFF) * 114) / 1000
        fun looksLikeTextStrip(r: Rect): Boolean {
            if (!r.intersect(0, 0, bitmap.width, bitmap.height) || r.width() < 2 || r.height() < 2) return false
            val px = IntArray(r.width() * r.height())
            bitmap.getPixels(px, 0, r.width(), r.left, r.top, r.width(), r.height())
            var light = 0
            var dark = 0
            for (c in px) {
                val l = lum(c)
                if (l >= 190) light++ else if (l <= 100) dark++
            }
            val n = px.size.toFloat()
            return light / n >= 0.6f && dark / n in 0.03f..0.35f
        }
        val pad = charSize / 2
        // One side at a time, stopping at the first strip that is not text.
        fun grow(next: () -> Rect, apply: () -> Unit) {
            var steps = 0
            while (steps < 3 && looksLikeTextStrip(next())) {
                apply()
                steps++
            }
        }
        if (bubble.isVertical) {
            grow({ Rect(area.left - pitch, area.top - pad, area.left, area.bottom + pad) }) { area.left -= pitch }
            grow({ Rect(area.right, area.top - pad, area.right + pitch, area.bottom + pad) }) { area.right += pitch }
        } else {
            grow({ Rect(area.left - pad, area.top - pitch, area.right + pad, area.top) }) { area.top -= pitch }
            grow({ Rect(area.left - pad, area.bottom, area.right + pad, area.bottom + pitch) }) { area.bottom += pitch }
        }
        area.intersect(0, 0, bitmap.width, bitmap.height)
    }

    /** A speech balloon's bounds and the bounds of the ink (text) inside it. */
    private data class BalloonFill(val rect: Rect, val ink: Rect?)

    private fun findBalloonRect(bitmap: Bitmap, textRect: Rect, minMargin: Int = 0): Rect? =
        findBalloon(bitmap, textRect, minMargin)?.rect

    private fun findBalloon(bitmap: Bitmap, textRect: Rect, minMargin: Int = 0): BalloonFill? {
        if (bitmap.isRecycled || textRect.isEmpty) return null
        // Wide enough for the balloon's tail, which often reaches well past the text.
        val margin = max(max(textRect.width(), textRect.height()) * 2 + 40, minMargin)
        val win = Rect(
            (textRect.left - margin).coerceAtLeast(0),
            (textRect.top - margin).coerceAtLeast(0),
            (textRect.right + margin).coerceAtMost(bitmap.width),
            (textRect.bottom + margin).coerceAtMost(bitmap.height),
        )
        val w = win.width()
        val h = win.height()
        if (w <= 2 || h <= 2) return null
        val px = IntArray(w * h)
        runCatching { bitmap.getPixels(px, 0, w, win.left, win.top, w, h) }.getOrElse { return null }
        val light = BooleanArray(w * h) { i ->
            val c = px[i]
            val lum = (((c shr 16) and 0xFF) * 299 + ((c shr 8) and 0xFF) * 587 + (c and 0xFF) * 114) / 1000
            lum >= 190
        }
        val filled = BooleanArray(w * h)
        val queue = IntArray(w * h)
        var head = 0
        var tail = 0
        // Seeds: light pixels in the middle of the text box, the gaps between glyphs and columns.
        val insetX = textRect.width() / 6
        val insetY = textRect.height() / 6
        for (y in (textRect.top + insetY - win.top).coerceAtLeast(0) until (textRect.bottom - insetY - win.top).coerceAtMost(h)) {
            for (x in (textRect.left + insetX - win.left).coerceAtLeast(0) until (textRect.right - insetX - win.left).coerceAtMost(w)) {
                val i = y * w + x
                if (light[i] && !filled[i]) {
                    filled[i] = true
                    queue[tail++] = i
                }
            }
        }
        if (tail == 0) return null
        var minX = w
        var minY = h
        var maxX = -1
        var maxY = -1
        while (head < tail) {
            val i = queue[head++]
            val x = i % w
            val y = i / w
            // Reaching the window edge means the light area is not a closed balloon.
            if (x == 0 || y == 0 || x == w - 1 || y == h - 1) return null
            if (x < minX) minX = x
            if (x > maxX) maxX = x
            if (y < minY) minY = y
            if (y > maxY) maxY = y
            val n1 = i - 1
            val n2 = i + 1
            val n3 = i - w
            val n4 = i + w
            if (light[n1] && !filled[n1]) { filled[n1] = true; queue[tail++] = n1 }
            if (light[n2] && !filled[n2]) { filled[n2] = true; queue[tail++] = n2 }
            if (light[n3] && !filled[n3]) { filled[n3] = true; queue[tail++] = n3 }
            if (light[n4] && !filled[n4]) { filled[n4] = true; queue[tail++] = n4 }
        }
        if (maxX < minX || maxY < minY) return null
        val balloon = Rect(minX + win.left, minY + win.top, maxX + 1 + win.left, maxY + 1 + win.top)
        // A balloon holds its text; a fill that stays inside the text box only found glyph gaps.
        if (balloon.width() < textRect.width() * 0.9f || balloon.height() < textRect.height() * 0.9f) return null

        // The text is the dark ink enclosed by the fill: fill on both sides of it in its row and
        // in its column. The outline is not (the fill is on one side only), nor is art outside.
        val rowFirst = IntArray(h) { Int.MAX_VALUE }
        val rowLast = IntArray(h) { -1 }
        val colFirst = IntArray(w) { Int.MAX_VALUE }
        val colLast = IntArray(w) { -1 }
        for (y in minY..maxY) for (x in minX..maxX) {
            if (!filled[y * w + x]) continue
            if (x < rowFirst[y]) rowFirst[y] = x
            if (x > rowLast[y]) rowLast[y] = x
            if (y < colFirst[x]) colFirst[x] = y
            if (y > colLast[x]) colLast[x] = y
        }
        var inkL = w
        var inkT = h
        var inkR = -1
        var inkB = -1
        for (y in minY..maxY) for (x in minX..maxX) {
            val i = y * w + x
            if (filled[i] || light[i]) continue
            if (x <= rowFirst[y] || x >= rowLast[y] || y <= colFirst[x] || y >= colLast[x]) continue
            if (x < inkL) inkL = x
            if (x > inkR) inkR = x
            if (y < inkT) inkT = y
            if (y > inkB) inkB = y
        }
        val ink = if (inkR >= inkL && inkB >= inkT) {
            Rect(inkL + win.left, inkT + win.top, inkR + 1 + win.left, inkB + 1 + win.top)
        } else null
        return BalloonFill(balloon, ink)
    }

    /**
     * Manga-OCR squeezes every crop to 224x224, so a wide bubble of many columns loses detail
     * (殺 read as 親). Such a crop is cut at the widest blank gaps between columns (rows, for
     * horizontal text) into near-square pieces, read in order (right to left for vertical text)
     * and joined. Cutting at the widest gap keeps furigana with its column.
     */
    private suspend fun mangaOcrInPieces(context: Context, crop: Bitmap, vertical: Boolean): String? {
        val long = if (vertical) crop.width else crop.height
        val short = if (vertical) crop.height else crop.width
        if (long <= short * 1.3f || short < 8) return MangaOcrOnnx.recognize(context, crop)

        val px = IntArray(crop.width * crop.height)
        crop.getPixels(px, 0, crop.width, 0, 0, crop.width, crop.height)
        val profile = IntArray(long)
        for (y in 0 until crop.height) for (x in 0 until crop.width) {
            val c = px[y * crop.width + x]
            val lum = (((c shr 16) and 0xFF) * 299 + ((c shr 8) and 0xFF) * 587 + (c and 0xFF) * 114) / 1000
            if (lum <= 110) profile[if (vertical) x else y]++
        }
        // k counts along the reading order: from the right edge for vertical text.
        fun at(k: Int) = profile[if (vertical) long - 1 - k else k]
        val target = short.toFloat()
        val cuts = mutableListOf(0)
        var start = 0
        while (long - start > target * 1.3f) {
            val lo = (start + target * 0.5f).toInt()
            val hi = min(long - 1, (start + target * 1.3f).toInt())
            // Widest run of blank lines in the window; its middle is the cut.
            var bestMid = -1
            var bestLen = 0
            var k = lo
            while (k <= hi) {
                if (at(k) != 0) { k++; continue }
                var e = k
                while (e + 1 <= hi && at(e + 1) == 0) e++
                if (e - k + 1 > bestLen) { bestLen = e - k + 1; bestMid = (k + e) / 2 }
                k = e + 1
            }
            if (bestMid < 0) bestMid = (lo..hi).minByOrNull { at(it) } ?: break
            cuts.add(bestMid)
            start = bestMid
        }
        cuts.add(long)
        if (cuts.size <= 2) return MangaOcrOnnx.recognize(context, crop)

        val parts = mutableListOf<String>()
        for (i in 0 until cuts.size - 1) {
            val a = cuts[i]
            val b = cuts[i + 1]
            if (b - a < 2) continue
            val rect = if (vertical) Rect(long - b, 0, long - a, crop.height) else Rect(0, a, crop.width, b)
            val piece = runCatching { Bitmap.createBitmap(crop, rect.left, rect.top, rect.width(), rect.height()) }.getOrNull() ?: continue
            try {
                MangaOcrOnnx.recognize(context, piece)?.let { parts.add(it) }
            } finally {
                if (piece !== crop) piece.recycle()
            }
        }
        Logger.log("MangaOCR: Manga-OCR read ${cuts.size - 1} pieces: ${parts.joinToString(" | ")}")
        return parts.joinToString("").ifBlank { null }
    }

    /**
     * Drops "text" page OCR found in the artwork: eyes, hair or shading read as それは or …
     * Dialogue and narration are printed on paper (a white balloon or box), so nearly all of the
     * non-ink pixels around their glyphs are near-white and unsaturated; the art around a ghost
     * word is skin, hair or colour. Bubbles of punctuation only (…, ・, !) are dropped too: they
     * hold no word to look up, so a tap on them would only open an empty popup.
     */
    fun dropGhostBubbles(bitmap: Bitmap, bubbles: List<MangaOcrBubble>): List<MangaOcrBubble> {
        if (bitmap.isRecycled) return bubbles
        return bubbles.filter { bubble ->
            if (bubble.mainText.none { it.isLetterOrDigit() }) {
                Logger.log("MangaOCR: dropped punctuation-only bubble '${bubble.mainText}'")
                return@filter false
            }
            val paper = paperRatio(bitmap, bubble.boundingBox)
            if (paper < 0.6f) {
                Logger.log("MangaOCR: dropped '${bubble.mainText}' at ${bubble.boundingBox.toShortString()}: not on paper (${"%.2f".format(paper)})")
                false
            } else true
        }
    }

    /** Fraction of the non-ink pixels in [rect] that are paper: near-white and unsaturated. */
    private fun paperRatio(bitmap: Bitmap, rect: Rect): Float {
        val r = Rect(rect)
        if (!r.intersect(0, 0, bitmap.width, bitmap.height) || r.isEmpty) return 1f
        // Sample at most ~40k pixels.
        val step = max(1, kotlin.math.sqrt(r.width() * r.height() / 40_000.0).toInt())
        val row = IntArray(r.width())
        var paper = 0
        var other = 0
        var y = r.top
        while (y < r.bottom) {
            bitmap.getPixels(row, 0, r.width(), r.left, y, r.width(), 1)
            var i = 0
            while (i < row.size) {
                val c = row[i]
                val red = (c shr 16) and 0xFF
                val green = (c shr 8) and 0xFF
                val blue = c and 0xFF
                val lum = (red * 299 + green * 587 + blue * 114) / 1000
                if (lum > 110) {
                    val chroma = max(red, max(green, blue)) - min(red, min(green, blue))
                    if (lum >= 170 && chroma <= 45) paper++ else other++
                }
                i += step
            }
            y += step
        }
        val total = paper + other
        return if (total == 0) 1f else paper.toFloat() / total
    }

    /**
     * Whether a tap at ([x], [y]) is on printed ink (a glyph stroke within a few pixels) rather
     * than the empty paper of a balloon, so only taps on words open the popup.
     */
    fun isInkAt(bitmap: Bitmap, x: Int, y: Int, radius: Int = 5): Boolean {
        if (bitmap.isRecycled) return false
        for (dy in -radius..radius) for (dx in -radius..radius) {
            val px = x + dx
            val py = y + dy
            if (px !in 0 until bitmap.width || py !in 0 until bitmap.height) continue
            val c = bitmap.getPixel(px, py)
            val lum = (((c shr 16) and 0xFF) * 299 + ((c shr 8) and 0xFF) * 587 + (c and 0xFF) * 114) / 1000
            if (lum <= 110) return true
        }
        return false
    }

    /**
     * The speech balloon around a tapped point, for a tap where page OCR found no text: null when
     * the point is not inside a closed, bubble-sized light area.
     */
    fun findBalloonAt(bitmap: Bitmap, x: Int, y: Int): Rect? {
        if (bitmap.isRecycled || x !in 0 until bitmap.width || y !in 0 until bitmap.height) return null
        val seed = Rect(x - 9, y - 9, x + 9, y + 9)
        if (!seed.intersect(0, 0, bitmap.width, bitmap.height)) return null
        val balloon = findBalloonRect(bitmap, seed, (min(bitmap.width, bitmap.height) * 0.35f).toInt()) ?: return null
        val pageArea = bitmap.width.toLong() * bitmap.height
        if (balloon.width() < 24 || balloon.height() < 24) return null
        if (balloon.width().toLong() * balloon.height() > pageArea * 0.3) return null
        return balloon
    }

    /**
     * Reads one balloon that page OCR missed entirely and returns it as a bubble in the
     * coordinates of a page [outScaleX] x [outScaleY] the size of [bitmap], or null if it holds no
     * text. The tap then works like any other bubble, including the refine step.
     */
    suspend fun recognizeBalloon(
        context: Context,
        bitmap: Bitmap,
        balloon: Rect,
        filterFurigana: Boolean,
        outScaleX: Float = 1f,
        outScaleY: Float = 1f,
    ): MangaOcrBubble? = withContext(Dispatchers.IO) {
        val r = Rect(balloon.left - 4, balloon.top - 4, balloon.right + 4, balloon.bottom + 4)
        if (!r.intersect(0, 0, bitmap.width, bitmap.height)) return@withContext null
        val crop = runCatching { Bitmap.createBitmap(bitmap, r.left, r.top, r.width(), r.height()) }.getOrNull()
            ?: return@withContext null
        // Small balloons are upscaled so ML Kit sees readable glyphs.
        val enhanced = buildEnhancedOcrCrop(crop, minShortSide = 360, maxLongSide = 1600, contrast = 1.1f, grayscale = false)
        try {
            val bubble = recognizeMangaPage(enhanced, filterFurigana, singleBubble = true)
                .maxByOrNull { it.mainText.length }
                ?: return@withContext mangaOcrBubbleFor(context, crop, r, outScaleX, outScaleY)
            val fx = outScaleX * crop.width / enhanced.width
            val fy = outScaleY * crop.height / enhanced.height
            fun map(src: Rect) = Rect(
                (r.left * outScaleX + src.left * fx).toInt(),
                (r.top * outScaleY + src.top * fy).toInt(),
                (r.left * outScaleX + src.right * fx).toInt(),
                (r.top * outScaleY + src.bottom * fy).toInt(),
            )
            Logger.log("MangaOCR: missed balloon ${balloon.toShortString()} read as '${bubble.mainText}'")
            bubble.copy(
                boundingBox = map(bubble.boundingBox),
                charBoxes = bubble.charBoxes.map { it.copy(rect = map(it.rect)) },
                furigana = bubble.furigana.map { it.copy(boundingBox = map(it.boundingBox)) },
            )
        } finally {
            if (enhanced !== crop) enhanced.recycle()
            if (crop !== bitmap) crop.recycle()
        }
    }

    /**
     * When ML Kit finds nothing in a small balloon or text block (a short narration like それで),
     * Manga-OCR, if installed, reads it, and its characters are laid out evenly over the block
     * so the tap can still hit them.
     */
    private suspend fun mangaOcrBubbleFor(
        context: Context,
        crop: Bitmap,
        cropRect: Rect,
        outScaleX: Float,
        outScaleY: Float,
    ): MangaOcrBubble? {
        if (PrefManager.getVal<Int>(PrefName.ImmersionMangaOcrEngine) != ENGINE_MANGA_OCR || !MangaOcrOnnx.isInstalled(context)) return null
        val vertical = crop.height >= crop.width
        val text = MangaOcrOnnx.recognize(context, crop)?.let { sanitizeJapaneseOcrText(it, vertical) }
            ?.filterNot { it.isWhitespace() }
            ?.takeIf { it.isNotEmpty() } ?: return null
        val box = Rect(
            (cropRect.left * outScaleX).toInt(),
            (cropRect.top * outScaleY).toInt(),
            (cropRect.right * outScaleX).toInt(),
            (cropRect.bottom * outScaleY).toInt(),
        )
        val glyphs = mutableListOf<RawGlyph>()
        appendInterpolatedGlyphs(glyphs, text, box, vertical)
        Logger.log("MangaOCR: Manga-OCR read missed block ${cropRect.toShortString()} as '$text'")
        return MangaOcrBubble(
            mainText = text,
            boundingBox = box,
            isVertical = vertical,
            charBoxes = glyphs.mapIndexed { i, g -> OcrCharBox(charIndex = i, rect = g.rect) },
        )
    }

    private fun scaleRect(r: Rect, sx: Float, sy: Float): Rect = Rect(
        (r.left * sx).toInt(),
        (r.top * sy).toInt(),
        (r.right * sx).toInt(),
        (r.bottom * sy).toInt(),
    )

    private fun overlapArea(a: Rect, b: Rect): Long {
        val l = max(a.left, b.left)
        val t = max(a.top, b.top)
        val r = min(a.right, b.right)
        val bt = min(a.bottom, b.bottom)
        return if (r > l && bt > t) (r - l).toLong() * (bt - t).toLong() else 0L
    }

    /**
     * Checks whether a detected OCR line belongs to the original tapped bubble region (with a
     * small ~4% + 4px tolerance so boundary glyphs/ruby are retained while adjacent bubbles
     * caught inside the crop margin are discarded).
     */
    private fun isLineInsideRegion(lineRect: Rect, region: Rect): Boolean {
        if (region.width() <= 0 || region.height() <= 0) return true
        val tolX = max(4, (region.width() * 0.04f).toInt())
        val tolY = max(4, (region.height() * 0.04f).toInt())
        val expanded = Rect(region.left - tolX, region.top - tolY, region.right + tolX, region.bottom + tolY)
        if (expanded.contains(lineRect.centerX(), lineRect.centerY())) return true
        val lineArea = (lineRect.width().coerceAtLeast(1).toLong() * lineRect.height().coerceAtLeast(1).toLong())
        val inter = overlapArea(lineRect, expanded)
        return inter.toFloat() / lineArea.toFloat() >= 0.45f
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
        val visible = text.count { !it.isWhitespace() }
        val japaneseDominant = visible > 0 && text.count { isJapaneseChar(it) } * 2 >= visible
        for (tok in tokens) {
            if (!tok.isWord) {
                // Penalize stray ASCII / OCR noise punctuation like ':', ';', '.', ','
                if (tok.text.any { it in ":;.,|/\\@#\$%^&*" }) score -= 12
                continue
            }
            // Latin letters inside Japanese text are OCR ghosts, not words: short dictionary hits
            // such as a, i, no or to must not make a noisy reading win.
            if (japaneseDominant && tok.text.length <= 2 && tok.text.all { it.code < 0x80 && it.isLetterOrDigit() } &&
                !tok.text.all { it.isDigit() }
            ) {
                score -= 15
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

            // Ruby kana are tiny and get misread more often than the kanji beside them (ぼく read
            // as まく over 僕, きら as さら over 嫌い). When the run already has a dictionary reading
            // one kana away from the ruby, the ruby is the misread one and the kanji stay.
            fun closeToRuby(s: Int, len: Int): Boolean {
                val part = String(chars, s, len)
                if (part.any { it in KANJI_LOOKALIKE_KANA }) return false
                return okuriganaAfter(s + len).any { okuri ->
                    val target = reading + okuri
                    lookup(part + okuri).any { e ->
                        e.term == part + okuri && e.reading.length == target.length && hammingDistance(e.reading, target) <= 1
                    }
                }
            }
            if (parts.any { (s, len) -> closeToRuby(s, len) }) {
                Logger.log("MangaOCR: ruby '$reading' looks misread, kept '${String(chars, runStart, runEnd - runStart)}'")
                continue
            }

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
        /** Glyphs are already in reading order (Lens): keep it instead of re-sorting by box. */
        val ordered: Boolean = false,
    )

    private fun buildLayoutAwareBubbles(
        visionText: Text,
        filterFurigana: Boolean,
        forceVertical: Boolean? = null,
        singleBubble: Boolean = false,
        keepInsideRect: Rect? = null,
        bitmap: Bitmap? = null,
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

        val keptLines = if (keepInsideRect != null) {
            rawLines.filter { isLineInsideRegion(it.rect, keepInsideRect) }.ifEmpty { rawLines }
        } else {
            rawLines
        }

        // A tapped-bubble crop holds one bubble: keep all its columns together so they are read
        // in order, instead of splitting them into clusters and joining those by length.
        val clusters = if (singleBubble) listOf(keptLines) else clusterLinesIntoBubbles(keptLines, bitmap)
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
     * Groups ML Kit lines into speech-bubble clusters using local pair scale (avoiding page-wide
     * inflation from oversized SFX/titles) and a fast dark-ink bubble-border check so separate
     * adjacent bubbles never merge into one.
     */
    private fun clusterLinesIntoBubbles(
        lines: List<RawLine>,
        bitmap: Bitmap? = null,
        groups: List<Int>? = null,
    ): List<List<RawLine>> {
        val n = lines.size
        if (n <= 1) return listOf(lines)

        val usableBitmap = bitmap?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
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
                    // Local pair scale keeps adjacent columns + furigana together without letting
                    // a single huge SFX/title on the page bridge unrelated normal-size bubbles.
                    val refScale = max(aThick, bThick).coerceAtLeast(14f)

                    val dx = rectGap(a.rect.left, a.rect.right, b.rect.left, b.rect.right)
                    val dy = rectGap(a.rect.top, a.rect.bottom, b.rect.top, b.rect.bottom)

                    // Vertical columns sit close horizontally and overlap vertically;
                    // horizontal lines sit close vertically and overlap horizontally.
                    val closeHorizontalNeighbor = dx <= refScale * 1.45f && dy <= refScale * 0.9f
                    val closeVerticalNeighbor = dy <= refScale * 1.45f && dx <= refScale * 0.9f
                    // Narration set in parallel columns of the same size, without a balloon, is
                    // spaced more loosely than dialogue (最近 | はじめてわかったんじゃ, 血は暖かくて |
                    // 気持ちがいい…): parallel lines of similar thickness that share most of their
                    // length join at up to 2.2 line widths apart.
                    val ratio = max(aThick, bThick) / min(aThick, bThick)
                    val aVert = a.rect.height() > a.rect.width()
                    val bVert = b.rect.height() > b.rect.width()
                    val sharedLength = if (aVert) {
                        min(a.rect.bottom, b.rect.bottom) - max(a.rect.top, b.rect.top)
                    } else {
                        min(a.rect.right, b.rect.right) - max(a.rect.left, b.rect.left)
                    }
                    val shorter = if (aVert) min(a.rect.height(), b.rect.height()) else min(a.rect.width(), b.rect.width())
                    val parallelNarration = aVert == bVert && ratio <= 1.35f &&
                        sharedLength >= shorter * 0.4f &&
                        (if (aVert) dx <= refScale * 2.2f && dy == 0f else dy <= refScale * 2.2f && dx == 0f)
                    // Lines the recognizer itself put in one text block (a Lens paragraph) stay together.
                    val sameGroup = groups != null && groups[cur] == groups[j]
                    if (sameGroup || ((closeHorizontalNeighbor || closeVerticalNeighbor || parallelNarration) &&
                            (usableBitmap == null || !hasDarkBorderBetween(usableBitmap, a.rect, b.rect)))
                    ) {
                        visited[j] = true
                        queue.add(j)
                    }
                }
            }
            clusters.add(group)
        }
        return clusters
    }

    /**
     * Samples pixels along the gap between two close OCR lines to detect a dark ink speech-bubble
     * outline separating light interiors (white -> black border -> white).
     */
    private fun hasDarkBorderBetween(bitmap: Bitmap, a: Rect, b: Rect): Boolean {
        val gapX = rectGap(a.left, a.right, b.left, b.right)
        val gapY = rectGap(a.top, a.bottom, b.top, b.bottom)
        if (gapX < 4f && gapY < 4f) return false

        val horizontal = gapX >= gapY
        val w = bitmap.width
        val h = bitmap.height

        fun luminance(px: Int, py: Int): Int {
            val c = bitmap.getPixel(px.coerceIn(0, w - 1), py.coerceIn(0, h - 1))
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val bl = c and 0xFF
            return (r * 299 + g * 587 + bl * 114) / 1000
        }

        val samples = 11
        val borderHits: Int
        if (horizontal) {
            val startX = min(a.right, b.right)
            val endX = max(a.left, b.left)
            if (endX - startX < 4) return false
            val overlapTop = max(a.top, b.top)
            val overlapBottom = min(a.bottom, b.bottom)
            val baseY = if (overlapBottom > overlapTop) {
                (overlapTop + overlapBottom) / 2
            } else {
                (a.centerY() + b.centerY()) / 2
            }
            val span = if (overlapBottom > overlapTop) ((overlapBottom - overlapTop) * 0.2f).toInt() else 6
            val ys = intArrayOf(baseY - span, baseY, baseY + span)
            borderHits = ys.count { y -> hasLightDarkLightTransition(samples) { t -> luminance(startX + ((endX - startX) * t).toInt(), y) } }
        } else {
            val startY = min(a.bottom, b.bottom)
            val endY = max(a.top, b.top)
            if (endY - startY < 4) return false
            val overlapLeft = max(a.left, b.left)
            val overlapRight = min(a.right, b.right)
            val baseX = if (overlapRight > overlapLeft) {
                (overlapLeft + overlapRight) / 2
            } else {
                (a.centerX() + b.centerX()) / 2
            }
            val span = if (overlapRight > overlapLeft) ((overlapRight - overlapLeft) * 0.2f).toInt() else 6
            val xs = intArrayOf(baseX - span, baseX, baseX + span)
            borderHits = xs.count { x -> hasLightDarkLightTransition(samples) { t -> luminance(x, startY + ((endY - startY) * t).toInt()) } }
        }
        return borderHits >= 2
    }

    private inline fun hasLightDarkLightTransition(samples: Int, lumAt: (Float) -> Int): Boolean {
        var sawLightBefore = false
        var sawDark = false
        for (i in 0 until samples) {
            val lum = lumAt(i.toFloat() / (samples - 1).coerceAtLeast(1))
            when {
                !sawDark && lum >= 180 -> sawLightBefore = true
                sawLightBefore && !sawDark && lum <= 85 -> sawDark = true
                sawDark && lum >= 180 -> return true
            }
        }
        return false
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

        val orderedGlyphs = orderedMain.flatMap { line ->
            when {
                line.ordered -> line.glyphs
                isVertical -> line.glyphs.sortedBy { it.rect.centerY() }
                else -> line.glyphs.sortedBy { it.rect.centerX() }
            }
        }
        // Drop ghost Latin glyphs and turn misread long-vowel bars back into ー before the text and
        // its character boxes are built, so the two stay aligned.
        val fixes = sanitizeJapaneseChars(orderedGlyphs.map { it.ch }.toCharArray(), isVertical)
        val cleanGlyphs = orderedGlyphs.mapIndexedNotNull { i, g ->
            val c = fixes?.get(i) ?: g.ch
            if (c == DROP_CHAR) null else if (c == g.ch) g else g.copy(ch = c)
        }
        for (g in cleanGlyphs) {
            val idx = textBuilder.length
            textBuilder.append(g.ch)
            charBoxes.add(OcrCharBox(charIndex = idx, rect = g.rect))
            unionLeft = min(unionLeft, g.rect.left)
            unionTop = min(unionTop, g.rect.top)
            unionRight = max(unionRight, g.rect.right)
            unionBottom = max(unionBottom, g.rect.bottom)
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
            // Ruby is kana only, so a misread dot or stroke read as a Latin letter is dropped.
            val reading = orderedFuri.map { it.ch }.filter { isRubyKana(it) }.joinToString("").trim()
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
        // Lens lines of two or more characters show the crop's real direction (a column is tall, a
        // row is wide). The page-wide ML Kit guess is only used when they do not clearly agree.
        val vertWeight = lines.filter { it.text.length >= 2 && isVert(it.rect) }.sumOf { it.text.length }
        val horizWeight = lines.filter { it.text.length >= 2 && isHoriz(it.rect) }.sumOf { it.text.length }
        val lensVertical = when {
            vertWeight + horizWeight == 0 -> null
            vertWeight >= (vertWeight + horizWeight) * 2 / 3.0 -> true
            horizWeight >= (vertWeight + horizWeight) * 2 / 3.0 -> false
            else -> null
        }
        val verticalBubble = lensVertical ?: forceVertical ?: (lines.count { isVert(it.rect) } >= lines.count { isHoriz(it.rect) })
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
        // Lens can return the same text twice (嫌い!! plus a separate !! over the same spot), which
        // doubled it in the bubble. A line mostly inside a longer line holding its text is dropped.
        val unique = kept.filterNot { line ->
            val area = line.rect.width().toLong() * line.rect.height().toLong()
            kept.any { other ->
                other !== line && other.text.length >= line.text.length && other.text.contains(line.text) &&
                    (other.text.length > line.text.length || kept.indexOf(other) < kept.indexOf(line)) &&
                    area > 0 && overlapArea(line.rect, other.rect) >= area * 0.6f
            }
        }
        // Glyph boxes follow the bubble's direction, not each line's own shape: a two-character
        // word in a vertical column is nearly square and was laid out sideways before.
        val rawLines = unique.mapNotNull { line ->
            val glyphs = mutableListOf<RawGlyph>()
            for (word in line.words) appendInterpolatedGlyphs(glyphs, word.text, word.rect, verticalBubble)
            if (glyphs.isEmpty()) null else RawLine(text = line.text, rect = Rect(line.rect), glyphs = glyphs, ordered = true)
        }
        if (rawLines.isEmpty()) return null
        return assembleBubble(rawLines, filterFurigana, verticalBubble)
    }

    /**
     * Groups line pieces that share one column (vertical) or one row (horizontal) by nearest
     * centre on the cross axis, never by chaining: every piece joins the single closest column
     * within 0.6 of a character's width, so one shifted piece can no longer bridge two columns and
     * interleave their words. Short orphans (a particle, small kana, ー or punctuation that ML Kit
     * split off) join the nearest column within 0.9 of a character instead of opening a column of
     * their own that would be read out of order. Groups come back in reading order: right-to-left
     * for vertical text, top-to-bottom for horizontal text.
     */
    private fun groupIntoColumns(lines: List<RawLine>, isVertical: Boolean): List<List<RawLine>> {
        if (lines.size <= 1) return listOf(lines)
        fun cross(l: RawLine) = if (isVertical) l.rect.exactCenterX() else l.rect.exactCenterY()
        fun thick(l: RawLine) = (if (isVertical) l.rect.width() else l.rect.height()).coerceAtLeast(1).toFloat()
        fun weight(l: RawLine) = l.glyphs.size.coerceAtLeast(1)

        val anchorsByLength = lines.filter { weight(it) >= 2 }
        val thicknessSource = anchorsByLength.ifEmpty { lines }.map { thick(it) }.sorted()
        val charThick = thicknessSource[thicknessSource.size / 2].coerceAtLeast(4f)

        class Column {
            val members = mutableListOf<RawLine>()
            var center = 0f
            fun add(l: RawLine) {
                members.add(l)
                // Length-weighted centre: a long column piece outweighs one offset glyph.
                val total = members.sumOf { weight(it) }.toFloat()
                center = members.sumOf { (cross(it) * weight(it)).toDouble() }.toFloat() / total
            }
        }

        val columns = mutableListOf<Column>()
        fun nearest(l: RawLine): Pair<Column, Float>? =
            columns.map { it to abs(it.center - cross(l)) }.minByOrNull { it.second }

        val anchors = anchorsByLength.ifEmpty { lines }.sortedByDescending { weight(it) }
        val orphans = if (anchorsByLength.isEmpty()) emptyList() else lines.filter { weight(it) < 2 }
        for (line in anchors) {
            val hit = nearest(line)
            if (hit != null && hit.second <= charThick * 0.6f) hit.first.add(line)
            else columns.add(Column().also { it.add(line) })
        }
        for (line in orphans) {
            val hit = nearest(line)
            if (hit != null && hit.second <= charThick * 0.9f) hit.first.add(line)
            else columns.add(Column().also { it.add(line) })
        }
        return if (isVertical) {
            columns.sortedByDescending { it.center }.map { it.members }
        } else {
            columns.sortedBy { it.center }.map { it.members }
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

    private fun isRubyKana(c: Char): Boolean =
        c in '\u3041'..'\u3096' || c in '\u30A1'..'\u30FA' ||
            c == 'ー' || c == 'ゝ' || c == 'ゞ' || c == 'ヽ' || c == 'ヾ' || c == '・'

    /**
     * Whether a line is ruby: kana only, allowing a stray ASCII mark ML Kit read from a dot or a
     * stroke (one, or up to a quarter of the line) so that one noisy pixel does not dump a whole
     * furigana column into the main text. Any kanji or other character means main text.
     */
    private fun isPureKanaRuby(text: String): Boolean {
        if (text.isBlank()) return false
        var kanaCount = 0
        var noise = 0
        for (c in text) {
            when {
                c in '\u3041'..'\u3096' || c in '\u30A1'..'\u30FA' -> kanaCount++
                isRubyKana(c) -> {}
                c.code < 0x80 && !c.isWhitespace() -> noise++
                else -> return false
            }
        }
        if (kanaCount == 0) return false
        return noise == 0 || (noise == 1 && kanaCount >= 2) || kanaCount * 4 >= (kanaCount + noise) * 3
    }

    private fun isJapaneseChar(c: Char): Boolean =
        c in '\u3040'..'\u309F' || c in '\u30A0'..'\u30FF' || c in '\u4E00'..'\u9FFF' ||
            c in '\u3400'..'\u4DBF' || c == '々' || c == 'ヶ'

    private fun isKanaChar(c: Char): Boolean = c in '\u3041'..'\u3096' || c in '\u30A1'..'\u30FA'

    /**
     * Decides, for a Japanese-dominant string, which OCR glyphs are ghost Latin noise. Returns null
     * when nothing changes, else one entry per input char: the char to keep, a replacement (ー), or
     * [DROP_CHAR].
     * - A bar read as |, I or l after kana in vertical text (or -, _ in horizontal text) is the
     *   long-vowel mark ー; 1 is only taken for ー after katakana, so あと1つ keeps its number.
     * - A lone ASCII letter or mark, or a two-character run that is not upper case or digits
     *   (HP, OK and 10 stay, as does a capital before katakana as in Tシャツ), is OCR noise and
     *   is dropped. Runs of three or more, digits and ! ?
     *   are kept as real text.
     */
    private fun sanitizeJapaneseChars(chars: CharArray, isVertical: Boolean): CharArray? {
        if (chars.isEmpty()) return null
        val visible = chars.count { !it.isWhitespace() }
        val japanese = chars.count { isJapaneseChar(it) }
        if (visible == 0 || japanese * 2 < visible) return null

        val out = chars.copyOf()
        var changed = false
        fun isAsciiNoiseCandidate(c: Char) = c.code in 0x21..0x7E && c != '!' && c != '?'

        // A wave dash comes back as ASCII ~ (いっタァ~!!); it is the Japanese 〜, not noise.
        for (i in out.indices) {
            if (out[i] == '~' || out[i] == '\uFF5E') {
                out[i] = '〜'
                changed = true
            }
        }

        // Long-vowel bars first, so they are not dropped as noise below.
        for (i in out.indices) {
            val c = out[i]
            val prev = out.getOrNull(i - 1) ?: continue
            val bar = if (isVertical) c == '|' || c == 'I' || c == 'l' else c == '-' || c == '_'
            val prevKatakana = prev in '\u30A1'..'\u30FA'
            if ((bar && isKanaChar(prev)) || (c == '1' && prevKatakana && isVertical)) {
                out[i] = 'ー'
                changed = true
            }
        }

        // Two or more dots next to Japanese are an ellipsis ML Kit read as ASCII (ハンターの..).
        var d = 0
        while (d < out.size) {
            if (out[d] != '.') { d++; continue }
            var e = d
            while (e < out.size && out[e] == '.') e++
            val nearJapanese = (d > 0 && isJapaneseChar(out[d - 1])) || (e < out.size && isJapaneseChar(out[e]))
            if (e - d >= 2 && nearJapanese) {
                out[d] = '…'
                for (k in d + 1 until e) out[k] = DROP_CHAR
                changed = true
            }
            d = e
        }

        var i = 0
        while (i < out.size) {
            if (!isAsciiNoiseCandidate(out[i])) { i++; continue }
            var j = i
            while (j < out.size && isAsciiNoiseCandidate(out[j])) j++
            val run = String(out, i, j - i)
            val touchesJapanese = (i > 0 && isJapaneseChar(out[i - 1])) || (j < out.size && isJapaneseChar(out[j]))
            val keep = when {
                !touchesJapanese -> true
                run.length >= 3 -> true
                run.all { it.isDigit() } -> true
                run.length == 2 && run.all { it in 'A'..'Z' } -> true
                // A capital letter leading katakana is real text: Tシャツ, Sランク, Xデー.
                run.length == 1 && run[0] in 'A'..'Z' && out.getOrNull(j)?.let { it in '\u30A1'..'\u30FA' } == true -> true
                else -> false
            }
            if (!keep) {
                for (k in i until j) out[k] = DROP_CHAR
                changed = true
            }
            i = j
        }
        return if (changed) out else null
    }

    /**
     * Removes ghost Latin noise from text-only OCR output (Gemini), with the same rules as the
     * glyph-level clean-up ML Kit and Lens bubbles get.
     */
    fun sanitizeJapaneseOcrText(text: String, isVertical: Boolean = true): String {
        val fixes = sanitizeJapaneseChars(text.toCharArray(), isVertical) ?: return text
        return String(fixes.filter { it != DROP_CHAR }.toCharArray())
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
