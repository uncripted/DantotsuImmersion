package ani.dantotsu.immersion

import android.graphics.Bitmap
import android.graphics.Rect
import ani.dantotsu.util.Logger
import eu.kanade.tachiyomi.network.NetworkHelper
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Google Lens OCR without an API key of the user's own, the way owocr and GameSentenceMiner do it:
 * the image is sent to the Lens overlay endpoint Chrome uses (`lensfrontend-pa.googleapis.com/v1/crupload`)
 * as a `LensOverlayServerRequest` protobuf, and the text layout is read back from the
 * `LensOverlayServerResponse`.
 *
 * This is an unofficial endpoint: Google can change or block it at any time, so every caller
 * must fall back to the on-device ML Kit reader when [recognize] returns null.
 *
 * Request/response layout follows Chromium's `third_party/lens_server_proto` (BSD-3-Clause,
 * The Chromium Authors) and owocr's `GoogleLens` engine (GPL-3.0, AuroraWright/owocr).
 * The protobuf is written and read by hand so no protobuf runtime or generated classes are needed.
 */
object GoogleLensOcr {

    private const val ENDPOINT = "https://lensfrontend-pa.googleapis.com/v1/crupload"

    // Chromium's public Lens overlay key, the same one owocr sends.
    private const val CHROME_LENS_KEY = "AIzaSyDr2UxVnv_U85AbhhY8XSHSIavUW0DC-sY"

    private const val MAX_PIXELS = 3_000_000
    private const val PLATFORM_WEB = 3
    private const val SURFACE_CHROMIUM = 4
    private const val AUTO_FILTER = 7

    private val random = SecureRandom()
    private val protobufType = "application/x-protobuf".toMediaType()

    /** One word Lens found, with its box in [recognize]'s bitmap pixels. */
    data class LensWord(val text: String, val rect: Rect)

    /**
     * One line (a column, for vertical text) Lens found, with its box in bitmap pixels.
     * [paragraph] numbers Lens's own text blocks, which on a manga page are usually one bubble.
     */
    data class LensLine(val words: List<LensWord>, val rect: Rect, val paragraph: Int = 0) {
        val text: String get() = words.joinToString("") { it.text }
    }

    /**
     * Reads Japanese text from [bitmap] and returns every line Lens found with its position,
     * or null if the request failed or found no text.
     *
     * Callers should not trust Lens's own ordering for manga: it can read vertical columns in
     * the wrong order and run furigana into the text. The boxes let the manga layout code
     * order columns right-to-left and split furigana off by size, as it does for ML Kit.
     */
    fun recognize(bitmap: Bitmap): List<LensLine>? {
        if (bitmap.isRecycled) return null
        return try {
            val (imageBytes, width, height) = encodeImage(bitmap)
            val body = buildRequest(imageBytes, width, height)
            val client = Injekt.get<NetworkHelper>().client
            val req = Request.Builder()
                .url(ENDPOINT)
                .post(body.toRequestBody(protobufType))
                .header("Content-Type", "application/x-protobuf")
                .header("X-Goog-Api-Key", CHROME_LENS_KEY)
                .header("Sec-Fetch-Mode", "no-cors")
                .header("Sec-Fetch-Dest", "empty")
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                        "(KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36",
                )
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Logger.log("GoogleLensOcr: HTTP ${resp.code}")
                    return null
                }
                parseLines(resp.body.bytes(), bitmap.width, bitmap.height)?.takeIf { it.isNotEmpty() }
            }
        } catch (e: Exception) {
            Logger.log("GoogleLensOcr: failed: ${e.message}")
            null
        }
    }

    private fun encodeImage(src: Bitmap): Triple<ByteArray, Int, Int> {
        var bmp = src
        val pixels = src.width.toLong() * src.height
        if (pixels > MAX_PIXELS) {
            val aspect = src.width.toDouble() / src.height
            val w = sqrt(MAX_PIXELS * aspect).toInt().coerceAtLeast(1)
            val h = (w / aspect).toInt().coerceAtLeast(1)
            bmp = Bitmap.createScaledBitmap(src, w, h, true)
        }
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        val result = Triple(out.toByteArray(), bmp.width, bmp.height)
        if (bmp !== src) bmp.recycle()
        return result
    }

    // LensOverlayServerRequest { objects_request = 1 }
    //   LensOverlayObjectsRequest { request_context = 1, image_data = 3 }
    //     LensOverlayRequestContext { request_id = 3, client_context = 4 }
    //       LensOverlayRequestId { uuid = 1, sequence_id = 2, image_sequence_id = 3, analytics_id = 4, routing_info = 6 }
    //       LensOverlayClientContext { platform = 1, surface = 2, locale_context = 4, app_id = 6, client_filters = 17 }
    //         LocaleContext { language = 1, region = 2, time_zone = 3 }
    //         AppliedFilters { filter = 1 } -> AppliedFilter { filter_type = 1 }
    //     ImageData { payload = 1 { image_bytes = 1 }, image_metadata = 3 { width = 1, height = 2 } }
    private fun buildRequest(image: ByteArray, width: Int, height: Int): ByteArray {
        val analyticsId = ByteArray(16).also { random.nextBytes(it) }
        val requestId = Proto()
            .varint(1, random.nextLong())
            .varint(2, 0)
            .varint(3, 0)
            .bytes(4, analyticsId)
            .message(6, Proto())
        val locale = Proto()
            .string(1, "ja")
            .string(2, "JP")
            .string(3, "Asia/Tokyo")
        val filters = Proto().message(1, Proto().varint(1, AUTO_FILTER.toLong()))
        val clientContext = Proto()
            .varint(1, PLATFORM_WEB.toLong())
            .varint(2, SURFACE_CHROMIUM.toLong())
            .message(4, locale)
            .message(17, filters)
        val requestContext = Proto()
            .message(3, requestId)
            .message(4, clientContext)
        val imageData = Proto()
            .message(1, Proto().bytes(1, image))
            .message(3, Proto().varint(1, width.toLong()).varint(2, height.toLong()))
        val objectsRequest = Proto()
            .message(1, requestContext)
            .message(3, imageData)
        return Proto().message(1, objectsRequest).toByteArray()
    }

    // LensOverlayServerResponse { objects_response = 2 }
    //   LensOverlayObjectsResponse { text = 3 } -> Text { text_layout = 1 }
    //     TextLayout { paragraphs = 1 } -> Paragraph { lines = 2, geometry = 3 }
    //       Line { words = 1, geometry = 2 } -> Word { plain_text = 2, geometry = 4 }
    //         Geometry { bounding_box = 1 } -> CenterRotatedBox { center_x = 1, center_y = 2, width = 3, height = 4, rotation_z = 5 }
    // Boxes are normalised to 0..1 of the uploaded image, so they are scaled to [width] x [height].
    private fun parseLines(response: ByteArray, width: Int, height: Int): List<LensLine>? {
        val objects = ProtoReader.firstMessage(response, 2) ?: return null
        val text = ProtoReader.firstMessage(objects, 3) ?: return null
        val layout = ProtoReader.firstMessage(text, 1) ?: return null
        val lines = mutableListOf<LensLine>()
        for ((paragraphIndex, para) in ProtoReader.messages(layout, 1).withIndex()) {
            for (line in ProtoReader.messages(para, 2)) {
                val words = ProtoReader.messages(line, 1).mapNotNull { word ->
                    val t = ProtoReader.firstString(word, 2)?.filterNot { it.isWhitespace() }
                    if (t.isNullOrEmpty()) return@mapNotNull null
                    val r = boxOf(ProtoReader.firstMessage(word, 4), width, height) ?: return@mapNotNull null
                    LensWord(t, r)
                }
                if (words.isEmpty()) continue
                val lineRect = boxOf(ProtoReader.firstMessage(line, 2), width, height)
                    ?: Rect(words.first().rect).apply { words.forEach { union(it.rect) } }
                lines.add(LensLine(words, lineRect, paragraphIndex))
            }
        }
        return lines
    }

    private fun boxOf(geometry: ByteArray?, width: Int, height: Int): Rect? {
        val box = geometry?.let { ProtoReader.firstMessage(it, 1) } ?: return null
        val cx = ProtoReader.float(box, 1) ?: return null
        val cy = ProtoReader.float(box, 2) ?: return null
        val w = ProtoReader.float(box, 3) ?: return null
        val h = ProtoReader.float(box, 4) ?: return null
        // Normalised (0..1) unless the values are clearly already in pixels.
        val normalised = cx <= 1.5f && cy <= 1.5f && w <= 1.5f && h <= 1.5f
        val sx = if (normalised) width.toFloat() else 1f
        val sy = if (normalised) height.toFloat() else 1f
        val cxPx = cx * sx
        val cyPx = cy * sy
        var wPx = w * sx
        var hPx = h * sy
        // A rotated box (vertical columns can come back turned by about 90 degrees) is replaced by
        // its axis-aligned bounds, so a column is tall and narrow instead of wide and flat.
        val rotation = ProtoReader.float(box, 5) ?: 0f
        if (rotation.isFinite() && abs(rotation) > 0.01f) {
            val c = abs(cos(rotation))
            val s = abs(sin(rotation))
            val rw = wPx * c + hPx * s
            val rh = wPx * s + hPx * c
            wPx = rw
            hPx = rh
        }
        val left = (cxPx - wPx / 2f).toInt()
        val top = (cyPx - hPx / 2f).toInt()
        val right = (cxPx + wPx / 2f).toInt()
        val bottom = (cyPx + hPx / 2f).toInt()
        if (right <= left || bottom <= top) return null
        return Rect(left, top, right, bottom)
    }

    /** Minimal protobuf writer: varints, length-delimited bytes, strings and nested messages. */
    private class Proto {
        private val out = ByteArrayOutputStream()

        fun varint(field: Int, value: Long) = apply {
            writeTag(field, 0)
            writeVarint(value)
        }

        fun bytes(field: Int, value: ByteArray) = apply {
            writeTag(field, 2)
            writeVarint(value.size.toLong())
            out.write(value)
        }

        fun string(field: Int, value: String) = bytes(field, value.toByteArray(Charsets.UTF_8))

        fun message(field: Int, value: Proto) = bytes(field, value.toByteArray())

        fun toByteArray(): ByteArray = out.toByteArray()

        private fun writeTag(field: Int, wireType: Int) = writeVarint(((field shl 3) or wireType).toLong())

        private fun writeVarint(v: Long) {
            var value = v
            while (value and 0x7FL.inv() != 0L) {
                out.write(((value and 0x7F) or 0x80).toInt())
                value = value ushr 7
            }
            out.write(value.toInt())
        }
    }

    /** Minimal protobuf reader that walks one message level and skips unknown fields. */
    private object ProtoReader {
        private inline fun forEachField(
            buf: ByteArray,
            onFixed32: (field: Int, start: Int) -> Unit = { _, _ -> },
            onLengthDelimited: (field: Int, start: Int, len: Int) -> Unit,
        ) {
            var pos = 0
            while (pos < buf.size) {
                var tag = 0L
                var shift = 0
                while (true) {
                    if (pos >= buf.size || shift > 63) return
                    val b = buf[pos++].toInt() and 0xFF
                    tag = tag or ((b and 0x7F).toLong() shl shift)
                    if (b and 0x80 == 0) break
                    shift += 7
                }
                val field = (tag ushr 3).toInt()
                when ((tag and 7).toInt()) {
                    0 -> while (true) {
                        if (pos >= buf.size) return
                        if (buf[pos++].toInt() and 0x80 == 0) break
                    }
                    1 -> {
                        if (pos + 8 > buf.size) return
                        pos += 8
                    }
                    5 -> {
                        if (pos + 4 > buf.size) return
                        onFixed32(field, pos)
                        pos += 4
                    }
                    2 -> {
                        var len = 0L
                        var s = 0
                        while (true) {
                            if (pos >= buf.size || s > 63) return
                            val b = buf[pos++].toInt() and 0xFF
                            len = len or ((b and 0x7F).toLong() shl s)
                            if (b and 0x80 == 0) break
                            s += 7
                        }
                        val l = len.toInt()
                        if (l < 0 || pos + l > buf.size) return
                        onLengthDelimited(field, pos, l)
                        pos += l
                    }
                    else -> return // groups are not used by these messages
                }
            }
        }

        fun messages(buf: ByteArray, field: Int): List<ByteArray> {
            val result = mutableListOf<ByteArray>()
            forEachField(buf, onLengthDelimited = { f, start, len -> if (f == field) result.add(buf.copyOfRange(start, start + len)) })
            return result
        }

        fun firstMessage(buf: ByteArray, field: Int): ByteArray? = messages(buf, field).firstOrNull()

        fun float(buf: ByteArray, field: Int): Float? {
            var result: Float? = null
            forEachField(
                buf,
                onFixed32 = { f, start ->
                    if (f == field && result == null) {
                        val bits = (buf[start].toInt() and 0xFF) or
                            ((buf[start + 1].toInt() and 0xFF) shl 8) or
                            ((buf[start + 2].toInt() and 0xFF) shl 16) or
                            ((buf[start + 3].toInt() and 0xFF) shl 24)
                        result = java.lang.Float.intBitsToFloat(bits)
                    }
                },
                onLengthDelimited = { _, _, _ -> },
            )
            return result
        }

        fun firstString(buf: ByteArray, field: Int): String? =
            firstMessage(buf, field)?.toString(Charsets.UTF_8)
    }
}
