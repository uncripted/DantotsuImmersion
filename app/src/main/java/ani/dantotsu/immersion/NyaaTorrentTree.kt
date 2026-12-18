package ani.dantotsu.immersion

import ani.dantotsu.parsers.TorrentAnimeParser
import eu.kanade.tachiyomi.data.torrentServer.model.FileStat
import java.util.Locale

/**
 * SeAnime-style hierarchical file-tree model built from a `.torrent`'s flat [FileStat] list.
 *
 * Groups nested paths into expandable [Folder] nodes, collapses directories of loose manga
 * page images into single clickable [ImageFolder] chapters (so users don't see 200 `.jpg`
 * entries or have to download the entire upload), and tags individual `.cbz`/`.zip` archives,
 * video episodes, and unsupported archive formats (`.rar`/`.cbr`/`.7z`) clearly.
 */
sealed class NyaaTreeNode {
    abstract val key: String
    abstract val name: String
    abstract val sizeBytes: Long

    data class Folder(
        override val key: String,
        override val name: String,
        override val sizeBytes: Long,
        val children: List<NyaaTreeNode>,
        val itemCount: Int,
    ) : NyaaTreeNode()

    data class ArchiveFile(
        override val key: String,
        override val name: String,
        override val sizeBytes: Long,
        val fileIndex: Int,
        val extension: String,
    ) : NyaaTreeNode()

    /** A single volume/chapter archive nested inside a giant remote `.zip` torrent file. */
    data class ZipSliceArchive(
        override val key: String,
        override val name: String,
        override val sizeBytes: Long,
        val parentFileIndex: Int,
        val entry: RemoteZipEntry,
        val extension: String,
    ) : NyaaTreeNode()

    /** A folder of manga page images nested inside a giant remote `.zip` torrent file. */
    data class ZipSliceImageFolder(
        override val key: String,
        override val name: String,
        override val sizeBytes: Long,
        val parentFileIndex: Int,
        val entries: List<RemoteZipEntry>,
        val pageCount: Int,
    ) : NyaaTreeNode()

    data class ImageFolder(
        override val key: String,
        override val name: String,
        override val sizeBytes: Long,
        val fileIndices: List<Int>,
        val pageCount: Int,
    ) : NyaaTreeNode()

    data class VideoFile(
        override val key: String,
        override val name: String,
        override val sizeBytes: Long,
        val fileIndex: Int,
        val extension: String,
    ) : NyaaTreeNode()

    data class UnsupportedFile(
        override val key: String,
        override val name: String,
        override val sizeBytes: Long,
        val extension: String,
    ) : NyaaTreeNode()
}

object NyaaTorrentTreeBuilder {

    private val ARCHIVE_EXTS = setOf("cbz", "zip", "rar", "cbr", "7z", "cb7")
    private val ZIP_INSPECTABLE_EXTS = setOf("cbz", "zip")
    private val UNSUPPORTED_ARCHIVE_EXTS = setOf("epub", "pdf")
    private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "avif")
    private val VIDEO_EXTS = setOf("mkv", "mp4", "webm", "avi", "mov", "m4v", "ts")
    private val NOISE_EXTS = setOf("txt", "nfo", "sfv", "url", "ini", "db", "md", "xml", "json", "srt", "ass", "ssa", "vtt")

    val NATURAL_COMPARATOR: Comparator<String> = Comparator { a, b ->
        compareNatural(a, b)
    }

    fun isSupportedImage(name: String): Boolean {
        val ext = extensionOf(name)
        return ext in IMAGE_EXTS && !name.startsWith("._") && !name.startsWith(".")
    }

    fun isSupportedArchive(name: String): Boolean = extensionOf(name) in ARCHIVE_EXTS

    fun isZipInspectable(extOrName: String): Boolean {
        val clean = if (extOrName.contains('.')) extensionOf(extOrName) else extOrName.lowercase(Locale.ROOT)
        return clean in ZIP_INSPECTABLE_EXTS
    }

    fun isVideoFile(name: String): Boolean = extensionOf(name) in VIDEO_EXTS

    fun extensionOf(path: String): String {
        val clean = path.replace('\\', '/').substringAfterLast('/')
        return clean.substringAfterLast('.', "").lowercase(Locale.ROOT)
    }

    /**
     * Builds the root-level [NyaaTreeNode] list for [fileStats].
     * [isAnime] filters/prioritizes video files vs manga archives/image folders.
     */
    fun buildTree(fileStats: List<FileStat>, isAnime: Boolean): List<NyaaTreeNode> {
        if (fileStats.isEmpty()) return emptyList()

        val stripped = TorrentAnimeParser.stripCommonRootDirectory(fileStats.map { it.path })
        val rootDir = MutableDir(name = "", fullPath = "")

        fileStats.forEachIndexed { idx, stat ->
            val rawPath = stripped.getOrElse(idx) { stat.path }.replace('\\', '/').trim('/')
            if (rawPath.isBlank()) return@forEachIndexed
            val parts = rawPath.split('/').filter { it.isNotBlank() }
            if (parts.isEmpty()) return@forEachIndexed
            val fileName = parts.last()
            if (fileName.startsWith("._") || fileName.equals(".DS_Store", true) || fileName.equals("Thumbs.db", true)) {
                return@forEachIndexed
            }

            val ext = extensionOf(fileName)
            val relevant = if (isAnime) {
                ext in VIDEO_EXTS
            } else {
                ext in ARCHIVE_EXTS || ext in IMAGE_EXTS || ext in UNSUPPORTED_ARCHIVE_EXTS
            }
            if (!relevant && ext in NOISE_EXTS) return@forEachIndexed
            if (!relevant) return@forEachIndexed

            var cursor = rootDir
            for (i in 0 until parts.lastIndex) {
                val seg = parts[i]
                val nextPath = if (cursor.fullPath.isEmpty()) seg else "${cursor.fullPath}/$seg"
                cursor = cursor.subDirs.getOrPut(seg) { MutableDir(seg, nextPath) }
            }
            cursor.files.add(
                LeafEntry(
                    fileIndex = stat.id ?: idx,
                    name = fileName,
                    fullPath = rawPath,
                    sizeBytes = stat.length.coerceAtLeast(0L),
                    ext = ext,
                )
            )
        }

        val built = convertDirChildren(rootDir, isAnime, fallbackFolderName = "Volume 1")
        // Unwrap a single outer folder if it only wraps children needlessly
        if (built.size == 1 && built[0] is NyaaTreeNode.Folder) {
            return (built[0] as NyaaTreeNode.Folder).children
        }
        return built
    }

    private fun convertDirChildren(
        dir: MutableDir,
        isAnime: Boolean,
        fallbackFolderName: String,
    ): List<NyaaTreeNode> {
        val result = mutableListOf<NyaaTreeNode>()

        // 1. Convert subdirectories
        val sortedDirs = dir.subDirs.values.sortedWith(compareBy(NATURAL_COMPARATOR) { it.name })
        for (sub in sortedDirs) {
            val node = convertSubDir(sub, isAnime)
            if (node != null) result.add(node)
        }

        // 2. Convert direct files in this directory
        val imageLeaves = dir.files.filter { it.ext in IMAGE_EXTS }
        val nonImageLeaves = dir.files.filter { it.ext !in IMAGE_EXTS }

        // If this directory holds loose manga images directly, group them as one clickable chapter node
        if (!isAnime && imageLeaves.isNotEmpty()) {
            val sortedImgs = imageLeaves.sortedWith(compareBy(NATURAL_COMPARATOR) { it.name })
            val label = dir.name.ifBlank { fallbackFolderName }
            val key = "imgdir:${dir.fullPath.ifBlank { "root" }}"
            result.add(
                NyaaTreeNode.ImageFolder(
                    key = key,
                    name = label,
                    sizeBytes = sortedImgs.sumOf { it.sizeBytes },
                    fileIndices = sortedImgs.map { it.fileIndex },
                    pageCount = sortedImgs.size,
                )
            )
        }

        val sortedFiles = nonImageLeaves.sortedWith(compareBy(NATURAL_COMPARATOR) { it.name })
        for (f in sortedFiles) {
            val cleanName = f.name.substringBeforeLast('.').ifBlank { f.name }
            val node: NyaaTreeNode = when {
                isAnime && f.ext in VIDEO_EXTS -> NyaaTreeNode.VideoFile(
                    key = "vid:${f.fileIndex}",
                    name = cleanName,
                    sizeBytes = f.sizeBytes,
                    fileIndex = f.fileIndex,
                    extension = f.ext.uppercase(Locale.ROOT),
                )
                !isAnime && f.ext in ARCHIVE_EXTS -> NyaaTreeNode.ArchiveFile(
                    key = "arc:${f.fileIndex}",
                    name = cleanName,
                    sizeBytes = f.sizeBytes,
                    fileIndex = f.fileIndex,
                    extension = f.ext.uppercase(Locale.ROOT),
                )
                !isAnime && f.ext in UNSUPPORTED_ARCHIVE_EXTS -> NyaaTreeNode.UnsupportedFile(
                    key = "unsup:${f.fileIndex}",
                    name = cleanName,
                    sizeBytes = f.sizeBytes,
                    extension = f.ext.uppercase(Locale.ROOT),
                )
                else -> continue
            }
            result.add(node)
        }

        return result
    }

    private fun convertSubDir(sub: MutableDir, isAnime: Boolean): NyaaTreeNode? {
        // Pure image chapter folder (no subdirs, no archives/videos) -> collapse directly into clickable ImageFolder!
        if (!isAnime && sub.subDirs.isEmpty() && sub.files.isNotEmpty() && sub.files.all { it.ext in IMAGE_EXTS }) {
            val sortedImgs = sub.files.sortedWith(compareBy(NATURAL_COMPARATOR) { it.name })
            return NyaaTreeNode.ImageFolder(
                key = "imgdir:${sub.fullPath}",
                name = sub.name,
                sizeBytes = sortedImgs.sumOf { it.sizeBytes },
                fileIndices = sortedImgs.map { it.fileIndex },
                pageCount = sortedImgs.size,
            )
        }

        val children = convertDirChildren(sub, isAnime, fallbackFolderName = sub.name)
        if (children.isEmpty()) return null
        val totalSize = children.sumOf { it.sizeBytes }
        val totalLeafCount = children.sumOf { countLeaves(it) }
        return NyaaTreeNode.Folder(
            key = "dir:${sub.fullPath}",
            name = sub.name,
            sizeBytes = totalSize,
            children = children,
            itemCount = totalLeafCount,
        )
    }

    /**
     * Builds a SeAnime-style expandable folder/chapter tree from [remoteEntries] discovered inside
     * a giant remote `.zip`/`.cbz` file at [parentFileIndex] — so users can browse and selectively
     * download individual volumes or chapters inside a 3.5 GB ZIP pack!
     */
    fun buildZipSubTree(
        parentFileIndex: Int,
        remoteEntries: List<RemoteZipEntry>,
    ): List<NyaaTreeNode> {
        if (remoteEntries.isEmpty()) return emptyList()
        val filesOnly = remoteEntries.filter { !it.isDirectory && it.name.isNotBlank() }
        if (filesOnly.isEmpty()) return emptyList()

        val stripped = TorrentAnimeParser.stripCommonRootDirectory(filesOnly.map { it.name })
        val rootDir = MutableZipDir(name = "", fullPath = "")

        filesOnly.forEachIndexed { idx, entry ->
            val rawPath = stripped.getOrElse(idx) { entry.name }.replace('\\', '/').trim('/')
            if (rawPath.isBlank() || rawPath.contains("__MACOSX")) return@forEachIndexed
            val parts = rawPath.split('/').filter { it.isNotBlank() }
            if (parts.isEmpty()) return@forEachIndexed
            val fileName = parts.last()
            if (fileName.startsWith("._") || fileName.equals(".DS_Store", true) || fileName.equals("Thumbs.db", true)) {
                return@forEachIndexed
            }
            val ext = extensionOf(fileName)
            if (ext !in ARCHIVE_EXTS && ext !in IMAGE_EXTS) return@forEachIndexed

            var cursor = rootDir
            for (i in 0 until parts.lastIndex) {
                val seg = parts[i]
                val nextPath = if (cursor.fullPath.isEmpty()) seg else "${cursor.fullPath}/$seg"
                cursor = cursor.subDirs.getOrPut(seg) { MutableZipDir(seg, nextPath) }
            }
            cursor.entries.add(ZipLeaf(entry = entry, name = fileName, ext = ext))
        }

        val built = convertZipDirChildren(rootDir, parentFileIndex, fallbackName = "Volume 1")
        if (built.size == 1 && built[0] is NyaaTreeNode.Folder) {
            return (built[0] as NyaaTreeNode.Folder).children
        }
        return built
    }

    private fun convertZipDirChildren(
        dir: MutableZipDir,
        parentFileIndex: Int,
        fallbackName: String,
    ): List<NyaaTreeNode> {
        val result = mutableListOf<NyaaTreeNode>()
        for (sub in dir.subDirs.values.sortedWith(compareBy(NATURAL_COMPARATOR) { it.name })) {
            val node = convertZipSubDir(sub, parentFileIndex)
            if (node != null) result.add(node)
        }
        val imageLeaves = dir.entries.filter { it.ext in IMAGE_EXTS }
        val archiveLeaves = dir.entries.filter { it.ext in ARCHIVE_EXTS }

        if (imageLeaves.isNotEmpty()) {
            val sortedImgs = imageLeaves.sortedWith(compareBy(NATURAL_COMPARATOR) { it.name })
            val label = dir.name.ifBlank { fallbackName }
            result.add(
                NyaaTreeNode.ZipSliceImageFolder(
                    key = "zimg:$parentFileIndex:${dir.fullPath.ifBlank { "root" }}",
                    name = label,
                    sizeBytes = sortedImgs.sumOf { it.entry.compressedSize.coerceAtLeast(it.entry.uncompressedSize) },
                    parentFileIndex = parentFileIndex,
                    entries = sortedImgs.map { it.entry },
                    pageCount = sortedImgs.size,
                )
            )
        }

        for (a in archiveLeaves.sortedWith(compareBy(NATURAL_COMPARATOR) { it.name })) {
            val cleanName = a.name.substringBeforeLast('.').ifBlank { a.name }
            result.add(
                NyaaTreeNode.ZipSliceArchive(
                    key = "zarc:$parentFileIndex:${a.entry.localHeaderOffset}",
                    name = cleanName,
                    sizeBytes = a.entry.compressedSize.coerceAtLeast(a.entry.uncompressedSize),
                    parentFileIndex = parentFileIndex,
                    entry = a.entry,
                    extension = a.ext.uppercase(Locale.ROOT),
                )
            )
        }
        return result
    }

    private fun convertZipSubDir(sub: MutableZipDir, parentFileIndex: Int): NyaaTreeNode? {
        if (sub.subDirs.isEmpty() && sub.entries.isNotEmpty() && sub.entries.all { it.ext in IMAGE_EXTS }) {
            val sortedImgs = sub.entries.sortedWith(compareBy(NATURAL_COMPARATOR) { it.name })
            return NyaaTreeNode.ZipSliceImageFolder(
                key = "zimg:$parentFileIndex:${sub.fullPath}",
                name = sub.name,
                sizeBytes = sortedImgs.sumOf { it.entry.compressedSize.coerceAtLeast(it.entry.uncompressedSize) },
                parentFileIndex = parentFileIndex,
                entries = sortedImgs.map { it.entry },
                pageCount = sortedImgs.size,
            )
        }
        val children = convertZipDirChildren(sub, parentFileIndex, fallbackName = sub.name)
        if (children.isEmpty()) return null
        return NyaaTreeNode.Folder(
            key = "zdir:$parentFileIndex:${sub.fullPath}",
            name = sub.name,
            sizeBytes = children.sumOf { it.sizeBytes },
            children = children,
            itemCount = children.sumOf { countLeaves(it) },
        )
    }

    private class MutableZipDir(
        val name: String,
        val fullPath: String,
        val subDirs: MutableMap<String, MutableZipDir> = LinkedHashMap(),
        val entries: MutableList<ZipLeaf> = mutableListOf(),
    )

    private data class ZipLeaf(
        val entry: RemoteZipEntry,
        val name: String,
        val ext: String,
    )

    fun countLeaves(node: NyaaTreeNode): Int = when (node) {
        is NyaaTreeNode.Folder -> node.itemCount
        else -> 1
    }

    /** Flatten visible tree rows based on [expandedFolderKeys] for efficient LazyColumn rendering. */
    data class FlatTreeRow(
        val node: NyaaTreeNode,
        val depth: Int,
        val isExpanded: Boolean,
    )

    fun flatten(
        nodes: List<NyaaTreeNode>,
        expandedFolderKeys: Set<String>,
        depth: Int = 0,
    ): List<FlatTreeRow> {
        val out = mutableListOf<FlatTreeRow>()
        for (node in nodes) {
            if (node is NyaaTreeNode.Folder) {
                val expanded = node.key in expandedFolderKeys
                out.add(FlatTreeRow(node, depth, expanded))
                if (expanded) {
                    out.addAll(flatten(node.children, expandedFolderKeys, depth + 1))
                }
            } else {
                out.add(FlatTreeRow(node, depth, false))
            }
        }
        return out
    }

    private class MutableDir(
        val name: String,
        val fullPath: String,
        val subDirs: MutableMap<String, MutableDir> = LinkedHashMap(),
        val files: MutableList<LeafEntry> = mutableListOf(),
    )

    private data class LeafEntry(
        val fileIndex: Int,
        val name: String,
        val fullPath: String,
        val sizeBytes: Long,
        val ext: String,
    )

    private fun compareNatural(a: String, b: String): Int {
        var ia = 0
        var ib = 0
        while (ia < a.length && ib < b.length) {
            val ca = a[ia]
            val cb = b[ib]
            if (ca.isDigit() && cb.isDigit()) {
                var ea = ia
                while (ea < a.length && a[ea].isDigit()) ea++
                var eb = ib
                while (eb < b.length && b[eb].isDigit()) eb++
                val na = a.substring(ia, ea).trimStart('0').ifEmpty { "0" }
                val nb = b.substring(ib, eb).trimStart('0').ifEmpty { "0" }
                if (na.length != nb.length) return na.length.compareTo(nb.length)
                val cmp = na.compareTo(nb)
                if (cmp != 0) return cmp
                ia = ea
                ib = eb
            } else {
                val cmp = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (cmp != 0) return cmp
                ia++
                ib++
            }
        }
        return a.length.compareTo(b.length)
    }
}
