package ani.dantotsu.settings

import android.app.Application
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ani.dantotsu.R
import ani.dantotsu.download.DownloadsManager
import ani.dantotsu.download.anime.AnimeDownloaderService
import ani.dantotsu.download.anime.AnimeServiceDataSingleton
import ani.dantotsu.download.manga.MangaDownloaderService
import ani.dantotsu.download.manga.MangaServiceDataSingleton
import ani.dantotsu.download.novel.NovelDownloaderService
import ani.dantotsu.download.novel.NovelServiceDataSingleton
import ani.dantotsu.immersion.NyaaCacheEntry
import ani.dantotsu.immersion.NyaaCacheManager
import ani.dantotsu.immersion.NyaaDownloadState
import ani.dantotsu.media.MediaType
import ani.dantotsu.settings.saving.PrefManager
import ani.dantotsu.util.SizeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Polls the three downloader services and the downloads folder for the queue screen, and owns the
 * cancel / clear actions, so the screen state survives rotation.
 */
class DownloadQueueViewModel(private val app: Application) : AndroidViewModel(app) {
    private var updateJob: Job? = null
    private val nyaaCache = NyaaCacheManager.getInstance(app)
    var selectedTabPosition by mutableStateOf(0) // 0: Anime, 1: Manga, 2: Novel, 3: Nyaa
    val folderSizeCache = mutableMapOf<String, Long>()
    val coverPathCache = mutableMapOf<String, String?>()
    var items by mutableStateOf<List<DownloadsListItem>>(emptyList())
    var statusText by mutableStateOf("")
    var tabCounts by mutableStateOf(listOf(0, 0, 0, 0))
    var autoDelete by mutableStateOf(PrefManager.getCustomVal("auto_delete_downloads", false))
    var nyaaEntries by mutableStateOf<List<NyaaCacheEntry>>(emptyList())
    var nyaaTotalCacheBytes by mutableStateOf(0L)
    var nyaaMaxCacheBytes by mutableStateOf(nyaaCache.getMaxCacheBytes())
    var nyaaTtlDays by mutableStateOf(nyaaCache.getTtlDays())

    init {
        viewModelScope.launch {
            nyaaCache.entriesFlow.collect { list ->
                nyaaEntries = list
                nyaaTotalCacheBytes = nyaaCache.totalCacheBytesFlow.value
                nyaaMaxCacheBytes = nyaaCache.getMaxCacheBytes()
                nyaaTtlDays = nyaaCache.getTtlDays()
                refreshCountsAndStatus()
                refreshUI()
            }
        }
    }

    fun updateAutoDelete(value: Boolean) {
        autoDelete = value
        PrefManager.setCustomVal("auto_delete_downloads", value)
    }

    /** Switches tab and re-measures the downloaded titles for it. */
    fun selectTab(index: Int) {
        selectedTabPosition = index.coerceIn(0, DownloadQueueActivity.TAB_NYAA)
        if (selectedTabPosition != DownloadQueueActivity.TAB_NYAA) {
            folderSizeCache.clear()
            coverPathCache.clear()
            updateDownloadedMediaSizes(getSelectedMediaType())
        }
        startUpdating()
    }

    /** Re-measures folders and starts polling; call when the screen becomes visible. */
    fun onScreenVisible() {
        nyaaEntries = nyaaCache.entriesFlow.value
        nyaaTotalCacheBytes = nyaaCache.totalCacheBytesFlow.value
        nyaaMaxCacheBytes = nyaaCache.getMaxCacheBytes()
        nyaaTtlDays = nyaaCache.getTtlDays()
        if (selectedTabPosition != DownloadQueueActivity.TAB_NYAA) {
            folderSizeCache.clear()
            coverPathCache.clear()
            updateDownloadedMediaSizes(getSelectedMediaType())
        }
        startUpdating()
    }

    fun cancelNyaaDownload(id: String) {
        nyaaCache.cancel(id)
    }

    fun retryNyaaDownload(id: String) {
        nyaaCache.retry(id)
    }

    fun toggleNyaaPin(id: String) {
        nyaaCache.togglePin(id)
    }

    fun deleteNyaaEntry(id: String) {
        nyaaCache.delete(id)
    }

    fun clearUnpinnedNyaaCache(onFreed: (Long) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val freed = nyaaCache.clearUnpinnedCache()
            withContext(Dispatchers.Main) {
                onFreed(freed)
            }
        }
    }

    fun deleteMedia(title: String, type: MediaType) {
        Injekt.get<DownloadsManager>().removeMedia(title, type)
        folderSizeCache.remove(title)
        updateDownloadedMediaSizes(getSelectedMediaType())
        startUpdating()
    }

    fun getSelectedMediaType(): MediaType {
        return when (selectedTabPosition) {
            0 -> MediaType.ANIME
            1 -> MediaType.MANGA
            else -> MediaType.NOVEL
        }
    }

    fun startUpdating() {
        stopUpdating()
        updateJob = viewModelScope.launch {
            while (isActive) {
                refreshUI()
                refreshCountsAndStatus()
                delay(1000)
            }
        }
    }

    private fun refreshCountsAndStatus() {
        val nyaaActiveAnime = nyaaEntries.count { it.isAnime && it.isActive }
        val nyaaActiveManga = nyaaEntries.count { !it.isAnime && it.isActive }
        val nyaaTotalActiveOrCached = nyaaEntries.count { it.isActive || it.state == NyaaDownloadState.CACHED }

        tabCounts = listOf(
            AnimeServiceDataSingleton.currentTasks.size + AnimeServiceDataSingleton.downloadQueue.size + nyaaActiveAnime,
            MangaServiceDataSingleton.currentTasks.size + MangaServiceDataSingleton.downloadQueue.size + nyaaActiveManga,
            NovelServiceDataSingleton.currentTasks.size + NovelServiceDataSingleton.downloadQueue.size,
            nyaaTotalActiveOrCached,
        )

        if (selectedTabPosition == DownloadQueueActivity.TAB_NYAA) {
            val activeN = nyaaEntries.count { it.isActive }
            val cachedN = nyaaEntries.count { it.state == NyaaDownloadState.CACHED }
            statusText = if (activeN > 0 || cachedN > 0) {
                "Downloading: $activeN • Cached: $cachedN • ${SizeFormatter.formatBytes(nyaaTotalCacheBytes)}"
            } else {
                app.getString(R.string.download_queue_desc)
            }
            return
        }

        val currentType = getSelectedMediaType()
        val currentTypeActiveList = getActiveQueueTasks(currentType)
        val nyaaActiveForTab = when (currentType) {
            MediaType.ANIME -> nyaaActiveAnime
            MediaType.MANGA -> nyaaActiveManga
            MediaType.NOVEL -> 0
        }
        val activeCount = currentTypeActiveList.count { it.isActive } + nyaaActiveForTab
        val queuedCount = currentTypeActiveList.size - currentTypeActiveList.count { it.isActive }
        statusText = if (currentTypeActiveList.isNotEmpty() || nyaaActiveForTab > 0 || getDownloadedMediaCount(currentType) > 0) {
            "Downloading: $activeCount • Queued: $queuedCount"
        } else {
            app.getString(R.string.download_queue_desc)
        }
    }

    fun stopUpdating() {
        updateJob?.cancel()
        updateJob = null
    }

    private fun refreshUI() {
        items = if (selectedTabPosition == DownloadQueueActivity.TAB_NYAA) {
            getNyaaTabItems()
        } else {
            getDownloadsListItems(getSelectedMediaType())
        }
    }

    private fun getNyaaTabItems(): List<DownloadsListItem> {
        val list = mutableListOf<DownloadsListItem>()
        val active = nyaaEntries.filter { it.isActive }
        if (active.isNotEmpty()) {
            list.add(DownloadsListItem.Header(app.getString(R.string.nyaa_downloads_active_header)))
            list.addAll(active.map { DownloadsListItem.NyaaEntryItem(it) })
        }
        val cached = nyaaEntries.filter { it.state == NyaaDownloadState.CACHED }
        if (cached.isNotEmpty()) {
            val cachedSize = SizeFormatter.formatBytes(nyaaTotalCacheBytes)
            val header = "${app.getString(R.string.nyaa_downloads_cached_header)} ($cachedSize • ${cached.size})"
            list.add(DownloadsListItem.Header(header))
            list.addAll(cached.map { DownloadsListItem.NyaaEntryItem(it) })
        }
        val failedOrCancelled = nyaaEntries.filter {
            it.state == NyaaDownloadState.FAILED || it.state == NyaaDownloadState.CANCELLED
        }
        if (failedOrCancelled.isNotEmpty()) {
            list.add(DownloadsListItem.Header(app.getString(R.string.nyaa_downloads_failed_header)))
            list.addAll(failedOrCancelled.map { DownloadsListItem.NyaaEntryItem(it) })
        }
        return list
    }

    private fun getDownloadedMediaCount(type: MediaType): Int {
        val downloadsManager = Injekt.get<DownloadsManager>()
        return when (type) {
            MediaType.ANIME -> downloadsManager.animeDownloadedTypes.groupBy { it.titleName }.size
            MediaType.MANGA -> downloadsManager.mangaDownloadedTypes.groupBy { it.titleName }.size
            MediaType.NOVEL -> downloadsManager.novelDownloadedTypes.groupBy { it.titleName }.size
        }
    }

    private fun getActiveQueueTasks(type: MediaType): List<QueueItem> {
        val activeList = when (type) {
            MediaType.ANIME -> AnimeServiceDataSingleton.currentTasks.toList().map { QueueItem.Anime(it, true) }
            MediaType.MANGA -> MangaServiceDataSingleton.currentTasks.toList().map { QueueItem.Manga(it, true) }
            MediaType.NOVEL -> NovelServiceDataSingleton.currentTasks.toList().map { QueueItem.Novel(it, true) }
        }
        val queuedList = when (type) {
            MediaType.ANIME -> AnimeServiceDataSingleton.downloadQueue.toList().map { QueueItem.Anime(it, false) }
            MediaType.MANGA -> MangaServiceDataSingleton.downloadQueue.toList().map { QueueItem.Manga(it, false) }
            MediaType.NOVEL -> NovelServiceDataSingleton.downloadQueue.toList().map { QueueItem.Novel(it, false) }
        }

        val queueItems = mutableListOf<QueueItem>()
        queueItems.addAll(activeList)
        for (item in queuedList) {
            if (!queueItems.any { it.uniqueId == item.uniqueId }) {
                queueItems.add(item)
            }
        }
        return queueItems
    }

    private fun getDownloadsListItems(type: MediaType): List<DownloadsListItem> {
        val listItems = mutableListOf<DownloadsListItem>()

        // 0. Active Nyaa Downloads matching this tab so users see live progress on Manga/Anime tabs too
        val matchingNyaaActive = when (type) {
            MediaType.ANIME -> nyaaEntries.filter { it.isAnime && it.isActive }
            MediaType.MANGA -> nyaaEntries.filter { !it.isAnime && it.isActive }
            MediaType.NOVEL -> emptyList()
        }
        if (matchingNyaaActive.isNotEmpty()) {
            listItems.add(DownloadsListItem.Header(app.getString(R.string.nyaa_downloads_active_header)))
            listItems.addAll(matchingNyaaActive.map { DownloadsListItem.NyaaEntryItem(it) })
        }

        // 1. Active Queue Tasks
        val queueItems = getActiveQueueTasks(type)
        if (queueItems.isNotEmpty()) {
            listItems.add(DownloadsListItem.Header(app.getString(R.string.download_queue_header)))
            listItems.addAll(queueItems.map { item ->
                val progress = when (item) {
                    is QueueItem.Anime -> AnimeServiceDataSingleton.progress[item.uniqueId]
                    is QueueItem.Manga -> MangaServiceDataSingleton.progress[item.uniqueId]
                    is QueueItem.Novel -> NovelServiceDataSingleton.progress[item.uniqueId]
                }
                DownloadsListItem.QueueItemWrapper(item, progress)
            })
        }

        // 2. Downloaded Media Items (CRUD & Insights)
        val downloadsManager = Injekt.get<DownloadsManager>()
        val downloadedTypes = when (type) {
            MediaType.ANIME -> downloadsManager.animeDownloadedTypes
            MediaType.MANGA -> downloadsManager.mangaDownloadedTypes
            MediaType.NOVEL -> downloadsManager.novelDownloadedTypes
        }
        val grouped = downloadedTypes.groupBy { it.titleName }
        val mediaItems = grouped.map { (title, list) ->
            val sizeBytes = folderSizeCache[title] ?: 0L
            DownloadsListItem.DownloadedMediaItem(
                title = title,
                type = type,
                count = list.size,
                sizeBytes = sizeBytes
            )
        }.sortedBy { it.title }

        if (mediaItems.isNotEmpty()) {
            val totalSizeBytes = mediaItems.sumOf { it.sizeBytes }
            val totalTitles = mediaItems.size
            val totalStr = SizeFormatter.formatBytes(totalSizeBytes)
            val headerTitle = app.getString(R.string.download_insights_header) + " ($totalStr • $totalTitles titles)"
            listItems.add(DownloadsListItem.Header(headerTitle))
            listItems.addAll(mediaItems)
        }

        return listItems
    }

    fun updateDownloadedMediaSizes(type: MediaType) {
        viewModelScope.launch(Dispatchers.IO) {
            val downloadsManager = Injekt.get<DownloadsManager>()
            val downloadedTypes = when (type) {
                MediaType.ANIME -> downloadsManager.animeDownloadedTypes
                MediaType.MANGA -> downloadsManager.mangaDownloadedTypes
                MediaType.NOVEL -> downloadsManager.novelDownloadedTypes
            }
            cacheDownloadedTitles(type, downloadedTypes)
            cacheActiveQueueCovers(type)

            withContext(Dispatchers.Main) {
                refreshUI()
            }
        }
    }

    private fun resolveCoverPath(folder: DocumentFile?, title: String): String? {
        val coverFile = folder?.findFile("cover.jpg")
        return if (coverFile != null && coverFile.exists()) {
            coverFile.uri.toString()
        } else {
            val cachedCover = PrefManager.getCustomVal<String>("local_cover_${title}", "")
            if (cachedCover.isNotEmpty() && cachedCover != "null") cachedCover else null
        }
    }

    private fun cacheDownloadedTitles(type: MediaType, downloadedTypes: List<ani.dantotsu.download.DownloadedType>) {
        val titles = downloadedTypes.map { it.titleName }.distinct()
        for (title in titles) {
            val folder = DownloadsManager.getSubDirectory(app, type, false, title, null)
            val size = getFolderSize(folder)
            folderSizeCache[title] = size
            coverPathCache[title] = resolveCoverPath(folder, title)
        }
    }

    private fun cacheActiveQueueCovers(type: MediaType) {
        val activeQueue = getActiveQueueTasks(type)
        for (item in activeQueue) {
            val itemType = item.mediaType
            val itemTitle = item.title
            if (!coverPathCache.containsKey(itemTitle)) {
                val folder = DownloadsManager.getSubDirectory(app, itemType, false, itemTitle, null)
                coverPathCache[itemTitle] = resolveCoverPath(folder, itemTitle)
            }
        }
    }

    private fun getFolderSize(directory: DocumentFile?): Long {
        if (directory == null || !directory.exists()) return 0L
        var size = 0L
        for (file in directory.listFiles()) {
            if (file.isDirectory) {
                size += getFolderSize(file)
            } else {
                size += file.length()
            }
        }
        return size
    }

    fun cancelTask(item: QueueItem) {
        when (item) {
            is QueueItem.Anime -> {
                val intent = Intent(AnimeDownloaderService.ACTION_CANCEL_DOWNLOAD).apply {
                    putExtra(AnimeDownloaderService.EXTRA_TASK_NAME, item.uniqueId)
                }
                app.sendBroadcast(intent)
            }
            is QueueItem.Manga -> {
                val intent = Intent(MangaDownloaderService.ACTION_CANCEL_DOWNLOAD).apply {
                    putExtra(MangaDownloaderService.EXTRA_CHAPTER, item.uniqueId)
                }
                app.sendBroadcast(intent)
            }
            is QueueItem.Novel -> {
                val intent = Intent(NovelDownloaderService.ACTION_CANCEL_DOWNLOAD).apply {
                    putExtra(NovelDownloaderService.EXTRA_CHAPTER, item.uniqueId)
                }
                app.sendBroadcast(intent)
            }
        }
        startUpdating()
    }

    fun clearAllQueues() {
        // Clear Queues
        AnimeServiceDataSingleton.downloadQueue.clear()
        MangaServiceDataSingleton.downloadQueue.clear()
        NovelServiceDataSingleton.downloadQueue.clear()

        // Cancel running tasks
        val animeActive = AnimeServiceDataSingleton.currentTasks.toList()
        for (task in animeActive) {
            val intent = Intent(AnimeDownloaderService.ACTION_CANCEL_DOWNLOAD).apply {
                putExtra(AnimeDownloaderService.EXTRA_TASK_NAME, task.getTaskName())
            }
            app.sendBroadcast(intent)
        }

        val mangaActive = MangaServiceDataSingleton.currentTasks.toList()
        for (task in mangaActive) {
            val intent = Intent(MangaDownloaderService.ACTION_CANCEL_DOWNLOAD).apply {
                putExtra(MangaDownloaderService.EXTRA_CHAPTER, task.chapter)
            }
            app.sendBroadcast(intent)
        }

        val novelActive = NovelServiceDataSingleton.currentTasks.toList()
        for (task in novelActive) {
            val intent = Intent(NovelDownloaderService.ACTION_CANCEL_DOWNLOAD).apply {
                putExtra(NovelDownloaderService.EXTRA_CHAPTER, task.chapter)
            }
            app.sendBroadcast(intent)
        }

        // Also cancel any active Nyaa downloads
        nyaaEntries.filter { it.isActive }.forEach { nyaaCache.cancel(it.id) }

        startUpdating()
    }

    override fun onCleared() {
        stopUpdating()
    }
}
