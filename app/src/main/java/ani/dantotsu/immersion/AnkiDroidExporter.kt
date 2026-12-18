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
    val sentence: String,
    val sentenceTranslation: String? = null,
    val sourceTitle: String? = null,
    val clipWindow: String? = null,
    val screenshotPath: String? = null,
)

enum class AnkiExportOutcome {
    ADDED_DIRECTLY,
    OPENED_ANKIDROID_INTENT,
    COPIED_TO_CLIPBOARD,
}

/**
 * Exports mined immersion flashcards (with optional screenshot + Gemini sentence translation +
 * clip timestamp metadata) to AnkiDroid and logs them into AnkiKnownWordsStore.
 */
object AnkiDroidExporter {
    private const val ANKI_AUTHORITY = "com.ichi2.anki.flashcards"
    private val NOTES_URI = Uri.parse("content://$ANKI_AUTHORITY/notes")
    private val DECKS_URI = Uri.parse("content://$ANKI_AUTHORITY/decks")
    private val MODELS_URI = Uri.parse("content://$ANKI_AUTHORITY/models")
    private val MEDIA_URI = Uri.parse("content://$ANKI_AUTHORITY/media")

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

    fun export(
        context: Context,
        card: MinedCard,
        allowInteractiveFallback: Boolean = true,
    ): AnkiExportOutcome {
        val deckName = PrefManager.getVal<String>(PrefName.ImmersionAnkiDeck).trim().ifEmpty { "Dantotsu Immersion" }
        val modelName = PrefManager.getVal<String>(PrefName.ImmersionAnkiModel).trim()

        // 1. Try direct AnkiDroid ContentProvider API (works completely hands-free in background).
        val addedDirectly = tryInsertViaContentProvider(context, card, deckName, modelName)
        AnkiKnownWordsStore.getInstance(context).recordMinedCard(card, exportedToAnki = addedDirectly)
        if (addedDirectly) {
            return AnkiExportOutcome.ADDED_DIRECTLY
        }

        // 2. Interactive intent fallback (only for manual mining; auto-mining stays silent & hands-free).
        if (allowInteractiveFallback && trySendFlashcardIntent(context, card, deckName)) {
            return AnkiExportOutcome.OPENED_ANKIDROID_INTENT
        }

        // 3. Final fallback: copy clean Anki-ready TSV line to clipboard for manual mining.
        if (allowInteractiveFallback) {
            val tsv = "${card.expression}\t${buildBackHtml(card, null)}"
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
            val modelInfo = findModelInfo(resolver, modelName) ?: return false
            val (modelId, fieldCount) = modelInfo

            val ankiMediaName = card.screenshotPath?.let { uploadMediaToAnki(context, File(it)) }
            val fields = buildFieldsForModel(card, fieldCount, ankiMediaName)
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

    private fun findModelInfo(resolver: android.content.ContentResolver, preferredName: String): Pair<Long, Int>? {
        var fallback: Pair<Long, Int>? = null
        resolver.query(MODELS_URI, arrayOf("_id", "name", "field_names"), null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val name = c.getString(1).orEmpty()
                val fieldsCount = c.getString(2)?.split("\u001F")?.size?.coerceAtLeast(2) ?: 2
                if (fallback == null) fallback = id to fieldsCount
                if (preferredName.isNotBlank() && name.equals(preferredName, ignoreCase = true)) {
                    return id to fieldsCount
                }
            }
        }
        return fallback
    }

    private fun buildFieldsForModel(card: MinedCard, fieldCount: Int, mediaFileName: String?): List<String> {
        if (fieldCount <= 2) {
            val front = if (card.sentence.isNotBlank()) "${card.expression}<br><small>${card.sentence}</small>" else card.expression
            return listOf(front, buildBackHtml(card, mediaFileName))
        }
        val imageHtml = mediaFileName?.let { "<img src=\"$it\">" }.orEmpty()
        val meta = listOfNotNull(card.sourceTitle?.takeIf { it.isNotBlank() }, card.clipWindow?.takeIf { it.isNotBlank() })
            .joinToString(" • ")
        val base = listOf(
            card.expression,
            card.reading,
            card.meaning,
            card.sentence,
            card.sentenceTranslation.orEmpty(),
            imageHtml,
            meta,
        )
        return List(fieldCount) { idx -> base.getOrElse(idx) { "" } }
    }

    private fun buildBackHtml(card: MinedCard, mediaFileName: String?): String = buildString {
        if (card.reading.isNotBlank() && card.reading != card.expression) {
            append("<b>${card.reading}</b><br>")
        }
        append(card.meaning)
        if (card.sentence.isNotBlank()) {
            append("<br><br>${card.sentence}")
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
