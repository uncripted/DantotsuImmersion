package ani.dantotsu.parsers

import ani.dantotsu.util.Logger
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.StringReader
import java.net.URLEncoder

data class NyaaTorrentItem(
    val title: String,
    val infoHash: String,
    val magnetUrl: String,
    val torrentLink: String,
    val seeders: Int,
    val leechers: Int,
    val size: String,
    val isRawCategory: Boolean,
)

/**
 * Lightweight SeAnime-style Nyaa.si RSS client for raw Japanese Anime (`c=1_4`) and
 * raw Japanese Manga (`c=3_3`) torrents. Uses Dantotsu's shared OkHttp client with
 * strict timeouts so searches never hang.
 */
object NyaaRawsClient {

    const val CATEGORY_ANIME_RAW = "1_4"
    const val CATEGORY_ANIME_ENGLISH = "1_2"
    const val CATEGORY_MANGA_RAW = "3_3"

    private const val NYAA_RSS_BASE = "https://nyaa.si/?page=rss"
    private const val SEARCH_TIMEOUT_MS = 12_000L

    private val TRACKERS = listOf(
        "http://nyaa.tracker.wf:7777/announce",
        "udp://open.stealth.si:80/announce",
        "udp://tracker.opentrackr.org:1337/announce",
        "udp://exodus.desync.com:6969/announce",
        "udp://tracker.torrent.eu.org:451/announce",
    )

    suspend fun searchAnimeRaw(query: String, limit: Int = 25): List<NyaaTorrentItem> {
        val rawResults = fetchRss(query, CATEGORY_ANIME_RAW, isRaw = true, limit = limit)
        if (rawResults.isNotEmpty()) return rawResults
        // Fallback to general anime category (many JP-audio MKVs like SubsPlease/Erai-raws live here).
        return fetchRss(query, CATEGORY_ANIME_ENGLISH, isRaw = false, limit = limit)
    }

    suspend fun searchMangaRaw(query: String, limit: Int = 25): List<NyaaTorrentItem> {
        return fetchRss(query, CATEGORY_MANGA_RAW, isRaw = true, limit = limit)
    }

    private suspend fun fetchRss(
        query: String,
        category: String,
        isRaw: Boolean,
        limit: Int,
    ): List<NyaaTorrentItem> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()

        withTimeoutOrNull(SEARCH_TIMEOUT_MS) {
            try {
                val encoded = URLEncoder.encode(trimmed, "UTF-8")
                val url = "$NYAA_RSS_BASE&c=$category&s=seeders&o=desc&q=$encoded"
                val client = Injekt.get<NetworkHelper>().client
                val request = Request.Builder()
                    .url(url)
                    .header("User-Agent", "DantotsuImmersion/1.0")
                    .build()

                val xml = client.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) return@withTimeoutOrNull emptyList()
                    resp.body.string()
                }
                val parsed = parseRss(xml, isRaw)
                val seeded = parsed.filter { it.seeders > 0 }
                (if (seeded.isNotEmpty()) seeded else parsed).take(limit)
            } catch (e: Exception) {
                Logger.log("NyaaRawsClient fetch failed ($category, $trimmed): ${e.message}")
                emptyList()
            }
        } ?: emptyList()
    }

    private fun parseRss(xml: String, isRaw: Boolean): List<NyaaTorrentItem> {
        if (xml.isBlank()) return emptyList()
        val items = mutableListOf<NyaaTorrentItem>()
        try {
            val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = false }
            val parser = factory.newPullParser()
            parser.setInput(StringReader(xml))

            var inItem = false
            var title = ""
            var link = ""
            var infoHash = ""
            var seeders = 0
            var leechers = 0
            var size = ""

            var eventType = parser.eventType
            while (eventType != XmlPullParser.END_DOCUMENT) {
                when (eventType) {
                    XmlPullParser.START_TAG -> {
                        val tag = parser.name.orEmpty().lowercase()
                        if (tag == "item") {
                            inItem = true
                            title = ""
                            link = ""
                            infoHash = ""
                            seeders = 0
                            leechers = 0
                            size = ""
                        } else if (inItem) {
                            when (tag) {
                                "title" -> title = parser.nextText().trim()
                                "link" -> link = parser.nextText().trim()
                                "nyaa:infohash", "infohash" -> infoHash = parser.nextText().trim()
                                "nyaa:seeders", "seeders" -> seeders = parser.nextText().trim().toIntOrNull() ?: 0
                                "nyaa:leechers", "leechers" -> leechers = parser.nextText().trim().toIntOrNull() ?: 0
                                "nyaa:size", "size" -> size = parser.nextText().trim()
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        if (parser.name.equals("item", ignoreCase = true) && inItem) {
                            inItem = false
                            if (title.isNotBlank() && (infoHash.isNotBlank() || link.isNotBlank())) {
                                val magnet = if (infoHash.isNotBlank()) {
                                    buildMagnetUri(infoHash, title)
                                } else {
                                    link
                                }
                                items.add(
                                    NyaaTorrentItem(
                                        title = title,
                                        infoHash = infoHash,
                                        magnetUrl = magnet,
                                        torrentLink = link,
                                        seeders = seeders,
                                        leechers = leechers,
                                        size = size,
                                        isRawCategory = isRaw,
                                    )
                                )
                            }
                        }
                    }
                }
                eventType = parser.next()
            }
        } catch (e: Exception) {
            Logger.log("NyaaRawsClient XML parse error: ${e.message}")
        }
        return items
    }

    fun buildMagnetUri(infoHash: String, displayName: String): String {
        val dn = URLEncoder.encode(displayName, "UTF-8")
        val trParams = TRACKERS.joinToString("") { "&tr=${URLEncoder.encode(it, "UTF-8")}" }
        return "magnet:?xt=urn:btih:${infoHash.trim()}&dn=$dn$trParams"
    }

    fun formatDisplayTitle(item: NyaaTorrentItem): String {
        val badge = if (item.isRawCategory) "RAW" else "JP"
        val meta = buildList {
            add(badge)
            if (item.seeders > 0) add("${item.seeders} SE")
            if (item.size.isNotBlank()) add(item.size)
        }.joinToString(" · ")
        return "[$meta] ${item.title}"
    }
}
