package ani.dantotsu.connections.subtitles

import ani.dantotsu.Mapper
import ani.dantotsu.media.Media
import ani.dantotsu.settings.saving.PrefManager
import ani.dantotsu.settings.saving.PrefName
import ani.dantotsu.util.Logger
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.Locale

/**
 * Jimaku (jimaku.cc) Japanese subtitle client.
 * Adapted from Chimahon's JimakuApi (https://github.com/Chimahon/chimahon) for Dantotsu's NetworkHelper.
 */
@Serializable
data class JimakuEntry(
    val id: Long,
    val name: String,
    @SerialName("english_name") val englishName: String? = null,
    @SerialName("japanese_name") val japaneseName: String? = null,
)

@Serializable
data class JimakuFile(
    val url: String,
    val name: String,
    val size: Long = 0L,
    @SerialName("last_modified") val lastModified: String = "",
)

data class JimakuSub(
    val entryId: Long,
    val entryName: String,
    val name: String,
    val url: String,
    val format: String,
    val size: Long,
)

object JimakuSubtitles {
    private const val BASE_URL = "https://jimaku.cc/api"
    private val supportedExtensions = setOf("srt", "ass", "ssa", "vtt")

    fun isConfigured(): Boolean =
        PrefManager.getVal<Boolean>(PrefName.ImmersionJimakuEnabled) &&
            PrefManager.getVal<String>(PrefName.ImmersionJimakuApiKey).isNotBlank()

    fun getApiKey(): String = PrefManager.getVal<String>(PrefName.ImmersionJimakuApiKey).trim()

    fun searchSubtitles(
        media: Media,
        episodeNumber: Int?,
        queryOverride: String? = null,
    ): List<JimakuSub> {
        val apiKey = getApiKey()
        if (apiKey.isBlank()) return emptyList()

        val entries = resolveEntries(apiKey, media, queryOverride)
        if (entries.isEmpty()) return emptyList()

        val results = mutableListOf<JimakuSub>()
        for (entry in entries.take(3)) {
            val files = fetchEntryFiles(apiKey, entry.id, episodeNumber)
                .ifEmpty { if (episodeNumber != null) fetchEntryFiles(apiKey, entry.id, null) else emptyList() }
            val usable = files.mapNotNull { file ->
                val ext = file.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                if (ext !in supportedExtensions) return@mapNotNull null
                JimakuSub(
                    entryId = entry.id,
                    entryName = entry.japaneseName?.takeIf { it.isNotBlank() } ?: entry.name,
                    name = file.name,
                    url = file.url,
                    format = if (ext == "ssa") "ASS" else ext.uppercase(Locale.ROOT),
                    size = file.size,
                )
            }
            results.addAll(usable)
            if (results.isNotEmpty()) break
        }
        return rankSubtitles(results, episodeNumber)
    }

    fun downloadSubtitleContent(sub: JimakuSub): String? {
        val apiKey = getApiKey()
        if (apiKey.isBlank()) return null
        return try {
            val client = Injekt.get<NetworkHelper>().client
            val request = Request.Builder()
                .url(sub.url)
                .header("Authorization", apiKey)
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                response.body.string().takeIf { it.isNotBlank() }
            }
        } catch (e: Exception) {
            Logger.log("JimakuSubtitles: download failed for ${sub.name}: ${e.message}")
            null
        }
    }

    private fun resolveEntries(apiKey: String, media: Media, queryOverride: String?): List<JimakuEntry> {
        val customQuery = queryOverride?.trim().orEmpty()
        val defaultTitle = media.userPreferredName.trim()

        // 1. Exact AniList ID lookup when not searching a custom query.
        if (media.id > 0 && (customQuery.isEmpty() || customQuery.equals(defaultTitle, ignoreCase = true))) {
            val byId = searchByAnilistId(apiKey, media.id)
            if (byId.isNotEmpty()) return byId
        }

        // 2. Title fallback (custom query, romaji, preferred, native).
        val queries = buildList {
            if (customQuery.isNotBlank()) add(customQuery)
            media.nameRomaji.takeIf { it.isNotBlank() }?.let { add(it) }
            media.name?.takeIf { it.isNotBlank() }?.let { add(it) }
            media.userPreferredName.takeIf { it.isNotBlank() }?.let { add(it) }
        }.distinct()

        for (q in queries) {
            val found = searchByQuery(apiKey, q)
            if (found.isNotEmpty()) return found
        }
        return emptyList()
    }

    private fun searchByAnilistId(apiKey: String, anilistId: Int): List<JimakuEntry> {
        val url = "$BASE_URL/entries/search".toHttpUrl().newBuilder()
            .addQueryParameter("anime", "true")
            .addQueryParameter("anilist_id", anilistId.toString())
            .build()
        return executeJsonList(apiKey, url.toString())
    }

    private fun searchByQuery(apiKey: String, query: String): List<JimakuEntry> {
        val url = "$BASE_URL/entries/search".toHttpUrl().newBuilder()
            .addQueryParameter("anime", "true")
            .addQueryParameter("query", query)
            .build()
        return executeJsonList(apiKey, url.toString())
    }

    private fun fetchEntryFiles(apiKey: String, entryId: Long, episode: Int?): List<JimakuFile> {
        val builder = "$BASE_URL/entries/$entryId/files".toHttpUrl().newBuilder()
        if (episode != null && episode > 0) {
            builder.addQueryParameter("episode", episode.toString())
        }
        return executeJsonList(apiKey, builder.build().toString())
    }

    private inline fun <reified T> executeJsonList(apiKey: String, url: String): List<T> {
        return try {
            val client = Injekt.get<NetworkHelper>().client
            val request = Request.Builder()
                .url(url)
                .header("Authorization", apiKey)
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return emptyList()
                val body = response.body.string()
                if (body.isBlank()) return emptyList()
                Mapper.json.decodeFromString<List<T>>(body)
            }
        } catch (e: Exception) {
            Logger.log("JimakuSubtitles: request failed ($url): ${e.message}")
            emptyList()
        }
    }

    private fun rankSubtitles(subs: List<JimakuSub>, episodeNumber: Int?): List<JimakuSub> {
        val epToken = episodeNumber?.let { String.format(Locale.ROOT, "%02d", it) }
        return subs.sortedByDescending { sub ->
            var score = 0
            val lower = sub.name.lowercase(Locale.ROOT)
            if (sub.format == "SRT") score += 20
            if (sub.format == "ASS") score += 15
            if (epToken != null && (lower.contains("e$epToken") || lower.contains(" $epToken") || lower.contains("_$epToken") || lower.contains("-$epToken"))) {
                score += 25
            }
            if (lower.contains("signs") || lower.contains("songs") || lower.contains("forced") || lower.contains("commentary")) {
                score -= 50
            }
            score
        }
    }
}
