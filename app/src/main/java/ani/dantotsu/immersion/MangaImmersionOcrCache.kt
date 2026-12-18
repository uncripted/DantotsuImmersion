package ani.dantotsu.immersion

import android.graphics.Bitmap
import android.graphics.RectF

data class PageOcrResult(
    val imageWidth: Int,
    val imageHeight: Int,
    val blocks: List<OcrTextBlock>,
)

/**
 * Lightweight LRU cache of auto-detected OCR text regions per manga page URL,
 * enabling single-tap word lookup without manual OCR box drawing.
 */
class MangaImmersionOcrCache(private val maxEntries: Int = 8) {
    private val cache = object : LinkedHashMap<String, PageOcrResult>(maxEntries, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PageOcrResult>?): Boolean =
            size > maxEntries
    }

    @Synchronized
    fun get(url: String): PageOcrResult? = cache[url]

    @Synchronized
    fun put(url: String, result: PageOcrResult) {
        cache[url] = result
    }

    suspend fun getOrRecognize(url: String, bitmap: Bitmap): PageOcrResult {
        get(url)?.let { return it }
        val blocks = ImmersionOcrHelper.recognizeBlocks(bitmap)
        val result = PageOcrResult(bitmap.width, bitmap.height, blocks)
        put(url, result)
        return result
    }

    /**
     * Finds the OCR text block hit by a screen tap (tapX, tapY) on a view of size (viewW, viewH)
     * displaying an aspect-fit manga page. Returns null if no text block was tapped.
     */
    fun hitTestBlock(
        result: PageOcrResult,
        tapX: Float,
        tapY: Float,
        viewW: Float,
        viewH: Float,
    ): OcrTextBlock? {
        if (result.blocks.isEmpty() || result.imageWidth <= 0 || result.imageHeight <= 0 || viewW <= 0f || viewH <= 0f) {
            return null
        }
        val scale = minOf(viewW / result.imageWidth, viewH / result.imageHeight)
        val drawnW = result.imageWidth * scale
        val drawnH = result.imageHeight * scale
        val offsetX = (viewW - drawnW) / 2f
        val offsetY = (viewH - drawnH) / 2f

        val imgX = (tapX - offsetX) / scale
        val imgY = (tapY - offsetY) / scale
        if (imgX < 0f || imgY < 0f || imgX > result.imageWidth || imgY > result.imageHeight) return null

        val pad = 14f / scale
        return result.blocks.firstOrNull { block ->
            val r = RectF(
                block.boundingBox.left - pad,
                block.boundingBox.top - pad,
                block.boundingBox.right + pad,
                block.boundingBox.bottom + pad,
            )
            r.contains(imgX, imgY)
        }
    }
}
