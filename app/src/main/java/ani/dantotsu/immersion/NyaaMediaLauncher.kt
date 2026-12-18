package ani.dantotsu.immersion

import android.content.Context
import android.content.Intent
import ani.dantotsu.FileUrl
import ani.dantotsu.media.Media
import ani.dantotsu.media.MediaSingleton
import ani.dantotsu.media.Selected
import ani.dantotsu.media.anime.Anime
import ani.dantotsu.media.anime.Episode
import ani.dantotsu.media.anime.MpvPlayerActivity
import ani.dantotsu.media.manga.Manga
import ani.dantotsu.media.manga.MangaChapter
import ani.dantotsu.media.manga.mangareader.MangaReaderActivity
import ani.dantotsu.parsers.MangaImage
import ani.dantotsu.parsers.TorrentAnimeParser
import ani.dantotsu.parsers.Video
import ani.dantotsu.parsers.VideoContainer
import ani.dantotsu.parsers.VideoExtractor
import ani.dantotsu.parsers.VideoServer
import ani.dantotsu.parsers.VideoType
import ani.dantotsu.snackString
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import java.io.File

/**
 * Launches cached Nyaa manga chapters directly into [MangaReaderActivity] (preserving full
 * layout-aware & furigana-aware on-click OCR + Yomitan popup) and cached/streamed Nyaa anime
 * videos into [MpvPlayerActivity] (preserving Jimaku auto-subtitles + clickable dictionary + Anki).
 */
object NyaaMediaLauncher {

    const val LOCAL_DIR_PREFIX = "nyaa-local-dir|"
    const val STREAM_PAGE_PREFIX = "nyaa-stream-page://"

    fun loadImagesFromDirectory(dirPath: String): List<MangaImage> {
        val dir = File(dirPath)
        if (!dir.isDirectory) return emptyList()
        val files = dir.listFiles()
            ?.filter { it.isFile && NyaaTorrentTreeBuilder.isSupportedImage(it.name) }
            ?.sortedWith(compareBy(NyaaTorrentTreeBuilder.NATURAL_COMPARATOR) { it.name })
            ?: return emptyList()
        return files.mapIndexed { idx, file ->
            val path = file.absolutePath
            MangaImage(
                url = FileUrl(path),
                useTransformation = false,
                page = Page(idx, path, path),
            )
        }
    }

    /**
     * Opens a sequentially streaming Nyaa manga chapter/volume IMMEDIATELY (as soon as Page 1 is
     * ready!) while remaining pages continue downloading & caching in the background.
     * Pages resolve through `BaseImageAdapter` -> `NyaaCacheManager.awaitStreamedPage(...)`,
     * which also boosts BitTorrent deadlines on-demand if the user skips ahead with the slider!
     */
    fun openStreamingManga(
        context: Context,
        entry: NyaaCacheEntry,
        existingMedia: Media? = null,
    ): Boolean {
        if (entry.state == NyaaDownloadState.CACHED) {
            return openCachedManga(context, entry, 0, existingMedia)
        }
        val pageCount = entry.expectedPages.coerceAtLeast(entry.readyPages)
        if (pageCount <= 0) {
            snackString("Waiting for first page…")
            return false
        }

        val numStr = extractChapterNumber(entry.itemTitle) ?: "1"
        val link = "$STREAM_PAGE_PREFIX${entry.id}"
        val sChap = SChapter.create().apply {
            name = entry.itemTitle
            url = link
            chapter_number = numStr.toFloatOrNull() ?: 1f
            scanlator = "Nyaa RAW (Streaming)"
        }
        val chapter = MangaChapter(
            number = numStr,
            link = link,
            title = entry.itemTitle,
            scanlator = "Nyaa RAW (Streaming)",
            sChapter = sChap,
        )
        val streamImages = List(pageCount) { idx ->
            val pageUrl = "$STREAM_PAGE_PREFIX${entry.id}/$idx"
            MangaImage(
                url = FileUrl(pageUrl),
                useTransformation = false,
                page = Page(idx, pageUrl, pageUrl),
            )
        }
        chapter.addImages(streamImages)

        val chaptersMap = LinkedHashMap<String, MangaChapter>().apply {
            put(chapter.uniqueNumber(), chapter)
        }
        val readerMedia = if (existingMedia != null) {
            existingMedia.copy(
                manga = (existingMedia.manga ?: Manga(totalChapters = 1)).copy(
                    chapters = chaptersMap,
                    selectedChapter = chapter,
                ),
                selected = existingMedia.selected ?: Selected(),
            )
        } else {
            Media(
                manga = Manga(
                    totalChapters = 1,
                    chapters = chaptersMap,
                    selectedChapter = chapter,
                ),
                id = if (entry.mediaId > 0) entry.mediaId else entry.id.hashCode(),
                name = entry.mediaTitle.ifBlank { entry.torrentTitle },
                nameRomaji = entry.mediaTitle.ifBlank { entry.torrentTitle },
                userPreferredName = entry.mediaTitle.ifBlank { entry.torrentTitle },
                nameNative = entry.mediaNativeTitle,
                cover = entry.mediaCover.takeIf { it.isNotBlank() },
                isAdult = false,
                format = "MANGA",
                countryOfOrigin = "JP",
                selected = Selected(),
            )
        }

        MediaSingleton.media = readerMedia
        val intent = Intent(context, MangaReaderActivity::class.java).apply {
            if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        return true
    }

    /**
     * Opens a cached manga [entry] (and specific [subChapterIndex] if the archive extracted into
     * multiple chapters) straight into [MangaReaderActivity]. Populates all sibling sub-chapters
     * (and any other cached chapters from the same torrent) so chapter navigation works smoothly.
     */
    fun openCachedManga(
        context: Context,
        entry: NyaaCacheEntry,
        subChapterIndex: Int = 0,
        existingMedia: Media? = null,
    ): Boolean {
        val cache = NyaaCacheManager.getInstance(context)
        cache.touch(entry.id)

        val subs = entry.subChapters.ifEmpty {
            val d = File(entry.localPath)
            val count = d.listFiles()?.count { it.isFile && NyaaTorrentTreeBuilder.isSupportedImage(it.name) } ?: 0
            if (count > 0) listOf(NyaaCachedSubChapter(entry.itemTitle, entry.localPath, count)) else emptyList()
        }
        if (subs.isEmpty()) {
            snackString("Cached chapter files not found on disk")
            return false
        }

        val safeSubIdx = subChapterIndex.coerceIn(0, subs.lastIndex)
        val chaptersMap = LinkedHashMap<String, MangaChapter>()
        var chosenChapter: MangaChapter? = null

        // Collect all cached chapters for this media/torrent (ordered naturally) so next/prev chapter works!
        val siblingEntries = cache.findEntriesForTorrent(entry.infoHash)
            .filter { !it.isAnime && it.state == NyaaDownloadState.CACHED }
            .sortedWith(compareBy(NyaaTorrentTreeBuilder.NATURAL_COMPARATOR) { it.itemTitle })
            .ifEmpty { listOf(entry) }

        var chapterCounter = 1
        for (sib in siblingEntries) {
            val sibSubs = sib.subChapters.ifEmpty {
                listOf(NyaaCachedSubChapter(sib.itemTitle, sib.localPath, 0))
            }
            sibSubs.forEachIndexed { idx, sub ->
                val numStr = extractChapterNumber(sub.name) ?: chapterCounter.toString()
                val link = "$LOCAL_DIR_PREFIX${sub.dirPath}"
                val title = if (sibSubs.size > 1 && sib.itemTitle != sub.name) {
                    "${sib.itemTitle} · ${sub.name}"
                } else {
                    sub.name
                }
                val sChap = SChapter.create().apply {
                    name = title
                    url = link
                    chapter_number = numStr.toFloatOrNull() ?: chapterCounter.toFloat()
                    scanlator = "Nyaa RAW (Cached)"
                }
                val ch = MangaChapter(
                    number = if (chaptersMap.containsKey("$numStr-Nyaa RAW (Cached)")) "$numStr.$chapterCounter" else numStr,
                    link = link,
                    title = title,
                    scanlator = "Nyaa RAW (Cached)",
                    sChapter = sChap,
                )
                if (sib.id == entry.id && idx == safeSubIdx) {
                    val preloaded = loadImagesFromDirectory(sub.dirPath)
                    if (preloaded.isEmpty()) {
                        snackString("No readable images in ${sub.name}")
                        return false
                    }
                    ch.addImages(preloaded)
                    chosenChapter = ch
                }
                chaptersMap[ch.uniqueNumber()] = ch
                chapterCounter++
            }
        }

        val selectedChapter = chosenChapter ?: return false

        val readerMedia = if (existingMedia != null) {
            existingMedia.copy(
                manga = (existingMedia.manga ?: Manga(totalChapters = chaptersMap.size)).copy(
                    chapters = chaptersMap,
                    selectedChapter = selectedChapter,
                ),
                selected = existingMedia.selected ?: Selected(),
            )
        } else {
            Media(
                manga = Manga(
                    totalChapters = chaptersMap.size,
                    chapters = chaptersMap,
                    selectedChapter = selectedChapter,
                ),
                id = if (entry.mediaId > 0) entry.mediaId else entry.id.hashCode(),
                name = entry.mediaTitle.ifBlank { entry.torrentTitle },
                nameRomaji = entry.mediaTitle.ifBlank { entry.torrentTitle },
                userPreferredName = entry.mediaTitle.ifBlank { entry.torrentTitle },
                nameNative = entry.mediaNativeTitle,
                cover = entry.mediaCover.takeIf { it.isNotBlank() },
                isAdult = false,
                format = "MANGA",
                countryOfOrigin = "JP",
                selected = Selected(),
            )
        }

        MediaSingleton.media = readerMedia
        val intent = Intent(context, MangaReaderActivity::class.java).apply {
            if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        return true
    }

    /**
     * Opens either a cached local anime video file or a live `TorrentHttpServer` stream URL
     * directly in [MpvPlayerActivity], preserving AniList metadata for Jimaku auto-subtitles.
     */
    fun openAnimeVideo(
        context: Context,
        playbackUrlOrPath: String,
        episodeTitle: String,
        serverLabel: String,
        existingMedia: Media? = null,
        fallbackMediaId: Int = -1,
        fallbackMediaTitle: String = episodeTitle,
        fallbackNativeTitle: String? = null,
        fallbackCover: String? = null,
    ) {
        val epNum = TorrentAnimeParser.episodeNumberFromFileName(episodeTitle)?.let {
            if (it % 1f == 0f) it.toInt().toString() else it.toString()
        } ?: "1"

        val sEp = SEpisode.create().apply {
            name = episodeTitle
            url = playbackUrlOrPath
            episode_number = epNum.toFloatOrNull() ?: 1f
            scanlator = serverLabel
        }
        val vid = Video(
            quality = 1080,
            format = VideoType.CONTAINER,
            file = FileUrl(playbackUrlOrPath),
            size = null,
        )
        val extractor = object : VideoExtractor() {
            override val server = VideoServer(name = serverLabel, embed = FileUrl(playbackUrlOrPath))
            override suspend fun extract(): VideoContainer = VideoContainer(videos = listOf(vid))
            init {
                videos = listOf(vid)
            }
        }
        val episode = Episode(
            number = epNum,
            link = playbackUrlOrPath,
            title = episodeTitle,
            sEpisode = sEp,
        ).apply {
            extractors = mutableListOf(extractor)
            selectedExtractor = serverLabel
            selectedVideo = 0
        }

        val episodesMap = mutableMapOf(epNum to episode)
        val playerMedia = if (existingMedia != null) {
            existingMedia.copy(
                anime = (existingMedia.anime ?: Anime(totalEpisodes = 1)).copy(
                    episodes = episodesMap,
                    selectedEpisode = epNum,
                ),
                selected = existingMedia.selected ?: Selected(),
            )
        } else {
            Media(
                anime = Anime(
                    totalEpisodes = 1,
                    episodes = episodesMap,
                    selectedEpisode = epNum,
                ),
                id = if (fallbackMediaId > 0) fallbackMediaId else playbackUrlOrPath.hashCode(),
                name = fallbackMediaTitle,
                nameRomaji = fallbackMediaTitle,
                userPreferredName = fallbackMediaTitle,
                nameNative = fallbackNativeTitle,
                cover = fallbackCover?.takeIf { it.isNotBlank() },
                isAdult = false,
                format = "TV",
                countryOfOrigin = "JP",
                selected = Selected(),
            )
        }

        MpvPlayerActivity.media = playerMedia
        MpvPlayerActivity.initialized = true
        val intent = Intent(context, MpvPlayerActivity::class.java).apply {
            if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    private fun extractChapterNumber(name: String): String? {
        val patterns = listOf(
            Regex("""(?:ch(?:ap(?:ter)?)?\.?\s*|#)(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE),
            Regex("""第(\d+(?:\.\d+)?)[話巻]"""),
            Regex("""(?:vol(?:ume)?\.?\s*|v)(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE),
            Regex("""\b(\d{1,4}(?:\.\d+)?)\b"""),
        )
        for (p in patterns) {
            p.find(name)?.groupValues?.getOrNull(1)?.let { return it.trimStart('0').ifEmpty { "0" } }
        }
        return null
    }
}
