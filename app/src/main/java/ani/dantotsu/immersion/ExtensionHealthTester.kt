package ani.dantotsu.immersion

import ani.dantotsu.parsers.isJapaneseRawExtensionName
import ani.dantotsu.util.Logger
import eu.kanade.tachiyomi.animesource.AnimeCatalogueSource
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.extension.anime.model.AnimeExtension
import eu.kanade.tachiyomi.extension.manga.model.MangaExtension
import eu.kanade.tachiyomi.network.interceptor.CloudflareBypassException
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.MangaSource
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import tachiyomi.core.util.lang.awaitSingle
import java.util.Locale

enum class ExtensionHealthStatus {
    UNTESTED,
    TESTING,
    WORKING,
    CLOUDFLARE,
    BROKEN,
}

data class ExtensionHealthResult(
    val status: ExtensionHealthStatus,
    val detail: String,
    val latencyMs: Long = 0L,
    val testedAtMs: Long = System.currentTimeMillis(),
)

/**
 * SeAnime-style automated extension health tester.
 * End-to-end probes installed Anime and Manga extensions using the exact same Mihon 1.6 /
 * Aniyomi compatibility paths as [ani.dantotsu.parsers.AniyomiAdapter] (including seasonal
 * sources, `getMangaUpdate`, multi-language source preference, and multi-entry fallback)
 * so working extensions are not falsely marked broken.
 */
object ExtensionHealthTester {
    private const val CACHE_TTL_MS = 30L * 60L * 1000L
    private const val PROBE_TIMEOUT_MS = 28_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val concurrency = Semaphore(3)

    private val _results = MutableStateFlow<Map<String, ExtensionHealthResult>>(emptyMap())
    val results: StateFlow<Map<String, ExtensionHealthResult>> = _results.asStateFlow()

    fun testAllAnime(extensions: List<AnimeExtension.Installed>, force: Boolean = false) {
        extensions.forEach { ext -> testAnimeExtension(ext, force) }
    }

    fun testAllManga(extensions: List<MangaExtension.Installed>, force: Boolean = false) {
        extensions.forEach { ext -> testMangaExtension(ext, force) }
    }

    fun testAnimeExtension(ext: AnimeExtension.Installed, force: Boolean = true) {
        if (!shouldRun(ext.pkgName, force)) return
        setStatus(ext.pkgName, ExtensionHealthResult(ExtensionHealthStatus.TESTING, "Testing…"))
        scope.launch {
            concurrency.withPermit {
                val started = System.currentTimeMillis()
                val outcome = try {
                    withTimeout(PROBE_TIMEOUT_MS) { probeAnime(ext) }
                } catch (e: Throwable) {
                    classifyError(e, System.currentTimeMillis() - started)
                }
                setStatus(ext.pkgName, outcome)
            }
        }
    }

    fun testMangaExtension(ext: MangaExtension.Installed, force: Boolean = true) {
        if (!shouldRun(ext.pkgName, force)) return
        setStatus(ext.pkgName, ExtensionHealthResult(ExtensionHealthStatus.TESTING, "Testing…"))
        scope.launch {
            concurrency.withPermit {
                val started = System.currentTimeMillis()
                val outcome = try {
                    withTimeout(PROBE_TIMEOUT_MS) { probeManga(ext) }
                } catch (e: Throwable) {
                    classifyError(e, System.currentTimeMillis() - started)
                }
                setStatus(ext.pkgName, outcome)
            }
        }
    }

    private fun shouldRun(pkgName: String, force: Boolean): Boolean {
        val current = _results.value[pkgName]
        if (current?.status == ExtensionHealthStatus.TESTING) return false
        if (!force && current != null && (System.currentTimeMillis() - current.testedAtMs) < CACHE_TTL_MS) {
            return false
        }
        return true
    }

    private fun pickBestAnimeSource(ext: AnimeExtension.Installed): AnimeCatalogueSource? {
        val candidates = ext.sources.filterIsInstance<AnimeCatalogueSource>()
        if (candidates.isEmpty()) return null
        return candidates.firstOrNull { it.lang.equals("all", ignoreCase = true) }
            ?: candidates.firstOrNull { it.lang.equals("en", ignoreCase = true) }
            ?: candidates.firstOrNull { it.lang.equals("ja", ignoreCase = true) }
            ?: candidates.first()
    }

    private fun pickBestMangaSource(ext: MangaExtension.Installed): CatalogueSource? {
        val candidates = ext.sources.filterIsInstance<CatalogueSource>()
        if (candidates.isEmpty()) return null
        return candidates.firstOrNull { it.lang.equals("all", ignoreCase = true) }
            ?: candidates.firstOrNull { it.lang.equals("en", ignoreCase = true) }
            ?: candidates.firstOrNull { it.lang.equals("ja", ignoreCase = true) }
            ?: candidates.first()
    }

    private suspend fun probeAnime(ext: AnimeExtension.Installed): ExtensionHealthResult {
        val started = System.currentTimeMillis()
        val source = pickBestAnimeSource(ext)
            ?: return ExtensionHealthResult(ExtensionHealthStatus.BROKEN, "No source")

        val isRaw = source.lang.equals("ja", ignoreCase = true) || isJapaneseRawExtensionName(ext.name)
        var lastError: Throwable? = null

        val page = fetchAnimeCatalogPage(source, isRaw) { err -> lastError = err }
        val candidates = page?.animes.orEmpty().take(3)
        if (candidates.isEmpty()) {
            return lastError?.let { classifyError(it, elapsed(started)) }
                ?: ExtensionHealthResult(ExtensionHealthStatus.BROKEN, "No search results", elapsed(started))
        }

        for (anime in candidates) {
            val episodes = try {
                fetchAnimeEpisodes(source, anime)
            } catch (e: Throwable) {
                lastError = e
                emptyList()
            }
            if (episodes.isEmpty()) continue

            // Check up to 2 episodes (e.g. skip an un-aired/trailer episode 0).
            for (ep in episodes.take(2)) {
                val videos = try {
                    fetchAnyVideos(source, ep)
                } catch (e: Throwable) {
                    lastError = e
                    emptyList()
                }
                val playable = videos.any { isPlayableVideo(it) }
                if (playable) {
                    val ms = elapsed(started)
                    return ExtensionHealthResult(
                        ExtensionHealthStatus.WORKING,
                        "${videos.size} stream(s) • ${ms}ms",
                        ms,
                    )
                }
            }
        }

        return lastError?.let { classifyError(it, elapsed(started)) }
            ?: ExtensionHealthResult(ExtensionHealthStatus.BROKEN, "No playable streams", elapsed(started))
    }

    @Suppress("DEPRECATION")
    private suspend fun fetchAnimeCatalogPage(
        source: AnimeCatalogueSource,
        isRaw: Boolean,
        onError: (Throwable) -> Unit,
    ): AnimesPage? {
        try {
            val pop = try {
                source.getPopularAnime(1)
            } catch (e: Throwable) {
                if (e is AbstractMethodError || e is NoSuchMethodError) {
                    source.fetchPopularAnime(1).awaitSingle()
                } else {
                    throw e
                }
            }
            if (pop.animes.isNotEmpty()) return pop
        } catch (e: Throwable) {
            onError(e)
            if (isCloudflareError(e)) throw e
        }

        if (source.supportsLatest) {
            try {
                val latest = try {
                    source.getLatestUpdates(1)
                } catch (e: Throwable) {
                    if (e is AbstractMethodError || e is NoSuchMethodError) {
                        source.fetchLatestUpdates(1).awaitSingle()
                    } else {
                        throw e
                    }
                }
                if (latest.animes.isNotEmpty()) return latest
            } catch (e: Throwable) {
                onError(e)
                if (isCloudflareError(e)) throw e
            }
        }

        val queries = if (isRaw) listOf("ワンピース", "one piece") else listOf("one piece", "naruto")
        for (q in queries) {
            try {
                val search = try {
                    source.getSearchAnime(1, q, source.getFilterList())
                } catch (e: Throwable) {
                    if (e is AbstractMethodError || e is NoSuchMethodError) {
                        source.fetchSearchAnime(1, q, source.getFilterList()).awaitSingle()
                    } else {
                        throw e
                    }
                }
                if (search.animes.isNotEmpty()) return search
            } catch (e: Throwable) {
                onError(e)
                if (isCloudflareError(e)) throw e
            }
        }
        return null
    }

    @Suppress("DEPRECATION")
    private suspend fun fetchAnimeEpisodes(source: AnimeSource, anime: SAnime): List<SEpisode> {
        // Seasonal extensions expose seasons before episodes.
        val seasons = runCatching { source.getSeasonList(anime) }.getOrNull()
        val targetAnime = seasons?.firstOrNull() ?: anime
        return try {
            source.getEpisodeList(targetAnime)
        } catch (e: Throwable) {
            if (e is AbstractMethodError || e is NoSuchMethodError) {
                source.fetchEpisodeList(targetAnime).awaitSingle()
            } else {
                throw e
            }
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun fetchAnyVideos(source: AnimeSource, episode: SEpisode): List<Video> {
        val hosters = runCatching { source.getHosterList(episode) }.getOrElse { emptyList() }
        if (hosters.isNotEmpty()) {
            for (hoster in hosters.take(3)) {
                val vids = runCatching { source.getVideoList(hoster) }.getOrElse { emptyList() }
                if (vids.any { isPlayableVideo(it) }) return vids
            }
        }
        return try {
            source.getVideoList(episode)
        } catch (e: Throwable) {
            if (e is AbstractMethodError || e is NoSuchMethodError) {
                source.fetchVideoList(episode).awaitSingle()
            } else {
                throw e
            }
        }
    }

    private fun isPlayableVideo(video: Video): Boolean {
        val u1 = video.videoUrl
        val u2 = runCatching { video.url }.getOrNull().orEmpty()
        return (u1.isNotBlank() && u1 != "null") || (u2.isNotBlank() && u2 != "null")
    }

    private suspend fun probeManga(ext: MangaExtension.Installed): ExtensionHealthResult {
        val started = System.currentTimeMillis()
        val source = pickBestMangaSource(ext)
            ?: return ExtensionHealthResult(ExtensionHealthStatus.BROKEN, "No source")

        val isRaw = source.lang.equals("ja", ignoreCase = true) || isJapaneseRawExtensionName(ext.name)
        var lastError: Throwable? = null

        val page = fetchMangaCatalogPage(source, isRaw) { err -> lastError = err }
        val candidates = page?.mangas.orEmpty().take(3)
        if (candidates.isEmpty()) {
            return lastError?.let { classifyError(it, elapsed(started)) }
                ?: ExtensionHealthResult(ExtensionHealthStatus.BROKEN, "No search results", elapsed(started))
        }

        for (manga in candidates) {
            val chapters = try {
                fetchMangaChapters(source, manga)
            } catch (e: Throwable) {
                lastError = e
                emptyList()
            }
            if (chapters.isEmpty()) continue

            for (ch in chapters.take(2)) {
                val pages = try {
                    fetchMangaPages(source, ch)
                } catch (e: Throwable) {
                    lastError = e
                    emptyList()
                }
                if (pages.isNotEmpty()) {
                    val ms = elapsed(started)
                    return ExtensionHealthResult(
                        ExtensionHealthStatus.WORKING,
                        "${pages.size} page(s) • ${ms}ms",
                        ms,
                    )
                }
            }
        }

        return lastError?.let { classifyError(it, elapsed(started)) }
            ?: ExtensionHealthResult(ExtensionHealthStatus.BROKEN, "No readable chapters", elapsed(started))
    }

    @Suppress("DEPRECATION")
    private suspend fun fetchMangaCatalogPage(
        source: CatalogueSource,
        isRaw: Boolean,
        onError: (Throwable) -> Unit,
    ): MangasPage? {
        try {
            val pop = try {
                source.getPopularManga(1)
            } catch (e: Throwable) {
                if (e is AbstractMethodError || e is NoSuchMethodError) {
                    source.fetchPopularManga(1).awaitSingle()
                } else {
                    throw e
                }
            }
            if (pop.mangas.isNotEmpty()) return pop
        } catch (e: Throwable) {
            onError(e)
            if (isCloudflareError(e)) throw e
        }

        if (source.supportsLatest) {
            try {
                val latest = try {
                    source.getLatestUpdates(1)
                } catch (e: Throwable) {
                    if (e is AbstractMethodError || e is NoSuchMethodError) {
                        source.fetchLatestUpdates(1).awaitSingle()
                    } else {
                        throw e
                    }
                }
                if (latest.mangas.isNotEmpty()) return latest
            } catch (e: Throwable) {
                onError(e)
                if (isCloudflareError(e)) throw e
            }
        }

        val queries = if (isRaw) listOf("ベルセルク", "ワンピース", "berserk") else listOf("one piece", "berserk")
        for (q in queries) {
            try {
                val search = try {
                    source.getSearchManga(1, q, source.getFilterList())
                } catch (e: Throwable) {
                    if (e is AbstractMethodError || e is NoSuchMethodError) {
                        source.fetchSearchManga(1, q, source.getFilterList()).awaitSingle()
                    } else {
                        throw e
                    }
                }
                if (search.mangas.isNotEmpty()) return search
            } catch (e: Throwable) {
                onError(e)
                if (isCloudflareError(e)) throw e
            }
        }
        return null
    }

    @Suppress("DEPRECATION")
    private suspend fun fetchMangaChapters(source: MangaSource, manga: SManga): List<SChapter> {
        // Mihon / Keiyoushi 1.6+ extensions implement getMangaUpdate() instead of getChapterList().
        val update = runCatching {
            source.getMangaUpdate(manga, emptyList(), fetchDetails = true, fetchChapters = true)
        }.getOrNull()
        if (update != null && update.chapters.isNotEmpty()) {
            return update.chapters
        }
        return try {
            source.getChapterList(manga)
        } catch (e: Throwable) {
            if (e is AbstractMethodError || e is NoSuchMethodError) {
                source.fetchChapterList(manga).awaitSingle()
            } else {
                throw e
            }
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun fetchMangaPages(source: MangaSource, chapter: SChapter): List<Page> {
        return try {
            source.getPageList(chapter)
        } catch (e: Throwable) {
            if (e is AbstractMethodError || e is NoSuchMethodError) {
                source.fetchPageList(chapter).awaitSingle()
            } else {
                throw e
            }
        }
    }

    private fun isCloudflareError(e: Throwable): Boolean {
        if (e is CloudflareBypassException) return true
        val lower = (e.message ?: "").lowercase(Locale.ROOT)
        return lower.contains("cloudflare") || lower.contains("ddos-guard") ||
            lower.contains("403") || lower.contains("503") || lower.contains("challenge")
    }

    private fun classifyError(e: Throwable, latencyMs: Long): ExtensionHealthResult {
        val msg = (e.message ?: e::class.java.simpleName).trim()
        val lower = msg.lowercase(Locale.ROOT)
        Logger.log("ExtensionHealthTester: probe failed ($msg)")
        return when {
            isCloudflareError(e) ->
                ExtensionHealthResult(ExtensionHealthStatus.CLOUDFLARE, "Cloudflare blocked", latencyMs)
            lower.contains("timeout") || lower.contains("timed out") ->
                ExtensionHealthResult(ExtensionHealthStatus.BROKEN, "Timed out", latencyMs)
            else ->
                ExtensionHealthResult(ExtensionHealthStatus.BROKEN, msg.take(36).ifBlank { "Scrape error" }, latencyMs)
        }
    }

    private fun elapsed(started: Long): Long = (System.currentTimeMillis() - started).coerceAtLeast(1L)

    private fun setStatus(pkgName: String, result: ExtensionHealthResult) {
        _results.update { it + (pkgName to result) }
    }
}
