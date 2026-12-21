package ani.dantotsu.immersion

import android.graphics.Bitmap
import android.util.Base64
import ani.dantotsu.Mapper
import ani.dantotsu.settings.saving.PrefManager
import ani.dantotsu.settings.saving.PrefName
import ani.dantotsu.util.Logger
import eu.kanade.tachiyomi.network.NetworkHelper
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Gemini API sentence translation helper for Anki card mining.
 */
object GeminiTranslator {
    const val MODEL_FLASH = "gemini-3.8-flash"
    const val MODEL_FLASH_LITE = "gemini-3.5-flash-lite"
    private const val MAX_TRANSLATION_CACHE = 64
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val translationCache = object : LinkedHashMap<Pair<String, String>, String>(MAX_TRANSLATION_CACHE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, String>, String>?): Boolean =
            size > MAX_TRANSLATION_CACHE
    }

    fun configuredModel(): String =
        PrefManager.getVal<String>(PrefName.ImmersionGeminiModel).trim().ifEmpty { MODEL_FLASH_LITE }

    fun hasApiKey(): Boolean =
        PrefManager.getVal<String>(PrefName.ImmersionGeminiApiKey).isNotBlank()

    fun isConfigured(): Boolean =
        PrefManager.getVal<Boolean>(PrefName.ImmersionGeminiTranslateOnMine) && hasApiKey()

    /**
     * Tests the configured Gemini API key and model with a minimal prompt.
     * Returns Pair(success, humanReadableMessage).
     */
    fun testConnection(model: String = configuredModel()): Pair<Boolean, String> {
        val apiKey = PrefManager.getVal<String>(PrefName.ImmersionGeminiApiKey).trim()
        if (apiKey.isBlank()) return false to "Gemini API key is not set"

        val payload = buildJsonObject {
            put("contents", buildJsonArray {
                add(buildJsonObject {
                    put("parts", buildJsonArray {
                        add(buildJsonObject { put("text", "Reply with only: OK") })
                    })
                })
            })
        }.toString()

        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
        val startMs = System.currentTimeMillis()
        return try {
            val client = Injekt.get<NetworkHelper>().client.newBuilder()
                .callTimeout(10, TimeUnit.SECONDS)
                .build()
            val req = Request.Builder()
                .url(url)
                .post(payload.toRequestBody(jsonMediaType))
                .build()
            client.newCall(req).execute().use { resp ->
                val elapsed = System.currentTimeMillis() - startMs
                val body = resp.body.string()
                if (!resp.isSuccessful) {
                    val errMsg = runCatching {
                        Mapper.json.parseToJsonElement(body).jsonObject["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
                    }.getOrNull()?.take(160) ?: body.take(160)
                    Logger.log("GeminiTranslator: testConnection HTTP ${resp.code}: $errMsg")
                    return false to "HTTP ${resp.code} ($model): $errMsg"
                }
                val reply = runCatching {
                    Mapper.json.parseToJsonElement(body).jsonObject["candidates"]
                        ?.jsonArray?.firstOrNull()?.jsonObject?.get("content")
                        ?.jsonObject?.get("parts")?.jsonArray?.firstOrNull()
                        ?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull?.trim()
                }.getOrNull()
                if (reply.isNullOrBlank()) {
                    false to "Connected ($model), but empty response"
                } else {
                    true to "Connected ($model) in ${elapsed}ms"
                }
            }
        } catch (e: Exception) {
            Logger.log("GeminiTranslator: testConnection error: ${e.message}")
            false to "Connection failed ($model): ${e.message ?: e::class.java.simpleName}"
        }
    }

    /**
     * Transcribes Japanese text from a cropped manga speech bubble or anime subtitle band
     * using Gemini Vision. Returns null if offline, unconfigured, or timed out (caller falls back
     * to local Enhanced ML Kit).
     */
    fun ocrImage(
        bitmap: Bitmap,
        isMangaBubble: Boolean,
        model: String = configuredModel(),
    ): String? {
        val apiKey = PrefManager.getVal<String>(PrefName.ImmersionGeminiApiKey).trim()
        if (apiKey.isBlank() || bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null

        val maxSide = 768
        val scaled = if (bitmap.width > maxSide || bitmap.height > maxSide) {
            val scale = maxSide.toFloat() / maxOf(bitmap.width, bitmap.height).toFloat()
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * scale).toInt().coerceAtLeast(1),
                (bitmap.height * scale).toInt().coerceAtLeast(1),
                true,
            )
        } else bitmap

        val jpegBytes = try {
            ByteArrayOutputStream().use { baos ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 86, baos)
                baos.toByteArray()
            }
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
        val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)

        val prompt = if (isMangaBubble) {
            "Transcribe ONLY the main Japanese dialogue text in this manga speech bubble in natural reading order (vertical right-to-left or horizontal left-to-right). Exclude small furigana ruby readings and background sound effects. Reply with ONLY the Japanese text on one line, no notes or quotes."
        } else {
            "Transcribe ONLY the Japanese subtitle text shown in this anime frame. Reply with ONLY the Japanese subtitle text on one line, no notes or quotes."
        }

        val payload = buildJsonObject {
            put("contents", buildJsonArray {
                add(buildJsonObject {
                    put("parts", buildJsonArray {
                        add(buildJsonObject { put("text", prompt) })
                        add(buildJsonObject {
                            put("inlineData", buildJsonObject {
                                put("mimeType", "image/jpeg")
                                put("data", b64)
                            })
                        })
                    })
                })
            })
        }.toString()

        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
        return try {
            val client = Injekt.get<NetworkHelper>().client.newBuilder()
                .callTimeout(8, TimeUnit.SECONDS)
                .build()
            val req = Request.Builder()
                .url(url)
                .post(payload.toRequestBody(jsonMediaType))
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Logger.log("GeminiOCR ($model): HTTP ${resp.code}")
                    return null
                }
                val body = resp.body.string()
                val root = Mapper.json.parseToJsonElement(body).jsonObject
                root["candidates"]?.jsonArray?.firstOrNull()?.jsonObject
                    ?.get("content")?.jsonObject
                    ?.get("parts")?.jsonArray?.firstOrNull()?.jsonObject
                    ?.get("text")?.jsonPrimitive?.contentOrNull
                    ?.replace("\n", "")
                    ?.trim()
                    ?.takeIf { it.isNotBlank() }
            }
        } catch (e: Exception) {
            Logger.log("GeminiOCR ($model) failed: ${e.message}")
            null
        }
    }

    fun translateSentence(
        sentence: String,
        focusWord: String? = null,
        forceRefresh: Boolean = false,
    ): String? {
        val apiKey = PrefManager.getVal<String>(PrefName.ImmersionGeminiApiKey).trim()
        val normalizedSentence = sentence.trim()
        if (apiKey.isBlank() || normalizedSentence.isBlank()) return null

        val model = configuredModel()
        val cacheKey = model to normalizedSentence
        if (!forceRefresh) {
            synchronized(translationCache) {
                translationCache[cacheKey]?.let { return it }
            }
        }

        val prompt = buildString {
            append("Translate the following Japanese anime/manga dialogue naturally into English. ")
            append("Reply with ONLY the English translation, no notes or quotes.\n")
            if (!focusWord.isNullOrBlank()) append("Highlighted word: $focusWord\n")
            append("Sentence: $normalizedSentence")
        }

        val payload = buildJsonObject {
            put("contents", buildJsonArray {
                add(buildJsonObject {
                    put("parts", buildJsonArray {
                        add(buildJsonObject { put("text", prompt) })
                    })
                })
            })
        }.toString()

        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
        return try {
            val client = Injekt.get<NetworkHelper>().client
            val req = Request.Builder()
                .url(url)
                .post(payload.toRequestBody(jsonMediaType))
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Logger.log("GeminiTranslator ($model): HTTP ${resp.code}")
                    return null
                }
                val body = resp.body.string()
                val root = Mapper.json.parseToJsonElement(body).jsonObject
                val translated = root["candidates"]?.jsonArray?.firstOrNull()?.jsonObject
                    ?.get("content")?.jsonObject
                    ?.get("parts")?.jsonArray?.firstOrNull()?.jsonObject
                    ?.get("text")?.jsonPrimitive?.contentOrNull
                    ?.trim()
                    ?.takeIf { it.isNotBlank() }
                if (translated != null) {
                    synchronized(translationCache) {
                        translationCache[cacheKey] = translated
                    }
                }
                translated
            }
        } catch (e: Exception) {
            Logger.log("GeminiTranslator: translation failed: ${e.message}")
            null
        }
    }
}
