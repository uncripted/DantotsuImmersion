package ani.dantotsu.immersion

import android.content.Context
import ani.dantotsu.util.Logger
import eu.kanade.tachiyomi.network.NetworkHelper
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.security.MessageDigest

/**
 * Downloads a native-speaker recording of a Japanese word for the card's expression audio, from the
 * JapanesePod101 dictionary audio endpoint (the default word-audio source in Yomitan).
 */
object WordAudioFetcher {
    private const val JPOD_URL = "https://assets.languagepod101.com/dictionary/japanese/audiomp3.php"

    /**
     * JapanesePod101 answers unknown words with an "audio not available" clip instead of a 404. These are its
     * hashes as AnkiConnect (MD5) and Yomitan (SHA-256) skip it.
     */
    private const val JPOD_MISSING_MD5 = "7e2c2f954ef6051373ba916f000168dc"
    private const val JPOD_MISSING_SHA256 = "ae6398b5a27bc8c0a771df6c907ade794be15518174773c58c7c7ddd17098906"

    /** Returns the path of the downloaded MP3, or null when no recording exists. Call off the main thread. */
    fun fetch(context: Context, expression: String, reading: String): String? {
        val term = expression.trim()
        val kana = reading.trim().ifBlank { term }
        if (term.isEmpty()) return null
        return try {
            val url = JPOD_URL.toHttpUrl().newBuilder().apply {
                if (term != kana) addQueryParameter("kanji", term)
                addQueryParameter("kana", kana)
            }.build()
            val client = Injekt.get<NetworkHelper>().client
            client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) return null
                val bytes = response.body.bytes()
                if (bytes.size < 1024 || isMissingClip(bytes)) return null
                val dir = File(context.filesDir, "immersion_media").apply { mkdirs() }
                val file = File(dir, "word_${System.currentTimeMillis()}.mp3")
                file.writeBytes(bytes)
                file.absolutePath
            }
        } catch (e: Exception) {
            Logger.log("WordAudioFetcher: failed for $term: ${e.message}")
            null
        }
    }

    private fun isMissingClip(bytes: ByteArray): Boolean =
        digest("MD5", bytes) == JPOD_MISSING_MD5 || digest("SHA-256", bytes) == JPOD_MISSING_SHA256

    private fun digest(algorithm: String, bytes: ByteArray): String =
        MessageDigest.getInstance(algorithm).digest(bytes).joinToString("") { "%02x".format(it) }
}
