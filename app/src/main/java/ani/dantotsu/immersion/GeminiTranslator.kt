package ani.dantotsu.immersion

import ani.dantotsu.Mapper
import ani.dantotsu.settings.saving.PrefManager
import ani.dantotsu.settings.saving.PrefName
import ani.dantotsu.util.Logger
import eu.kanade.tachiyomi.network.NetworkHelper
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
    private const val MODEL = "gemini-2.5-flash"
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    fun isConfigured(): Boolean =
        PrefManager.getVal<Boolean>(PrefName.ImmersionGeminiTranslateOnMine) &&
            PrefManager.getVal<String>(PrefName.ImmersionGeminiApiKey).isNotBlank()

    fun translateSentence(sentence: String, focusWord: String? = null): String? {
        val apiKey = PrefManager.getVal<String>(PrefName.ImmersionGeminiApiKey).trim()
        if (apiKey.isBlank() || sentence.isBlank()) return null

        val prompt = buildString {
            append("Translate the following Japanese anime/manga dialogue naturally into English. ")
            append("Reply with ONLY the English translation, no notes or quotes.\n")
            if (!focusWord.isNullOrBlank()) append("Highlighted word: $focusWord\n")
            append("Sentence: $sentence")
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

        val url = "https://generativelanguage.googleapis.com/v1beta/models/$MODEL:generateContent?key=$apiKey"
        return try {
            val client = Injekt.get<NetworkHelper>().client
            val req = Request.Builder()
                .url(url)
                .post(payload.toRequestBody(jsonMediaType))
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Logger.log("GeminiTranslator: HTTP ${resp.code}")
                    return null
                }
                val body = resp.body.string()
                val root = Mapper.json.parseToJsonElement(body).jsonObject
                root["candidates"]?.jsonArray?.firstOrNull()?.jsonObject
                    ?.get("content")?.jsonObject
                    ?.get("parts")?.jsonArray?.firstOrNull()?.jsonObject
                    ?.get("text")?.jsonPrimitive?.contentOrNull
                    ?.trim()
                    ?.takeIf { it.isNotBlank() }
            }
        } catch (e: Exception) {
            Logger.log("GeminiTranslator: translation failed: ${e.message}")
            null
        }
    }
}
