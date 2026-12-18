package eu.kanade.tachiyomi.extension.util

import eu.kanade.tachiyomi.extension.api.NetworkAnimeExtensionStore
import eu.kanade.tachiyomi.extension.api.NetworkExtensionStore
import eu.kanade.tachiyomi.extension.api.NetworkExtensionStoreMetaOnly

/**
 * Unknown-field-tolerant Protobuf wire-format decoder for Keiyoushi / Mihon / Aniyomi `index.pb`
 * repositories. Guarantees decoding succeeds even when upstream repos introduce new fields
 * (such as store iconUrl #5 or resources jarUrl #501).
 */
object KeiyoushiProtoDecoder {

    private class Reader(private val data: ByteArray, private var pos: Int = 0, private val end: Int = data.size) {
        fun hasRemaining(): Boolean = pos < end

        fun readVarint(): Long {
            var result = 0L
            var shift = 0
            while (pos < end && shift < 64) {
                val b = data[pos++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            return result
        }

        fun readBytesSlice(): Pair<Int, Int> {
            val len = readVarint().toInt().coerceAtLeast(0)
            val start = pos
            val sliceEnd = (pos + len).coerceAtMost(end)
            pos = sliceEnd
            return start to sliceEnd
        }

        fun readString(): String {
            val (s, e) = readBytesSlice()
            return if (e > s) String(data, s, e - s, Charsets.UTF_8) else ""
        }

        fun skip(wireType: Int) {
            when (wireType) {
                0 -> readVarint()
                1 -> pos = (pos + 8).coerceAtMost(end)
                2 -> readBytesSlice()
                5 -> pos = (pos + 4).coerceAtMost(end)
                else -> pos = end
            }
        }
    }

    fun decodeMangaStore(bytes: ByteArray): NetworkExtensionStore? = runCatching {
        val r = Reader(bytes)
        var name = ""
        var badgeLabel = ""
        var signingKey = ""
        var contact = NetworkExtensionStore.Contact()
        var iconUrl: String? = null
        var extList: NetworkExtensionStore.ExtensionList? = null
        var extListUrl: String? = null

        while (r.hasRemaining()) {
            val tag = r.readVarint().toInt()
            val field = tag ushr 3
            val wt = tag and 7
            when {
                field == 1 && wt == 2 -> name = r.readString()
                field == 2 && wt == 2 -> badgeLabel = r.readString()
                field == 3 && wt == 2 -> signingKey = r.readString()
                field == 4 && wt == 2 -> {
                    val (s, e) = r.readBytesSlice()
                    contact = decodeMangaContact(bytes, s, e)
                }
                field == 5 && wt == 2 -> iconUrl = r.readString()
                field == 101 && wt == 2 -> {
                    val (s, e) = r.readBytesSlice()
                    extList = decodeMangaExtensionList(bytes, s, e)
                }
                field == 102 && wt == 2 -> extListUrl = r.readString()
                else -> r.skip(wt)
            }
        }
        if (name.isBlank() && extList == null && extListUrl == null) null
        else NetworkExtensionStore(name, badgeLabel, signingKey, contact, iconUrl, extList, extListUrl)
    }.getOrNull()

    fun decodeMangaExtensionList(bytes: ByteArray, start: Int = 0, end: Int = bytes.size): NetworkExtensionStore.ExtensionList {
        val r = Reader(bytes, start, end)
        val extensions = mutableListOf<NetworkExtensionStore.Extension>()
        while (r.hasRemaining()) {
            val tag = r.readVarint().toInt()
            val field = tag ushr 3
            val wt = tag and 7
            if (field == 1 && wt == 2) {
                val (s, e) = r.readBytesSlice()
                extensions.add(decodeMangaExtension(bytes, s, e))
            } else {
                r.skip(wt)
            }
        }
        return NetworkExtensionStore.ExtensionList(extensions)
    }

    private fun decodeMangaContact(bytes: ByteArray, start: Int, end: Int): NetworkExtensionStore.Contact {
        val r = Reader(bytes, start, end)
        var website = ""
        var discord: String? = null
        while (r.hasRemaining()) {
            val tag = r.readVarint().toInt()
            val field = tag ushr 3
            val wt = tag and 7
            when {
                field == 1 && wt == 2 -> website = r.readString()
                field == 2 && wt == 2 -> discord = r.readString()
                else -> r.skip(wt)
            }
        }
        return NetworkExtensionStore.Contact(website, discord)
    }

    private fun decodeMangaExtension(bytes: ByteArray, start: Int, end: Int): NetworkExtensionStore.Extension {
        val r = Reader(bytes, start, end)
        var name = ""
        var pkg = ""
        var resources = NetworkExtensionStore.Resources()
        var lib = "1.4"
        var versionCode = 0L
        var versionName = ""
        var warning = NetworkExtensionStore.ContentWarning.UNSPECIFIED
        val sources = mutableListOf<NetworkExtensionStore.Source>()

        while (r.hasRemaining()) {
            val tag = r.readVarint().toInt()
            val field = tag ushr 3
            val wt = tag and 7
            when {
                field == 1 && wt == 2 -> name = r.readString()
                field == 2 && wt == 2 -> pkg = r.readString()
                field == 3 && wt == 2 -> {
                    val (s, e) = r.readBytesSlice()
                    resources = decodeMangaResources(bytes, s, e)
                }
                field == 4 && wt == 2 -> lib = r.readString()
                field == 5 && wt == 0 -> versionCode = r.readVarint()
                field == 6 && wt == 2 -> versionName = r.readString()
                field == 7 && wt == 0 -> {
                    warning = when (r.readVarint().toInt()) {
                        1 -> NetworkExtensionStore.ContentWarning.SAFE
                        2 -> NetworkExtensionStore.ContentWarning.MIXED
                        3 -> NetworkExtensionStore.ContentWarning.NSFW
                        else -> NetworkExtensionStore.ContentWarning.UNSPECIFIED
                    }
                }
                field == 8 && wt == 2 -> {
                    val (s, e) = r.readBytesSlice()
                    sources.add(decodeMangaSource(bytes, s, e))
                }
                else -> r.skip(wt)
            }
        }
        return NetworkExtensionStore.Extension(name, pkg, resources, lib, versionCode, versionName, warning, sources)
    }

    private fun decodeMangaResources(bytes: ByteArray, start: Int, end: Int): NetworkExtensionStore.Resources {
        val r = Reader(bytes, start, end)
        var apkUrl = ""
        var iconUrl = ""
        var jarUrl: String? = null
        while (r.hasRemaining()) {
            val tag = r.readVarint().toInt()
            val field = tag ushr 3
            val wt = tag and 7
            when {
                field == 1 && wt == 2 -> apkUrl = r.readString()
                field == 2 && wt == 2 -> iconUrl = r.readString()
                field == 501 && wt == 2 -> jarUrl = r.readString()
                else -> r.skip(wt)
            }
        }
        return NetworkExtensionStore.Resources(apkUrl, iconUrl, jarUrl)
    }

    private fun decodeMangaSource(bytes: ByteArray, start: Int, end: Int): NetworkExtensionStore.Source {
        val r = Reader(bytes, start, end)
        var id = 0L
        var name = ""
        var lang = ""
        var homeUrl = ""
        val mirrors = mutableListOf<String>()
        var message: String? = null
        while (r.hasRemaining()) {
            val tag = r.readVarint().toInt()
            val field = tag ushr 3
            val wt = tag and 7
            when {
                field == 1 && wt == 0 -> id = r.readVarint()
                field == 2 && wt == 2 -> name = r.readString()
                field == 3 && wt == 2 -> lang = r.readString()
                field == 4 && wt == 2 -> homeUrl = r.readString()
                field == 5 && wt == 2 -> mirrors.add(r.readString())
                field == 7 && wt == 2 -> message = r.readString()
                else -> r.skip(wt)
            }
        }
        return NetworkExtensionStore.Source(id, name, lang, homeUrl, mirrors, message)
    }

    fun decodeAnimeStore(bytes: ByteArray): NetworkAnimeExtensionStore? = runCatching {
        val r = Reader(bytes)
        var name = ""
        var badgeLabel = ""
        var signingKey = ""
        var contact = NetworkAnimeExtensionStore.Contact()
        var iconUrl: String? = null
        var extList: NetworkAnimeExtensionStore.ExtensionList? = null
        var extListUrl: String? = null

        while (r.hasRemaining()) {
            val tag = r.readVarint().toInt()
            val field = tag ushr 3
            val wt = tag and 7
            when {
                field == 1 && wt == 2 -> name = r.readString()
                field == 2 && wt == 2 -> badgeLabel = r.readString()
                field == 3 && wt == 2 -> signingKey = r.readString()
                field == 4 && wt == 2 -> {
                    val (s, e) = r.readBytesSlice()
                    val mc = decodeMangaContact(bytes, s, e)
                    contact = NetworkAnimeExtensionStore.Contact(mc.website, mc.discord)
                }
                field == 5 && wt == 2 -> iconUrl = r.readString()
                field == 101 && wt == 2 -> {
                    val (s, e) = r.readBytesSlice()
                    extList = decodeAnimeExtensionList(bytes, s, e)
                }
                field == 102 && wt == 2 -> extListUrl = r.readString()
                else -> r.skip(wt)
            }
        }
        if (name.isBlank() && extList == null && extListUrl == null) null
        else NetworkAnimeExtensionStore(name, badgeLabel, signingKey, contact, iconUrl, extList, extListUrl)
    }.getOrNull()

    fun decodeAnimeExtensionList(bytes: ByteArray, start: Int = 0, end: Int = bytes.size): NetworkAnimeExtensionStore.ExtensionList {
        val r = Reader(bytes, start, end)
        val extensions = mutableListOf<NetworkAnimeExtensionStore.Extension>()
        while (r.hasRemaining()) {
            val tag = r.readVarint().toInt()
            val field = tag ushr 3
            val wt = tag and 7
            if (field == 1 && wt == 2) {
                val (s, e) = r.readBytesSlice()
                extensions.add(decodeAnimeExtension(bytes, s, e))
            } else {
                r.skip(wt)
            }
        }
        return NetworkAnimeExtensionStore.ExtensionList(extensions)
    }

    private fun decodeAnimeExtension(bytes: ByteArray, start: Int, end: Int): NetworkAnimeExtensionStore.Extension {
        val r = Reader(bytes, start, end)
        var name = ""
        var pkg = ""
        var resources = NetworkAnimeExtensionStore.Resources()
        var lib = ""
        var versionCode = 0L
        var versionName = ""
        var warning = NetworkAnimeExtensionStore.ContentWarning.UNSPECIFIED
        var isTorrent = false
        val sources = mutableListOf<NetworkAnimeExtensionStore.Source>()

        while (r.hasRemaining()) {
            val tag = r.readVarint().toInt()
            val field = tag ushr 3
            val wt = tag and 7
            when {
                field == 1 && wt == 2 -> name = r.readString()
                field == 2 && wt == 2 -> pkg = r.readString()
                field == 3 && wt == 2 -> {
                    val (s, e) = r.readBytesSlice()
                    val mr = decodeMangaResources(bytes, s, e)
                    resources = NetworkAnimeExtensionStore.Resources(mr.apkUrl, mr.iconUrl, mr.jarUrl)
                }
                field == 4 && wt == 2 -> lib = r.readString()
                field == 5 && wt == 0 -> versionCode = r.readVarint()
                field == 6 && wt == 2 -> versionName = r.readString()
                field == 7 && wt == 0 -> {
                    warning = when (r.readVarint().toInt()) {
                        1 -> NetworkAnimeExtensionStore.ContentWarning.SAFE
                        2 -> NetworkAnimeExtensionStore.ContentWarning.MIXED
                        3 -> NetworkAnimeExtensionStore.ContentWarning.NSFW
                        else -> NetworkAnimeExtensionStore.ContentWarning.UNSPECIFIED
                    }
                }
                field == 8 && wt == 0 -> isTorrent = r.readVarint() != 0L
                field == 9 && wt == 2 -> {
                    val (s, e) = r.readBytesSlice()
                    sources.add(decodeAnimeSource(bytes, s, e))
                }
                else -> r.skip(wt)
            }
        }
        return NetworkAnimeExtensionStore.Extension(name, pkg, resources, lib, versionCode, versionName, warning, isTorrent, sources)
    }

    private fun decodeAnimeSource(bytes: ByteArray, start: Int, end: Int): NetworkAnimeExtensionStore.Source {
        val r = Reader(bytes, start, end)
        var id = 0L
        var name = ""
        var lang = ""
        var homeUrl = ""
        val mirrors = mutableListOf<String>()
        var message: String? = null
        while (r.hasRemaining()) {
            val tag = r.readVarint().toInt()
            val field = tag ushr 3
            val wt = tag and 7
            when {
                field == 1 && wt == 0 -> id = r.readVarint()
                field == 2 && wt == 2 -> name = r.readString()
                field == 3 && wt == 2 -> lang = r.readString()
                field == 4 && wt == 2 -> homeUrl = r.readString()
                field == 5 && wt == 2 -> mirrors.add(r.readString())
                field == 6 && wt == 2 -> message = r.readString()
                else -> r.skip(wt)
            }
        }
        return NetworkAnimeExtensionStore.Source(id, name, lang, homeUrl, mirrors, message)
    }

    fun decodeMetaOnly(bytes: ByteArray): NetworkExtensionStoreMetaOnly? {
        val store = decodeMangaStore(bytes) ?: return null
        return NetworkExtensionStoreMetaOnly(
            name = store.name,
            badgeLabel = store.badgeLabel,
            signingKey = store.signingKey,
            contact = NetworkExtensionStoreMetaOnly.Contact(store.contact.website, store.contact.discord),
            iconUrl = store.iconUrl,
        )
    }
}
