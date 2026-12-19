package ani.dantotsu.immersion

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import ani.dantotsu.settings.saving.PrefManager
import ani.dantotsu.settings.saving.PrefName
import ani.dantotsu.util.Logger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class WordFamiliarity(val code: Int) {
    UNKNOWN(0),
    LEARNING(1),
    KNOWN(2),
    MINED(3);

    companion object {
        fun fromCode(code: Int): WordFamiliarity = entries.firstOrNull { it.code == code } ?: UNKNOWN
    }
}

data class KnownWordStats(
    val knownCount: Int = 0,
    val learningCount: Int = 0,
    val minedCount: Int = 0,
)

data class MinedCardRecord(
    val id: Long,
    val expression: String,
    val reading: String,
    val meaning: String,
    val sentence: String,
    val sentenceTranslation: String,
    val sourceTitle: String,
    val clipWindow: String,
    val screenshotPath: String?,
    val exportedToAnki: Boolean,
    val createdAtMs: Long,
)

/**
 * Local SQLite database powering asbplayer-style word familiarity annotations and hands-free
 * auto-mining deduplication. Syncs word states from AnkiDroid's ContentProvider and tracks
 * locally mined cards (with screenshot paths and Gemini translations).
 */
class AnkiKnownWordsStore private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE word_states (
                word TEXT PRIMARY KEY,
                familiarity INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE mined_cards (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                expression TEXT NOT NULL,
                reading TEXT NOT NULL,
                meaning TEXT NOT NULL,
                sentence TEXT NOT NULL,
                sentence_translation TEXT NOT NULL,
                source_title TEXT NOT NULL,
                clip_window TEXT NOT NULL,
                screenshot_path TEXT,
                exported_to_anki INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_word_states_fam ON word_states(familiarity)")
        db.execSQL("CREATE INDEX idx_mined_cards_created ON mined_cards(created_at DESC)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Initial version 1.
    }

    fun getFamiliarity(word: String): WordFamiliarity {
        if (word.isBlank()) return WordFamiliarity.UNKNOWN
        readableDatabase.rawQuery(
            "SELECT familiarity FROM word_states WHERE word = ? LIMIT 1",
            arrayOf(word.trim())
        ).use { c ->
            return if (c.moveToFirst()) WordFamiliarity.fromCode(c.getInt(0)) else WordFamiliarity.UNKNOWN
        }
    }

    fun getFamiliarityBatch(words: Collection<String>): Map<String, WordFamiliarity> {
        val unique = words.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (unique.isEmpty()) return emptyMap()
        val placeholders = unique.joinToString(",") { "?" }
        val result = HashMap<String, WordFamiliarity>(unique.size)
        readableDatabase.rawQuery(
            "SELECT word, familiarity FROM word_states WHERE word IN ($placeholders)",
            unique.toTypedArray()
        ).use { c ->
            while (c.moveToNext()) {
                result[c.getString(0)] = WordFamiliarity.fromCode(c.getInt(1))
            }
        }
        return result
    }

    /**
     * Resolves familiarity for each token honoring the user's configured lemma matching mode:
     * - 0: Deinflect + Lemma (default) — matches exact surface and deinflected dictionary forms.
     * - 1: Exact match only — matches only exact text stored in Anki.
     * - 2: Aggressive — also checks hiragana/katakana normalized variants.
     */
    fun resolveFamiliarityWithLemmas(words: Collection<String>): Map<String, WordFamiliarity> {
        val unique = words.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (unique.isEmpty()) return emptyMap()
        val lemmaMode = PrefManager.getVal<Int>(PrefName.ImmersionLemmaMode)
        if (lemmaMode == 1) {
            return getFamiliarityBatch(unique).filterValues { it != WordFamiliarity.UNKNOWN }
        }
        val candidatesByWord = HashMap<String, Set<String>>(unique.size)
        val allQueryKeys = LinkedHashSet<String>()
        for (w in unique) {
            val forms = LinkedHashSet<String>()
            forms.add(w)
            forms.addAll(JapaneseLookupEngine.deinflectCandidates(w))
            if (lemmaMode == 2) {
                val hira = katakanaToHiragana(w)
                if (hira != w) {
                    forms.add(hira)
                    forms.addAll(JapaneseLookupEngine.deinflectCandidates(hira))
                }
            }
            candidatesByWord[w] = forms
            allQueryKeys.addAll(forms)
        }
        val rawMap = getFamiliarityBatch(allQueryKeys)
        val out = HashMap<String, WordFamiliarity>(unique.size)
        for (w in unique) {
            val direct = rawMap[w]
            if (direct != null && direct != WordFamiliarity.UNKNOWN) {
                out[w] = direct
                continue
            }
            val forms = candidatesByWord[w].orEmpty()
            var best = WordFamiliarity.UNKNOWN
            for (form in forms) {
                val f = rawMap[form] ?: continue
                if (f == WordFamiliarity.KNOWN) {
                    best = WordFamiliarity.KNOWN
                    break
                } else if (f == WordFamiliarity.MINED && best != WordFamiliarity.KNOWN) {
                    best = WordFamiliarity.MINED
                } else if (f == WordFamiliarity.LEARNING && best == WordFamiliarity.UNKNOWN) {
                    best = WordFamiliarity.LEARNING
                }
            }
            if (best != WordFamiliarity.UNKNOWN) out[w] = best
        }
        return out
    }

    fun setFamiliarity(word: String, familiarity: WordFamiliarity) {
        val clean = word.trim()
        if (clean.isEmpty()) return
        if (familiarity == WordFamiliarity.UNKNOWN) {
            writableDatabase.delete("word_states", "word = ?", arrayOf(clean))
        } else {
            val cv = ContentValues().apply {
                put("word", clean)
                put("familiarity", familiarity.code)
                put("updated_at", System.currentTimeMillis())
            }
            writableDatabase.insertWithOnConflict("word_states", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
        bumpRevision()
    }

    fun getStats(): KnownWordStats {
        var known = 0
        var learning = 0
        var mined = 0
        readableDatabase.rawQuery(
            "SELECT familiarity, COUNT(*) FROM word_states GROUP BY familiarity",
            null
        ).use { c ->
            while (c.moveToNext()) {
                when (WordFamiliarity.fromCode(c.getInt(0))) {
                    WordFamiliarity.KNOWN -> known = c.getInt(1)
                    WordFamiliarity.LEARNING -> learning = c.getInt(1)
                    WordFamiliarity.MINED -> mined = c.getInt(1)
                    WordFamiliarity.UNKNOWN -> {}
                }
            }
        }
        return KnownWordStats(known, learning, mined)
    }

    fun recordMinedCard(card: MinedCard, exportedToAnki: Boolean): Long {
        val now = System.currentTimeMillis()
        val cv = ContentValues().apply {
            put("expression", card.expression)
            put("reading", card.reading)
            put("meaning", card.meaning)
            put("sentence", card.sentence)
            put("sentence_translation", card.sentenceTranslation.orEmpty())
            put("source_title", card.sourceTitle.orEmpty())
            put("clip_window", card.clipWindow.orEmpty())
            put("screenshot_path", card.screenshotPath)
            put("exported_to_anki", if (exportedToAnki) 1 else 0)
            put("created_at", now)
        }
        val id = writableDatabase.insert("mined_cards", null, cv)
        setFamiliarity(card.expression, WordFamiliarity.MINED)
        return id
    }

    fun listMinedCards(limit: Int = 100): List<MinedCardRecord> {
        val out = mutableListOf<MinedCardRecord>()
        readableDatabase.rawQuery(
            """
            SELECT id, expression, reading, meaning, sentence, sentence_translation,
                   source_title, clip_window, screenshot_path, exported_to_anki, created_at
            FROM mined_cards
            ORDER BY created_at DESC
            LIMIT $limit
            """.trimIndent(),
            null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    MinedCardRecord(
                        id = c.getLong(0),
                        expression = c.getString(1),
                        reading = c.getString(2),
                        meaning = c.getString(3),
                        sentence = c.getString(4),
                        sentenceTranslation = c.getString(5),
                        sourceTitle = c.getString(6),
                        clipWindow = c.getString(7),
                        screenshotPath = c.getString(8),
                        exportedToAnki = c.getInt(9) != 0,
                        createdAtMs = c.getLong(10),
                    )
                )
            }
        }
        return out
    }

    fun deleteMinedCard(id: Long) {
        writableDatabase.delete("mined_cards", "id = ?", arrayOf(id.toString()))
        bumpRevision()
    }

    fun buildTsvExport(): String {
        val cards = listMinedCards(limit = 500)
        return cards.joinToString("\n") { c ->
            val fields = listOf(
                c.expression,
                c.reading,
                c.meaning,
                c.sentence,
                c.sentenceTranslation,
                listOf(c.sourceTitle, c.clipWindow).filter { it.isNotBlank() }.joinToString(" • "),
            ).map { it.replace("\t", " ").replace("\n", "<br>") }
            fields.joinToString("\t")
        }
    }

    /**
     * Queries all deck names available in AnkiDroid's ContentProvider.
     */
    fun listAvailableDecks(context: Context): List<String> {
        return try {
            val decksUri = Uri.parse("content://com.ichi2.anki.flashcards/decks")
            val out = mutableListOf<String>()
            context.contentResolver.query(decksUri, arrayOf("deck_name"), null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(0)?.trim().orEmpty()
                    if (name.isNotEmpty()) out.add(name)
                }
            }
            out.distinct().sortedBy { it.lowercase() }
        } catch (e: Exception) {
            Logger.log("AnkiKnownWordsStore: failed to list AnkiDroid decks (${e.message})")
            emptyList()
        }
    }

    /**
     * Reads notes from AnkiDroid's ContentProvider (filtered by selected known-words decks,
     * completely independent of the target mining deck) and populates the local known-words database.
     * Returns the count of synced words, or -1 if unavailable.
     */
    fun syncFromAnkiDroid(context: Context): Int {
        val resolver = context.contentResolver
        val selectedDecks = getSelectedKnownWordDecks()
        val queryStr = when {
            selectedDecks.isEmpty() -> ""
            selectedDecks.size == 1 -> "deck:\"${selectedDecks.first()}\""
            else -> selectedDecks.joinToString(" OR ", prefix = "(", postfix = ")") { "deck:\"$it\"" }
        }
        val lemmaMode = PrefManager.getVal<Int>(PrefName.ImmersionLemmaMode)
        val treatNewAsLearning = PrefManager.getVal<Boolean>(PrefName.ImmersionKnownTreatNewAsLearning)

        // Discover preferred expression field index per note model (Expression/Word/Vocab/Front).
        val modelExprFieldIndex = HashMap<Long, Int>()
        runCatching {
            val modelsUri = Uri.parse("content://com.ichi2.anki.flashcards/models")
            resolver.query(modelsUri, arrayOf("_id", "field_names"), null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val names = c.getString(1)?.split("\u001F").orEmpty()
                    val preferredIdx = names.indexOfFirst { raw ->
                        val lower = raw.trim().lowercase()
                        lower == "expression" || lower == "word" || lower == "vocab" ||
                            lower == "vocabulary" || lower == "term" || lower == "front"
                    }.takeIf { it >= 0 } ?: 0
                    modelExprFieldIndex[id] = preferredIdx
                }
            }
        }

        return try {
            val notesUri = Uri.parse("content://com.ichi2.anki.flashcards/notes")
            var synced = 0
            val db = writableDatabase
            val now = System.currentTimeMillis()
            val stmt = db.compileStatement(
                "INSERT OR REPLACE INTO word_states(word, familiarity, updated_at) VALUES (?, ?, ?)"
            )
            resolver.query(notesUri, arrayOf("_id", "mid", "flds", "tags"), queryStr, null, null)?.use { c ->
                db.beginTransaction()
                try {
                    while (c.moveToNext()) {
                        val mid = c.getLong(1)
                        val flds = c.getString(2).orEmpty().split('\u001F')
                        val targetIdx = modelExprFieldIndex[mid] ?: 0
                        val rawField = flds.getOrNull(targetIdx) ?: flds.firstOrNull().orEmpty()
                        val word = cleanAnkiExpression(rawField)
                        if (word.isBlank()) continue
                        val tags = c.getString(3).orEmpty()
                        val isNewOrLearning = tags.contains("learning", ignoreCase = true) ||
                            tags.contains("new", ignoreCase = true)
                        val fam = if (treatNewAsLearning && isNewOrLearning) {
                            WordFamiliarity.LEARNING
                        } else {
                            WordFamiliarity.KNOWN
                        }

                        stmt.clearBindings()
                        stmt.bindString(1, word)
                        stmt.bindLong(2, fam.code.toLong())
                        stmt.bindLong(3, now)
                        stmt.executeInsert()
                        synced++

                        // Also index single-word deinflected lemma forms so conjugated Anki cards match.
                        if (lemmaMode != 1 && !word.contains(' ') && !word.contains('　')) {
                            val extraForms = LinkedHashSet<String>()
                            extraForms.addAll(JapaneseLookupEngine.deinflectCandidates(word))
                            if (lemmaMode == 2) {
                                val hira = katakanaToHiragana(word)
                                if (hira != word) extraForms.add(hira)
                            }
                            extraForms.remove(word)
                            for (form in extraForms) {
                                if (form.length < 2) continue
                                stmt.clearBindings()
                                stmt.bindString(1, form)
                                stmt.bindLong(2, fam.code.toLong())
                                stmt.bindLong(3, now)
                                stmt.executeInsert()
                            }
                        }
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            } ?: return -1
            bumpRevision()
            synced
        } catch (e: Exception) {
            Logger.log("AnkiKnownWordsStore: AnkiDroid sync unavailable (${e.message})")
            -1
        }
    }

    private fun katakanaToHiragana(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            if (ch in '\u30A1'..'\u30F6') {
                sb.append((ch.code - 0x60).toChar())
            } else {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun cleanAnkiExpression(raw: String): String {
        return raw
            .replace(Regex("<[^>]+>"), "")
            .replace(Regex("\\[[^\\]]*]"), "")
            .replace(Regex("\\([^)]*\\)"), "")
            .trim()
            .takeWhile { it != '\n' && it != '\r' }
            .trim()
    }

    private fun bumpRevision() {
        _revision.value = _revision.value + 1L
    }

    companion object {
        private const val DB_NAME = "immersion_known_words.db"
        private const val DB_VERSION = 1

        @Volatile
        private var instance: AnkiKnownWordsStore? = null

        fun getInstance(context: Context): AnkiKnownWordsStore =
            instance ?: synchronized(this) {
                instance ?: AnkiKnownWordsStore(context).also { instance = it }
            }

        fun getSelectedKnownWordDecks(): List<String> {
            val raw = PrefManager.getVal<String>(PrefName.ImmersionKnownWordsDecks).trim()
            if (raw.isEmpty()) return emptyList()
            return raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        }

        fun setSelectedKnownWordDecks(decks: List<String>) {
            val cleaned = decks.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            PrefManager.setVal(PrefName.ImmersionKnownWordsDecks, cleaned.joinToString("\n"))
        }
    }
}
