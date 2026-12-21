package ani.dantotsu.immersion

import android.content.Context
import ani.dantotsu.Mapper
import ani.dantotsu.util.Logger
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

data class SubtitleToken(
    val text: String,
    val start: Int,
    val end: Int,
    val isWord: Boolean,
)

data class LookupMatch(
    val term: String,
    val reading: String,
    val matchedSurface: String,
    val tags: String,
    val glossaries: List<String>,
    val dictionaryTitle: String,
    val fromOnlineFallback: Boolean = false,
    val frequency: FrequencyInfo? = null,
    val glossaryHtml: List<String> = emptyList(),
    val stylesCss: String = "",
)

/**
 * Japanese word tokenizer, deinflector, filler filter, and longest-match lookup engine against
 * offline Yomitan definition + frequency dictionaries (with Jisho.org online fallback).
 */
object JapaneseLookupEngine {

    private val deinflectRules = listOf(
        "ませんでした" to listOf("る", "う", "く", "ぐ", "す", "つ", "ぬ", "ぶ", "む"),
        "なかった" to listOf("る", "う", "く", "ぐ", "す", "つ", "ぬ", "ぶ", "む", "い"),
        "ていました" to listOf("る", "う", "く", "ぐ", "す", "つ", "ぬ", "ぶ", "む"),
        "ている" to listOf("る", "う", "く", "ぐ", "す", "つ", "ぬ", "ぶ", "む"),
        "ていた" to listOf("る", "う", "く", "ぐ", "す", "つ", "ぬ", "ぶ", "む"),
        "てる" to listOf("る", "う", "く", "ぐ", "す", "つ", "ぬ", "ぶ", "む"),
        "てた" to listOf("る", "う", "く", "ぐ", "す", "つ", "ぬ", "ぶ", "む"),
        "ました" to listOf("る", "う", "く", "ぐ", "す", "つ", "ぬ", "ぶ", "む"),
        "ません" to listOf("る", "う", "く", "ぐ", "す", "つ", "ぬ", "ぶ", "む"),
        "ます" to listOf("る", "う", "く", "ぐ", "す", "つ", "ぬ", "ぶ", "む"),
        "ない" to listOf("る", "う", "く", "ぐ", "す", "つ", "ぬ", "ぶ", "む", "い"),
        "かった" to listOf("い"),
        "くない" to listOf("い"),
        "られる" to listOf("る"),
        "させる" to listOf("る"),
        "たい" to listOf("る", "う", "く", "ぐ", "す", "つ", "ぬ", "ぶ", "む"),
        "って" to listOf("う", "つ", "る"),
        "った" to listOf("う", "つ", "る"),
        "んで" to listOf("ぬ", "ぶ", "む"),
        "んだ" to listOf("ぬ", "ぶ", "む"),
        "いて" to listOf("く"),
        "いた" to listOf("く"),
        "いで" to listOf("ぐ"),
        "いだ" to listOf("ぐ"),
        "して" to listOf("す", "する"),
        "した" to listOf("す", "する"),
        "て" to listOf("る"),
        "た" to listOf("る"),
        "く" to listOf("い"),
        "ず" to listOf("る", "う", "く", "ぐ", "す", "つ", "ぬ", "ぶ", "む"),
        "よう" to listOf("る"),
        "おう" to listOf("う"),
        "こう" to listOf("く"),
        "そう" to listOf("す"),
        "とう" to listOf("つ"),
        "のう" to listOf("ぬ"),
        "ぼう" to listOf("ぶ"),
        "もう" to listOf("む"),
        "ろう" to listOf("る"),
    )

    private val iStemToU = mapOf(
        'い' to 'う', 'き' to 'く', 'ぎ' to 'ぐ', 'し' to 'す',
        'ち' to 'つ', 'に' to 'ぬ', 'び' to 'ぶ', 'み' to 'む', 'り' to 'る',
    )

    private val aStemToU = mapOf(
        'わ' to 'う', 'か' to 'く', 'が' to 'ぐ', 'さ' to 'す',
        'た' to 'つ', 'な' to 'ぬ', 'ば' to 'ぶ', 'ま' to 'む', 'ら' to 'る',
    )

    /** Case particles: a kana run starting with one is rarely a word written in kana (なる, やる are). */
    private val caseParticles = setOf('は', 'が', 'を', 'に', 'で', 'へ', 'と', 'の', 'も')

    private val standaloneParticles = setOf(
        'は', 'が', 'を', 'に', 'で', 'へ', 'と', 'の', 'も', 'や', 'か', 'ね', 'よ', 'わ', 'さ', 'な', 'ぞ', 'ぜ'
    )

    private val spokenFillers = setOf(
        "あ", "ああ", "あー", "あぁ", "え", "ええ", "えー", "えっ", "えっと", "えーと",
        "う", "うう", "うー", "うーん", "うん", "うわ", "うわあ", "お", "おお", "おー", "おい",
        "ん", "んー", "ふ", "ふふ", "ふふふ", "はは", "ははは", "へへ", "ほほ", "くく",
        "きゃ", "きゃあ", "わあ", "わー", "さあ", "さぁ", "まあ", "まぁ", "ねえ", "ねぇ", "なあ", "なぁ",
        "あの", "あのー", "その", "ほら", "よし", "いや", "いやあ", "あっ", "おっ", "うっ", "くっ", "ぐっ",
        "はっ", "ふっ", "ふん", "へえ", "へー", "ほう", "ほー", "わっ", "ぎゃ", "ぎゃあ",
        "ア", "アー", "エ", "エー", "ウ", "ウー", "オ", "オー", "ン", "ハハ", "フフ", "キャー",
    )

    private val punctuationChars = setOf(
        ' ', '\t', '\n', '\r', '　', '。', '、', '！', '？', '!', '?', '.', ',', ':', ';',
        '「', '」', '『', '』', '（', '）', '(', ')', '【', '】', '[', ']', '…', '・', '—', '―', 'ー', '♪', '〜', '~'
    )

    /**
     * Returns true if [word] is a non-lexical filler, single-kana interjection (like 'さ', 'ね', 'あ'),
     * or repeated vocalization that should NOT be highlighted as unknown or auto-mined.
     */
    fun isNoiseOrFillerWord(word: String): Boolean {
        val clean = word.trim()
        if (clean.isEmpty()) return true
        val hira = katakanaToHiragana(clean)
        if (clean in spokenFillers || hira in spokenFillers) return true
        // Single-character kana (no kanji) is almost always a particle or interjection ('さ', 'ね', 'よ', 'あ').
        if (clean.length == 1 && !isKanji(clean[0])) return true
        // Pure elongated/repeated kana vocalizations like ああああ, ううう, ー, っっ.
        val stripped = hira.replace("ー", "").replace("っ", "").replace("ぁ", "").replace("ぃ", "")
            .replace("ぅ", "").replace("ぇ", "").replace("ぉ", "")
        if (stripped.isEmpty()) return true
        if (stripped.all { it == stripped[0] } && !isKanji(stripped[0])) return true
        return false
    }

    /**
     * Exposes single-word deinflected base-form candidates (verb/adj conjugations -> dictionary form)
     * so known-word checks treat inflected forms of an Anki word as known without matching idioms.
     */
    fun deinflectCandidates(surface: String): Set<String> = expandCandidates(surface)

    fun tokenize(context: Context, sentence: String): List<SubtitleToken> {
        if (sentence.isEmpty()) return emptyList()
        val store = YomitanDictionaryStore.getInstance(context)
        val hasDict = store.hasEnabledDictionaries()

        val tokens = mutableListOf<SubtitleToken>()
        var i = 0
        val n = sentence.length

        while (i < n) {
            val ch = sentence[i]
            if (isSeparator(ch)) {
                tokens.add(SubtitleToken(ch.toString(), i, i + 1, isWord = false))
                i++
                continue
            }

            // A particle before kanji or katakana is usually its own token (は今日 -> は + 今日), but
            // the dictionary is asked first so set phrases that start with one (に関して, と共に)
            // stay whole. Two-character hits are not trusted there, as they are mostly accidental.
            val particleBeforeWord = ch in standaloneParticles && i + 1 < n &&
                (isKatakana(sentence[i + 1]) || isKanji(sentence[i + 1]))

            // A katakana run is one word (a name or loanword such as エーラ) unless the dictionary
            // knows a longer span from here: a shorter hit (エー) would split the name.
            val katakanaRun = if (isKatakana(ch) && ch != 'ー') heuristicTokenEnd(sentence, i) - i else 0

            if (hasDict) {
                val spans = dictionarySpans(store, sentence, i)
                val match = chooseSpan(store, sentence, i, spans, if (particleBeforeWord) 3 else 2)
                val matchedLen = match.length
                if (katakanaRun > 1 && matchedLen < katakanaRun) {
                    tokens.add(SubtitleToken(sentence.substring(i, i + katakanaRun), i, i + katakanaRun, isWord = true))
                    i += katakanaRun
                    continue
                }
                if (matchedLen >= (if (particleBeforeWord) 3 else 2)) {
                    // Greedy matching swallows the first kana of the next word (な+もの read as なも,
                    // も+しれません as もし). When a word starting one kana later runs past this match,
                    // or reaches as far while this one only matched a reading, this kana stands alone
                    // and the next word stays whole.
                    if (isHiragana(ch) && i + 1 < n) {
                        val nextLen = findLongestDictionarySpan(store, sentence, i + 1)
                        if (nextLen >= 2 && (nextLen > matchedLen || (nextLen == matchedLen && !match.byTerm))) {
                            tokens.add(SubtitleToken(ch.toString(), i, i + 1, isWord = true))
                            i++
                            continue
                        }
                    }
                    tokens.add(SubtitleToken(sentence.substring(i, i + matchedLen), i, i + matchedLen, isWord = true))
                    i += matchedLen
                    continue
                }
            }

            if (particleBeforeWord) {
                tokens.add(SubtitleToken(ch.toString(), i, i + 1, isWord = true))
                i++
                continue
            }

            val end = heuristicTokenEnd(sentence, i)
            tokens.add(SubtitleToken(sentence.substring(i, end), i, end, isWord = true))
            i = end
        }
        return tokens
    }

    fun resolveLookupSpan(
        context: Context,
        sentence: String,
        tappedIndex: Int,
        snapToToken: Boolean,
    ): Pair<Int, Int> {
        if (sentence.isEmpty()) return 0 to 0
        val safeIdx = tappedIndex.coerceIn(0, sentence.length - 1)
        if (!snapToToken) return safeIdx to (safeIdx + 1).coerceAtMost(sentence.length)

        val tokens = tokenize(context, sentence)
        val token = tokens.firstOrNull { safeIdx in it.start until it.end }
            ?: return safeIdx to (safeIdx + 1).coerceAtMost(sentence.length)
        if (!token.isWord) {
            val nearest = tokens.firstOrNull { it.isWord && it.start >= safeIdx }
                ?: tokens.lastOrNull { it.isWord && it.end <= safeIdx }
            if (nearest != null) return nearest.start to nearest.end
        }
        if (safeIdx == token.start) return token.start to token.end
        // A token that is a dictionary word is looked up whole wherever it is tapped (険 in 冒険 -> 冒険).
        // Only a token the dictionary does not know (a heuristic guess) is scanned from the tapped
        // character, so its later characters can still be looked up on their own.
        val store = YomitanDictionaryStore.getInstance(context)
        val hasDict = store.hasEnabledDictionaries()
        if (!hasDict || dictionarySpans(store, sentence, token.start).any { it.length == token.end - token.start }) {
            return token.start to token.end
        }
        val dictLen = findLongestDictionarySpan(store, sentence, safeIdx)
        val end = if (dictLen >= 2) safeIdx + dictLen else heuristicTokenEnd(sentence, safeIdx)
        return safeIdx to end.coerceIn(safeIdx + 1, sentence.length)
    }

    fun lookupTokenOrOffset(
        context: Context,
        sentence: String,
        startOffset: Int,
        endOffset: Int? = null,
    ): List<LookupMatch> {
        if (sentence.isBlank()) return emptyList()
        val safeStart = startOffset.coerceIn(0, (sentence.length - 1).coerceAtLeast(0))
        val slice = sentence.substring(safeStart).trimStart()
        if (slice.isEmpty()) return emptyList()

        val preferredSurface = if (endOffset != null && endOffset > safeStart) {
            sentence.substring(safeStart, endOffset.coerceAtMost(sentence.length)).trim()
        } else null

        val store = YomitanDictionaryStore.getInstance(context)
        if (store.hasEnabledDictionaries()) {
            val offline = lookupOffline(store, slice, preferredSurface)
            if (offline.isNotEmpty()) return offline
        }
        return lookupJishoFallback(store, preferredSurface?.takeIf { it.isNotBlank() } ?: slice)
    }

    fun lookupAtOffset(context: Context, sentence: String, offset: Int): List<LookupMatch> =
        lookupTokenOrOffset(context, sentence, offset, null)

    /**
     * Picks which dictionary span at [start] becomes the token. The longest one can end inside the next
     * word (なんだか + ら where the line says なんだ + から): when it ends before more kana, a shorter
     * span is taken if it and the word after it cover more of the line.
     */
    private fun chooseSpan(
        store: YomitanDictionaryStore,
        sentence: String,
        start: Int,
        spans: List<DictSpan>,
        minLength: Int,
    ): DictSpan {
        val usable = spans.filter { it.length >= minLength }
        val longest = usable.firstOrNull() ?: return spans.firstOrNull() ?: DictSpan(0, false)
        val endsBeforeKana = start + longest.length < sentence.length && isHiragana(sentence[start + longest.length])
        if (usable.size < 2 || !endsBeforeKana) return longest
        fun coverage(span: DictSpan): Int {
            val next = start + span.length
            val nextLen = if (next < sentence.length) findLongestDictionarySpan(store, sentence, next) else 0
            return span.length + (if (nextLen >= 2) nextLen else 0)
        }
        var best = longest
        var bestCoverage = coverage(longest)
        for (span in usable.drop(1).take(3)) {
            val c = coverage(span)
            if (c > bestCoverage) {
                best = span
                bestCoverage = c
            }
        }
        return best
    }

    private fun findLongestDictionarySpan(store: YomitanDictionaryStore, sentence: String, start: Int): Int =
        dictionarySpan(store, sentence, start).length

    /** A dictionary match: its [length] (0 for none), and whether it matched a written form rather than only a reading. */
    private data class DictSpan(val length: Int, val byTerm: Boolean)

    private fun dictionarySpan(store: YomitanDictionaryStore, sentence: String, start: Int): DictSpan =
        dictionarySpans(store, sentence, start).firstOrNull() ?: DictSpan(0, false)

    /** Every span from [start] the dictionary accepts, longest first. */
    private fun dictionarySpans(store: YomitanDictionaryStore, sentence: String, start: Int): List<DictSpan> {
        val maxLen = minOf(10, sentence.length - start)
        if (maxLen < 2) return emptyList()
        val candidates = LinkedHashMap<Int, Set<String>>()
        val allForms = LinkedHashSet<String>()
        for (len in maxLen downTo 2) {
            val sub = sentence.substring(start, start + len)
            if (sub.any { isSeparator(it) }) continue
            val hasMixedHiraKata = sub.any { isHiragana(it) } && sub.any { isKatakana(it) }
            if (hasMixedHiraKata) continue
            val forms = expandCandidates(sub)
            candidates[len] = forms
            allForms.addAll(forms)
        }
        if (allForms.isEmpty()) return emptyList()
        val hits = store.lookupExact(allForms, limit = 200)
        if (hits.isEmpty()) return emptyList()
        val termSet = HashSet<String>(hits.size)
        val readingSet = HashSet<String>(hits.size)
        for (h in hits) {
            termSet.add(h.term)
            if (h.reading.isNotBlank()) readingSet.add(h.reading)
        }
        val spans = mutableListOf<DictSpan>()
        for ((len, forms) in candidates) {
            if (forms.any { it in termSet }) {
                spans.add(DictSpan(len, true))
                continue
            }
            // Matching a word only by its reading is what glued kana across word boundaries into
            // tokens that are not words (a particle plus the next word read as some kanji word).
            // Accept it only for kana that neither holds kanji nor starts with a particle.
            val sub = sentence.substring(start, start + len)
            val readingOk = sub.none { isKanji(it) } && sub.first() !in caseParticles
            if (readingOk && forms.any { it in readingSet }) spans.add(DictSpan(len, false))
        }
        return spans
    }

    private fun heuristicTokenEnd(sentence: String, start: Int): Int {
        val n = sentence.length
        val first = sentence[start]
        var i = start + 1

        return when {
            isKatakana(first) -> {
                while (i < n && (isKatakana(sentence[i]) || sentence[i] == 'ー')) i++
                i
            }
            isKanji(first) -> {
                while (i < n && isKanji(sentence[i])) i++
                var okuri = 0
                while (i < n && isHiragana(sentence[i]) && okuri < 4) {
                    if (okuri == 0 && sentence[i] in standaloneParticles) break
                    i++
                    okuri++
                }
                i
            }
            isHiragana(first) -> {
                if (first in standaloneParticles) return start + 1
                while (i < n && isHiragana(sentence[i]) && sentence[i] !in standaloneParticles && (i - start) < 5) {
                    i++
                }
                i
            }
            // A Latin word or number. Japanese characters count as letters too, so they are
            // excluded: an OCR ghost like 0 before かがに食い… swallowed the whole sentence.
            first.isLetterOrDigit() -> {
                while (i < n && sentence[i] < '\u3000' &&
                    (sentence[i].isLetterOrDigit() || sentence[i] == '\'' || sentence[i] == '-')
                ) i++
                i
            }
            else -> i
        }
    }

    private fun isSeparator(ch: Char): Boolean = ch in punctuationChars && ch != 'ー'
    internal fun isHiragana(ch: Char): Boolean = ch in '\u3040'..'\u309F'
    internal fun isKatakana(ch: Char): Boolean =
        ch in '\u30A1'..'\u30FA' || ch == 'ー' || ch in '\u30FD'..'\u30FF'
    internal fun isKanji(ch: Char): Boolean =
        ch in '\u4E00'..'\u9FFF' || ch in '\u3400'..'\u4DBF' || ch == '々'

    fun hasKanji(word: String): Boolean = word.any { isKanji(it) }

    fun isKatakanaOnly(word: String): Boolean {
        val clean = word.trim()
        if (clean.isEmpty()) return false
        var hasLetter = false
        for (ch in clean) {
            if (!isKatakana(ch)) return false
            if (ch != 'ー') hasLetter = true
        }
        return hasLetter
    }

    fun isHiraganaOnly(word: String): Boolean {
        val clean = word.trim()
        if (clean.isEmpty()) return false
        var hasLetter = false
        for (ch in clean) {
            if (!isHiragana(ch) && ch != 'ー') return false
            if (ch != 'ー') hasLetter = true
        }
        return hasLetter
    }

    private fun lookupOffline(
        store: YomitanDictionaryStore,
        slice: String,
        preferredSurface: String?,
    ): List<LookupMatch> {
        val maxLen = minOf(slice.length, 12)
        val surfaceToCandidates = LinkedHashMap<String, Set<String>>()
        val allCandidates = LinkedHashSet<String>()

        if (!preferredSurface.isNullOrBlank()) {
            val forms = expandCandidates(preferredSurface)
            surfaceToCandidates[preferredSurface] = forms
            allCandidates.addAll(forms)
        }

        for (len in maxLen downTo 1) {
            val sub = slice.substring(0, len)
            if (sub.any { isSeparator(it) }) continue
            if (sub in surfaceToCandidates) continue
            val forms = expandCandidates(sub)
            surfaceToCandidates[sub] = forms
            allCandidates.addAll(forms)
        }

        val rawEntries = store.lookupExact(allCandidates, limit = 60)
        if (rawEntries.isEmpty()) return emptyList()

        val byForm = HashMap<String, MutableList<DictionaryTermEntry>>()
        for (entry in rawEntries) {
            byForm.getOrPut(entry.term) { mutableListOf() }.add(entry)
            if (entry.reading.isNotBlank() && entry.reading != entry.term) {
                byForm.getOrPut(entry.reading) { mutableListOf() }.add(entry)
            }
        }

        val hasFreq = store.hasEnabledFrequencyDictionaries()
        val matches = mutableListOf<LookupMatch>()
        val seen = HashSet<String>()
        for ((surface, forms) in surfaceToCandidates) {
            for (form in forms) {
                val hits = byForm[form] ?: continue
                for (hit in hits) {
                    val key = "${hit.dictionaryTitle}|${hit.term}|${hit.reading}"
                    if (seen.add(key)) {
                        val freq = if (hasFreq) store.getBestFrequency(hit.term, hit.reading) else null
                        matches.add(
                            LookupMatch(
                                term = hit.term,
                                reading = hit.reading,
                                matchedSurface = surface,
                                tags = hit.tags,
                                glossaries = hit.glossaries,
                                dictionaryTitle = hit.dictionaryTitle,
                                frequency = freq,
                                glossaryHtml = hit.glossaryHtml,
                                stylesCss = hit.stylesCss,
                            )
                        )
                    }
                }
            }
            if (matches.size >= 25) break
        }
        return matches
    }

    private fun expandCandidates(surface: String): Set<String> {
        val out = LinkedHashSet<String>()
        out.add(surface)
        val hira = katakanaToHiragana(surface)
        out.add(hira)

        for ((suffix, replacements) in deinflectRules) {
            if (hira.length > suffix.length && hira.endsWith(suffix)) {
                val stem = hira.dropLast(suffix.length)
                for (rep in replacements) {
                    out.add(stem + rep)
                }
                val last = stem.lastOrNull()
                if (last != null) {
                    iStemToU[last]?.let { out.add(stem.dropLast(1) + it) }
                    aStemToU[last]?.let { out.add(stem.dropLast(1) + it) }
                }
            }
        }
        return out
    }

    internal fun katakanaToHiragana(text: String): String = buildString(text.length) {
        for (ch in text) {
            if (ch in '\u30A1'..'\u30F6') append((ch.code - 0x60).toChar()) else append(ch)
        }
    }

    private fun lookupJishoFallback(store: YomitanDictionaryStore, slice: String): List<LookupMatch> {
        val query = slice.takeWhile { !isSeparator(it) }.take(10)
        if (query.isBlank()) return emptyList()
        val hasFreq = store.hasEnabledFrequencyDictionaries()
        return try {
            val url = "https://jisho.org/api/v1/search/words".toHttpUrl().newBuilder()
                .addQueryParameter("keyword", query)
                .build()
            val client = Injekt.get<NetworkHelper>().client
            val req = Request.Builder().url(url).build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val body = resp.body.string()
                if (body.isBlank()) return emptyList()
                val data = Mapper.json.parseToJsonElement(body).jsonObject["data"]?.jsonArray ?: return emptyList()
                data.take(10).mapNotNull { item ->
                    val obj = item.jsonObject
                    val jp = obj["japanese"]?.jsonArray?.firstOrNull()?.jsonObject ?: return@mapNotNull null
                    val word = jp["word"]?.jsonPrimitive?.contentOrNull
                    val reading = jp["reading"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val term = word?.takeIf { it.isNotBlank() } ?: reading
                    if (term.isBlank()) return@mapNotNull null
                    val senses = obj["senses"]?.jsonArray.orEmpty()
                    val glosses = senses.mapNotNull { s ->
                        val defs = s.jsonObject["english_definitions"]?.jsonArray
                            ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                            ?.joinToString("; ")
                        defs?.takeIf { it.isNotBlank() }
                    }
                    if (glosses.isEmpty()) return@mapNotNull null
                    val pos = senses.firstOrNull()?.jsonObject?.get("parts_of_speech")?.jsonArray
                        ?.firstOrNull()?.jsonPrimitive?.contentOrNull.orEmpty()
                    val freq = if (hasFreq) store.getBestFrequency(term, reading) else null
                    LookupMatch(
                        term = term,
                        reading = reading,
                        matchedSurface = query,
                        tags = pos,
                        glossaries = glosses,
                        dictionaryTitle = "Jisho (Online)",
                        fromOnlineFallback = true,
                        frequency = freq,
                    )
                }
            }
        } catch (e: Exception) {
            Logger.log("JapaneseLookupEngine: Jisho fallback failed: ${e.message}")
            emptyList()
        }
    }
}
