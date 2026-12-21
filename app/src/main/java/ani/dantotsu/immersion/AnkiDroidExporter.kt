package ani.dantotsu.immersion

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.core.content.FileProvider
import ani.dantotsu.copyToClipboard
import ani.dantotsu.settings.saving.PrefManager
import ani.dantotsu.settings.saving.PrefName
import ani.dantotsu.util.Logger
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

data class MinedCard(
    val expression: String,
    val reading: String,
    val meaning: String,
    val styledGlossaryHtml: String? = null,
    val sentence: String,
    val sentenceTranslation: String? = null,
    val sourceTitle: String? = null,
    val clipWindow: String? = null,
    val screenshotPath: String? = null,
    val sentenceAudioPath: String? = null,
    val frequencyDisplay: String? = null,
    val matchedSurface: String? = null,
    val dictionaryTitle: String? = null,
    val tags: String? = null,
    val frequencyRank: Int? = null,
    val pitchPositions: String? = null,
    val pitchCategories: String? = null,
    val selectionText: String? = null,
    val audioFileName: String? = null,
    val sentenceAudioFileName: String? = null,
)

enum class AnkiExportOutcome {
    ADDED_DIRECTLY,
    OPENED_ANKIDROID_INTENT,
    COPIED_TO_CLIPBOARD,
    /** AnkiDroid is installed but Dantotsu may not use its database yet; the permission was requested. */
    NEEDS_PERMISSION,
    /** AnkiDroid is installed and allowed, but adding the note failed (see the log). */
    FAILED,
}

/**
 * Exports mined immersion flashcards to AnkiDroid using customizable AnkiFieldMapping rules
 * (supporting Kiku / Lapis / arbitrary custom fields like IsCloze) and Jidoujisho-styled HTML.
 */
object AnkiDroidExporter {
    const val ANKI_PERMISSION = "com.ichi2.anki.permission.READ_WRITE_DATABASE"
    private const val ANKI_PERMISSION_REQUEST_CODE = 9142
    private const val LOCAL_OUTPUT_SEEK_MAX_SEC = 20.0
    private const val HYBRID_SEEK_LEAD_SEC = 5.0
    private const val MAX_UPLOADED_MEDIA_CACHE = 128
    private const val ANKI_AUTHORITY = "com.ichi2.anki.flashcards"
    private val NOTES_URI = Uri.parse("content://$ANKI_AUTHORITY/notes")
    private val DECKS_URI = Uri.parse("content://$ANKI_AUTHORITY/decks")
    private val MODELS_URI = Uri.parse("content://$ANKI_AUTHORITY/models")
    private val MEDIA_URI = Uri.parse("content://$ANKI_AUTHORITY/media")
    private val uploadedMediaCache = object : LinkedHashMap<String, String>(MAX_UPLOADED_MEDIA_CACHE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > MAX_UPLOADED_MEDIA_CACHE
    }

    /**
     * Checks whether the AnkiDroid database permission is granted; if not (e.g. on real AnkiDroid
     * where READ_WRITE_DATABASE is a dangerous runtime permission), requests it and returns false.
     */
    fun ensurePermission(activity: android.app.Activity): Boolean {
        val granted = androidx.core.content.ContextCompat.checkSelfPermission(
            activity,
            ANKI_PERMISSION,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!granted) {
            androidx.core.app.ActivityCompat.requestPermissions(
                activity,
                arrayOf(ANKI_PERMISSION),
                ANKI_PERMISSION_REQUEST_CODE,
            )
        }
        return granted
    }

    fun saveScreenshot(context: Context, bitmap: Bitmap): String? {
        return try {
            val dir = File(context.filesDir, "immersion_media").apply { mkdirs() }
            val file = File(dir, "mine_${System.currentTimeMillis()}.jpg")
            FileOutputStream(file).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 86, out)
            }
            file.absolutePath
        } catch (e: Exception) {
            Logger.log("AnkiDroidExporter: failed to save screenshot: ${e.message}")
            null
        }
    }

    /**
     * Probes a local media file's container `start_time` and `duration` (ms) using FFprobe
     * (falling back to MediaMetadataRetriever for duration). Used to trim keyframe pre-roll
     * from mpv `dump-cache` outputs.
     */
    fun probeMediaTiming(filePath: String): Pair<Long?, Long?> {
        val info = runCatching { FFprobeKit.getMediaInformation(filePath).getMediaInformation() }.getOrNull()
        val startMs = info?.getStartTime()?.toDoubleOrNull()?.let { (it * 1000.0).toLong() }
        var durationMs = info?.getDuration()?.toDoubleOrNull()?.let { (it * 1000.0).toLong() }
        if (durationMs == null || durationMs <= 0L) {
            val retriever = android.media.MediaMetadataRetriever()
            try {
                retriever.setDataSource(filePath)
                durationMs = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            } catch (_: Exception) {
                // Ignore; caller falls back gracefully.
            } finally {
                try {
                    retriever.release()
                } catch (_: Exception) {
                }
            }
        }
        return startMs to durationMs
    }

    /**
     * Extracts a compact MP3 (falling back to M4A) sentence audio clip from a local file or HTTP
     * video stream using FFmpegKit. Safe to call on Dispatchers.IO.
     */
    fun extractSentenceAudio(
        context: Context,
        mediaUrl: String,
        headers: Map<String, String>,
        startMs: Long,
        endMs: Long,
    ): String? {
        val cleanUrl = toFfmpegInput(context, mediaUrl.trim()) ?: return null
        if (cleanUrl.isEmpty() || endMs <= startMs) return null

        // HLS: fetch just the needed segments with the app's own HTTP client and cut the clip from
        // that local file. FFmpeg's own HLS requests fail on encrypted streams (see HlsClipDownloader).
        if (cleanUrl.startsWith("http", ignoreCase = true) && cleanUrl.contains(".m3u8", ignoreCase = true)) {
            val clip = HlsClipDownloader.download(cleanUrl, headers, startMs.coerceAtLeast(0L), endMs, context.cacheDir)
            if (clip != null) {
                try {
                    val local = extractSentenceAudio(
                        context = context,
                        mediaUrl = clip.file.absolutePath,
                        headers = emptyMap(),
                        startMs = clip.offsetMs,
                        endMs = clip.offsetMs + (endMs - startMs.coerceAtLeast(0L)),
                    )
                    if (local != null) return local
                } finally {
                    clip.file.delete()
                }
            }
        }

        val dir = File(context.filesDir, "immersion_media").apply { mkdirs() }
        val clampedStartMs = startMs.coerceAtLeast(0L)
        val durationSec = ((endMs - clampedStartMs).coerceIn(500L, 25_000L)) / 1000.0
        val startSec = clampedStartMs / 1000.0
        val ts = System.currentTimeMillis()
        val isHttp = cleanUrl.startsWith("http://", ignoreCase = true) ||
            cleanUrl.startsWith("https://", ignoreCase = true)

        val caFile = File(context.filesDir, "mpv_config/cacert.pem").takeIf { it.exists() }?.absolutePath
        val isAdaptive = cleanUrl.contains(".m3u8", ignoreCase = true) || cleanUrl.contains(".mpd", ignoreCase = true)

        // The bundled FFmpegKit build has no audio encoders (only mjpeg and png), so the clip is cut
        // by copying the source's audio as it is: AAC into .m4a, anything else into .mka. The encoder
        // attempts stay last for builds that do have them.
        for (mode in AudioClipMode.entries) {
            val out = File(dir, "audio_$ts.${mode.extension}")
            val args = buildAudioArgs(cleanUrl, headers, isHttp, isAdaptive, startSec, durationSec, out.absolutePath, mode, caFile)
            if (runFfmpegAudio(args, out)) return out.absolutePath
            runCatching { out.delete() }
            // Encoding a network source again only repeats the download that just failed or timed out.
            if (isHttp && mode == AudioClipMode.COPY_MKA) return null
        }
        return null
    }

    private enum class AudioClipMode(val extension: String) {
        COPY_M4A("m4a"),
        COPY_MKA("mka"),
        ENCODE_AAC("m4a"),
        ENCODE_MP3("mp3"),
    }

    /** FFmpeg cannot open content:// or file:// URIs directly: map them to a SAF handle or a plain path. */
    private fun toFfmpegInput(context: Context, url: String): String? = when {
        url.startsWith("content://", ignoreCase = true) -> runCatching {
            FFmpegKitConfig.getSafParameterForRead(context, Uri.parse(url))
        }.onFailure { Logger.log("AnkiDroidExporter: no SAF handle for audio source: ${it.message}") }.getOrNull()
        url.startsWith("file://", ignoreCase = true) -> Uri.parse(url).path
        url.startsWith("fd://", ignoreCase = true) -> null
        else -> url
    }

    private fun buildAudioArgs(
        url: String,
        headers: Map<String, String>,
        isHttp: Boolean,
        isAdaptive: Boolean,
        startSec: Double,
        durationSec: Double,
        outPath: String,
        mode: AudioClipMode,
        caFile: String?,
    ): Array<String> = buildList {
        add("-nostdin")
        add("-y")
        if (isHttp) {
            // FFmpeg has no system CA store on Android ("certificate verify failed"). Use the bundle mpv
            // uses when it is there; the clip comes from the stream the player already opened.
            add("-tls_verify")
            add("0")
            if (caFile != null) {
                add("-ca_file")
                add(caFile)
            }
        }
        if (isHttp && headers.isNotEmpty()) {
            val headerBlob = headers.entries.joinToString("\r\n") { "${it.key}: ${it.value}" } + "\r\n"
            add("-headers")
            add(headerBlob)
        }
        if (isHttp && !isAdaptive) {
            add("-reconnect")
            add("1")
            add("-reconnect_streamed")
            add("1")
            add("-reconnect_delay_max")
            add("2")
        }
        // Seeking accuracy:
        // - Short local clips (<= 20s, e.g. cache dumps or downloaded HLS ranges) or near-zero HTTP
        //   offsets use output `-ss` AFTER `-i` for exact AAC/MP3 audio-frame cuts without video
        //   keyframe snapping.
        // - Deeper offsets use hybrid two-stage seeking: coarse input `-ss` 5s early for fast
        //   random access + fine output `-ss` after `-i` for frame-exact cuts.
        val directOutputSeek = (!isHttp && startSec <= LOCAL_OUTPUT_SEEK_MAX_SEC) ||
            (isHttp && startSec <= HYBRID_SEEK_LEAD_SEC)
        val inputSeekSec = if (directOutputSeek || startSec <= 0.0) 0.0 else (startSec - HYBRID_SEEK_LEAD_SEC).coerceAtLeast(0.0)
        val outputSeekSec = if (startSec <= 0.0) 0.0 else (startSec - inputSeekSec).coerceAtLeast(0.0)

        if (inputSeekSec > 0.0) {
            add("-accurate_seek")
            add("-ss")
            add(String.format(Locale.ROOT, "%.3f", inputSeekSec))
        }
        add("-i")
        add(url)
        if (outputSeekSec > 0.0) {
            add("-ss")
            add(String.format(Locale.ROOT, "%.3f", outputSeekSec))
        }
        add("-t")
        add(String.format(Locale.ROOT, "%.3f", durationSec))
        add("-avoid_negative_ts")
        add("make_zero")
        add("-vn")
        add("-sn")
        add("-map")
        add("0:a:0")
        when (mode) {
            AudioClipMode.COPY_M4A -> {
                add("-c:a")
                add("copy")
                // AAC from a .ts or HLS stream is in ADTS framing, which MP4 cannot hold as it is.
                add("-bsf:a")
                add("aac_adtstoasc")
                add("-movflags")
                add("+faststart")
            }
            AudioClipMode.COPY_MKA -> {
                add("-c:a")
                add("copy")
            }
            AudioClipMode.ENCODE_AAC, AudioClipMode.ENCODE_MP3 -> {
                add("-ac")
                add("1")
                add("-ar")
                add("24000")
                add("-c:a")
                add(if (mode == AudioClipMode.ENCODE_MP3) "libmp3lame" else "aac")
                add("-b:a")
                add("64k")
                if (mode == AudioClipMode.ENCODE_AAC) {
                    add("-movflags")
                    add("+faststart")
                }
            }
        }
        add(outPath)
    }.toTypedArray()

    private fun runFfmpegAudio(args: Array<String>, outFile: File): Boolean {
        return try {
            // A stream that keeps failing (segments, keys) can make FFmpeg retry for minutes while the
            // Mine button spins: give up after 25 seconds.
            val done = java.util.concurrent.CountDownLatch(1)
            val session = FFmpegKit.executeWithArgumentsAsync(args) { done.countDown() }
            if (!done.await(25, java.util.concurrent.TimeUnit.SECONDS)) {
                FFmpegKit.cancel(session.getSessionId())
                Logger.log("AnkiDroidExporter: audio extract timed out")
                return false
            }
            val rc = session.getReturnCode()
            val ok = ReturnCode.isSuccess(rc) && outFile.exists() && outFile.length() > 256L
            if (!ok) {
                Logger.log("AnkiDroidExporter: audio extract failed (rc=$rc): ${session.getOutput()?.takeLast(240)}")
            }
            ok
        } catch (e: Exception) {
            Logger.log("AnkiDroidExporter: audio extract error: ${e.message}")
            false
        }
    }

    fun detectModelFieldNames(context: Context): List<String> {
        val preferred = PrefManager.getVal<String>(PrefName.ImmersionAnkiModel).trim()
        return runCatching {
            findModelDetails(context.contentResolver, preferred)?.second.orEmpty()
        }.getOrDefault(emptyList())
    }

    fun export(
        context: Context,
        card: MinedCard,
        allowInteractiveFallback: Boolean = true,
    ): AnkiExportOutcome {
        val deckName = PrefManager.getVal<String>(PrefName.ImmersionAnkiDeck).trim().ifEmpty { "Dantotsu Immersion" }
        val modelName = PrefManager.getVal<String>(PrefName.ImmersionAnkiModel).trim()

        val ankiInstalled = context.packageManager.resolveContentProvider(ANKI_AUTHORITY, 0) != null
        if (ankiInstalled) {
            // Without the database permission the only fallback was AnkiDroid's "add note" screen, which
            // cannot fill a Kiku/Lapis note and ignores the deck: ask for the permission instead.
            if (!hasPermission(context)) {
                context.findActivity()?.let { activity ->
                    activity.runOnUiThread { ensurePermission(activity) }
                }
                return AnkiExportOutcome.NEEDS_PERMISSION
            }
            val added = tryInsertViaContentProvider(context, card, deckName, modelName)
            AnkiKnownWordsStore.getInstance(context).recordMinedCard(card, exportedToAnki = added)
            return if (added) AnkiExportOutcome.ADDED_DIRECTLY else AnkiExportOutcome.FAILED
        }
        AnkiKnownWordsStore.getInstance(context).recordMinedCard(card, exportedToAnki = false)

        if (allowInteractiveFallback && trySendFlashcardIntent(context, card, deckName)) {
            return AnkiExportOutcome.OPENED_ANKIDROID_INTENT
        }

        if (allowInteractiveFallback) {
            val rules = AnkiFieldMapping.loadRules()
            val tsv = rules.joinToString("\t") { r ->
                AnkiFieldMapping.renderTemplate(r.valueTemplate, card, null)
                    .replace("\t", " ")
                    .replace("\n", "<br>")
            }
            copyToClipboard(tsv, false)
        }
        return AnkiExportOutcome.COPIED_TO_CLIPBOARD
    }

    private fun hasPermission(context: Context): Boolean =
        androidx.core.content.ContextCompat.checkSelfPermission(context, ANKI_PERMISSION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    private tailrec fun Context.findActivity(): android.app.Activity? = when (this) {
        is android.app.Activity -> this
        is android.content.ContextWrapper -> baseContext.findActivity()
        else -> null
    }

    private fun tryInsertViaContentProvider(
        context: Context,
        card: MinedCard,
        deckName: String,
        modelName: String,
    ): Boolean {
        return try {
            val resolver = context.contentResolver
            val deckId = findOrCreateDeckId(resolver, deckName) ?: return false
            val modelDetails = findModelDetails(resolver, modelName) ?: return false
            val (modelId, realFieldNames) = modelDetails

            val ankiMediaName = card.screenshotPath?.let { uploadMediaToAnki(context, File(it)) }
            val ankiAudioName = card.sentenceAudioPath?.let { uploadMediaToAnki(context, File(it)) }
                ?: card.sentenceAudioFileName
            val ankiWordAudioName = card.audioFileName
                ?: WordAudioFetcher.fetch(context, card.expression, card.reading)?.let { path ->
                    val file = File(path)
                    uploadMediaToAnki(context, file, reuseUpload = false).also { runCatching { file.delete() } }
                }
            val cardWithMedia = card.copy(
                sentenceAudioFileName = ankiAudioName,
                audioFileName = ankiWordAudioName,
            )
            val fields = buildFieldsForModel(cardWithMedia, realFieldNames, ankiMediaName)
            val cv = ContentValues().apply {
                put("mid", modelId)
                put("flds", fields.joinToString("\u001F"))
                put("tags", "dantotsu-immersion")
            }
            val inserted = resolver.insert(NOTES_URI, cv) ?: return false
            moveNoteCardsToDeck(resolver, inserted, deckId)
            true
        } catch (e: Exception) {
            Logger.log("AnkiDroidExporter: direct API unavailable (${e.message})")
            false
        }
    }

    /**
     * AnkiDroid files a new note's cards under the note type's last-used deck (for Lapis/Kiku that is
     * often "Mining"). Cards can only be moved one by one, through notes/<id>/cards/<ord>, the way
     * AnkiDroid's own AddContentApi does it; updating notes/<id>/cards without the ord does nothing.
     */
    private fun moveNoteCardsToDeck(resolver: android.content.ContentResolver, noteUri: Uri, deckId: Long) {
        val cardsUri = Uri.withAppendedPath(noteUri, "cards")
        val ords = mutableListOf<String>()
        resolver.query(cardsUri, null, null, null, null)?.use { c ->
            val ordIdx = c.getColumnIndex("ord")
            while (c.moveToNext()) {
                if (ordIdx >= 0) c.getString(ordIdx)?.let { ords += it }
            }
        }
        if (ords.isEmpty()) ords += "0"
        val moveCv = ContentValues().apply { put("deck_id", deckId) }
        for (ord in ords) {
            runCatching { resolver.update(Uri.withAppendedPath(cardsUri, ord), moveCv, null, null) }
                .onFailure { Logger.log("AnkiDroidExporter: could not move card $ord to deck $deckId: ${it.message}") }
        }
    }

    private fun uploadMediaToAnki(
        context: Context,
        file: File,
        reuseUpload: Boolean = true,
    ): String? {
        if (!file.exists() || file.length() <= 0L) return null
        val cacheKey = if (reuseUpload) "${file.absolutePath}|${file.length()}|${file.lastModified()}" else null
        if (cacheKey != null) {
            synchronized(uploadedMediaCache) {
                uploadedMediaCache[cacheKey]?.let { return it }
            }
        }
        return try {
            val contentUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.provider",
                file,
            )
            val targetPackages = linkedSetOf("com.ichi2.anki").apply {
                context.packageManager.resolveContentProvider(ANKI_AUTHORITY, 0)?.packageName?.let { add(it) }
            }
            targetPackages.forEach { pkg ->
                runCatching {
                    context.grantUriPermission(pkg, contentUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            val cv = ContentValues().apply {
                put("file_uri", contentUri.toString())
                put("preferred_name", file.nameWithoutExtension)
            }
            val uri = context.contentResolver.insert(MEDIA_URI, cv)
            val storedName = uri?.lastPathSegment?.takeIf { it.isNotBlank() }
            if (storedName == null) {
                Logger.log("AnkiDroidExporter: media upload returned null uri for ${file.name}")
            } else if (cacheKey != null) {
                synchronized(uploadedMediaCache) {
                    uploadedMediaCache[cacheKey] = storedName
                }
            }
            storedName
        } catch (e: Exception) {
            Logger.log("AnkiDroidExporter: media upload failed for ${file.name}: ${e.message}")
            null
        }
    }

    private fun findOrCreateDeckId(resolver: android.content.ContentResolver, deckName: String): Long? {
        resolver.query(DECKS_URI, arrayOf("deck_id", "deck_name"), null, null, null)?.use { c ->
            while (c.moveToNext()) {
                if (c.getString(1).equals(deckName, ignoreCase = true)) {
                    return c.getLong(0)
                }
            }
        }
        val created = resolver.insert(DECKS_URI, ContentValues().apply { put("deck_name", deckName) })
        return created?.lastPathSegment?.toLongOrNull()
    }

    /**
     * The note type named in settings; when none is named (or the name matches none), the note type whose
     * fields best fit the field mapping. Taking the first note type instead filed cards as plain "Basic"
     * notes even with Kiku/Lapis installed.
     */
    private fun findModelDetails(
        resolver: android.content.ContentResolver,
        preferredName: String,
    ): Pair<Long, List<String>>? {
        val models = mutableListOf<Triple<Long, String, List<String>>>()
        resolver.query(MODELS_URI, arrayOf("_id", "name", "field_names"), null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val names = c.getString(2)?.split("\u001F")?.filter { it.isNotBlank() }.orEmpty()
                    .ifEmpty { listOf("Front", "Back") }
                models += Triple(c.getLong(0), c.getString(1).orEmpty(), names)
            }
        }
        if (models.isEmpty()) return null
        val wanted = preferredName.trim()
        if (wanted.isNotEmpty()) {
            models.firstOrNull { it.second.trim().equals(wanted, ignoreCase = true) }
                ?.let { return it.first to it.third }
        }
        val ruleNames = (AnkiFieldMapping.loadRules() + AnkiFieldMapping.kikuPreset())
            .map { it.fieldName.trim().lowercase() }.toSet()
        val best = models.maxByOrNull { m -> m.third.count { it.trim().lowercase() in ruleNames } }
            ?.takeIf { m -> m.third.count { it.trim().lowercase() in ruleNames } >= 3 }
            ?: models.first()
        return best.first to best.third
    }

    private fun buildFieldsForModel(
        card: MinedCard,
        realFieldNames: List<String>,
        mediaFileName: String?,
    ): List<String> {
        val rules = AnkiFieldMapping.rulesForModel(realFieldNames)
        val rulesByLower = rules.associateBy { it.fieldName.trim().lowercase() }

        // First try exact field-name matching (ideal for Kiku, Lapis, and custom note types).
        var matchedAny = false
        val mapped = realFieldNames.map { fieldName ->
            val rule = rulesByLower[fieldName.trim().lowercase()]
            if (rule != null) {
                matchedAny = true
                AnkiFieldMapping.renderTemplate(rule.valueTemplate, card, mediaFileName)
            } else {
                ""
            }
        }
        if (matchedAny) return mapped

        // Fallback for generic Basic (2-field) models.
        if (realFieldNames.size <= 2) {
            val front = if (card.sentence.isNotBlank()) "${card.expression}<br><small>${card.sentence}</small>" else card.expression
            return listOf(front, buildBackHtml(card, mediaFileName))
        }
        return realFieldNames.indices.map { idx ->
            rules.getOrNull(idx)?.let { AnkiFieldMapping.renderTemplate(it.valueTemplate, card, mediaFileName) }.orEmpty()
        }
    }

    private fun buildBackHtml(card: MinedCard, mediaFileName: String?): String = buildString {
        val gloss = card.styledGlossaryHtml?.takeIf { it.isNotBlank() } ?: card.meaning
        append(gloss)
        if (card.sentence.isNotBlank()) {
            append("<br><br>${JidoujishoFormatter.highlightWordInSentenceHtml(card.sentence, card.expression)}")
        }
        if (!card.sentenceTranslation.isNullOrBlank()) {
            append("<br><i>${card.sentenceTranslation}</i>")
        }
        if (!mediaFileName.isNullOrBlank()) {
            append("<br><img src=\"$mediaFileName\">")
        }
        if (!card.audioFileName.isNullOrBlank()) {
            append("<br>[sound:${card.audioFileName}]")
        }
        if (!card.sentenceAudioFileName.isNullOrBlank()) {
            append("<br>[sound:${card.sentenceAudioFileName}]")
        }
        val meta = listOfNotNull(card.sourceTitle?.takeIf { it.isNotBlank() }, card.clipWindow?.takeIf { it.isNotBlank() })
            .joinToString(" • ")
        if (meta.isNotBlank()) {
            append("<br><small>$meta</small>")
        }
    }

    private fun trySendFlashcardIntent(context: Context, card: MinedCard, deckName: String): Boolean {
        val pm = context.packageManager
        val intent = Intent("org.openintents.action.CREATE_FLASHCARD").apply {
            putExtra("SOURCE_LANGUAGE", "ja")
            putExtra("TARGET_LANGUAGE", "en")
            putExtra("SOURCE_TEXT", card.expression)
            putExtra("TARGET_TEXT", buildBackHtml(card, null))
            putExtra("DECK_NAME", deckName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return if (intent.resolveActivity(pm) != null) {
            context.startActivity(intent)
            true
        } else {
            false
        }
    }
}
