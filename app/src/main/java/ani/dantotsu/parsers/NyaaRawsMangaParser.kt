package ani.dantotsu.parsers

import android.app.Application
import ani.dantotsu.FileUrl
import ani.dantotsu.addons.torrent.TorrentServerService
import ani.dantotsu.torrent.TorrentServerManager
import ani.dantotsu.util.Logger
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.zip.ZipInputStream

/**
 * Integrated SeAnime-style Nyaa Raws manga parser and torrent reader.
 * Searches Nyaa Literature Raw (`c=3_3`) using Japanese native title first, lists volumes/chapters
 * (`.cbz`/`.zip` archives or loose image folders) via Dantotsu's built-in libtorrent4j server,
 * and streams/extracts pages directly into MangaReaderActivity with full OCR support.
 */
class NyaaRawsMangaParser : MangaParser() {
    override val name = "Nyaa Raws [RAW]"
    override val saveName = "NyaaRawsManga"
    override val hostUrl = "https://nyaa.si"
    override val isNSFW = false
    override val language = "Japanese"
    override val isJapaneseRawSource = true

    override suspend fun search(query: String): List<ShowResponse> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()

        if (trimmed.startsWith("magnet:?xt=", ignoreCase = true)) {
            val sManga = SManga.create().apply {
                title = "Nyaa Manga Torrent"
                url = trimmed
            }
            return listOf(ShowResponse(sManga.title, trimmed, FileUrl(""), sManga = sManga))
        }

        val items = NyaaRawsClient.searchMangaRaw(trimmed)
        return items.map { item ->
            val displayTitle = NyaaRawsClient.formatDisplayTitle(item)
            val resolvedUrl = item.torrentLink.takeIf { it.startsWith("http", ignoreCase = true) }
                ?: item.magnetUrl
            val sManga = SManga.create().apply {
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
                sManga = sManga,
            )
        }
    }

    override suspend fun loadChapters(
        mangaLink: String,
        extra: Map<String, String>?,
        sManga: SManga,
    ): List<MangaChapter> {
        val torrentManager = Injekt.get<TorrentServerManager>()
        return try {
            setUserText("Connecting to Nyaa manga peers...")
            TorrentServerService.start()
            torrentManager.start()
            setUserText("Fetching manga torrent metadata...")

            val torrent = withTimeoutOrNull(12_000L) {
                torrentManager.inspectTorrentFiles(
                    url = mangaLink,
                    title = sManga.title.ifBlank { "Nyaa Raw Manga" },
                    fallbackMagnet = extra?.get("magnetUrl"),
                )
            } ?: run {
                setUserText("Tap Nyaa Raws Explorer above to browse torrent files")
                return emptyList()
            }

            val rawStats = torrent.file_stats ?: emptyList()
            if (rawStats.isEmpty()) {
                setUserText("No files found in torrent")
                return emptyList()
            }

            val hash = torrent.hash.orEmpty().ifBlank { mangaLink.hashCode().toString() }
            val relativePaths = TorrentAnimeParser.stripCommonRootDirectory(rawStats.map { it.path })

            val chapters = mutableListOf<MangaChapter>()

            // 1. Archive volumes/chapters (.cbz / .zip)
            val archiveIndices = rawStats.indices.filter { idx ->
                val lower = rawStats[idx].path.lowercase(Locale.ROOT)
                lower.endsWith(".cbz") || lower.endsWith(".zip")
            }

            if (archiveIndices.isNotEmpty()) {
                archiveIndices.forEachIndexed { order, idx ->
                    val stat = rawStats[idx]
                    val relPath = relativePaths.getOrElse(idx) { stat.path }.replace('\\', '/')
                    val fileName = relPath.substringAfterLast('/')
                    val cleanTitle = fileName.substringBeforeLast('.')
                    val fileId = stat.id ?: idx
                    val streamUrl = torrentManager.getLink(torrent, fileId)
                    val chapterLink = "$PREFIX_ARCHIVE|$hash|$fileId|$streamUrl"
                    val volNum = extractVolumeOrChapterNumber(cleanTitle) ?: (order + 1).toString()
                    val sizeDesc = if (stat.length > 0) TorrentAnimeParser.formatFileSize(stat.length) else "RAW"

                    val sChapter = SChapter.create().apply {
                        name = cleanTitle
                        url = chapterLink
                        chapter_number = volNum.toFloatOrNull() ?: (order + 1).toFloat()
                        scanlator = "Nyaa RAW · $sizeDesc"
                    }
                    chapters.add(
                        MangaChapter(
                            number = volNum,
                            link = chapterLink,
                            title = cleanTitle,
                            scanlator = sChapter.scanlator.orEmpty(),
                            sChapter = sChapter,
                        )
                    )
                }
            } else {
                // 2. Loose image files grouped by folder
                val imageIndices = rawStats.indices.filter { idx ->
                    isSupportedImageName(rawStats[idx].path)
                }
                val byFolder = imageIndices.groupBy { idx ->
                    val rel = relativePaths.getOrElse(idx) { rawStats[idx].path }.replace('\\', '/')
                    if (rel.contains('/')) rel.substringBeforeLast('/') else "Volume 1"
                }
                byFolder.entries.sortedWith(compareBy(NATURAL_COMPARATOR) { it.key })
                    .forEachIndexed { order, (folder, indices) ->
                        val sortedUrls = indices
                            .sortedWith(compareBy(NATURAL_COMPARATOR) { rawStats[it].path })
                            .map { idx ->
                                val fileId = rawStats[idx].id ?: idx
                                torrentManager.getLink(torrent, fileId)
                            }
                        val chapterLink = "$PREFIX_FOLDER|$hash|${sortedUrls.joinToString("\n")}"
                        val volNum = extractVolumeOrChapterNumber(folder) ?: (order + 1).toString()
                        val sChapter = SChapter.create().apply {
                            name = folder
                            url = chapterLink
                            chapter_number = volNum.toFloatOrNull() ?: (order + 1).toFloat()
                            scanlator = "Nyaa RAW · ${sortedUrls.size}p"
                        }
                        chapters.add(
                            MangaChapter(
                                number = volNum,
                                link = chapterLink,
                                title = folder,
                                scanlator = sChapter.scanlator.orEmpty(),
                                sChapter = sChapter,
                            )
                        )
                    }
            }

            setUserText("Nyaa manga ready: ${chapters.size} volume(s)")
            chapters.sortedWith(compareBy<MangaChapter> { it.sChapter.chapter_number }.thenBy(NATURAL_COMPARATOR) { it.title ?: "" })
        } catch (e: Exception) {
            Logger.log("NyaaRawsMangaParser loadChapters error: ${e.message}")
            setUserText("Failed to load Nyaa manga: ${e.message}")
            emptyList()
        }
    }

    override suspend fun loadImages(chapterLink: String, sChapter: SChapter): List<MangaImage> =
        withContext(Dispatchers.IO) {
            if (chapterLink.startsWith("$PREFIX_FOLDER|")) {
                val payload = chapterLink.substringAfter("$PREFIX_FOLDER|").substringAfter("|")
                val urls = payload.split('\n').filter { it.isNotBlank() }
                return@withContext urls.mapIndexed { idx, url ->
                    MangaImage(
                        url = FileUrl(url),
                        useTransformation = false,
                        page = Page(idx, url, url),
                    )
                }
            }

            if (chapterLink.startsWith("$PREFIX_ARCHIVE|")) {
                val parts = chapterLink.split('|', limit = 4)
                if (parts.size < 4) return@withContext emptyList()
                val hash = parts[1].replace(Regex("[^A-Za-z0-9_-]"), "")
                val fileId = parts[2].replace(Regex("[^0-9]"), "")
                val streamUrl = parts[3]

                val app = Injekt.get<Application>()
                // Fast path: reuse persistent NyaaCacheManager chapter if already downloaded via SeAnime tree explorer
                val cache = ani.dantotsu.immersion.NyaaCacheManager.getInstance(app)
                cache.findCached(hash, "arc:$fileId")?.let { cached ->
                    cache.touch(cached.id)
                    val dirPath = cached.subChapters.firstOrNull()?.dirPath ?: cached.localPath
                    val cachedImgs = ani.dantotsu.immersion.NyaaMediaLauncher.loadImagesFromDirectory(dirPath)
                    if (cachedImgs.isNotEmpty()) return@withContext cachedImgs
                }

                val rootCache = File(app.cacheDir, "nyaa_manga").apply { mkdirs() }
                val targetDir = File(rootCache, "${hash}_$fileId")
                val doneMarker = File(targetDir, ".extracted")

                if (!doneMarker.exists()) {
                    pruneOldVolumes(rootCache, keep = 2)
                    targetDir.deleteRecursively()
                    targetDir.mkdirs()

                    val ok = downloadAndExtractZip(streamUrl, targetDir)
                    if (!ok) {
                        targetDir.deleteRecursively()
                        return@withContext emptyList()
                    }
                    doneMarker.writeText("ok")
                }

                val imageFiles = targetDir.listFiles()
                    ?.filter { it.isFile && isSupportedImageName(it.name) }
                    ?.sortedWith(compareBy(NATURAL_COMPARATOR) { it.name })
                    ?: emptyList()

                return@withContext imageFiles.mapIndexed { idx, file ->
                    val path = file.absolutePath
                    MangaImage(
                        url = FileUrl(path),
                        useTransformation = false,
                        page = Page(idx, path, path),
                    )
                }
            }

            emptyList()
        }

    private fun downloadAndExtractZip(streamUrl: String, targetDir: File): Boolean {
        return try {
            val client = Injekt.get<NetworkHelper>().client
            val request = Request.Builder().url(streamUrl).build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return false
                var extracted = 0
                ZipInputStream(BufferedInputStream(response.body.byteStream())).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory && isSupportedImageName(entry.name)) {
                            val safeName = entry.name.replace('\\', '/').replace('/', '_')
                            val outFile = File(targetDir, safeName)
                            FileOutputStream(outFile).use { fos ->
                                zis.copyTo(fos, bufferSize = 32 * 1024)
                            }
                            extracted++
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
                extracted > 0
            }
        } catch (e: Exception) {
            Logger.log("NyaaRawsMangaParser archive extract failed: ${e.message}")
            false
        }
    }

    private fun pruneOldVolumes(rootCache: File, keep: Int) {
        val dirs = rootCache.listFiles()?.filter { it.isDirectory }
            ?.sortedByDescending { it.lastModified() }
            ?: return
        dirs.drop(keep).forEach { runCatching { it.deleteRecursively() } }
    }

    companion object {
        private const val PREFIX_ARCHIVE = "nyaa-archive"
        private const val PREFIX_FOLDER = "nyaa-folder"

        private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp", "avif", "bmp", "gif")
        private val VOLUME_REGEX = Regex("""(?i)(?:v|vol\.?|第|#|ch\.?|c)\s*0*(\d+(?:\.\d+)?)""")
        private val PLAIN_NUM_REGEX = Regex("""(?<!\d)0*(\d{1,3}(?:\.\d+)?)(?!\d)""")

        private fun isSupportedImageName(path: String): Boolean {
            val name = path.replace('\\', '/').substringAfterLast('/')
            if (name.startsWith(".") || name.startsWith("__MACOSX")) return false
            val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            return ext in IMAGE_EXTS
        }

        private fun extractVolumeOrChapterNumber(name: String): String? {
            VOLUME_REGEX.find(name)?.let { return it.groupValues[1] }
            return PLAIN_NUM_REGEX.findAll(name).lastOrNull()?.groupValues?.get(1)
        }

        private val NATURAL_COMPARATOR = Comparator<String> { a, b ->
            val chunksA = splitNumericChunks(a)
            val chunksB = splitNumericChunks(b)
            val len = minOf(chunksA.size, chunksB.size)
            for (i in 0 until len) {
                val ca = chunksA[i]
                val cb = chunksB[i]
                val na = ca.toLongOrNull()
                val nb = cb.toLongOrNull()
                val cmp = if (na != null && nb != null) na.compareTo(nb) else ca.compareTo(cb, ignoreCase = true)
                if (cmp != 0) return@Comparator cmp
            }
            chunksA.size.compareTo(chunksB.size)
        }

        private fun splitNumericChunks(s: String): List<String> {
            val result = mutableListOf<String>()
            val sb = StringBuilder()
            var digitMode = false
            for (c in s) {
                val isDigit = c.isDigit()
                if (sb.isNotEmpty() && isDigit != digitMode) {
                    result.add(sb.toString())
                    sb.setLength(0)
                }
                digitMode = isDigit
                sb.append(c)
            }
            if (sb.isNotEmpty()) result.add(sb.toString())
            return result
        }
    }
}
