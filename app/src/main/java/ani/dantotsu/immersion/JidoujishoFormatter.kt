package ani.dantotsu.immersion

data class ExamplePair(
    val japanese: String,
    val english: String,
)

data class StyledSense(
    val posTags: List<String>,
    val definitions: List<String>,
    val examples: List<ExamplePair>,
)

/**
 * Jidoujisho-grade structured formatter for both in-app dictionary cards and Anki HTML export.
 * Cleanly separates POS/priority tags, numbered definitions, and highlighted example sentences.
 */
object JidoujishoFormatter {

    private val knownPosTokens = setOf(
        "noun", "verb", "adjective", "adverb", "conjunction", "interjection", "particle",
        "pronoun", "expression", "kana", "prefix", "suffix", "counter", "auxiliary",
        "transitive", "intransitive", "ichidan", "godan", "suru", "na-adj", "i-adj",
        "archaic", "colloquial", "slang", "polite", "honorific", "humble", "vulgar",
        "idiomatic", "formal", "literary", "onomatopoeic", "mimetic",
    )

    fun parseMatchTags(match: LookupMatch): List<String> {
        val raw = match.tags.split(Regex("""[\s,;]+"""))
            .map { it.trim() }
            .filter { it.isNotBlank() }
        return raw.distinct().take(5)
    }

    fun parseSenses(match: LookupMatch): List<StyledSense> {
        val out = mutableListOf<StyledSense>()
        for (rawGloss in match.glossaries.take(6)) {
            val cleaned = rawGloss
                .replace(Regex("""\s+forms\s+Ø.*$"""), "")
                .replace(Regex("""\s+JMdict\s*\|\s*Tatoeba.*$"""), "")
                .replace(Regex("""\s+JMdict\s*$"""), "")
                .trim()
            if (cleaned.isEmpty()) continue

            val lines = cleaned.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
            val defs = mutableListOf<String>()
            val examples = mutableListOf<ExamplePair>()
            var pendingJp: String? = null

            for (line in lines) {
                when {
                    line.startsWith("EX_JP:") -> {
                        pendingJp = line.removePrefix("EX_JP:").trim()
                    }
                    line.startsWith("EX_EN:") -> {
                        val en = line.removePrefix("EX_EN:").trim()
                        val jp = pendingJp.orEmpty()
                        pendingJp = null
                        if (jp.isNotBlank() || en.isNotBlank()) {
                            examples.add(ExamplePair(jp, en))
                        }
                    }
                    else -> {
                        if (pendingJp != null) {
                            examples.add(ExamplePair(pendingJp!!, ""))
                            pendingJp = null
                        }
                        defs.add(line.removePrefix("• ").trim())
                    }
                }
            }
            if (pendingJp != null) {
                examples.add(ExamplePair(pendingJp!!, ""))
            }

            // Also handle already-imported single-line Jitendex entries cleanly:
            // extract leading POS tags and inline Japanese/English example tails.
            val extractedPos = mutableListOf<String>()
            val finalDefs = mutableListOf<String>()
            for (d in defs) {
                var rest = d
                // Pull leading lowercase POS keywords (e.g. "conjunction interjection kana ...").
                while (true) {
                    val firstWord = rest.substringBefore(' ', "")
                    if (firstWord.lowercase() in knownPosTokens && rest.length > firstWord.length + 1) {
                        extractedPos.add(firstWord)
                        rest = rest.substring(firstWord.length).trimStart()
                    } else {
                        break
                    }
                }
                // Split inline Japanese example sentence if present after English gloss.
                val jpStart = rest.indexOfFirst { it in '\u3040'..'\u30FF' || it in '\u4E00'..'\u9FFF' }
                if (jpStart > 3 && examples.isEmpty()) {
                    val engDef = rest.substring(0, jpStart).trim()
                    val tail = rest.substring(jpStart).trim()
                    if (engDef.isNotBlank()) finalDefs.add(engDef)
                    val jpEnd = tail.indexOfFirst { it == '。' || it == '！' || it == '？' }
                    if (jpEnd in 1 until tail.length - 2) {
                        val jpEx = tail.substring(0, jpEnd + 1).trim()
                        val enEx = tail.substring(jpEnd + 1).trim()
                        examples.add(ExamplePair(jpEx, enEx))
                    } else if (tail.isNotBlank()) {
                        examples.add(ExamplePair(tail, ""))
                    }
                } else if (rest.isNotBlank()) {
                    finalDefs.add(rest)
                }
            }

            if (finalDefs.isNotEmpty() || examples.isNotEmpty()) {
                out.add(StyledSense(extractedPos.distinct().take(4), finalDefs, examples.take(2)))
            }
        }
        return out
    }

    /** Generates Jidoujisho-styled HTML for the Glossary field of exported Anki cards. */
    fun toAnkiGlossaryHtml(match: LookupMatch): String {
        val senses = parseSenses(match)
        val headerTags = parseMatchTags(match)
        return buildString {
            append("<div class=\"dantotsu-gloss\">")
            append("<div style=\"margin-bottom:4px;\">")
            append("<b style=\"font-size:1.15em;\">${escapeHtml(match.term)}</b>")
            if (match.reading.isNotBlank() && match.reading != match.term) {
                append(" <span style=\"color:#7E57C2;\">[${escapeHtml(match.reading)}]</span>")
            }
            match.frequency?.let { f ->
                append(" <span style=\"background:#311B92;color:#EDE7F6;padding:1px 5px;border-radius:4px;font-size:0.8em;\">#${escapeHtml(f.display)}</span>")
            }
            for (tag in headerTags) {
                append(" <span style=\"background:#455A64;color:#ECEFF1;padding:1px 5px;border-radius:4px;font-size:0.75em;\">${escapeHtml(tag)}</span>")
            }
            append("</div>")

            append("<ol style=\"margin:4px 0 0 18px;padding:0;\">")
            for (sense in senses) {
                append("<li style=\"margin-bottom:6px;\">")
                if (sense.posTags.isNotEmpty()) {
                    for (pos in sense.posTags) {
                        append("<span style=\"background:#5E35B1;color:#FFFFFF;padding:1px 5px;border-radius:4px;font-size:0.75em;margin-right:4px;\">${escapeHtml(pos)}</span>")
                    }
                }
                if (sense.definitions.isNotEmpty()) {
                    append(sense.definitions.joinToString("; ") { escapeHtml(it) })
                }
                for (ex in sense.examples) {
                    append("<div style=\"margin-top:3px;padding-left:8px;border-left:2px solid #9575CD;font-size:0.9em;\">")
                    if (ex.japanese.isNotBlank()) append("<div>${escapeHtml(ex.japanese)}</div>")
                    if (ex.english.isNotBlank()) append("<div style=\"font-style:italic;opacity:0.85;\">${escapeHtml(ex.english)}</div>")
                    append("</div>")
                }
                append("</li>")
            }
            append("</ol>")
            append("<div style=\"font-size:0.75em;opacity:0.7;margin-top:4px;\">${escapeHtml(match.dictionaryTitle)}</div>")
            append("</div>")
        }
    }

    fun highlightWordInSentenceHtml(sentence: String, word: String): String {
        val safeSentence = escapeHtml(sentence)
        if (word.isBlank()) return safeSentence
        val safeWord = escapeHtml(word)
        return safeSentence.replaceFirst(
            safeWord,
            "<b style=\"color:#FFCA28;\">$safeWord</b>"
        )
    }

    private fun escapeHtml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
}
