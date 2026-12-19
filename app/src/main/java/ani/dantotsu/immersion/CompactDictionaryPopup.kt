package ani.dantotsu.immersion

import ani.dantotsu.R
import android.annotation.SuppressLint
import android.content.Context
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.math.abs
import ani.dantotsu.ui.theme.PoppinsFamily
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Shared Jidoujisho-styled dictionary entry card used by BOTH the Yomitan-style Compact Popup
 * and the Full Dictionary Bottom Sheet.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun JidoujishoMatchCard(
    match: LookupMatch,
    familiarity: WordFamiliarity,
    isMining: Boolean,
    compact: Boolean = false,
    onCycleFamiliarity: () -> Unit,
    onMine: () -> Unit,
) {
    val headerTags = remember(match) { JidoujishoFormatter.parseMatchTags(match) }
    val colorScheme = MaterialTheme.colorScheme
    val glossaryDoc = remember(match, compact, colorScheme) {
        JidoujishoFormatter.buildInAppGlossaryDocument(
            match = match,
            textColorHex = colorScheme.onSurface.toHexCss(),
            secondaryTextHex = colorScheme.onSurfaceVariant.toHexCss(),
            primaryHex = colorScheme.primary.toHexCss(),
            onPrimaryHex = colorScheme.onPrimary.toHexCss(),
            secondaryContainerHex = colorScheme.secondaryContainer.toHexCss(),
            onSecondaryContainerHex = colorScheme.onSecondaryContainer.toHexCss(),
            tertiaryContainerHex = colorScheme.tertiaryContainer.toHexCss(),
            onTertiaryContainerHex = colorScheme.onTertiaryContainer.toHexCss(),
            surfaceHighHex = colorScheme.surfaceContainerHigh.toHexCss(),
            borderHex = colorScheme.outlineVariant.toHexCss(),
            compact = compact,
        )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(horizontal = if (compact) 10.dp else 12.dp, vertical = if (compact) 8.dp else 12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.Bottom,
                ) {
                    Text(
                        text = match.term,
                        fontSize = if (compact) 17.sp else 19.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (match.reading.isNotBlank() && match.reading != match.term) {
                        Text(
                            text = match.reading,
                            fontSize = if (compact) 12.sp else 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }

                // Jidoujisho-style badge strip: Familiarity + Frequency + POS/Priority tags + Dict name
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.padding(top = 4.dp),
                ) {
                    val (famBg, famFg, famLabel) = when (familiarity) {
                        WordFamiliarity.UNKNOWN -> Triple(Color(0x33FFB300), Color(0xFFFFB300), "Unknown")
                        WordFamiliarity.LEARNING -> Triple(Color(0x3329B6F6), Color(0xFF29B6F6), "Learning")
                        WordFamiliarity.KNOWN -> Triple(Color(0x3343A047), Color(0xFF66BB6A), "Known")
                        WordFamiliarity.MINED -> Triple(Color(0x3326A69A), Color(0xFF4DB6AC), "Mined")
                    }
                    BadgePill(famLabel, famBg, famFg, onClick = onCycleFamiliarity)

                    match.frequency?.let { freq ->
                        BadgePill(
                            text = "#${freq.display}",
                            bg = MaterialTheme.colorScheme.tertiaryContainer,
                            fg = MaterialTheme.colorScheme.onTertiaryContainer,
                        )
                    }
                    headerTags.forEach { tag ->
                        BadgePill(
                            text = tag,
                            bg = MaterialTheme.colorScheme.secondaryContainer,
                            fg = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                    Text(
                        text = match.dictionaryTitle,
                        fontSize = 10.sp,
                        fontFamily = PoppinsFamily,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.align(Alignment.CenterVertically),
                    )
                }
            }

            FilledTonalButton(
                enabled = !isMining,
                onClick = onMine,
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = if (compact) 10.dp else 14.dp, vertical = 4.dp),
            ) {
                Text(
                    text = if (isMining) "…" else "Mine",
                    fontSize = 12.sp,
                    fontFamily = PoppinsFamily,
                )
            }
        }

        HorizontalDivider(
            modifier = Modifier.padding(vertical = if (compact) 5.dp else 7.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
        )

        // Authentic Yomitan / Jitendex structured-content renderer (supports ruby furigana,
        // collapsible <details><summary> examples/forms, tables, badges, notes, xrefs & styles.css).
        // Uses NonScrollingGlossaryWebView + sandboxed ResizeObserver height bridge so the WebView
        // sizes itself to the exact content height inside Compose verticalScroll and expands smoothly
        // whenever the user taps <details><summary>.
        var contentHeightDp by remember(glossaryDoc) { mutableIntStateOf(if (compact) 64 else 96) }
        AndroidView(
            modifier = Modifier
                .fillMaxWidth()
                .height(contentHeightDp.dp),
            factory = { ctx ->
                @SuppressLint("SetJavaScriptEnabled")
                NonScrollingGlossaryWebView(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                    setBackgroundColor(android.graphics.Color.TRANSPARENT)
                    isVerticalScrollBarEnabled = false
                    isHorizontalScrollBarEnabled = false
                    isNestedScrollingEnabled = false
                    overScrollMode = View.OVER_SCROLL_NEVER
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = false
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.blockNetworkLoads = true
                    settings.builtInZoomControls = false
                    settings.displayZoomControls = false
                    addJavascriptInterface(
                        object {
                            @JavascriptInterface
                            fun onHeight(cssHeight: Float) {
                                val h = cssHeight.toInt().coerceIn(28, 3600)
                                post {
                                    if (h != contentHeightDp) contentHeightDp = h
                                }
                            }
                        },
                        "DantotsuGloss",
                    )
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): Boolean = true
                    }
                    tag = glossaryDoc
                    loadDataWithBaseURL("https://yomitan.local/", glossaryDoc, "text/html", "UTF-8", null)
                }
            },
            update = { webView ->
                if (webView.tag != glossaryDoc) {
                    webView.tag = glossaryDoc
                    webView.loadDataWithBaseURL("https://yomitan.local/", glossaryDoc, "text/html", "UTF-8", null)
                }
            },
        )
    }
}

/**
 * WebView that handles taps natively (for collapsible `<details><summary>` sections in Jitendex)
 * while yielding any vertical/horizontal drag gesture to its parent Compose/NestedScrollView scroller
 * so scrolling inside the popup dictionary never fights with the WebView or drags the popup container.
 */
private class NonScrollingGlossaryWebView(context: Context) : WebView(context) {
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var handedOffToParent = false

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                handedOffToParent = false
                return super.onTouchEvent(event)
            }
            MotionEvent.ACTION_MOVE -> {
                if (handedOffToParent) return false
                val dx = abs(event.x - downX)
                val dy = abs(event.y - downY)
                if (dy > touchSlop || dx > touchSlop) {
                    handedOffToParent = true
                    val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
                    super.onTouchEvent(cancel)
                    cancel.recycle()
                    return false
                }
                return super.onTouchEvent(event)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (handedOffToParent) {
                    handedOffToParent = false
                    return false
                }
                return super.onTouchEvent(event)
            }
            else -> return super.onTouchEvent(event)
        }
    }
}

private fun Color.toHexCss(): String = String.format("#%06X", 0xFFFFFF and this.toArgb())

@Composable
private fun BadgePill(
    text: String,
    bg: Color,
    fg: Color,
    onClick: (() -> Unit)? = null,
) {
    Text(
        text = text,
        fontSize = 10.sp,
        fontWeight = FontWeight.SemiBold,
        fontFamily = PoppinsFamily,
        color = fg,
        modifier = Modifier
            .clip(RoundedCornerShape(5.dp))
            .background(bg)
            .let { mod -> if (onClick != null) mod.clickable { onClick() } else mod }
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

data class CompactPopupState(
    val sentence: String,
    val startOffset: Int,
    val endOffset: Int,
    val sourceTitle: String?,
    val clipWindow: String?,
    val screenshotPath: String?,
    val resumeOnDismiss: Boolean,
    val bubbleTokens: List<SubtitleToken> = emptyList(),
    val furiganaReadings: List<String> = emptyList(),
    val isFuriganaLookup: Boolean = false,
    val audioStartMs: Long = -1L,
    val audioEndMs: Long = -1L,
    val expandedContextLines: Int = 0,
    val onExtractAudio: ((startMs: Long, endMs: Long) -> String?)? = null,
)

/**
 * Yomitan-style compact floating dictionary popup anchored directly above/below subtitles or
 * tapped manga bubbles — leaves the media visible instead of taking over the whole screen.
 */
@Composable
fun CompactDictionaryPopup(
    state: CompactPopupState,
    onDismiss: () -> Unit,
    onOpenFullSheet: () -> Unit,
    onNotify: (String) -> Unit,
    onSelectToken: ((start: Int, end: Int) -> Unit)? = null,
    onSelectFurigana: ((reading: String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val knownStore = remember(context) { AnkiKnownWordsStore.getInstance(context) }
    val dbRevision by knownStore.revision.collectAsState()

    var loading by remember(state) { mutableStateOf(true) }
    var matches by remember(state) { mutableStateOf<List<LookupMatch>>(emptyList()) }
    var famByTerm by remember(state) { mutableStateOf<Map<String, WordFamiliarity>>(emptyMap()) }
    var miningKey by remember(state) { mutableStateOf<String?>(null) }

    val config = LocalConfiguration.current
    val isLandscape = config.screenWidthDp > config.screenHeightDp
    val maxListHeight = if (isLandscape) {
        (config.screenHeightDp * 0.56f).coerceIn(170f, 340f).dp
    } else {
        (config.screenHeightDp * 0.34f).coerceIn(210f, 340.dp.value).dp
    }
    val scrollState = rememberScrollState()

    LaunchedEffect(state) {
        scrollState.scrollTo(0)
        loading = true
        val resolvedEnd = if (state.endOffset > state.startOffset) state.endOffset else null
        matches = withContext(Dispatchers.IO) {
            JapaneseLookupEngine.lookupTokenOrOffset(context, state.sentence, state.startOffset, resolvedEnd)
        }
        loading = false
    }

    LaunchedEffect(matches, dbRevision) {
        if (matches.isEmpty()) return@LaunchedEffect
        famByTerm = withContext(Dispatchers.IO) {
            knownStore.resolveFamiliarityWithLemmas(matches.map { it.term })
        }
    }

    Surface(
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.97f),
        shadowElevation = 12.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .widthIn(min = 290.dp, max = if (isLandscape) 520.dp else 460.dp)
            .fillMaxWidth(if (isLandscape) 0.72f else 0.92f)
            .padding(bottom = 8.dp)
            // Consume residual taps/drags inside the popup so touches never leak to the video/manga layer underneath.
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = {},
            ),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val headText = if (state.endOffset > state.startOffset) {
                    state.sentence.substring(
                        state.startOffset.coerceIn(0, state.sentence.length),
                        state.endOffset.coerceIn(state.startOffset, state.sentence.length),
                    )
                } else {
                    matches.firstOrNull()?.term ?: "Lookup"
                }
                Row(
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = if (state.isFuriganaLookup) "ルビ · $headText" else headText,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (matches.size > 1) {
                        Text(
                            text = "${matches.size} results",
                            fontSize = 10.5.sp,
                            fontFamily = PoppinsFamily,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                    if (state.expandedContextLines > 0) {
                        BadgePill(
                            text = "+${state.expandedContextLines} ctx",
                            bg = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.85f),
                            fg = MaterialTheme.colorScheme.onTertiaryContainer,
                        )
                    }
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        onClick = onOpenFullSheet,
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.75f),
                    ) {
                        Text(
                            text = "Full",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = PoppinsFamily,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                    Surface(
                        onClick = onDismiss,
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        modifier = Modifier.size(28.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                text = "✕",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            // Layout-aware manga bubble token strip for 1-tap switching to neighboring words.
            if (state.bubbleTokens.isNotEmpty() && onSelectToken != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(bottom = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    state.bubbleTokens.forEach { tok ->
                        val selected = !state.isFuriganaLookup &&
                            tok.start == state.startOffset && tok.end == state.endOffset
                        val bg = when {
                            selected -> MaterialTheme.colorScheme.primaryContainer
                            tok.isWord -> MaterialTheme.colorScheme.surfaceContainerHigh
                            else -> Color.Transparent
                        }
                        val fg = when {
                            selected -> MaterialTheme.colorScheme.onPrimaryContainer
                            tok.isWord -> MaterialTheme.colorScheme.onSurface
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        Text(
                            text = tok.text,
                            fontSize = 13.sp,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                            color = fg,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(bg)
                                .let { m ->
                                    if (tok.isWord) m.clickable { onSelectToken(tok.start, tok.end) } else m
                                }
                                .padding(horizontal = if (tok.isWord) 6.dp else 2.dp, vertical = 2.dp),
                        )
                    }
                }
            }

            // Separated furigana pills: kept out of main tokenization, independently lookupable.
            if (state.furiganaReadings.isNotEmpty() && onSelectFurigana != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(bottom = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "ルビ",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    state.furiganaReadings.forEach { reading ->
                        val active = state.isFuriganaLookup && state.sentence == reading
                        BadgePill(
                            text = reading,
                            bg = if (active) MaterialTheme.colorScheme.primaryContainer
                            else MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.7f),
                            fg = if (active) MaterialTheme.colorScheme.onPrimaryContainer
                            else MaterialTheme.colorScheme.onTertiaryContainer,
                            onClick = { onSelectFurigana(reading) },
                        )
                    }
                }
            }

            when {
                loading -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(84.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
                    }
                }
                matches.isEmpty() -> {
                    Text(
                        text = "No dictionary matches found",
                        fontSize = 12.sp,
                        fontFamily = PoppinsFamily,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 14.dp),
                    )
                }
                else -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = maxListHeight)
                            .clipToBounds()
                            .verticalScroll(scrollState)
                            .padding(top = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        matches.take(8).forEachIndexed { idx, match ->
                            val itemKey = "${idx}_${match.term}"
                            val fam = famByTerm[match.term] ?: WordFamiliarity.UNKNOWN
                            JidoujishoMatchCard(
                                match = match,
                                familiarity = fam,
                                isMining = miningKey == itemKey,
                                compact = true,
                                onCycleFamiliarity = {
                                    val next = when (fam) {
                                        WordFamiliarity.UNKNOWN -> WordFamiliarity.LEARNING
                                        WordFamiliarity.LEARNING -> WordFamiliarity.KNOWN
                                        WordFamiliarity.KNOWN, WordFamiliarity.MINED -> WordFamiliarity.UNKNOWN
                                    }
                                    scope.launch(Dispatchers.IO) {
                                        knownStore.setFamiliarity(match.term, next)
                                        if (match.matchedSurface.isNotBlank() && match.matchedSurface != match.term) {
                                            knownStore.setFamiliarity(match.matchedSurface, next)
                                        }
                                    }
                                },
                                onMine = {
                                    if (miningKey != null) return@JidoujishoMatchCard
                                    miningKey = itemKey
                                    scope.launch(Dispatchers.IO) {
                                        val audioPath = if (state.audioEndMs > state.audioStartMs && state.audioStartMs >= 0L) {
                                            runCatching { state.onExtractAudio?.invoke(state.audioStartMs, state.audioEndMs) }.getOrNull()
                                        } else null
                                        val translation = if (GeminiTranslator.isConfigured()) {
                                            GeminiTranslator.translateSentence(state.sentence, match.term)
                                        } else null
                                        val outcome = AnkiDroidExporter.export(
                                            context,
                                            MinedCard(
                                                expression = match.term,
                                                reading = match.reading,
                                                meaning = match.glossaries.take(4).joinToString("; "),
                                                styledGlossaryHtml = JidoujishoFormatter.toAnkiGlossaryHtml(match),
                                                sentence = state.sentence,
                                                sentenceTranslation = translation,
                                                sourceTitle = state.sourceTitle,
                                                clipWindow = state.clipWindow,
                                                screenshotPath = state.screenshotPath,
                                                sentenceAudioPath = audioPath,
                                                frequencyDisplay = match.frequency?.let { "${it.dictionaryTitle} #${it.display}" },
                                                matchedSurface = match.matchedSurface,
                                                dictionaryTitle = match.dictionaryTitle,
                                                tags = match.tags,
                                                frequencyRank = match.frequency?.rank,
                                            ),
                                        )
                                        withContext(Dispatchers.Main) {
                                            miningKey = null
                                            val mediaNote = when {
                                                state.screenshotPath != null && audioPath != null -> " (img + audio)"
                                                state.screenshotPath != null -> " (img only)"
                                                audioPath != null -> " (audio only)"
                                                else -> ""
                                            }
                                            onNotify(
                                                when (outcome) {
                                                    AnkiExportOutcome.COPIED_TO_CLIPBOARD -> context.getString(R.string.immersion_mined_clipboard)
                                                    AnkiExportOutcome.NEEDS_PERMISSION -> context.getString(R.string.immersion_mined_needs_permission)
                                                    AnkiExportOutcome.FAILED -> context.getString(R.string.immersion_mined_failed)
                                                    else -> "Mined ${match.term}$mediaNote"
                                                }
                                            )
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(2.dp))
        }
    }
}
