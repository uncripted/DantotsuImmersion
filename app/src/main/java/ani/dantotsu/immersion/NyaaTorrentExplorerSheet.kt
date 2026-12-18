package ani.dantotsu.immersion

import android.content.Intent
import android.os.Bundle
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ani.dantotsu.R
import ani.dantotsu.addons.torrent.TorrentServerService
import ani.dantotsu.media.Media
import ani.dantotsu.parsers.NyaaRawsClient
import ani.dantotsu.parsers.NyaaTorrentItem
import ani.dantotsu.settings.DownloadQueueActivity
import ani.dantotsu.snackString
import ani.dantotsu.torrent.TorrentServerManager
import ani.dantotsu.ui.components.ComposeBottomSheetFragment
import ani.dantotsu.ui.components.SheetSurface
import ani.dantotsu.ui.theme.PoppinsFamily
import ani.dantotsu.util.SizeFormatter
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import eu.kanade.tachiyomi.data.torrentServer.model.Torrent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.Locale

private data class TreeLevelFrame(
    val label: String,
    val nodes: List<NyaaTreeNode>,
)

/**
 * Sleek SeAnime-style Nyaa Raws Torrent Explorer & File-Tree Browser.
 *
 * - Searches Nyaa Raws using Japanese native title first (with 1-tap Romaji/English pills).
 * - Inspects `.torrent` subfiles in <1s without downloading payload.
 * - Automatically peeks inside giant single-ZIP manga archives (fetching ONLY the ~2 MB ZIP
 *   Central Directory pieces) and supports multi-level nested `STORED` ZIP-inside-ZIP browsing,
 *   so users can read individual chapters without ever downloading the entire upload.
 * - Streams live progress directly into both this tree and Dantotsu's Downloads screen.
 */
class NyaaTorrentExplorerSheet : ComposeBottomSheetFragment() {

    override val opensOverImmersiveScreen: Boolean get() = true

    var boundMedia: Media? = null

    override fun onStart() {
        super.onStart()
        (dialog as? BottomSheetDialog)?.behavior?.apply {
            state = BottomSheetBehavior.STATE_EXPANDED
            skipCollapsed = true
        }
    }

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val cacheManager = remember(context) { NyaaCacheManager.getInstance(context) }
        val allCacheEntries by cacheManager.entriesFlow.collectAsState()

        val isAnime = arguments?.getBoolean(ARG_IS_ANIME, false) ?: false
        val mediaId = arguments?.getInt(ARG_MEDIA_ID, -1) ?: -1
        val mediaTitle = arguments?.getString(ARG_MEDIA_TITLE).orEmpty()
        val mediaNative = arguments?.getString(ARG_MEDIA_NATIVE).orEmpty().takeIf { it.isNotBlank() }
        val mediaRomaji = arguments?.getString(ARG_MEDIA_ROMAJI).orEmpty().takeIf { it.isNotBlank() }
        val mediaCover = arguments?.getString(ARG_MEDIA_COVER).orEmpty()

        val initialQuery = remember(mediaNative, mediaRomaji, mediaTitle) {
            (mediaNative ?: mediaRomaji ?: mediaTitle).trim()
        }

        // View 1 state (Search results)
        var searchQuery by remember { mutableStateOf(initialQuery) }
        var searching by remember { mutableStateOf(false) }
        var searchResults by remember { mutableStateOf<List<NyaaTorrentItem>>(emptyList()) }
        var searchError by remember { mutableStateOf<String?>(null) }

        // View 2 state (SeAnime tree + multi-level remote ZIP drill stack)
        var selectedTorrent by remember { mutableStateOf<NyaaTorrentItem?>(null) }
        var inspectedTorrent by remember { mutableStateOf<Torrent?>(null) }
        var treeStack by remember { mutableStateOf<List<TreeLevelFrame>>(emptyList()) }
        var inspecting by remember { mutableStateOf(false) }
        var inspectStatus by remember { mutableStateOf<String?>(null) }
        var inspectError by remember { mutableStateOf<String?>(null) }
        var expandedFolders by remember { mutableStateOf<Set<String>>(emptySet()) }
        var expandedCachedEntries by remember { mutableStateOf<Set<String>>(emptySet()) }
        var treeFilter by remember { mutableStateOf("") }
        var pendingAutoOpenId by remember { mutableStateOf<String?>(null) }
        var streamingBusyKey by remember { mutableStateOf<String?>(null) }

        val entriesById = remember(allCacheEntries) { allCacheEntries.associateBy { it.id } }
        val currentNodes = treeStack.lastOrNull()?.nodes ?: emptyList()

        fun autoExpandFor(nodes: List<NyaaTreeNode>): Set<String> {
            val topFolders = nodes.filterIsInstance<NyaaTreeNode.Folder>()
            return if (topFolders.size in 1..2) topFolders.map { it.key }.toSet() else emptySet()
        }

        fun runSearch(query: String, allowFallbackToRomaji: Boolean = false) {
            val q = query.trim()
            if (q.isEmpty()) return
            scope.launch {
                searching = true
                searchError = null
                val found = withContext(Dispatchers.IO) {
                    var res = if (isAnime) {
                        NyaaRawsClient.searchAnimeRaw(q, limit = 30)
                    } else {
                        NyaaRawsClient.searchMangaRaw(q, limit = 30)
                    }
                    if (res.isEmpty() && allowFallbackToRomaji && !mediaRomaji.isNullOrBlank() && mediaRomaji != q) {
                        res = if (isAnime) {
                            NyaaRawsClient.searchAnimeRaw(mediaRomaji, limit = 30)
                        } else {
                            NyaaRawsClient.searchMangaRaw(mediaRomaji, limit = 30)
                        }
                    }
                    res
                }
                searchResults = found
                if (found.isEmpty()) {
                    searchError = context.getString(R.string.nyaa_explorer_no_results)
                }
                searching = false
            }
        }

        fun peekRemoteZipFile(
            torrentItem: NyaaTorrentItem,
            resolvedHash: String,
            resolvedTorrentUrl: String,
            fileIndex: Int,
            label: String,
            pushOnStack: Boolean,
        ) {
            inspecting = true
            inspectStatus = context.getString(R.string.nyaa_explorer_peeking_zip, label)
            inspectError = null

            scope.launch {
                val entries = TorrentZipInspector.inspectRemoteZipEntries(
                    torrentManager = Injekt.get<TorrentServerManager>(),
                    torrentUrl = resolvedTorrentUrl,
                    infoHash = resolvedHash,
                    fileIndex = fileIndex,
                    title = torrentItem.title,
                    fallbackMagnet = torrentItem.magnetUrl,
                    timeoutMs = 60_000L,
                    onStatus = { msg -> scope.launch(Dispatchers.Main) { inspectStatus = msg } },
                )
                inspecting = false
                inspectStatus = null

                if (entries.isNullOrEmpty()) {
                    snackString(
                        context.getString(
                            if (pushOnStack) R.string.nyaa_explorer_zip_peek_failed
                            else R.string.nyaa_explorer_zip_peek_fallback
                        )
                    )
                    return@launch
                }

                val subTree = NyaaTorrentTreeBuilder.buildZipSubTree(fileIndex, entries)
                if (subTree.isEmpty()) {
                    snackString(context.getString(R.string.nyaa_explorer_no_readable_files))
                    return@launch
                }
                val newFrame = TreeLevelFrame(label = label, nodes = subTree)
                treeStack = if (pushOnStack) treeStack + newFrame else listOf(newFrame)
                treeFilter = ""
                expandedFolders = autoExpandFor(subTree)
            }
        }

        fun peekNestedStoredZip(
            torrentItem: NyaaTorrentItem,
            resolvedHash: String,
            resolvedTorrentUrl: String,
            slice: NyaaTreeNode.ZipSliceArchive,
        ) {
            inspecting = true
            inspectStatus = context.getString(R.string.nyaa_explorer_peeking_zip, slice.name)
            inspectError = null

            scope.launch {
                val entries = TorrentZipInspector.inspectNestedStoredZip(
                    torrentManager = Injekt.get<TorrentServerManager>(),
                    torrentUrl = resolvedTorrentUrl,
                    infoHash = resolvedHash,
                    fileIndex = slice.parentFileIndex,
                    parentEntry = slice.entry,
                    title = torrentItem.title,
                    fallbackMagnet = torrentItem.magnetUrl,
                    timeoutMs = 60_000L,
                    onStatus = { msg -> scope.launch(Dispatchers.Main) { inspectStatus = msg } },
                )
                inspecting = false
                inspectStatus = null

                if (entries.isNullOrEmpty()) {
                    snackString(context.getString(R.string.nyaa_explorer_zip_peek_failed))
                    return@launch
                }

                val subTree = NyaaTorrentTreeBuilder.buildZipSubTree(slice.parentFileIndex, entries)
                if (subTree.isEmpty()) {
                    snackString(context.getString(R.string.nyaa_explorer_no_readable_files))
                    return@launch
                }
                treeStack = treeStack + TreeLevelFrame(label = slice.name, nodes = subTree)
                treeFilter = ""
                expandedFolders = autoExpandFor(subTree)
            }
        }

        fun openTorrentTree(item: NyaaTorrentItem) {
            selectedTorrent = item
            inspectedTorrent = null
            treeStack = emptyList()
            inspectError = null
            inspectStatus = context.getString(R.string.nyaa_explorer_inspecting)
            treeFilter = ""
            expandedFolders = emptySet()
            inspecting = true

            scope.launch {
                val resolved = withContext(Dispatchers.IO) {
                    val tm = Injekt.get<TorrentServerManager>()
                    val primaryUrl = item.torrentLink.takeIf { it.startsWith("http", ignoreCase = true) }
                        ?: item.magnetUrl
                    withTimeoutOrNull(20_000L) {
                        tm.inspectTorrentFiles(
                            url = primaryUrl,
                            title = item.title,
                            fallbackMagnet = item.magnetUrl,
                        )
                    }
                }
                if (resolved == null || resolved.file_stats.isNullOrEmpty()) {
                    inspecting = false
                    inspectStatus = null
                    inspectError = context.getString(R.string.nyaa_explorer_inspect_failed)
                    return@launch
                }
                inspectedTorrent = resolved
                val built = NyaaTorrentTreeBuilder.buildTree(resolved.file_stats ?: emptyList(), isAnime)
                treeStack = listOf(TreeLevelFrame(label = "Files", nodes = built))
                expandedFolders = autoExpandFor(built)

                // Single giant .zip/.cbz pack (> 80 MB): auto-peek Central Directory (~2 MB) so user
                // sees every volume/chapter immediately without downloading the full archive!
                val singleGiantZip = if (!isAnime && built.size == 1) {
                    (built[0] as? NyaaTreeNode.ArchiveFile)?.takeIf {
                        NyaaTorrentTreeBuilder.isZipInspectable(it.extension) && it.sizeBytes > 80L * 1024L * 1024L
                    }
                } else null

                if (singleGiantZip != null) {
                    val resolvedHash = (resolved.hash ?: item.infoHash).uppercase(Locale.US)
                    val resolvedUrl = item.torrentLink.takeIf { it.startsWith("http", ignoreCase = true) }
                        ?: item.magnetUrl
                    peekRemoteZipFile(
                        torrentItem = item,
                        resolvedHash = resolvedHash,
                        resolvedTorrentUrl = resolvedUrl,
                        fileIndex = singleGiantZip.fileIndex,
                        label = singleGiantZip.name,
                        pushOnStack = false,
                    )
                } else {
                    inspecting = false
                    inspectStatus = null
                }
            }
        }

        // Auto-open chapter IMMEDIATELY as soon as Page 1 is ready (sequential streaming) or full cache completes
        LaunchedEffect(allCacheEntries, pendingAutoOpenId) {
            val targetId = pendingAutoOpenId ?: return@LaunchedEffect
            val entry = entriesById[targetId] ?: return@LaunchedEffect
            if (entry.isReadableNow) {
                pendingAutoOpenId = null
                if (entry.isAnime) {
                    NyaaMediaLauncher.openAnimeVideo(
                        context = context,
                        playbackUrlOrPath = entry.localPath,
                        episodeTitle = entry.itemTitle,
                        serverLabel = "Nyaa RAW (Cached)",
                        existingMedia = boundMedia,
                        fallbackMediaId = entry.mediaId,
                        fallbackMediaTitle = entry.mediaTitle,
                        fallbackNativeTitle = entry.mediaNativeTitle,
                        fallbackCover = entry.mediaCover,
                    )
                } else if (entry.state == NyaaDownloadState.STREAMING) {
                    NyaaMediaLauncher.openStreamingManga(context, entry, boundMedia)
                } else if (entry.subChapters.size > 1) {
                    expandedCachedEntries = expandedCachedEntries + entry.id
                    snackString(context.getString(R.string.nyaa_explorer_volume_split_ready, entry.subChapters.size))
                } else {
                    NyaaMediaLauncher.openCachedManga(context, entry, 0, boundMedia)
                }
            } else if (entry.state == NyaaDownloadState.FAILED || entry.state == NyaaDownloadState.CANCELLED) {
                pendingAutoOpenId = null
            }
        }

        LaunchedEffect(initialQuery) {
            if (initialQuery.isNotBlank() && searchResults.isEmpty()) {
                runSearch(initialQuery, allowFallbackToRomaji = true)
            }
        }

        val activeDownloadsCount = remember(allCacheEntries) { allCacheEntries.count { it.isActive } }
        val cachedCount = remember(allCacheEntries) { allCacheEntries.count { it.state == NyaaDownloadState.CACHED } }

        SheetSurface {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.85f)
                    .padding(horizontal = 16.dp, vertical = 4.dp),
            ) {
                // ─── SLEEK HEADER ────────────────────────────────────────────────
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (selectedTorrent != null) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f))
                                .clickable {
                                    if (treeStack.size > 1) {
                                        treeStack = treeStack.dropLast(1)
                                        treeFilter = ""
                                    } else {
                                        selectedTorrent = null
                                        inspectedTorrent = null
                                        treeStack = emptyList()
                                        inspectError = null
                                        inspectStatus = null
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                painterResource(R.drawable.ic_round_arrow_back_ios_new_24),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    } else {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(RoundedCornerShape(11.dp))
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                painterResource(R.drawable.ic_round_magnet_24),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(19.dp),
                            )
                        }
                    }

                    Spacer(Modifier.width(10.dp))

                    Column(Modifier.weight(1f)) {
                        Text(
                            text = if (selectedTorrent == null) {
                                stringResource(R.string.nyaa_explorer_title)
                            } else {
                                stringResource(R.string.nyaa_explorer_tree_title)
                            },
                            color = MaterialTheme.colorScheme.onSurface,
                            style = TextStyle(fontFamily = PoppinsFamily, fontWeight = FontWeight.Bold, fontSize = 16.sp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = if (activeDownloadsCount > 0) {
                                stringResource(R.string.nyaa_explorer_subtitle_active, activeDownloadsCount, cachedCount)
                            } else {
                                stringResource(
                                    if (isAnime) R.string.nyaa_explorer_subtitle_anime
                                    else R.string.nyaa_explorer_subtitle_manga
                                )
                            },
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = TextStyle(fontFamily = PoppinsFamily, fontSize = 11.sp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    // Sleek compact Downloads button with live badge count
                    Surface(
                        color = if (activeDownloadsCount > 0) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)
                        },
                        shape = CircleShape,
                        modifier = Modifier
                            .height(34.dp)
                            .clip(CircleShape)
                            .clickable {
                                val intent = Intent(context, DownloadQueueActivity::class.java).apply {
                                    putExtra(DownloadQueueActivity.EXTRA_INITIAL_TAB, DownloadQueueActivity.TAB_NYAA)
                                }
                                context.startActivity(intent)
                            },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                painterResource(R.drawable.ic_download_24),
                                contentDescription = null,
                                tint = if (activeDownloadsCount > 0) MaterialTheme.colorScheme.onPrimaryContainer
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp),
                            )
                            val badgeNum = if (activeDownloadsCount > 0) activeDownloadsCount else cachedCount
                            if (badgeNum > 0) {
                                Text(
                                    text = badgeNum.toString(),
                                    color = if (activeDownloadsCount > 0) MaterialTheme.colorScheme.onPrimaryContainer
                                    else MaterialTheme.colorScheme.primary,
                                    style = TextStyle(fontFamily = PoppinsFamily, fontWeight = FontWeight.Bold, fontSize = 11.sp),
                                )
                            }
                        }
                    }

                    Spacer(Modifier.width(6.dp))

                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                            .clickable { dismissAllowingStateLoss() },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_round_close_24),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(17.dp),
                        )
                    }
                }

                // ─── ANIMATED CONTENT: SEARCH LIST ⇄ SEANIME FILE TREE ───────────
                AnimatedContent(
                    targetState = selectedTorrent != null,
                    transitionSpec = {
                        if (targetState) {
                            (slideInHorizontally { it / 5 } + fadeIn()) togetherWith (slideOutHorizontally { -it / 5 } + fadeOut())
                        } else {
                            (slideInHorizontally { -it / 5 } + fadeIn()) togetherWith (slideOutHorizontally { it / 5 } + fadeOut())
                        }
                    },
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    label = "nyaa_explorer_page",
                ) { inTreeView ->
                    if (!inTreeView) {
                        Column(Modifier.fillMaxWidth().fillMaxHeight()) {
                            // Sleek pill-shaped tonal search bar
                            SleekSearchPill(
                                value = searchQuery,
                                onValueChange = { searchQuery = it },
                                placeholder = stringResource(R.string.nyaa_explorer_search_hint),
                                onSubmit = { runSearch(searchQuery) },
                            )

                            val quickTitles = remember(mediaNative, mediaRomaji, mediaTitle) {
                                listOfNotNull(mediaNative, mediaRomaji, mediaTitle.takeIf { it.isNotBlank() }).distinct()
                            }
                            if (quickTitles.size > 1) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState())
                                        .padding(top = 8.dp, bottom = 4.dp),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    quickTitles.forEach { candidate ->
                                        val isSelected = searchQuery.equals(candidate, ignoreCase = true)
                                        Surface(
                                            color = if (isSelected) MaterialTheme.colorScheme.primaryContainer
                                            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                            shape = RoundedCornerShape(16.dp),
                                            modifier = Modifier
                                                .height(28.dp)
                                                .clip(RoundedCornerShape(16.dp))
                                                .clickable {
                                                    searchQuery = candidate
                                                    runSearch(candidate)
                                                },
                                        ) {
                                            Box(
                                                modifier = Modifier.padding(horizontal = 11.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Text(
                                                    text = candidate,
                                                    color = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer
                                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                                    style = TextStyle(
                                                        fontFamily = PoppinsFamily,
                                                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                                        fontSize = 11.sp,
                                                    ),
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            Spacer(Modifier.height(8.dp))

                            when {
                                searching -> {
                                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                            CircularProgressIndicator(Modifier.size(32.dp), strokeWidth = 2.5.dp)
                                            Spacer(Modifier.height(10.dp))
                                            Text(
                                                stringResource(R.string.nyaa_explorer_searching),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                style = TextStyle(fontFamily = PoppinsFamily, fontSize = 12.sp),
                                            )
                                        }
                                    }
                                }
                                searchResults.isEmpty() -> {
                                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                            Text(
                                                searchError ?: stringResource(R.string.nyaa_explorer_no_results),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                style = TextStyle(fontFamily = PoppinsFamily, fontSize = 13.sp),
                                            )
                                            Spacer(Modifier.height(10.dp))
                                            OutlinedButton(
                                                onClick = { runSearch(searchQuery) },
                                                shape = RoundedCornerShape(12.dp),
                                            ) {
                                                Text(stringResource(R.string.refresh))
                                            }
                                        }
                                    }
                                }
                                else -> {
                                    LazyColumn(
                                        modifier = Modifier.fillMaxWidth().weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                        contentPadding = PaddingValues(bottom = 20.dp),
                                    ) {
                                        items(searchResults, key = { it.infoHash.ifBlank { it.title } }) { item ->
                                            val torrentEntries = allCacheEntries.filter {
                                                it.infoHash.isNotBlank() && it.infoHash.equals(item.infoHash, ignoreCase = true)
                                            }
                                            TorrentResultCard(
                                                item = item,
                                                cachedCount = torrentEntries.count { it.state == NyaaDownloadState.CACHED },
                                                activeCount = torrentEntries.count { it.isActive },
                                                onClick = { openTorrentTree(item) },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        val currentTorrentItem = selectedTorrent ?: return@AnimatedContent
                        val resolvedHash = (inspectedTorrent?.hash ?: currentTorrentItem.infoHash).uppercase(Locale.US)
                        val resolvedTorrentUrl = currentTorrentItem.torrentLink
                            .takeIf { it.startsWith("http", ignoreCase = true) }
                            ?: currentTorrentItem.magnetUrl

                        Column(Modifier.fillMaxWidth().fillMaxHeight()) {
                            // Sleek Torrent Context Banner + Interactive Breadcrumbs
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                                shape = RoundedCornerShape(14.dp),
                                border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                                    Text(
                                        text = currentTorrentItem.title,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        style = TextStyle(fontFamily = PoppinsFamily, fontWeight = FontWeight.SemiBold, fontSize = 12.5.sp),
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Spacer(Modifier.height(6.dp))
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        MetaPill(if (currentTorrentItem.isRawCategory) "RAW" else "JP", highlighted = true)
                                        SeederPill(currentTorrentItem.seeders)
                                        val totalBytes = inspectedTorrent?.torrent_size ?: 0L
                                        val sizeText = if (totalBytes > 0L) SizeFormatter.formatBytes(totalBytes) else currentTorrentItem.size
                                        if (sizeText.isNotBlank()) MetaPill(sizeText, highlighted = false)
                                        Spacer(Modifier.weight(1f))
                                        if (currentNodes.any { it is NyaaTreeNode.Folder }) {
                                            val allFolderKeys = remember(currentNodes) { collectAllFolderKeys(currentNodes) }
                                            val allExpanded = allFolderKeys.isNotEmpty() && allFolderKeys.all { it in expandedFolders }
                                            Text(
                                                text = stringResource(
                                                    if (allExpanded) R.string.nyaa_explorer_collapse_all
                                                    else R.string.nyaa_explorer_expand_all
                                                ),
                                                color = MaterialTheme.colorScheme.primary,
                                                style = TextStyle(fontFamily = PoppinsFamily, fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(6.dp))
                                                    .clickable { expandedFolders = if (allExpanded) emptySet() else allFolderKeys }
                                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                                            )
                                        }
                                    }

                                    // Interactive breadcrumb strip when inside nested ZIPs
                                    if (treeStack.size > 1 || (treeStack.size == 1 && treeStack[0].label != "Files")) {
                                        Spacer(Modifier.height(6.dp))
                                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .horizontalScroll(rememberScrollState())
                                                .padding(top = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            treeStack.forEachIndexed { idx, frame ->
                                                val isLast = idx == treeStack.lastIndex
                                                if (idx > 0) {
                                                    Text(
                                                        "›",
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        fontSize = 12.sp,
                                                    )
                                                }
                                                Text(
                                                    text = frame.label,
                                                    color = if (isLast) MaterialTheme.colorScheme.primary
                                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                                    style = TextStyle(
                                                        fontFamily = PoppinsFamily,
                                                        fontWeight = if (isLast) FontWeight.SemiBold else FontWeight.Normal,
                                                        fontSize = 11.sp,
                                                    ),
                                                    maxLines = 1,
                                                    modifier = Modifier
                                                        .clip(RoundedCornerShape(6.dp))
                                                        .clickable(enabled = !isLast) {
                                                            treeStack = treeStack.take(idx + 1)
                                                            treeFilter = ""
                                                        }
                                                        .padding(horizontal = 4.dp, vertical = 1.dp),
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            if (!inspecting && currentNodes.isNotEmpty() && countTotalNodes(currentNodes) > 6) {
                                Spacer(Modifier.height(8.dp))
                                SleekSearchPill(
                                    value = treeFilter,
                                    onValueChange = { treeFilter = it },
                                    placeholder = stringResource(R.string.nyaa_explorer_filter_hint),
                                    onSubmit = {},
                                    compact = true,
                                )
                            }

                            Spacer(Modifier.height(8.dp))

                            when {
                                inspecting -> {
                                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                                        Column(
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            modifier = Modifier.padding(horizontal = 24.dp),
                                        ) {
                                            CircularProgressIndicator(Modifier.size(32.dp), strokeWidth = 2.5.dp)
                                            Spacer(Modifier.height(12.dp))
                                            Text(
                                                text = inspectStatus ?: stringResource(R.string.nyaa_explorer_inspecting),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                style = TextStyle(fontFamily = PoppinsFamily, fontSize = 12.sp),
                                            )
                                        }
                                    }
                                }
                                inspectError != null -> {
                                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                            Text(
                                                inspectError!!,
                                                color = MaterialTheme.colorScheme.error,
                                                style = TextStyle(fontFamily = PoppinsFamily, fontSize = 13.sp),
                                            )
                                            Spacer(Modifier.height(10.dp))
                                            OutlinedButton(
                                                onClick = { openTorrentTree(currentTorrentItem) },
                                                shape = RoundedCornerShape(12.dp),
                                            ) {
                                                Text(stringResource(R.string.nyaa_explorer_retry))
                                            }
                                        }
                                    }
                                }
                                currentNodes.isEmpty() -> {
                                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                                        Text(
                                            stringResource(R.string.nyaa_explorer_no_readable_files),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            style = TextStyle(fontFamily = PoppinsFamily, fontSize = 13.sp),
                                        )
                                    }
                                }
                                else -> {
                                    val filteredRoots = remember(currentNodes, treeFilter) {
                                        if (treeFilter.isBlank()) currentNodes else filterTree(currentNodes, treeFilter.trim())
                                    }
                                    val effectiveExpanded = remember(filteredRoots, expandedFolders, treeFilter) {
                                        if (treeFilter.isNotBlank()) collectAllFolderKeys(filteredRoots) else expandedFolders
                                    }
                                    val flatRows = remember(filteredRoots, effectiveExpanded) {
                                        NyaaTorrentTreeBuilder.flatten(filteredRoots, effectiveExpanded)
                                    }

                                    LazyColumn(
                                        modifier = Modifier.fillMaxWidth().weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                        contentPadding = PaddingValues(bottom = 24.dp),
                                    ) {
                                        items(flatRows, key = { it.node.key }) { row ->
                                            when (val node = row.node) {
                                                is NyaaTreeNode.Folder -> {
                                                    FolderTreeRow(
                                                        folder = node,
                                                        depth = row.depth,
                                                        expanded = row.isExpanded,
                                                        onToggle = {
                                                            expandedFolders = if (node.key in expandedFolders) {
                                                                expandedFolders - node.key
                                                            } else {
                                                                expandedFolders + node.key
                                                            }
                                                        },
                                                    )
                                                }
                                                is NyaaTreeNode.ArchiveFile -> {
                                                    val entryId = cacheManager.makeEntryId(resolvedHash, node.key)
                                                    val entry = entriesById[entryId]
                                                    val canPeekZip = NyaaTorrentTreeBuilder.isZipInspectable(node.extension) &&
                                                        node.sizeBytes > 15L * 1024L * 1024L
                                                    MangaLeafTreeRow(
                                                        title = node.name,
                                                        badge = node.extension,
                                                        sizeBytes = node.sizeBytes,
                                                        depth = row.depth,
                                                        entry = entry,
                                                        subChaptersExpanded = entryId in expandedCachedEntries,
                                                        onPeekContents = if (canPeekZip && entry?.isActive != true) {
                                                            {
                                                                peekRemoteZipFile(
                                                                    torrentItem = currentTorrentItem,
                                                                    resolvedHash = resolvedHash,
                                                                    resolvedTorrentUrl = resolvedTorrentUrl,
                                                                    fileIndex = node.fileIndex,
                                                                    label = node.name,
                                                                    pushOnStack = true,
                                                                )
                                                            }
                                                        } else null,
                                                        onToggleSubChapters = {
                                                            expandedCachedEntries = toggleSet(expandedCachedEntries, entryId)
                                                        },
                                                        onPrimaryAction = {
                                                            if (entry != null && entry.state == NyaaDownloadState.CACHED) {
                                                                if (entry.subChapters.size > 1) {
                                                                    expandedCachedEntries = toggleSet(expandedCachedEntries, entryId)
                                                                } else {
                                                                    NyaaMediaLauncher.openCachedManga(context, entry, 0, boundMedia)
                                                                }
                                                            } else {
                                                                val started = cacheManager.enqueueDownload(
                                                                    infoHash = resolvedHash,
                                                                    torrentUrl = resolvedTorrentUrl,
                                                                    magnetUrl = currentTorrentItem.magnetUrl,
                                                                    torrentTitle = currentTorrentItem.title,
                                                                    mediaId = mediaId,
                                                                    mediaTitle = mediaTitle.ifBlank { currentTorrentItem.title },
                                                                    mediaNativeTitle = mediaNative,
                                                                    mediaCover = mediaCover,
                                                                    itemTitle = node.name,
                                                                    selectionKey = node.key,
                                                                    isAnime = false,
                                                                    kind = NyaaItemKind.MANGA_ARCHIVE,
                                                                    fileIndices = listOf(node.fileIndex),
                                                                    expectedBytes = node.sizeBytes,
                                                                )
                                                                pendingAutoOpenId = started.id
                                                            }
                                                        },
                                                        onOpenSubChapter = { subIdx ->
                                                            if (entry != null) NyaaMediaLauncher.openCachedManga(context, entry, subIdx, boundMedia)
                                                        },
                                                        onCancel = { cacheManager.cancel(entryId) },
                                                        onRetry = {
                                                            pendingAutoOpenId = entryId
                                                            cacheManager.retry(entryId)
                                                        },
                                                        onTogglePin = { cacheManager.togglePin(entryId) },
                                                        onDelete = { cacheManager.delete(entryId) },
                                                    )
                                                }
                                                is NyaaTreeNode.ZipSliceArchive -> {
                                                    val entryId = cacheManager.makeEntryId(resolvedHash, node.key)
                                                    val entry = entriesById[entryId]
                                                    // Nested STORED .zip/.cbz inside a giant ZIP can also be peeked without downloading!
                                                    val canPeekNested = NyaaTorrentTreeBuilder.isZipInspectable(node.extension) &&
                                                        node.entry.compressionMethod == 0 &&
                                                        node.sizeBytes > 15L * 1024L * 1024L
                                                    MangaLeafTreeRow(
                                                        title = node.name,
                                                        badge = node.extension,
                                                        sizeBytes = node.sizeBytes,
                                                        depth = row.depth,
                                                        entry = entry,
                                                        subChaptersExpanded = entryId in expandedCachedEntries,
                                                        onPeekContents = if (canPeekNested && entry?.isActive != true) {
                                                            {
                                                                peekNestedStoredZip(
                                                                    torrentItem = currentTorrentItem,
                                                                    resolvedHash = resolvedHash,
                                                                    resolvedTorrentUrl = resolvedTorrentUrl,
                                                                    slice = node,
                                                                )
                                                            }
                                                        } else null,
                                                        onToggleSubChapters = {
                                                            expandedCachedEntries = toggleSet(expandedCachedEntries, entryId)
                                                        },
                                                        onPrimaryAction = {
                                                            if (entry != null && entry.state == NyaaDownloadState.CACHED) {
                                                                if (entry.subChapters.size > 1) {
                                                                    expandedCachedEntries = toggleSet(expandedCachedEntries, entryId)
                                                                } else {
                                                                    NyaaMediaLauncher.openCachedManga(context, entry, 0, boundMedia)
                                                                }
                                                            } else {
                                                                val started = cacheManager.enqueueZipSliceDownload(
                                                                    infoHash = resolvedHash,
                                                                    torrentUrl = resolvedTorrentUrl,
                                                                    magnetUrl = currentTorrentItem.magnetUrl,
                                                                    torrentTitle = currentTorrentItem.title,
                                                                    mediaId = mediaId,
                                                                    mediaTitle = mediaTitle.ifBlank { currentTorrentItem.title },
                                                                    mediaNativeTitle = mediaNative,
                                                                    mediaCover = mediaCover,
                                                                    itemTitle = node.name,
                                                                    selectionKey = node.key,
                                                                    parentFileIndex = node.parentFileIndex,
                                                                    remoteEntries = listOf(node.entry),
                                                                    expectedBytes = node.sizeBytes,
                                                                )
                                                                pendingAutoOpenId = started.id
                                                            }
                                                        },
                                                        onOpenSubChapter = { subIdx ->
                                                            if (entry != null) NyaaMediaLauncher.openCachedManga(context, entry, subIdx, boundMedia)
                                                        },
                                                        onCancel = { cacheManager.cancel(entryId) },
                                                        onRetry = {
                                                            pendingAutoOpenId = entryId
                                                            cacheManager.retry(entryId)
                                                        },
                                                        onTogglePin = { cacheManager.togglePin(entryId) },
                                                        onDelete = { cacheManager.delete(entryId) },
                                                    )
                                                }
                                                is NyaaTreeNode.ZipSliceImageFolder -> {
                                                    val entryId = cacheManager.makeEntryId(resolvedHash, node.key)
                                                    val entry = entriesById[entryId]
                                                    MangaLeafTreeRow(
                                                        title = node.name,
                                                        badge = "${node.pageCount}p",
                                                        sizeBytes = node.sizeBytes,
                                                        depth = row.depth,
                                                        entry = entry,
                                                        subChaptersExpanded = false,
                                                        onPeekContents = null,
                                                        onToggleSubChapters = {},
                                                        onPrimaryAction = {
                                                            if (entry != null && entry.state == NyaaDownloadState.CACHED) {
                                                                NyaaMediaLauncher.openCachedManga(context, entry, 0, boundMedia)
                                                            } else if (entry != null && entry.state == NyaaDownloadState.STREAMING && entry.readyPages > 0) {
                                                                NyaaMediaLauncher.openStreamingManga(context, entry, boundMedia)
                                                            } else {
                                                                val started = cacheManager.enqueueZipSliceDownload(
                                                                    infoHash = resolvedHash,
                                                                    torrentUrl = resolvedTorrentUrl,
                                                                    magnetUrl = currentTorrentItem.magnetUrl,
                                                                    torrentTitle = currentTorrentItem.title,
                                                                    mediaId = mediaId,
                                                                    mediaTitle = mediaTitle.ifBlank { currentTorrentItem.title },
                                                                    mediaNativeTitle = mediaNative,
                                                                    mediaCover = mediaCover,
                                                                    itemTitle = node.name,
                                                                    selectionKey = node.key,
                                                                    parentFileIndex = node.parentFileIndex,
                                                                    remoteEntries = node.entries,
                                                                    expectedBytes = node.sizeBytes,
                                                                )
                                                                pendingAutoOpenId = started.id
                                                            }
                                                        },
                                                        onOpenSubChapter = {},
                                                        onCancel = { cacheManager.cancel(entryId) },
                                                        onRetry = {
                                                            pendingAutoOpenId = entryId
                                                            cacheManager.retry(entryId)
                                                        },
                                                        onTogglePin = { cacheManager.togglePin(entryId) },
                                                        onDelete = { cacheManager.delete(entryId) },
                                                    )
                                                }
                                                is NyaaTreeNode.ImageFolder -> {
                                                    val entryId = cacheManager.makeEntryId(resolvedHash, node.key)
                                                    val entry = entriesById[entryId]
                                                    MangaLeafTreeRow(
                                                        title = node.name,
                                                        badge = "${node.pageCount}p",
                                                        sizeBytes = node.sizeBytes,
                                                        depth = row.depth,
                                                        entry = entry,
                                                        subChaptersExpanded = false,
                                                        onPeekContents = null,
                                                        onToggleSubChapters = {},
                                                        onPrimaryAction = {
                                                            if (entry != null && entry.state == NyaaDownloadState.CACHED) {
                                                                NyaaMediaLauncher.openCachedManga(context, entry, 0, boundMedia)
                                                            } else if (entry != null && entry.state == NyaaDownloadState.STREAMING && entry.readyPages > 0) {
                                                                NyaaMediaLauncher.openStreamingManga(context, entry, boundMedia)
                                                            } else {
                                                                val started = cacheManager.enqueueDownload(
                                                                    infoHash = resolvedHash,
                                                                    torrentUrl = resolvedTorrentUrl,
                                                                    magnetUrl = currentTorrentItem.magnetUrl,
                                                                    torrentTitle = currentTorrentItem.title,
                                                                    mediaId = mediaId,
                                                                    mediaTitle = mediaTitle.ifBlank { currentTorrentItem.title },
                                                                    mediaNativeTitle = mediaNative,
                                                                    mediaCover = mediaCover,
                                                                    itemTitle = node.name,
                                                                    selectionKey = node.key,
                                                                    isAnime = false,
                                                                    kind = NyaaItemKind.MANGA_IMAGE_FOLDER,
                                                                    fileIndices = node.fileIndices,
                                                                    expectedBytes = node.sizeBytes,
                                                                )
                                                                pendingAutoOpenId = started.id
                                                            }
                                                        },
                                                        onOpenSubChapter = {},
                                                        onCancel = { cacheManager.cancel(entryId) },
                                                        onRetry = {
                                                            pendingAutoOpenId = entryId
                                                            cacheManager.retry(entryId)
                                                        },
                                                        onTogglePin = { cacheManager.togglePin(entryId) },
                                                        onDelete = { cacheManager.delete(entryId) },
                                                    )
                                                }
                                                is NyaaTreeNode.VideoFile -> {
                                                    val entryId = cacheManager.makeEntryId(resolvedHash, node.key)
                                                    val entry = entriesById[entryId]
                                                    AnimeVideoTreeRow(
                                                        video = node,
                                                        depth = row.depth,
                                                        entry = entry,
                                                        isPreparingStream = streamingBusyKey == node.key,
                                                        onStreamNow = {
                                                            if (entry != null && entry.state == NyaaDownloadState.CACHED) {
                                                                NyaaMediaLauncher.openAnimeVideo(
                                                                    context = context,
                                                                    playbackUrlOrPath = entry.localPath,
                                                                    episodeTitle = node.name,
                                                                    serverLabel = "Nyaa RAW (Cached)",
                                                                    existingMedia = boundMedia,
                                                                    fallbackMediaId = mediaId,
                                                                    fallbackMediaTitle = mediaTitle.ifBlank { currentTorrentItem.title },
                                                                    fallbackNativeTitle = mediaNative,
                                                                    fallbackCover = mediaCover,
                                                                )
                                                                return@AnimeVideoTreeRow
                                                            }
                                                            streamingBusyKey = node.key
                                                            scope.launch {
                                                                val streamUrl = withContext(Dispatchers.IO) {
                                                                    try {
                                                                        TorrentServerService.start()
                                                                        val tm = Injekt.get<TorrentServerManager>()
                                                                        tm.start()
                                                                        val handle = tm.ensureSelectiveDownload(
                                                                            url = resolvedTorrentUrl,
                                                                            infoHash = resolvedHash,
                                                                            fileIndices = setOf(node.fileIndex),
                                                                            title = currentTorrentItem.title,
                                                                            fallbackMagnet = currentTorrentItem.magnetUrl,
                                                                        ) ?: return@withContext null
                                                                        val realHash = handle.infoHash().toHex().uppercase(Locale.US)
                                                                        tm.activeTorrentHash = realHash
                                                                        tm.prebuffer(realHash, node.fileIndex)
                                                                        tm.getLink(realHash, node.fileIndex)
                                                                    } catch (_: Exception) {
                                                                        null
                                                                    }
                                                                }
                                                                streamingBusyKey = null
                                                                if (streamUrl != null) {
                                                                    NyaaMediaLauncher.openAnimeVideo(
                                                                        context = context,
                                                                        playbackUrlOrPath = streamUrl,
                                                                        episodeTitle = node.name,
                                                                        serverLabel = "Nyaa RAW Stream",
                                                                        existingMedia = boundMedia,
                                                                        fallbackMediaId = mediaId,
                                                                        fallbackMediaTitle = mediaTitle.ifBlank { currentTorrentItem.title },
                                                                        fallbackNativeTitle = mediaNative,
                                                                        fallbackCover = mediaCover,
                                                                    )
                                                                } else {
                                                                    snackString(context.getString(R.string.nyaa_explorer_stream_failed))
                                                                }
                                                            }
                                                        },
                                                        onDownloadAndCache = {
                                                            cacheManager.enqueueDownload(
                                                                infoHash = resolvedHash,
                                                                torrentUrl = resolvedTorrentUrl,
                                                                magnetUrl = currentTorrentItem.magnetUrl,
                                                                torrentTitle = currentTorrentItem.title,
                                                                mediaId = mediaId,
                                                                mediaTitle = mediaTitle.ifBlank { currentTorrentItem.title },
                                                                mediaNativeTitle = mediaNative,
                                                                mediaCover = mediaCover,
                                                                itemTitle = node.name,
                                                                selectionKey = node.key,
                                                                isAnime = true,
                                                                kind = NyaaItemKind.ANIME_VIDEO,
                                                                fileIndices = listOf(node.fileIndex),
                                                                expectedBytes = node.sizeBytes,
                                                            )
                                                        },
                                                        onCancel = { cacheManager.cancel(entryId) },
                                                        onDelete = { cacheManager.delete(entryId) },
                                                        onTogglePin = { cacheManager.togglePin(entryId) },
                                                    )
                                                }
                                                is NyaaTreeNode.UnsupportedFile -> {
                                                    UnsupportedTreeRow(
                                                        file = node,
                                                        depth = row.depth,
                                                        onClick = {
                                                            snackString(context.getString(R.string.nyaa_explorer_unsupported_hint, node.extension))
                                                        },
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun SleekSearchPill(
        value: String,
        onValueChange: (String) -> Unit,
        placeholder: String,
        onSubmit: () -> Unit,
        compact: Boolean = false,
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
            shape = RoundedCornerShape(22.dp),
            border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
            modifier = Modifier.fillMaxWidth().height(if (compact) 40.dp else 44.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    painterResource(R.drawable.ic_round_search_24),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(10.dp))
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (value.isEmpty()) {
                        Text(
                            text = placeholder,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                            style = TextStyle(fontFamily = PoppinsFamily, fontSize = if (compact) 12.sp else 13.sp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BasicTextField(
                        value = value,
                        onValueChange = onValueChange,
                        singleLine = true,
                        textStyle = TextStyle(
                            fontFamily = PoppinsFamily,
                            fontSize = if (compact) 12.sp else 13.sp,
                            color = MaterialTheme.colorScheme.onSurface,
                        ),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { onSubmit() }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (value.isNotEmpty()) {
                    Icon(
                        painterResource(R.drawable.ic_round_close_24),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .size(26.dp)
                            .clip(CircleShape)
                            .clickable { onValueChange("") }
                            .padding(5.dp),
                    )
                }
                if (!compact) {
                    Spacer(Modifier.width(4.dp))
                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary)
                            .clickable(onClick = onSubmit),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_round_arrow_forward_ios_24),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(13.dp),
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun TorrentResultCard(
        item: NyaaTorrentItem,
        cachedCount: Int,
        activeCount: Int,
        onClick: () -> Unit,
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f),
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(
                width = if (cachedCount > 0 || activeCount > 0) 1.dp else 0.5.dp,
                color = if (cachedCount > 0 || activeCount > 0) {
                    MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
                } else {
                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
                },
            ),
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable(onClick = onClick),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = item.title,
                        color = MaterialTheme.colorScheme.onSurface,
                        style = TextStyle(fontFamily = PoppinsFamily, fontWeight = FontWeight.SemiBold, fontSize = 13.sp),
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(7.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        MetaPill(if (item.isRawCategory) "RAW" else "JP", highlighted = true)
                        SeederPill(item.seeders)
                        if (item.size.isNotBlank()) MetaPill(item.size, highlighted = false)
                        if (activeCount > 0) {
                            MetaPill(stringResource(R.string.nyaa_explorer_badge_downloading, activeCount), highlighted = true)
                        } else if (cachedCount > 0) {
                            MetaPill(stringResource(R.string.nyaa_explorer_badge_cached, cachedCount), highlighted = true)
                        }
                    }
                }
                Icon(
                    painterResource(R.drawable.ic_round_arrow_forward_ios_24),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                    modifier = Modifier.padding(start = 10.dp).size(14.dp),
                )
            }
        }
    }

    @Composable
    private fun TreeDepthContainer(depth: Int, content: @Composable () -> Unit) {
        if (depth <= 0) {
            content()
            return
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = ((depth - 1) * 14 + 6).dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .width(2.dp)
                    .height(38.dp)
                    .clip(RoundedCornerShape(1.dp))
                    .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
            )
            Spacer(Modifier.width(8.dp))
            Box(Modifier.weight(1f)) { content() }
        }
    }

    @Composable
    private fun FolderTreeRow(
        folder: NyaaTreeNode.Folder,
        depth: Int,
        expanded: Boolean,
        onToggle: () -> Unit,
    ) {
        val chevronAngle by animateFloatAsState(if (expanded) 90f else 0f, label = "folder_chevron")
        TreeDepthContainer(depth) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.48f),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = onToggle),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        painterResource(R.drawable.ic_round_arrow_forward_ios_24),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(13.dp).rotate(chevronAngle),
                    )
                    Spacer(Modifier.width(8.dp))
                    Icon(
                        painterResource(R.drawable.ic_round_folder_24),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(19.dp),
                    )
                    Spacer(Modifier.width(9.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = folder.name,
                            color = MaterialTheme.colorScheme.onSurface,
                            style = TextStyle(fontFamily = PoppinsFamily, fontWeight = FontWeight.SemiBold, fontSize = 13.sp),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "${folder.itemCount} items · ${SizeFormatter.formatBytes(folder.sizeBytes)}",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = TextStyle(fontFamily = PoppinsFamily, fontSize = 11.sp),
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun MangaLeafTreeRow(
        title: String,
        badge: String,
        sizeBytes: Long,
        depth: Int,
        entry: NyaaCacheEntry?,
        subChaptersExpanded: Boolean,
        onPeekContents: (() -> Unit)?,
        onToggleSubChapters: () -> Unit,
        onPrimaryAction: () -> Unit,
        onOpenSubChapter: (Int) -> Unit,
        onCancel: () -> Unit,
        onRetry: () -> Unit,
        onTogglePin: () -> Unit,
        onDelete: () -> Unit,
    ) {
        val isCached = entry?.state == NyaaDownloadState.CACHED
        val isStreamingReady = entry?.state == NyaaDownloadState.STREAMING && entry.readyPages > 0
        val isActive = entry?.isActive == true
        val isFailed = entry?.state == NyaaDownloadState.FAILED || entry?.state == NyaaDownloadState.CANCELLED
        val subChevron by animateFloatAsState(if (subChaptersExpanded) 90f else 0f, label = "sub_chevron")

        TreeDepthContainer(depth) {
            Surface(
                color = if (isCached) {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.28f)
                } else {
                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.28f)
                },
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(
                    width = if (isCached || isActive) 1.dp else 0.5.dp,
                    color = if (isCached || isActive) MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
                    else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(enabled = !isActive || isStreamingReady, onClick = onPrimaryAction),
            ) {
                Column(Modifier.padding(horizontal = 11.dp, vertical = 10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            painterResource(if (isCached) R.drawable.ic_circle_check else R.drawable.ic_round_menu_book_24),
                            contentDescription = null,
                            tint = if (isCached) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(19.dp),
                        )
                        Spacer(Modifier.width(9.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = title,
                                color = MaterialTheme.colorScheme.onSurface,
                                style = TextStyle(fontFamily = PoppinsFamily, fontWeight = FontWeight.Medium, fontSize = 13.sp),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.height(3.dp))
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                MetaPill(badge, highlighted = false)
                                if (sizeBytes > 0L) {
                                    Text(
                                        SizeFormatter.formatBytes(sizeBytes),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        style = TextStyle(fontFamily = PoppinsFamily, fontSize = 11.sp),
                                    )
                                }
                                if (isCached && entry != null) {
                                    val chSuffix = if (entry.subChapters.size > 1) " · ${entry.subChapters.size} ch" else ""
                                    Text(
                                        "Cached · ${entry.totalPages}p$chSuffix",
                                        color = MaterialTheme.colorScheme.primary,
                                        style = TextStyle(fontFamily = PoppinsFamily, fontWeight = FontWeight.SemiBold, fontSize = 11.sp),
                                    )
                                }
                            }
                        }

                        when {
                            isActive -> {
                                if (isStreamingReady) {
                                    ActionPill(
                                        label = stringResource(R.string.nyaa_explorer_read),
                                        filled = true,
                                        onClick = onPrimaryAction,
                                    )
                                    Spacer(Modifier.width(4.dp))
                                }
                                IconButton(onClick = onCancel, modifier = Modifier.size(34.dp)) {
                                    Icon(
                                        painterResource(R.drawable.ic_circle_cancel),
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(19.dp),
                                    )
                                }
                            }
                            isCached && entry != null -> {
                                IconButton(onClick = onTogglePin, modifier = Modifier.size(32.dp)) {
                                    Icon(
                                        painterResource(if (entry.pinned) R.drawable.ic_round_lock_24 else R.drawable.ic_round_lock_open_24),
                                        contentDescription = null,
                                        tint = if (entry.pinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(17.dp),
                                    )
                                }
                                IconButton(onClick = onDelete, modifier = Modifier.size(32.dp)) {
                                    Icon(
                                        painterResource(R.drawable.ic_round_delete_24),
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(17.dp),
                                    )
                                }
                                if (entry.subChapters.size > 1) {
                                    IconButton(onClick = onToggleSubChapters, modifier = Modifier.size(32.dp)) {
                                        Icon(
                                            painterResource(R.drawable.ic_round_arrow_forward_ios_24),
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(13.dp).rotate(subChevron),
                                        )
                                    }
                                } else {
                                    ActionPill(
                                        label = stringResource(R.string.nyaa_explorer_read),
                                        filled = true,
                                        onClick = onPrimaryAction,
                                    )
                                }
                            }
                            isFailed -> {
                                if (onPeekContents != null) {
                                    ActionPill(
                                        label = stringResource(R.string.nyaa_explorer_browse_zip),
                                        filled = false,
                                        iconRes = R.drawable.ic_round_folder_24,
                                        onClick = onPeekContents,
                                    )
                                    Spacer(Modifier.width(6.dp))
                                }
                                ActionPill(
                                    label = stringResource(R.string.nyaa_explorer_retry),
                                    filled = false,
                                    onClick = onRetry,
                                )
                            }
                            else -> {
                                if (onPeekContents != null) {
                                    ActionPill(
                                        label = stringResource(R.string.nyaa_explorer_browse_zip),
                                        filled = false,
                                        iconRes = R.drawable.ic_round_folder_24,
                                        onClick = onPeekContents,
                                    )
                                    Spacer(Modifier.width(6.dp))
                                }
                                Box(
                                    modifier = Modifier
                                        .size(32.dp)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f))
                                        .clickable(onClick = onPrimaryAction),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        painterResource(R.drawable.ic_download_24),
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(17.dp),
                                    )
                                }
                            }
                        }
                    }

                    if (isActive && entry != null) {
                        Spacer(Modifier.height(8.dp))
                        if (entry.state == NyaaDownloadState.EXTRACTING || entry.totalBytes <= 0L) {
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth().height(4.dp),
                                strokeCap = StrokeCap.Round,
                            )
                        } else {
                            LinearProgressIndicator(
                                progress = { entry.progressFraction },
                                modifier = Modifier.fillMaxWidth().height(4.dp),
                                strokeCap = StrokeCap.Round,
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        val statusLine = when (entry.state) {
                            NyaaDownloadState.QUEUED -> stringResource(R.string.nyaa_status_connecting)
                            NyaaDownloadState.EXTRACTING -> stringResource(R.string.nyaa_status_extracting)
                            NyaaDownloadState.STREAMING -> {
                                val spd = if (entry.speedBytesPerSec > 0L) " · ${SizeFormatter.formatBytes(entry.speedBytesPerSec)}/s" else ""
                                val peers = if (entry.peers > 0) " · ${entry.peers} peers" else ""
                                "Streaming · ${entry.readyPages}/${entry.expectedPages}p$spd$peers"
                            }
                            else -> {
                                val dl = SizeFormatter.formatBytes(entry.downloadedBytes)
                                val tot = SizeFormatter.formatBytes(entry.totalBytes)
                                val spd = if (entry.speedBytesPerSec > 0L) " · ${SizeFormatter.formatBytes(entry.speedBytesPerSec)}/s" else ""
                                val peers = if (entry.peers > 0) " · ${entry.peers} peers" else ""
                                "${entry.progressPercent}% · $dl / $tot$spd$peers"
                            }
                        }
                        Text(
                            text = statusLine,
                            color = MaterialTheme.colorScheme.primary,
                            style = TextStyle(fontFamily = PoppinsFamily, fontSize = 11.sp, fontWeight = FontWeight.Medium),
                        )
                    }

                    if (isFailed && !entry?.errorMessage.isNullOrBlank()) {
                        Text(
                            text = entry!!.errorMessage!!,
                            color = MaterialTheme.colorScheme.error,
                            style = TextStyle(fontFamily = PoppinsFamily, fontSize = 11.sp),
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }

                    if (isCached && entry != null && entry.subChapters.size > 1 && subChaptersExpanded) {
                        Spacer(Modifier.height(8.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            entry.subChapters.forEachIndexed { idx, sub ->
                                Surface(
                                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                                    shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = 12.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable { onOpenSubChapter(idx) },
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = sub.name,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            style = TextStyle(fontFamily = PoppinsFamily, fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Text(
                                            text = "${sub.pageCount}p",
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
    }

    @Composable
    private fun AnimeVideoTreeRow(
        video: NyaaTreeNode.VideoFile,
        depth: Int,
        entry: NyaaCacheEntry?,
        isPreparingStream: Boolean,
        onStreamNow: () -> Unit,
        onDownloadAndCache: () -> Unit,
        onCancel: () -> Unit,
        onDelete: () -> Unit,
        onTogglePin: () -> Unit,
    ) {
        val isCached = entry?.state == NyaaDownloadState.CACHED
        val isActive = entry?.isActive == true

        TreeDepthContainer(depth) {
            Surface(
                color = if (isCached) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.28f)
                else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.28f),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(enabled = !isPreparingStream, onClick = onStreamNow),
            ) {
                Column(Modifier.padding(horizontal = 11.dp, vertical = 10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            painterResource(if (isCached) R.drawable.ic_circle_check else R.drawable.ic_round_video_library_24),
                            contentDescription = null,
                            tint = if (isCached) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(19.dp),
                        )
                        Spacer(Modifier.width(9.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = video.name,
                                color = MaterialTheme.colorScheme.onSurface,
                                style = TextStyle(fontFamily = PoppinsFamily, fontWeight = FontWeight.Medium, fontSize = 13.sp),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.height(3.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                MetaPill(video.extension, highlighted = false)
                                if (video.sizeBytes > 0L) {
                                    Text(
                                        SizeFormatter.formatBytes(video.sizeBytes),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        style = TextStyle(fontFamily = PoppinsFamily, fontSize = 11.sp),
                                    )
                                }
                                if (isCached) {
                                    Text(
                                        "Cached",
                                        color = MaterialTheme.colorScheme.primary,
                                        style = TextStyle(fontFamily = PoppinsFamily, fontWeight = FontWeight.SemiBold, fontSize = 11.sp),
                                    )
                                }
                            }
                        }

                        if (isPreparingStream) {
                            CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                        } else {
                            ActionPill(
                                label = stringResource(if (isCached) R.string.nyaa_explorer_play else R.string.nyaa_explorer_stream),
                                filled = true,
                                iconRes = R.drawable.ic_round_play_arrow_24,
                                onClick = onStreamNow,
                            )
                            Spacer(Modifier.width(4.dp))
                            when {
                                isActive -> IconButton(onClick = onCancel, modifier = Modifier.size(32.dp)) {
                                    Icon(painterResource(R.drawable.ic_circle_cancel), null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
                                }
                                isCached && entry != null -> {
                                    IconButton(onClick = onTogglePin, modifier = Modifier.size(30.dp)) {
                                        Icon(
                                            painterResource(if (entry.pinned) R.drawable.ic_round_lock_24 else R.drawable.ic_round_lock_open_24),
                                            null,
                                            tint = if (entry.pinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(16.dp),
                                        )
                                    }
                                    IconButton(onClick = onDelete, modifier = Modifier.size(30.dp)) {
                                        Icon(painterResource(R.drawable.ic_round_delete_24), null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(16.dp))
                                    }
                                }
                                else -> IconButton(onClick = onDownloadAndCache, modifier = Modifier.size(32.dp)) {
                                    Icon(painterResource(R.drawable.ic_download_24), null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(17.dp))
                                }
                            }
                        }
                    }

                    if (isActive && entry != null) {
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(
                            progress = { entry.progressFraction },
                            modifier = Modifier.fillMaxWidth().height(4.dp),
                            strokeCap = StrokeCap.Round,
                        )
                        val spd = if (entry.speedBytesPerSec > 0L) " · ${SizeFormatter.formatBytes(entry.speedBytesPerSec)}/s" else ""
                        Text(
                            "${entry.progressPercent}% · ${SizeFormatter.formatBytes(entry.downloadedBytes)} / ${SizeFormatter.formatBytes(entry.totalBytes)}$spd",
                            color = MaterialTheme.colorScheme.primary,
                            style = TextStyle(fontFamily = PoppinsFamily, fontSize = 11.sp),
                            modifier = Modifier.padding(top = 3.dp),
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun UnsupportedTreeRow(
        file: NyaaTreeNode.UnsupportedFile,
        depth: Int,
        onClick: () -> Unit,
    ) {
        TreeDepthContainer(depth) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.22f),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .alpha(0.62f)
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(onClick = onClick),
            ) {
                Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            file.name,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = TextStyle(fontFamily = PoppinsFamily, fontSize = 12.sp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            "${file.extension} · ${SizeFormatter.formatBytes(file.sizeBytes)} · Unsupported format",
                            color = MaterialTheme.colorScheme.error.copy(alpha = 0.85f),
                            style = TextStyle(fontFamily = PoppinsFamily, fontSize = 10.sp),
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun ActionPill(
        label: String,
        filled: Boolean,
        iconRes: Int? = null,
        onClick: () -> Unit,
    ) {
        Surface(
            color = if (filled) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.85f),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .height(28.dp)
                .clip(RoundedCornerShape(16.dp))
                .clickable(onClick = onClick),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (iconRes != null) {
                    Icon(
                        painterResource(iconRes),
                        contentDescription = null,
                        tint = if (filled) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(13.dp),
                    )
                }
                Text(
                    text = label,
                    color = if (filled) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                    style = TextStyle(fontFamily = PoppinsFamily, fontWeight = FontWeight.SemiBold, fontSize = 11.sp),
                )
            }
        }
    }

    @Composable
    private fun SeederPill(seeders: Int) {
        val dotColor = when {
            seeders >= 10 -> Color(0xFF22C55E)
            seeders >= 2 -> Color(0xFFF59E0B)
            else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
        }
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.8f))
                .padding(horizontal = 6.dp, vertical = 2.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(dotColor))
                Text(
                    text = "$seeders SE",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = TextStyle(fontFamily = PoppinsFamily, fontWeight = FontWeight.SemiBold, fontSize = 10.sp),
                    maxLines = 1,
                )
            }
        }
    }

    @Composable
    private fun MetaPill(text: String, highlighted: Boolean) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .background(
                    if (highlighted) MaterialTheme.colorScheme.primaryContainer
                    else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.8f)
                )
                .padding(horizontal = 6.dp, vertical = 2.dp),
        ) {
            Text(
                text = text,
                color = if (highlighted) MaterialTheme.colorScheme.onPrimaryContainer
                else MaterialTheme.colorScheme.onSurfaceVariant,
                style = TextStyle(fontFamily = PoppinsFamily, fontWeight = FontWeight.SemiBold, fontSize = 10.sp),
                maxLines = 1,
            )
        }
    }

    private fun toggleSet(set: Set<String>, key: String): Set<String> =
        if (key in set) set - key else set + key

    private fun collectAllFolderKeys(nodes: List<NyaaTreeNode>): Set<String> {
        val out = mutableSetOf<String>()
        for (n in nodes) {
            if (n is NyaaTreeNode.Folder) {
                out.add(n.key)
                out.addAll(collectAllFolderKeys(n.children))
            }
        }
        return out
    }

    private fun countTotalNodes(nodes: List<NyaaTreeNode>): Int {
        var total = 0
        for (n in nodes) {
            total += if (n is NyaaTreeNode.Folder) 1 + countTotalNodes(n.children) else 1
        }
        return total
    }

    private fun filterTree(nodes: List<NyaaTreeNode>, query: String): List<NyaaTreeNode> {
        val out = mutableListOf<NyaaTreeNode>()
        for (n in nodes) {
            when (n) {
                is NyaaTreeNode.Folder -> {
                    if (n.name.contains(query, ignoreCase = true)) {
                        out.add(n)
                    } else {
                        val sub = filterTree(n.children, query)
                        if (sub.isNotEmpty()) {
                            out.add(
                                n.copy(
                                    children = sub,
                                    itemCount = sub.sumOf { NyaaTorrentTreeBuilder.countLeaves(it) },
                                    sizeBytes = sub.sumOf { it.sizeBytes },
                                )
                            )
                        }
                    }
                }
                else -> {
                    if (n.name.contains(query, ignoreCase = true)) out.add(n)
                }
            }
        }
        return out
    }

    companion object {
        private const val ARG_IS_ANIME = "arg_is_anime"
        private const val ARG_MEDIA_ID = "arg_media_id"
        private const val ARG_MEDIA_TITLE = "arg_media_title"
        private const val ARG_MEDIA_NATIVE = "arg_media_native"
        private const val ARG_MEDIA_ROMAJI = "arg_media_romaji"
        private const val ARG_MEDIA_COVER = "arg_media_cover"

        fun newInstance(media: Media, isAnime: Boolean): NyaaTorrentExplorerSheet =
            NyaaTorrentExplorerSheet().apply {
                boundMedia = media
                arguments = Bundle().apply {
                    putBoolean(ARG_IS_ANIME, isAnime)
                    putInt(ARG_MEDIA_ID, media.id)
                    putString(ARG_MEDIA_TITLE, media.userPreferredName.ifBlank { media.mainName() })
                    putString(ARG_MEDIA_NATIVE, media.nameNative)
                    putString(ARG_MEDIA_ROMAJI, media.nameRomaji)
                    putString(ARG_MEDIA_COVER, media.cover ?: media.banner ?: "")
                }
            }
    }
}
