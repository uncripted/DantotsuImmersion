package ani.dantotsu.immersion

import ani.dantotsu.util.Logger
import eu.kanade.tachiyomi.network.NetworkHelper
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Downloads only the HLS segments that cover a time range, decrypted, into one local file.
 *
 * FFmpeg cannot be pointed at the stream instead: it has no system CA store, and the TLS options
 * given to it do not reach the AES key requests of the HLS demuxer, so encrypted streams failed on
 * every key fetch. OkHttp uses the app's own network stack, which the player already plays through.
 */
object HlsClipDownloader {
    private const val MAX_SEGMENTS = 12

    /** A local file holding the range, and where the range starts inside it. */
    data class Clip(val file: File, val offsetMs: Long)

    private class Key(val method: String, val uri: HttpUrl?, val iv: ByteArray?)

    private class Segment(
        val url: HttpUrl,
        val startSec: Double,
        val durationSec: Double,
        val sequence: Long,
        val key: Key?,
    )

    /** Returns null when the playlist cannot be read or uses features this does not handle. Call off the main thread. */
    fun download(url: String, headers: Map<String, String>, startMs: Long, endMs: Long, outDir: File): Clip? {
        val playlistUrl = url.toHttpUrlOrNull() ?: return null
        return try {
            val (mediaUrl, mediaText) = resolveMediaPlaylist(playlistUrl, headers) ?: return null
            downloadRange(mediaUrl, mediaText, headers, startMs / 1000.0, endMs / 1000.0, outDir)
        } catch (e: Exception) {
            Logger.log("HlsClipDownloader: failed: ${e.message}")
            null
        }
    }

    private fun fetch(url: HttpUrl, headers: Map<String, String>): ByteArray? {
        val request = Request.Builder().url(url).apply {
            headers.forEach { (k, v) -> header(k, v) }
        }.build()
        val client = Injekt.get<NetworkHelper>().client
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                Logger.log("HlsClipDownloader: HTTP ${response.code} for $url")
                null
            } else response.body.bytes()
        }
    }

    /** Follows a master playlist to a media playlist: its audio rendition if it has one, else the smallest variant. */
    private fun resolveMediaPlaylist(url: HttpUrl, headers: Map<String, String>): Pair<HttpUrl, String>? {
        val text = fetch(url, headers)?.toString(Charsets.UTF_8) ?: return null
        if (!text.trimStart().startsWith("#EXTM3U")) return null
        if (!text.contains("#EXT-X-STREAM-INF")) return url to text

        val lines = text.lines().map { it.trim() }
        val audioUri = lines.firstOrNull { it.startsWith("#EXT-X-MEDIA:") && attr(it, "TYPE") == "AUDIO" && attr(it, "URI") != null }
            ?.let { attr(it, "URI") }
        val next = if (audioUri != null) {
            url.resolve(audioUri)
        } else {
            var best: Pair<Long, String>? = null
            for ((i, line) in lines.withIndex()) {
                if (!line.startsWith("#EXT-X-STREAM-INF")) continue
                val uri = lines.drop(i + 1).firstOrNull { it.isNotEmpty() && !it.startsWith("#") } ?: continue
                val bandwidth = attr(line, "BANDWIDTH")?.toLongOrNull() ?: Long.MAX_VALUE
                if (best == null || bandwidth < best.first) best = bandwidth to uri
            }
            best?.let { url.resolve(it.second) }
        } ?: return null
        val media = fetch(next, headers)?.toString(Charsets.UTF_8) ?: return null
        if (media.contains("#EXT-X-STREAM-INF")) return null
        return next to media
    }

    private fun downloadRange(
        playlistUrl: HttpUrl,
        text: String,
        headers: Map<String, String>,
        startSec: Double,
        endSec: Double,
        outDir: File,
    ): Clip? {
        if (text.contains("#EXT-X-BYTERANGE")) return null
        var sequence = 0L
        var key: Key? = null
        var mapUrl: HttpUrl? = null
        var pendingDuration: Double? = null
        var position = 0.0
        val segments = mutableListOf<Segment>()
        for (raw in text.lines()) {
            val line = raw.trim()
            when {
                line.isEmpty() -> Unit
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") ->
                    sequence = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                line.startsWith("#EXT-X-KEY:") -> {
                    val method = attr(line, "METHOD") ?: "NONE"
                    key = if (method == "NONE") null else Key(
                        method = method,
                        uri = attr(line, "URI")?.let { playlistUrl.resolve(it) },
                        iv = attr(line, "IV")?.let { hexToBytes(it) },
                    )
                }
                line.startsWith("#EXT-X-MAP:") -> mapUrl = attr(line, "URI")?.let { playlistUrl.resolve(it) }
                line.startsWith("#EXTINF:") ->
                    pendingDuration = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull()
                line.startsWith("#") -> Unit
                else -> {
                    val duration = pendingDuration ?: 0.0
                    val segUrl = playlistUrl.resolve(line)
                    if (segUrl != null) segments.add(Segment(segUrl, position, duration, sequence, key))
                    position += duration
                    sequence++
                    pendingDuration = null
                }
            }
        }
        val needed = segments.filter { it.startSec < endSec && it.startSec + it.durationSec > startSec }
        if (needed.isEmpty() || needed.size > MAX_SEGMENTS) return null
        if (needed.any { it.key != null && it.key.method != "AES-128" }) return null

        val keyCache = HashMap<HttpUrl, ByteArray>()
        val parts = mutableListOf<ByteArray>()
        mapUrl?.let { parts.add(fetch(it, headers) ?: return null) }
        for (seg in needed) {
            var bytes = fetch(seg.url, headers) ?: return null
            val segKey = seg.key
            if (segKey?.uri != null) {
                val keyBytes = keyCache.getOrPut(segKey.uri) { fetch(segKey.uri, headers) ?: return null }
                bytes = decrypt(bytes, keyBytes, segKey.iv ?: sequenceIv(seg.sequence))
            }
            parts.add(bytes)
        }

        val first = parts.first()
        val ext = when {
            mapUrl != null -> "mp4"
            first.isNotEmpty() && first[0] == 0x47.toByte() -> "ts"
            first.size > 3 && first[0] == 'I'.code.toByte() && first[1] == 'D'.code.toByte() && first[2] == '3'.code.toByte() -> "aac"
            else -> "ts"
        }
        outDir.mkdirs()
        val out = File(outDir, "hls_clip_${System.currentTimeMillis()}.$ext")
        out.outputStream().use { stream -> parts.forEach { stream.write(it) } }
        val offsetMs = ((startSec - needed.first().startSec).coerceAtLeast(0.0) * 1000).toLong()
        Logger.log("HlsClipDownloader: ${needed.size} segment(s) from ${needed.first().startSec}s, clip offset $offsetMs ms, .$ext")
        return Clip(out, offsetMs)
    }

    private fun decrypt(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(data)
    }

    /** Without an IV attribute, HLS uses the segment's media sequence number as a 128-bit big-endian IV. */
    private fun sequenceIv(sequence: Long): ByteArray = ByteArray(16).also { iv ->
        for (i in 0 until 8) iv[15 - i] = (sequence shr (8 * i)).toByte()
    }

    private fun hexToBytes(value: String): ByteArray? {
        val hex = value.removePrefix("0x").removePrefix("0X")
        if (hex.length % 2 != 0) return null
        return runCatching { ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() } }
            .getOrNull()?.let { bytes -> if (bytes.size >= 16) bytes.copyOfRange(bytes.size - 16, bytes.size) else ByteArray(16 - bytes.size) + bytes }
    }

    /** Reads an attribute such as URI="..." or BANDWIDTH=123 from an HLS tag line. */
    private fun attr(line: String, name: String): String? {
        val match = Regex("""(?:^|[:,])$name=("([^"]*)"|[^,]*)""").find(line) ?: return null
        return match.groupValues[2].ifEmpty { match.groupValues[1] }.takeIf { it.isNotEmpty() }
    }
}
