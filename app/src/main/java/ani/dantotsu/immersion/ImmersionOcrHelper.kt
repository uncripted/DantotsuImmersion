package ani.dantotsu.immersion

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

data class OcrTextBlock(
    val text: String,
    val boundingBox: Rect,
)

/**
 * On-device Japanese OCR helper backed by ML Kit Japanese Text Recognition.
 * Used for both automatic manga text-region detection and hardcoded video subtitle OCR fallback.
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
}
