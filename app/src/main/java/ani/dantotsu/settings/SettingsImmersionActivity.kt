package ani.dantotsu.settings

import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import androidx.lifecycle.lifecycleScope
import ani.dantotsu.R
import ani.dantotsu.immersion.AnkiDroidExporter
import ani.dantotsu.immersion.AnkiFieldMapping
import ani.dantotsu.immersion.AnkiFieldMappingSheet
import ani.dantotsu.immersion.AnkiKnownWordsStore
import ani.dantotsu.immersion.DictionaryManagerSheet
import ani.dantotsu.immersion.MinedCardsHistorySheet
import ani.dantotsu.immersion.VerifiedExtensionsSheet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ani.dantotsu.settings.rows.Kind
import ani.dantotsu.settings.rows.Row
import ani.dantotsu.settings.rows.Section
import ani.dantotsu.settings.rows.SettingsHost
import ani.dantotsu.settings.rows.SettingsScreen
import ani.dantotsu.settings.rows.SettingsScreenActivity
import ani.dantotsu.settings.rows.actionRow
import ani.dantotsu.settings.rows.choiceRow
import ani.dantotsu.settings.rows.stepperRow
import ani.dantotsu.settings.rows.switchRow
import ani.dantotsu.settings.saving.PrefManager
import ani.dantotsu.settings.saving.PrefName
import ani.dantotsu.snackString
import ani.dantotsu.util.customAlertDialog

class SettingsImmersionActivity : SettingsScreenActivity() {
    override val screen get() = ImmersionScreen

    override fun onResume() {
        super.onResume()
        reloadDictionaryList()
    }

    /** Reads the dictionary list off the main thread, then redraws the rows that show it. */
    fun reloadDictionaryList() {
        val store = ani.dantotsu.immersion.YomitanDictionaryStore.getInstance(this)
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { store.listDictionaries() }
            withContext(Dispatchers.Main) { refresh() }
        }
    }
}

object ImmersionScreen : SettingsScreen(
    id = "immersion",
    title = R.string.immersion,
    icon = R.drawable.ic_round_translate_24,
    summary = R.string.immersion_desc,
) {
    override val activity get() = SettingsImmersionActivity::class.java

    override fun sections() = listOf(
        Section(R.string.immersion_section_subtitles, listOf(
            switchRow(
                key = PrefName.ImmersionJimakuEnabled,
                title = R.string.immersion_jimaku_enabled,
                summary = R.string.immersion_jimaku_enabled_desc,
                icon = R.drawable.ic_round_subtitles_24,
                refresh = true,
            ),
            textPrefRow(
                key = PrefName.ImmersionJimakuApiKey,
                title = R.string.immersion_jimaku_api_key,
                summary = R.string.immersion_jimaku_api_key_desc,
                icon = R.drawable.vpn_key_24,
                secret = true,
                enabled = { PrefManager.getVal(PrefName.ImmersionJimakuEnabled) },
            ),
            switchRow(
                key = PrefName.ImmersionSubtitleLookupEnabled,
                title = R.string.immersion_subtitle_lookup,
                summary = R.string.immersion_subtitle_lookup_desc,
                icon = R.drawable.ic_round_translate_24,
                refresh = true,
            ),
            choiceRow(
                key = PrefName.ImmersionPopupStyle,
                title = R.string.immersion_popup_style,
                summary = R.string.immersion_popup_style_desc,
                icon = R.drawable.ic_round_subtitles_24,
                labels = { ctx ->
                    listOf(
                        ctx.getString(R.string.immersion_popup_compact),
                        ctx.getString(R.string.immersion_popup_full),
                    )
                },
                enabled = { PrefManager.getVal(PrefName.ImmersionSubtitleLookupEnabled) },
            ),
            switchRow(
                key = PrefName.ImmersionPauseOnLookup,
                title = R.string.immersion_pause_on_lookup,
                summary = R.string.immersion_pause_on_lookup_desc,
                icon = R.drawable.ic_round_subtitles_24,
                enabled = { PrefManager.getVal(PrefName.ImmersionSubtitleLookupEnabled) },
            ),
            switchRow(
                key = PrefName.ImmersionSubtitleSnapToToken,
                title = R.string.immersion_subtitle_snap_token,
                summary = R.string.immersion_subtitle_snap_token_desc,
                icon = R.drawable.ic_round_subtitles_24,
                enabled = { PrefManager.getVal(PrefName.ImmersionSubtitleLookupEnabled) },
            ),
            switchRow(
                key = PrefName.ImmersionSubtitleLongPressExact,
                title = R.string.immersion_subtitle_long_press_exact,
                summary = R.string.immersion_subtitle_long_press_exact_desc,
                icon = R.drawable.ic_round_subtitles_24,
                enabled = { PrefManager.getVal(PrefName.ImmersionSubtitleLookupEnabled) },
            ),
            switchRow(
                key = PrefName.ImmersionSubtitleOcrEnabled,
                title = R.string.immersion_subtitle_ocr,
                summary = R.string.immersion_subtitle_ocr_desc,
                icon = R.drawable.ic_round_image_search_24,
                refresh = true,
            ),
            choiceRow(
                key = PrefName.ImmersionSubtitleOcrEngine,
                title = R.string.immersion_subtitle_ocr_engine,
                summary = R.string.immersion_subtitle_ocr_engine_desc,
                icon = R.drawable.ic_round_auto_awesome_24,
                labels = { ctx -> ocrEngineLabels(ctx) },
                enabled = { PrefManager.getVal(PrefName.ImmersionSubtitleOcrEnabled) },
                refresh = true,
            ),
            actionRow(
                id = "immersion_dictionaries",
                title = R.string.immersion_dictionaries,
                summary = R.string.immersion_dictionaries_desc,
                icon = R.drawable.ic_round_library_books_24,
                opensScreen = true,
                current = { ctx ->
                    val all = ani.dantotsu.immersion.YomitanDictionaryStore.getInstance(ctx).peekCachedDictionaries()
                        ?: return@actionRow ctx.getString(R.string.loading)
                    val defs = all.count { !it.isFrequency && it.enabled }
                    val freqs = all.count { it.isFrequency && it.enabled }
                    "$defs dict(s) • $freqs freq list(s)"
                },
                onClick = { host, _ ->
                    DictionaryManagerSheet().show(host.activity.supportFragmentManager, "DictionaryManagerSheet")
                },
            ),
        )),
        Section(R.string.immersion_section_manga, listOf(
            switchRow(
                key = PrefName.ImmersionMangaAutoOcr,
                title = R.string.immersion_manga_auto_ocr,
                summary = R.string.immersion_manga_auto_ocr_desc,
                icon = R.drawable.ic_round_image_search_24,
                refresh = true,
            ),
            choiceRow(
                key = PrefName.ImmersionMangaOcrEngine,
                title = R.string.immersion_manga_ocr_engine,
                summary = R.string.immersion_manga_ocr_engine_desc,
                icon = R.drawable.ic_round_auto_awesome_24,
                labels = { ctx -> ocrEngineLabels(ctx) },
                enabled = { PrefManager.getVal(PrefName.ImmersionMangaAutoOcr) },
                refresh = true,
            ),
            switchRow(
                key = PrefName.ImmersionMangaSingleTapLookup,
                title = R.string.immersion_manga_single_tap,
                summary = R.string.immersion_manga_single_tap_desc,
                icon = R.drawable.ic_round_menu_book_24,
            ),
            switchRow(
                key = PrefName.ImmersionMangaAccidentalClickGuard,
                title = R.string.immersion_manga_click_guard,
                summary = R.string.immersion_manga_click_guard_desc,
                icon = R.drawable.ic_shield,
            ),
            switchRow(
                key = PrefName.ImmersionMangaFuriganaFilter,
                title = R.string.immersion_manga_furigana_filter,
                summary = R.string.immersion_manga_furigana_filter_desc,
                icon = R.drawable.ic_round_subtitles_24,
            ),
        )),
        Section(R.string.immersion_section_anki, listOf(
            textPrefRow(
                key = PrefName.ImmersionAnkiDeck,
                title = R.string.immersion_anki_deck,
                summary = R.string.immersion_anki_deck_desc,
                icon = R.drawable.ic_round_collections_bookmark_24,
                secret = false,
            ),
            textPrefRow(
                key = PrefName.ImmersionAnkiModel,
                title = R.string.immersion_anki_model,
                summary = R.string.immersion_anki_model_desc,
                icon = R.drawable.ic_round_collections_bookmark_24,
                secret = false,
            ),
            actionRow(
                id = "immersion_anki_field_mapping",
                title = R.string.immersion_anki_field_mapping,
                summary = R.string.immersion_anki_field_mapping_desc,
                icon = R.drawable.ic_round_collections_bookmark_24,
                opensScreen = true,
                current = { "${AnkiFieldMapping.loadRules().size} field(s) mapped" },
                onClick = { host, _ ->
                    AnkiFieldMappingSheet().show(host.activity.supportFragmentManager, "AnkiFieldMappingSheet")
                },
            ),
            textPrefRow(
                key = PrefName.ImmersionGeminiApiKey,
                title = R.string.immersion_gemini_api_key,
                summary = R.string.immersion_gemini_api_key_desc,
                icon = R.drawable.vpn_key_24,
                secret = true,
            ),
            switchRow(
                key = PrefName.ImmersionGeminiTranslateOnMine,
                title = R.string.immersion_gemini_translate,
                summary = R.string.immersion_gemini_translate_desc,
                icon = R.drawable.ic_round_auto_awesome_24,
            ),
            switchRow(
                key = PrefName.ImmersionAnnotationsEnabled,
                title = R.string.immersion_annotations,
                summary = R.string.immersion_annotations_desc,
                icon = R.drawable.ic_round_subtitles_24,
                refresh = true,
            ),
            switchRow(
                key = PrefName.ImmersionAutoMineEnabled,
                title = R.string.immersion_auto_mine,
                summary = R.string.immersion_auto_mine_desc,
                icon = R.drawable.ic_round_auto_awesome_24,
                enabled = { PrefManager.getVal(PrefName.ImmersionAnnotationsEnabled) },
                refresh = true,
            ),
            stepperRow(
                key = PrefName.ImmersionAutoMineMaxUnknowns,
                title = R.string.immersion_auto_mine_max_unknowns,
                summary = R.string.immersion_auto_mine_max_unknowns_desc,
                icon = R.drawable.ic_round_auto_awesome_24,
                from = 1f,
                to = 5f,
                step = 1f,
                format = { _, v -> "${v.toInt()} word(s)" },
                enabled = { PrefManager.getVal<Boolean>(PrefName.ImmersionAnnotationsEnabled) && PrefManager.getVal<Boolean>(PrefName.ImmersionAutoMineEnabled) },
            ),
            actionRow(
                id = "immersion_frequency_dictionaries",
                title = R.string.immersion_freq_dictionaries,
                summary = R.string.immersion_freq_dictionaries_desc,
                icon = R.drawable.ic_round_library_books_24,
                opensScreen = true,
                current = { ctx ->
                    val freqs = ani.dantotsu.immersion.YomitanDictionaryStore.getInstance(ctx)
                        .peekCachedDictionaries()
                        ?.filter { it.isFrequency && it.enabled }
                    if (freqs == null) ctx.getString(R.string.loading)
                    else if (freqs.isEmpty()) "None imported (tap to add JPDB / Innocent ZIP)"
                    else freqs.joinToString(", ") { it.title }
                },
                onClick = { host, _ ->
                    DictionaryManagerSheet().show(host.activity.supportFragmentManager, "DictionaryManagerSheet")
                },
            ),
            Row(
                id = PrefName.ImmersionAutoMineMaxFreq.name,
                title = R.string.immersion_auto_mine_max_freq,
                summary = R.string.immersion_auto_mine_max_freq_desc,
                icon = R.drawable.ic_round_auto_awesome_24,
                keys = listOf(PrefName.ImmersionAutoMineMaxFreq),
                enabled = { PrefManager.getVal<Boolean>(PrefName.ImmersionAnnotationsEnabled) && PrefManager.getVal<Boolean>(PrefName.ImmersionAutoMineEnabled) },
                kind = Kind.Choice(
                    labels = { freqChoices.map { it.first } },
                    get = {
                        val cur = PrefManager.getVal<Int>(PrefName.ImmersionAutoMineMaxFreq)
                        freqChoices.indexOfFirst { it.second == cur }.coerceAtLeast(0)
                    },
                    set = { host, idx ->
                        PrefManager.setVal(PrefName.ImmersionAutoMineMaxFreq, freqChoices[idx].second)
                        host.refresh()
                    },
                ),
            ),
            actionRow(
                id = "immersion_anki_sync",
                title = R.string.immersion_anki_sync,
                summary = R.string.immersion_anki_sync_desc,
                icon = R.drawable.ic_round_sync_24,
                current = { ctx ->
                    val stats = AnkiKnownWordsStore.getInstance(ctx).getStats()
                    "Known: ${stats.knownCount} • Learning: ${stats.learningCount} • Mined: ${stats.minedCount}"
                },
                onClick = { host, _ ->
                    val act = host.activity
                    if (!AnkiDroidExporter.ensurePermission(act)) {
                        snackString("Grant AnkiDroid database permission, then tap Sync again", act)
                        return@actionRow
                    }
                    act.lifecycleScope.launch(Dispatchers.IO) {
                        val synced = AnkiKnownWordsStore.getInstance(act).syncFromAnkiDroid(act)
                        withContext(Dispatchers.Main) {
                            host.refresh()
                            val msg = if (synced >= 0) {
                                act.getString(R.string.immersion_anki_sync_ok, synced)
                            } else {
                                act.getString(R.string.immersion_anki_sync_unavailable)
                            }
                            snackString(msg, act)
                        }
                    }
                },
            ),
            actionRow(
                id = "immersion_mined_history",
                title = R.string.immersion_mined_history,
                summary = R.string.immersion_mined_history_desc,
                icon = R.drawable.ic_round_library_books_24,
                opensScreen = true,
                onClick = { host, _ ->
                    MinedCardsHistorySheet().show(host.activity.supportFragmentManager, "MinedCardsHistorySheet")
                },
            ),
        )),
        Section(R.string.immersion_section_extensions, listOf(
            switchRow(
                key = PrefName.ImmersionExtensionAutoTest,
                title = R.string.immersion_extension_auto_test,
                summary = R.string.immersion_extension_auto_test_desc,
                icon = R.drawable.ic_round_search_sources_24,
            ),
            actionRow(
                id = "immersion_verified_sources",
                title = R.string.immersion_verified_sources,
                summary = R.string.immersion_verified_sources_desc,
                icon = R.drawable.ic_circle_check,
                opensScreen = true,
                onClick = { host, _ ->
                    VerifiedExtensionsSheet().show(host.activity.supportFragmentManager, "VerifiedExtensionsSheet")
                },
            ),
        )),
        Section(R.string.immersion_section_nyaa_cache, listOf(
            Row(
                id = PrefName.ImmersionNyaaCacheMaxMb.name,
                title = R.string.immersion_nyaa_cache_limit,
                summary = R.string.immersion_nyaa_cache_limit_desc,
                icon = R.drawable.ic_download_24,
                keys = listOf(PrefName.ImmersionNyaaCacheMaxMb),
                kind = Kind.Choice(
                    labels = { nyaaCacheLimitChoices.map { it.first } },
                    get = {
                        val cur = PrefManager.getVal<Int>(PrefName.ImmersionNyaaCacheMaxMb)
                        nyaaCacheLimitChoices.indexOfFirst { it.second == cur }.coerceAtLeast(0)
                    },
                    set = { host, index ->
                        val picked = nyaaCacheLimitChoices.getOrNull(index)?.second ?: 1536
                        PrefManager.setVal(PrefName.ImmersionNyaaCacheMaxMb, picked)
                        ani.dantotsu.immersion.NyaaCacheManager.getInstance(host.activity).enforceStoragePolicyAsync()
                        host.refresh()
                    },
                ),
            ),
            Row(
                id = PrefName.ImmersionNyaaCacheTtlDays.name,
                title = R.string.immersion_nyaa_cache_ttl,
                summary = R.string.immersion_nyaa_cache_ttl_desc,
                icon = R.drawable.ic_round_refresh_24,
                keys = listOf(PrefName.ImmersionNyaaCacheTtlDays),
                kind = Kind.Choice(
                    labels = { nyaaCacheTtlChoices.map { it.first } },
                    get = {
                        val cur = PrefManager.getVal<Int>(PrefName.ImmersionNyaaCacheTtlDays)
                        nyaaCacheTtlChoices.indexOfFirst { it.second == cur }.coerceAtLeast(0)
                    },
                    set = { host, index ->
                        val picked = nyaaCacheTtlChoices.getOrNull(index)?.second ?: 7
                        PrefManager.setVal(PrefName.ImmersionNyaaCacheTtlDays, picked)
                        ani.dantotsu.immersion.NyaaCacheManager.getInstance(host.activity).enforceStoragePolicyAsync()
                        host.refresh()
                    },
                ),
            ),
            actionRow(
                id = "immersion_nyaa_open_downloads",
                title = R.string.immersion_nyaa_open_downloads,
                summary = R.string.immersion_nyaa_open_downloads_desc,
                icon = R.drawable.ic_round_folder_24,
                opensScreen = true,
                current = { ctx ->
                    val bytes = ani.dantotsu.immersion.NyaaCacheManager.getInstance(ctx).totalCacheBytesFlow.value
                    ani.dantotsu.util.SizeFormatter.formatBytes(bytes)
                },
                onClick = { host, _ ->
                    val intent = android.content.Intent(host.activity, DownloadQueueActivity::class.java).apply {
                        putExtra(DownloadQueueActivity.EXTRA_INITIAL_TAB, DownloadQueueActivity.TAB_NYAA)
                    }
                    host.activity.startActivity(intent)
                },
            ),
            actionRow(
                id = "immersion_nyaa_clear_cache",
                title = R.string.immersion_nyaa_clear_cache,
                summary = R.string.immersion_nyaa_clear_cache_desc,
                icon = R.drawable.ic_round_delete_24,
                onClick = { host, _ ->
                    val act = host.activity
                    act.lifecycleScope.launch(Dispatchers.IO) {
                        val freed = ani.dantotsu.immersion.NyaaCacheManager.getInstance(act).clearUnpinnedCache()
                        withContext(Dispatchers.Main) {
                            host.refresh()
                            snackString(
                                act.getString(R.string.nyaa_cache_cleared, ani.dantotsu.util.SizeFormatter.formatBytes(freed)),
                                act,
                            )
                        }
                    }
                },
            ),
        )),
    )

    private fun ocrEngineLabels(ctx: android.content.Context): List<String> = listOf(
        ctx.getString(R.string.immersion_ocr_engine_mlkit),
        ctx.getString(R.string.immersion_ocr_engine_enhanced),
        ctx.getString(R.string.immersion_ocr_engine_gemini_flash),
        ctx.getString(R.string.immersion_ocr_engine_gemini_lite),
        ctx.getString(R.string.immersion_ocr_engine_google_lens),
    )

    private val nyaaCacheLimitChoices = listOf(
        "512 MB" to 512,
        "1.5 GB" to 1536,
        "3 GB" to 3072,
        "5 GB" to 5120,
    )

    private val nyaaCacheTtlChoices = listOf(
        "3 days" to 3,
        "7 days" to 7,
        "14 days" to 14,
        "30 days" to 30,
    )

    private val freqChoices = listOf(
        "No limit (all words)" to 0,
        "Top 10,000" to 10_000,
        "Top 20,000" to 20_000,
        "Top 30,000" to 30_000,
        "Top 50,000" to 50_000,
        "Top 100,000" to 100_000,
    )

    private fun textPrefRow(
        key: PrefName,
        title: Int,
        summary: Int,
        icon: Int,
        secret: Boolean,
        enabled: () -> Boolean = { true },
    ) = actionRow(
        id = key.name,
        title = title,
        summary = summary,
        icon = icon,
        enabled = enabled,
        keys = listOf(key),
        current = { ctx ->
            val value = PrefManager.getVal<String>(key).trim()
            when {
                value.isEmpty() -> ctx.getString(R.string.immersion_not_set)
                secret -> ctx.getString(R.string.immersion_configured)
                else -> value
            }
        },
        onClick = { host, _ -> promptTextPref(host, key, title, summary, secret) },
    )

    private fun promptTextPref(
        host: SettingsHost,
        key: PrefName,
        title: Int,
        summary: Int,
        secret: Boolean,
    ) {
        val activity = host.activity
        val current = PrefManager.getVal<String>(key)
        val pad = (20 * activity.resources.displayMetrics.density).toInt()
        val input = EditText(activity).apply {
            setText(current)
            setSelection(current.length)
            isSingleLine = true
            inputType = if (secret) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT
            }
        }
        val container = FrameLayout(activity).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        activity.customAlertDialog().apply {
            setTitle(activity.getString(title))
            setMessage(activity.getString(summary))
            setCustomView(container)
            setPosButton(activity.getString(R.string.immersion_save)) {
                PrefManager.setVal(key, input.text.toString().trim())
                host.refresh()
                snackString(activity.getString(R.string.immersion_saved), activity)
            }
            setNegButton(activity.getString(R.string.immersion_cancel))
            show()
        }
    }
}
