package ani.dantotsu.settings

import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import androidx.lifecycle.lifecycleScope
import ani.dantotsu.R
import ani.dantotsu.immersion.AnkiKnownWordsStore
import ani.dantotsu.immersion.DictionaryManagerSheet
import ani.dantotsu.immersion.MinedCardsHistorySheet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ani.dantotsu.settings.rows.Section
import ani.dantotsu.settings.rows.SettingsHost
import ani.dantotsu.settings.rows.SettingsScreen
import ani.dantotsu.settings.rows.SettingsScreenActivity
import ani.dantotsu.settings.rows.actionRow
import ani.dantotsu.settings.rows.switchRow
import ani.dantotsu.settings.saving.PrefManager
import ani.dantotsu.settings.saving.PrefName
import ani.dantotsu.snackString
import ani.dantotsu.util.customAlertDialog

class SettingsImmersionActivity : SettingsScreenActivity() {
    override val screen get() = ImmersionScreen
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
            ),
            actionRow(
                id = "immersion_dictionaries",
                title = R.string.immersion_dictionaries,
                summary = R.string.immersion_dictionaries_desc,
                icon = R.drawable.ic_round_library_books_24,
                opensScreen = true,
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
        )),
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
