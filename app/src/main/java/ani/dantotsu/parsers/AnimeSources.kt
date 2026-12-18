package ani.dantotsu.parsers

import ani.dantotsu.Lazier
import ani.dantotsu.lazyList
import ani.dantotsu.settings.saving.PrefManager
import ani.dantotsu.settings.saving.PrefName
import eu.kanade.tachiyomi.extension.anime.model.AnimeExtension
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first

object AnimeSources : WatchSources() {
    override var list: List<Lazier<BaseParser>> = emptyList()
    var pinnedAnimeSources: List<String> = emptyList()
    var isInitialized = false

    suspend fun init(
        fromExtensions: StateFlow<List<AnimeExtension.Installed>>,
        extensionManager: eu.kanade.tachiyomi.extension.anime.AnimeExtensionManager? = null
    ) {
        extensionManager?.awaitInitialized()
        pinnedAnimeSources =
            PrefManager.getNullableVal<List<String>>(PrefName.AnimeSourcesOrder, null)
                ?: emptyList()

        val initialExtensions = fromExtensions.value
        list = sortPinnedAnimeSources(
            createParsersFromExtensions(initialExtensions),
            pinnedAnimeSources
        ) + builtInSources()
        isInitialized = true

        fromExtensions.collect { extensions ->
            list = sortPinnedAnimeSources(
                createParsersFromExtensions(extensions),
                pinnedAnimeSources
            ) + builtInSources()
        }
    }

    private fun builtInSources(): List<Lazier<BaseParser>> = listOf(
        Lazier({ NyaaRawsAnimeParser() }, "Nyaa Raws [RAW]"),
        Lazier({ TorrentAnimeParser() }, "Torrent"),
        Lazier({ LocalAnimeParser() }, "Local"),
        Lazier({ OfflineAnimeParser() }, "Downloaded")
    )

    fun performReorderAnimeSources() {
        list = list.filter {
            it.name != "Nyaa Raws [RAW]" && it.name != "Torrent" && it.name != "Local" && it.name != "Downloaded"
        }
        list = sortPinnedAnimeSources(list, pinnedAnimeSources) + builtInSources()
    }

    private fun createParsersFromExtensions(extensions: List<AnimeExtension.Installed>): List<Lazier<BaseParser>> {
        return extensions.map { extension ->
            val isRaw = extension.sources.isNotEmpty() && extension.sources.all { it.lang.equals("ja", ignoreCase = true) } ||
                isJapaneseRawExtensionName(extension.name)
            val displayName = if (isRaw && !extension.name.contains("[RAW]", ignoreCase = true)) {
                "${extension.name} [RAW]"
            } else {
                extension.name
            }
            Lazier({ DynamicAnimeParser(extension) }, displayName)
        }
    }

    private fun sortPinnedAnimeSources(
        sources: List<Lazier<BaseParser>>,
        pinnedAnimeSources: List<String>
    ): List<Lazier<BaseParser>> {
        val pinnedSourcesMap = sources.filter { pinnedAnimeSources.contains(it.name) }
            .associateBy { it.name }
        val orderedPinnedSources = pinnedAnimeSources.mapNotNull { name ->
            pinnedSourcesMap[name]
        }
        val unpinnedSources = sources.filterNot { pinnedAnimeSources.contains(it.name) }
        return orderedPinnedSources + unpinnedSources
    }
}


object HAnimeSources : WatchSources() {
    private val aList: List<Lazier<BaseParser>> = lazyList(
    )

    override val list = listOf(aList, AnimeSources.list).flatten()
}
