package eu.kanade.tachiyomi.source.model

import kotlinx.coroutines.runBlocking

@Suppress("UNUSED")
class SMangaUpdate(val manga: SManga, val chapters: List<SChapter>) {
    /**
     * Lazy suspend-callback constructor used by Mihon / Keiyoushi 1.6+ extensions.
     */
    constructor(
        mangaLoader: suspend () -> SManga,
        chaptersLoader: suspend () -> List<SChapter>,
        onComplete: (suspend () -> Unit)? = null,
    ) : this(
        manga = runBlocking { mangaLoader() },
        chapters = runBlocking { chaptersLoader() }.also {
            if (onComplete != null) runBlocking { onComplete() }
        },
    )
}
