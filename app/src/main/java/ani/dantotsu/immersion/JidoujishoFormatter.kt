package ani.dantotsu.immersion

data class ExamplePair(
    val japanese: String,
    val english: String,
)

data class StyledSense(
    val posTags: List<String>,
    val miscTags: List<String>,
    val fieldTags: List<String>,
    val definitions: List<String>,
    val notes: List<String>,
    val xrefs: List<String>,
    val antonyms: List<String>,
    val examples: List<ExamplePair>,
)

/**
 * Yomitan / Jitendex structured-content formatter for BOTH:
 * 1. In-app dictionary rendering (Compact Popup & Full Dictionary Sheet) via full Yomitan/Jitendex
 *    HTML + CSS (`structured-content.css` + Kiku/Jitendex `data-sc-content` rules + bundled `styles.css`).
 * 2. Anki flashcard export (`{glossary}` / `{single-glossary-*}`), preserving official Yomitan
 *    `<div class="yomitan-glossary"><ol><li data-dictionary="...">` structure and `data-sc-*`
 *    attributes so Kiku, Lapis, and Yomitan templates style every section identically to desktop.
 */
object JidoujishoFormatter {

    private val posTokens = setOf(
        "noun", "verb", "adjective", "adverb", "conjunction", "interjection", "particle",
        "pronoun", "expression", "prefix", "suffix", "counter", "auxiliary", "numeric",
        "transitive", "intransitive", "ichidan", "godan", "suru", "na-adj", "i-adj",
        "no-adj", "pre-noun", "copula", "n", "v1", "v5", "vs", "vk", "adj-i", "adj-na",
        "adj-no", "adv", "exp", "prt", "int", "conj", "pn", "aux", "ctr", "pref", "suf",
    )

    private val miscTokens = setOf(
        "kana", "uk", "archaic", "arch", "colloquial", "col", "slang", "sl", "polite", "pol",
        "honorific", "hon", "humble", "hum", "vulgar", "vulg", "idiomatic", "id", "formal",
        "form", "literary", "lit", "onomatopoeic", "on-mim", "mimetic", "derogatory", "derog",
        "familiar", "fam", "dated", "obs", "obsolete", "rare", "sensitive", "sens", "jocular",
        "joc", "abbr", "abbreviation", "proverb", "male", "female", "child", "manga", "net-sl",
    )

    private val fieldTokens = setOf(
        "comp", "computing", "med", "medicine", "math", "law", "ling", "linguistics",
        "biol", "biology", "chem", "chemistry", "phys", "physics", "econ", "economics",
        "finc", "finance", "bus", "business", "sports", "music", "art", "food", "bot",
        "zool", "anat", "astron", "geol", "geom", "mil", "military", "buddh", "shinto",
        "christn", "mahj", "shogi", "sumo", "baseb", "vidg", "anime", "film", "tv",
        "archit", "engr", "aviat", "rail", "maritime", "psych", "phil", "hist", "myth",
    )

    private val rubyParenRegex = Regex("""([\u4E00-\u9FFF々ヶ]+)\s*\(([\u3040-\u309F\u30A0-\u30FFー]+)\)""")
    private val jpCharSpaceRegex = Regex("""([\u3040-\u30FF\u4E00-\u9FFF々ヶ、。！？「」『』（）])\s+([\u3040-\u30FF\u4E00-\u9FFF々ヶ、。！？「」『』（）])""")

    fun parseMatchTags(match: LookupMatch): List<String> {
        val raw = match.tags.split(Regex("""[\s,;]+"""))
            .map { it.trim() }
            .filter { it.isNotBlank() }
        return raw.distinct().take(6)
    }

    /**
     * Generates official Yomitan-compatible structured-content HTML for Anki `{glossary}` /
     * `{single-glossary-*}` fields.
     * - When [match.glossaryHtml] is available (all v3+ imported Yomitan dictionaries), emits the
     *   exact Yomitan DOM (`<div class="yomitan-glossary"><ol><li data-dictionary="...">...`) with
     *   all `data-sc-*`, `gloss-sc-*`, `<ruby><rt>`, `<details><summary>`, and inline CSS intact.
     * - For pre-v3 legacy DB rows (before re-import), upgrades them into the same `data-sc-content`
     *   HTML schema with ruby restoration, POS/misc/field pills, notes, xrefs, and styled example sentences.
     */
    fun toAnkiGlossaryHtml(match: LookupMatch): String {
        val dictAttr = escapeHtmlAttr(match.dictionaryTitle)
        val innerList = if (match.glossaryHtml.isNotEmpty()) {
            buildString {
                if (match.glossaryHtml.size == 1) {
                    append("<span class=\"structured-content\">")
                    append(match.glossaryHtml.first())
                    append("</span>")
                } else {
                    append("<ol class=\"gloss-list\">")
                    for (gHtml in match.glossaryHtml) {
                        append("<li class=\"gloss-item\"><span class=\"structured-content\">")
                        append(gHtml)
                        append("</span></li>")
                    }
                    append("</ol>")
                }
            }
        } else {
            buildLegacyStructuredHtml(match, maxSenses = 8)
        }

        return "<div class=\"yomitan-glossary\" data-dictionary=\"$dictAttr\">" +
            "<ol><li data-dictionary=\"$dictAttr\">$innerList</li></ol>" +
            "</div>"
    }

    /**
     * Builds a complete self-contained HTML document for rendering inside the in-app Compact Popup
     * and Full Dictionary Sheet WebView with official Yomitan `structured-content.css`, Jitendex
     * `data-sc-content` rules (matching Kiku & desktop Yomitan), and the dictionary's own `styles.css`.
     */
    fun buildInAppGlossaryDocument(
        match: LookupMatch,
        textColorHex: String,
        secondaryTextHex: String,
        primaryHex: String,
        onPrimaryHex: String,
        secondaryContainerHex: String,
        onSecondaryContainerHex: String,
        tertiaryContainerHex: String,
        onTertiaryContainerHex: String,
        surfaceHighHex: String,
        borderHex: String,
        compact: Boolean,
    ): String {
        val bodyHtml = if (match.glossaryHtml.isNotEmpty()) {
            val items = if (compact) match.glossaryHtml.take(4) else match.glossaryHtml
            buildString {
                append("<div class=\"yomitan-glossary\" data-dictionary=\"${escapeHtmlAttr(match.dictionaryTitle)}\">")
                if (items.size == 1) {
                    append("<span class=\"structured-content\">${items.first()}</span>")
                } else {
                    append("<ol class=\"gloss-root-list\">")
                    for (item in items) {
                        append("<li><span class=\"structured-content\">$item</span></li>")
                    }
                    append("</ol>")
                }
                append("</div>")
            }
        } else {
            "<div class=\"yomitan-glossary\" data-dictionary=\"${escapeHtmlAttr(match.dictionaryTitle)}\">" +
                buildLegacyStructuredHtml(match, maxSenses = if (compact) 4 else 8) +
                "</div>"
        }

        val fontSizePx = if (compact) 13 else 14
        val bundledCss = match.stylesCss.takeIf { it.isNotBlank() }.orEmpty()

        return """
<!DOCTYPE html>
<html>
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0, user-scalable=no">
<style>
:root {
    --text-color: $textColorHex;
    --text-color-muted: $secondaryTextHex;
    --accent-color: $primaryHex;
    --on-accent-color: $onPrimaryHex;
    --badge-pos-bg: $secondaryContainerHex;
    --badge-pos-fg: $onSecondaryContainerHex;
    --badge-misc-bg: $tertiaryContainerHex;
    --badge-misc-fg: $onTertiaryContainerHex;
    --card-bg: $surfaceHighHex;
    --border-color: $borderHex;
    --warning-color: #FFB74D;
    --antonym-color: #EF5350;
    --dialect-bg: rgba(38, 166, 154, 0.22);
    --dialect-fg: #4DB6AC;
    --font-size-no-units: $fontSizePx;
    --line-height: 1.5;
    --list-padding1: 1.15em;
    --list-padding2: 1.4em;
    --background-color-dark1: $surfaceHighHex;
    --text-color-light2: $borderHex;
    --text-color-light3: $secondaryTextHex;
}

* { box-sizing: border-box; }
html, body {
    margin: 0;
    padding: 0;
    background: transparent !important;
    color: var(--text-color);
    font-family: -apple-system, "Noto Sans JP", "Hiragino Kaku Gothic ProN", sans-serif;
    font-size: ${fontSizePx}px;
    line-height: 1.5;
    word-break: break-word;
    overflow-x: hidden;
}

/* Official Yomitan structured-content.css base */
.gloss-root-list, ol.gloss-sc-ol, ul.gloss-sc-ul, ol, ul {
    margin: 2px 0 4px 0;
    padding-left: 1.35em;
}
.gloss-root-list > li, ol > li { margin-bottom: 6px; }
ul[data-sc-content="glossary"] {
    list-style-type: disc;
    padding-left: 1.25em;
    margin: 2px 0 4px 0;
}
ul[data-sc-content="glossary"] > li { margin-bottom: 2px; }

/* Ruby furigana */
ruby { ruby-align: center; }
rt {
    font-size: 0.62em;
    color: var(--text-color-muted);
    font-weight: 400;
    line-height: 1;
}

/* Collapsible details/summary (Examples, Forms, Sense notes) */
details, .gloss-sc-details {
    margin: 4px 0;
    padding-left: 0.25em;
}
summary, .gloss-sc-summary {
    cursor: pointer;
    color: var(--accent-color);
    font-size: 0.9em;
    font-weight: 600;
    list-style-position: outside;
    margin-left: 0.85em;
    padding: 2px 0;
    user-select: none;
}

/* Tables (Jitendex kanji/kana forms tables) */
.gloss-sc-table-container {
    display: block;
    overflow-x: auto;
    margin: 4px 0;
}
table, .gloss-sc-table {
    table-layout: auto;
    border-collapse: collapse;
    font-size: 0.88em;
    margin: 2px 0;
}
th, td, .gloss-sc-th, .gloss-sc-td {
    border: 1px solid var(--border-color);
    padding: 3px 6px;
    vertical-align: top;
}
th, .gloss-sc-th, thead, .gloss-sc-thead {
    font-weight: 600;
    background-color: var(--card-bg);
}

/* ─── Bundled dictionary styles.css (e.g. Jitendex) ─── */
$bundledCss

/* ─── Official Jitendex / Yomitan / Kiku dark-safe theme overrides ─── */
/* POS, Misc, Field, Dialect & Forms tag pills */
span[data-sc-content="part-of-speech-info"],
span[data-sc-content="forms-label"],
span[style*="color: rgb(86, 86, 86)"],
span[style*="background-color: rgb(86, 86, 86)"],
span[style*="background-color:#565656"] {
    display: inline-block;
    background-color: var(--badge-pos-bg) !important;
    color: var(--badge-pos-fg) !important;
    border: none !important;
    border-radius: 5px !important;
    padding: 1px 6px !important;
    margin: 0 4px 3px 0 !important;
    font-size: 0.76em !important;
    font-weight: 600 !important;
    line-height: 1.35 !important;
    vertical-align: baseline;
}

span[data-sc-content="misc-info"],
span[style*="background-color: brown"],
span[style*="background-color:brown"] {
    display: inline-block;
    background-color: var(--badge-misc-bg) !important;
    color: var(--badge-misc-fg) !important;
    border: none !important;
    border-radius: 5px !important;
    padding: 1px 6px !important;
    margin: 0 4px 3px 0 !important;
    font-size: 0.76em !important;
    font-weight: 600 !important;
    line-height: 1.35 !important;
}

span[data-sc-content="field-info"],
span[style*="background-color: purple"],
span[style*="background-color:purple"] {
    display: inline-block;
    background-color: var(--accent-color) !important;
    color: var(--on-accent-color) !important;
    border: none !important;
    border-radius: 5px !important;
    padding: 1px 6px !important;
    margin: 0 4px 3px 0 !important;
    font-size: 0.76em !important;
    font-weight: 600 !important;
    line-height: 1.35 !important;
}

span[data-sc-content="dialect-info"] {
    display: inline-block;
    background-color: var(--dialect-bg) !important;
    color: var(--dialect-fg) !important;
    border-radius: 5px !important;
    padding: 1px 6px !important;
    margin: 0 4px 3px 0 !important;
    font-size: 0.76em !important;
    font-weight: 600 !important;
    line-height: 1.35 !important;
}

span[data-sc-content="info-gloss"],
span[data-sc-content="lit"],
span[data-sc-content="fig"],
span[data-sc-content="expl"] {
    color: var(--text-color-muted) !important;
    font-style: italic;
}

/* Example Sentences (Jitendex example-sentence / -a Japanese / -b English / example-keyword) */
div[data-sc-content="example-sentence"],
li[data-sc-content="example-sentence"] {
    background-color: var(--card-bg) !important;
    border-left: 3px solid var(--accent-color) !important;
    border-top: none !important;
    border-right: none !important;
    border-bottom: none !important;
    border-radius: 0 8px 8px 0 !important;
    padding: 6px 9px !important;
    margin: 5px 0 !important;
    list-style: none !important;
}
div[data-sc-content="example-sentence-a"],
li[data-sc-content="example-sentence-a"] {
    color: var(--text-color) !important;
    font-size: 0.96em !important;
    line-height: 1.65 !important;
    letter-spacing: 0.01em;
    list-style: none !important;
    margin-bottom: 2px;
}
div[data-sc-content="example-sentence-b"],
li[data-sc-content="example-sentence-b"] {
    color: var(--text-color-muted) !important;
    font-size: 0.88em !important;
    font-style: italic;
    line-height: 1.4 !important;
    list-style: none !important;
}
div[data-sc-content="example-sentence"] span[style^="color"],
span[data-sc-content="example-keyword"],
span[data-sc-content="example-sentence-a"] b,
div[data-sc-content="example-sentence-a"] b {
    color: var(--accent-color) !important;
    font-weight: 700 !important;
    text-decoration: underline;
    text-decoration-color: var(--accent-color);
    text-underline-offset: 2px;
}

/* Sense Notes */
div[data-sc-content="sense-note"] {
    background-color: var(--card-bg) !important;
    border-left: 3px solid var(--warning-color) !important;
    border-radius: 0 7px 7px 0 !important;
    padding: 5px 8px !important;
    margin: 4px 0 !important;
    font-size: 0.88em !important;
    color: var(--text-color-muted) !important;
}
div[data-sc-content="sense-note"] div[style*="color"] {
    color: var(--text-color-muted) !important;
}

/* Cross-References (See also) */
div[data-sc-content="xref"] {
    background-color: var(--card-bg) !important;
    border-left: 3px solid var(--accent-color) !important;
    border-radius: 0 7px 7px 0 !important;
    padding: 4px 8px !important;
    margin: 4px 0 !important;
    font-size: 0.88em !important;
}
div[data-sc-content="xref"] span[data-sc-content="reference-label"] {
    color: var(--accent-color) !important;
    font-weight: 600 !important;
}

/* Antonyms */
div[data-sc-content="antonym"] {
    background-color: var(--card-bg) !important;
    border-left: 3px solid var(--antonym-color) !important;
    border-radius: 0 7px 7px 0 !important;
    padding: 4px 8px !important;
    margin: 4px 0 !important;
    font-size: 0.88em !important;
}

/* Forms & Attribution */
div[data-sc-content="forms"],
div[data-sc-content="formsTable"] {
    margin-top: 4px;
    font-size: 0.88em;
}
div[data-sc-content="attribution"],
span[data-sc-content="attribution"] {
    display: block;
    margin-top: 6px;
    font-size: 0.75em !important;
    color: var(--text-color-muted) !important;
    opacity: 0.7;
}
a, span[data-sc-content="xref-glossary"] {
    color: var(--accent-color) !important;
    text-decoration: none;
}
</style>
</head>
<body>
$bodyHtml
<script>
(function() {
  function report() {
    if (window.DantotsuGloss) {
      var h = Math.ceil(Math.max(document.body.scrollHeight, document.documentElement.scrollHeight)) + 4;
      window.DantotsuGloss.onHeight(h);
    }
  }
  window.addEventListener('load', report);
  document.addEventListener('toggle', report, true);
  if (typeof ResizeObserver !== 'undefined') {
    new ResizeObserver(report).observe(document.body);
  }
  report();
  setTimeout(report, 60);
})();
</script>
</body>
</html>
        """.trimIndent()
    }

    /**
     * Upgrades pre-v3 legacy plain-text Jitendex rows (already in SQLite before re-import)
     * into proper `data-sc-content` structured HTML with restored `<ruby><rt>` furigana,
     * POS/misc/field pills, sense notes, xrefs, and styled Japanese/English example sentences.
     */
    private fun buildLegacyStructuredHtml(match: LookupMatch, maxSenses: Int): String {
        val senses = parseSenses(match).take(maxSenses)
        if (senses.isEmpty()) {
            return "<ul class=\"gloss-sc-ul\" data-sc-content=\"glossary\"><li>${escapeHtml(match.glossaries.joinToString("; "))}</li></ul>"
        }
        return buildString {
            append("<ol class=\"gloss-root-list\">")
            for (sense in senses) {
                append("<li>")
                if (sense.posTags.isNotEmpty() || sense.miscTags.isNotEmpty() || sense.fieldTags.isNotEmpty()) {
                    append("<div class=\"gloss-sc-div\" data-sc-content=\"sense-tags\">")
                    for (pos in sense.posTags) {
                        append("<span class=\"gloss-sc-span\" data-sc-content=\"part-of-speech-info\">${escapeHtml(pos)}</span>")
                    }
                    for (field in sense.fieldTags) {
                        append("<span class=\"gloss-sc-span\" data-sc-content=\"field-info\">${escapeHtml(field)}</span>")
                    }
                    for (misc in sense.miscTags) {
                        append("<span class=\"gloss-sc-span\" data-sc-content=\"misc-info\">${escapeHtml(misc)}</span>")
                    }
                    append("</div>")
                }
                if (sense.definitions.isNotEmpty()) {
                    append("<ul class=\"gloss-sc-ul\" data-sc-content=\"glossary\">")
                    for (def in sense.definitions) {
                        append("<li class=\"gloss-sc-li\">${formatInlineJapaneseAndRuby(def)}</li>")
                    }
                    append("</ul>")
                }
                for (note in sense.notes) {
                    append("<div class=\"gloss-sc-div\" data-sc-content=\"sense-note\">${formatInlineJapaneseAndRuby(note)}</div>")
                }
                for (xref in sense.xrefs) {
                    append("<div class=\"gloss-sc-div\" data-sc-content=\"xref\"><span data-sc-content=\"reference-label\">See also: </span>${formatInlineJapaneseAndRuby(xref)}</div>")
                }
                for (ant in sense.antonyms) {
                    append("<div class=\"gloss-sc-div\" data-sc-content=\"antonym\"><b>Antonym: </b>${formatInlineJapaneseAndRuby(ant)}</div>")
                }
                for (ex in sense.examples) {
                    append("<div class=\"gloss-sc-div\" data-sc-content=\"example-sentence\">")
                    if (ex.japanese.isNotBlank()) {
                        val jpHtml = highlightKeywordInRubyHtml(
                            formatInlineJapaneseAndRuby(cleanBrokenJapaneseSpacing(ex.japanese)),
                            match.matchedSurface.ifBlank { match.term },
                            match.term,
                        )
                        append("<div class=\"gloss-sc-div\" data-sc-content=\"example-sentence-a\">$jpHtml</div>")
                    }
                    if (ex.english.isNotBlank()) {
                        append("<div class=\"gloss-sc-div\" data-sc-content=\"example-sentence-b\">${escapeHtml(ex.english)}</div>")
                    }
                    append("</div>")
                }
                append("</li>")
            }
            append("</ol>")
        }
    }

    fun parseSenses(match: LookupMatch): List<StyledSense> {
        val out = mutableListOf<StyledSense>()
        for (rawGloss in match.glossaries.take(8)) {
            val cleaned = rawGloss
                .replace(Regex("""\s+forms\s+Ø.*$"""), "")
                .replace(Regex("""\s+JMdict\s*\|\s*Tatoeba.*$"""), "")
                .replace(Regex("""\s+JMdict\s*$"""), "")
                .trim()
            if (cleaned.isEmpty()) continue

            val lines = cleaned.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
            val rawDefs = mutableListOf<String>()
            val examples = mutableListOf<ExamplePair>()
            var pendingJp: String? = null

            for (line in lines) {
                when {
                    line.startsWith("EX_JP:") -> {
                        if (pendingJp != null) examples.add(ExamplePair(pendingJp!!, ""))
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
                        rawDefs.add(line.removePrefix("• ").trim())
                    }
                }
            }
            if (pendingJp != null) {
                examples.add(ExamplePair(pendingJp!!, ""))
            }

            val extractedPos = mutableListOf<String>()
            val extractedMisc = mutableListOf<String>()
            val extractedField = mutableListOf<String>()
            val notes = mutableListOf<String>()
            val xrefs = mutableListOf<String>()
            val antonyms = mutableListOf<String>()
            val finalDefs = mutableListOf<String>()

            for (d in rawDefs) {
                var rest = d
                // Pull leading POS / Misc / Field tag tokens (e.g. "noun verb colloquial ...").
                while (true) {
                    val firstWord = rest.substringBefore(' ', "")
                    val lw = firstWord.lowercase()
                    when {
                        lw in posTokens && rest.length > firstWord.length + 1 -> {
                            extractedPos.add(firstWord)
                            rest = rest.substring(firstWord.length).trimStart()
                        }
                        lw in miscTokens && rest.length > firstWord.length + 1 -> {
                            extractedMisc.add(firstWord)
                            rest = rest.substring(firstWord.length).trimStart()
                        }
                        lw in fieldTokens && rest.length > firstWord.length + 1 -> {
                            extractedField.add(firstWord)
                            rest = rest.substring(firstWord.length).trimStart()
                        }
                        else -> break
                    }
                }

                when {
                    rest.startsWith("See also:", ignoreCase = true) || rest.startsWith("see also ", ignoreCase = true) -> {
                        xrefs.add(rest.replaceFirst(Regex("(?i)^see also:?\\s*"), "").trim())
                    }
                    rest.startsWith("Antonym:", ignoreCase = true) || rest.startsWith("antonym ", ignoreCase = true) -> {
                        antonyms.add(rest.replaceFirst(Regex("(?i)^antonym:?\\s*"), "").trim())
                    }
                    rest.startsWith("Note:", ignoreCase = true) ||
                        rest.startsWith("Usually written using kana", ignoreCase = true) ||
                        rest.startsWith("Esp.", ignoreCase = true) ||
                        rest.startsWith("Often ", ignoreCase = true) -> {
                        notes.add(rest)
                    }
                    else -> {
                        // Split inline Japanese example sentence if flattened on one line in legacy DB.
                        val jpStart = rest.indexOfFirst { it in '\u3040'..'\u30FF' || it in '\u4E00'..'\u9FFF' }
                        if (jpStart > 3 && examples.isEmpty() && !rest.startsWith("(")) {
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
                }
            }

            if (finalDefs.isNotEmpty() || examples.isNotEmpty() || notes.isNotEmpty() || xrefs.isNotEmpty()) {
                out.add(
                    StyledSense(
                        posTags = extractedPos.distinct().take(4),
                        miscTags = extractedMisc.distinct().take(4),
                        fieldTags = extractedField.distinct().take(3),
                        definitions = finalDefs,
                        notes = notes.distinct().take(3),
                        xrefs = xrefs.distinct().take(3),
                        antonyms = antonyms.distinct().take(2),
                        examples = examples.take(3),
                    )
                )
            }
        }
        return out
    }

    fun highlightWordInSentenceHtml(sentence: String, word: String): String {
        val safeSentence = escapeHtml(sentence)
        if (word.isBlank()) return safeSentence
        val safeWord = escapeHtml(word)
        return safeSentence.replaceFirst(
            safeWord,
            "<b>$safeWord</b>"
        )
    }

    /**
     * Converts legacy flattened `漢字 (かんじ)` into proper HTML `<ruby>漢字<rt>かんじ</rt></ruby>`.
     */
    private fun formatInlineJapaneseAndRuby(text: String): String {
        val sb = StringBuilder()
        var last = 0
        for (m in rubyParenRegex.findAll(text)) {
            if (m.range.first > last) {
                sb.append(escapeHtml(text.substring(last, m.range.first)))
            }
            sb.append("<ruby>")
                .append(escapeHtml(m.groupValues[1]))
                .append("<rt>")
                .append(escapeHtml(m.groupValues[2]))
                .append("</rt></ruby>")
            last = m.range.last + 1
        }
        if (last < text.length) {
            sb.append(escapeHtml(text.substring(last)))
        }
        return sb.toString()
    }

    /** Removes broken spaces injected between Japanese tokens in pre-v3 flattened rows. */
    private fun cleanBrokenJapaneseSpacing(jp: String): String {
        var cur = jp.trim()
        repeat(3) {
            val next = jpCharSpaceRegex.replace(cur, "$1$2")
            if (next == cur) return cur
            cur = next
        }
        return cur
    }

    private fun highlightKeywordInRubyHtml(html: String, surface: String, term: String): String {
        val targets = listOf(surface, term).filter { it.isNotBlank() }.distinct()
        for (t in targets) {
            val escaped = escapeHtml(t)
            if (html.contains(escaped)) {
                return html.replaceFirst(
                    escaped,
                    "<span data-sc-content=\"example-keyword\">$escaped</span>"
                )
            }
        }
        return html
    }

    private fun escapeHtml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

    private fun escapeHtmlAttr(s: String): String = escapeHtml(s)
        .replace("\"", "&quot;")
}
