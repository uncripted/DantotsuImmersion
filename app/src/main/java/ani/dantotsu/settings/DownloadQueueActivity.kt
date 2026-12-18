package ani.dantotsu.settings

import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import ani.dantotsu.ui.components.fadingEdges
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.layout.height
import ani.dantotsu.ui.components.uniqueKeys
import ani.dantotsu.ui.theme.padding
import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import ani.dantotsu.immersion.NyaaCacheEntry
import ani.dantotsu.immersion.NyaaDownloadState
import ani.dantotsu.immersion.NyaaMediaLauncher
import ani.dantotsu.snackString
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import ani.dantotsu.R
import ani.dantotsu.download.DownloadsManager
import ani.dantotsu.download.anime.AnimeDownloaderService
import ani.dantotsu.download.anime.AnimeServiceDataSingleton
import ani.dantotsu.download.manga.MangaDownloaderService
import ani.dantotsu.download.manga.MangaServiceDataSingleton
import ani.dantotsu.download.novel.NovelDownloaderService
import ani.dantotsu.download.novel.NovelServiceDataSingleton
import ani.dantotsu.initActivity
import ani.dantotsu.media.MediaType
import ani.dantotsu.settings.saving.PrefManager
import ani.dantotsu.themes.ThemeManager
import ani.dantotsu.ui.components.NetworkImage
import ani.dantotsu.ui.theme.DantotsuTheme
import ani.dantotsu.ui.theme.PoppinsFamily
import ani.dantotsu.util.SizeFormatter
import ani.dantotsu.util.customAlertDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class DownloadQueueActivity : AppCompatActivity() {

    private val viewModel: DownloadQueueViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemeManager(this).applyTheme()
        initActivity(this)
        val initialTab = intent.getIntExtra(EXTRA_INITIAL_TAB, -1)
        if (initialTab in 0..TAB_NYAA) {
            viewModel.selectTab(initialTab)
        }
        setContent {
            DantotsuTheme {
                var expandedNyaaIds by remember { mutableStateOf<Set<String>>(emptySet()) }
                Column(
                    Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).navigationBarsPadding()
                ) {
                    // old header: two 64dp buttons, then the large title and status below them
                    Row(Modifier.fillMaxWidth().statusBarsPadding().padding(start = 16.dp, end = 16.dp, top = 32.dp)) {
                        Icon(
                            painterResource(R.drawable.ic_round_arrow_back_ios_new_24), null,
                            tint = MaterialTheme.colorScheme.onBackground,
                            modifier = Modifier.size(64.dp).clip(RoundedCornerShape(16.dp))
                                .clickable { onBackPressedDispatcher.onBackPressed() }.padding(20.dp),
                        )
                        Box(Modifier.weight(1f))
                        Icon(
                            painterResource(R.drawable.ic_round_delete_24), null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(64.dp).clip(RoundedCornerShape(16.dp)).clickable {
                                customAlertDialog().apply {
                                    setTitle(R.string.clear_queue)
                                    setMessage(R.string.clear_queue_confirm)
                                    setPosButton(R.string.yes) { viewModel.clearAllQueues() }
                                    setNegButton(R.string.no)
                                    show()
                                }
                            }.padding(20.dp),
                        )
                    }
                    Column(Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 16.dp)) {
                        Text(
                            stringResource(R.string.download_queue), color = MaterialTheme.colorScheme.onBackground,
                            style = TextStyle(fontFamily = PoppinsFamily, fontWeight = FontWeight.Bold, fontSize = 28.sp),
                        )
                        Text(
                            viewModel.statusText, color = MaterialTheme.colorScheme.onBackground,
                            style = TextStyle(fontFamily = PoppinsFamily, fontSize = 14.sp), modifier = Modifier.alpha(0.58f),
                        )
                    }
                    if (viewModel.selectedTabPosition == TAB_NYAA) {
                        NyaaCacheBudgetCard()
                    } else {
                        Card(
                            shape = RoundedCornerShape(16.dp),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                        ) {
                            Row(Modifier.padding(MaterialTheme.padding.medium), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        stringResource(R.string.auto_delete_downloads), color = MaterialTheme.colorScheme.onSurface,
                                        style = TextStyle(fontFamily = PoppinsFamily, fontWeight = FontWeight.Bold, fontSize = 14.sp),
                                    )
                                    Text(
                                        stringResource(R.string.auto_delete_downloads_desc), color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        style = TextStyle(fontFamily = PoppinsFamily, fontSize = 12.sp),
                                        modifier = Modifier.padding(top = 2.dp).alpha(0.7f),
                                    )
                                }
                                Switch(viewModel.autoDelete, onCheckedChange = viewModel::updateAutoDelete)
                            }
                        }
                    }
                    PrimaryTabRow(
                        selectedTabIndex = viewModel.selectedTabPosition, containerColor = MaterialTheme.colorScheme.background,
                        modifier = Modifier.padding(horizontal = 4.dp).padding(bottom = 8.dp),
                    ) {
                        listOf("Anime", "Manga", "Novel", stringResource(R.string.nyaa_downloads_tab)).forEachIndexed { i, name ->
                            Tab(
                                selected = viewModel.selectedTabPosition == i,
                                selectedContentColor = MaterialTheme.colorScheme.primary,
                                unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                onClick = { viewModel.selectTab(i) },
                                text = {
                                    val count = viewModel.tabCounts.getOrElse(i) { 0 }
                                    Text(
                                        if (count > 0) "$name ($count)" else name,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                        style = TextStyle(fontFamily = PoppinsFamily, fontWeight = FontWeight.Bold, fontSize = 11.5.sp),
                                    )
                                },
                            )
                        }
                    }
                    if (viewModel.items.isEmpty()) {
                        Column(
                            Modifier.fillMaxSize().padding(horizontal = 32.dp), verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Icon(
                                painterResource(R.drawable.ic_download_24), null, tint = MaterialTheme.colorScheme.onBackground,
                                modifier = Modifier.size(96.dp).alpha(0.5f),
                            )
                            Text(
                                stringResource(
                                    if (viewModel.selectedTabPosition == TAB_NYAA) R.string.nyaa_downloads_empty
                                    else R.string.download_not_found
                                ),
                                color = MaterialTheme.colorScheme.onBackground,
                                textAlign = TextAlign.Center,
                                style = TextStyle(fontFamily = PoppinsFamily, fontWeight = FontWeight.Bold, fontSize = 15.sp),
                                modifier = Modifier.padding(top = 16.dp).alpha(0.7f),
                            )
                        }
                    } else {
                        val state = rememberLazyListState()
                        LazyColumn(Modifier.fillMaxSize().fadingEdges(state), state, androidx.compose.foundation.layout.PaddingValues(bottom = 64.dp)) {
                            val keys = viewModel.items.uniqueKeys { it.key() }
                            itemsIndexed(viewModel.items, key = { i, _ -> keys[i] }) { _, item ->
                                if (item is DownloadsListItem.NyaaEntryItem) {
                                    NyaaDownloadCard(
                                        entry = item.entry,
                                        expanded = item.entry.id in expandedNyaaIds,
                                        onToggleExpand = {
                                            expandedNyaaIds = if (item.entry.id in expandedNyaaIds) {
                                                expandedNyaaIds - item.entry.id
                                            } else {
                                                expandedNyaaIds + item.entry.id
                                            }
                                        },
                                    )
                                } else {
                                    DownloadRow(item)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun DownloadsListItem.key(): String = when (this) {
        is DownloadsListItem.Header -> "h:$title"
        is DownloadsListItem.QueueItemWrapper -> "q:${queueItem.type}:${queueItem.uniqueId}"
        is DownloadsListItem.DownloadedMediaItem -> "m:$type:$title"
        is DownloadsListItem.NyaaEntryItem -> "n:${entry.id}"
    }

    @Composable
    private fun NyaaCacheBudgetCard() {
        val used = viewModel.nyaaTotalCacheBytes
        val max = viewModel.nyaaMaxCacheBytes.coerceAtLeast(1L)
        val fraction = (used.toFloat() / max.toFloat()).coerceIn(0f, 1f)
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
        ) {
            Column(Modifier.padding(MaterialTheme.padding.medium)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            stringResource(R.string.nyaa_cache_usage_title),
                            color = MaterialTheme.colorScheme.onSurface,
                            style = TextStyle(fontFamily = PoppinsFamily, fontWeight = FontWeight.Bold, fontSize = 14.sp),
                        )
                        Text(
                            "${SizeFormatter.formatBytes(used)} / ${SizeFormatter.formatBytes(max)} • " +
                                stringResource(R.string.nyaa_cache_usage_desc, viewModel.nyaaTtlDays),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = TextStyle(fontFamily = PoppinsFamily, fontSize = 11.sp),
                            modifier = Modifier.padding(top = 2.dp).alpha(0.75f),
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(
                        onClick = {
                            viewModel.clearUnpinnedNyaaCache { freed ->
                                snackString(getString(R.string.nyaa_cache_cleared, SizeFormatter.formatBytes(freed)), this@DownloadQueueActivity)
                            }
                        },
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.height(32.dp),
                    ) {
                        Text(
                            stringResource(R.string.nyaa_cache_clear_unpinned),
                            style = TextStyle(fontFamily = PoppinsFamily, fontWeight = FontWeight.SemiBold, fontSize = 11.sp),
                        )
                    }
                }
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp).height(6.dp),
                    trackColor = MaterialTheme.colorScheme.surface,
                    strokeCap = androidx.compose.ui.graphics.StrokeCap.Round,
                )
            }
        }
    }

    @Composable
    private fun NyaaDownloadCard(
        entry: NyaaCacheEntry,
        expanded: Boolean,
        onToggleExpand: () -> Unit,
    ) {
        val isCached = entry.state == NyaaDownloadState.CACHED
        val isStreamingReady = entry.state == NyaaDownloadState.STREAMING && entry.readyPages > 0 && !entry.isAnime
        val isActive = entry.isActive
        val isFailed = entry.state == NyaaDownloadState.FAILED || entry.state == NyaaDownloadState.CANCELLED

        fun openEntry() {
            if (isStreamingReady) {
                NyaaMediaLauncher.openStreamingManga(this@DownloadQueueActivity, entry)
                return
            }
            if (!isCached) return
            if (entry.isAnime) {
                NyaaMediaLauncher.openAnimeVideo(
                    context = this@DownloadQueueActivity,
                    playbackUrlOrPath = entry.localPath,
                    episodeTitle = entry.itemTitle,
                    serverLabel = "Nyaa RAW (Cached)",
                    fallbackMediaId = entry.mediaId,
                    fallbackMediaTitle = entry.mediaTitle,
                    fallbackNativeTitle = entry.mediaNativeTitle,
                    fallbackCover = entry.mediaCover,
                )
            } else if (entry.subChapters.size > 1) {
                onToggleExpand()
            } else {
                NyaaMediaLauncher.openCachedManga(this@DownloadQueueActivity, entry, 0)
            }
        }

        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp)
                .clip(RoundedCornerShape(16.dp))
                .clickable(enabled = isCached || isStreamingReady, onClick = ::openEntry),
        ) {
            Column(Modifier.padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (entry.mediaCover.isNotBlank()) {
                        NetworkImage(entry.mediaCover, Modifier.size(width = 52.dp, height = 74.dp).clip(RoundedCornerShape(8.dp)))
                        Spacer(Modifier.width(12.dp))
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = entry.mediaTitle.ifBlank { entry.torrentTitle },
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = TextStyle(fontFamily = PoppinsFamily, fontWeight = FontWeight.Bold, fontSize = 14.sp),
                        )
                        Text(
                            text = entry.itemTitle,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            style = TextStyle(fontFamily = PoppinsFamily, fontWeight = FontWeight.SemiBold, fontSize = 12.sp),
                        )
                        val meta = buildString {
                            append(if (entry.isAnime) "Anime" else "Manga")
                            if (isCached) {
                                if (!entry.isAnime && entry.totalPages > 0) append(" • ${entry.totalPages}p")
                                if (entry.subChapters.size > 1) append(" • ${entry.subChapters.size} ch")
                                append(" • ${SizeFormatter.formatBytes(entry.sizeBytes)}")
                                append(" • ${formatRelativeAge(entry.lastAccessedAtMs)}")
                                if (entry.pinned) append(" • Pinned")
                            } else if (isActive) {
                                val statusLabel = when (entry.state) {
                                    NyaaDownloadState.QUEUED -> getString(R.string.nyaa_status_connecting)
                                    NyaaDownloadState.EXTRACTING -> getString(R.string.nyaa_status_extracting)
                                    NyaaDownloadState.STREAMING -> {
                                        val spd = if (entry.speedBytesPerSec > 0L) " • ${SizeFormatter.formatBytes(entry.speedBytesPerSec)}/s" else ""
                                        val prs = if (entry.peers > 0) " • ${entry.peers}p" else ""
                                        "Streaming ${entry.readyPages}/${entry.expectedPages}p$spd$prs"
                                    }
                                    else -> {
                                        val dl = SizeFormatter.formatBytes(entry.downloadedBytes)
                                        val tot = SizeFormatter.formatBytes(entry.totalBytes)
                                        val spd = if (entry.speedBytesPerSec > 0L) " • ${SizeFormatter.formatBytes(entry.speedBytesPerSec)}/s" else ""
                                        val prs = if (entry.peers > 0) " • ${entry.peers}p" else ""
                                        "$dl / $tot$spd$prs"
                                    }
                                }
                                append(" • $statusLabel")
                            } else if (isFailed) {
                                append(" • ${entry.errorMessage ?: "Failed"}")
                            }
                        }
                        Text(
                            text = meta,
                            color = if (isFailed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            style = TextStyle(fontFamily = PoppinsFamily, fontSize = 11.sp),
                            modifier = Modifier.padding(top = 2.dp).alpha(0.8f),
                        )
                    }

                    when {
                        isActive -> {
                            if (isStreamingReady) {
                                Surface(
                                    color = MaterialTheme.colorScheme.primary,
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier
                                        .height(28.dp)
                                        .clip(RoundedCornerShape(14.dp))
                                        .clickable(onClick = ::openEntry),
                                ) {
                                    Box(Modifier.padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                                        Text(
                                            stringResource(R.string.nyaa_explorer_read),
                                            color = MaterialTheme.colorScheme.onPrimary,
                                            style = TextStyle(fontFamily = PoppinsFamily, fontWeight = FontWeight.Bold, fontSize = 11.sp),
                                        )
                                    }
                                }
                            }
                            IconButton(onClick = { viewModel.cancelNyaaDownload(entry.id) }) {
                                Icon(painterResource(R.drawable.ic_circle_cancel), null, tint = MaterialTheme.colorScheme.error)
                            }
                        }
                        isCached -> {
                            IconButton(onClick = { viewModel.toggleNyaaPin(entry.id) }, modifier = Modifier.size(36.dp)) {
                                Icon(
                                    painterResource(if (entry.pinned) R.drawable.ic_round_lock_24 else R.drawable.ic_round_lock_open_24),
                                    null,
                                    tint = if (entry.pinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(19.dp),
                                )
                            }
                            IconButton(onClick = { viewModel.deleteNyaaEntry(entry.id) }, modifier = Modifier.size(36.dp)) {
                                Icon(
                                    painterResource(R.drawable.ic_round_delete_24),
                                    null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(19.dp),
                                )
                            }
                        }
                        isFailed -> {
                            IconButton(onClick = { viewModel.retryNyaaDownload(entry.id) }, modifier = Modifier.size(36.dp)) {
                                Icon(painterResource(R.drawable.ic_round_refresh_24), null, tint = MaterialTheme.colorScheme.primary)
                            }
                            IconButton(onClick = { viewModel.deleteNyaaEntry(entry.id) }, modifier = Modifier.size(36.dp)) {
                                Icon(painterResource(R.drawable.ic_round_delete_24), null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }

                if (isActive) {
                    Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (entry.state == NyaaDownloadState.EXTRACTING || entry.totalBytes <= 0L) {
                            LinearProgressIndicator(
                                modifier = Modifier.weight(1f).height(6.dp),
                                trackColor = MaterialTheme.colorScheme.surface,
                                strokeCap = androidx.compose.ui.graphics.StrokeCap.Round,
                            )
                        } else {
                            LinearProgressIndicator(
                                progress = { entry.progressFraction },
                                modifier = Modifier.weight(1f).height(6.dp),
                                trackColor = MaterialTheme.colorScheme.surface,
                                strokeCap = androidx.compose.ui.graphics.StrokeCap.Round,
                            )
                        }
                        Text(
                            "${entry.progressPercent}%",
                            color = MaterialTheme.colorScheme.primary,
                            style = TextStyle(fontFamily = PoppinsFamily, fontWeight = FontWeight.Bold, fontSize = 12.sp),
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }

                if (isCached && !entry.isAnime && entry.subChapters.size > 1 && expanded) {
                    Column(
                        Modifier.padding(top = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        entry.subChapters.forEachIndexed { idx, sub ->
                            Surface(
                                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { NyaaMediaLauncher.openCachedManga(this@DownloadQueueActivity, entry, idx) },
                            ) {
                                Row(Modifier.padding(horizontal = 10.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        sub.name,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        style = TextStyle(fontFamily = PoppinsFamily, fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        "${sub.pageCount}p",
                                        color = MaterialTheme.colorScheme.primary,
                                        style = TextStyle(fontFamily = PoppinsFamily, fontSize = 11.sp, fontWeight = FontWeight.Bold),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun formatRelativeAge(timestampMs: Long): String {
        if (timestampMs <= 0L) return ""
        val diffMin = ((System.currentTimeMillis() - timestampMs) / 60_000L).coerceAtLeast(0L)
        return when {
            diffMin < 2L -> "just now"
            diffMin < 60L -> "${diffMin}m ago"
            diffMin < 24 * 60L -> "${diffMin / 60}h ago"
            else -> "${diffMin / (24 * 60)}d ago"
        }
    }

    @Composable
    private fun DownloadRow(item: DownloadsListItem) {
        if (item is DownloadsListItem.Header) {
            Text(
                item.title, color = MaterialTheme.colorScheme.primary,
                style = TextStyle(fontFamily = PoppinsFamily, fontWeight = FontWeight.Bold, fontSize = 16.sp),
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 8.dp),
            )
            return
        }
        val title: String
        val subtitle: String
        val progress: Int?
        val showProgress: Boolean
        val actionIcon: Int
        val onAction: () -> Unit
        when (item) {
            is DownloadsListItem.QueueItemWrapper -> {
                title = item.queueItem.title
                subtitle = "${item.queueItem.subTitle} • ${item.queueItem.type}"
                progress = item.progress
                showProgress = item.queueItem.isActive
                actionIcon = R.drawable.ic_circle_cancel
                onAction = { viewModel.cancelTask(item.queueItem) }
            }
            is DownloadsListItem.DownloadedMediaItem -> {
                title = item.title
                val unit = when (item.type) {
                    MediaType.ANIME -> if (item.count == 1) "episode" else "episodes"
                    else -> if (item.count == 1) "chapter" else "chapters"
                }
                subtitle = "${item.count} $unit • ${SizeFormatter.formatBytes(item.sizeBytes)}"
                progress = null
                showProgress = false
                actionIcon = R.drawable.ic_round_delete_24
                onAction = { showDeleteMediaDialog(item.title, item.type) }
            }
            else -> return
        }
        val cover = viewModel.coverPathCache[title]
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                if (cover != null) {
                    NetworkImage(cover, Modifier.size(width = 60.dp, height = 84.dp).clip(RoundedCornerShape(8.dp)))
                    Box(Modifier.size(12.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        title, color = MaterialTheme.colorScheme.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        style = TextStyle(fontFamily = PoppinsFamily, fontWeight = FontWeight.Bold, fontSize = 14.sp),
                    )
                    Text(
                        subtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, overflow = TextOverflow.Ellipsis,
                        style = TextStyle(fontFamily = PoppinsFamily, fontSize = 12.sp), modifier = Modifier.padding(top = 2.dp).alpha(0.7f),
                    )
                    if (showProgress) {
                        Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (progress != null) {
                                LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.weight(1f).height(6.dp), trackColor = MaterialTheme.colorScheme.surface, strokeCap = androidx.compose.ui.graphics.StrokeCap.Round)
                            } else {
                                LinearProgressIndicator(Modifier.weight(1f).height(6.dp), trackColor = MaterialTheme.colorScheme.surface, strokeCap = androidx.compose.ui.graphics.StrokeCap.Round)
                            }
                            Text(
                                "${progress ?: 0}%", color = MaterialTheme.colorScheme.primary,
                                style = TextStyle(fontFamily = PoppinsFamily, fontWeight = FontWeight.Bold, fontSize = 12.sp),
                                modifier = Modifier.padding(start = 8.dp),
                            )
                        }
                    }
                }
                Icon(
                    painterResource(actionIcon), null, tint = if (actionIcon == R.drawable.ic_circle_cancel) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(40.dp).clickable(onClick = onAction).padding(MaterialTheme.padding.small),
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.onScreenVisible()
    }

    override fun onPause() {
        super.onPause()
        viewModel.stopUpdating()
    }

    private fun showDeleteMediaDialog(title: String, type: MediaType) {
        customAlertDialog().apply {
            setTitle("Delete Downloads")
            setMessage(getString(R.string.clear_media_confirm, title))
            setPosButton(R.string.yes) {
                viewModel.deleteMedia(title, type)
            }
            setNegButton(R.string.no)
            show()
        }
    }

    companion object {
        const val EXTRA_INITIAL_TAB = "extra_initial_tab"
        const val TAB_NYAA = 3
    }
}

sealed class QueueItem {
    abstract val title: String
    abstract val subTitle: String
    abstract val type: String
    abstract val uniqueId: String
    abstract val isActive: Boolean
    abstract val mediaType: MediaType

    data class Anime(val task: AnimeDownloaderService.AnimeDownloadTask, override val isActive: Boolean) : QueueItem() {
        override val title: String get() = task.title
        override val subTitle: String get() = task.episode
        override val type: String get() = "Anime"
        override val uniqueId: String get() = task.getTaskName()
        override val mediaType: MediaType get() = MediaType.ANIME
    }

    data class Manga(val task: MangaDownloaderService.DownloadTask, override val isActive: Boolean) : QueueItem() {
        override val title: String get() = task.title
        override val subTitle: String get() = task.chapter
        override val type: String get() = "Manga"
        override val uniqueId: String get() = task.chapter
        override val mediaType: MediaType get() = MediaType.MANGA
    }

    data class Novel(val task: NovelDownloaderService.DownloadTask, override val isActive: Boolean) : QueueItem() {
        override val title: String get() = task.title
        override val subTitle: String get() = task.chapter
        override val type: String get() = "Novel"
        override val uniqueId: String get() = task.chapter
        override val mediaType: MediaType get() = MediaType.NOVEL
    }
}

sealed class DownloadsListItem {
    data class Header(val title: String) : DownloadsListItem()
    data class QueueItemWrapper(val queueItem: QueueItem, val progress: Int?) : DownloadsListItem()
    data class DownloadedMediaItem(
        val title: String,
        val type: MediaType,
        val count: Int,
        val sizeBytes: Long
    ) : DownloadsListItem()
    data class NyaaEntryItem(val entry: NyaaCacheEntry) : DownloadsListItem()
}
