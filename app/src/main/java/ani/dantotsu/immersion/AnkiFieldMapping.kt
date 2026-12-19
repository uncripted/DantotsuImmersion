package ani.dantotsu.immersion

import ani.dantotsu.Mapper
import ani.dantotsu.settings.saving.PrefManager
import ani.dantotsu.settings.saving.PrefName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

@Serializable
data class AnkiFieldRule(
    val fieldName: String,
    val valueTemplate: String,
)

data class YomitanMarkerOption(
    val marker: String,
    val description: String,
    val category: String,
)

/**
 * Yomitan-compatible Anki flashcard field configurator & template renderer.
 *
 * Supports official Yomitan handlebars-style `{marker}` syntax, arbitrary mixed HTML/text
 * templates (e.g. `{cloze-prefix}<b>{cloze-body}</b>{cloze-suffix}`), dynamic per-dictionary
 * `{single-glossary-<dict-slug>}` markers, and the official Kiku (`youyoumu/kiku`) / Lapis
 * 24-field note type preset.
 */
object AnkiFieldMapping {

    private val SINGLE_GLOSSARY_REGEX = Regex("""\{single-glossary-([^}]+)\}""")

    val standardMarkers: List<YomitanMarkerOption> = listOf(
        // Term & Reading
        YomitanMarkerOption("{expression}", "Dictionary headword (kanji/term)", "Term"),
        YomitanMarkerOption("{reading}", "Kana reading", "Term"),
        YomitanMarkerOption("{furigana}", "HTML <ruby> furigana", "Term"),
        YomitanMarkerOption("{furigana-plain}", "Plaintext furigana: 漢字[かんじ]", "Term"),
        YomitanMarkerOption("{tags}", "Grammar / usage tags", "Term"),
        YomitanMarkerOption("{part-of-speech}", "Part of speech", "Term"),
        YomitanMarkerOption("{dictionary}", "Source dictionary title", "Term"),
        // Glossary
        YomitanMarkerOption("{glossary}", "Full styled glossary HTML", "Glossary"),
        YomitanMarkerOption("{glossary-brief}", "Plain-text brief definition", "Glossary"),
        YomitanMarkerOption("{glossary-first}", "First dictionary glossary", "Glossary"),
        YomitanMarkerOption("{glossary-first-brief}", "First dictionary brief text", "Glossary"),
        YomitanMarkerOption("{glossary-no-dictionary}", "Glossary without dictionary badge", "Glossary"),
        // Sentence & Cloze
        YomitanMarkerOption("{sentence}", "Raw context sentence", "Sentence"),
        YomitanMarkerOption("{sentence-furigana}", "Sentence with HTML <ruby> furigana", "Sentence"),
        YomitanMarkerOption("{sentence-furigana-plain}", "Sentence with plain furigana", "Sentence"),
        YomitanMarkerOption("{cloze-prefix}", "Sentence text before target word", "Sentence"),
        YomitanMarkerOption("{cloze-body}", "Exact inflected target word in sentence", "Sentence"),
        YomitanMarkerOption("{cloze-suffix}", "Sentence text after target word", "Sentence"),
        YomitanMarkerOption("{cloze-prefix}<b>{cloze-body}</b>{cloze-suffix}", "Sentence with bolded target word (Kiku/Lapis)", "Sentence"),
        YomitanMarkerOption("{popup-selection-text}", "Selected popup text", "Sentence"),
        YomitanMarkerOption("{sentence-translation}", "Gemini sentence translation", "Sentence"),
        // Pitch & Frequency
        YomitanMarkerOption("{pitch-accents}", "Pitch accent notation", "Pitch & Freq"),
        YomitanMarkerOption("{pitch-accent-positions}", "Numerical pitch downstep positions", "Pitch & Freq"),
        YomitanMarkerOption("{pitch-accent-categories}", "Pitch categories (heiban, nakadaka…)", "Pitch & Freq"),
        YomitanMarkerOption("{frequencies}", "Frequency dictionary entries", "Pitch & Freq"),
        YomitanMarkerOption("{frequency-harmonic-rank}", "Harmonic mean frequency rank (for FreqSort)", "Pitch & Freq"),
        YomitanMarkerOption("{frequency-average-rank}", "Average frequency rank", "Pitch & Freq"),
        // Media & Source
        YomitanMarkerOption("{screenshot}", "Captured video/manga panel <img>", "Media & Source"),
        YomitanMarkerOption("{clipboard-image}", "Captured panel <img> (Yomitan alias)", "Media & Source"),
        YomitanMarkerOption("{audio}", "Expression audio [sound:...]", "Media & Source"),
        YomitanMarkerOption("{sentence-audio}", "Sentence audio [sound:...]", "Media & Source"),
        YomitanMarkerOption("{document-title}", "Anime/Manga title & episode/chapter", "Media & Source"),
        YomitanMarkerOption("{clip-window}", "Timestamp / page number", "Media & Source"),
    )

    /**
     * Produces the Yomitan-style slug used in `{single-glossary-<slug>}` markers.
     */
    fun dictionarySlug(title: String): String {
        return title.trim()
            .lowercase()
            .replace(Regex("""[^a-z0-9\u3040-\u30ff\u4e00-\u9fff]+"""), "-")
            .trim('-')
            .ifEmpty { "dictionary" }
    }

    /**
     * Full marker catalog including dynamic `{single-glossary-<slug>}` entries for every
     * installed Yomitan definition dictionary.
     */
    fun allMarkers(installedDictTitles: List<String>): List<YomitanMarkerOption> {
        if (installedDictTitles.isEmpty()) return standardMarkers
        val dynamic = installedDictTitles.distinct().map { title ->
            YomitanMarkerOption(
                marker = "{single-glossary-${dictionarySlug(title)}}",
                description = "Single glossary: $title",
                category = "Dictionaries",
            )
        }
        return standardMarkers + dynamic
    }

    /**
     * Official Kiku (`youyoumu/kiku`) / Lapis 24-field Anki note type preset using exact
     * Yomitan markers from https://github.com/youyoumu/kiku/blob/main/apps/docs/mds/installation.md.
     */
    fun kikuPreset(primaryDictTitle: String? = null): List<AnkiFieldRule> {
        val mainDefMarker = if (!primaryDictTitle.isNullOrBlank()) {
            "{single-glossary-${dictionarySlug(primaryDictTitle)}}"
        } else {
            "{glossary-first}"
        }
        return listOf(
            AnkiFieldRule("Expression", "{expression}"),
            AnkiFieldRule("ExpressionFurigana", "{furigana-plain}"),
            AnkiFieldRule("ExpressionReading", "{reading}"),
            AnkiFieldRule("ExpressionAudio", "{audio}"),
            AnkiFieldRule("RelatedExpression", ""),
            AnkiFieldRule("SelectionText", "{popup-selection-text}"),
            AnkiFieldRule("MainDefinition", mainDefMarker),
            AnkiFieldRule("DefinitionPicture", ""),
            AnkiFieldRule("Sentence", "{cloze-prefix}<b>{cloze-body}</b>{cloze-suffix}"),
            AnkiFieldRule("SentenceFurigana", "{sentence-furigana-plain}"),
            AnkiFieldRule("SentenceTranslation", "{sentence-translation}"),
            AnkiFieldRule("SentenceAudio", "{sentence-audio}"),
            AnkiFieldRule("Picture", "{screenshot}"),
            AnkiFieldRule("Glossary", "{glossary}"),
            AnkiFieldRule("Hint", ""),
            AnkiFieldRule("IsWordAndSentenceCard", ""),
            AnkiFieldRule("IsClickCard", ""),
            AnkiFieldRule("IsSentenceCard", ""),
            AnkiFieldRule("IsAudioCard", ""),
            AnkiFieldRule("PitchPosition", "{pitch-accent-positions}"),
            AnkiFieldRule("PitchCategories", "{pitch-accent-categories}"),
            AnkiFieldRule("Frequency", "{frequencies}"),
            AnkiFieldRule("FreqSort", "{frequency-harmonic-rank}"),
            AnkiFieldRule("MiscInfo", "{document-title}"),
        )
    }

    fun standardPreset(): List<AnkiFieldRule> = listOf(
        AnkiFieldRule("Expression", "{expression}"),
        AnkiFieldRule("Reading", "{reading}"),
        AnkiFieldRule("Meaning", "{glossary}"),
        AnkiFieldRule("Sentence", "{cloze-prefix}<b>{cloze-body}</b>{cloze-suffix}"),
        AnkiFieldRule("Translation", "{sentence-translation}"),
        AnkiFieldRule("Picture", "{screenshot}"),
        AnkiFieldRule("Source", "{document-title}"),
    )

    fun loadRules(): List<AnkiFieldRule> {
        val raw = PrefManager.getVal<String>(PrefName.ImmersionAnkiFieldMapping).trim()
        if (raw.isEmpty()) return standardPreset()
        return runCatching { Mapper.json.decodeFromString<List<AnkiFieldRule>>(raw) }
            .getOrElse { standardPreset() }
            .ifEmpty { standardPreset() }
    }

    /**
     * The saved mapping, or, while the user has not saved one, the Kiku/Lapis preset for a note type
     * that has those fields: the standard preset only fills a few of them.
     */
    fun rulesForModel(realFieldNames: List<String>): List<AnkiFieldRule> {
        val custom = PrefManager.getVal<String>(PrefName.ImmersionAnkiFieldMapping).isNotBlank()
        val rules = loadRules()
        if (custom) return rules
        val fields = realFieldNames.map { it.trim().lowercase() }.toSet()
        val kiku = kikuPreset()
        val kikuHits = kiku.count { it.fieldName.lowercase() in fields }
        val standardHits = rules.count { it.fieldName.lowercase() in fields }
        return if (kikuHits > standardHits) kiku else rules
    }

    fun saveRules(rules: List<AnkiFieldRule>) {
        val cleaned = rules.filter { it.fieldName.isNotBlank() }
        PrefManager.setVal(PrefName.ImmersionAnkiFieldMapping, Mapper.json.encodeToString(cleaned))
    }

    fun renderTemplate(
        template: String,
        card: MinedCard,
        mediaFileName: String?,
    ): String {
        if (template.isBlank()) return ""

        val pictureHtml = mediaFileName?.let { "<img src=\"$it\">" }.orEmpty()
        val audioTag = card.audioFileName?.takeIf { it.isNotBlank() }?.let { "[sound:$it]" }.orEmpty()
        val sentenceAudioTag = card.sentenceAudioFileName?.takeIf { it.isNotBlank() }?.let { "[sound:$it]" }.orEmpty()
        val glossaryHtml = card.styledGlossaryHtml?.takeIf { it.isNotBlank() } ?: card.meaning
        val glossaryNoDict = stripDictionaryBadge(glossaryHtml)

        val hasDistinctReading = card.reading.isNotBlank() && card.reading != card.expression
        val furiganaHtml = if (hasDistinctReading) {
            "<ruby>${card.expression}<rt>${card.reading}</rt></ruby>"
        } else {
            card.expression
        }
        val furiganaPlain = if (hasDistinctReading) {
            "${card.expression}[${card.reading}]"
        } else {
            card.expression
        }

        // Exact Yomitan cloze split: {cloze-prefix}, {cloze-body}, {cloze-suffix}
        val (clozePrefix, clozeBody, clozeSuffix) = splitCloze(
            sentence = card.sentence,
            surface = card.matchedSurface,
            expression = card.expression,
        )
        val sentenceFuriganaHtml = if (hasDistinctReading && clozeBody.isNotEmpty()) {
            "$clozePrefix<ruby>$clozeBody<rt>${card.reading}</rt></ruby>$clozeSuffix"
        } else {
            card.sentence
        }
        val sentenceFuriganaPlain = if (hasDistinctReading && clozeBody.isNotEmpty()) {
            val space = if (clozePrefix.isNotEmpty() && !clozePrefix.endsWith(' ')) " " else ""
            "$clozePrefix$space$clozeBody[${card.reading}]$clozeSuffix"
        } else {
            card.sentence
        }
        val sentenceHighlighted = if (clozeBody.isNotEmpty()) {
            "$clozePrefix<b>$clozeBody</b>$clozeSuffix"
        } else {
            JidoujishoFormatter.highlightWordInSentenceHtml(card.sentence, card.expression)
        }

        val freqRankStr = card.frequencyRank?.toString()
            ?: extractLeadingNumber(card.frequencyDisplay)
            ?: ""
        val freqHtml = card.frequencyDisplay?.takeIf { it.isNotBlank() }?.let {
            "<ul><li>$it</li></ul>"
        }.orEmpty()
        val cardDictSlug = card.dictionaryTitle?.takeIf { it.isNotBlank() }?.let { dictionarySlug(it) }

        // First expand dynamic `{single-glossary-<slug>}` markers.
        var rendered = SINGLE_GLOSSARY_REGEX.replace(template) { m ->
            val requestedSlug = m.groupValues[1].trim().lowercase()
            if (cardDictSlug == null || cardDictSlug == requestedSlug ||
                cardDictSlug.contains(requestedSlug) || requestedSlug.contains(cardDictSlug)
            ) {
                glossaryHtml
            } else {
                // If user only has a different dictionary matched for this card, fall back gracefully
                // to the matched glossary so MainDefinition is never accidentally blank.
                glossaryHtml
            }
        }

        rendered = rendered
            // Standard Yomitan Term markers
            .replace("{expression}", card.expression)
            .replace("{reading}", card.reading)
            .replace("{furigana}", furiganaHtml)
            .replace("{furigana-plain}", furiganaPlain)
            .replace("{tags}", card.tags.orEmpty())
            .replace("{part-of-speech}", card.tags.orEmpty())
            .replace("{dictionary}", card.dictionaryTitle.orEmpty())
            // Standard Yomitan Glossary markers
            .replace("{glossary}", glossaryHtml)
            .replace("{glossary-brief}", card.meaning)
            .replace("{glossary-first}", glossaryHtml)
            .replace("{glossary-first-brief}", card.meaning)
            .replace("{glossary-no-dictionary}", glossaryNoDict)
            // Standard Yomitan Sentence & Cloze markers
            .replace("{sentence}", card.sentence)
            .replace("{sentence-furigana}", sentenceFuriganaHtml)
            .replace("{sentence-furigana-plain}", sentenceFuriganaPlain)
            .replace("{cloze-prefix}", clozePrefix)
            .replace("{cloze-body}", clozeBody)
            .replace("{cloze-suffix}", clozeSuffix)
            .replace("{popup-selection-text}", card.selectionText.orEmpty())
            .replace("{selection-text}", card.selectionText.orEmpty())
            // Standard Yomitan Pitch & Frequency markers
            .replace("{pitch-accents}", card.pitchPositions.orEmpty())
            .replace("{pitch-accent-positions}", card.pitchPositions.orEmpty())
            .replace("{pitch-accent-categories}", card.pitchCategories.orEmpty())
            .replace("{frequencies}", freqHtml)
            .replace("{frequency-harmonic-rank}", freqRankStr)
            .replace("{frequency-average-rank}", freqRankStr)
            // Standard Yomitan Media & Document markers
            .replace("{screenshot}", pictureHtml)
            .replace("{clipboard-image}", pictureHtml)
            .replace("{audio}", audioTag)
            .replace("{sentence-audio}", sentenceAudioTag)
            .replace("{document-title}", card.sourceTitle.orEmpty())
            // Immersion extensions
            .replace("{sentence-translation}", card.sentenceTranslation.orEmpty())
            .replace("{clip-window}", card.clipWindow.orEmpty())
            // Legacy DantotsuImmersion aliases (backwards compatibility)
            .replace("{meaning_plain}", card.meaning)
            .replace("{sentence_highlighted}", sentenceHighlighted)
            .replace("{translation}", card.sentenceTranslation.orEmpty())
            .replace("{picture}", pictureHtml)
            .replace("{source}", card.sourceTitle.orEmpty())
            .replace("{clip_window}", card.clipWindow.orEmpty())
            .replace("{frequency}", card.frequencyDisplay.orEmpty())

        return rendered.trim()
    }

    private fun splitCloze(
        sentence: String,
        surface: String?,
        expression: String,
    ): Triple<String, String, String> {
        if (sentence.isEmpty()) return Triple("", "", "")
        val target = listOfNotNull(
            surface?.takeIf { it.isNotBlank() },
            expression.takeIf { it.isNotBlank() },
        ).firstOrNull { sentence.contains(it) }
        if (target == null) return Triple(sentence, "", "")
        val idx = sentence.indexOf(target)
        return Triple(
            sentence.substring(0, idx),
            target,
            sentence.substring(idx + target.length),
        )
    }

    private fun stripDictionaryBadge(html: String): String {
        return html.replace(Regex("""<span[^>]*data-dict-badge[^>]*>.*?</span>""", RegexOption.DOT_MATCHES_ALL), "")
            .trim()
    }

    private fun extractLeadingNumber(text: String?): String? {
        if (text.isNullOrBlank()) return null
        return Regex("""\d+""").find(text)?.value
    }
}
