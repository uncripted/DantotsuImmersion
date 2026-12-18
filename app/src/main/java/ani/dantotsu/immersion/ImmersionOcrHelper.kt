package ani.dantotsu.immersion

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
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
    ): List<MangaOcrBubble> = suspendCancellableCoroutine { cont ->
        val image = InputImage.fromBitmap(bitmap, 0)
        recognizer.process(image)
            .addOnSuccessListener { visionText ->
                val bubbles = buildLayoutAwareBubbles(visionText, filterFurigana)
                if (cont.isActive) cont.resume(bubbles)
            }
            .addOnFailureListener {
                if (cont.isActive) cont.resume(emptyList())
            }
    }

    /** Crops the bottom 30% of a video frame (typical subtitle band) and runs Japanese OCR. */
    suspend fun recognizeSubtitleBand(frame: Bitmap): String {
        val top = (frame.height * 0.68f).toInt().coerceIn(0, (frame.height - 1).coerceAtLeast(0))
        val height = (frame.height - top).coerceAtLeast(1)
        val cropped = Bitmap.createBitmap(frame, 0, top, frame.width, height)
        return try {
            recognizeBlocks(cropped).joinToString(" ") { it.text }.trim()
        } finally {
            if (cropped != frame) cropped.recycle()
        }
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

        val clusters = clusterLinesIntoBubbles(rawLines)
        return clusters.mapNotNull { cluster ->
            assembleBubble(cluster, filterFurigana)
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
    ): MangaOcrBubble? {
        if (cluster.isEmpty()) return null

        val isVertical = detectVerticalLayout(cluster)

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
        val orderedMain = if (isVertical) {
            mainLines.sortedWith(
                compareByDescending<RawLine> { it.rect.centerX() }
                    .thenBy { it.rect.top }
            )
        } else {
            mainLines.sortedWith(
                compareBy<RawLine> { it.rect.centerY() }
                    .thenBy { it.rect.left }
            )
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
