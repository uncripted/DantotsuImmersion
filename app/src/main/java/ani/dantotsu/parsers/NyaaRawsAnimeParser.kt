package ani.dantotsu.parsers

import ani.dantotsu.FileUrl
import ani.dantotsu.addons.torrent.TorrentServerService
import ani.dantotsu.torrent.TorrentServerManager
import ani.dantotsu.util.Logger
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import kotlinx.coroutines.withTimeoutOrNull
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.Locale

/**
 * Integrated SeAnime-style Nyaa Raws anime parser and live torrent streamer.
 * Searches Nyaa Anime Raw (`c=1_4`) using Japanese native title first, then streams
 * selected torrent episodes directly through Dantotsu's built-in libtorrent4j server.
 */
class NyaaRawsAnimeParser : AnimeParser() {
    override val name = "Nyaa Raws [RAW]"
    override val saveName = "NyaaRawsAnime"
    override val hostUrl = "https://nyaa.si"
    override val isNSFW = false
    override val language = "Japanese"
    override val isJapaneseRawSource = true

    override suspend fun search(query: String): List<ShowResponse> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()

        // Allow pasting direct magnet links too
        if (trimmed.startsWith("magnet:?xt=", ignoreCase = true)) {
            val sAnime = SAnime.create().apply {
                title = "Nyaa Magnet Stream"
                url = trimmed
            }
            return listOf(ShowResponse(sAnime.title, trimmed, FileUrl(""), sAnime = sAnime))
        }

        val items = NyaaRawsClient.searchAnimeRaw(trimmed)
        return items.map { item ->
            val displayTitle = NyaaRawsClient.formatDisplayTitle(item)
            val resolvedUrl = item.torrentLink.takeIf { it.startsWith("http", ignoreCase = true) }
                ?: item.magnetUrl
            val sAnime = SAnime.create().apply {
                title = displayTitle
                url = resolvedUrl
            }
            ShowResponse(
                name = displayTitle,
                link = resolvedUrl,
                coverUrl = FileUrl(""),
                extra = mutableMapOf(
                    "infoHash" to item.infoHash,
                    "magnetUrl" to item.magnetUrl,
                    "seeders" to item.seeders.toString(),
                    "size" to item.size,
                    "rawTitle" to item.title,
                ),
                sAnime = sAnime,
            )
        }
    }

    override suspend fun loadEpisodes(
        animeLink: String,
        extra: Map<String, String>?,
        sAnime: SAnime,
    ): List<Episode> {
        val torrentManager = Injekt.get<TorrentServerManager>()
        return try {
            setUserText("Connecting to Nyaa torrent peers...")
            TorrentServerService.start()
            torrentManager.start()
            setUserText("Fetching torrent metadata...")

            val torrent = withTimeoutOrNull(25_000L) {
                torrentManager.addTorrent(
                    url = animeLink,
                    title = sAnime.title.ifBlank { "Nyaa Raw Stream" },
                    poster = "",
                    data = "",
                    save = false,
                )
            } ?: run {
                setUserText("Torrent metadata timed out (no active peers)")
                return emptyList()
            }

            val rawStats = torrent.file_stats ?: emptyList()
            val videoExtensions = listOf(".mkv", ".mp4", ".webm", ".avi", ".mov", ".m4v", ".ts")
            val videoFiles = rawStats.filter { stat ->
                val p = stat.path.lowercase(Locale.ROOT)
                videoExtensions.any { p.endsWith(it) }
            }.ifEmpty { rawStats }

            if (videoFiles.isEmpty()) {
                setUserText("No video files found in torrent")
                return emptyList()
            }

            setUserText("Nyaa torrent ready: ${videoFiles.size} video(s)")
            val relativePaths = TorrentAnimeParser.stripCommonRootDirectory(videoFiles.map { it.path })

            val episodes = videoFiles.mapIndexed { index, stat ->
                val relPath = relativePaths.getOrElse(index) { stat.path }
                val cleanFileName = relPath.replace('\\', '/').substringAfterLast('/')
                val folderName = if (relPath.replace('\\', '/').contains('/')) {
                    relPath.replace('\\', '/').substringBeforeLast('/')
                } else ""

                val epNum = TorrentAnimeParser.episodeNumberFromFileName(cleanFileName)?.let {
                    if (it % 1 == 0f) it.toInt().toString() else it.toString()
                } ?: (index + 1).toString()

                val fileId = stat.id ?: index
                val streamUrl = torrentManager.getLink(torrent, fileId)

                val sEp = SEpisode.create().apply {
                    name = cleanFileName
                    url = streamUrl
                    episode_number = epNum.toFloatOrNull() ?: (index + 1).toFloat()
                    if (folderName.isNotBlank()) scanlator = folderName
                }

                val extraData = mutableMapOf(
                    "torrentHash" to (torrent.hash ?: ""),
                    "fileId" to fileId.toString(),
                    "streamUrl" to streamUrl,
                    "torrentUrl" to animeLink,
                )
                val sizeDesc = if (stat.length > 0) TorrentAnimeParser.formatFileSize(stat.length) else null

                Episode(
                    number = epNum,
                    link = streamUrl,
                    title = cleanFileName,
                    thumbnail = null,
                    description = sizeDesc,
                    isFiller = false,
                    extra = extraData,
                    sEpisode = sEp,
                )
            }

            episodes.sortedWith(
                compareBy<Episode> { it.sEpisode?.scanlator ?: "" }
                    .thenBy { it.sEpisode?.episode_number ?: 0f }
            )
        } catch (e: Exception) {
            Logger.log("NyaaRawsAnimeParser error: ${e.message}")
            setUserText("Failed to load Nyaa torrent: ${e.message}")
            emptyList()
        }
    }

    override suspend fun loadVideoServers(
        episodeLink: String,
        extra: Map<String, String>?,
        sEpisode: SEpisode,
    ): List<VideoServer> {
        return listOf(
            VideoServer(
                name = "Nyaa Raw Stream",
                embed = FileUrl(episodeLink),
                extraData = extra,
            )
        )
    }

    override suspend fun getVideoExtractor(server: VideoServer): VideoExtractor {
        val vid = Video(
            quality = 1080,
            format = VideoType.CONTAINER,
            file = server.embed,
            size = null,
        )
        return object : VideoExtractor() {
            override val server: VideoServer = server
            override suspend fun extract(): VideoContainer = VideoContainer(videos = listOf(vid))
            init {
                videos = listOf(vid)
            }
        }
    }
}
