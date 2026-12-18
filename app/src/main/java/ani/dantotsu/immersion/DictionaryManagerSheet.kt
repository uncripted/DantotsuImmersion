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
 * Manages imported Yomitan (.zip) dictionaries for offline Japanese lookup.
 */
class DictionaryManagerSheet : ComposeBottomSheetFragment() {

    override val opensOverImmersiveScreen: Boolean get() = true

    private var dictionaries by mutableStateOf<List<InstalledDictionary>>(emptyList())
    private var importingMessage by mutableStateOf<String?>(null)

    private val zipPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) importDictionary(uri)
    }

    override fun onStart() {
        super.onStart()
        reloadDictionaries()
    }

    private fun reloadDictionaries() {
        val ctx = context ?: return
        lifecycleScope.launch(Dispatchers.IO) {
            val list = YomitanDictionaryStore.getInstance(ctx).listDictionaries()
            withContext(Dispatchers.Main) { dictionaries = list }
        }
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
                    snackString("Imported ${installed.title} (${installed.termCount} terms)", activity)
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
                        text = getString(R.string.immersion_dictionaries),
                        style = MaterialTheme.typography.titleMedium,
                        fontFamily = PoppinsFamily,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Button(
                        enabled = importingMessage == null,
                        onClick = { zipPicker.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) },
                    ) {
                        Text(getString(R.string.immersion_dict_import), fontFamily = PoppinsFamily)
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

                if (dictionaries.isEmpty()) {
                    Text(
                        text = getString(R.string.immersion_dict_empty),
                        fontSize = 13.sp,
                        fontFamily = PoppinsFamily,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 20.dp),
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(dictionaries, key = { it.id }) { dict ->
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
                                        text = dict.title,
                                        fontWeight = FontWeight.SemiBold,
                                        fontFamily = PoppinsFamily,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = if (dict.isFrequency) {
                                            "Frequency • ${dict.termCount} entries • rev ${dict.revision}"
                                        } else {
                                            "Dictionary • ${dict.termCount} terms • rev ${dict.revision}"
                                        },
                                        fontSize = 12.sp,
                                        fontFamily = PoppinsFamily,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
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
                                IconButton(onClick = {
                                    val ctx = context ?: return@IconButton
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        YomitanDictionaryStore.getInstance(ctx).deleteDictionary(dict.id)
                                        reloadDictionaries()
                                    }
                                }) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_round_delete_24),
                                        contentDescription = getString(R.string.immersion_dict_delete),
                                        tint = MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
