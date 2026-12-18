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
 * Japanese deinflector + longest-match lookup engine against offline Yomitan dictionaries,
 * with automatic Jisho.org API fallback when no offline dictionaries are installed yet.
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

    fun lookupAtOffset(context: Context, sentence: String, offset: Int): List<LookupMatch> {
        if (sentence.isBlank()) return emptyList()
        val safeOffset = offset.coerceIn(0, (sentence.length - 1).coerceAtLeast(0))
        val slice = sentence.substring(safeOffset).trimStart()
        if (slice.isEmpty()) return emptyList()

        val store = YomitanDictionaryStore.getInstance(context)
        if (store.hasEnabledDictionaries()) {
            val offline = lookupOffline(store, slice)
            if (offline.isNotEmpty()) return offline
        }
        return lookupJishoFallback(slice)
    }

    private fun lookupOffline(store: YomitanDictionaryStore, slice: String): List<LookupMatch> {
        val maxLen = minOf(slice.length, 12)
        val surfaceToCandidates = LinkedHashMap<String, Set<String>>()
        val allCandidates = LinkedHashSet<String>()

        for (len in maxLen downTo 1) {
            val sub = slice.substring(0, len)
            if (sub.any { it == '\n' || it == '。' || it == '、' || it == '！' || it == '？' }) continue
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
        val query = slice.takeWhile { it !in " \n\r\t。、！？「」『』（）()" }.take(10)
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
