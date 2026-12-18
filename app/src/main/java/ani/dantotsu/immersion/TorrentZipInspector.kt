package ani.dantotsu.immersion

import ani.dantotsu.addons.torrent.TorrentServerService
import ani.dantotsu.torrent.TorrentServerManager
import ani.dantotsu.util.Logger
import ani.dantotsu.util.SizeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.Inflater

/**
 * Metadata for a single file/entry discovered inside a remote `.zip`/`.cbz` torrent file
 * by reading ONLY the ZIP Central Directory at the end of the file (typically 1–2 BitTorrent pieces).
 */
data class RemoteZipEntry(
    val name: String,
    val localHeaderOffset: Long,
    val compressedSize: Long,
    val uncompressedSize: Long,
    val compressionMethod: Int,
    val isDirectory: Boolean,
)

/**
 * BitTorrent piece-selective ZIP / ZIP64 Central Directory inspector & byte-range extractor.
 *
 * Allows DantotsuImmersion to open a 3.5 GB single-ZIP Nyaa manga pack in ~2–5 seconds
 * (fetching only the last ~2 MB of Central Directory pieces) and selectively download + extract
 * ONLY the chosen volume or chapter (~10–150 MB) without ever downloading the full archive.
 */
object TorrentZipInspector {

    private const val SIG_EOCD = 0x06054b50
    private const val SIG_ZIP64_LOCATOR = 0x07064b50
    private const val SIG_ZIP64_EOCD = 0x06064b50
    private const val SIG_CENTRAL_DIR = 0x02014b50
    private const val SIG_LOCAL_HEADER = 0x04034b50

    private const val METHOD_STORED = 0
    private const val METHOD_DEFLATED = 8

    private val MS932: Charset = Charset.forName("MS932")
    private val memoryIndexCache = ConcurrentHashMap<String, List<RemoteZipEntry>>()

    fun piecesForByteRange(
        geom: TorrentServerManager.TorrentFileGeometry,
        startInFile: Long,
        endInclusiveInFile: Long,
    ): Set<Int> {
        if (geom.fileSize <= 0L) return emptySet()
        val clampedStart = startInFile.coerceIn(0L, geom.fileSize - 1L)
        val clampedEnd = endInclusiveInFile.coerceIn(clampedStart, geom.fileSize - 1L)
        val absStart = geom.fileOffset + clampedStart
        val absEnd = geom.fileOffset + clampedEnd
        val firstPiece = (absStart / geom.pieceLength).toInt().coerceIn(0, geom.totalPieces - 1)
        val lastPiece = (absEnd / geom.pieceLength).toInt().coerceIn(firstPiece, geom.totalPieces - 1)
        return (firstPiece..lastPiece).toSet()
    }

    /** Computes the exact set of BitTorrent pieces covering local headers + compressed data of [entries]. */
    fun computePiecesForEntries(
        geom: TorrentServerManager.TorrentFileGeometry,
        entries: List<RemoteZipEntry>,
    ): Set<Int> {
        val out = LinkedHashSet<Int>()
        for (e in entries) {
            if (e.isDirectory) continue
            // 30 bytes fixed local header + filename + extra field margin (up to 4 KB generous safety)
            val start = e.localHeaderOffset.coerceAtLeast(0L)
            val end = (start + 30L + e.name.toByteArray(StandardCharsets.UTF_8).size + 4096L + e.compressedSize)
                .coerceAtMost(geom.fileSize - 1L)
            out.addAll(piecesForByteRange(geom, start, end))
        }
        return out
    }

    /**
     * Fetches ONLY the tail pieces (EOCD + Central Directory) of [fileIndex] inside [torrentUrl]
     * (or of a `STORED` nested `.zip`/`.cbz` slice at `[baseOffsetInFile .. baseOffsetInFile + sliceSize)`)
     * and returns all entries inside the ZIP archive without downloading the archive body.
     *
     * Every returned [RemoteZipEntry.localHeaderOffset] is absolute within the torrent file
     * so single-chapter byte-range extraction works identically at any nesting depth!
     */
    suspend fun inspectRemoteZipEntries(
        torrentManager: TorrentServerManager,
        torrentUrl: String,
        infoHash: String,
        fileIndex: Int,
        title: String,
        fallbackMagnet: String? = null,
        baseOffsetInFile: Long = 0L,
        sliceSize: Long = -1L,
        timeoutMs: Long = 60_000L,
        onStatus: ((String) -> Unit)? = null,
    ): List<RemoteZipEntry>? = withContext(Dispatchers.IO) {
        val cacheKey = "${infoHash.uppercase(Locale.US)}:$fileIndex:$baseOffsetInFile:$sliceSize"
        memoryIndexCache[cacheKey]?.let { return@withContext it }
        try {
            TorrentServerService.start()
            val geom = torrentManager.getFileGeometry(
                url = torrentUrl,
                infoHash = infoHash,
                fileIndex = fileIndex,
                title = title,
                fallbackMagnet = fallbackMagnet,
            ) ?: return@withContext null

            val effectiveBase = baseOffsetInFile.coerceIn(0L, geom.fileSize)
            val effectiveSize = if (sliceSize > 0L) {
                minOf(sliceSize, geom.fileSize - effectiveBase)
            } else {
                geom.fileSize - effectiveBase
            }
            if (effectiveSize < 22L) return@withContext null

            val tailWindowBytes = minOf(effectiveSize, 65_558L)
            val tailStartRel = effectiveSize - tailWindowBytes
            val tailStartAbs = effectiveBase + tailStartRel
            val tailEndAbs = effectiveBase + effectiveSize - 1L
            val tailPieces = piecesForByteRange(geom, tailStartAbs, tailEndAbs)

            // Prefetch up to 3 MB at the tail in ONE shot (capped at 4 pieces) so both EOCD and
            // Central Directory download together on the very first seeder connection!
            val prefetchBytes = if (effectiveSize > 20L * 1024L * 1024L) {
                minOf(effectiveSize, 3L * 1024L * 1024L)
            } else {
                tailWindowBytes
            }
            val prefetchStartAbs = effectiveBase + (effectiveSize - prefetchBytes)
            val rawPrefetchPieces = piecesForByteRange(geom, prefetchStartAbs, tailEndAbs)
            val initialPieces = if (rawPrefetchPieces.size <= 4) {
                rawPrefetchPieces
            } else {
                rawPrefetchPieces.sortedDescending().take(4).toSet()
            }
            val sentinelPiece = ((initialPieces.minOrNull() ?: 0) - 1).takeIf { it >= 0 }
            Logger.log("TorrentZipInspector: inspect ${geom.localFile.name} size=${geom.fileSize} pieceLen=${geom.pieceLength} initialPieces=$initialPieces")

            onStatus?.invoke("Fetching ZIP directory (${initialPieces.size} piece(s))…")
            if (!awaitPieces(torrentManager, geom, initialPieces, timeoutMs, onStatus, sentinelPiece)) {
                Logger.log("TorrentZipInspector: initialPieces timed out ($initialPieces)")
                torrentManager.prioritizeExactPieces(geom.infoHash, fileIndex, emptySet(), fallbackMagnet)
                return@withContext null
            }

            val tailBytes = readFileRange(geom.localFile, tailStartAbs, tailWindowBytes.toInt())
                ?: return@withContext null

            val eocdPosInTail = findEocdOffset(tailBytes)
            if (eocdPosInTail < 0) {
                Logger.log("TorrentZipInspector: EOCD signature not found in ${geom.localFile.name} (base=$effectiveBase)")
                return@withContext null
            }

            val eocdBuf = ByteBuffer.wrap(tailBytes, eocdPosInTail, tailBytes.size - eocdPosInTail)
                .order(ByteOrder.LITTLE_ENDIAN)
            eocdBuf.getInt() // signature
            eocdBuf.short // disk num
            eocdBuf.short // cd start disk
            eocdBuf.short // entries on disk
            val totalEntries16 = eocdBuf.short.toInt() and 0xFFFF
            var cdSize = eocdBuf.int.toLong() and 0xFFFFFFFFL
            var cdOffsetRel = eocdBuf.int.toLong() and 0xFFFFFFFFL

            // Handle ZIP64 (archives > 4 GB or > 65535 entries or explicit ZIP64 markers)
            if (cdOffsetRel == 0xFFFFFFFFL || cdSize == 0xFFFFFFFFL || totalEntries16 == 0xFFFF) {
                val eocdRelInSlice = tailStartRel + eocdPosInTail
                val locatorRel = eocdRelInSlice - 20L
                if (locatorRel >= 0L) {
                    val locAbs = effectiveBase + locatorRel
                    val locPieces = piecesForByteRange(geom, locAbs, locAbs + 19L)
                    if (!awaitPieces(torrentManager, geom, locPieces, timeoutMs, onStatus)) {
                        return@withContext null
                    }
                    val locBytes = readFileRange(geom.localFile, locAbs, 20) ?: return@withContext null
                    val locBuf = ByteBuffer.wrap(locBytes).order(ByteOrder.LITTLE_ENDIAN)
                    if (locBuf.int == SIG_ZIP64_LOCATOR) {
                        locBuf.int // disk with zip64 eocd
                        val z64OffsetRel = locBuf.long
                        val z64Abs = effectiveBase + z64OffsetRel
                        val z64Pieces = piecesForByteRange(geom, z64Abs, z64Abs + 55L)
                        if (!awaitPieces(torrentManager, geom, z64Pieces, timeoutMs, onStatus)) {
                            return@withContext null
                        }
                        val z64Bytes = readFileRange(geom.localFile, z64Abs, 56) ?: return@withContext null
                        val z64Buf = ByteBuffer.wrap(z64Bytes).order(ByteOrder.LITTLE_ENDIAN)
                        if (z64Buf.int == SIG_ZIP64_EOCD) {
                            z64Buf.long // size of zip64 eocd record
                            z64Buf.short // version made by
                            z64Buf.short // version needed
                            z64Buf.int // disk number
                            z64Buf.int // cd start disk
                            z64Buf.long // entries on disk
                            z64Buf.long // total entries
                            cdSize = z64Buf.long
                            cdOffsetRel = z64Buf.long
                        }
                    }
                }
            }

            if (cdSize <= 0L || cdSize > 32L * 1024L * 1024L || cdOffsetRel < 0L || cdOffsetRel + cdSize > effectiveSize) {
                Logger.log("TorrentZipInspector: invalid CD range offset=$cdOffsetRel size=$cdSize sliceSize=$effectiveSize")
                return@withContext null
            }

            val cdOffsetAbs = effectiveBase + cdOffsetRel
            val cdPieces = piecesForByteRange(geom, cdOffsetAbs, cdOffsetAbs + cdSize - 1L)
            val cdProg = torrentManager.getPiecesProgress(geom.infoHash, cdPieces)
            Logger.log("TorrentZipInspector: CD offset=$cdOffsetAbs size=$cdSize pieces=$cdPieces alreadyHave=${cdProg?.allHave}")
            if (cdProg?.allHave != true) {
                val cdSentinel = ((cdPieces.minOrNull() ?: 0) - 1).takeIf { it >= 0 }
                if (!awaitPieces(torrentManager, geom, cdPieces, timeoutMs, onStatus, cdSentinel)) {
                    Logger.log("TorrentZipInspector: cdPieces timed out ($cdPieces)")
                    torrentManager.prioritizeExactPieces(geom.infoHash, fileIndex, emptySet(), fallbackMagnet)
                    return@withContext null
                }
            }

            val cdBytes = readFileRange(geom.localFile, cdOffsetAbs, cdSize.toInt()) ?: return@withContext null
            val entries = parseCentralDirectory(cdBytes, baseOffsetInFile = effectiveBase)
            Logger.log("TorrentZipInspector: parsed ${entries.size} ZIP entries!")
            if (entries.isNotEmpty()) {
                memoryIndexCache[cacheKey] = entries
            }

            // Pause piece fetching immediately while the user browses the tree
            torrentManager.prioritizeExactPieces(geom.infoHash, fileIndex, emptySet(), fallbackMagnet)
            entries
        } catch (e: Exception) {
            Logger.log("TorrentZipInspector error: ${e.message}")
            null
        }
    }

    /**
     * Peeks inside a `STORED` (uncompressed) nested `.zip`/`.cbz` [parentEntry] inside a giant
     * remote `.zip` pack without downloading [parentEntry]'s payload! Fetches only 1 header piece
     * to locate its payload offset + 1-2 tail pieces for its internal Central Directory.
     */
    suspend fun inspectNestedStoredZip(
        torrentManager: TorrentServerManager,
        torrentUrl: String,
        infoHash: String,
        fileIndex: Int,
        parentEntry: RemoteZipEntry,
        title: String,
        fallbackMagnet: String? = null,
        timeoutMs: Long = 35_000L,
        onStatus: ((String) -> Unit)? = null,
    ): List<RemoteZipEntry>? = withContext(Dispatchers.IO) {
        if (parentEntry.compressionMethod != METHOD_STORED || parentEntry.compressedSize < 22L) {
            return@withContext null
        }
        try {
            TorrentServerService.start()
            val geom = torrentManager.getFileGeometry(
                url = torrentUrl,
                infoHash = infoHash,
                fileIndex = fileIndex,
                title = title,
                fallbackMagnet = fallbackMagnet,
            ) ?: return@withContext null

            val hdrPieces = piecesForByteRange(geom, parentEntry.localHeaderOffset, parentEntry.localHeaderOffset + 29L)
            onStatus?.invoke("Reading nested ZIP header…")
            if (!awaitPieces(torrentManager, geom, hdrPieces, timeoutMs, onStatus)) {
                return@withContext null
            }
            val hdr = readFileRange(geom.localFile, parentEntry.localHeaderOffset, 30) ?: return@withContext null
            val hb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
            if (hb.int != SIG_LOCAL_HEADER) return@withContext null
            val lNameLen = hb.getShort(26).toInt() and 0xFFFF
            val lExtraLen = hb.getShort(28).toInt() and 0xFFFF
            val nestedDataOffset = parentEntry.localHeaderOffset + 30L + lNameLen + lExtraLen

            inspectRemoteZipEntries(
                torrentManager = torrentManager,
                torrentUrl = torrentUrl,
                infoHash = geom.infoHash,
                fileIndex = fileIndex,
                title = title,
                fallbackMagnet = fallbackMagnet,
                baseOffsetInFile = nestedDataOffset,
                sliceSize = parentEntry.compressedSize,
                timeoutMs = timeoutMs,
                onStatus = onStatus,
            )
        } catch (e: Exception) {
            Logger.log("TorrentZipInspector nested error: ${e.message}")
            null
        }
    }

    private suspend fun awaitPieces(
        torrentManager: TorrentServerManager,
        geom: TorrentServerManager.TorrentFileGeometry,
        pieces: Set<Int>,
        timeoutMs: Long,
        onStatus: ((String) -> Unit)?,
        sentinelPiece: Int? = null,
    ): Boolean {
        if (pieces.isEmpty()) return false
        val already = torrentManager.getPiecesProgress(geom.infoHash, pieces)
        if (already?.allHave == true && geom.localFile.exists()) {
            return true
        }
        torrentManager.prioritizeExactPieces(
            infoHash = geom.infoHash,
            fileIndex = geom.fileIndex,
            pieces = pieces,
            keepAliveSentinelPiece = sentinelPiece,
        )
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val prog = torrentManager.getPiecesProgress(geom.infoHash, pieces)
            if (prog != null) {
                if (prog.allHave) {
                    torrentManager.flushTorrentCache(geom.infoHash)
                    delay(150L)
                    if (geom.localFile.exists()) return true
                }
                val spd = if (prog.downloadRateBytesPerSec > 0L) " · ${SizeFormatter.formatBytes(prog.downloadRateBytesPerSec)}/s" else ""
                val peersLabel = if (prog.numPeers > 0) " · ${prog.numPeers} peers" else ""
                onStatus?.invoke("Fetching ZIP directory (${prog.donePieces}/${prog.totalPieces} pieces$spd$peersLabel)…")
            }
            delay(250L)
        }
        return false
    }

    private fun readFileRange(file: File, offset: Long, length: Int): ByteArray? {
        if (length <= 0 || !file.exists()) return null
        return try {
            RandomAccessFile(file, "r").use { raf ->
                if (offset + length > raf.length()) return null
                val out = ByteArray(length)
                raf.seek(offset)
                raf.readFully(out)
                out
            }
        } catch (e: Exception) {
            Logger.log("TorrentZipInspector readFileRange error: ${e.message}")
            null
        }
    }

    private fun findEocdOffset(tail: ByteArray): Int {
        for (i in (tail.size - 22) downTo 0) {
            if (tail[i] == 0x50.toByte() &&
                tail[i + 1] == 0x4b.toByte() &&
                tail[i + 2] == 0x05.toByte() &&
                tail[i + 3] == 0x06.toByte()
            ) {
                val commentLen = (tail[i + 20].toInt() and 0xFF) or ((tail[i + 21].toInt() and 0xFF) shl 8)
                if (i + 22 + commentLen <= tail.size) {
                    return i
                }
            }
        }
        return -1
    }

    private fun parseCentralDirectory(cdBytes: ByteArray, baseOffsetInFile: Long = 0L): List<RemoteZipEntry> {
        val buf = ByteBuffer.wrap(cdBytes).order(ByteOrder.LITTLE_ENDIAN)
        val entries = mutableListOf<RemoteZipEntry>()
        while (buf.remaining() >= 46) {
            val sig = buf.int
            if (sig != SIG_CENTRAL_DIR) break
            buf.short // version made by
            buf.short // version needed
            val flags = buf.short.toInt() and 0xFFFF
            val method = buf.short.toInt() and 0xFFFF
            buf.short // mod time
            buf.short // mod date
            buf.int // crc32
            var compSize = buf.int.toLong() and 0xFFFFFFFFL
            var uncompSize = buf.int.toLong() and 0xFFFFFFFFL
            val nameLen = buf.short.toInt() and 0xFFFF
            val extraLen = buf.short.toInt() and 0xFFFF
            val commentLen = buf.short.toInt() and 0xFFFF
            buf.short // disk number start
            buf.short // internal attrs
            buf.int // external attrs
            var localHeaderOffset = buf.int.toLong() and 0xFFFFFFFFL

            if (buf.remaining() < nameLen + extraLen + commentLen) break
            val nameBytes = ByteArray(nameLen)
            buf.get(nameBytes)
            val extraBytes = ByteArray(extraLen)
            buf.get(extraBytes)
            if (commentLen > 0) buf.position(buf.position() + commentLen)

            // Parse ZIP64 extra field (header ID 0x0001) if any field is 0xFFFFFFFF
            if (uncompSize == 0xFFFFFFFFL || compSize == 0xFFFFFFFFL || localHeaderOffset == 0xFFFFFFFFL) {
                val eb = ByteBuffer.wrap(extraBytes).order(ByteOrder.LITTLE_ENDIAN)
                while (eb.remaining() >= 4) {
                    val headerId = eb.short.toInt() and 0xFFFF
                    val dataSize = eb.short.toInt() and 0xFFFF
                    if (eb.remaining() < dataSize) break
                    if (headerId == 0x0001) {
                        val endPos = eb.position() + dataSize
                        if (uncompSize == 0xFFFFFFFFL && eb.position() + 8 <= endPos) uncompSize = eb.long
                        if (compSize == 0xFFFFFFFFL && eb.position() + 8 <= endPos) compSize = eb.long
                        if (localHeaderOffset == 0xFFFFFFFFL && eb.position() + 8 <= endPos) localHeaderOffset = eb.long
                        break
                    } else {
                        eb.position(eb.position() + dataSize)
                    }
                }
            }

            val isUtf8 = (flags and 0x0800) != 0
            val rawName = decodeEntryName(nameBytes, isUtf8).replace('\\', '/')
            val isDir = rawName.endsWith("/")
            entries.add(
                RemoteZipEntry(
                    name = rawName.trimEnd('/'),
                    localHeaderOffset = baseOffsetInFile + localHeaderOffset,
                    compressedSize = compSize,
                    uncompressedSize = uncompSize,
                    compressionMethod = method,
                    isDirectory = isDir,
                )
            )
        }
        return entries
    }

    private fun decodeEntryName(bytes: ByteArray, isUtf8Flag: Boolean): String {
        if (isUtf8Flag) return String(bytes, StandardCharsets.UTF_8)
        // Check if valid UTF-8 with non-ASCII chars; otherwise decode as Japanese MS932 (Shift-JIS)
        val utf8 = String(bytes, StandardCharsets.UTF_8)
        return if (!utf8.contains('\uFFFD')) utf8 else String(bytes, MS932)
    }

    /**
     * Extracts ONE single [RemoteZipEntry] atomically (`outFile.tmp` -> `outFile`) from
     * [sparseZipFile] so individual manga pages can stream into `MangaReaderActivity` as soon
     * as their pieces finish downloading.
     */
    fun extractSingleEntryToFile(
        sparseZipFile: File,
        entry: RemoteZipEntry,
        outFile: File,
    ): Boolean {
        if (!sparseZipFile.exists() || entry.isDirectory) return false
        return try {
            outFile.parentFile?.mkdirs()
            val tmpFile = File(outFile.parentFile, "${outFile.name}.tmp")
            val ioBuf = ByteArray(32 * 1024)
            RandomAccessFile(sparseZipFile, "r").use { raf ->
                if (entry.localHeaderOffset + 30L > raf.length()) return false
                raf.seek(entry.localHeaderOffset)
                val hdr = ByteArray(30)
                raf.readFully(hdr)
                val hb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
                if (hb.int != SIG_LOCAL_HEADER) return false
                val lNameLen = hb.getShort(26).toInt() and 0xFFFF
                val lExtraLen = hb.getShort(28).toInt() and 0xFFFF
                val dataOffset = entry.localHeaderOffset + 30L + lNameLen + lExtraLen
                if (dataOffset + entry.compressedSize > raf.length()) return false
                raf.seek(dataOffset)
                writeEntryPayload(raf, entry.compressedSize, entry.compressionMethod, tmpFile, ioBuf)
            }
            if (tmpFile.length() <= 0L) {
                tmpFile.delete()
                return false
            }
            if (!tmpFile.renameTo(outFile)) {
                outFile.delete()
                if (!tmpFile.renameTo(outFile)) {
                    tmpFile.copyTo(outFile, overwrite = true)
                    tmpFile.delete()
                }
            }
            true
        } catch (e: Exception) {
            Logger.log("TorrentZipInspector: extractSingleEntry failed (${entry.name}): ${e.message}")
            false
        }
    }

    /**
     * Extracts ONLY [entries] directly from [sparseZipFile] using random-access seeks, writing
     * image files straight to [targetDir] or unpacking nested archives (`.zip`/`.cbz`/`.rar`/`.7z`)
     * via [nestedArchiveExtractor].
     */
    fun extractEntriesFromSparseZip(
        sparseZipFile: File,
        entries: List<RemoteZipEntry>,
        targetDir: File,
        tempDir: File,
        nestedArchiveExtractor: (File, File) -> Unit,
    ): Boolean {
        if (!sparseZipFile.exists()) return false
        targetDir.mkdirs()
        val canonicalRoot = targetDir.canonicalPath + File.separator
        val ioBuf = ByteArray(32 * 1024)
        var extractedAny = false

        RandomAccessFile(sparseZipFile, "r").use { raf ->
            for (entry in entries) {
                if (entry.isDirectory || entry.name.isBlank()) continue
                val cleanPath = entry.name.replace('\\', '/').trimStart('/')
                val fileName = cleanPath.substringAfterLast('/')
                if (cleanPath.contains("__MACOSX") || fileName.startsWith("._")) continue

                val isImage = NyaaTorrentTreeBuilder.isSupportedImage(fileName)
                val isArchive = NyaaTorrentTreeBuilder.isSupportedArchive(fileName)
                if (!isImage && !isArchive) continue

                raf.seek(entry.localHeaderOffset)
                val hdr = ByteArray(30)
                raf.readFully(hdr)
                val hb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
                if (hb.int != SIG_LOCAL_HEADER) {
                    Logger.log("TorrentZipInspector: bad local header for ${entry.name}")
                    continue
                }
                val lNameLen = hb.getShort(26).toInt() and 0xFFFF
                val lExtraLen = hb.getShort(28).toInt() and 0xFFFF
                val dataOffset = entry.localHeaderOffset + 30L + lNameLen + lExtraLen
                raf.seek(dataOffset)

                if (isImage) {
                    val outFile = File(targetDir, cleanPath)
                    if (!outFile.canonicalPath.startsWith(canonicalRoot)) continue
                    outFile.parentFile?.mkdirs()
                    writeEntryPayload(raf, entry.compressedSize, entry.compressionMethod, outFile, ioBuf)
                    extractedAny = true
                } else if (isArchive) {
                    val ext = NyaaTorrentTreeBuilder.extensionOf(fileName).ifBlank { "zip" }
                    val tempNested = File.createTempFile("nyaa_slice_", ".$ext", tempDir)
                    try {
                        writeEntryPayload(raf, entry.compressedSize, entry.compressionMethod, tempNested, ioBuf)
                        val subDir = if (entries.size > 1) {
                            File(targetDir, fileName.substringBeforeLast('.').ifBlank { "chapter" }).apply { mkdirs() }
                        } else {
                            targetDir
                        }
                        nestedArchiveExtractor(tempNested, subDir)
                        extractedAny = true
                    } finally {
                        runCatching { tempNested.delete() }
                    }
                }
            }
        }
        return extractedAny
    }

    private fun writeEntryPayload(
        raf: RandomAccessFile,
        compressedSize: Long,
        method: Int,
        outFile: File,
        ioBuf: ByteArray,
    ) {
        when (method) {
            METHOD_STORED -> {
                FileOutputStream(outFile).use { fos ->
                    var remaining = compressedSize
                    while (remaining > 0L) {
                        val toRead = minOf(remaining, ioBuf.size.toLong()).toInt()
                        val read = raf.read(ioBuf, 0, toRead)
                        if (read <= 0) break
                        fos.write(ioBuf, 0, read)
                        remaining -= read
                    }
                }
            }
            METHOD_DEFLATED -> {
                val inflater = Inflater(true)
                val outBuf = ByteArray(32 * 1024)
                try {
                    FileOutputStream(outFile).use { fos ->
                        var remaining = compressedSize
                        while (remaining > 0L) {
                            val toRead = minOf(remaining, ioBuf.size.toLong()).toInt()
                            val read = raf.read(ioBuf, 0, toRead)
                            if (read <= 0) break
                            remaining -= read
                            inflater.setInput(ioBuf, 0, read)
                            while (!inflater.needsInput() && !inflater.finished()) {
                                val inflated = inflater.inflate(outBuf)
                                if (inflated > 0) {
                                    fos.write(outBuf, 0, inflated)
                                } else {
                                    break
                                }
                            }
                        }
                        while (!inflater.finished()) {
                            val inflated = inflater.inflate(outBuf)
                            if (inflated <= 0) break
                            fos.write(outBuf, 0, inflated)
                        }
                    }
                } finally {
                    inflater.end()
                }
            }
            else -> throw IllegalStateException("Unsupported ZIP compression method: $method")
        }
    }
}
