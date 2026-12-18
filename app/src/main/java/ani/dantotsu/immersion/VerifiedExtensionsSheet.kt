package ani.dantotsu.immersion

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ani.dantotsu.R
import ani.dantotsu.settings.AddRepositoryBottomSheet
import ani.dantotsu.settings.saving.PrefManager
import ani.dantotsu.settings.saving.PrefName
import ani.dantotsu.snackString
import ani.dantotsu.ui.components.ComposeBottomSheetFragment
import ani.dantotsu.ui.theme.PoppinsFamily
import ani.dantotsu.media.MediaType
import eu.kanade.tachiyomi.extension.InstallStep
import eu.kanade.tachiyomi.extension.anime.AnimeExtensionManager
import eu.kanade.tachiyomi.extension.anime.model.AnimeExtension
import eu.kanade.tachiyomi.extension.manga.MangaExtensionManager
import eu.kanade.tachiyomi.extension.manga.model.MangaExtension
import rx.android.schedulers.AndroidSchedulers
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

private data class QuickSourceEntry(
    val pkgName: String,
    val name: String,
    val subtitle: String,
    val isInstalled: Boolean,
    val health: ExtensionHealthResult?,
    val onInstall: (() -> Unit)?,
)

/**
 * Curated & live-verified quick-add sheet so users can install working Anime/Manga sources
 * in 1 tap without guessing which repo extensions are deprecated or broken.
 */
class VerifiedExtensionsSheet : ComposeBottomSheetFragment() {

    override val opensOverImmersiveScreen: Boolean get() = true

    private val animeManager: AnimeExtensionManager = Injekt.get()
    private val mangaManager: MangaExtensionManager = Injekt.get()

    @Composable
    override fun Content() {
        var selectedTab by remember { mutableStateOf(0) } // 0 = Anime, 1 = Manga
        var installingPkgs by remember { mutableStateOf(setOf<String>()) }

        val installedAnime by animeManager.installedExtensionsFlow.collectAsState()
        val availableAnime by animeManager.availableExtensionsFlow.collectAsState()
        val installedManga by mangaManager.installedExtensionsFlow.collectAsState()
        val availableManga by mangaManager.availableExtensionsFlow.collectAsState()
        val healthMap by ExtensionHealthTester.results.collectAsState()

        val entries = remember(selectedTab, installedAnime, availableAnime, installedManga, availableManga, healthMap) {
            if (selectedTab == 0) {
                buildAnimeEntries(installedAnime, availableAnime, healthMap) { ext ->
                    if (ext.pkgName in installingPkgs) return@buildAnimeEntries
                    installingPkgs = installingPkgs + ext.pkgName
                    animeManager.installExtension(ext)
                        .observeOn(AndroidSchedulers.mainThread())
                        .subscribe(
                            { step ->
                                if (step == InstallStep.Installed || step == InstallStep.Error) {
                                    installingPkgs = installingPkgs - ext.pkgName
                                }
                            },
                            { err ->
                                installingPkgs = installingPkgs - ext.pkgName
                                snackString("Install failed: ${err.message}", activity)
                            },
                            {
                                installingPkgs = installingPkgs - ext.pkgName
                                snackString("Installed ${ext.name}", activity)
                            }
                        )
                }
            } else {
                buildMangaEntries(installedManga, availableManga, healthMap) { ext ->
                    if (ext.pkgName in installingPkgs) return@buildMangaEntries
                    installingPkgs = installingPkgs + ext.pkgName
                    mangaManager.installExtension(ext)
                        .observeOn(AndroidSchedulers.mainThread())
                        .subscribe(
                            { step ->
                                if (step == InstallStep.Installed || step == InstallStep.Error) {
                                    installingPkgs = installingPkgs - ext.pkgName
                                }
                            },
                            { err ->
                                installingPkgs = installingPkgs - ext.pkgName
                                snackString("Install failed: ${err.message}", activity)
                            },
                            {
                                installingPkgs = installingPkgs - ext.pkgName
                                snackString("Installed ${ext.name}", activity)
                            }
                        )
                }
            }
        }

        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = getString(R.string.immersion_verified_sources),
                        style = MaterialTheme.typography.titleMedium,
                        fontFamily = PoppinsFamily,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilledTonalButton(onClick = { selectedTab = 0 }) {
                            Text(
                                "Anime",
                                fontFamily = PoppinsFamily,
                                fontWeight = if (selectedTab == 0) FontWeight.Bold else FontWeight.Normal,
                            )
                        }
                        FilledTonalButton(onClick = { selectedTab = 1 }) {
                            Text(
                                "Manga",
                                fontFamily = PoppinsFamily,
                                fontWeight = if (selectedTab == 1) FontWeight.Bold else FontWeight.Normal,
                            )
                        }
                    }
                }

                Text(
                    text = getString(R.string.immersion_verified_sources_desc),
                    fontSize = 12.sp,
                    fontFamily = PoppinsFamily,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp, bottom = 10.dp),
                )

                if (selectedTab == 1) {
                    var hasKeiyoushi by remember {
                        mutableStateOf(
                            PrefManager.getVal<Set<String>>(PrefName.MangaExtensionRepos)
                                .any { it.contains("keiyoushi", ignoreCase = true) }
                        )
                    }
                    if (!hasKeiyoushi) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 10.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.primaryContainer)
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Keiyoushi Manga Repo (index.pb)",
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 13.sp,
                                    fontFamily = PoppinsFamily,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                                Text(
                                    text = "1-tap add for Rawkuma, MangaDex, Klz9 & 1000+ sources",
                                    fontSize = 11.sp,
                                    fontFamily = PoppinsFamily,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f),
                                )
                            }
                            Button(
                                onClick = {
                                    AddRepositoryBottomSheet.addRepo(KEIYOUSHI_INDEX_PB_URL, MediaType.MANGA)
                                    hasKeiyoushi = true
                                    snackString("Added Keiyoushi (index.pb) — loading extensions…", activity)
                                }
                            ) {
                                Text("Add", fontSize = 12.sp, fontFamily = PoppinsFamily)
                            }
                        }
                    }
                }

                if (entries.isEmpty()) {
                    Text(
                        text = getString(R.string.immersion_verified_sources_empty),
                        fontSize = 13.sp,
                        fontFamily = PoppinsFamily,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 20.dp),
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 380.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(entries, key = { it.pkgName }) { item ->
                            val isInstalling = item.pkgName in installingPkgs
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(MaterialTheme.colorScheme.surfaceContainer)
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = item.name,
                                        fontWeight = FontWeight.SemiBold,
                                        fontFamily = PoppinsFamily,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = item.subtitle,
                                        fontSize = 11.sp,
                                        fontFamily = PoppinsFamily,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    item.health?.let { h ->
                                        val (bg, fg, label) = when (h.status) {
                                            ExtensionHealthStatus.WORKING -> Triple(Color(0x2E2E7D32), Color(0xFF66BB6A), "● Verified working · ${h.detail}")
                                            ExtensionHealthStatus.CLOUDFLARE -> Triple(Color(0x33F57C00), Color(0xFFFFB74D), "▲ Cloudflare")
                                            ExtensionHealthStatus.BROKEN -> Triple(Color(0x33C62828), Color(0xFFEF5350), "✕ Broken · ${h.detail}")
                                            else -> Triple(Color(0x22888888), MaterialTheme.colorScheme.onSurfaceVariant, "◌ Testing…")
                                        }
                                        Text(
                                            text = label,
                                            fontSize = 10.sp,
                                            fontFamily = PoppinsFamily,
                                            color = fg,
                                            modifier = Modifier
                                                .padding(top = 3.dp)
                                                .clip(RoundedCornerShape(5.dp))
                                                .background(bg)
                                                .padding(horizontal = 6.dp, vertical = 2.dp),
                                        )
                                    }
                                }
                                if (item.isInstalled) {
                                    Text(
                                        text = "Installed",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        fontFamily = PoppinsFamily,
                                        color = Color(0xFF66BB6A),
                                    )
                                } else if (item.onInstall != null) {
                                    Button(
                                        enabled = !isInstalling,
                                        onClick = item.onInstall,
                                    ) {
                                        Text(
                                            text = if (isInstalling) "Installing…" else "Install",
                                            fontSize = 12.sp,
                                            fontFamily = PoppinsFamily,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))
            }
        }
    }

    private fun buildAnimeEntries(
        installed: List<AnimeExtension.Installed>,
        available: List<AnimeExtension.Available>,
        healthMap: Map<String, ExtensionHealthResult>,
        install: (AnimeExtension.Available) -> Unit,
    ): List<QuickSourceEntry> {
        val installedPkgs = installed.map { it.pkgName }.toSet()
        val out = mutableListOf<QuickSourceEntry>()

        // 1. Live-verified working installed extensions first.
        installed
            .filter { healthMap[it.pkgName]?.status == ExtensionHealthStatus.WORKING }
            .forEach { ext ->
                out.add(
                    QuickSourceEntry(
                        pkgName = ext.pkgName,
                        name = ext.name,
                        subtitle = "${ext.lang.uppercase()} · v${ext.versionName}",
                        isInstalled = true,
                        health = healthMap[ext.pkgName],
                        onInstall = null,
                    )
                )
            }

        // 2. Curated reliable anime extensions present in user's configured repos.
        available
            .filter { ext ->
                ext.pkgName !in installedPkgs &&
                    recommendedAnimeKeywords.any { kw -> ext.name.contains(kw, ignoreCase = true) }
            }
            .distinctBy { it.pkgName }
            .forEach { ext ->
                out.add(
                    QuickSourceEntry(
                        pkgName = ext.pkgName,
                        name = ext.name,
                        subtitle = "Recommended · ${ext.lang.uppercase()} · v${ext.versionName}",
                        isInstalled = false,
                        health = healthMap[ext.pkgName],
                        onInstall = { install(ext) },
                    )
                )
            }
        return out
    }

    private fun buildMangaEntries(
        installed: List<MangaExtension.Installed>,
        available: List<MangaExtension.Available>,
        healthMap: Map<String, ExtensionHealthResult>,
        install: (MangaExtension.Available) -> Unit,
    ): List<QuickSourceEntry> {
        val installedPkgs = installed.map { it.pkgName }.toSet()
        val out = mutableListOf<QuickSourceEntry>()

        installed
            .filter { healthMap[it.pkgName]?.status == ExtensionHealthStatus.WORKING }
            .forEach { ext ->
                out.add(
                    QuickSourceEntry(
                        pkgName = ext.pkgName,
                        name = ext.name,
                        subtitle = "${ext.lang.uppercase()} · v${ext.versionName}",
                        isInstalled = true,
                        health = healthMap[ext.pkgName],
                        onInstall = null,
                    )
                )
            }

        available
            .filter { ext ->
                ext.pkgName !in installedPkgs &&
                    recommendedMangaKeywords.any { kw -> ext.name.contains(kw, ignoreCase = true) }
            }
            .distinctBy { it.pkgName }
            .forEach { ext ->
                out.add(
                    QuickSourceEntry(
                        pkgName = ext.pkgName,
                        name = ext.name,
                        subtitle = "Recommended · ${ext.lang.uppercase()} · v${ext.versionName}",
                        isInstalled = false,
                        health = healthMap[ext.pkgName],
                        onInstall = { install(ext) },
                    )
                )
            }
        return out
    }

    companion object {
        private const val KEIYOUSHI_INDEX_PB_URL =
            "https://raw.githubusercontent.com/keiyoushi/extensions/repo/index.pb"
        private val recommendedAnimeKeywords = listOf(
            "AniZone", "AnimePahe", "HiAnime", "AllAnime", "AnimeKai", "Miruro", "Kaido", "AnimeOwl"
        )
        private val recommendedMangaKeywords = listOf(
            "MangaDex", "Comick", "MangaFire", "Rawkuma", "Klz9", "MangaPark", "MangaSee", "WeebCentral"
        )
    }
}
