package ani.dantotsu.immersion

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteStatement
import android.net.Uri
import android.util.JsonReader
import android.util.JsonToken
import ani.dantotsu.Mapper
import ani.dantotsu.util.Logger
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.BufferedInputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.util.zip.ZipInputStream

data class InstalledDictionary(
    val id: Long,
    val title: String,
    val revision: String,
    val termCount: Int,
    val enabled: Boolean,
    val priority: Int,
    val isFrequency: Boolean = false,
    val hasRichHtml: Boolean = false,
)

data class DictionaryTermEntry(
    val term: String,
    val reading: String,
    val tags: String,
    val score: Int,
    val glossaries: List<String>,
    val dictionaryTitle: String,
    val dictionaryPriority: Int,
    val glossaryHtml: List<String> = emptyList(),
    val stylesCss: String = "",
)

data class FrequencyInfo(
    val rank: Int,
    val display: String,
    val dictionaryTitle: String,
)

/**
 * Offline SQLite store for standard Yomitan / Yomichan ZIP dictionaries:
 * - Definition dictionaries (index.json + term_bank_*.json)
 * - Frequency dictionaries (index.json + term_meta_bank_*.json, e.g. JPDB, Innocent, Netflix)
 * Streams JSON directly from ZipInputStream via android.util.JsonReader to keep RAM usage < 2 MB.
 */
class YomitanDictionaryStore private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    @Volatile
    private var cachedDictionaries: List<InstalledDictionary>? = null

    init {
        // WAL mode allows concurrent reads while importing or deleting large dictionaries (400k+ rows).
        setWriteAheadLoggingEnabled(true)
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE dictionaries (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                revision TEXT NOT NULL,
                term_count INTEGER NOT NULL DEFAULT 0,
                enabled INTEGER NOT NULL DEFAULT 1,
                priority INTEGER NOT NULL DEFAULT 0,
                is_frequency INTEGER NOT NULL DEFAULT 0,
                styles_css TEXT NOT NULL DEFAULT '',
                has_rich_html INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE terms (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                dict_id INTEGER NOT NULL,
                term TEXT NOT NULL,
                reading TEXT NOT NULL,
                tags TEXT NOT NULL,
                score INTEGER NOT NULL DEFAULT 0,
                glossary TEXT NOT NULL,
                glossary_html TEXT NOT NULL DEFAULT '',
                FOREIGN KEY(dict_id) REFERENCES dictionaries(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_terms_term ON terms(term)")
        db.execSQL("CREATE INDEX idx_terms_reading ON terms(reading)")
        db.execSQL("CREATE INDEX idx_terms_dict ON terms(dict_id)")
        createFrequenciesTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            runCatching {
                db.execSQL("ALTER TABLE dictionaries ADD COLUMN is_frequency INTEGER NOT NULL DEFAULT 0")
            }
            createFrequenciesTable(db)
        }
        if (oldVersion < 3) {
            runCatching {
                db.execSQL("ALTER TABLE dictionaries ADD COLUMN styles_css TEXT NOT NULL DEFAULT ''")
            }
            runCatching {
                db.execSQL("ALTER TABLE dictionaries ADD COLUMN has_rich_html INTEGER NOT NULL DEFAULT 0")
            }
            runCatching {
                db.execSQL("ALTER TABLE terms ADD COLUMN glossary_html TEXT NOT NULL DEFAULT ''")
            }
        }
    }

    private fun createFrequenciesTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS frequencies (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                dict_id INTEGER NOT NULL,
                term TEXT NOT NULL,
                reading TEXT NOT NULL,
                rank INTEGER NOT NULL,
                display TEXT NOT NULL,
                FOREIGN KEY(dict_id) REFERENCES dictionaries(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_freq_term ON frequencies(term)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_freq_dict ON frequencies(dict_id)")
    }

    /**
     * The last list read by [listDictionaries], or null if it has not been read yet. Never touches
     * the database, so it is safe on the main thread (opening the DB after a large import can block
     * for many seconds while SQLite checkpoints the WAL).
     */
    fun peekCachedDictionaries(): List<InstalledDictionary>? = cachedDictionaries

    fun listDictionaries(): List<InstalledDictionary> {
        val result = mutableListOf<InstalledDictionary>()
        readableDatabase.rawQuery(
            "SELECT id, title, revision, term_count, enabled, priority, is_frequency, has_rich_html FROM dictionaries ORDER BY priority ASC, id ASC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                result.add(
                    InstalledDictionary(
                        id = c.getLong(0),
                        title = c.getString(1),
                        revision = c.getString(2),
                        termCount = c.getInt(3),
                        enabled = c.getInt(4) != 0,
                        priority = c.getInt(5),
                        isFrequency = c.getInt(6) != 0,
                        hasRichHtml = c.getInt(7) != 0,
                    )
                )
            }
        }
        cachedDictionaries = result
        return result
    }

    fun hasEnabledDictionaries(): Boolean {
        readableDatabase.rawQuery(
            "SELECT 1 FROM dictionaries WHERE enabled = 1 AND is_frequency = 0 LIMIT 1",
            null
        ).use { c -> return c.moveToFirst() }
    }

    fun hasEnabledFrequencyDictionaries(): Boolean {
        readableDatabase.rawQuery(
            "SELECT 1 FROM dictionaries WHERE enabled = 1 AND is_frequency = 1 LIMIT 1",
            null
        ).use { c -> return c.moveToFirst() }
    }

    fun setDictionaryEnabled(id: Long, enabled: Boolean) {
        val cv = ContentValues().apply { put("enabled", if (enabled) 1 else 0) }
        writableDatabase.update("dictionaries", cv, "id = ?", arrayOf(id.toString()))
        cachedDictionaries = null
    }

    fun deleteDictionary(id: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val remaining = db.rawQuery("SELECT COUNT(*) FROM dictionaries WHERE id != ?", arrayOf(id.toString()))
                .use { c -> if (c.moveToFirst()) c.getInt(0) else 1 }
            if (remaining == 0) {
                // Use SQLite's O(1) table-truncate optimization when removing the last dictionary
                // (avoids a multi-minute per-row ON DELETE CASCADE over 400k+ Jitendex terms).
                db.execSQL("DELETE FROM terms")
                db.execSQL("DELETE FROM frequencies")
                db.execSQL("DELETE FROM dictionaries")
            } else {
                db.delete("terms", "dict_id = ?", arrayOf(id.toString()))
                db.delete("frequencies", "dict_id = ?", arrayOf(id.toString()))
                db.delete("dictionaries", "id = ?", arrayOf(id.toString()))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
            cachedDictionaries = null
        }
    }

    fun lookupExact(candidates: Collection<String>, limit: Int = 30): List<DictionaryTermEntry> {
        if (candidates.isEmpty()) return emptyList()
        val unique = candidates.distinct()
        val placeholders = unique.joinToString(",") { "?" }
        val args = (unique + unique).toTypedArray()
        val sql = """
            SELECT t.term, t.reading, t.tags, t.score, t.glossary, d.title, d.priority, t.glossary_html, d.styles_css
            FROM terms t
            INNER JOIN dictionaries d ON d.id = t.dict_id
            WHERE d.enabled = 1 AND d.is_frequency = 0 AND (t.term IN ($placeholders) OR t.reading IN ($placeholders))
            ORDER BY d.priority ASC, t.score DESC
            LIMIT $limit
        """.trimIndent()
        val entries = mutableListOf<DictionaryTermEntry>()
        readableDatabase.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) {
                val rawGlossary = c.getString(4)
                val rawHtml = c.getString(7).orEmpty()
                entries.add(
                    DictionaryTermEntry(
                        term = c.getString(0),
                        reading = c.getString(1),
                        tags = c.getString(2),
                        score = c.getInt(3),
                        glossaries = rawGlossary.split(GLOSS_SEP).filter { it.isNotBlank() },
                        dictionaryTitle = c.getString(5),
                        dictionaryPriority = c.getInt(6),
                        glossaryHtml = rawHtml.split(GLOSS_SEP).filter { it.isNotBlank() },
                        stylesCss = c.getString(8).orEmpty(),
                    )
                )
            }
        }
        return entries
    }

    fun getBestFrequency(term: String, reading: String = ""): FrequencyInfo? {
        if (term.isBlank()) return null
        val sql = """
            SELECT f.rank, f.display, d.title, f.reading
            FROM frequencies f
            INNER JOIN dictionaries d ON d.id = f.dict_id
            WHERE d.enabled = 1 AND f.term = ? AND f.rank > 0
            ORDER BY
                CASE WHEN ? != '' AND f.reading = ? THEN 0 WHEN f.reading = '' THEN 1 ELSE 2 END,
                f.rank ASC
            LIMIT 1
        """.trimIndent()
        readableDatabase.rawQuery(sql, arrayOf(term, reading, reading)).use { c ->
            if (c.moveToFirst()) {
                return FrequencyInfo(
                    rank = c.getInt(0),
                    display = c.getString(1),
                    dictionaryTitle = c.getString(2),
                )
            }
        }
        return null
    }

    fun importYomitanZip(
        context: Context,
        uri: Uri,
        onProgress: (String) -> Unit = {},
    ): InstalledDictionary {
        var title = "Imported Dictionary"
        var revision = "1"
        var stylesCss = ""
        val db = writableDatabase
        val priority = listDictionaries().size
        var insertedTerms = 0
        var insertedFreqs = 0
        var bankCount = 0
        var dictId = -1L

        db.beginTransaction()
        try {
            val dictValues = ContentValues().apply {
                put("title", title)
                put("revision", revision)
                put("term_count", 0)
                put("enabled", 1)
                put("priority", priority)
                put("is_frequency", 0)
                put("styles_css", "")
                put("has_rich_html", 1)
            }
            dictId = db.insertOrThrow("dictionaries", null, dictValues)
            val termStmt = db.compileStatement(
                "INSERT INTO terms(dict_id, term, reading, tags, score, glossary, glossary_html) VALUES (?, ?, ?, ?, ?, ?, ?)"
            )
            val freqStmt = db.compileStatement(
                "INSERT INTO frequencies(dict_id, term, reading, rank, display) VALUES (?, ?, ?, ?, ?)"
            )

            context.contentResolver.openInputStream(uri)?.use { raw ->
                ZipInputStream(BufferedInputStream(raw, 65536)).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        val name = entry.name.substringAfterLast('/')
                        when {
                            name == "index.json" -> {
                                val text = zis.readBytes().toString(Charsets.UTF_8)
                                val obj = Mapper.json.parseToJsonElement(text).jsonObject
                                title = obj["title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: title
                                revision = obj["revision"]?.jsonPrimitive?.contentOrNull ?: revision
                                onProgress("Importing $title…")
                            }
                            name == "styles.css" -> {
                                stylesCss = zis.readBytes().toString(Charsets.UTF_8)
                            }
                            name.startsWith("term_bank_") && name.endsWith(".json") -> {
                                bankCount++
                                onProgress("Importing $title (bank $bankCount, $insertedTerms terms)…")
                                insertedTerms += streamTermBank(zis, dictId, termStmt)
                            }
                            name.startsWith("term_meta_bank_") && name.endsWith(".json") -> {
                                bankCount++
                                onProgress("Importing $title (freq bank $bankCount, $insertedFreqs entries)…")
                                insertedFreqs += streamFrequencyBank(zis, dictId, freqStmt)
                            }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            } ?: error("Could not open dictionary file")

            require(bankCount > 0) { "No term_bank_*.json or term_meta_bank_*.json files found in ZIP" }

            val isFreq = insertedTerms == 0 && insertedFreqs > 0
            val totalCount = if (isFreq) insertedFreqs else insertedTerms
            val update = ContentValues().apply {
                put("title", title)
                put("revision", revision)
                put("term_count", totalCount)
                put("is_frequency", if (isFreq) 1 else 0)
                put("styles_css", stylesCss)
                put("has_rich_html", if (!isFreq) 1 else 0)
            }
            db.update("dictionaries", update, "id = ?", arrayOf(dictId.toString()))
            db.setTransactionSuccessful()
            cachedDictionaries = null

            return InstalledDictionary(
                id = dictId,
                title = title,
                revision = revision,
                termCount = totalCount,
                enabled = true,
                priority = priority,
                isFrequency = isFreq,
                hasRichHtml = !isFreq,
            )
        } catch (e: Exception) {
            Logger.log("YomitanDictionaryStore: import failed: ${e.message}")
            throw e
        } finally {
            db.endTransaction()
        }
    }

    private fun streamTermBank(
        zis: ZipInputStream,
        dictId: Long,
        stmt: SQLiteStatement,
    ): Int {
        var count = 0
        val reader = JsonReader(InputStreamReader(NonClosingInputStream(zis), Charsets.UTF_8))
        reader.isLenient = true
        if (reader.peek() != JsonToken.BEGIN_ARRAY) return 0
        reader.beginArray()
        while (reader.hasNext()) {
            if (reader.peek() != JsonToken.BEGIN_ARRAY) {
                reader.skipValue()
                continue
            }
            reader.beginArray()
            var col = 0
            var term = ""
            var reading = ""
            var tags = ""
            var score = 0L
            val glossaries = mutableListOf<String>()
            val glossariesHtml = mutableListOf<String>()

            while (reader.hasNext()) {
                when (col) {
                    0 -> term = readStringOrEmpty(reader).trim()
                    1 -> reading = readStringOrEmpty(reader).trim()
                    2 -> tags = readStringOrEmpty(reader).trim()
                    3 -> reader.skipValue()
                    4 -> score = readLongOrZero(reader)
                    5 -> readGlossaries(reader, glossaries, glossariesHtml)
                    else -> reader.skipValue()
                }
                col++
            }
            reader.endArray()

            if (term.isNotEmpty() && (glossaries.isNotEmpty() || glossariesHtml.isNotEmpty())) {
                stmt.clearBindings()
                stmt.bindLong(1, dictId)
                stmt.bindString(2, term)
                stmt.bindString(3, reading)
                stmt.bindString(4, tags)
                stmt.bindLong(5, score)
                stmt.bindString(6, glossaries.joinToString(GLOSS_SEP))
                stmt.bindString(7, glossariesHtml.joinToString(GLOSS_SEP))
                stmt.executeInsert()
                count++
            }
        }
        reader.endArray()
        return count
    }

    /**
     * Streams Yomitan term_meta_bank_*.json frequency rows:
     * ["言葉", "freq", 1234] or ["言葉", "freq", {"reading":"ことば","frequency":{"value":1234,"displayValue":"1234"}}]
     */
    private fun streamFrequencyBank(
        zis: ZipInputStream,
        dictId: Long,
        stmt: SQLiteStatement,
    ): Int {
        var count = 0
        val reader = JsonReader(InputStreamReader(NonClosingInputStream(zis), Charsets.UTF_8))
        reader.isLenient = true
        if (reader.peek() != JsonToken.BEGIN_ARRAY) return 0
        reader.beginArray()
        while (reader.hasNext()) {
            if (reader.peek() != JsonToken.BEGIN_ARRAY) {
                reader.skipValue()
                continue
            }
            reader.beginArray()
            var col = 0
            var term = ""
            var mode = ""
            var reading = ""
            var rank = -1
            var display = ""

            while (reader.hasNext()) {
                when (col) {
                    0 -> term = readStringOrEmpty(reader).trim()
                    1 -> mode = readStringOrEmpty(reader).trim()
                    2 -> {
                        if (mode == "freq") {
                            val parsed = readFreqData(reader)
                            reading = parsed.first
                            rank = parsed.second
                            display = parsed.third
                        } else {
                            reader.skipValue()
                        }
                    }
                    else -> reader.skipValue()
                }
                col++
            }
            reader.endArray()

            if (mode == "freq" && term.isNotEmpty() && rank > 0) {
                stmt.clearBindings()
                stmt.bindLong(1, dictId)
                stmt.bindString(2, term)
                stmt.bindString(3, reading)
                stmt.bindLong(4, rank.toLong())
                stmt.bindString(5, display.ifBlank { rank.toString() })
                stmt.executeInsert()
                count++
            }
        }
        reader.endArray()
        return count
    }

    private fun readFreqData(reader: JsonReader): Triple<String, Int, String> {
        return when (reader.peek()) {
            JsonToken.NUMBER -> {
                val r = readLongOrZero(reader).toInt()
                Triple("", r, r.toString())
            }
            JsonToken.STRING -> {
                val s = reader.nextString().trim()
                val r = Regex("""\d+""").find(s)?.value?.toIntOrNull() ?: -1
                Triple("", r, s)
            }
            JsonToken.BEGIN_OBJECT -> {
                reader.beginObject()
                var reading = ""
                var rank = -1
                var display = ""
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "reading" -> reading = readStringOrEmpty(reader).trim()
                        "value" -> rank = readLongOrZero(reader).toInt()
                        "displayValue" -> display = readStringOrEmpty(reader).trim()
                        "frequency" -> {
                            val inner = readFreqData(reader)
                            if (inner.second > 0) rank = inner.second
                            if (inner.third.isNotBlank()) display = inner.third
                        }
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
                if (rank <= 0 && display.isNotBlank()) {
                    rank = Regex("""\d+""").find(display)?.value?.toIntOrNull() ?: -1
                }
                Triple(reading, rank, display)
            }
            else -> {
                reader.skipValue()
                Triple("", -1, "")
            }
        }
    }

    private fun readStringOrEmpty(reader: JsonReader): String = when (reader.peek()) {
        JsonToken.STRING -> reader.nextString()
        JsonToken.NUMBER -> reader.nextString()
        JsonToken.NULL -> {
            reader.nextNull()
            ""
        }
        else -> {
            reader.skipValue()
            ""
        }
    }

    private fun readLongOrZero(reader: JsonReader): Long = when (reader.peek()) {
        JsonToken.NUMBER -> try {
            reader.nextDouble().toLong()
        } catch (_: Exception) {
            0L
        }
        JsonToken.STRING -> reader.nextString().toLongOrNull() ?: 0L
        else -> {
            reader.skipValue()
            0L
        }
    }

    private fun readGlossaries(
        reader: JsonReader,
        plainOut: MutableList<String>,
        htmlOut: MutableList<String>,
    ) {
        when (reader.peek()) {
            JsonToken.BEGIN_ARRAY -> {
                reader.beginArray()
                while (reader.hasNext()) {
                    val plainSb = StringBuilder()
                    val htmlSb = StringBuilder()
                    renderGlossStreaming(reader, plainSb, htmlSb)
                    val plain = plainSb.toString().trim()
                    val html = htmlSb.toString().trim()
                    if (plain.isNotEmpty()) plainOut.add(plain)
                    if (html.isNotEmpty()) htmlOut.add(html)
                }
                reader.endArray()
            }
            else -> {
                val plainSb = StringBuilder()
                val htmlSb = StringBuilder()
                renderGlossStreaming(reader, plainSb, htmlSb)
                val plain = plainSb.toString().trim()
                val html = htmlSb.toString().trim()
                if (plain.isNotEmpty()) plainOut.add(plain)
                if (html.isNotEmpty()) htmlOut.add(html)
            }
        }
    }

    /**
     * Streams a Yomitan glossary node (plain string or `structured-content` JSON tree) into BOTH:
     * - [htmlSb]: Lossless Yomitan-compatible HTML preserving all tags (`ruby`, `rt`, `details`,
     *   `summary`, `ul`, `ol`, `li`, `table`, `span`, `div`, `a`, `br`), all `data-sc-*`
     *   attributes (used by Jitendex & Kiku CSS), and all inline `style` rules.
     * - [plainSb]: Clean plain text for `{glossary-brief}` and search.
     */
    private fun renderGlossStreaming(
        reader: JsonReader,
        plainSb: StringBuilder,
        htmlSb: StringBuilder,
    ) {
        when (reader.peek()) {
            JsonToken.STRING -> {
                val raw = reader.nextString()
                if (raw.isNotEmpty()) {
                    appendPlainText(plainSb, raw)
                    htmlSb.append(escapeHtmlText(raw).replace("\n", "<br>"))
                }
            }
            JsonToken.NUMBER -> {
                val raw = reader.nextString()
                appendPlainText(plainSb, raw)
                htmlSb.append(escapeHtmlText(raw))
            }
            JsonToken.BEGIN_ARRAY -> {
                reader.beginArray()
                while (reader.hasNext()) {
                    renderGlossStreaming(reader, plainSb, htmlSb)
                }
                reader.endArray()
            }
            JsonToken.BEGIN_OBJECT -> {
                reader.beginObject()
                var skip = false
                var tagName: String? = null
                var titleAttr: String? = null
                var langAttr: String? = null
                var colSpan: Int? = null
                var rowSpan: Int? = null
                var openAttr = false
                val dataAttrs = LinkedHashMap<String, String>()
                val styleProps = LinkedHashMap<String, String>()
                val localPlain = StringBuilder()
                val localHtml = StringBuilder()

                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "type" -> {
                            val type = readStringOrEmpty(reader)
                            if (type == "image") skip = true
                        }
                        "tag" -> tagName = readStringOrEmpty(reader).lowercase()
                        "title" -> titleAttr = readStringOrEmpty(reader)
                        "lang" -> langAttr = readStringOrEmpty(reader)
                        "colSpan" -> colSpan = readLongOrZero(reader).toInt().takeIf { it > 1 }
                        "rowSpan" -> rowSpan = readLongOrZero(reader).toInt().takeIf { it > 1 }
                        "open" -> {
                            openAttr = if (reader.peek() == JsonToken.BOOLEAN) {
                                reader.nextBoolean()
                            } else {
                                reader.skipValue()
                                false
                            }
                        }
                        "data" -> {
                            if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                                reader.beginObject()
                                while (reader.hasNext()) {
                                    val dk = reader.nextName()
                                    val dv = readStringOrEmpty(reader)
                                    if (dk.isNotBlank() && dv.isNotBlank()) {
                                        dataAttrs[dk] = dv
                                    }
                                }
                                reader.endObject()
                            } else {
                                reader.skipValue()
                            }
                        }
                        "style" -> {
                            if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                                reader.beginObject()
                                while (reader.hasNext()) {
                                    val sk = reader.nextName()
                                    val (sv, isNum) = readCssValue(reader)
                                    if (sk.isNotBlank() && sv.isNotBlank()) {
                                        val cssProp = if (sk == "textDecorationLine") "text-decoration" else camelToKebab(sk)
                                        val cssVal = if (isNum && sk in setOf("marginTop", "marginLeft", "marginRight", "marginBottom")) {
                                            "${sv}em"
                                        } else {
                                            sv
                                        }
                                        styleProps[cssProp] = cssVal
                                    }
                                }
                                reader.endObject()
                            } else {
                                reader.skipValue()
                            }
                        }
                        "content", "text" -> renderGlossStreaming(reader, localPlain, localHtml)
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()

                if (skip) return

                val dataContent = dataAttrs["content"]
                // Plain text projection (skip noisy attribution/backlink/formsTable in brief text only)
                val skipPlain = dataContent == "attribution" || dataContent == "formsTable" || dataContent == "backlink"
                if (!skipPlain && localPlain.isNotEmpty()) {
                    when {
                        tagName == "rt" -> Unit // Keep plain text clean without "(furi)" clutter
                        dataContent == "example-sentence-a" -> {
                            if (plainSb.isNotEmpty() && plainSb.last() != '\n') plainSb.append('\n')
                            plainSb.append("EX_JP:").append(localPlain.toString().trim())
                        }
                        dataContent == "example-sentence-b" -> {
                            if (plainSb.isNotEmpty() && plainSb.last() != '\n') plainSb.append('\n')
                            plainSb.append("EX_EN:").append(localPlain.toString().trim())
                        }
                        tagName == "li" -> {
                            if (plainSb.isNotEmpty() && plainSb.last() != '\n') plainSb.append('\n')
                            plainSb.append("• ").append(localPlain.toString().trim())
                        }
                        tagName == "div" || tagName == "p" || tagName == "tr" -> {
                            if (plainSb.isNotEmpty() && plainSb.last() != '\n') plainSb.append('\n')
                            plainSb.append(localPlain.toString().trim())
                        }
                        else -> appendPlainText(plainSb, localPlain.toString())
                    }
                }

                // Authentic Yomitan structured-content HTML projection (matching StructuredContentGenerator)
                val safeTag = sanitizeTag(tagName)
                if (safeTag == "br") {
                    htmlSb.append("<br class=\"gloss-sc-br\">")
                } else if (safeTag != null) {
                    if (safeTag == "table") htmlSb.append("<div class=\"gloss-sc-table-container\">")
                    htmlSb.append('<').append(safeTag).append(" class=\"gloss-sc-").append(safeTag).append('"')
                    for ((dk, dv) in dataAttrs) {
                        val safeKey = camelToKebab(dk).replace(Regex("[^a-z0-9_-]"), "")
                        if (safeKey.isNotEmpty()) {
                            htmlSb.append(" data-sc-").append(safeKey).append("=\"")
                                .append(escapeHtmlAttr(dv)).append('"')
                        }
                    }
                    if (!titleAttr.isNullOrBlank()) {
                        htmlSb.append(" title=\"").append(escapeHtmlAttr(titleAttr)).append('"')
                    }
                    if (!langAttr.isNullOrBlank()) {
                        htmlSb.append(" lang=\"").append(escapeHtmlAttr(langAttr)).append('"')
                    }
                    if (colSpan != null) htmlSb.append(" colspan=\"").append(colSpan).append('"')
                    if (rowSpan != null) htmlSb.append(" rowspan=\"").append(rowSpan).append('"')
                    if (openAttr && safeTag == "details") htmlSb.append(" open")
                    if (styleProps.isNotEmpty()) {
                        htmlSb.append(" style=\"")
                        styleProps.entries.forEachIndexed { idx, (k, v) ->
                            if (idx > 0) htmlSb.append(';')
                            htmlSb.append(k).append(':').append(escapeHtmlAttr(v))
                        }
                        htmlSb.append('"')
                    }
                    htmlSb.append('>').append(localHtml).append("</").append(safeTag).append('>')
                    if (safeTag == "table") htmlSb.append("</div>")
                } else if (localHtml.isNotEmpty()) {
                    htmlSb.append(localHtml)
                }
            }
            else -> reader.skipValue()
        }
    }

    private fun readCssValue(reader: JsonReader): Pair<String, Boolean> = when (reader.peek()) {
        JsonToken.STRING -> reader.nextString().trim() to false
        JsonToken.NUMBER -> reader.nextString().trim() to true
        JsonToken.BEGIN_ARRAY -> {
            val parts = mutableListOf<String>()
            reader.beginArray()
            while (reader.hasNext()) {
                val p = readStringOrEmpty(reader).trim()
                if (p.isNotEmpty()) parts.add(p)
            }
            reader.endArray()
            parts.joinToString(" ") to false
        }
        else -> {
            reader.skipValue()
            "" to false
        }
    }

    private fun appendPlainText(sb: StringBuilder, text: String) {
        if (text.isEmpty()) return
        if (sb.isNotEmpty()) {
            val prev = sb.last()
            val next = text.first()
            val needsSpace = prev.isLetterOrDigit() && prev.code < 128 &&
                next.isLetterOrDigit() && next.code < 128
            if (needsSpace) sb.append(' ')
        }
        sb.append(text)
    }

    private fun camelToKebab(name: String): String {
        val sb = StringBuilder(name.length + 4)
        for (ch in name) {
            if (ch.isUpperCase()) {
                sb.append('-').append(ch.lowercaseChar())
            } else if (ch.isLetterOrDigit() || ch == '-') {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun sanitizeTag(tag: String?): String? = when (tag) {
        "div", "span", "ul", "ol", "li", "ruby", "rt", "rp",
        "details", "summary", "table", "thead", "tbody", "tfoot",
        "tr", "th", "td", "br", "b", "i", "em", "strong", "sub", "sup", "p" -> tag
        "a" -> "span" // Render internal dictionary links cleanly without broken navigation
        else -> null
    }

    private fun escapeHtmlText(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

    private fun escapeHtmlAttr(s: String): String = escapeHtmlText(s)
        .replace("\"", "&quot;")

    private class NonClosingInputStream(input: InputStream) : FilterInputStream(input) {
        override fun close() {
            // Keep underlying ZipInputStream open for subsequent entries.
        }
    }

    companion object {
        private const val DB_NAME = "immersion_dictionaries.db"
        private const val DB_VERSION = 3
        private const val GLOSS_SEP = "\u001F"

        @Volatile
        private var instance: YomitanDictionaryStore? = null

        fun getInstance(context: Context): YomitanDictionaryStore =
            instance ?: synchronized(this) {
                instance ?: YomitanDictionaryStore(context).also { instance = it }
            }
    }
}
