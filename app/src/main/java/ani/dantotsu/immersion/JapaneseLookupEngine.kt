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
)

/**
 * Japanese word tokenizer, deinflector, and longest-match lookup engine against offline Yomitan
 * dictionaries, with automatic Jisho.org API fallback when no offline dictionaries are installed.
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
    )

    private val iStemToU = mapOf(
        'い' to 'う', 'き' to 'く', 'ぎ' to 'ぐ', 'し' to 'す',
        'ち' to 'つ', 'に' to 'ぬ', 'び' to 'ぶ', 'み' to 'む', 'り' to 'る',
    )

    private val aStemToU = mapOf(
        'わ' to 'う', 'か' to 'く', 'が' to 'ぐ', 'さ' to 'す',
        'た' to 'つ', 'な' to 'ぬ', 'ば' to 'ぶ', 'ま' to 'む', 'ら' to 'る',
    )

    private val standaloneParticles = setOf('は', 'が', 'を', 'に', 'で', 'へ', 'と', 'の', 'も', 'や', 'か', 'ね', 'よ', 'わ')
    private val punctuationChars = setOf(
        ' ', '\t', '\n', '\r', '　', '。', '、', '！', '？', '!', '?', '.', ',', ':', ';',
        '「', '」', '『', '』', '（', '）', '(', ')', '【', '】', '[', ']', '…', '・', '—', '―', 'ー'
    )

    /**
     * Segments a Japanese sentence into natural word tokens using longest-match against enabled
     * offline dictionaries (when installed), falling back to script-boundary + okurigana rules.
     */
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

            // Keep standalone hiragana particles separate when followed by katakana/kanji so
            // e.g. 'のドア' never falsely merges 'のド' into 'のど' ("throat").
            if (ch in standaloneParticles && i + 1 < n && (isKatakana(sentence[i + 1]) || isKanji(sentence[i + 1]))) {
                tokens.add(SubtitleToken(ch.toString(), i, i + 1, isWord = true))
                i++
                continue
            }

            // 1. Greedy dictionary longest-match when offline Yomitan dictionaries exist.
            if (hasDict) {
                val matchedLen = findLongestDictionarySpan(store, sentence, i)
                if (matchedLen >= 2) {
                    tokens.add(SubtitleToken(sentence.substring(i, i + matchedLen), i, i + matchedLen, isWord = true))
                    i += matchedLen
                    continue
                }
            }

            // 2. Heuristic Japanese script-class tokenizer (katakana runs, kanji+okurigana, latin runs).
            val end = heuristicTokenEnd(sentence, i)
            tokens.add(SubtitleToken(sentence.substring(i, end), i, end, isWord = true))
            i = end
        }
        return tokens
    }

    /**
     * Resolves a tapped character index to either the containing token's start offset (when
     * [snapToToken] is true — e.g. tapping 'キ' inside 'スキル' snaps to 'スキル') or the exact index.
     */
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
        return token.start to token.end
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
        return lookupJishoFallback(preferredSurface?.takeIf { it.isNotBlank() } ?: slice)
    }

    fun lookupAtOffset(context: Context, sentence: String, offset: Int): List<LookupMatch> =
        lookupTokenOrOffset(context, sentence, offset, null)

    private fun findLongestDictionarySpan(store: YomitanDictionaryStore, sentence: String, start: Int): Int {
        val maxLen = minOf(10, sentence.length - start)
        if (maxLen < 2) return 0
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
        if (allForms.isEmpty()) return 0
        val hits = store.lookupExact(allForms, limit = 20)
        if (hits.isEmpty()) return 0
        val hitSet = HashSet<String>(hits.size * 2)
        for (h in hits) {
            hitSet.add(h.term)
            if (h.reading.isNotBlank()) hitSet.add(h.reading)
        }
        for ((len, forms) in candidates) {
            if (forms.any { it in hitSet }) return len
        }
        return 0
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
                // Attach short okurigana if not starting with a standalone particle.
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
            first.isLetterOrDigit() -> {
                while (i < n && (sentence[i].isLetterOrDigit() || sentence[i] == '\'' || sentence[i] == '-')) i++
                i
            }
            else -> i
        }
    }

    private fun isSeparator(ch: Char): Boolean = ch in punctuationChars && ch != 'ー'
    private fun isHiragana(ch: Char): Boolean = ch in '\u3040'..'\u309F'
    private fun isKatakana(ch: Char): Boolean = ch in '\u30A0'..'\u30FF'
    private fun isKanji(ch: Char): Boolean =
        ch in '\u4E00'..'\u9FFF' || ch in '\u3400'..'\u4DBF' || ch == '々'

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

        val matches = mutableListOf<LookupMatch>()
        val seen = HashSet<String>()
        for ((surface, forms) in surfaceToCandidates) {
            for (form in forms) {
                val hits = byForm[form] ?: continue
                for (hit in hits) {
                    val key = "${hit.dictionaryTitle}|${hit.term}|${hit.reading}"
                    if (seen.add(key)) {
                        matches.add(
                            LookupMatch(
                                term = hit.term,
                                reading = hit.reading,
                                matchedSurface = surface,
                                tags = hit.tags,
                                glossaries = hit.glossaries,
                                dictionaryTitle = hit.dictionaryTitle,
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

    private fun katakanaToHiragana(text: String): String = buildString(text.length) {
        for (ch in text) {
            if (ch in '\u30A1'..'\u30F6') append((ch.code - 0x60).toChar()) else append(ch)
        }
    }

    private fun lookupJishoFallback(slice: String): List<LookupMatch> {
        val query = slice.takeWhile { !isSeparator(it) }.take(10)
        if (query.isBlank()) return emptyList()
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
                    LookupMatch(
                        term = term,
                        reading = reading,
                        matchedSurface = query,
                        tags = pos,
                        glossaries = glosses,
                        dictionaryTitle = "Jisho (Online)",
                        fromOnlineFallback = true,
                    )
                }
            }
        } catch (e: Exception) {
            Logger.log("JapaneseLookupEngine: Jisho fallback failed: ${e.message}")
            emptyList()
        }
    }
}
