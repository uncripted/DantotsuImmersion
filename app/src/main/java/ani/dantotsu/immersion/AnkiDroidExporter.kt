package ani.dantotsu.immersion

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import ani.dantotsu.copyToClipboard
import ani.dantotsu.settings.saving.PrefManager
import ani.dantotsu.settings.saving.PrefName
import ani.dantotsu.util.Logger
import java.io.File
import java.io.FileOutputStream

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
}

/**
 * Exports mined immersion flashcards to AnkiDroid using customizable AnkiFieldMapping rules
 * (supporting Kiku / Lapis / arbitrary custom fields like IsCloze) and Jidoujisho-styled HTML.
 */
object AnkiDroidExporter {
    const val ANKI_PERMISSION = "com.ichi2.anki.permission.READ_WRITE_DATABASE"
    private const val ANKI_PERMISSION_REQUEST_CODE = 9142
    private const val ANKI_AUTHORITY = "com.ichi2.anki.flashcards"
    private val NOTES_URI = Uri.parse("content://$ANKI_AUTHORITY/notes")
    private val DECKS_URI = Uri.parse("content://$ANKI_AUTHORITY/decks")
    private val MODELS_URI = Uri.parse("content://$ANKI_AUTHORITY/models")
    private val MEDIA_URI = Uri.parse("content://$ANKI_AUTHORITY/media")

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

        val addedDirectly = tryInsertViaContentProvider(context, card, deckName, modelName)
        AnkiKnownWordsStore.getInstance(context).recordMinedCard(card, exportedToAnki = addedDirectly)
        if (addedDirectly) {
            return AnkiExportOutcome.ADDED_DIRECTLY
        }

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
            val fields = buildFieldsForModel(card, realFieldNames, ankiMediaName)
            val cv = ContentValues().apply {
                put("mid", modelId)
                put("flds", fields.joinToString("\u001F"))
                put("tags", "dantotsu-immersion")
            }
            val inserted = resolver.insert(NOTES_URI, cv) ?: return false
            val noteId = inserted.lastPathSegment?.toLongOrNull()
            if (noteId != null) {
                val cardUri = Uri.parse("content://$ANKI_AUTHORITY/notes/$noteId/cards")
                val moveCv = ContentValues().apply { put("deck_id", deckId) }
                runCatching { resolver.update(cardUri, moveCv, null, null) }
            }
            true
        } catch (e: Exception) {
            Logger.log("AnkiDroidExporter: direct API unavailable (${e.message})")
            false
        }
    }

    private fun uploadMediaToAnki(context: Context, file: File): String? {
        if (!file.exists()) return null
        return runCatching {
            val cv = ContentValues().apply {
                put("file_uri", Uri.fromFile(file).toString())
                put("preferred_name", file.nameWithoutExtension)
            }
            val uri = context.contentResolver.insert(MEDIA_URI, cv)
            uri?.lastPathSegment ?: file.name
        }.getOrNull()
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

    private fun findModelDetails(
        resolver: android.content.ContentResolver,
        preferredName: String,
    ): Pair<Long, List<String>>? {
        var fallback: Pair<Long, List<String>>? = null
        resolver.query(MODELS_URI, arrayOf("_id", "name", "field_names"), null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val name = c.getString(1).orEmpty()
                val names = c.getString(2)?.split("\u001F")?.filter { it.isNotBlank() }.orEmpty()
                    .ifEmpty { listOf("Front", "Back") }
                if (fallback == null) fallback = id to names
                if (preferredName.isNotBlank() && name.equals(preferredName, ignoreCase = true)) {
                    return id to names
                }
            }
        }
        return fallback
    }

    private fun buildFieldsForModel(
        card: MinedCard,
        realFieldNames: List<String>,
        mediaFileName: String?,
    ): List<String> {
        val rules = AnkiFieldMapping.loadRules()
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
