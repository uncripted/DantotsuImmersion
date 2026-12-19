package ani.dantotsu.immersion

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import ani.dantotsu.util.Logger
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * Offline manga OCR with Manga-OCR (kha-white/manga-ocr, Apache-2.0): a ViT encoder and a BERT
 * decoder trained on Japanese manga speech bubbles. It reads vertical and horizontal text in
 * order, leaves furigana out and does not produce ghost Latin letters, so a tapped bubble is read
 * the way it is printed without any network.
 *
 * The model is not in the APK: the int8 ONNX export from onnx-community/manga-ocr-base-ONNX
 * (about 117 MB) and the original vocab.txt are downloaded on request into app storage.
 * Preprocessing and decoding follow manga_ocr's `MangaOcr.__call__`: grayscale to RGB, 224x224,
 * normalised to -1..1, then greedy decoding from [CLS] until [SEP].
 */
object MangaOcrOnnx {

    private const val BASE = "https://huggingface.co"
    private val FILES = listOf(
        ModelFile("encoder.onnx", "$BASE/onnx-community/manga-ocr-base-ONNX/resolve/main/onnx/encoder_model_quantized.onnx", 86_967_767L),
        ModelFile("decoder.onnx", "$BASE/onnx-community/manga-ocr-base-ONNX/resolve/main/onnx/decoder_model_quantized.onnx", 29_627_936L),
        ModelFile("vocab.txt", "$BASE/kha-white/manga-ocr-base/resolve/main/vocab.txt", 24_072L),
    )
    /** Total download size, for the settings row. */
    val DOWNLOAD_BYTES: Long = FILES.sumOf { it.size }

    private const val IMAGE_SIZE = 224
    private const val START_TOKEN = 2L // [CLS]
    private const val END_TOKEN = 3L // [SEP]
    private const val MAX_TOKENS = 300

    private data class ModelFile(val name: String, val url: String, val size: Long)

    private class Model(
        val env: OrtEnvironment,
        val encoder: OrtSession,
        val decoder: OrtSession,
        val vocab: List<String>,
    )

    private val lock = Mutex()
    private var model: Model? = null

    /** Download progress 0..1 while a download runs, else null. */
    @Volatile
    var downloadProgress: Float? = null
        private set

    private fun dir(context: Context) = File(context.filesDir, "manga_ocr")

    fun isInstalled(context: Context): Boolean =
        FILES.all { File(dir(context), it.name).let { f -> f.isFile && f.length() == it.size } }

    /**
     * Downloads the model files that are missing, reporting [downloadProgress]. Returns true when
     * every file is in place. Files are written to a temporary name first, so a cancelled or
     * failed download never leaves a broken model behind.
     */
    suspend fun download(context: Context): Boolean = withContext(Dispatchers.IO) {
        val target = dir(context).apply { mkdirs() }
        val client = Injekt.get<NetworkHelper>().client
        var done = FILES.filter { File(target, it.name).length() == it.size }.sumOf { it.size }
        downloadProgress = done.toFloat() / DOWNLOAD_BYTES
        try {
            for (file in FILES) {
                val out = File(target, file.name)
                if (out.length() == file.size) continue
                val tmp = File(target, file.name + ".part")
                client.newCall(Request.Builder().url(file.url).build()).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        Logger.log("MangaOcrOnnx: ${file.name} HTTP ${resp.code}")
                        return@withContext false
                    }
                    resp.body.byteStream().use { input ->
                        tmp.outputStream().use { output ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                output.write(buf, 0, n)
                                done += n
                                downloadProgress = (done.toFloat() / DOWNLOAD_BYTES).coerceAtMost(1f)
                            }
                        }
                    }
                }
                if (tmp.length() != file.size) {
                    Logger.log("MangaOcrOnnx: ${file.name} size ${tmp.length()} != ${file.size}")
                    tmp.delete()
                    return@withContext false
                }
                tmp.renameTo(out)
            }
            true
        } catch (e: Exception) {
            Logger.log("MangaOcrOnnx: download failed: ${e.message}")
            false
        } finally {
            downloadProgress = null
        }
    }

    /** Deletes the downloaded model and frees the loaded sessions. */
    suspend fun delete(context: Context) = lock.withLock {
        withContext(Dispatchers.IO) {
            model?.let {
                it.encoder.close()
                it.decoder.close()
            }
            model = null
            dir(context).deleteRecursively()
        }
    }

    private fun load(context: Context): Model? {
        model?.let { return it }
        if (!isInstalled(context)) return null
        return try {
            val env = OrtEnvironment.getEnvironment()
            val options = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(1, 4))
            }
            val d = dir(context)
            val encoder = env.createSession(File(d, "encoder.onnx").absolutePath, options)
            val decoder = env.createSession(File(d, "decoder.onnx").absolutePath, options)
            val vocab = File(d, "vocab.txt").readLines()
            Logger.log("MangaOcrOnnx: loaded, encoder in=${encoder.inputNames} decoder in=${decoder.inputNames}")
            Model(env, encoder, decoder, vocab).also { model = it }
        } catch (e: Throwable) {
            Logger.log("MangaOcrOnnx: load failed: ${e.message}")
            null
        }
    }

    /**
     * Reads the text in [crop] (one speech bubble). Returns null when the model is not installed
     * or inference fails, so callers fall back to another engine.
     */
    suspend fun recognize(context: Context, crop: Bitmap): String? = lock.withLock {
        withContext(Dispatchers.Default) {
            if (crop.isRecycled) return@withContext null
            val m = load(context) ?: return@withContext null
            val started = System.currentTimeMillis()
            try {
                val pixels = preprocess(crop)
                val hidden = OnnxTensor.createTensor(m.env, FloatBuffer.wrap(pixels), longArrayOf(1, 3, IMAGE_SIZE.toLong(), IMAGE_SIZE.toLong()))
                val encoderOut = hidden.use { input ->
                    m.encoder.run(mapOf(m.encoder.inputNames.first() to input))
                }
                encoderOut.use { encResult ->
                    val states = encResult.get(0) as OnnxTensor
                    val tokens = decode(m, states)
                    val text = detokenize(m.vocab, tokens)
                    Logger.log("MangaOcrOnnx: '$text' in ${System.currentTimeMillis() - started} ms")
                    text.ifBlank { null }
                }
            } catch (e: Throwable) {
                Logger.log("MangaOcrOnnx: inference failed: ${e.message}")
                null
            }
        }
    }

    /** Greedy decoding with manga_ocr's no-repeat-3-gram rule, so a stuck loop cannot repeat. */
    private fun decode(m: Model, states: OnnxTensor): List<Long> {
        val tokens = mutableListOf(START_TOKEN)
        val inputNames = m.decoder.inputNames
        val stateShape = states.info.shape
        val seqLen = stateShape.getOrElse(1) { 197L }
        while (tokens.size < MAX_TOKENS) {
            val ids = OnnxTensor.createTensor(m.env, LongBuffer.wrap(tokens.toLongArray()), longArrayOf(1, tokens.size.toLong()))
            val extra = mutableListOf<OnnxTensor>()
            val feeds = HashMap<String, OnnxTensor>()
            for (name in inputNames) {
                when {
                    name.contains("input_ids") -> feeds[name] = ids
                    name.contains("encoder_hidden_states") -> feeds[name] = states
                    name.contains("encoder_attention_mask") -> {
                        val mask = LongArray(seqLen.toInt()) { 1L }
                        OnnxTensor.createTensor(m.env, LongBuffer.wrap(mask), longArrayOf(1, seqLen)).also { extra.add(it); feeds[name] = it }
                    }
                    name.contains("attention_mask") -> {
                        val mask = LongArray(tokens.size) { 1L }
                        OnnxTensor.createTensor(m.env, LongBuffer.wrap(mask), longArrayOf(1, tokens.size.toLong())).also { extra.add(it); feeds[name] = it }
                    }
                }
            }
            val next = try {
                m.decoder.run(feeds).use { out ->
                    val logits = out.get(0) as OnnxTensor
                    val vocabSize = logits.info.shape.last().toInt()
                    val buf = logits.floatBuffer
                    val offset = (tokens.size - 1) * vocabSize
                    val banned = bannedByNoRepeat(tokens)
                    var best = -1
                    var bestScore = Float.NEGATIVE_INFINITY
                    for (v in 0 until vocabSize) {
                        if (v.toLong() in banned) continue
                        val score = buf.get(offset + v)
                        if (score > bestScore) {
                            bestScore = score
                            best = v
                        }
                    }
                    best.toLong()
                }
            } finally {
                ids.close()
                extra.forEach { it.close() }
            }
            if (next < 0 || next == END_TOKEN) break
            tokens.add(next)
        }
        return tokens.drop(1)
    }

    private fun bannedByNoRepeat(tokens: List<Long>): Set<Long> {
        if (tokens.size < 2) return emptySet()
        val a = tokens[tokens.size - 2]
        val b = tokens[tokens.size - 1]
        val banned = HashSet<Long>()
        for (i in 0 until tokens.size - 2) {
            if (tokens[i] == a && tokens[i + 1] == b) banned.add(tokens[i + 2])
        }
        return banned
    }

    /** manga_ocr's post-processing: join tokens, drop spaces and turn dot runs into an ellipsis. */
    private fun detokenize(vocab: List<String>, tokens: List<Long>): String {
        val sb = StringBuilder()
        for (t in tokens) {
            val piece = vocab.getOrNull(t.toInt()) ?: continue
            if (piece.startsWith("[") && piece.endsWith("]")) continue
            sb.append(piece.removePrefix("##"))
        }
        return sb.toString()
            .filterNot { it.isWhitespace() }
            .replace(Regex("[・.]{2,}|…+"), "…")
            // A lone ・ at either end is a speck in the crop, not text (・じゃ死にな).
            .trim('・')
            // The last of a run of the same katakana comes back small (アアアァ for アアアア).
            .replace(Regex("([アイウエオ])\\1\\1([ァィゥェォ])")) { m ->
                val big = m.groupValues[1][0]
                val small = m.groupValues[2][0]
                if (small == big - 1) "${big}${big}${big}${big}" else m.value
            }
    }

    /** Grayscale, 224x224, scaled to -1..1, in CHW order (ViTImageProcessor with mean/std 0.5). */
    private fun preprocess(src: Bitmap): FloatArray {
        val scaled = Bitmap.createBitmap(IMAGE_SIZE, IMAGE_SIZE, Bitmap.Config.ARGB_8888)
        Canvas(scaled).drawBitmap(
            src,
            null,
            Rect(0, 0, IMAGE_SIZE, IMAGE_SIZE),
            Paint(Paint.FILTER_BITMAP_FLAG).apply {
                colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
            },
        )
        val px = IntArray(IMAGE_SIZE * IMAGE_SIZE)
        scaled.getPixels(px, 0, IMAGE_SIZE, 0, 0, IMAGE_SIZE, IMAGE_SIZE)
        scaled.recycle()
        val plane = IMAGE_SIZE * IMAGE_SIZE
        val out = FloatArray(3 * plane)
        for (i in 0 until plane) {
            val v = ((px[i] shr 16) and 0xFF) / 127.5f - 1f
            out[i] = v
            out[plane + i] = v
            out[2 * plane + i] = v
        }
        return out
    }
}
