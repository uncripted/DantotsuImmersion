package ani.dantotsu.immersion

import ani.dantotsu.util.Logger
import eu.kanade.tachiyomi.animesource.AnimeCatalogueSource
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.extension.anime.model.AnimeExtension
import eu.kanade.tachiyomi.extension.manga.model.MangaExtension
import eu.kanade.tachiyomi.source.CatalogueSource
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
 * End-to-end probes installed Anime and Manga extensions (catalog -> episodes/chapters -> playable streams/pages)
 * and surfaces live Working / Cloudflare / Broken status badges in the Installed Extensions list.
 */
object ExtensionHealthTester {
    private const val CACHE_TTL_MS = 30L * 60L * 1000L
    private const val PROBE_TIMEOUT_MS = 18_000L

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

    private suspend fun probeAnime(ext: AnimeExtension.Installed): ExtensionHealthResult {
        val started = System.currentTimeMillis()
        val source = ext.sources.filterIsInstance<AnimeCatalogueSource>().firstOrNull()
            ?: return ExtensionHealthResult(ExtensionHealthStatus.BROKEN, "No source")

        val page = runCatching { source.getPopularAnime(1) }.getOrNull()
            ?.takeIf { it.animes.isNotEmpty() }
            ?: source.getSearchAnime(1, "naruto", source.getFilterList())

        val firstAnime = page.animes.firstOrNull()
            ?: return ExtensionHealthResult(ExtensionHealthStatus.BROKEN, "No search results", elapsed(started))

        val episodes = source.getEpisodeList(firstAnime)
        val firstEpisode = episodes.firstOrNull()
            ?: return ExtensionHealthResult(ExtensionHealthStatus.BROKEN, "No episodes", elapsed(started))

        val videos = fetchAnyVideos(source, firstEpisode)
        val playable = videos.any { it.videoUrl.isNotBlank() && it.videoUrl != "null" }
        val ms = elapsed(started)
        return if (playable) {
            ExtensionHealthResult(ExtensionHealthStatus.WORKING, "${videos.size} stream(s) • ${ms}ms", ms)
        } else {
            ExtensionHealthResult(ExtensionHealthStatus.BROKEN, "No playable streams", ms)
        }
    }

    private suspend fun fetchAnyVideos(
        source: AnimeSource,
        episode: eu.kanade.tachiyomi.animesource.model.SEpisode,
    ): List<eu.kanade.tachiyomi.animesource.model.Video> {
        val hosters = runCatching { source.getHosterList(episode) }.getOrElse { emptyList() }
        if (hosters.isNotEmpty()) {
            for (hoster in hosters.take(3)) {
                val vids = runCatching { source.getVideoList(hoster) }.getOrElse { emptyList() }
                if (vids.any { it.videoUrl.isNotBlank() && it.videoUrl != "null" }) return vids
            }
            return emptyList()
        }
        return source.getVideoList(episode)
    }

    private suspend fun probeManga(ext: MangaExtension.Installed): ExtensionHealthResult {
        val started = System.currentTimeMillis()
        val source = ext.sources.filterIsInstance<CatalogueSource>().firstOrNull()
            ?: return ExtensionHealthResult(ExtensionHealthStatus.BROKEN, "No source")

        val page = runCatching { source.getPopularManga(1) }.getOrNull()
            ?.takeIf { it.mangas.isNotEmpty() }
            ?: source.getSearchManga(1, "naruto", source.getFilterList())

        val firstManga = page.mangas.firstOrNull()
            ?: return ExtensionHealthResult(ExtensionHealthStatus.BROKEN, "No search results", elapsed(started))

        val chapters = source.getChapterList(firstManga)
        val firstChapter = chapters.firstOrNull()
            ?: return ExtensionHealthResult(ExtensionHealthStatus.BROKEN, "No chapters", elapsed(started))

        val pages = source.getPageList(firstChapter)
        val ms = elapsed(started)
        return if (pages.isNotEmpty()) {
            ExtensionHealthResult(ExtensionHealthStatus.WORKING, "${pages.size} page(s) • ${ms}ms", ms)
        } else {
            ExtensionHealthResult(ExtensionHealthStatus.BROKEN, "No pages", ms)
        }
    }

    private fun classifyError(e: Throwable, latencyMs: Long): ExtensionHealthResult {
        val msg = (e.message ?: e::class.java.simpleName).trim()
        val lower = msg.lowercase(Locale.ROOT)
        Logger.log("ExtensionHealthTester: probe failed ($msg)")
        return when {
            lower.contains("cloudflare") || lower.contains("403") || lower.contains("503") || lower.contains("challenge") ->
                ExtensionHealthResult(ExtensionHealthStatus.CLOUDFLARE, "Cloudflare blocked", latencyMs)
            lower.contains("timeout") || lower.contains("timed out") ->
                ExtensionHealthResult(ExtensionHealthStatus.BROKEN, "Timed out", latencyMs)
            else ->
                ExtensionHealthResult(ExtensionHealthStatus.BROKEN, msg.take(32).ifBlank { "Scrape error" }, latencyMs)
        }
    }

    private fun elapsed(started: Long): Long = (System.currentTimeMillis() - started).coerceAtLeast(1L)

    private fun setStatus(pkgName: String, result: ExtensionHealthResult) {
        _results.update { it + (pkgName to result) }
    }
}
