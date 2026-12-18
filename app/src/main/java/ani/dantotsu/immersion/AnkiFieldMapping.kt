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

/**
 * Customizable Anki field mapping supporting presets (Kiku, Standard/Lapis) and arbitrary
 * custom static/dynamic fields (such as IsCloze = 1).
 */
object AnkiFieldMapping {

    val availablePlaceholders = listOf(
        "{expression}" to "Dictionary headword",
        "{reading}" to "Kana reading",
        "{glossary}" to "Styled Jidoujisho HTML definition",
        "{meaning_plain}" to "Plain-text definition",
        "{sentence}" to "Context sentence",
        "{sentence_highlighted}" to "Context sentence with bold word",
        "{translation}" to "Gemini sentence translation",
        "{picture}" to "Screenshot <img> tag",
        "{source}" to "Anime/Manga title & episode",
        "{clip_window}" to "Timestamp range (e.g. 04:12–04:16)",
        "{frequency}" to "Frequency rank badge",
    )

    fun kikuPreset(): List<AnkiFieldRule> = listOf(
        AnkiFieldRule("Expression", "{expression}"),
        AnkiFieldRule("ExpressionReading", "{reading}"),
        AnkiFieldRule("Sentence", "{sentence_highlighted}"),
        AnkiFieldRule("Glossary", "{glossary}"),
        AnkiFieldRule("SentenceMeaning", "{translation}"),
        AnkiFieldRule("Picture", "{picture}"),
        AnkiFieldRule("MiscInfo", "{source} • {clip_window}"),
        AnkiFieldRule("Frequency", "{frequency}"),
        AnkiFieldRule("IsCloze", "1"),
    )

    fun standardPreset(): List<AnkiFieldRule> = listOf(
        AnkiFieldRule("Expression", "{expression}"),
        AnkiFieldRule("Reading", "{reading}"),
        AnkiFieldRule("Meaning", "{glossary}"),
        AnkiFieldRule("Sentence", "{sentence_highlighted}"),
        AnkiFieldRule("Translation", "{translation}"),
        AnkiFieldRule("Picture", "{picture}"),
        AnkiFieldRule("Source", "{source} • {clip_window}"),
    )

    fun loadRules(): List<AnkiFieldRule> {
        val raw = PrefManager.getVal<String>(PrefName.ImmersionAnkiFieldMapping).trim()
        if (raw.isEmpty()) return standardPreset()
        return runCatching { Mapper.json.decodeFromString<List<AnkiFieldRule>>(raw) }
            .getOrElse { standardPreset() }
            .ifEmpty { standardPreset() }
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
        val pictureHtml = mediaFileName?.let { "<img src=\"$it\">" }.orEmpty()
        val glossaryHtml = card.styledGlossaryHtml?.takeIf { it.isNotBlank() } ?: card.meaning
        val sentenceHighlighted = JidoujishoFormatter.highlightWordInSentenceHtml(card.sentence, card.expression)

        return template
            .replace("{expression}", card.expression)
            .replace("{reading}", card.reading)
            .replace("{glossary}", glossaryHtml)
            .replace("{meaning_plain}", card.meaning)
            .replace("{sentence}", card.sentence)
            .replace("{sentence_highlighted}", sentenceHighlighted)
            .replace("{translation}", card.sentenceTranslation.orEmpty())
            .replace("{picture}", pictureHtml)
            .replace("{source}", card.sourceTitle.orEmpty())
            .replace("{clip_window}", card.clipWindow.orEmpty())
            .replace("{frequency}", card.frequencyDisplay.orEmpty())
            .trim()
            .removePrefix("•")
            .removeSuffix("•")
            .trim()
    }
}
