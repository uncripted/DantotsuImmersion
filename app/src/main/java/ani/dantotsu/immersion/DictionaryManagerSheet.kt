package ani.dantotsu.immersion

import android.net.Uri
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import ani.dantotsu.R
import ani.dantotsu.snackString
import ani.dantotsu.ui.components.ComposeBottomSheetFragment
import ani.dantotsu.ui.theme.PoppinsFamily
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Manages imported Yomitan (.zip) definition dictionaries (Jitendex, JMdict, Shinmeikai, etc.)
 * AND frequency dictionaries (JPDB, Innocent Corpus, Netflix, Anime/Drama, BCCWJ, etc.)
 * used for offline lookups, frequency badges, FreqSort Anki fields, and Auto-Mine rarity caps.
 */
class DictionaryManagerSheet : ComposeBottomSheetFragment() {

    override val opensOverImmersiveScreen: Boolean get() = true

    private var dictionaries by mutableStateOf<List<InstalledDictionary>>(emptyList())
    private var importingMessage by mutableStateOf<String?>(null)

    private val zipPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) importDictionary(uri)
    }

    override fun onDismiss(dialog: android.content.DialogInterface) {
        super.onDismiss(dialog)
        // Settings rows show the dictionary counts; redraw them with what changed here.
        (activity as? ani.dantotsu.settings.SettingsImmersionActivity)?.reloadDictionaryList()
    }

    override fun onStart() {
        super.onStart()
        val sheet = dialog?.findViewById<android.view.View>(com.google.android.material.R.id.design_bottom_sheet)
        if (sheet != null) {
            runCatching {
                com.google.android.material.bottomsheet.BottomSheetBehavior.from(sheet).apply {
                    state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
                    skipCollapsed = true
                    isDraggable = false
                }
            }
        }
        reloadDictionaries()
    }

    private fun reloadDictionaries() {
        val ctx = context ?: return
        lifecycleScope.launch(Dispatchers.IO) {
            val list = YomitanDictionaryStore.getInstance(ctx).listDictionaries()
            withContext(Dispatchers.Main) { dictionaries = list }
        }
    }

    private fun launchZipPicker() {
        zipPicker.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
    }

    private fun importDictionary(uri: Uri) {
        val ctx = context ?: return
        importingMessage = getString(R.string.immersion_dict_importing)
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val installed = YomitanDictionaryStore.getInstance(ctx).importYomitanZip(ctx, uri) { msg ->
                    lifecycleScope.launch(Dispatchers.Main) { importingMessage = msg }
                }
                val list = YomitanDictionaryStore.getInstance(ctx).listDictionaries()
                withContext(Dispatchers.Main) {
                    dictionaries = list
                    importingMessage = null
                    val kind = if (installed.isFrequency) "frequency entries" else "terms"
                    snackString("Imported ${installed.title} (${installed.termCount} $kind)", activity)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    importingMessage = null
                    snackString("Import failed: ${e.message}", activity)
                }
            }
        }
    }

    @Composable
    override fun Content() {
        val defDicts = dictionaries.filter { !it.isFrequency }
        val freqDicts = dictionaries.filter { it.isFrequency }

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
                Text(
                    text = getString(R.string.immersion_dictionaries),
                    style = MaterialTheme.typography.titleMedium,
                    fontFamily = PoppinsFamily,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Import any Yomitan .zip — definition dictionaries (Jitendex, JMdict) or frequency lists (JPDB, Innocent, Anime/Drama, BCCWJ) are auto-detected.",
                    fontSize = 11.5.sp,
                    fontFamily = PoppinsFamily,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Spacer(Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        enabled = importingMessage == null,
                        onClick = { launchZipPicker() },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("+ Dictionary ZIP", fontSize = 12.sp, fontFamily = PoppinsFamily)
                    }
                    OutlinedButton(
                        enabled = importingMessage == null,
                        onClick = { launchZipPicker() },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("+ Frequency ZIP", fontSize = 12.sp, fontFamily = PoppinsFamily)
                    }
                }

                if (importingMessage != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text(
                            text = importingMessage.orEmpty(),
                            fontSize = 13.sp,
                            fontFamily = PoppinsFamily,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 380.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    item {
                        SectionHeader("Definition Dictionaries (${defDicts.size})")
                    }
                    if (defDicts.isEmpty()) {
                        item {
                            EmptyHintCard("No definition dictionary imported yet. Import Jitendex or JMdict (.zip) for instant offline lookups & full structured styling.")
                        }
                    } else {
                        items(defDicts, key = { "def_${it.id}" }) { dict ->
                            DictionaryRow(dict)
                        }
                    }

                    item {
                        Spacer(Modifier.height(4.dp))
                        SectionHeader("Frequency Dictionaries (${freqDicts.size})")
                    }
                    if (freqDicts.isEmpty()) {
                        item {
                            EmptyHintCard("No frequency dictionary imported yet. Import a Yomitan frequency .zip (e.g. JPDB, Innocent, Netflix, BCCWJ) to enable rarity badges, Kiku FreqSort, and the Auto-Mine rarity cap.")
                        }
                    } else {
                        items(freqDicts, key = { "freq_${it.id}" }) { dict ->
                            DictionaryRow(dict)
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun SectionHeader(title: String) {
        Text(
            text = title.uppercase(),
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = PoppinsFamily,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(top = 4.dp, bottom = 2.dp),
        )
    }

    @Composable
    private fun EmptyHintCard(text: String) {
        Text(
            text = text,
            fontSize = 12.sp,
            fontFamily = PoppinsFamily,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .padding(10.dp),
        )
    }

    @Composable
    private fun DictionaryRow(dict: InstalledDictionary) {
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
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (dict.isFrequency) "FREQ" else "DEF",
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (dict.isFrequency) {
                            MaterialTheme.colorScheme.onTertiaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        },
                        modifier = Modifier
                            .clip(RoundedCornerShape(5.dp))
                            .background(
                                if (dict.isFrequency) {
                                    MaterialTheme.colorScheme.tertiaryContainer
                                } else {
                                    MaterialTheme.colorScheme.secondaryContainer
                                }
                            )
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                    )
                    Text(
                        text = dict.title,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = PoppinsFamily,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Text(
                    text = if (dict.isFrequency) {
                        "${dict.termCount} frequency ranks • rev ${dict.revision}"
                    } else {
                        "${dict.termCount} terms • rev ${dict.revision}"
                    },
                    fontSize = 11.5.sp,
                    fontFamily = PoppinsFamily,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!dict.isFrequency && !dict.hasRichHtml) {
                    Text(
                        text = "Tip: Re-import ZIP for full Jitendex CSS & collapsible examples",
                        fontSize = 10.5.sp,
                        fontFamily = PoppinsFamily,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Switch(
                checked = dict.enabled,
                onCheckedChange = { checked ->
                    val ctx = context ?: return@Switch
                    lifecycleScope.launch(Dispatchers.IO) {
                        YomitanDictionaryStore.getInstance(ctx).setDictionaryEnabled(dict.id, checked)
                        reloadDictionaries()
                    }
                },
            )
            IconButton(
                enabled = importingMessage == null,
                onClick = {
                    val ctx = context ?: return@IconButton
                    importingMessage = "Removing ${dict.title}…"
                    lifecycleScope.launch(Dispatchers.IO) {
                        YomitanDictionaryStore.getInstance(ctx).deleteDictionary(dict.id)
                        val list = YomitanDictionaryStore.getInstance(ctx).listDictionaries()
                        withContext(Dispatchers.Main) {
                            dictionaries = list
                            importingMessage = null
                        }
                    }
                },
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_round_delete_24),
                    contentDescription = getString(R.string.immersion_dict_delete),
                    tint = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}
