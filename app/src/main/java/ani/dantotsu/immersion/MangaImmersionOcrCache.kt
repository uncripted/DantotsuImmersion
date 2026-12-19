package ani.dantotsu.immersion

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import ani.dantotsu.settings.saving.PrefManager
import ani.dantotsu.settings.saving.PrefName
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.ConcurrentHashMap

data class PageOcrResult(
    val imageWidth: Int,
    val imageHeight: Int,
    val filterFurigana: Boolean,
    val bubbles: List<MangaOcrBubble>,
)

data class MangaOcrTapHit(
    val bubble: MangaOcrBubble,
    val sentence: String,
    val startOffset: Int,
    val endOffset: Int,
    val isFuriganaHit: Boolean,
    val furiganaReadings: List<String>,
    val bubbleTokens: List<SubtitleToken>,
)

/**
 * Lightweight LRU cache of layout-aware & furigana-aware OCR results per manga page URL,
 * with in-flight deduplication and source-coordinate hit-testing for accurate on-click lookup
 * across vertical scroll, paged, dual-page, and zoomed views.
 */
class MangaImmersionOcrCache(private val maxEntries: Int = 30) {
    private val cache = object : LinkedHashMap<String, PageOcrResult>(maxEntries, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PageOcrResult>?): Boolean =
            size > maxEntries
    }

    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<PageOcrResult>>()

    @Synchronized
    fun get(url: String, filterFurigana: Boolean): PageOcrResult? {
        return cache[url]?.takeIf { it.filterFurigana == filterFurigana }
    }

    @Synchronized
    fun put(url: String, result: PageOcrResult) {
        cache[url] = result
    }

    @Synchronized
    fun clear() {
        cache.clear()
    }

    suspend fun getOrRecognize(
        url: String,
        bitmap: Bitmap,
        filterFurigana: Boolean = true,
    ): PageOcrResult {
        get(url, filterFurigana)?.let { return it }

        val key = "$url|$filterFurigana"
        val newDeferred = CompletableDeferred<PageOcrResult>()
        val existing = inFlight.putIfAbsent(key, newDeferred)
        if (existing != null) return existing.await()

        return try {
            val useLensPage = PrefManager.getVal<Int>(PrefName.ImmersionMangaOcrEngine) == ImmersionOcrHelper.ENGINE_GOOGLE_LENS &&
                PrefManager.getVal<Boolean>(PrefName.ImmersionMangaLensFullPage)
            val bubbles = ImmersionOcrHelper.dropGhostBubbles(
                bitmap,
                (if (useLensPage) ImmersionOcrHelper.recognizeMangaPageWithLens(bitmap, filterFurigana) else null)
                    ?: ImmersionOcrHelper.recognizeMangaPage(bitmap, filterFurigana),
            )
            val result = PageOcrResult(
                imageWidth = bitmap.width,
                imageHeight = bitmap.height,
                filterFurigana = filterFurigana,
                bubbles = bubbles,
            )
            put(url, result)
            newDeferred.complete(result)
            result
        } catch (t: Throwable) {
            newDeferred.completeExceptionally(t)
            throw t
        } finally {
            inFlight.remove(key, newDeferred)
        }
    }

    /**
     * Hit-tests an exact source-bitmap coordinate `(srcX, srcY)` (mapped from
     * `SubsamplingScaleImageView.viewToSourceCoord`) against detected furigana and main text
     * glyphs. Uses tight glyph-level hitboxes so tapping blank art or margins never misfires.
     */
    fun hitTestSourcePoint(
        context: Context,
        result: PageOcrResult,
        srcX: Float,
        srcY: Float,
    ): MangaOcrTapHit? {
        if (result.bubbles.isEmpty() || result.imageWidth <= 0 || result.imageHeight <= 0) {
            return null
        }
        if (srcX < 0f || srcY < 0f || srcX > result.imageWidth || srcY > result.imageHeight) {
            return null
        }

        // Scale tolerances gently relative to image width so high-res and low-res scans feel identical.
        val scaleUnit = (result.imageWidth / 1000f).coerceIn(0.6f, 2.2f)
        val furiganaPad = 6f * scaleUnit
        val glyphPad = 10f * scaleUnit
        val bubbleFallbackDistSq = (26f * scaleUnit) * (26f * scaleUnit)

        // 1. Nearest main-text glyph whose padded box holds the tap.
        var matchedBubble: MangaOcrBubble? = null
        var matchedCharIndex = -1
        var bestDistSq = Float.MAX_VALUE

        for (bubble in result.bubbles) {
            val bubbleBounds = expandedRect(bubble.boundingBox, 24f * scaleUnit)
            if (!bubbleBounds.contains(srcX, srcY)) continue

            for (cb in bubble.charBoxes) {
                val r = expandedRect(cb.rect, glyphPad)
                if (r.contains(srcX, srcY)) {
                    val dx = srcX - cb.rect.centerX()
                    val dy = srcY - cb.rect.centerY()
                    val d2 = dx * dx + dy * dy
                    if (d2 < bestDistSq) {
                        bestDistSq = d2
                        matchedBubble = bubble
                        matchedCharIndex = cb.charIndex
                    }
                }
            }
        }

        // 2. A tap on a furigana ruby opens its whole bubble with the word the ruby annotates
        // selected (助ける for たす), not the bare ruby, so the sentence is never lost. The reading
        // stays one tap away in the popup's ruby chips.
        if (matchedBubble == null) {
            for (bubble in result.bubbles) {
                val furi = bubble.furigana.firstOrNull { expandedRect(it.boundingBox, furiganaPad).contains(srcX, srcY) }
                    ?: continue
                matchedBubble = bubble
                matchedCharIndex = furi.anchorCharIndex
                break
            }
        }

        // 3. Soft fallback only if tap landed strictly inside a bubble rect & close to a glyph.
        // Taps in the empty space between columns open nothing: only words open the popup.
        if (matchedBubble == null) {
            for (bubble in result.bubbles) {
                if (!expandedRect(bubble.boundingBox, 6f * scaleUnit).contains(srcX, srcY)) continue
                for (cb in bubble.charBoxes) {
                    val dx = srcX - cb.rect.centerX()
                    val dy = srcY - cb.rect.centerY()
                    val d2 = dx * dx + dy * dy
                    if (d2 <= bubbleFallbackDistSq && d2 < bestDistSq) {
                        bestDistSq = d2
                        matchedBubble = bubble
                        matchedCharIndex = cb.charIndex
                    }
                }
            }
        }

        val bubble = matchedBubble ?: return null
        val safeIdx = matchedCharIndex.coerceIn(0, (bubble.mainText.length - 1).coerceAtLeast(0))

        // Tokenize the clean main bubble sentence (furigana already excluded!) and snap to the full word.
        val tokens = JapaneseLookupEngine.tokenize(context, bubble.mainText)
        val hitToken = tokens.firstOrNull { safeIdx in it.start until it.end && it.isWord }
            ?: tokens.firstOrNull { safeIdx in it.start until it.end }
            ?: tokens.minByOrNull { tok ->
                val mid = (tok.start + tok.end) / 2
                kotlin.math.abs(mid - safeIdx)
            }

        val (start, end) = if (hitToken != null) {
            hitToken.start to hitToken.end
        } else {
            safeIdx to (safeIdx + 1).coerceAtMost(bubble.mainText.length)
        }

        return MangaOcrTapHit(
            bubble = bubble,
            sentence = bubble.mainText,
            startOffset = start.coerceIn(0, bubble.mainText.length),
            endOffset = end.coerceIn(start.coerceIn(0, bubble.mainText.length), bubble.mainText.length),
            isFuriganaHit = false,
            furiganaReadings = bubble.furigana.map { it.reading }.distinct(),
            bubbleTokens = tokens,
        )
    }

    /**
     * Resolves a crop-space coordinate `(cropX, cropY)` directly against a refined bubble's
     * `charBoxes`, returning `(tokens, startOffset, endOffset)` or `null` if no glyph is close.
     */
    fun hitTestRefinedBubblePoint(
        context: Context,
        bubble: MangaOcrBubble,
        cropX: Float,
        cropY: Float,
    ): Triple<List<SubtitleToken>, Int, Int>? {
        if (bubble.mainText.isBlank() || bubble.charBoxes.isEmpty()) return null
        val best = bubble.charBoxes.minByOrNull { cb ->
            val dx = cropX - cb.rect.centerX()
            val dy = cropY - cb.rect.centerY()
            dx * dx + dy * dy
        } ?: return null
        val charSize = bubble.charBoxes
            .map { kotlin.math.max(it.rect.width(), it.rect.height()) }
            .filter { it > 0 }
            .sorted()
            .let { if (it.isEmpty()) 40 else it[it.size / 2] }
            .toFloat()
        val maxDist = (charSize * 2.5f).coerceAtLeast(48f)
        val dx = cropX - best.rect.centerX()
        val dy = cropY - best.rect.centerY()
        if (dx * dx + dy * dy > maxDist * maxDist) return null

        val safeIdx = best.charIndex.coerceIn(0, (bubble.mainText.length - 1).coerceAtLeast(0))
        val tokens = JapaneseLookupEngine.tokenize(context, bubble.mainText)
        val hitToken = tokens.firstOrNull { safeIdx in it.start until it.end && it.isWord }
            ?: tokens.firstOrNull { safeIdx in it.start until it.end }
            ?: tokens.minByOrNull { tok ->
                val mid = (tok.start + tok.end) / 2
                kotlin.math.abs(mid - safeIdx)
            }
        val (start, end) = if (hitToken != null) {
            hitToken.start to hitToken.end
        } else {
            safeIdx to (safeIdx + 1).coerceAtMost(bubble.mainText.length)
        }
        return Triple(
            tokens,
            start.coerceIn(0, bubble.mainText.length),
            end.coerceIn(start.coerceIn(0, bubble.mainText.length), bubble.mainText.length),
        )
    }

    private fun expandedRect(r: Rect, pad: Float): RectF {
        return RectF(r.left - pad, r.top - pad, r.right + pad, r.bottom + pad)
    }
}
