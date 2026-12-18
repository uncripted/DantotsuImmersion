package ani.dantotsu.immersion

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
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
 * Custom Anki card field mapper supporting Kiku / Standard presets, live AnkiDroid model field
 * detection, and arbitrary custom fields (e.g. IsCloze = 1).
 */
class AnkiFieldMappingSheet : ComposeBottomSheetFragment() {

    override val opensOverImmersiveScreen: Boolean get() = true

    @Composable
    override fun Content() {
        val context = LocalContext.current
        var rules by remember { mutableStateOf(AnkiFieldMapping.loadRules()) }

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
                        text = getString(R.string.immersion_anki_field_mapping),
                        style = MaterialTheme.typography.titleMedium,
                        fontFamily = PoppinsFamily,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Button(onClick = {
                        AnkiFieldMapping.saveRules(rules)
                        snackString(getString(R.string.immersion_saved), activity)
                        dismiss()
                    }) {
                        Text(getString(R.string.immersion_save), fontFamily = PoppinsFamily)
                    }
                }

                Spacer(Modifier.height(8.dp))

                // Preset buttons (Kiku, Standard, Detect from AnkiDroid, Add Field).
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(onClick = { rules = AnkiFieldMapping.kikuPreset() }) {
                        Text("Kiku preset", fontSize = 12.sp, fontFamily = PoppinsFamily)
                    }
                    OutlinedButton(onClick = { rules = AnkiFieldMapping.standardPreset() }) {
                        Text("Standard", fontSize = 12.sp, fontFamily = PoppinsFamily)
                    }
                    OutlinedButton(onClick = {
                        val act = activity
                        if (act != null && !AnkiDroidExporter.ensurePermission(act)) {
                            snackString("Grant AnkiDroid permission, then tap Detect again", act)
                            return@OutlinedButton
                        }
                        lifecycleScope.launch(Dispatchers.IO) {
                            val detected = AnkiDroidExporter.detectModelFieldNames(context)
                            withContext(Dispatchers.Main) {
                                if (detected.isNotEmpty()) {
                                    val existingByName = rules.associateBy { it.fieldName.lowercase() }
                                    rules = detected.map { fname ->
                                        existingByName[fname.lowercase()] ?: AnkiFieldRule(fname, guessTemplate(fname))
                                    }
                                    snackString("Loaded ${detected.size} fields from AnkiDroid", activity)
                                } else {
                                    snackString("Could not read AnkiDroid note type fields", activity)
                                }
                            }
                        }
                    }) {
                        Text("Detect Anki fields", fontSize = 12.sp, fontFamily = PoppinsFamily)
                    }
                    OutlinedButton(onClick = {
                        rules = rules + AnkiFieldRule("", "")
                    }) {
                        Text("+ Add field", fontSize = 12.sp, fontFamily = PoppinsFamily)
                    }
                }

                Spacer(Modifier.height(6.dp))
                Text(
                    text = "Tokens: {expression} {reading} {glossary} {sentence_highlighted} {translation} {picture} {source} {clip_window} {frequency} — or type any static value (e.g. 1 for IsCloze).",
                    fontSize = 11.sp,
                    fontFamily = PoppinsFamily,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Spacer(Modifier.height(10.dp))

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 380.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    itemsIndexed(rules) { idx, rule ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.surfaceContainer)
                                .padding(8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            OutlinedTextField(
                                value = rule.fieldName,
                                onValueChange = { updated ->
                                    rules = rules.toMutableList().also { it[idx] = rule.copy(fieldName = updated) }
                                },
                                label = { Text("Anki field", fontSize = 11.sp) },
                                singleLine = true,
                                modifier = Modifier.weight(0.44f),
                            )
                            OutlinedTextField(
                                value = rule.valueTemplate,
                                onValueChange = { updated ->
                                    rules = rules.toMutableList().also { it[idx] = rule.copy(valueTemplate = updated) }
                                },
                                label = { Text("Value / token", fontSize = 11.sp) },
                                singleLine = true,
                                modifier = Modifier.weight(0.56f),
                            )
                            IconButton(onClick = {
                                rules = rules.toMutableList().also { it.removeAt(idx) }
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

    private fun guessTemplate(fieldName: String): String {
        val lower = fieldName.lowercase()
        return when {
            lower.contains("cloze") -> "1"
            lower.contains("reading") || lower.contains("kana") -> "{reading}"
            lower.contains("expression") || lower.contains("word") || lower.contains("vocab") || lower == "front" -> "{expression}"
            lower.contains("meaning") && lower.contains("sentence") -> "{translation}"
            lower.contains("translation") || lower.contains("eng") -> "{translation}"
            lower.contains("gloss") || lower.contains("def") || lower.contains("meaning") || lower == "back" -> "{glossary}"
            lower.contains("sentence") -> "{sentence_highlighted}"
            lower.contains("pic") || lower.contains("img") || lower.contains("image") || lower.contains("screen") -> "{picture}"
            lower.contains("freq") -> "{frequency}"
            lower.contains("misc") || lower.contains("source") || lower.contains("note") -> "{source} • {clip_window}"
            else -> ""
        }
    }
}
