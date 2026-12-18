package ani.dantotsu.parsers

import android.graphics.drawable.Drawable
import ani.dantotsu.FileUrl
import ani.dantotsu.R
import ani.dantotsu.currContext
import ani.dantotsu.media.Media
import ani.dantotsu.settings.saving.PrefManager
import ani.dantotsu.util.Logger
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.withTimeoutOrNull
import me.xdrop.fuzzywuzzy.FuzzySearch
import okhttp3.OkHttpClient
import okhttp3.Request
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.Serializable
import java.net.URLDecoder
import java.net.URLEncoder
import kotlin.system.measureTimeMillis


abstract class BaseParser {

    /**
     * Name that will be shown in Source Selection
     * **/
    open val name: String = ""

    /**
     * Name used to save the ShowResponse selected by user or by autoSearch
     * **/
    open val saveName: String = ""

    /**
     * The main URL of the Site
     * **/
    open val hostUrl: String = ""

    /**
     * override as `true` if the site **only** has NSFW media
     * **/
    open val isNSFW = false

    /**
     * mostly redundant for official app, But override if you want to add different languages
     * **/
    open val language = "English"

    /**
     * True for Japanese / raw sources (e.g. Nyaa Raws, Rawkuma, ja-only extensions).
     * When true, autoSearch searches only Japanese native title -> romaji instead of
     * spamming every language/synonym.
     */
    open val isJapaneseRawSource: Boolean
        get() = language.equals("Japanese", ignoreCase = true) ||
            language.equals("ja", ignoreCase = true) ||
            isJapaneseRawExtensionName(name)

    /**
     * Icon of the site, can be null
     */
    open val icon: Drawable? = null

    /**
     * Icon URL of the site, used if local icon is null
     */
    open val iconUrl: String? = null

    /**
     *  Search for Anime/Manga/Novel, returns a List of Responses
     *
     *  use `encode(query)` to encode the query for making requests
     * **/
    abstract suspend fun search(query: String): List<ShowResponse>

    /**
     * The function app uses to auto find the anime/manga using Media data provided by anilist
     *
     * Isn't necessary to override, but recommended, if you want to improve auto search results
     * **/
    open suspend fun autoSearch(mediaObj: Media): ShowResponse? {
        (this as? DynamicMangaParser)?.let { ext ->
            mediaObj.selected?.langIndex?.let {
                ext.sourceLanguage = it
            }
        }
        var response: ShowResponse? = loadSavedShowResponse(mediaObj.id)
        if (response != null && this !is OfflineMangaParser && this !is OfflineAnimeParser) {
            if (response.sManga == null) {
                response.sManga = SManga.create().apply {
                    url = response.link
                    title = response.name
                    thumbnail_url = response.coverUrl.url
                }
            }
            if (response.sAnime == null) {
                response.sAnime = SAnime.create().apply {
                    url = response.link
                    title = response.name
                    thumbnail_url = response.coverUrl.url
                }
            }
            saveShowResponse(mediaObj.id, response, true)
        } else {
            response = withTimeoutOrNull(AUTO_SEARCH_TOTAL_TIMEOUT_MS) {
                if (isJapaneseRawSource) {
                    autoSearchJapaneseRaw(mediaObj)
                } else {
                    autoSearchStandard(mediaObj)
                }
            }
            saveShowResponse(mediaObj.id, response)
        }
        return response
    }

    private suspend fun timedSearch(query: String): List<ShowResponse> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        return withTimeoutOrNull(SEARCH_CALL_TIMEOUT_MS) {
            try {
                search(trimmed)
            } catch (e: Exception) {
                Logger.log("Search failed for '$trimmed' on $name: ${e.message}")
                emptyList()
            }
        } ?: run {
            Logger.log("Search timed out for '$trimmed' on $name")
            emptyList()
        }
    }

    /**
     * Dedicated raw/Japanese auto-search: queries native Japanese title first,
     * then falls back to Romaji only. Never searches English/multi-language synonyms.
     */
    private suspend fun autoSearchJapaneseRaw(mediaObj: Media): ShowResponse? {
        val jpTitle = mediaObj.nameNative?.trim()?.takeIf { it.isNotEmpty() }
            ?: mediaObj.synonyms.firstOrNull { containsJapaneseKana(it) }?.trim()

        var best: ShowResponse? = null
        var bestRatio = 0

        if (!jpTitle.isNullOrBlank()) {
            setUserText("Searching [RAW] : $jpTitle")
            Logger.log("Searching [RAW] : $jpTitle")
            val jpResults = timedSearch(jpTitle)
            if (jpResults.isNotEmpty()) {
                best = jpResults.maxByOrNull { fuzzyMatch(it.name, jpTitle) }
                bestRatio = best?.let { fuzzyMatch(it.name, jpTitle) } ?: 0
                if (best != null && bestRatio >= 50) return best
            }
        }

        val romaji = mediaObj.nameRomaji.trim()
        if (romaji.isNotBlank() && romaji != jpTitle) {
            setUserText("Searching [RAW] : $romaji")
            Logger.log("Searching [RAW] : $romaji")
            val romajiResults = timedSearch(romaji)
            val closestRomaji = romajiResults.maxByOrNull { fuzzyMatch(it.name, romaji) }
            val romajiRatio = closestRomaji?.let { fuzzyMatch(it.name, romaji) } ?: 0
            if (best == null || romajiRatio > bestRatio) {
                best = closestRomaji
            }
        }
        return best
    }

    private suspend fun autoSearchStandard(mediaObj: Media): ShowResponse? {
        setUserText("Searching : ${mediaObj.mainName()}")
        Logger.log("Searching : ${mediaObj.mainName()}")
        val results = timedSearch(mediaObj.mainName())
        results.forEach {
            Logger.log("Result: ${it.name}")
        }
        val sortedResults = if (results.isNotEmpty()) {
            results.sortedByDescending {
                fuzzyMatch(it.name, mediaObj.mainName())
            }
        } else {
            emptyList()
        }
        var response = sortedResults.firstOrNull()

        val mainRatio = response?.let { fuzzyMatch(it.name, mediaObj.mainName()) } ?: 0
        if (response == null || mainRatio < 85) {
            response = searchRomajiCandidate(mediaObj, response, mainRatio)
        }
        response = searchSynonymCandidates(mediaObj, response)
        return response
    }

    /**
     * ping the site to check if it's working or not.
     * @return Triple<Int, Int?, String> : First Int is the status code, Second Int is the response time in milliseconds, Third String is the response message.
     */
    fun ping(): Triple<Int, Int?, String> {
        val client = OkHttpClient()
        var statusCode = 0
        var responseTime: Int? = null
        var responseMessage = ""
        println("Pinging $name at $hostUrl")
        try {
            val request = Request.Builder()
                .url(hostUrl)
                .build()
            responseTime = measureTimeMillis {
                client.newCall(request).execute().use { response ->
                    statusCode = response.code
                    responseMessage = response.message.ifEmpty { "None" }
                }
            }.toInt()
        } catch (e: Exception) {
            Logger.log("Failed to ping $name")
            statusCode = -1
            responseMessage = if (e.message.isNullOrEmpty()) "None" else e.message!!
            Logger.log(e)
        }
        return Triple(statusCode, responseTime, responseMessage)
    }

    /**
     * Used to get an existing Search Response which was selected by the user.
     * @param mediaId : The mediaId of the Media object.
     * @return ShowResponse? : The ShowResponse object if found, else null.
     */
    open suspend fun loadSavedShowResponse(mediaId: Int): ShowResponse? {
        checkIfVariablesAreEmpty()
        val resp = PrefManager.getNullableCustomVal(
            "${saveName}_$mediaId",
            null,
            ShowResponse::class.java
        )
        if (resp != null) {
            if (resp.sManga == null) {
                resp.sManga = SManga.create().apply {
                    url = resp.link
                    title = resp.name
                    thumbnail_url = resp.coverUrl.url
                }
            }
            if (resp.sAnime == null) {
                resp.sAnime = SAnime.create().apply {
                    url = resp.link
                    title = resp.name
                    thumbnail_url = resp.coverUrl.url
                }
            }
        }
        return resp
    }

    /**
     * Used to save Shows Response using `saveName`.
     * @param mediaId : The mediaId of the Media object.
     * @param response : The ShowResponse object to save.
     * @param selected : Boolean : If the ShowResponse was selected by the user or not.
     */
    open fun saveShowResponse(mediaId: Int, response: ShowResponse?, selected: Boolean = false) {
        if (response != null) {
            checkIfVariablesAreEmpty()
            setUserText(
                "${
                    if (selected) currContext()!!.getString(R.string.selected) else currContext()!!.getString(
                        R.string.found
                    )
                } : ${response.name}"
            )
            PrefManager.setCustomVal("${saveName}_$mediaId", response)
        }
    }

    fun checkIfVariablesAreEmpty() {
        if (hostUrl.isEmpty()) throw UninitializedPropertyAccessException("Cannot find any installed extensions")
        if (name.isEmpty()) throw UninitializedPropertyAccessException("Cannot find any installed extensions")
        if (saveName.isEmpty()) throw UninitializedPropertyAccessException("Cannot find any installed extensions")
    }

    open var showUserText = ""
    open var showUserTextListener: ((String) -> Unit)? = null

    /**
     * Used to show messages & errors to the User, a useful way to convey what's currently happening or what was done.
     * **/
    fun setUserText(string: String) {
        showUserText = string
        showUserTextListener?.invoke(showUserText)
    }

    fun encode(input: String): String = URLEncoder.encode(input, "utf-8").replace("+", "%20")
    fun decode(input: String): String = URLDecoder.decode(input, "utf-8")

    val defaultImage = "https://s4.anilist.co/file/anilistcdn/media/manga/cover/medium/default.jpg"

    private fun fuzzyMatch(candidate: String, target: String): Int {
        val a = candidate.lowercase().trim()
        val b = target.lowercase().trim()
        if (a == b) return 100
        return maxOf(
            FuzzySearch.ratio(a, b),
            FuzzySearch.tokenSetRatio(a, b),
            FuzzySearch.tokenSortRatio(a, b)
        )
    }

    private suspend fun searchRomajiCandidate(
        mediaObj: Media,
        currentResponse: ShowResponse?,
        mainRatio: Int
    ): ShowResponse? {
        setUserText("Searching : ${mediaObj.nameRomaji}")
        Logger.log("Searching : ${mediaObj.nameRomaji}")
        val romajiResults = timedSearch(mediaObj.nameRomaji)
        val sortedRomajiResults = if (romajiResults.isNotEmpty()) {
            romajiResults.sortedByDescending { fuzzyMatch(it.name, mediaObj.nameRomaji) }
        } else emptyList()
        val closestRomaji = sortedRomajiResults.firstOrNull()
        Logger.log("Closest match from RomajiResults: ${closestRomaji?.name ?: "None"}")

        return if (currentResponse == null) {
            closestRomaji
        } else {
            val romajiRatio = closestRomaji?.let { fuzzyMatch(it.name, mediaObj.nameRomaji) } ?: 0
            if (romajiRatio > mainRatio) closestRomaji else currentResponse
        }
    }

    private suspend fun searchSynonymCandidates(
        mediaObj: Media,
        currentBest: ShowResponse?
    ): ShowResponse? {
        var response = currentBest
        val bestRatio = response?.let { fuzzyMatch(it.name, mediaObj.mainName()) } ?: 0
        if (response != null && bestRatio >= 80) return response

        val latinSynonyms = mediaObj.synonyms.filter { s ->
            s.isNotBlank() && s != mediaObj.mainName() && s != mediaObj.nameRomaji && isMostlyLatin(s)
        }
        for (synonym in latinSynonyms.take(2)) {
            setUserText("Searching : $synonym")
            val synonymResults = timedSearch(synonym)
            val closestSynonym = synonymResults.maxByOrNull { fuzzyMatch(it.name, synonym) }
            if (closestSynonym != null) {
                val synonymRatio = fuzzyMatch(closestSynonym.name, synonym)
                if (synonymRatio >= 80) {
                    val currentRatio = if (response != null) fuzzyMatch(response.name, mediaObj.mainName()) else 0
                    if (synonymRatio > currentRatio) {
                        response = closestSynonym
                        if (synonymRatio >= 85) break
                    }
                }
            }
        }
        return response
    }
    companion object {
        private const val SEARCH_CALL_TIMEOUT_MS = 8_000L
        private const val AUTO_SEARCH_TOTAL_TIMEOUT_MS = 16_000L
    }
}

private val JAPANESE_KANA_REGEX = Regex("""[\u3040-\u309F\u30A0-\u30FF]""")
private val JAPANESE_SCRIPT_REGEX = Regex("""[\u3040-\u309F\u30A0-\u30FF\u4E00-\u9FFF]""")

fun containsJapaneseKana(text: String): Boolean = JAPANESE_KANA_REGEX.containsMatchIn(text)
fun containsJapaneseScript(text: String): Boolean = JAPANESE_SCRIPT_REGEX.containsMatchIn(text)

private fun isMostlyLatin(text: String): Boolean {
    val letters = text.count { it.isLetter() }
    if (letters == 0) return false
    val latin = text.count { it in 'A'..'Z' || it in 'a'..'z' }
    return latin * 100 / letters >= 70
}

fun isJapaneseRawExtensionName(name: String): Boolean {
    val lower = name.lowercase()
    return lower.contains("[raw]") ||
        lower.contains(" raw") ||
        lower.contains("raws") ||
        lower.contains("rawkuma") ||
        lower.contains("rawdevart") ||
        lower.contains("rawotaku") ||
        lower.contains("klz9") ||
        lower.contains("klmanga") ||
        lower.contains("weloma") ||
        lower.contains("senmanga") ||
        lower.contains("jmanga") ||
        lower.contains("lovehug") ||
        lower.contains("nicomanga") ||
        lower.contains("manga1000") ||
        lower.contains("manga1001") ||
        lower.contains("dokiraw") ||
        lower.contains("syosetu")
}

/**
 * A single show which contains some episodes/chapters which is sent by the site using their search function.
 *
 * You might wanna include `otherNames` & `total` too, to further improve user experience.
 *
 * You can also store a Map of Strings if you want to save some extra data.
 * **/
data class ShowResponse(
    val name: String,
    val link: String,
    val coverUrl: FileUrl,

    //would be Useful for custom search, ig
    val otherNames: List<String> = listOf(),

    //Total number of Episodes/Chapters in the show.
    val total: Int? = null,

    //In case you want to sent some extra data
    val extra: MutableMap<String, String>? = null,

    //SAnime object from Aniyomi
    @Transient var sAnime: SAnime? = null,

    //SManga object from Aniyomi
    @Transient var sManga: SManga? = null
) : Serializable {
    constructor(
        name: String,
        link: String,
        coverUrl: String,
        otherNames: List<String> = listOf(),
        total: Int? = null,
        extra: MutableMap<String, String>? = null
    ) : this(name, link, FileUrl(coverUrl), otherNames, total, extra)

    constructor(
        name: String,
        link: String,
        coverUrl: String,
        otherNames: List<String> = listOf(),
        total: Int? = null
    ) : this(name, link, FileUrl(coverUrl), otherNames, total)

    constructor(name: String, link: String, coverUrl: String, otherNames: List<String> = listOf())
            : this(name, link, FileUrl(coverUrl), otherNames)

    constructor(name: String, link: String, coverUrl: String)
            : this(name, link, FileUrl(coverUrl))

    constructor(name: String, link: String, coverUrl: String, sAnime: SAnime)
            : this(name, link, FileUrl(coverUrl), sAnime = sAnime)

    constructor(name: String, link: String, coverUrl: String, sManga: SManga)
            : this(name, link, FileUrl(coverUrl), sManga = sManga)

    private fun writeObject(out: java.io.ObjectOutputStream) {
        out.defaultWriteObject()
        val anime = sAnime
        if (anime != null) {
            out.writeBoolean(true)
            out.writeObject(anime.url)
            out.writeObject(anime.title)
            out.writeObject(anime.artist)
            out.writeObject(anime.author)
            out.writeObject(anime.description)
            out.writeObject(anime.genre)
            out.writeInt(anime.status)
            out.writeObject(anime.thumbnail_url)
            out.writeObject(anime.background_url)
            out.writeDouble(anime.season_number)
            out.writeBoolean(anime.initialized)
            runCatching { out.writeObject(anime.memo.toString()) }
        } else {
            out.writeBoolean(false)
        }
        val manga = sManga
        if (manga != null) {
            out.writeBoolean(true)
            out.writeObject(manga.url)
            out.writeObject(manga.title)
            out.writeObject(manga.artist)
            out.writeObject(manga.author)
            out.writeObject(manga.description)
            out.writeObject(manga.genre)
            out.writeInt(manga.status)
            out.writeObject(manga.thumbnail_url)
            out.writeBoolean(manga.initialized)
        } else {
            out.writeBoolean(false)
        }
    }

    private fun readObject(inStream: java.io.ObjectInputStream) {
        inStream.defaultReadObject()
        runCatching {
            if (inStream.readBoolean()) {
                val anime = SAnime.create().apply {
                    url = inStream.readObject() as String
                    title = inStream.readObject() as String
                    artist = inStream.readObject() as? String
                    author = inStream.readObject() as? String
                    description = inStream.readObject() as? String
                    genre = inStream.readObject() as? String
                    status = inStream.readInt()
                    thumbnail_url = inStream.readObject() as? String
                    background_url = inStream.readObject() as? String
                    season_number = inStream.readDouble()
                    initialized = inStream.readBoolean()
                    memo = runCatching {
                        val raw = inStream.readObject() as? String ?: "{}"
                        kotlinx.serialization.json.Json.parseToJsonElement(raw)
                            as? kotlinx.serialization.json.JsonObject
                            ?: kotlinx.serialization.json.JsonObject(emptyMap())
                    }.getOrDefault(kotlinx.serialization.json.JsonObject(emptyMap()))
                }
                sAnime = anime
            }
            if (inStream.readBoolean()) {
                val manga = SManga.create().apply {
                    url = inStream.readObject() as String
                    title = inStream.readObject() as String
                    artist = inStream.readObject() as? String
                    author = inStream.readObject() as? String
                    description = inStream.readObject() as? String
                    genre = inStream.readObject() as? String
                    status = inStream.readInt()
                    thumbnail_url = inStream.readObject() as? String
                    initialized = inStream.readBoolean()
                }
                sManga = manga
            }
        }
    }

    companion object {
        private const val serialVersionUID = 1L
    }
}
