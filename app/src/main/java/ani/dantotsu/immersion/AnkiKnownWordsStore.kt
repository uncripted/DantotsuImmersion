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
     * Resolves familiarity for each token by checking BOTH the exact surface form and its
     * single-word deinflected dictionary lemmas (conjugations/derivatives count as known, while
     * multi-word phrases/idioms are never matched by substring).
     */
    fun resolveFamiliarityWithLemmas(words: Collection<String>): Map<String, WordFamiliarity> {
        val unique = words.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (unique.isEmpty()) return emptyMap()
        val candidatesByWord = HashMap<String, Set<String>>(unique.size)
        val allQueryKeys = LinkedHashSet<String>()
        for (w in unique) {
            val forms = JapaneseLookupEngine.deinflectCandidates(w)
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
     * Reads notes from AnkiDroid's ContentProvider (filtered by configured deck if set)
     * and populates the local known-words database. Returns the count of synced words, or -1 if unavailable.
     */
    fun syncFromAnkiDroid(context: Context): Int {
        val resolver = context.contentResolver
        val deckFilter = PrefManager.getVal<String>(PrefName.ImmersionAnkiDeck).trim()
        val queryStr = if (deckFilter.isNotBlank()) "deck:\"$deckFilter\"" else ""
        return try {
            val notesUri = Uri.parse("content://com.ichi2.anki.flashcards/notes")
            var synced = 0
            val db = writableDatabase
            val now = System.currentTimeMillis()
            val stmt = db.compileStatement(
                "INSERT OR REPLACE INTO word_states(word, familiarity, updated_at) VALUES (?, ?, ?)"
            )
            resolver.query(notesUri, arrayOf("_id", "flds", "tags"), queryStr, null, null)?.use { c ->
                db.beginTransaction()
                try {
                    while (c.moveToNext()) {
                        val flds = c.getString(1).orEmpty()
                        val rawFirst = flds.substringBefore('\u001F')
                        val word = cleanAnkiExpression(rawFirst)
                        if (word.isBlank()) continue
                        val tags = c.getString(2).orEmpty()
                        val fam = if (tags.contains("learning", ignoreCase = true) || tags.contains("new", ignoreCase = true)) {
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
    }
}
