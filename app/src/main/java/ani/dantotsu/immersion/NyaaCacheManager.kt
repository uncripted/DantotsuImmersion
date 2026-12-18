package ani.dantotsu.immersion

import android.content.Context
import android.os.ParcelFileDescriptor
import ani.dantotsu.addons.torrent.TorrentServerService
import ani.dantotsu.settings.saving.PrefManager
import ani.dantotsu.settings.saving.PrefName
import ani.dantotsu.torrent.TorrentServerManager
import ani.dantotsu.util.Logger
import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.libarchive.ArchiveEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

enum class NyaaDownloadState {
    QUEUED,
    DOWNLOADING,
    STREAMING,
    EXTRACTING,
    CACHED,
    FAILED,
    CANCELLED,
}

enum class NyaaItemKind {
    MANGA_ARCHIVE,
    MANGA_IMAGE_FOLDER,
    ANIME_VIDEO,
}

data class NyaaCachedSubChapter(
    val name: String,
    val dirPath: String,
    val pageCount: Int,
)

data class NyaaCacheEntry(
    val id: String,
    val infoHash: String,
    val torrentUrl: String,
    val magnetUrl: String,
    val torrentTitle: String,
    val mediaId: Int,
    val mediaTitle: String,
    val mediaNativeTitle: String?,
    val mediaCover: String,
    val itemTitle: String,
    val selectionKey: String,
    val isAnime: Boolean,
    val kind: NyaaItemKind,
    val fileIndices: List<Int>,
    val state: NyaaDownloadState,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val speedBytesPerSec: Long,
    val peers: Int,
    val seeds: Int,
    val localPath: String,
    val subChapters: List<NyaaCachedSubChapter>,
    val sizeBytes: Long,
    val createdAtMs: Long,
    val lastAccessedAtMs: Long,
    val pinned: Boolean,
    val errorMessage: String? = null,
    val readyPages: Int = 0,
    val expectedPages: Int = 0,
) {
    val isActive: Boolean
        get() = state == NyaaDownloadState.QUEUED ||
            state == NyaaDownloadState.DOWNLOADING ||
            state == NyaaDownloadState.STREAMING ||
            state == NyaaDownloadState.EXTRACTING

    val isReadableNow: Boolean
        get() = state == NyaaDownloadState.CACHED ||
            (state == NyaaDownloadState.STREAMING && readyPages > 0)

    val progressFraction: Float
        get() = when {
            state == NyaaDownloadState.CACHED -> 1f
            expectedPages > 0 && state == NyaaDownloadState.STREAMING ->
                (readyPages.toFloat() / expectedPages.toFloat()).coerceIn(0f, 1f)
            totalBytes > 0L -> (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
            else -> 0f
        }

    val progressPercent: Int
        get() = (progressFraction * 100f).toInt().coerceIn(0, 100)

    val totalPages: Int
        get() = subChapters.sumOf { it.pageCount }.takeIf { it > 0 } ?: expectedPages
}

/**
 * Persistent selective Nyaa chapter/episode download & cache manager.
 *
 * - Downloads ONLY the selected file(s) from a torrent via [TorrentServerManager] (all other
 *   files remain at `Priority.IGNORE`), reporting live byte/speed/peer progress to [entriesFlow].
 * - Extracts `.cbz`/`.zip` manga volumes (detecting nested chapter subfolders and nested zips,
 *   handling both UTF-8 and Japanese MS932/Shift-JIS filenames) into `filesDir/nyaa_cache/<id>/`
 *   so accidentally leaving the reader never triggers a re-download.
 * - Immediately cleans raw libtorrent piece files once extracted if no sibling job needs that
 *   torrent hash (zero double storage).
 * - Automatically evicts unpinned cached entries by age (TTL) + least-recently-accessed size cap
 *   (LRU) and sweeps orphaned folders so user storage never ghost-bloats.
 */
class NyaaCacheManager private constructor(private val appContext: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cacheRoot = File(appContext.filesDir, "nyaa_cache").apply { mkdirs() }
    private val manifestFile = File(cacheRoot, "manifest.json")
    private val lock = Any()

    private val entriesMap = LinkedHashMap<String, NyaaCacheEntry>()
    private val activeJobs = ConcurrentHashMap<String, Job>()
    // infoHash -> (entryId -> selected fileIndices)
    private val activeIndicesByHash = ConcurrentHashMap<String, MutableMap<String, Set<Int>>>()
    // infoHash -> (entryId -> selected piece indices for remote ZIP slices)
    private val activePiecesByHash = ConcurrentHashMap<String, MutableMap<String, Set<Int>>>()
    // entryId -> original ZipSlice params so Retry works cleanly for ZIP slices too
    private val zipSliceRetryMeta = ConcurrentHashMap<String, ZipSliceRequest>()
    // entryId -> live sequential page-by-page stream controller for MangaReaderActivity
    private val activePageStreams = ConcurrentHashMap<String, ActivePageStream>()

    private data class ZipSliceRequest(
        val parentFileIndex: Int,
        val entries: List<RemoteZipEntry>,
    )

    private class ActivePageStream(
        val entryId: String,
        val pageCount: Int,
        val cacheDir: File,
        val pageExts: Array<String>,
        val waiters: Array<CompletableDeferred<File?>>,
        val onSeekPage: (Int) -> Unit,
    ) {
        fun expectedFile(pageIndex: Int): File =
            File(cacheDir, String.format(Locale.US, "%05d.%s", pageIndex, pageExts[pageIndex]))

        fun completePage(pageIndex: Int, file: File) {
            if (pageIndex in waiters.indices) {
                waiters[pageIndex].complete(file)
            }
        }

        fun failRemaining() {
            for (w in waiters) {
                if (!w.isCompleted) w.complete(null)
            }
        }
    }

    /**
     * Resolves a `"nyaa-stream-page://<entryId>/<pageIndex>"` URL into a local image [File].
     * - Returns immediately (`<0.1ms`) if that page is already extracted on disk.
     * - If still downloading sequentially, immediately boosts that page (and the next 3 pages)
     *   to front-of-queue BitTorrent deadlines and suspends cleanly until the page is written.
     */
    suspend fun awaitStreamedPage(streamUrl: String, timeoutMs: Long = 45_000L): File? {
        if (!streamUrl.startsWith(NyaaMediaLauncher.STREAM_PAGE_PREFIX)) return null
        val rest = streamUrl.removePrefix(NyaaMediaLauncher.STREAM_PAGE_PREFIX)
        val sep = rest.lastIndexOf('/')
        if (sep <= 0) return null
        val entryId = rest.substring(0, sep)
        val pageIndex = rest.substring(sep + 1).toIntOrNull() ?: return null
        if (pageIndex < 0) return null

        // 1. Live sequential stream path
        val stream = activePageStreams[entryId]
        if (stream != null && pageIndex in 0 until stream.pageCount) {
            val f = stream.expectedFile(pageIndex)
            if (f.exists() && f.length() > 0L) return f
            stream.onSeekPage(pageIndex)
            return withTimeoutOrNull(timeoutMs) { stream.waiters[pageIndex].await() }
        }

        // 2. Post-completion / persistent cache fallback (after stream transitioned to CACHED)
        val entry = getEntry(entryId)
        val dir = when {
            entry != null && entry.subChapters.isNotEmpty() -> File(entry.subChapters.first().dirPath)
            entry != null && entry.localPath.isNotBlank() -> File(entry.localPath)
            else -> File(cacheRoot, entryId)
        }
        if (dir.isDirectory) {
            val files = dir.listFiles()
                ?.filter { it.isFile && NyaaTorrentTreeBuilder.isSupportedImage(it.name) }
                ?.sortedWith(compareBy(NyaaTorrentTreeBuilder.NATURAL_COMPARATOR) { it.name })
                ?: emptyList()
            files.getOrNull(pageIndex)?.takeIf { it.exists() && it.length() > 0L }?.let { return it }
        }
        return null
    }

    private val _entriesFlow = MutableStateFlow<List<NyaaCacheEntry>>(emptyList())
    val entriesFlow: StateFlow<List<NyaaCacheEntry>> = _entriesFlow.asStateFlow()

    private val _totalCacheBytesFlow = MutableStateFlow(0L)
    val totalCacheBytesFlow: StateFlow<Long> = _totalCacheBytesFlow.asStateFlow()

    init {
        loadManifest()
    }

    fun makeEntryId(infoHash: String, selectionKey: String): String {
        val cleanHash = infoHash.trim().uppercase(Locale.US).ifBlank { "NOHASH" }
        val cleanKey = selectionKey.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return if (cleanKey.length <= 40) {
            "${cleanHash}_$cleanKey"
        } else {
            "${cleanHash}_${cleanKey.take(24)}_${sha1Short(selectionKey)}"
        }
    }

    fun getEntry(id: String): NyaaCacheEntry? = synchronized(lock) { entriesMap[id] }

    fun findCached(infoHash: String, selectionKey: String): NyaaCacheEntry? {
        val id = makeEntryId(infoHash, selectionKey)
        val entry = getEntry(id) ?: return null
        return if (entry.state == NyaaDownloadState.CACHED && isLocalPayloadValid(entry)) {
            entry
        } else null
    }

    fun findEntriesForTorrent(infoHash: String): List<NyaaCacheEntry> {
        val norm = infoHash.trim().uppercase(Locale.US)
        return synchronized(lock) {
            entriesMap.values.filter { it.infoHash.equals(norm, ignoreCase = true) }
        }
    }

    fun getMaxCacheBytes(): Long {
        val mb = PrefManager.getVal<Int>(PrefName.ImmersionNyaaCacheMaxMb).coerceIn(256, 16_384)
        return mb.toLong() * 1024L * 1024L
    }

    fun getTtlDays(): Int {
        return PrefManager.getVal<Int>(PrefName.ImmersionNyaaCacheTtlDays).coerceIn(1, 90)
    }

    /**
     * Starts downloading ONLY [fileIndices] from [torrentUrl]/[infoHash], or returns the already
     * cached entry immediately (bumping its LRU timestamp). Non-blocking: progress updates arrive
     * on [entriesFlow] and optional [onCompleted] fires when caching succeeds.
     */
    fun enqueueDownload(
        infoHash: String,
        torrentUrl: String,
        magnetUrl: String,
        torrentTitle: String,
        mediaId: Int,
        mediaTitle: String,
        mediaNativeTitle: String?,
        mediaCover: String,
        itemTitle: String,
        selectionKey: String,
        isAnime: Boolean,
        kind: NyaaItemKind,
        fileIndices: List<Int>,
        expectedBytes: Long,
        onCompleted: ((NyaaCacheEntry) -> Unit)? = null,
    ): NyaaCacheEntry {
        val normHash = infoHash.trim().uppercase(Locale.US)
        val id = makeEntryId(normHash, selectionKey)

        // Already cached and valid on disk -> instant reuse!
        val existing = getEntry(id)
        if (existing != null && existing.state == NyaaDownloadState.CACHED && isLocalPayloadValid(existing)) {
            val touched = touch(id) ?: existing
            onCompleted?.invoke(touched)
            return touched
        }

        // Already actively downloading -> attach callback listener? Just return current active entry
        if (existing != null && existing.isActive && activeJobs[id]?.isActive == true) {
            return existing
        }

        val now = System.currentTimeMillis()
        val entry = NyaaCacheEntry(
            id = id,
            infoHash = normHash,
            torrentUrl = torrentUrl,
            magnetUrl = magnetUrl,
            torrentTitle = torrentTitle,
            mediaId = mediaId,
            mediaTitle = mediaTitle,
            mediaNativeTitle = mediaNativeTitle,
            mediaCover = mediaCover,
            itemTitle = itemTitle,
            selectionKey = selectionKey,
            isAnime = isAnime,
            kind = kind,
            fileIndices = fileIndices,
            state = NyaaDownloadState.QUEUED,
            downloadedBytes = 0L,
            totalBytes = expectedBytes.coerceAtLeast(0L),
            speedBytesPerSec = 0L,
            peers = 0,
            seeds = 0,
            localPath = "",
            subChapters = emptyList(),
            sizeBytes = 0L,
            createdAtMs = existing?.createdAtMs ?: now,
            lastAccessedAtMs = now,
            pinned = existing?.pinned ?: false,
            errorMessage = null,
        )

        upsertEntry(entry, persist = true)
        if (kind == NyaaItemKind.MANGA_IMAGE_FOLDER && fileIndices.isNotEmpty()) {
            launchSequentialImageFolderJob(entry, onCompleted)
        } else {
            launchDownloadJob(entry, onCompleted)
        }
        return entry
    }

    /**
     * Sequentially streams a loose-image folder torrent (e.g. `Ch 001/001.jpg..024.jpg`):
     * opens `MangaReaderActivity` as soon as Page 1 completes while streaming the remaining
     * pages sequentially in the background and caching them permanently.
     */
    private fun launchSequentialImageFolderJob(
        initial: NyaaCacheEntry,
        onCompleted: ((NyaaCacheEntry) -> Unit)?,
    ) {
        val job = scope.launch {
            val id = initial.id
            val hash = initial.infoHash
            val pageCount = initial.fileIndices.size
            val targetDir = File(cacheRoot, id).apply { mkdirs() }
            val pageExts = Array(pageCount) { "jpg" }
            val waiters = Array(pageCount) { CompletableDeferred<File?>() }
            val copiedMask = BooleanArray(pageCount)
            var readyCount = 0

            val stream = ActivePageStream(
                entryId = id,
                pageCount = pageCount,
                cacheDir = targetDir,
                pageExts = pageExts,
                waiters = waiters,
                onSeekPage = {},
            )
            activePageStreams[id] = stream

            try {
                TorrentServerService.start()
                val torrentManager = Injekt.get<TorrentServerManager>()
                val mergedIndices = registerActiveIndices(hash, id, initial.fileIndices.toSet())
                upsertEntry(
                    initial.copy(
                        state = NyaaDownloadState.DOWNLOADING,
                        localPath = targetDir.absolutePath,
                        readyPages = 0,
                        expectedPages = pageCount,
                        errorMessage = null,
                    ),
                    persist = false,
                )
                val handle = torrentManager.ensureSelectiveDownload(
                    url = initial.torrentUrl,
                    infoHash = hash,
                    fileIndices = mergedIndices,
                    title = initial.torrentTitle,
                    fallbackMagnet = initial.magnetUrl,
                ) ?: throw IllegalStateException("Could not initialize torrent download")

                val queryHash = handle.infoHash().toHex().uppercase(Locale.US).ifBlank { hash }
                val storage = handle.torrentFile()?.files()
                if (storage != null) {
                    initial.fileIndices.forEachIndexed { idx, fileIdx ->
                        if (fileIdx in 0 until storage.numFiles()) {
                            val ext = NyaaTorrentTreeBuilder.extensionOf(storage.filePath(fileIdx)).ifBlank { "jpg" }
                            pageExts[idx] = ext
                        }
                    }
                }

                var lastProgressBytes = -1L
                var stallStartMs = System.currentTimeMillis()
                var lastEmitMs = 0L

                while (isActive && readyCount < pageCount) {
                    val stats = torrentManager.getFilesTransferProgress(queryHash, initial.fileIndices)
                    if (stats != null) {
                        val fileProgArr = runCatching { handle.fileProgress() }.getOrNull()
                        val ti = handle.torrentFile()
                        var newlyReady = 0
                        if (fileProgArr != null && ti != null) {
                            val st = ti.files()
                            for (i in 0 until pageCount) {
                                if (copiedMask[i]) continue
                                val fIdx = initial.fileIndices[i]
                                if (fIdx !in 0 until st.numFiles()) continue
                                val fSize = st.fileSize(fIdx)
                                val fDone = fileProgArr.getOrNull(fIdx) ?: 0L
                                val srcFile = stats.localFiles.getOrNull(i)
                                if (fSize > 0L && fDone >= fSize && srcFile != null && srcFile.exists()) {
                                    val dest = stream.expectedFile(i)
                                    val tmp = File(targetDir, "${dest.name}.tmp")
                                    srcFile.copyTo(tmp, overwrite = true)
                                    if (!tmp.renameTo(dest)) {
                                        dest.delete()
                                        tmp.renameTo(dest)
                                    }
                                    copiedMask[i] = true
                                    stream.completePage(i, dest)
                                    readyCount++
                                    newlyReady++
                                }
                            }
                        }

                        val now = System.currentTimeMillis()
                        if (stats.downloadedBytes > lastProgressBytes || newlyReady > 0) {
                            lastProgressBytes = stats.downloadedBytes
                            stallStartMs = now
                        }
                        if (newlyReady > 0 || (now - lastEmitMs >= 350L)) {
                            lastEmitMs = now
                            upsertEntry(
                                (getEntry(id) ?: initial).copy(
                                    state = if (copiedMask[0]) NyaaDownloadState.STREAMING else NyaaDownloadState.DOWNLOADING,
                                    downloadedBytes = stats.downloadedBytes,
                                    totalBytes = if (stats.totalBytes > 0L) stats.totalBytes else initial.totalBytes,
                                    speedBytesPerSec = stats.downloadRateBytesPerSec,
                                    peers = stats.numPeers,
                                    seeds = stats.numSeeds,
                                    localPath = targetDir.absolutePath,
                                    readyPages = readyCount,
                                    expectedPages = pageCount,
                                ),
                                persist = false,
                            )
                        }
                        if (stats.isFinished && readyCount >= pageCount) break
                        if (stats.downloadedBytes == 0L && stats.numPeers == 0 && (now - stallStartMs) > 90_000L) {
                            throw IllegalStateException("No active seeders/peers found (timed out)")
                        }
                    } else if ((System.currentTimeMillis() - stallStartMs) > 45_000L) {
                        throw IllegalStateException("Torrent session stopped unexpectedly")
                    }
                    delay(250L)
                }

                if (!isActive) throw CancellationException()

                val subs = collectExtractedSubChapters(targetDir, initial.itemTitle)
                if (subs.isEmpty()) throw IllegalStateException("No readable manga images extracted")
                val diskSize = computeDirSize(targetDir)
                val cachedEntry = (getEntry(id) ?: initial).copy(
                    state = NyaaDownloadState.CACHED,
                    downloadedBytes = diskSize,
                    totalBytes = diskSize,
                    speedBytesPerSec = 0L,
                    peers = 0,
                    seeds = 0,
                    localPath = targetDir.absolutePath,
                    subChapters = subs,
                    sizeBytes = diskSize,
                    lastAccessedAtMs = System.currentTimeMillis(),
                    errorMessage = null,
                    readyPages = readyCount,
                    expectedPages = pageCount,
                )
                releaseActiveIndices(hash, id, realHash = queryHash)
                upsertEntry(cachedEntry, persist = true)
                enforceStoragePolicy()
                onCompleted?.invoke(cachedEntry)
            } catch (_: CancellationException) {
                releaseActiveIndices(hash, id)
            } catch (e: Exception) {
                Logger.log("NyaaCacheManager image folder stream error ($id): ${e.message}")
                releaseActiveIndices(hash, id)
                upsertEntry(
                    (getEntry(id) ?: initial).copy(
                        state = NyaaDownloadState.FAILED,
                        speedBytesPerSec = 0L,
                        peers = 0,
                        seeds = 0,
                        errorMessage = e.message ?: "Streaming failed",
                    ),
                    persist = true,
                )
            } finally {
                stream.failRemaining()
                activePageStreams.remove(id)
                activeJobs.remove(id)
            }
        }
        activeJobs[initial.id] = job
    }

    fun retry(id: String, onCompleted: ((NyaaCacheEntry) -> Unit)? = null) {
        val existing = getEntry(id) ?: return
        if (existing.isActive && activeJobs[id]?.isActive == true) return
        val sliceReq = zipSliceRetryMeta[id]
        if (sliceReq != null) {
            enqueueZipSliceDownload(
                infoHash = existing.infoHash,
                torrentUrl = existing.torrentUrl,
                magnetUrl = existing.magnetUrl,
                torrentTitle = existing.torrentTitle,
                mediaId = existing.mediaId,
                mediaTitle = existing.mediaTitle,
                mediaNativeTitle = existing.mediaNativeTitle,
                mediaCover = existing.mediaCover,
                itemTitle = existing.itemTitle,
                selectionKey = existing.selectionKey,
                parentFileIndex = sliceReq.parentFileIndex,
                remoteEntries = sliceReq.entries,
                expectedBytes = existing.totalBytes,
                onCompleted = onCompleted,
            )
            return
        }
        enqueueDownload(
            infoHash = existing.infoHash,
            torrentUrl = existing.torrentUrl,
            magnetUrl = existing.magnetUrl,
            torrentTitle = existing.torrentTitle,
            mediaId = existing.mediaId,
            mediaTitle = existing.mediaTitle,
            mediaNativeTitle = existing.mediaNativeTitle,
            mediaCover = existing.mediaCover,
            itemTitle = existing.itemTitle,
            selectionKey = existing.selectionKey,
            isAnime = existing.isAnime,
            kind = existing.kind,
            fileIndices = existing.fileIndices,
            expectedBytes = existing.totalBytes,
            onCompleted = onCompleted,
        )
    }

    /**
     * Piece-selectively downloads ONLY the byte range of [remoteEntries] inside a giant `.zip`
     * at [parentFileIndex], keeping all other gigabytes at `Priority.IGNORE`. Extracts only
     * the chosen volume/chapter into persistent `nyaa_cache/` and deletes sparse torrent data.
     */
    fun enqueueZipSliceDownload(
        infoHash: String,
        torrentUrl: String,
        magnetUrl: String,
        torrentTitle: String,
        mediaId: Int,
        mediaTitle: String,
        mediaNativeTitle: String?,
        mediaCover: String,
        itemTitle: String,
        selectionKey: String,
        parentFileIndex: Int,
        remoteEntries: List<RemoteZipEntry>,
        expectedBytes: Long,
        onCompleted: ((NyaaCacheEntry) -> Unit)? = null,
    ): NyaaCacheEntry {
        val normHash = infoHash.trim().uppercase(Locale.US)
        val id = makeEntryId(normHash, selectionKey)

        val existing = getEntry(id)
        if (existing != null && existing.state == NyaaDownloadState.CACHED && isLocalPayloadValid(existing)) {
            val touched = touch(id) ?: existing
            onCompleted?.invoke(touched)
            return touched
        }
        if (existing != null && existing.isActive && activeJobs[id]?.isActive == true) {
            return existing
        }

        zipSliceRetryMeta[id] = ZipSliceRequest(parentFileIndex, remoteEntries)
        val now = System.currentTimeMillis()
        val entry = NyaaCacheEntry(
            id = id,
            infoHash = normHash,
            torrentUrl = torrentUrl,
            magnetUrl = magnetUrl,
            torrentTitle = torrentTitle,
            mediaId = mediaId,
            mediaTitle = mediaTitle,
            mediaNativeTitle = mediaNativeTitle,
            mediaCover = mediaCover,
            itemTitle = itemTitle,
            selectionKey = selectionKey,
            isAnime = false,
            kind = NyaaItemKind.MANGA_ARCHIVE,
            fileIndices = listOf(parentFileIndex),
            state = NyaaDownloadState.QUEUED,
            downloadedBytes = 0L,
            totalBytes = expectedBytes.coerceAtLeast(0L),
            speedBytesPerSec = 0L,
            peers = 0,
            seeds = 0,
            localPath = "",
            subChapters = emptyList(),
            sizeBytes = 0L,
            createdAtMs = existing?.createdAtMs ?: now,
            lastAccessedAtMs = now,
            pinned = existing?.pinned ?: false,
            errorMessage = null,
        )
        upsertEntry(entry, persist = true)
        val imageOnlyEntries = remoteEntries
            .filter { !it.isDirectory && NyaaTorrentTreeBuilder.isSupportedImage(it.name.substringAfterLast('/')) }
            .sortedWith(compareBy(NyaaTorrentTreeBuilder.NATURAL_COMPARATOR) { it.name })
        if (imageOnlyEntries.isNotEmpty() && imageOnlyEntries.size == remoteEntries.count { !it.isDirectory }) {
            launchSequentialZipImageStreamJob(entry, parentFileIndex, imageOnlyEntries, onCompleted)
        } else {
            launchZipSliceJob(entry, parentFileIndex, remoteEntries, onCompleted)
        }
        return entry
    }

    /**
     * Sequentially downloads & extracts a manga chapter/volume's pages inside a giant remote ZIP
     * in exact reading order (Page 1, 2, 3, ...). The millisecond Page 1 finishes extracting
     * (~1–2s), transitions to [NyaaDownloadState.STREAMING] so `MangaReaderActivity` opens
     * immediately while the remaining pages stream and persist into `nyaa_cache/` in the background!
     */
    private fun launchSequentialZipImageStreamJob(
        initial: NyaaCacheEntry,
        parentFileIndex: Int,
        sortedImageEntries: List<RemoteZipEntry>,
        onCompleted: ((NyaaCacheEntry) -> Unit)?,
    ) {
        val job = scope.launch {
            val id = initial.id
            val hash = initial.infoHash
            var realHash = hash
            val pageCount = sortedImageEntries.size
            val targetDir = File(cacheRoot, id).apply { mkdirs() }
            val pageExts = Array(pageCount) { idx ->
                NyaaTorrentTreeBuilder.extensionOf(sortedImageEntries[idx].name).ifBlank { "jpg" }
            }
            val waiters = Array(pageCount) { CompletableDeferred<File?>() }
            val extractedMask = BooleanArray(pageCount)

            // Resume-friendly: reuse any pages already extracted from an interrupted earlier run!
            var readyCount = 0
            for (i in 0 until pageCount) {
                val existingFile = File(targetDir, String.format(Locale.US, "%05d.%s", i, pageExts[i]))
                if (existingFile.exists() && existingFile.length() > 0L) {
                    extractedMask[i] = true
                    waiters[i].complete(existingFile)
                    readyCount++
                }
            }

            var pagePiecesList: List<Set<Int>> = emptyList()
            val torrentManager = Injekt.get<TorrentServerManager>()

            val stream = ActivePageStream(
                entryId = id,
                pageCount = pageCount,
                cacheDir = targetDir,
                pageExts = pageExts,
                waiters = waiters,
                onSeekPage = { seekIdx ->
                    if (pagePiecesList.isNotEmpty() && seekIdx in pagePiecesList.indices) {
                        val urgent = ArrayList<Int>(8)
                        for (p in seekIdx until minOf(pageCount, seekIdx + 4)) {
                            if (!extractedMask[p]) urgent.addAll(pagePiecesList[p])
                        }
                        if (urgent.isNotEmpty()) {
                            torrentManager.boostPiecesImmediate(realHash, urgent)
                        }
                    }
                },
            )
            activePageStreams[id] = stream

            try {
                TorrentServerService.start()
                upsertEntry(
                    initial.copy(
                        state = if (readyCount > 0) NyaaDownloadState.STREAMING else NyaaDownloadState.DOWNLOADING,
                        readyPages = readyCount,
                        expectedPages = pageCount,
                        localPath = targetDir.absolutePath,
                        errorMessage = null,
                    ),
                    persist = false,
                )

                val geom = torrentManager.getFileGeometry(
                    url = initial.torrentUrl,
                    infoHash = hash,
                    fileIndex = parentFileIndex,
                    title = initial.torrentTitle,
                    fallbackMagnet = initial.magnetUrl,
                ) ?: throw IllegalStateException("Could not initialize torrent file geometry")

                realHash = geom.infoHash
                pagePiecesList = sortedImageEntries.map { entry ->
                    TorrentZipInspector.computePiecesForEntries(geom, listOf(entry))
                }

                // Order pieces strictly by first page that needs them so Page 1..N arrive sequentially!
                val orderedPieces = ArrayList<Int>()
                val seenPieces = HashSet<Int>()
                for (i in 0 until pageCount) {
                    if (extractedMask[i]) continue
                    for (p in pagePiecesList[i].sorted()) {
                        if (seenPieces.add(p)) orderedPieces.add(p)
                    }
                }
                val allNeededSet = orderedPieces.toSet()

                if (allNeededSet.isNotEmpty()) {
                    val mergedPieces = registerActivePieces(hash, id, allNeededSet)
                    // Keep our page-order first in the merged piece sequence
                    val mergedOrdered = orderedPieces + mergedPieces.filter { it !in seenPieces }.sorted()
                    torrentManager.prioritizeSequentialPieces(realHash, parentFileIndex, mergedOrdered, initial.magnetUrl)
                }

                var lastDonePieces = -1
                var stallStartMs = System.currentTimeMillis()
                var lastEmitMs = 0L

                while (isActive && readyCount < pageCount) {
                    val prog = if (allNeededSet.isNotEmpty()) {
                        torrentManager.getPiecesProgress(realHash, allNeededSet)
                    } else null
                    val completedPieces = if (allNeededSet.isNotEmpty()) {
                        torrentManager.getCompletedPieces(realHash, allNeededSet)
                    } else emptySet()

                    // Find any pages whose pieces are now 100% downloaded
                    val newlyReadyIndices = mutableListOf<Int>()
                    for (i in 0 until pageCount) {
                        if (!extractedMask[i] && pagePiecesList[i].all { it in completedPieces }) {
                            newlyReadyIndices.add(i)
                        }
                    }

                    if (newlyReadyIndices.isNotEmpty()) {
                        torrentManager.flushTorrentCache(realHash)
                        // Brief settle only if sparse file doesn't yet exist
                        if (!geom.localFile.exists()) delay(120L)
                        for (idx in newlyReadyIndices) {
                            val outFile = stream.expectedFile(idx)
                            if (TorrentZipInspector.extractSingleEntryToFile(geom.localFile, sortedImageEntries[idx], outFile)) {
                                extractedMask[idx] = true
                                stream.completePage(idx, outFile)
                                readyCount++
                            }
                        }
                    }

                    val now = System.currentTimeMillis()
                    if (prog != null) {
                        if (prog.donePieces > lastDonePieces || newlyReadyIndices.isNotEmpty()) {
                            lastDonePieces = prog.donePieces
                            stallStartMs = now
                        }
                        if (newlyReadyIndices.isNotEmpty() || (now - lastEmitMs >= 350L)) {
                            lastEmitMs = now
                            val currentState = if (extractedMask[0]) NyaaDownloadState.STREAMING else NyaaDownloadState.DOWNLOADING
                            upsertEntry(
                                (getEntry(id) ?: initial).copy(
                                    state = currentState,
                                    downloadedBytes = prog.downloadedApproxBytes,
                                    totalBytes = prog.totalApproxBytes.coerceAtLeast(initial.totalBytes),
                                    speedBytesPerSec = prog.downloadRateBytesPerSec,
                                    peers = prog.numPeers,
                                    seeds = prog.numSeeds,
                                    localPath = targetDir.absolutePath,
                                    readyPages = readyCount,
                                    expectedPages = pageCount,
                                ),
                                persist = false,
                            )
                        }
                        if (prog.donePieces == 0 && prog.numPeers == 0 && readyCount == 0 && (now - stallStartMs) > 90_000L) {
                            throw IllegalStateException("No active seeders/peers found (timed out)")
                        }
                        // If all pieces finished downloading, do one final extraction pass after flush
                        if (prog.allHave && readyCount < pageCount) {
                            torrentManager.flushTorrentCache(realHash)
                            delay(200L)
                            for (idx in 0 until pageCount) {
                                if (!extractedMask[idx]) {
                                    val outFile = stream.expectedFile(idx)
                                    if (TorrentZipInspector.extractSingleEntryToFile(geom.localFile, sortedImageEntries[idx], outFile)) {
                                        extractedMask[idx] = true
                                        stream.completePage(idx, outFile)
                                        readyCount++
                                    }
                                }
                            }
                            break
                        }
                    } else if (allNeededSet.isEmpty()) {
                        break
                    } else if ((now - stallStartMs) > 45_000L) {
                        throw IllegalStateException("Torrent session stopped unexpectedly")
                    }
                    delay(200L)
                }

                if (!isActive) throw CancellationException()

                val subs = collectExtractedSubChapters(targetDir, initial.itemTitle)
                if (subs.isEmpty()) {
                    throw IllegalStateException("No readable manga images extracted")
                }
                val diskSize = computeDirSize(targetDir)
                val cachedEntry = (getEntry(id) ?: initial).copy(
                    state = NyaaDownloadState.CACHED,
                    downloadedBytes = diskSize,
                    totalBytes = diskSize,
                    speedBytesPerSec = 0L,
                    peers = 0,
                    seeds = 0,
                    localPath = targetDir.absolutePath,
                    subChapters = subs,
                    sizeBytes = diskSize,
                    lastAccessedAtMs = System.currentTimeMillis(),
                    errorMessage = null,
                    readyPages = readyCount,
                    expectedPages = pageCount,
                )

                releaseActivePieces(hash, id, parentFileIndex, realHash)
                upsertEntry(cachedEntry, persist = true)
                enforceStoragePolicy()
                onCompleted?.invoke(cachedEntry)
            } catch (_: CancellationException) {
                releaseActivePieces(hash, id, parentFileIndex, realHash)
            } catch (e: Exception) {
                Logger.log("NyaaCacheManager sequential stream error ($id): ${e.message}")
                releaseActivePieces(hash, id, parentFileIndex, realHash)
                upsertEntry(
                    (getEntry(id) ?: initial).copy(
                        state = NyaaDownloadState.FAILED,
                        speedBytesPerSec = 0L,
                        peers = 0,
                        seeds = 0,
                        readyPages = readyCount,
                        expectedPages = pageCount,
                        errorMessage = e.message ?: "Streaming failed",
                    ),
                    persist = true,
                )
            } finally {
                stream.failRemaining()
                activePageStreams.remove(id)
                activeJobs.remove(id)
            }
        }
        activeJobs[initial.id] = job
    }

    private fun launchZipSliceJob(
        initial: NyaaCacheEntry,
        parentFileIndex: Int,
        remoteEntries: List<RemoteZipEntry>,
        onCompleted: ((NyaaCacheEntry) -> Unit)?,
    ) {
        val job = scope.launch {
            val id = initial.id
            val hash = initial.infoHash
            var realHash = hash
            try {
                TorrentServerService.start()
                val torrentManager = Injekt.get<TorrentServerManager>()
                upsertEntry(initial.copy(state = NyaaDownloadState.DOWNLOADING, errorMessage = null), persist = false)

                val geom = torrentManager.getFileGeometry(
                    url = initial.torrentUrl,
                    infoHash = hash,
                    fileIndex = parentFileIndex,
                    title = initial.torrentTitle,
                    fallbackMagnet = initial.magnetUrl,
                ) ?: throw IllegalStateException("Could not initialize torrent file geometry")

                realHash = geom.infoHash
                val neededPieces = TorrentZipInspector.computePiecesForEntries(geom, remoteEntries)
                if (neededPieces.isEmpty()) {
                    throw IllegalStateException("No byte range found for selected ZIP chapter")
                }

                val mergedPieces = registerActivePieces(hash, id, neededPieces)
                torrentManager.prioritizeExactPieces(realHash, parentFileIndex, mergedPieces, initial.magnetUrl)

                var lastDonePieces = -1
                var stallStartMs = System.currentTimeMillis()
                var lastEmitMs = 0L

                while (isActive) {
                    val prog = torrentManager.getPiecesProgress(realHash, neededPieces)
                    if (prog != null) {
                        val now = System.currentTimeMillis()
                        if (prog.donePieces > lastDonePieces) {
                            lastDonePieces = prog.donePieces
                            stallStartMs = now
                        }
                        if (prog.allHave) {
                            torrentManager.flushTorrentCache(realHash)
                            delay(200L)
                            upsertEntry(
                                (getEntry(id) ?: initial).copy(
                                    state = NyaaDownloadState.EXTRACTING,
                                    downloadedBytes = prog.totalApproxBytes,
                                    totalBytes = prog.totalApproxBytes,
                                    speedBytesPerSec = 0L,
                                    peers = prog.numPeers,
                                    seeds = prog.numSeeds,
                                ),
                                persist = false,
                            )
                            break
                        }
                        if (now - lastEmitMs >= 350L) {
                            lastEmitMs = now
                            upsertEntry(
                                (getEntry(id) ?: initial).copy(
                                    state = NyaaDownloadState.DOWNLOADING,
                                    downloadedBytes = prog.downloadedApproxBytes,
                                    totalBytes = prog.totalApproxBytes.coerceAtLeast(initial.totalBytes),
                                    speedBytesPerSec = prog.downloadRateBytesPerSec,
                                    peers = prog.numPeers,
                                    seeds = prog.numSeeds,
                                ),
                                persist = false,
                            )
                        }
                        if (prog.donePieces == 0 && prog.numPeers == 0 && (now - stallStartMs) > 90_000L) {
                            throw IllegalStateException("No active seeders/peers found (timed out)")
                        }
                    } else if ((System.currentTimeMillis() - stallStartMs) > 45_000L) {
                        throw IllegalStateException("Torrent session stopped unexpectedly")
                    }
                    delay(350L)
                }

                if (!isActive) throw CancellationException()

                val targetDir = File(cacheRoot, id)
                targetDir.deleteRecursively()
                targetDir.mkdirs()

                val extracted = TorrentZipInspector.extractEntriesFromSparseZip(
                    sparseZipFile = geom.localFile,
                    entries = remoteEntries,
                    targetDir = targetDir,
                    tempDir = appContext.cacheDir,
                    nestedArchiveExtractor = { nestedFile, nestedDest ->
                        extractArchiveUniversal(nestedFile, nestedDest, allowNested = true)
                    },
                )
                val subs = if (extracted) collectExtractedSubChapters(targetDir, initial.itemTitle) else emptyList()
                if (subs.isEmpty()) {
                    targetDir.deleteRecursively()
                    throw IllegalStateException("No readable manga images extracted from selection")
                }
                val diskSize = computeDirSize(targetDir)
                val cachedEntry = (getEntry(id) ?: initial).copy(
                    state = NyaaDownloadState.CACHED,
                    downloadedBytes = diskSize,
                    totalBytes = diskSize,
                    speedBytesPerSec = 0L,
                    peers = 0,
                    seeds = 0,
                    localPath = targetDir.absolutePath,
                    subChapters = subs,
                    sizeBytes = diskSize,
                    lastAccessedAtMs = System.currentTimeMillis(),
                    errorMessage = null,
                )

                releaseActivePieces(hash, id, parentFileIndex, realHash)
                upsertEntry(cachedEntry, persist = true)
                enforceStoragePolicy()
                onCompleted?.invoke(cachedEntry)
            } catch (_: CancellationException) {
                releaseActivePieces(hash, id, parentFileIndex, realHash)
            } catch (e: Exception) {
                Logger.log("NyaaCacheManager zip-slice error ($id): ${e.message}")
                releaseActivePieces(hash, id, parentFileIndex, realHash)
                File(cacheRoot, id).deleteRecursively()
                upsertEntry(
                    (getEntry(id) ?: initial).copy(
                        state = NyaaDownloadState.FAILED,
                        speedBytesPerSec = 0L,
                        peers = 0,
                        seeds = 0,
                        errorMessage = e.message ?: "Download failed",
                    ),
                    persist = true,
                )
            } finally {
                activeJobs.remove(id)
            }
        }
        activeJobs[initial.id] = job
    }

    private fun registerActivePieces(infoHash: String, entryId: String, pieces: Set<Int>): Set<Int> {
        val norm = infoHash.trim().uppercase(Locale.US)
        val perEntry = activePiecesByHash.getOrPut(norm) { ConcurrentHashMap() }
        perEntry[entryId] = pieces
        return perEntry.values.flatten().toSet()
    }

    private fun releaseActivePieces(infoHash: String, entryId: String, fileIndex: Int, realHash: String? = null) {
        val norm = infoHash.trim().uppercase(Locale.US)
        val perEntry = activePiecesByHash[norm]
        perEntry?.remove(entryId)
        val remainingPieces = perEntry?.values?.flatten()?.toSet() ?: emptySet()
        if (remainingPieces.isEmpty()) {
            activePiecesByHash.remove(norm)
        }
        val targetHash = realHash?.takeIf { it.isNotBlank() } ?: norm
        runCatching {
            val tm = Injekt.get<TorrentServerManager>()
            if (remainingPieces.isNotEmpty()) {
                tm.prioritizeExactPieces(targetHash, fileIndex, remainingPieces)
            } else {
                val otherIndices = activeIndicesByHash[norm]?.values?.flatten()?.toSet() ?: emptySet()
                tm.updateSelectivePrioritiesOrRemove(targetHash, otherIndices, deleteFilesWhenRemoved = true)
            }
        }
    }

    fun cancel(id: String) {
        activeJobs.remove(id)?.cancel()
        val entry = getEntry(id) ?: return
        releaseActiveIndices(entry.infoHash, id)
        zipSliceRetryMeta[id]?.let { releaseActivePieces(entry.infoHash, id, it.parentFileIndex) }
        if (entry.state != NyaaDownloadState.CACHED) {
            upsertEntry(
                entry.copy(
                    state = NyaaDownloadState.CANCELLED,
                    speedBytesPerSec = 0L,
                    peers = 0,
                    seeds = 0,
                    errorMessage = "Cancelled",
                ),
                persist = true,
            )
        }
    }

    fun togglePin(id: String): NyaaCacheEntry? {
        val entry = getEntry(id) ?: return null
        val updated = entry.copy(pinned = !entry.pinned, lastAccessedAtMs = System.currentTimeMillis())
        upsertEntry(updated, persist = true)
        return updated
    }

    fun touch(id: String): NyaaCacheEntry? {
        val entry = getEntry(id) ?: return null
        val updated = entry.copy(lastAccessedAtMs = System.currentTimeMillis())
        upsertEntry(updated, persist = true)
        return updated
    }

    fun delete(id: String) {
        activeJobs.remove(id)?.cancel()
        val removed = synchronized(lock) { entriesMap.remove(id) }
        if (removed != null) {
            releaseActiveIndices(removed.infoHash, id)
            deleteEntryPayload(removed)
            emitAndPersist(persist = true)
        }
    }

    /** Clears all unpinned cached & failed/cancelled entries and reclaims orphaned torrent data. */
    fun clearUnpinnedCache(): Long {
        var freed = 0L
        val toDelete = mutableListOf<NyaaCacheEntry>()
        synchronized(lock) {
            val iter = entriesMap.entries.iterator()
            while (iter.hasNext()) {
                val e = iter.next().value
                if (!e.isActive && !e.pinned) {
                    toDelete.add(e)
                    iter.remove()
                }
            }
        }
        for (e in toDelete) {
            freed += deleteEntryPayload(e)
        }
        freed += sweepOrphanedDirectories()
        emitAndPersist(persist = true)
        return freed
    }

    fun enforceStoragePolicyAsync() {
        scope.launch { enforceStoragePolicy() }
    }

    /**
     * Enforces TTL age limit, LRU max cache size cap (for unpinned items), and cleans up
     * orphaned folders + legacy `cacheDir/nyaa_manga` + stale libtorrent pieces.
     */
    fun enforceStoragePolicy(): Long {
        var freed = 0L
        val now = System.currentTimeMillis()
        val ttlMs = getTtlDays().toLong() * 24L * 60L * 60L * 1000L
        val maxBytes = getMaxCacheBytes()

        val snapshot = synchronized(lock) { entriesMap.values.toList() }
        val dropIds = mutableListOf<String>()

        // 1. Validate existing CACHED entries on disk; remove ghosts whose files disappeared
        for (e in snapshot) {
            if (e.state == NyaaDownloadState.CACHED && !isLocalPayloadValid(e)) {
                dropIds.add(e.id)
            }
        }

        // 2. Age TTL eviction (unpinned entries older than ttlDays since last access)
        for (e in snapshot) {
            if (e.id in dropIds) continue
            if (e.state == NyaaDownloadState.CACHED && !e.pinned && (now - e.lastAccessedAtMs) > ttlMs) {
                dropIds.add(e.id)
                freed += deleteEntryPayload(e)
            }
        }

        // 3. Drop old FAILED / CANCELLED entries older than 24h so queue stays clean
        val staleErrMs = 24L * 60L * 60L * 1000L
        for (e in snapshot) {
            if (e.id in dropIds) continue
            if ((e.state == NyaaDownloadState.FAILED || e.state == NyaaDownloadState.CANCELLED) &&
                (now - e.lastAccessedAtMs) > staleErrMs
            ) {
                dropIds.add(e.id)
                freed += deleteEntryPayload(e)
            }
        }

        // 4. LRU size cap on remaining unpinned CACHED entries
        val remainingUnpinned = snapshot
            .filter { it.id !in dropIds && it.state == NyaaDownloadState.CACHED && !it.pinned }
            .sortedBy { it.lastAccessedAtMs }
        var unpinnedTotal = remainingUnpinned.sumOf { it.sizeBytes }
        for (e in remainingUnpinned) {
            if (unpinnedTotal <= maxBytes) break
            dropIds.add(e.id)
            val removedSize = deleteEntryPayload(e).coerceAtLeast(e.sizeBytes)
            unpinnedTotal = (unpinnedTotal - e.sizeBytes).coerceAtLeast(0L)
            freed += removedSize
        }

        if (dropIds.isNotEmpty()) {
            synchronized(lock) {
                for (id in dropIds) entriesMap.remove(id)
            }
        }

        freed += sweepOrphanedDirectories()
        emitAndPersist(persist = true)
        return freed
    }

    private fun launchDownloadJob(
        initial: NyaaCacheEntry,
        onCompleted: ((NyaaCacheEntry) -> Unit)?,
    ) {
        val job = scope.launch {
            val id = initial.id
            val hash = initial.infoHash
            try {
                TorrentServerService.start()
                val torrentManager = Injekt.get<TorrentServerManager>()

                // Register active indices so concurrent downloads on the same torrent don't clobber each other
                val mergedIndices = registerActiveIndices(hash, id, initial.fileIndices.toSet())
                upsertEntry(
                    initial.copy(state = NyaaDownloadState.DOWNLOADING, errorMessage = null),
                    persist = false,
                )

                val handle = torrentManager.ensureSelectiveDownload(
                    url = initial.torrentUrl,
                    infoHash = hash,
                    fileIndices = mergedIndices,
                    title = initial.torrentTitle,
                    fallbackMagnet = initial.magnetUrl,
                )
                if (handle == null) {
                    throw IllegalStateException("Could not initialize torrent download")
                }

                val realHash = handle.infoHash().toHex().uppercase(Locale.US)
                if (!realHash.equals(hash, ignoreCase = true) && realHash.isNotBlank()) {
                    // Keep tracking under original hash key for manifest consistency, query libtorrent with realHash
                }
                val queryHash = realHash.ifBlank { hash }

                // Poll selective file progress until complete (with generous stall guard only if 0 bytes for 90s)
                var lastProgressBytes = -1L
                var stallStartMs = System.currentTimeMillis()
                var lastEmitMs = 0L
                var finalFiles: List<File> = emptyList()

                while (isActive) {
                    val stats = torrentManager.getFilesTransferProgress(queryHash, initial.fileIndices)
                    if (stats != null) {
                        val now = System.currentTimeMillis()
                        if (stats.downloadedBytes > lastProgressBytes) {
                            lastProgressBytes = stats.downloadedBytes
                            stallStartMs = now
                        }
                        if (stats.isFinished) {
                            finalFiles = stats.localFiles
                            upsertEntry(
                                (getEntry(id) ?: initial).copy(
                                    state = NyaaDownloadState.EXTRACTING,
                                    downloadedBytes = stats.totalBytes,
                                    totalBytes = stats.totalBytes,
                                    speedBytesPerSec = 0L,
                                    peers = stats.numPeers,
                                    seeds = stats.numSeeds,
                                ),
                                persist = false,
                            )
                            break
                        }
                        if (now - lastEmitMs >= 400L) {
                            lastEmitMs = now
                            upsertEntry(
                                (getEntry(id) ?: initial).copy(
                                    state = NyaaDownloadState.DOWNLOADING,
                                    downloadedBytes = stats.downloadedBytes,
                                    totalBytes = if (stats.totalBytes > 0L) stats.totalBytes else initial.totalBytes,
                                    speedBytesPerSec = stats.downloadRateBytesPerSec,
                                    peers = stats.numPeers,
                                    seeds = stats.numSeeds,
                                ),
                                persist = false,
                            )
                        }
                        // Fail cleanly if 0 bytes downloaded after 90 seconds with 0 peers
                        if (stats.downloadedBytes == 0L && stats.numPeers == 0 && (now - stallStartMs) > 90_000L) {
                            throw IllegalStateException("No active seeders/peers found (timed out)")
                        }
                    } else if ((System.currentTimeMillis() - stallStartMs) > 45_000L) {
                        throw IllegalStateException("Torrent session stopped unexpectedly")
                    }
                    delay(400L)
                }

                if (!isActive) throw CancellationException()

                // Stage payload into persistent `nyaa_cache/<id>/`
                val targetDir = File(cacheRoot, id)
                targetDir.deleteRecursively()
                targetDir.mkdirs()

                val cachedEntry = when (initial.kind) {
                    NyaaItemKind.MANGA_ARCHIVE -> {
                        val srcArchive = finalFiles.firstOrNull { it.exists() }
                            ?: throw IllegalStateException("Downloaded archive missing on disk")
                        val subs = extractArchiveWithSubChapters(srcArchive, targetDir, initial.itemTitle)
                        if (subs.isEmpty()) {
                            targetDir.deleteRecursively()
                            throw IllegalStateException("No readable manga images found inside archive")
                        }
                        val diskSize = computeDirSize(targetDir)
                        (getEntry(id) ?: initial).copy(
                            state = NyaaDownloadState.CACHED,
                            downloadedBytes = initial.totalBytes.coerceAtLeast(diskSize),
                            totalBytes = initial.totalBytes.coerceAtLeast(diskSize),
                            speedBytesPerSec = 0L,
                            peers = 0,
                            seeds = 0,
                            localPath = targetDir.absolutePath,
                            subChapters = subs,
                            sizeBytes = diskSize,
                            lastAccessedAtMs = System.currentTimeMillis(),
                            errorMessage = null,
                        )
                    }
                    NyaaItemKind.MANGA_IMAGE_FOLDER -> {
                        val existingImgs = finalFiles.filter { it.exists() && it.isFile }
                        if (existingImgs.isEmpty()) {
                            targetDir.deleteRecursively()
                            throw IllegalStateException("Downloaded chapter images missing on disk")
                        }
                        val sortedImgs = existingImgs.sortedWith(compareBy(NyaaTorrentTreeBuilder.NATURAL_COMPARATOR) { it.name })
                        sortedImgs.forEachIndexed { idx, src ->
                            val ext = NyaaTorrentTreeBuilder.extensionOf(src.name).ifBlank { "jpg" }
                            val dest = File(targetDir, String.format(Locale.US, "%05d.%s", idx, ext))
                            src.copyTo(dest, overwrite = true)
                        }
                        val diskSize = computeDirSize(targetDir)
                        val sub = NyaaCachedSubChapter(
                            name = initial.itemTitle,
                            dirPath = targetDir.absolutePath,
                            pageCount = sortedImgs.size,
                        )
                        (getEntry(id) ?: initial).copy(
                            state = NyaaDownloadState.CACHED,
                            downloadedBytes = diskSize,
                            totalBytes = diskSize,
                            speedBytesPerSec = 0L,
                            peers = 0,
                            seeds = 0,
                            localPath = targetDir.absolutePath,
                            subChapters = listOf(sub),
                            sizeBytes = diskSize,
                            lastAccessedAtMs = System.currentTimeMillis(),
                            errorMessage = null,
                        )
                    }
                    NyaaItemKind.ANIME_VIDEO -> {
                        val srcVideo = finalFiles.firstOrNull { it.exists() && it.isFile }
                            ?: throw IllegalStateException("Downloaded video file missing on disk")
                        val ext = NyaaTorrentTreeBuilder.extensionOf(srcVideo.name).ifBlank { "mkv" }
                        val destVideo = File(targetDir, "video.$ext")
                        // Prefer instant rename when on same filesystem, fallback to copy
                        if (!srcVideo.renameTo(destVideo)) {
                            srcVideo.copyTo(destVideo, overwrite = true)
                        }
                        val diskSize = destVideo.length()
                        (getEntry(id) ?: initial).copy(
                            state = NyaaDownloadState.CACHED,
                            downloadedBytes = diskSize,
                            totalBytes = diskSize,
                            speedBytesPerSec = 0L,
                            peers = 0,
                            seeds = 0,
                            localPath = destVideo.absolutePath,
                            subChapters = emptyList(),
                            sizeBytes = diskSize,
                            lastAccessedAtMs = System.currentTimeMillis(),
                            errorMessage = null,
                        )
                    }
                }

                // Release raw libtorrent pieces immediately if no other job uses this torrent hash!
                releaseActiveIndices(hash, id, realHash = queryHash)
                upsertEntry(cachedEntry, persist = true)
                enforceStoragePolicy()
                onCompleted?.invoke(cachedEntry)
            } catch (_: CancellationException) {
                releaseActiveIndices(hash, id)
            } catch (e: Exception) {
                Logger.log("NyaaCacheManager download error ($id): ${e.message}")
                releaseActiveIndices(hash, id)
                File(cacheRoot, id).deleteRecursively()
                upsertEntry(
                    (getEntry(id) ?: initial).copy(
                        state = NyaaDownloadState.FAILED,
                        speedBytesPerSec = 0L,
                        peers = 0,
                        seeds = 0,
                        errorMessage = e.message ?: "Download failed",
                    ),
                    persist = true,
                )
            } finally {
                activeJobs.remove(id)
            }
        }
        activeJobs[initial.id] = job
    }

    private fun registerActiveIndices(infoHash: String, entryId: String, indices: Set<Int>): Set<Int> {
        val norm = infoHash.trim().uppercase(Locale.US)
        val perEntry = activeIndicesByHash.getOrPut(norm) { ConcurrentHashMap() }
        perEntry[entryId] = indices
        return perEntry.values.flatten().toSet()
    }

    private fun releaseActiveIndices(infoHash: String, entryId: String, realHash: String? = null) {
        val norm = infoHash.trim().uppercase(Locale.US)
        val perEntry = activeIndicesByHash[norm]
        perEntry?.remove(entryId)
        val remaining = perEntry?.values?.flatten()?.toSet() ?: emptySet()
        if (remaining.isEmpty()) {
            activeIndicesByHash.remove(norm)
        }
        val targetHash = realHash?.takeIf { it.isNotBlank() } ?: norm
        runCatching {
            Injekt.get<TorrentServerManager>().updateSelectivePrioritiesOrRemove(
                infoHash = targetHash,
                activeFileIndices = remaining,
                deleteFilesWhenRemoved = true,
            )
        }
    }

    /**
     * Extracts `.cbz`, `.zip`, `.rar`, `.cbr`, `.7z`, or `.cb7` archives into [targetDir],
     * supporting nested chapter subfolders, nested archives (1 level deep), and both UTF-8 and
     * Japanese Shift-JIS (MS932) entry names. Returns sorted readable [NyaaCachedSubChapter] list.
     */
    private fun extractArchiveWithSubChapters(
        archiveFile: File,
        targetDir: File,
        fallbackChapterName: String,
    ): List<NyaaCachedSubChapter> {
        targetDir.deleteRecursively()
        targetDir.mkdirs()
        extractArchiveUniversal(archiveFile, targetDir, allowNested = true)
        return collectExtractedSubChapters(targetDir, fallbackChapterName)
    }

    private fun extractArchiveUniversal(
        archiveFile: File,
        targetDir: File,
        allowNested: Boolean,
    ) {
        val ext = NyaaTorrentTreeBuilder.extensionOf(archiveFile.name)
        val preferZip = ext == "zip" || ext == "cbz"

        if (preferZip) {
            val charsets = listOf(StandardCharsets.UTF_8, Charset.forName("MS932"))
            for (cs in charsets) {
                try {
                    targetDir.deleteRecursively()
                    targetDir.mkdirs()
                    extractZipStream(archiveFile, targetDir, cs, allowNestedZip = allowNested)
                    if (targetDir.walkTopDown().any { it.isFile && NyaaTorrentTreeBuilder.isSupportedImage(it.name) }) {
                        return
                    }
                } catch (e: Exception) {
                    Logger.log("NyaaCacheManager: zip charset ${cs.name()} failed (${e.message}), trying fallback")
                }
            }
        }

        // Universal native libarchive path: RAR4, RAR5, CBR, 7z, CB7, TAR, and exotic ZIPs!
        targetDir.deleteRecursively()
        targetDir.mkdirs()
        extractWithLibArchive(archiveFile, targetDir, allowNested)
    }

    private fun extractWithLibArchive(
        archiveFile: File,
        targetDir: File,
        allowNested: Boolean,
    ) {
        val canonicalRoot = targetDir.canonicalPath + File.separator
        val ms932 = Charset.forName("MS932")
        val a = Archive.readNew()
        try {
            Archive.readSupportFilterAll(a)
            Archive.readSupportFormatAll(a)
            ParcelFileDescriptor.open(archiveFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                Archive.readOpenFd(a, pfd.fd, 32_768L)
                while (true) {
                    val entryPtr = Archive.readNextHeader(a)
                    if (entryPtr == 0L) break
                    val fileType = ArchiveEntry.filetype(entryPtr)
                    if (fileType == ArchiveEntry.AE_IFDIR) {
                        runCatching { Archive.readDataSkip(a) }
                        continue
                    }
                    val rawPath = (ArchiveEntry.pathnameUtf8(entryPtr)
                        ?: ArchiveEntry.pathname(entryPtr)?.let { bytes ->
                            val utf8 = String(bytes, StandardCharsets.UTF_8)
                            if (!utf8.contains('\uFFFD')) utf8 else String(bytes, ms932)
                        }).orEmpty().replace('\\', '/').trimStart('/')

                    val fileName = rawPath.substringAfterLast('/')
                    if (rawPath.isBlank() || rawPath.contains("__MACOSX") || fileName.startsWith("._")) {
                        runCatching { Archive.readDataSkip(a) }
                        continue
                    }

                    if (NyaaTorrentTreeBuilder.isSupportedImage(fileName)) {
                        val outFile = File(targetDir, rawPath)
                        if (outFile.canonicalPath.startsWith(canonicalRoot)) {
                            outFile.parentFile?.mkdirs()
                            ParcelFileDescriptor.open(
                                outFile,
                                ParcelFileDescriptor.MODE_CREATE or
                                    ParcelFileDescriptor.MODE_WRITE_ONLY or
                                    ParcelFileDescriptor.MODE_TRUNCATE,
                            ).use { outPfd ->
                                Archive.readDataIntoFd(a, outPfd.fd)
                            }
                        } else {
                            runCatching { Archive.readDataSkip(a) }
                        }
                    } else if (allowNested && NyaaTorrentTreeBuilder.isSupportedArchive(fileName)) {
                        val nestedExt = NyaaTorrentTreeBuilder.extensionOf(fileName).ifBlank { "zip" }
                        val subName = fileName.substringBeforeLast('.').ifBlank { "chapter" }
                        val tempNested = File.createTempFile("nyaa_nested_", ".$nestedExt", appContext.cacheDir)
                        try {
                            ParcelFileDescriptor.open(
                                tempNested,
                                ParcelFileDescriptor.MODE_CREATE or
                                    ParcelFileDescriptor.MODE_WRITE_ONLY or
                                    ParcelFileDescriptor.MODE_TRUNCATE,
                            ).use { outPfd ->
                                Archive.readDataIntoFd(a, outPfd.fd)
                            }
                            val subDir = File(targetDir, subName).apply { mkdirs() }
                            extractArchiveUniversal(tempNested, subDir, allowNested = false)
                        } finally {
                            runCatching { tempNested.delete() }
                        }
                    } else {
                        runCatching { Archive.readDataSkip(a) }
                    }
                }
            }
        } catch (e: Exception) {
            Logger.log("NyaaCacheManager: libarchive extract error (${archiveFile.name}): ${e.message}")
        } finally {
            runCatching { Archive.readClose(a) }
            runCatching { Archive.readFree(a) }
        }
    }

    private fun collectExtractedSubChapters(
        targetDir: File,
        fallbackChapterName: String,
    ): List<NyaaCachedSubChapter> {
        val imageDirs = LinkedHashMap<File, MutableList<File>>()
        targetDir.walkTopDown()
            .filter { it.isFile && NyaaTorrentTreeBuilder.isSupportedImage(it.name) }
            .forEach { img ->
                val parent = img.parentFile ?: targetDir
                imageDirs.getOrPut(parent) { mutableListOf() }.add(img)
            }

        if (imageDirs.isEmpty()) return emptyList()

        val canonicalRoot = targetDir.canonicalPath
        val sortedDirs = imageDirs.entries.sortedWith(
            compareBy(NyaaTorrentTreeBuilder.NATURAL_COMPARATOR) { (dir, _) ->
                dir.canonicalPath.removePrefix(canonicalRoot).trimStart(File.separatorChar, '/')
            }
        )

        if (sortedDirs.size == 1) {
            val (dir, imgs) = sortedDirs.first()
            return listOf(
                NyaaCachedSubChapter(
                    name = fallbackChapterName,
                    dirPath = dir.absolutePath,
                    pageCount = imgs.size,
                )
            )
        }

        return sortedDirs.map { (dir, imgs) ->
            val rel = dir.canonicalPath.removePrefix(canonicalRoot).trimStart(File.separatorChar, '/')
                .replace(File.separatorChar, '/')
            val displayName = rel.substringAfterLast('/').ifBlank { fallbackChapterName }
            NyaaCachedSubChapter(
                name = displayName,
                dirPath = dir.absolutePath,
                pageCount = imgs.size,
            )
        }
    }

    private fun extractZipStream(
        zipFile: File,
        targetDir: File,
        charset: Charset,
        allowNestedZip: Boolean,
    ) {
        val canonicalRoot = targetDir.canonicalPath + File.separator
        val buffer = ByteArray(16 * 1024)
        ZipInputStream(BufferedInputStream(FileInputStream(zipFile), 32 * 1024), charset).use { zis ->
            var entry: ZipEntry? = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val rawName = entry.name.replace('\\', '/').trimStart('/')
                    val fileName = rawName.substringAfterLast('/')
                    if (rawName.isNotBlank() && !rawName.contains("__MACOSX") && !fileName.startsWith("._")) {
                        if (NyaaTorrentTreeBuilder.isSupportedImage(fileName)) {
                            val outFile = File(targetDir, rawName)
                            if (outFile.canonicalPath.startsWith(canonicalRoot)) {
                                outFile.parentFile?.mkdirs()
                                FileOutputStream(outFile).use { fos ->
                                    var read: Int
                                    while (zis.read(buffer).also { read = it } != -1) {
                                        fos.write(buffer, 0, read)
                                    }
                                }
                            }
                        } else if (allowNestedZip && NyaaTorrentTreeBuilder.isSupportedArchive(fileName)) {
                            // Extract nested chapter .cbz/.zip into its own subfolder
                            val subName = fileName.substringBeforeLast('.').ifBlank { "chapter" }
                            val tempNested = File.createTempFile("nyaa_nested_", ".zip", appContext.cacheDir)
                            try {
                                FileOutputStream(tempNested).use { fos ->
                                    var read: Int
                                    while (zis.read(buffer).also { read = it } != -1) {
                                        fos.write(buffer, 0, read)
                                    }
                                }
                                val subDir = File(targetDir, subName).apply { mkdirs() }
                                extractArchiveUniversal(tempNested, subDir, allowNested = false)
                            } finally {
                                runCatching { tempNested.delete() }
                            }
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }

    private fun isLocalPayloadValid(entry: NyaaCacheEntry): Boolean {
        if (entry.localPath.isBlank()) return false
        val f = File(entry.localPath)
        if (!f.exists()) return false
        return if (entry.isAnime) {
            f.isFile && f.length() > 0L
        } else {
            entry.subChapters.any { sub ->
                val d = File(sub.dirPath)
                d.isDirectory && (d.listFiles()?.any { it.isFile && NyaaTorrentTreeBuilder.isSupportedImage(it.name) } == true)
            }
        }
    }

    private fun deleteEntryPayload(entry: NyaaCacheEntry): Long {
        val dir = File(cacheRoot, entry.id)
        val size = if (dir.exists()) computeDirSize(dir) else 0L
        runCatching { dir.deleteRecursively() }
        if (entry.localPath.isNotBlank()) {
            val localFile = File(entry.localPath)
            if (localFile.exists() && localFile.canonicalPath.startsWith(cacheRoot.canonicalPath)) {
                runCatching { localFile.deleteRecursively() }
            }
        }
        return size
    }

    private fun sweepOrphanedDirectories(): Long {
        var freed = 0L
        val keepDirNames = synchronized(lock) {
            entriesMap.values
                .filter { it.state == NyaaDownloadState.CACHED || it.isActive }
                .map { it.id }
                .toSet()
        }
        cacheRoot.listFiles()?.forEach { child ->
            if (child.name == manifestFile.name || child.name == "${manifestFile.name}.tmp") return@forEach
            if (child.name !in keepDirNames) {
                freed += computeDirSize(child)
                runCatching { child.deleteRecursively() }
            }
        }
        // Clean legacy cacheDir/nyaa_manga from older builds
        val legacyDir = File(appContext.cacheDir, "nyaa_manga")
        if (legacyDir.exists()) {
            freed += computeDirSize(legacyDir)
            runCatching { legacyDir.deleteRecursively() }
        }
        // Sweep orphaned raw piece data in torrent_cache
        runCatching {
            val activeHashes = activeIndicesByHash.keys + activePiecesByHash.keys
            Injekt.get<TorrentServerManager>().cleanupOrphanedTorrentCache(activeHashes)
        }
        return freed
    }

    private fun computeDirSize(file: File): Long {
        if (!file.exists()) return 0L
        if (file.isFile) return file.length()
        return file.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    private fun upsertEntry(entry: NyaaCacheEntry, persist: Boolean) {
        synchronized(lock) {
            entriesMap[entry.id] = entry
        }
        emitAndPersist(persist)
    }

    private fun emitAndPersist(persist: Boolean) {
        val sorted: List<NyaaCacheEntry>
        val totalBytes: Long
        synchronized(lock) {
            sorted = entriesMap.values.sortedWith(
                compareByDescending<NyaaCacheEntry> { it.isActive }
                    .thenByDescending { it.lastAccessedAtMs }
            )
            totalBytes = sorted.filter { it.state == NyaaDownloadState.CACHED }.sumOf { it.sizeBytes }
            if (persist) saveManifestLocked(sorted)
        }
        _entriesFlow.value = sorted
        _totalCacheBytesFlow.value = totalBytes
    }

    private fun loadManifest() {
        if (!manifestFile.exists()) return
        try {
            val arr = JSONArray(manifestFile.readText(StandardCharsets.UTF_8))
            synchronized(lock) {
                entriesMap.clear()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val parsed = fromJson(obj) ?: continue
                    // Recover any entries interrupted when the app process died
                    val clean = if (parsed.isActive) {
                        parsed.copy(
                            state = NyaaDownloadState.CANCELLED,
                            speedBytesPerSec = 0L,
                            peers = 0,
                            seeds = 0,
                            errorMessage = "Interrupted — tap Retry",
                        )
                    } else parsed
                    entriesMap[clean.id] = clean
                }
            }
            emitAndPersist(persist = false)
        } catch (e: Exception) {
            Logger.log("NyaaCacheManager: manifest read error: ${e.message}")
        }
    }

    private fun saveManifestLocked(entries: List<NyaaCacheEntry>) {
        try {
            val arr = JSONArray()
            for (e in entries) {
                arr.put(toJson(e))
            }
            val tmp = File(cacheRoot, "${manifestFile.name}.tmp")
            tmp.writeText(arr.toString(), StandardCharsets.UTF_8)
            if (!tmp.renameTo(manifestFile)) {
                manifestFile.delete()
                tmp.renameTo(manifestFile)
            }
        } catch (e: Exception) {
            Logger.log("NyaaCacheManager: manifest write error: ${e.message}")
        }
    }

    private fun toJson(e: NyaaCacheEntry): JSONObject = JSONObject().apply {
        put("id", e.id)
        put("infoHash", e.infoHash)
        put("torrentUrl", e.torrentUrl)
        put("magnetUrl", e.magnetUrl)
        put("torrentTitle", e.torrentTitle)
        put("mediaId", e.mediaId)
        put("mediaTitle", e.mediaTitle)
        put("mediaNativeTitle", e.mediaNativeTitle ?: "")
        put("mediaCover", e.mediaCover)
        put("itemTitle", e.itemTitle)
        put("selectionKey", e.selectionKey)
        put("isAnime", e.isAnime)
        put("kind", e.kind.name)
        put("fileIndices", JSONArray(e.fileIndices))
        put("state", e.state.name)
        put("downloadedBytes", e.downloadedBytes)
        put("totalBytes", e.totalBytes)
        put("localPath", e.localPath)
        put("subChapters", JSONArray().apply {
            e.subChapters.forEach { sc ->
                put(JSONObject().apply {
                    put("name", sc.name)
                    put("dirPath", sc.dirPath)
                    put("pageCount", sc.pageCount)
                })
            }
        })
        put("sizeBytes", e.sizeBytes)
        put("createdAtMs", e.createdAtMs)
        put("lastAccessedAtMs", e.lastAccessedAtMs)
        put("pinned", e.pinned)
        put("errorMessage", e.errorMessage ?: "")
    }

    private fun fromJson(o: JSONObject): NyaaCacheEntry? {
        val id = o.optString("id").takeIf { it.isNotBlank() } ?: return null
        val indicesArr = o.optJSONArray("fileIndices") ?: JSONArray()
        val indices = List(indicesArr.length()) { indicesArr.optInt(it) }
        val subsArr = o.optJSONArray("subChapters") ?: JSONArray()
        val subs = buildList {
            for (i in 0 until subsArr.length()) {
                val s = subsArr.optJSONObject(i) ?: continue
                add(
                    NyaaCachedSubChapter(
                        name = s.optString("name"),
                        dirPath = s.optString("dirPath"),
                        pageCount = s.optInt("pageCount"),
                    )
                )
            }
        }
        return NyaaCacheEntry(
            id = id,
            infoHash = o.optString("infoHash"),
            torrentUrl = o.optString("torrentUrl"),
            magnetUrl = o.optString("magnetUrl"),
            torrentTitle = o.optString("torrentTitle"),
            mediaId = o.optInt("mediaId", -1),
            mediaTitle = o.optString("mediaTitle"),
            mediaNativeTitle = o.optString("mediaNativeTitle").takeIf { it.isNotBlank() },
            mediaCover = o.optString("mediaCover"),
            itemTitle = o.optString("itemTitle"),
            selectionKey = o.optString("selectionKey"),
            isAnime = o.optBoolean("isAnime", false),
            kind = runCatching { NyaaItemKind.valueOf(o.optString("kind")) }.getOrDefault(NyaaItemKind.MANGA_ARCHIVE),
            fileIndices = indices,
            state = runCatching { NyaaDownloadState.valueOf(o.optString("state")) }.getOrDefault(NyaaDownloadState.FAILED),
            downloadedBytes = o.optLong("downloadedBytes", 0L),
            totalBytes = o.optLong("totalBytes", 0L),
            speedBytesPerSec = 0L,
            peers = 0,
            seeds = 0,
            localPath = o.optString("localPath"),
            subChapters = subs,
            sizeBytes = o.optLong("sizeBytes", 0L),
            createdAtMs = o.optLong("createdAtMs", 0L),
            lastAccessedAtMs = o.optLong("lastAccessedAtMs", 0L),
            pinned = o.optBoolean("pinned", false),
            errorMessage = o.optString("errorMessage").takeIf { it.isNotBlank() },
        )
    }

    private fun sha1Short(input: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(input.toByteArray(StandardCharsets.UTF_8))
        return digest.take(6).joinToString("") { "%02x".format(it) }
    }

    companion object {
        @Volatile
        private var instance: NyaaCacheManager? = null

        fun getInstance(context: Context): NyaaCacheManager {
            return instance ?: synchronized(this) {
                instance ?: NyaaCacheManager(context.applicationContext).also { instance = it }
            }
        }
    }
}
