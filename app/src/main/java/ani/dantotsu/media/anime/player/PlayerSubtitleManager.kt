package ani.dantotsu.media.anime.player

import android.graphics.Typeface
import android.net.Uri
import android.util.Log
import android.util.TypedValue
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.res.ResourcesCompat
import androidx.lifecycle.lifecycleScope
import ani.dantotsu.R
import ani.dantotsu.connections.subtitles.JimakuSub
import ani.dantotsu.connections.subtitles.JimakuSubtitles
import ani.dantotsu.connections.subtitles.OpenSubRestItem
import ani.dantotsu.connections.subtitles.OpenSubtitlesRestApi
import ani.dantotsu.connections.subtitles.StremioSub
import ani.dantotsu.connections.subtitles.SubSourceSub
import ani.dantotsu.connections.subtitles.SubSourceSubtitles
import ani.dantotsu.connections.subtitles.WyzieSub
import ani.dantotsu.defaultHeaders
import ani.dantotsu.media.Media
import ani.dantotsu.media.MediaDetailsViewModel
import ani.dantotsu.media.anime.EpisodeSubtitleStore
import ani.dantotsu.media.anime.MpvPlayerActivity
import ani.dantotsu.media.anime.mpv.DantotsuPlayerView
import ani.dantotsu.media.anime.mpv.ExternalSubtitle
import ani.dantotsu.media.anime.mpv.MpvVideoView
import ani.dantotsu.media.anime.mpv.SubtitleTrack
import ani.dantotsu.others.LanguageMapper
import ani.dantotsu.others.Xubtitle
import ani.dantotsu.parsers.Subtitle
import ani.dantotsu.parsers.SubtitleType
import ani.dantotsu.settings.saving.PrefManager
import ani.dantotsu.settings.saving.PrefName
import ani.dantotsu.snackString
import ani.dantotsu.util.Logger
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.util.Locale

data class SubtitleCue(
    val startMs: Long,
    val endMs: Long,
    val text: String,
)

class PlayerSubtitleManager(
    private val activity: AppCompatActivity,
    private val playerView: DantotsuPlayerView,
    private val customSubtitleView: Xubtitle,
    private val model: MediaDetailsViewModel,
    private val getMpv: () -> MpvVideoView?
) {

    var subtitleDelayMs: Long = PrefManager.getVal<Int>(PrefName.MpvSubDelay).toLong()
        private set
    var audioDelayMs: Long = PrefManager.getVal<Int>(PrefName.MpvAudioDelay).toLong()
        private set

    fun effectiveSubtitleDelayMs(): Long = getMpv()?.getSubtitleDelayMs() ?: subtitleDelayMs
    fun effectiveAudioDelayMs(): Long = getMpv()?.getAudioDelayMs() ?: audioDelayMs

    var activeSubtitleDisplayName: String? = null
        private set
    var activeSubtitleId: String? = null
        private set

    private var currentActiveSubFile: File? = null
    private var currentActiveSubRawContent: String? = null
    private var currentActiveSubFormat: String = "SRT"
    private var currentActiveSubLang: String = ""
    private var currentActiveSubMimeType: String = MIME_SRT
    private var serverSubJob: Job? = null

    @Volatile private var parsedCues: List<SubtitleCue> = emptyList()
    @Volatile private var parsedCuesSourcePath: String? = null
    @Volatile private var parsedCuesSourceUrl: String? = null

    @Volatile var pendingSubtitleLabel: String? = null
    @Volatile var pendingSubtitleUrl: String? = null
    @Volatile var pendingTrackId: String? = null
    @Volatile private var pendingRestoredSub: (() -> Unit)? = null
    /** Default-language auto selection. Setting a new label (a new video) re-enables auto selection. */
    @Volatile var initialSubtitleLabel: String? = null
        set(value) {
            field = value
            if (value != null) autoSelectSuppressed = false
        }

    /** True after the user picked "Subtitles Off": no track may be selected automatically until they pick one. */
    @Volatile private var autoSelectSuppressed = false

    private val loadedFontNames = mutableSetOf<String>()

    fun setActiveServerSubtitle(sub: Subtitle?) {
        if (sub == null) {
            currentActiveSubFile = null
            currentActiveSubRawContent = null
            activeSubtitleDisplayName = null
            activeSubtitleId = null
            clearParsedCues()
            serverSubJob?.cancel()
            return
        }
        val formatStr = subtitleTypeToFormat(sub.type)
        val mimeType = subtitleTypeToMime(sub.type)
        currentActiveSubFormat = formatStr
        currentActiveSubLang = sub.language
        currentActiveSubMimeType = mimeType
        activeSubtitleDisplayName = "${sub.language} [Server]"
        activeSubtitleId = sub.language

        serverSubJob?.cancel()
        val rawUrl = sub.file.url
        val resolvedUrl = resolveSubtitleUrl(rawUrl, "", "")
        if (resolvedUrl.isNotBlank()) {
            fetchAndCacheServerSub(sub, resolvedUrl, formatStr)
        }
    }

    private fun subtitleTypeToFormat(type: SubtitleType): String {
        return when (type) {
            SubtitleType.ASS -> "ASS"
            SubtitleType.VTT -> "VTT"
            SubtitleType.SRT -> "SRT"
            else -> "SRT"
        }
    }

    private fun subtitleTypeToMime(type: SubtitleType): String {
        return when (type) {
            SubtitleType.ASS -> MIME_ASS
            SubtitleType.VTT -> MIME_VTT
            SubtitleType.SRT -> MIME_SRT
            else -> MIME_SRT
        }
    }

    private fun fetchAndCacheServerSub(sub: Subtitle, resolvedUrl: String, formatStr: String) {
        serverSubJob = activity.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val client = Injekt.get<NetworkHelper>().client
                val requestBuilder = Request.Builder().url(resolvedUrl)
                defaultHeaders.forEach { (k, v) -> requestBuilder.addHeader(k, v) }
                sub.file.headers.forEach { (k, v) -> requestBuilder.addHeader(k, v) }
                client.newCall(requestBuilder.build()).execute().use { response ->
                    if (response.isSuccessful) {
                        val content = response.body.string()
                        if (!content.isNullOrBlank()) {
                            val ext = when (formatStr) {
                                "ASS" -> "ass"
                                "VTT" -> "vtt"
                                else -> "srt"
                            }
                            val file = File(activity.cacheDir, "server_sub_${sub.language.hashCode()}.$ext")
                            file.writeText(content)
                            currentActiveSubFile = file
                            currentActiveSubRawContent = content
                            updateParsedCues(content, formatStr, file.absolutePath, resolvedUrl)
                        }
                    }
                }
            } catch (e: Exception) {
                Logger.log("PlayerSubtitleManager: Server sub cache error: ${e.message}")
            }
        }
    }

    /** Translates the currently active external/server subtitle and loads the result as a new track. */
    fun translateActiveSubtitle(
        targetLang: String,
        targetName: String,
        onProgress: (Float) -> Unit,
        onFinished: () -> Unit
    ) {
        val raw = currentActiveSubRawContent
        if (raw.isNullOrBlank()) {
            snackString("Pick an external or server subtitle first (embedded tracks can't be translated)", activity)
            onFinished()
            return
        }
        val format = currentActiveSubFormat
        val mime = currentActiveSubMimeType
        val sourceName = activeSubtitleDisplayName?.takeIf { it.isNotBlank() } ?: "Subtitle"
        activity.lifecycleScope.launch {
            try {
                val ext = format.lowercase(Locale.ROOT).takeIf { it in setOf("srt", "vtt", "ass") } ?: "srt"
                val file = File(activity.cacheDir, "translated_${targetLang}_${raw.hashCode()}.$ext")
                // Re-selecting a language that was already translated is instant.
                if (!file.exists() || file.length() == 0L) {
                    val translated = SubtitleTranslator.translate(raw, format, targetLang, onProgress)
                    withContext(Dispatchers.IO) { file.writeText(translated) }
                }
                applySubtitleFromFile(
                    file = file,
                    lang = targetLang,
                    mimeType = mime,
                    displayName = "$sourceName → $targetName",
                    id = file.name,
                    provider = "Translated"
                )
            } catch (e: Exception) {
                Logger.log(e)
                snackString("Translation failed: ${e.message}", activity)
            } finally {
                onFinished()
            }
        }
    }

    fun setSubtitleDelay(delayMs: Long) {
        subtitleDelayMs = delayMs
        getMpv()?.setSubDelaySeconds(delayMs / 1000.0)
        Logger.log("PlayerSubtitleManager: Subtitle delay set to ${delayMs}ms")
    }

    fun setAudioDelay(delayMs: Long) {
        audioDelayMs = delayMs
        getMpv()?.setAudioDelaySeconds(delayMs / 1000.0)
        Logger.log("PlayerSubtitleManager: Audio delay set to ${delayMs}ms")
    }

    fun loadLocalFonts() {
        runCatching {
            val targetFontsDir = File(activity.filesDir, "mpv_config/fonts").apply { mkdirs() }
            val fontDirs = buildList {
                add(File(activity.filesDir, "mpv/fonts"))
                add(File(activity.filesDir, "fonts"))
                activity.cacheDir.listFiles()?.forEach { dir ->
                    if (dir.isDirectory && dir.name.contains("font", ignoreCase = true)) {
                        add(dir)
                    }
                }
            }
            fontDirs.forEach { dir ->
                if (dir.isDirectory) {
                    dir.walkTopDown()
                        .filter {
                            it.isFile && (
                                it.extension.equals("ttf", true) ||
                                    it.extension.equals("otf", true) ||
                                    it.extension.equals("ttc", true)
                                )
                        }
                        .forEach { file ->
                            if (loadedFontNames.add(file.name)) {
                                val dest = File(targetFontsDir, file.name)
                                if (!dest.exists() || dest.length() != file.length()) {
                                    file.copyTo(dest, overwrite = true)
                                }
                            }
                        }
                }
            }
        }
    }

    companion object {
        const val MIME_VTT = "text/vtt"
        const val MIME_ASS = "text/x-ssa"
        const val MIME_TTML = "application/ttml+xml"
        const val MIME_SRT = "application/x-subrip"

        private val LOOPBACK = setOf("127.0.0.1", "localhost", "::1", "[::1]", "0.0.0.0")
        private const val CUE_SEARCH_MARGIN_MS = 4_000L
        private val SUB_TAG_REGEX = Regex("""\{[^}]*\}|<[^>]+>""")
        private val ASS_DRAWING_REGEX = Regex("""\{\\[^}]*p[1-9]""")
        private val ASS_TIME_REGEX = Regex("""(\d+):(\d{2}):(\d{2})[.,](\d{1,3})""")
        private val SRT_VTT_TIMING_REGEX = Regex(
            """(\d{1,2}:)?(\d{1,2}):(\d{2})[.,](\d{1,3})\s*-->\s*(\d{1,2}:)?(\d{1,2}):(\d{2})[.,](\d{1,3})"""
        )
        private fun String.isHttp() = startsWith("http://", true) || startsWith("https://", true)

        private fun decodeParam(raw: String): String? {
            val once = runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrNull() ?: return null
            if (once.isHttp()) return once
            return runCatching { URLDecoder.decode(once, "UTF-8") }.getOrNull()?.takeIf { it.isHttp() }
        }

        fun unwrapProxyUrl(url: String): String {
            var current = url
            repeat(5) {
                val uri = runCatching { URI(current) }.getOrNull() ?: return current
                if (uri.host !in LOOPBACK) return current
                current = uri.rawQuery.orEmpty().split('&')
                    .mapNotNull { it.substringAfter('=', "").takeIf(String::isNotEmpty) }
                    .firstNotNullOfOrNull { decodeParam(it) } ?: return current
            }
            return current
        }

        fun resolveSubtitleUrl(subtitleUrl: String, vararg baseUrls: String): String {
            val unwrapped = unwrapProxyUrl(subtitleUrl)
            val subtitleUri = runCatching { URI(unwrapped) }.getOrElse {
                Logger.log("Failed to parse subtitle URL '$unwrapped': ${it.message}")
                return unwrapped
            }
            if (subtitleUri.isAbsolute) return unwrapProxyUrl(subtitleUri.toString())

            baseUrls.forEach { baseUrl ->
                val resolved = runCatching {
                    if (baseUrl.isBlank()) null else URI(baseUrl).resolve(subtitleUri).takeIf { it.isAbsolute }?.toString()
                }.getOrNull()
                if (!resolved.isNullOrBlank()) return unwrapProxyUrl(resolved)
            }
            return unwrapped
        }

        fun buildSubtitleId(index: Int, language: String, url: String): String {
            val normalizedLanguage = language.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "_")
            val normalizedUrlTail = runCatching { URI(url).path.substringAfterLast('/').ifBlank { "track" } }
                .getOrDefault("track")
                .lowercase(Locale.ROOT)
                .replace(Regex("[^a-z0-9]+"), "_")
            return "ext_sub_${index}_${normalizedLanguage}_${normalizedUrlTail}"
        }
    }

    private fun isForcedOrSignsLabel(label: String?): Boolean {
        if (label.isNullOrBlank()) return false
        return Regex("""(?i)\b(forced|signs(?:\s*(?:&|and)?\s*songs?)?|songs?)\b""").containsMatchIn(label)
    }

    private fun isTargetSubtitleMatch(language: String, targetLabel: String?): Boolean {
        if (targetLabel.isNullOrBlank()) return false
        if (language.equals(targetLabel, ignoreCase = true) || language.contains(targetLabel, ignoreCase = true)) return true
        if (targetLabel.equals("English", ignoreCase = true) ||
            Regex("""(?i)^en(?:g)?$""").matches(targetLabel.trim())
        ) {
            if (language.contains("English", ignoreCase = true) || language.contains("Eng", ignoreCase = true)) return true
            return Regex("""(?i)(?:^|[^a-zA-Z])(en|eng)(?:[^a-zA-Z]|$)""").containsMatchIn(language)
        }
        return false
    }

    private fun selectPreferredServerSubtitle(subtitles: List<Subtitle>, targetLabel: String?): Subtitle? {
        if (targetLabel.isNullOrBlank() || subtitles.isEmpty()) return null
        val wantForced = isForcedOrSignsLabel(targetLabel)
        val nonForced = if (wantForced) subtitles else subtitles.filterNot { isForcedOrSignsLabel(it.language) }
        return nonForced.firstOrNull { it.language.equals(targetLabel, ignoreCase = true) }
            ?: nonForced.firstOrNull { isTargetSubtitleMatch(it.language, targetLabel) }
            ?: subtitles.firstOrNull { it.language.equals(targetLabel, ignoreCase = true) }
            ?: subtitles.firstOrNull { isTargetSubtitleMatch(it.language, targetLabel) }
    }

    fun buildExternalSubtitles(
        subtitles: List<Subtitle>,
        embedUrl: String,
        currentVideoUrl: String,
        hasExtSubtitles: Boolean,
        defaultSubLanguage: String? = null
    ): List<ExternalSubtitle> {
        loadLocalFonts()
        val targetLabel = defaultSubLanguage ?: initialSubtitleLabel
        val disableAutoSelect = targetLabel.isNullOrBlank() || targetLabel.equals("None", ignoreCase = true)
        val preferredSub = if (pendingSubtitleLabel == null && !disableAutoSelect) {
            selectPreferredServerSubtitle(subtitles, targetLabel)
        } else {
            null
        }
        return subtitles.mapIndexedNotNull { index, subtitle ->
            val rawUrl = if (!hasExtSubtitles) currentVideoUrl else subtitle.file.url
            if (rawUrl.isBlank()) return@mapIndexedNotNull null
            val resolvedSubtitleUrl = unwrapProxyUrl(resolveSubtitleUrl(rawUrl, embedUrl, currentVideoUrl))
            val subtitleLangCodeRaw = LanguageMapper.getLanguageCode(subtitle.language)
            val subtitleLanguageCode =
                subtitleLangCodeRaw.takeUnless { it.equals("all", ignoreCase = true) || it.isBlank() } ?: "und"
            if (preferredSub === subtitle && pendingSubtitleLabel == null) {
                pendingSubtitleLabel = subtitle.language
                pendingSubtitleUrl = resolvedSubtitleUrl
            }
            ExternalSubtitle(
                url = resolvedSubtitleUrl,
                headers = subtitle.file.headers,
                language = subtitleLanguageCode,
                label = subtitle.language.ifBlank { "Track ${index + 1}" }
            )
        }
    }

    private fun resolveSubtitleFont(): Typeface? {
        return when (PrefManager.getVal<Int>(PrefName.Font)) {
            0 -> ResourcesCompat.getFont(activity, R.font.poppins_semi_bold)
            1 -> ResourcesCompat.getFont(activity, R.font.poppins_bold)
            2 -> ResourcesCompat.getFont(activity, R.font.poppins)
            3 -> ResourcesCompat.getFont(activity, R.font.poppins_thin)
            4 -> ResourcesCompat.getFont(activity, R.font.century_gothic_regular)
            5 -> ResourcesCompat.getFont(activity, R.font.levenim_mt_bold)
            6 -> ResourcesCompat.getFont(activity, R.font.blocky)
            else -> ResourcesCompat.getFont(activity, R.font.poppins_semi_bold)
        }
    }

    fun setupSubFormatting() {
        loadLocalFonts()
        (getMpv() ?: playerView.mpvView).applyRuntimePreferences(syncSubtitlePref = false)
    }

    fun applySubtitleStyles(textView: Xubtitle) {
        val primaryColor = PrefManager.getVal<Int>(PrefName.PrimaryColor)
        val subBackground = PrefManager.getVal<Int>(PrefName.SubBackground)
        val secondaryColor = PrefManager.getVal<Int>(PrefName.SecondaryColor)
        val subStroke = PrefManager.getVal<Float>(PrefName.SubStroke)
        val fontSize = PrefManager.getVal<Int>(PrefName.FontSize).toFloat()
        val font = resolveSubtitleFont()

        textView.setBackgroundColor(subBackground)
        textView.setTextColor(primaryColor)
        textView.typeface = font
        textView.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSize)
        textView.apply {
            when (PrefManager.getVal<Int>(PrefName.Outline)) {
                0 -> applyOutline(secondaryColor, subStroke)
                1 -> applyShineEffect(secondaryColor)
                2 -> applyDropShadow(secondaryColor, subStroke)
                3 -> {}
                else -> applyOutline(secondaryColor, subStroke)
            }
        }
        textView.alpha = when (PrefManager.getVal<Boolean>(PrefName.Subtitles)) {
            true -> PrefManager.getVal(PrefName.SubAlpha)
            false -> 0f
        }
        val textElevation = PrefManager.getVal<Float>(PrefName.SubBottomMargin) / 50 * activity.resources.displayMetrics.heightPixels
        val positionOffset = 10f
        textView.translationY = -textElevation + positionOffset
        customSubtitleView.visibility = View.GONE
    }

    /** Picking a subtitle undoes an earlier "Subtitles Off", or the next episode would load with none. */
    private fun clearSavedSubtitlesOff(mediaId: Int) {
        val savedLang: String? = PrefManager.getNullableCustomVal("subLang_$mediaId", null, String::class.java)
        if (savedLang == "None") PrefManager.setCustomVal("subLang_$mediaId", null)
    }

    fun clearOnlineSubtitle(mediaId: Int? = null, clearPersistedForEp: String? = null) {
        currentActiveSubFile = null
        currentActiveSubRawContent = null
        activeSubtitleDisplayName = null
        activeSubtitleId = null
        clearParsedCues()
        clearPendingSelection()
        serverSubJob?.cancel()
        if (mediaId != null) {
            val savedLang: String? = PrefManager.getNullableCustomVal("subLang_$mediaId", null, String::class.java)
            if (savedLang?.startsWith("Online:") == true) {
                PrefManager.setCustomVal("subLang_$mediaId", null)
            }
            if (clearPersistedForEp != null) {
                EpisodeSubtitleStore.clearSavedSubtitle(activity, mediaId, clearPersistedForEp)
            }
        }
        try {
            activity.cacheDir.listFiles()?.forEach { file ->
                if (file.name.startsWith("online_subtitle_") || file.name.startsWith("shifted_")) {
                    file.delete()
                }
            }
        } catch (e: Exception) {
            Log.e("PlayerSubtitleManager", "clearOnlineSubtitle error: ${e.message}")
        }
    }

    private fun clearPendingSelection() {
        pendingTrackId = null
        pendingSubtitleLabel = null
        pendingSubtitleUrl = null
        initialSubtitleLabel = null
        pendingRestoredSub = null
    }

    /**
     * "Subtitles Off" from the menu. Drops every queued automatic selection first: turning the track off
     * makes mpv refresh its track list, and a leftover pending label/URL would otherwise re-select a subtitle.
     */
    fun disableSubtitles() {
        serverSubJob?.cancel()
        clearPendingSelection()
        selectSubtitleTrack(-1)
    }

    /** Selects the online subtitle already loaded for this episode again (its card in the subtitle menu). */
    fun reselectActiveOnlineSubtitle(): Boolean {
        val mpvActivity = activity as? MpvPlayerActivity
        mpvActivity?.let { clearSavedSubtitlesOff(MpvPlayerActivity.media.id) }
        val file = currentActiveSubFile?.takeIf { it.exists() && it.length() > 0 }
        if (file == null) {
            // With subtitles off on load the saved file is never loaded, so load it from the store.
            val epNum = mpvActivity?.let { runCatching { it.episode.number }.getOrNull() } ?: return false
            return restoreSavedOnlineSubtitle(MpvPlayerActivity.media.id, epNum)
        }
        val mpv = getMpv() ?: return false
        serverSubJob?.cancel()
        clearPendingSelection()
        autoSelectSuppressed = false
        val label = "Online: ${activeSubtitleDisplayName ?: file.name}"
        pendingSubtitleLabel = label
        pendingSubtitleUrl = file.absolutePath
        mpv.addAndSelectExternalSubtitle(
            url = file.absolutePath,
            label = label,
            language = currentActiveSubLang.ifBlank { "und" }
        )
        mpv.setSubVisibility(true)
        setupSubFormatting()
        return true
    }

    fun restoreSavedOnlineSubtitle(mediaId: Int, episodeNumber: String): Boolean {
        val saved = EpisodeSubtitleStore.getSavedSubtitle(mediaId, episodeNumber) ?: return false
        val savedFilePath = saved.filePath
        if (savedFilePath != null) {
            val file = File(savedFilePath)
            if (file.exists() && file.length() > 0) {
                val mimeType = when {
                    file.name.endsWith(".vtt", ignoreCase = true) -> MIME_VTT
                    file.name.endsWith(".ass", ignoreCase = true) || file.name.endsWith(".ssa", ignoreCase = true) -> MIME_ASS
                    file.name.endsWith(".ttml", ignoreCase = true) -> MIME_TTML
                    else -> MIME_SRT
                }
                // Defer until MPV finishes loading the video so loadMedia() does not wipe the external track.
                pendingRestoredSub = {
                    applySubtitleFromFile(file, saved.language, mimeType, saved.displayName, saved.id, saved.provider)
                }
                if ((getMpv()?.duration?.value ?: 0L) > 0L) {
                    val action = pendingRestoredSub
                    pendingRestoredSub = null
                    action?.invoke()
                }
                return true
            }
        }
        if (!saved.url.isNullOrBlank()) {
            pendingRestoredSub = {
                applyOnlineSubtitleUrl(saved.url, saved.id, saved.language, saved.displayName, saved.provider)
            }
            if ((getMpv()?.duration?.value ?: 0L) > 0L) {
                val action = pendingRestoredSub
                pendingRestoredSub = null
                action?.invoke()
            }
            return true
        }
        return false
    }

    fun clearTransientSubtitleCache(episodeId: String, mediaId: Int? = null) {
        clearOnlineSubtitle(mediaId)
        model.clearFetchedSubtitles(episodeId)
        model.clearLocalSubtitles(episodeId)
        try {
            activity.cacheDir.listFiles()?.forEach { file ->
                if (
                    file.name.startsWith("online_subtitle_") ||
                    file.name.startsWith("local_sub_") ||
                    file.name.startsWith("shifted_") ||
                    file.name.startsWith("server_sub_")
                ) {
                    file.delete()
                }
            }
        } catch (e: Exception) {
            Log.e("PlayerSubtitleManager", "clearTransientSubtitleCache error: ${e.message}")
        }
    }

    private fun detectSubtitleFormat(content: String, filename: String? = null): String {
        return when {
            filename?.endsWith(".vtt", ignoreCase = true) == true || content.trimStart().startsWith("WEBVTT") -> "VTT"
            filename?.endsWith(".ass", ignoreCase = true) == true || filename?.endsWith(".ssa", ignoreCase = true) == true ||
                content.contains("[Script Info]") || content.contains("[Events]") -> "ASS"
            filename?.endsWith(".ttml", ignoreCase = true) == true || content.contains("<tt ") || content.contains("<tt>") -> "TTML"
            else -> "SRT"
        }
    }

    private fun formatToMime(format: String): String {
        return when (format) {
            "VTT" -> MIME_VTT
            "ASS" -> MIME_ASS
            "TTML" -> MIME_TTML
            else -> MIME_SRT
        }
    }

    private fun formatToExtension(format: String): String {
        return when (format) {
            "VTT" -> "vtt"
            "ASS" -> "ass"
            "TTML" -> "ttml"
            else -> "srt"
        }
    }

    fun applyOnlineSubtitleUrl(url: String, id: String, lang: String, displayName: String = lang, provider: String = "Online") {
        activity.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val client = Injekt.get<NetworkHelper>().client
                val request = Request.Builder().url(url).build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        withContext(Dispatchers.Main) {
                            snackString("Failed to download subtitle: HTTP ${response.code}", activity)
                        }
                        return@launch
                    }

                    val subtitleContent = response.body.string()
                    if (subtitleContent.isNullOrEmpty()) {
                        withContext(Dispatchers.Main) {
                            snackString("Subtitle file is empty", activity)
                        }
                        return@launch
                    }

                    val detectedFormat = detectSubtitleFormat(subtitleContent)
                    val mimeType = formatToMime(detectedFormat)
                    val extension = formatToExtension(detectedFormat)

                    val subtitleFile = File(activity.cacheDir, "online_subtitle_${id.hashCode()}.$extension")
                    subtitleFile.writeText(subtitleContent)

                    withContext(Dispatchers.Main) {
                        applySubtitleFromFile(subtitleFile, lang, mimeType, displayName, id, provider)
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    snackString("Failed to load subtitle: ${e.message}", activity)
                }
            }
        }
    }

    fun applyOnlineSubtitle(subtitle: StremioSub, displayName: String = subtitle.lang, provider: String = "OpenSubtitles") {
        applyOnlineSubtitleUrl(subtitle.url, subtitle.id.ifBlank { subtitle.url }, subtitle.lang, displayName, provider)
    }

    fun applyOtherServerSubtitle(subtitle: Subtitle, serverName: String, uniqueKey: String) {
        activity.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val client = Injekt.get<NetworkHelper>().client
                val reqBuilder = Request.Builder().url(subtitle.file.url)
                subtitle.file.headers.forEach { (k, v) ->
                    reqBuilder.addHeader(k, v)
                }
                client.newCall(reqBuilder.build()).execute().use { response ->
                    if (!response.isSuccessful) {
                        withContext(Dispatchers.Main) {
                            snackString("Failed to download subtitle from $serverName: HTTP ${response.code}", activity)
                        }
                        return@launch
                    }
                    val subtitleContent = response.body.string()
                    if (subtitleContent.isNullOrEmpty()) {
                        withContext(Dispatchers.Main) {
                            snackString("Subtitle file is empty", activity)
                        }
                        return@launch
                    }
                    val detectedFormat = detectSubtitleFormat(subtitleContent)
                    val mimeType = formatToMime(detectedFormat)
                    val extension = formatToExtension(detectedFormat)
                    val subtitleFile = File(activity.cacheDir, "server_sub_${uniqueKey.hashCode()}.$extension")
                    subtitleFile.writeText(subtitleContent)
                    withContext(Dispatchers.Main) {
                        val displayName = "${subtitle.language} [$serverName]"
                        applySubtitleFromFile(subtitleFile, subtitle.language, mimeType, displayName, uniqueKey, serverName)
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    snackString("Failed to load subtitle: ${e.message}", activity)
                }
            }
        }
    }

    fun applyWyzieSubtitle(subtitle: WyzieSub) {
        val display = subtitle.displayLabel.ifBlank { subtitle.language }
        applyOnlineSubtitleUrl(subtitle.url, subtitle.url, subtitle.language, display, "Wyzie")
    }

    fun applySubSourceSubtitle(sub: SubSourceSub) {
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val result = SubSourceSubtitles.downloadSubtitleContent(sub.id)
            if (result != null) {
                val (filename, content) = result
                val detectedFormat = detectSubtitleFormat(content, filename)
                val mimeType = formatToMime(detectedFormat)
                val ext = formatToExtension(detectedFormat)
                val cacheFile = File(activity.cacheDir, "online_subtitle_${sub.id.hashCode()}.$ext")
                cacheFile.writeText(content)
                val display = sub.releaseName.ifBlank { sub.lang }
                withContext(Dispatchers.Main) {
                    applySubtitleFromFile(cacheFile, sub.lang, mimeType, display, sub.id, "SubSource")
                }
            } else {
                withContext(Dispatchers.Main) {
                    snackString("Failed to download SubSource subtitle", activity)
                }
            }
        }
    }

    fun applyOpenSubRestSubtitle(item: OpenSubRestItem) {
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val downloadUrl = OpenSubtitlesRestApi.getDownloadUrl(item.fileId)
            if (downloadUrl != null) {
                val display = item.fileName.ifBlank { item.language }
                applyOnlineSubtitleUrl(downloadUrl, item.fileId.toString(), item.language, display, "OpenSubtitles")
            } else {
                withContext(Dispatchers.Main) {
                    snackString("Failed to get OpenSubtitles download link", activity)
                }
            }
        }
    }

    fun applyJimakuSubtitle(sub: JimakuSub) {
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val content = JimakuSubtitles.downloadSubtitleContent(sub)
            if (content != null) {
                val detectedFormat = detectSubtitleFormat(content, sub.name)
                val mimeType = formatToMime(detectedFormat)
                val ext = formatToExtension(detectedFormat)
                val cacheFile = File(activity.cacheDir, "jimaku_sub_${sub.url.hashCode()}.$ext")
                cacheFile.writeText(content)
                withContext(Dispatchers.Main) {
                    applySubtitleFromFile(cacheFile, "ja", mimeType, sub.name, sub.url, "Jimaku")
                }
            } else {
                withContext(Dispatchers.Main) {
                    snackString("Failed to download Jimaku subtitle", activity)
                }
            }
        }
    }

    fun autoFetchJimakuSubtitle(media: Media, episodeNumber: String) {
        if (!JimakuSubtitles.isConfigured()) return
        val epNum = Regex("""\d+""").find(episodeNumber)?.value?.toIntOrNull()
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val subs = JimakuSubtitles.searchSubtitles(media, epNum)
            val best = subs.firstOrNull() ?: return@launch
            val content = JimakuSubtitles.downloadSubtitleContent(best) ?: return@launch
            val detectedFormat = detectSubtitleFormat(content, best.name)
            val mimeType = formatToMime(detectedFormat)
            val ext = formatToExtension(detectedFormat)
            val cacheFile = File(activity.cacheDir, "jimaku_sub_${best.url.hashCode()}.$ext")
            cacheFile.writeText(content)
            withContext(Dispatchers.Main) {
                applySubtitleFromFile(cacheFile, "ja", mimeType, best.name, best.url, "Jimaku")
                snackString("Jimaku: ${best.name}", activity)
            }
        }
    }

    private fun applySubtitleFromFile(
        file: File,
        lang: String,
        mimeType: String,
        displayName: String = lang,
        id: String = file.name,
        provider: String = "Online"
    ) {
        val mpv = getMpv() ?: return
        currentActiveSubFile = file
        currentActiveSubRawContent = runCatching { file.readText() }.getOrNull()
        currentActiveSubFormat = when (mimeType) {
            MIME_VTT -> "VTT"
            MIME_ASS -> "ASS"
            MIME_TTML -> "TTML"
            else -> "SRT"
        }
        updateParsedCues(currentActiveSubRawContent, currentActiveSubFormat, file.absolutePath)
        currentActiveSubLang = lang
        currentActiveSubMimeType = mimeType
        activeSubtitleDisplayName = "$displayName ($provider)"
        activeSubtitleId = id

        val label = "Online: $displayName"
        clearPendingSelection()
        autoSelectSuppressed = false
        pendingTrackId = file.name
        pendingSubtitleLabel = label
        pendingSubtitleUrl = file.absolutePath

        (activity as? MpvPlayerActivity)?.let { mpvActivity ->
            val epNum = runCatching { mpvActivity.episode.number }.getOrNull()
            if (epNum != null) {
                EpisodeSubtitleStore.saveSubtitle(
                    context = mpvActivity,
                    mediaId = MpvPlayerActivity.media.id,
                    episodeNumber = epNum,
                    sub = EpisodeSubtitleStore.SavedEpisodeSubtitle(
                        id = id,
                        displayName = displayName,
                        provider = provider,
                        language = lang
                    ),
                    sourceFile = file
                )
            }
            clearSavedSubtitlesOff(MpvPlayerActivity.media.id)
        }

        mpv.addAndSelectExternalSubtitle(
            url = file.absolutePath,
            label = label,
            language = lang.ifBlank { "und" }
        )
        setupSubFormatting()
        snackString("Subtitle loaded: $displayName", activity)
    }

    private fun resolveLocalSubtitleMimeType(uri: Uri): String {
        val contentResolver = activity.applicationContext.contentResolver
        val rawMime = contentResolver.getType(uri)
        if (rawMime != null && rawMime != "application/octet-stream") return rawMime
        val uriStr = uri.toString().lowercase(Locale.ROOT)
        return when {
            uriStr.contains(".vtt") || uriStr.contains("format=vtt") -> MIME_VTT
            uriStr.contains(".ssa") || uriStr.contains(".ass") || uriStr.contains("format=ass") -> MIME_ASS
            uriStr.contains(".ttml") || uriStr.contains(".xml") -> MIME_TTML
            else -> MIME_SRT
        }
    }

    private fun readSubtitleBytesFromUri(uri: Uri): ByteArray? {
        val contentResolver = activity.applicationContext.contentResolver
        return try {
            if (uri.scheme == "file") {
                File(uri.path ?: "").readBytes()
            } else {
                contentResolver.openInputStream(uri)?.use { it.readBytes() }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun saveLocalSubtitlePreference(media: Media?, fileName: String, uri: Uri) {
        if (media == null) return
        val mediaId = media.id
        val episodeId = media.anime?.selectedEpisode ?: "1"
        val newLocalSub = Subtitle(
            language = "[Local] $fileName",
            url = uri.toString()
        )
        model.saveLocalSubtitle("$mediaId-$episodeId", newLocalSub)
        PrefManager.setCustomVal("subLang_$mediaId", newLocalSub.language)
    }

    private fun createLocalSubtitleCacheFile(
        uri: Uri,
        finalMimeType: String,
        subtitleBytes: ByteArray
    ): Triple<File, String, String> {
        val ext = when (finalMimeType) {
            MIME_VTT -> "vtt"
            MIME_ASS -> "ass"
            MIME_TTML -> "ttml"
            else -> "srt"
        }
        val cacheFile = File(activity.cacheDir, "local_sub_${uri.toString().hashCode()}.$ext")
        val subtitleText = subtitleBytes.toString(Charsets.UTF_8)
        cacheFile.writeText(subtitleText)
        return Triple(cacheFile, subtitleText, ext)
    }

    fun applyLocalSubtitle(uri: Uri, media: Media?) {
        val mpv = getMpv() ?: return
        try {
            val finalMimeType = resolveLocalSubtitleMimeType(uri)
            val subtitleBytes = readSubtitleBytesFromUri(uri)
            if (subtitleBytes == null) {
                snackString("Failed to read subtitle file", activity)
                return
            }

            val (cacheFile, rawText, ext) = createLocalSubtitleCacheFile(uri, finalMimeType, subtitleBytes)
            val stableId = "local_sub_${uri.toString().hashCode()}"
            val fileName = uri.lastPathSegment ?: "Custom"
            val label = "Local: $fileName"

            currentActiveSubFile = cacheFile
            currentActiveSubRawContent = rawText
            currentActiveSubFormat = ext.uppercase(Locale.ROOT)
            updateParsedCues(rawText, currentActiveSubFormat, cacheFile.absolutePath)
            currentActiveSubLang = "und"
            currentActiveSubMimeType = finalMimeType
            activeSubtitleDisplayName = "[Local] $fileName"
            activeSubtitleId = stableId

            saveLocalSubtitlePreference(media, fileName, uri)

            pendingTrackId = stableId
            pendingSubtitleLabel = label
            pendingSubtitleUrl = cacheFile.absolutePath
            autoSelectSuppressed = false

            mpv.addAndSelectExternalSubtitle(
                url = cacheFile.absolutePath,
                label = label,
                language = "und"
            )
            setupSubFormatting()
            snackString("Subtitle loaded: $fileName", activity)
        } catch (e: Exception) {
            snackString("Failed to load subtitle: ${e.message}", activity)
        }
    }

    fun selectSubtitleTrack(trackId: Int) {
        val mpv = getMpv() ?: return
        val isDisabled = trackId == -1
        autoSelectSuppressed = isDisabled
        if (!isDisabled) {
            clearPendingSelection()
        }
        mpv.selectSubtitleTrack(trackId)
        mpv.setSubVisibility(!isDisabled)
        if (!isDisabled) {
            setupSubFormatting()
        }
    }

    fun selectSubtitleByLabel(label: String?, subtitleUrl: String? = null): Boolean {
        val mpv = getMpv() ?: return false
        val tracks = mpv.subtitleTracks.value
        val match = findMatchingTrack(tracks, label, subtitleUrl) ?: return false
        selectSubtitleTrack(match.id)
        val displayLabel = match.rawTitle ?: match.name
        snackString("Subtitle loaded: $displayLabel", activity)
        return true
    }

    private fun trackBaseName(track: SubtitleTrack): String {
        return track.rawTitle ?: track.name.substringBefore(" · ").trim()
    }

    private fun isForcedTrack(track: SubtitleTrack): Boolean {
        return track.isForced || isForcedOrSignsLabel(trackBaseName(track))
    }

    private fun findMatchingTrack(
        tracks: List<SubtitleTrack>,
        label: String?,
        url: String? = null,
        allowForcedFallback: Boolean = true
    ): SubtitleTrack? {
        if (!url.isNullOrBlank()) {
            tracks.firstOrNull { it.externalFilename == url }?.let { return it }
        }
        if (label.isNullOrBlank()) return null

        val wantForced = isForcedOrSignsLabel(label)
        val exactTitleMatches = tracks.filter {
            trackBaseName(it).equals(label, ignoreCase = true) || it.name.equals(label, ignoreCase = true)
        }
        if (exactTitleMatches.isNotEmpty()) {
            return if (wantForced) {
                exactTitleMatches.firstOrNull()
            } else {
                exactTitleMatches.firstOrNull { !isForcedTrack(it) } ?: exactTitleMatches.firstOrNull()
            }
        }

        val candidates = if (wantForced) tracks else tracks.filterNot { isForcedTrack(it) }
        val nonForcedMatch = candidates.firstOrNull { track ->
            track.language.equals(label, ignoreCase = true) ||
                isTargetSubtitleMatch(trackBaseName(track), label) ||
                (!track.language.isNullOrBlank() && isTargetSubtitleMatch(track.language, label))
        }
        if (nonForcedMatch != null) return nonForcedMatch
        if (!allowForcedFallback) return null

        return tracks.firstOrNull { track ->
            track.language.equals(label, ignoreCase = true) ||
                isTargetSubtitleMatch(trackBaseName(track), label) ||
                (!track.language.isNullOrBlank() && isTargetSubtitleMatch(track.language, label))
        }
    }

    fun checkTracksForPendingSubtitles(tracks: List<SubtitleTrack>) {
        pendingRestoredSub?.let { restore ->
            // The first emission is the empty list from before the file loads; a track added then is
            // wiped by loadfile, which left a restored subtitle listed but not shown.
            if ((getMpv()?.duration?.value ?: 0L) <= 0L) return
            pendingRestoredSub = null
            activity.runOnUiThread { restore() }
            return
        }
        val userLabel = pendingSubtitleLabel
        val userUrl = pendingSubtitleUrl
        // initialSubtitleLabel is only set when subtitles are wanted for this show (see MpvPlayerActivity).
        if (userLabel == null && userUrl == null && autoSelectSuppressed) {
            return
        }
        val pendingLabel = userLabel ?: initialSubtitleLabel
        val pendingUrl = userUrl
        if ((pendingLabel.isNullOrBlank() || pendingLabel.equals("None", ignoreCase = true)) && pendingUrl.isNullOrBlank()) {
            return
        }

        val match = findMatchingTrack(
            tracks = tracks,
            label = pendingLabel,
            url = pendingUrl,
            allowForcedFallback = pendingUrl.isNullOrBlank()
        ) ?: return
        loadLocalFonts()
        pendingTrackId = null
        pendingSubtitleLabel = null
        pendingSubtitleUrl = null
        initialSubtitleLabel = null
        selectSubtitleTrack(match.id)
        if (userLabel != null) {
            val displayLabel = match.rawTitle ?: match.name
            snackString("Subtitle loaded: $displayLabel", activity)
        }
    }

    /**
     * Resolves exact `(startMs, endMs)` in the video timeline for [sentence] around [positionMs]
     * from the active parsed SRT/ASS/VTT file (applying live `sub-delay` and `sub-speed`), or null
     * when no matching external subtitle file is active (e.g. embedded tracks).
     */
    fun findCueTiming(sentence: String, positionMs: Long): Pair<Long, Long>? {
        if (!hasMatchingParsedCues()) return null
        val cues = parsedCues
        val targetNorm = normalizeCueText(sentence)
        val targetCompact = compactCueText(sentence)
        if (targetCompact.isEmpty()) return null

        val subDelayMs = effectiveSubtitleDelayMs()
        val subSpeed = getMpv()?.getSubtitleSpeed() ?: 1.0
        val rawPosMs = kotlin.math.round((positionMs - subDelayMs) / subSpeed).toLong()

        val nearby = cues.filter { rawPosMs in (it.startMs - CUE_SEARCH_MARGIN_MS)..(it.endMs + CUE_SEARCH_MARGIN_MS) }
        if (nearby.isEmpty()) return null

        val exactMatch = pickClosestCue(
            nearby.filter { normalizeCueText(it.text) == targetNorm || compactCueText(it.text) == targetCompact },
            rawPosMs,
        )
        if (exactMatch != null) return toVideoTimeline(exactMatch.startMs, exactMatch.endMs, subDelayMs, subSpeed)

        // Multi-line simultaneous cues: MPV joins overlapping cues with newlines in sub-text.
        val subLines = sentence.lines().map { compactCueText(it) }.filter { it.isNotEmpty() }
        if (subLines.size > 1) {
            val activeLines = nearby.filter { cue ->
                val c = compactCueText(cue.text)
                c.isNotEmpty() && subLines.any { it == c }
            }
            if (activeLines.isNotEmpty()) {
                val minStart = activeLines.minOf { it.startMs }
                val maxEnd = activeLines.maxOf { it.endMs }
                return toVideoTimeline(minStart, maxEnd, subDelayMs, subSpeed)
            }
        }

        // Fallback for cues whose ASS formatting caused minor text differences from MPV's sub-text.
        val activeAtPos = nearby.filter { rawPosMs in (it.startMs - 500L)..(it.endMs + 500L) }
        val fuzzyMatch = pickClosestCue(
            activeAtPos.filter { cue ->
                val c = compactCueText(cue.text)
                c.isNotEmpty() && (c.contains(targetCompact) || targetCompact.contains(c))
            },
            rawPosMs,
        ) ?: return null
        return toVideoTimeline(fuzzyMatch.startMs, fuzzyMatch.endMs, subDelayMs, subSpeed)
    }

    /**
     * Returns up to [maxLines] preceding cues from the active parsed subtitle file within
     * [maxLookbackMs] before [beforeVideoMs], converted to the video timeline with `sub-delay`.
     */
    fun getPriorCues(
        beforeVideoMs: Long,
        currentSentence: String,
        maxLines: Int,
        maxLookbackMs: Long,
    ): List<SubtitleCue> {
        if (!hasMatchingParsedCues() || maxLines <= 0) return emptyList()
        val subDelayMs = effectiveSubtitleDelayMs()
        val subSpeed = getMpv()?.getSubtitleSpeed() ?: 1.0
        val currentCompact = compactCueText(currentSentence)
        val minStartMs = (beforeVideoMs - maxLookbackMs).coerceAtLeast(0L)

        val result = ArrayList<SubtitleCue>()
        for (cue in parsedCues) {
            val (videoStart, videoEnd) = toVideoTimeline(cue.startMs, cue.endMs, subDelayMs, subSpeed) ?: continue
            if (videoStart > beforeVideoMs) break
            if (videoStart < minStartMs) continue
            if (videoStart == beforeVideoMs && compactCueText(cue.text) == currentCompact) continue
            if (videoEnd > beforeVideoMs + 500L && compactCueText(cue.text) == currentCompact) continue
            result.add(SubtitleCue(videoStart, videoEnd, cue.text))
        }
        return result.takeLast(maxLines)
    }

    private fun toVideoTimeline(
        rawStartMs: Long,
        rawEndMs: Long,
        subDelayMs: Long,
        subSpeed: Double,
    ): Pair<Long, Long>? {
        val start = kotlin.math.round(rawStartMs * subSpeed).toLong() + subDelayMs
        val end = kotlin.math.round(rawEndMs * subSpeed).toLong() + subDelayMs
        val clampedStart = start.coerceAtLeast(0L)
        return if (end <= clampedStart) null else clampedStart to end
    }

    private fun pickClosestCue(candidates: List<SubtitleCue>, rawPosMs: Long): SubtitleCue? {
        if (candidates.isEmpty()) return null
        return candidates.minByOrNull { cue ->
            when {
                rawPosMs in cue.startMs..cue.endMs -> 0L
                rawPosMs < cue.startMs -> cue.startMs - rawPosMs
                else -> rawPosMs - cue.endMs
            }
        }
    }

    private fun hasMatchingParsedCues(): Boolean {
        if (parsedCues.isEmpty()) return false
        val liveTrack = getMpv()?.currentSubtitleTrack?.value
        if (liveTrack != null && !liveTrack.isExternal) return false
        val trackPath = liveTrack?.externalFilename
        val expectedPath = parsedCuesSourcePath
        if (expectedPath != null && !trackPath.isNullOrBlank()) {
            val matchesFile = trackPath == expectedPath || trackPath.endsWith(File(expectedPath).name)
            val matchesUrl = parsedCuesSourceUrl != null && trackPath == parsedCuesSourceUrl
            if (!matchesFile && !matchesUrl) return false
        }
        return true
    }

    private fun clearParsedCues() {
        parsedCues = emptyList()
        parsedCuesSourcePath = null
        parsedCuesSourceUrl = null
    }

    private fun updateParsedCues(
        content: String?,
        format: String,
        sourcePath: String?,
        sourceUrl: String? = null,
    ) {
        if (content.isNullOrBlank()) {
            clearParsedCues()
            return
        }
        parsedCues = runCatching { parseSubtitleCues(content, format) }.getOrDefault(emptyList())
        parsedCuesSourcePath = sourcePath
        parsedCuesSourceUrl = sourceUrl
    }

    private fun parseSubtitleCues(content: String, format: String): List<SubtitleCue> {
        val normalized = content.removePrefix("\uFEFF").replace("\r\n", "\n").replace("\r", "\n")
        val lines = normalized.split("\n")
        val detected = when {
            format.equals("ASS", ignoreCase = true) || format.equals("SSA", ignoreCase = true) -> "ASS"
            normalized.contains("[Events]") && normalized.contains("Dialogue:") -> "ASS"
            else -> "SRT"
        }
        val cues = if (detected == "ASS") parseAssCues(lines) else parseSrtVttCues(lines)
        return cues.sortedWith(compareBy<SubtitleCue> { it.startMs }.thenBy { it.endMs })
    }

    private fun parseAssCues(lines: List<String>): List<SubtitleCue> {
        val cues = mutableListOf<SubtitleCue>()
        var inEvents = false
        var startIdx = 1
        var endIdx = 2
        var textIdx = 9
        for (raw in lines) {
            val line = raw.trim()
            if (line.startsWith("[") && line.endsWith("]")) {
                inEvents = line.equals("[Events]", ignoreCase = true)
                continue
            }
            if (inEvents && line.startsWith("Format:", ignoreCase = true)) {
                val cols = line.substringAfter(':').split(',').map { it.trim().lowercase(Locale.ROOT) }
                cols.indexOf("start").takeIf { it >= 0 }?.let { startIdx = it }
                cols.indexOf("end").takeIf { it >= 0 }?.let { endIdx = it }
                cols.indexOf("text").takeIf { it >= 0 }?.let { textIdx = it }
                continue
            }
            if (!line.startsWith("Dialogue:", ignoreCase = true)) continue
            val payload = line.substringAfter(':').trimStart()
            val parts = payload.split(',', limit = textIdx + 1)
            if (parts.size <= textIdx) continue
            val startMs = parseAssTimestampMs(parts[startIdx].trim()) ?: continue
            val endMs = parseAssTimestampMs(parts[endIdx].trim()) ?: continue
            if (endMs <= startMs) continue
            val rawText = parts[textIdx]
            if (ASS_DRAWING_REGEX.containsMatchIn(rawText)) continue
            val cleaned = rawText
                .replace(SUB_TAG_REGEX, "")
                .replace("\\N", "\n")
                .replace("\\n", "\n")
                .replace("\\h", " ")
                .trim()
            if (cleaned.isNotEmpty()) {
                cues.add(SubtitleCue(startMs, endMs, cleaned))
            }
        }
        return cues
    }

    private fun parseSrtVttCues(lines: List<String>): List<SubtitleCue> {
        val cues = mutableListOf<SubtitleCue>()
        var i = 0
        while (i < lines.size) {
            val match = SRT_VTT_TIMING_REGEX.find(lines[i])
            if (match == null) {
                i++
                continue
            }
            val startMs = parseSrtVttTimestampMs(
                match.groupValues[1], match.groupValues[2], match.groupValues[3], match.groupValues[4]
            )
            val endMs = parseSrtVttTimestampMs(
                match.groupValues[5], match.groupValues[6], match.groupValues[7], match.groupValues[8]
            )
            i++
            val textLines = mutableListOf<String>()
            while (i < lines.size && lines[i].isNotBlank() && !SRT_VTT_TIMING_REGEX.containsMatchIn(lines[i])) {
                val cleaned = lines[i].replace(SUB_TAG_REGEX, "").trim()
                if (cleaned.isNotEmpty()) textLines.add(cleaned)
                i++
            }
            val text = textLines.joinToString("\n").trim()
            if (endMs > startMs && text.isNotEmpty()) {
                cues.add(SubtitleCue(startMs, endMs, text))
            }
        }
        return cues
    }

    private fun parseAssTimestampMs(raw: String): Long? {
        val match = ASS_TIME_REGEX.matchEntire(raw) ?: return null
        val h = match.groupValues[1].toLongOrNull() ?: return null
        val m = match.groupValues[2].toLongOrNull() ?: return null
        val s = match.groupValues[3].toLongOrNull() ?: return null
        val frac = match.groupValues[4].padEnd(3, '0').take(3).toLongOrNull() ?: return null
        return ((h * 3600L) + (m * 60L) + s) * 1000L + frac
    }

    private fun parseSrtVttTimestampMs(hStr: String, mStr: String, sStr: String, fracStr: String): Long {
        val h = hStr.removeSuffix(":").toLongOrNull() ?: 0L
        val m = mStr.toLongOrNull() ?: 0L
        val s = sStr.toLongOrNull() ?: 0L
        val ms = fracStr.padEnd(3, '0').take(3).toLongOrNull() ?: 0L
        return ((h * 3600L) + (m * 60L) + s) * 1000L + ms
    }

    private fun normalizeCueText(text: String): String =
        text.replace(SUB_TAG_REGEX, "")
            .replace("\r", "")
            .replace("\n", " ")
            .replace(Regex("""\s+"""), " ")
            .trim()

    private fun compactCueText(text: String): String =
        normalizeCueText(text).replace(Regex("""[\s\u200B\uFEFF]+"""), "")

    fun release() {
        serverSubJob?.cancel()
        serverSubJob = null
        clearParsedCues()
        loadedFontNames.clear()
    }
}
