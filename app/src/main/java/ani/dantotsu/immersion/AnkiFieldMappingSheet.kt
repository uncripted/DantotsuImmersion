package ani.dantotsu.immersion

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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
 * Yomitan-style Anki flashcard field configurator:
 * - Official 24-field Kiku (`youyoumu/kiku`) / Lapis preset & Standard preset
 * - Live AnkiDroid note-type field auto-detection
 * - Per-field Yomitan `▾` marker picker dropdown (inserting `{expression}`, `{furigana-plain}`,
 *   `{cloze-prefix}<b>{cloze-body}</b>{cloze-suffix}`, `{single-glossary-<dict>}`, etc.)
 * - Supports arbitrary mixed HTML/static values (e.g. `1` in `IsSentenceCard` / `IsClickCard`)
 */
class AnkiFieldMappingSheet : ComposeBottomSheetFragment() {

    override val opensOverImmersiveScreen: Boolean get() = true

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
    }

    @Composable
    override fun Content() {
        val context = LocalContext.current
        var rules by remember { mutableStateOf(AnkiFieldMapping.loadRules()) }
        var installedDictTitles by remember { mutableStateOf<List<String>>(emptyList()) }

        LaunchedEffect(Unit) {
            installedDictTitles = withContext(Dispatchers.IO) {
                runCatching {
                    YomitanDictionaryStore.getInstance(context)
                        .listDictionaries()
                        .filter { it.enabled && !it.isFrequency }
                        .map { it.title }
                }.getOrDefault(emptyList())
            }
        }

        val markerOptions = remember(installedDictTitles) {
            AnkiFieldMapping.allMarkers(installedDictTitles)
        }
        val primaryDict = installedDictTitles.firstOrNull()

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
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = getString(R.string.immersion_anki_field_mapping),
                            style = MaterialTheme.typography.titleMedium,
                            fontFamily = PoppinsFamily,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "Yomitan syntax • ${rules.size} fields",
                            fontSize = 11.sp,
                            fontFamily = PoppinsFamily,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Button(onClick = {
                        AnkiFieldMapping.saveRules(rules)
                        snackString(getString(R.string.immersion_saved), activity)
                        dismiss()
                    }) {
                        Text(getString(R.string.immersion_save), fontFamily = PoppinsFamily)
                    }
                }

                Spacer(Modifier.height(8.dp))

                // Preset buttons (Kiku / Lapis, Standard, Detect from AnkiDroid, Add Field).
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(onClick = {
                        rules = AnkiFieldMapping.kikuPreset(primaryDict)
                        snackString("Loaded official Kiku / Lapis 24-field preset", activity)
                    }) {
                        Text("Kiku / Lapis", fontSize = 12.sp, fontFamily = PoppinsFamily)
                    }
                    OutlinedButton(onClick = {
                        rules = AnkiFieldMapping.standardPreset()
                    }) {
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
                                        existingByName[fname.lowercase()]
                                            ?: AnkiFieldRule(fname, guessYomitanTemplate(fname, primaryDict))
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
                    text = "Tap ▾ next to any field to insert Yomitan markers ({expression}, {furigana-plain}, {cloze-prefix}<b>{cloze-body}</b>{cloze-suffix}, {single-glossary-...}), or type HTML / static flags (e.g. 1).",
                    fontSize = 11.sp,
                    fontFamily = PoppinsFamily,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Spacer(Modifier.height(10.dp))

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    itemsIndexed(rules) { idx, rule ->
                        var markerMenuExpanded by remember { mutableStateOf(false) }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.surfaceContainer)
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            OutlinedTextField(
                                value = rule.fieldName,
                                onValueChange = { updated ->
                                    rules = rules.toMutableList().also { it[idx] = rule.copy(fieldName = updated) }
                                },
                                label = { Text("Field", fontSize = 10.sp) },
                                textStyle = LocalTextStyle.current.copy(fontSize = 12.5.sp),
                                singleLine = true,
                                modifier = Modifier.weight(0.42f),
                            )
                            OutlinedTextField(
                                value = rule.valueTemplate,
                                onValueChange = { updated ->
                                    rules = rules.toMutableList().also { it[idx] = rule.copy(valueTemplate = updated) }
                                },
                                label = { Text("Value", fontSize = 10.sp) },
                                textStyle = LocalTextStyle.current.copy(fontSize = 12.sp, fontFamily = FontFamily.Monospace),
                                singleLine = true,
                                modifier = Modifier.weight(0.58f),
                                trailingIcon = {
                                    Box {
                                        IconButton(
                                            onClick = { markerMenuExpanded = true },
                                            modifier = Modifier.size(32.dp),
                                        ) {
                                            Icon(
                                                painter = painterResource(R.drawable.ic_round_arrow_drop_down_24),
                                                contentDescription = "Insert Yomitan marker",
                                                tint = MaterialTheme.colorScheme.primary,
                                            )
                                        }
                                        DropdownMenu(
                                            expanded = markerMenuExpanded,
                                            onDismissRequest = { markerMenuExpanded = false },
                                            modifier = Modifier.heightIn(max = 320.dp),
                                        ) {
                                            var lastCategory = ""
                                            markerOptions.forEach { opt ->
                                                if (opt.category != lastCategory) {
                                                    if (lastCategory.isNotEmpty()) {
                                                        HorizontalDivider()
                                                    }
                                                    lastCategory = opt.category
                                                    Text(
                                                        text = opt.category.uppercase(),
                                                        fontSize = 10.sp,
                                                        fontWeight = FontWeight.Bold,
                                                        color = MaterialTheme.colorScheme.primary,
                                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                                                    )
                                                }
                                                DropdownMenuItem(
                                                    text = {
                                                        Column {
                                                            Text(
                                                                text = opt.marker,
                                                                fontSize = 12.sp,
                                                                fontFamily = FontFamily.Monospace,
                                                                fontWeight = FontWeight.Medium,
                                                                maxLines = 1,
                                                                overflow = TextOverflow.Ellipsis,
                                                            )
                                                            Text(
                                                                text = opt.description,
                                                                fontSize = 10.sp,
                                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                                maxLines = 1,
                                                                overflow = TextOverflow.Ellipsis,
                                                            )
                                                        }
                                                    },
                                                    onClick = {
                                                        val appended = rule.valueTemplate + opt.marker
                                                        rules = rules.toMutableList().also {
                                                            it[idx] = rule.copy(valueTemplate = appended)
                                                        }
                                                        markerMenuExpanded = false
                                                    },
                                                )
                                            }
                                        }
                                    }
                                },
                            )
                            IconButton(
                                onClick = {
                                    rules = rules.toMutableList().also { it.removeAt(idx) }
                                },
                                modifier = Modifier.size(32.dp),
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_round_delete_24),
                                    contentDescription = getString(R.string.immersion_dict_delete),
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private fun guessYomitanTemplate(fieldName: String, primaryDictTitle: String?): String {
        val kikuExact = AnkiFieldMapping.kikuPreset(primaryDictTitle)
            .firstOrNull { it.fieldName.equals(fieldName.trim(), ignoreCase = true) }
        if (kikuExact != null) return kikuExact.valueTemplate

        val lower = fieldName.lowercase()
        return when {
            lower == "expressionfurigana" || (lower.contains("furigana") && !lower.contains("sentence")) -> "{furigana-plain}"
            lower == "sentencefurigana" || (lower.contains("sentence") && lower.contains("furigana")) -> "{sentence-furigana-plain}"
            lower.contains("reading") || lower.contains("kana") -> "{reading}"
            lower.contains("expressionaudio") || lower == "audio" -> "{audio}"
            lower.contains("sentenceaudio") -> "{sentence-audio}"
            lower.contains("selectiontext") -> "{popup-selection-text}"
            lower.contains("maindefinition") -> if (!primaryDictTitle.isNullOrBlank()) {
                "{single-glossary-${AnkiFieldMapping.dictionarySlug(primaryDictTitle)}}"
            } else {
                "{glossary-first}"
            }
            lower.contains("expression") || lower.contains("word") || lower.contains("vocab") || lower == "front" -> "{expression}"
            lower.contains("translation") || (lower.contains("sentence") && lower.contains("meaning")) -> "{sentence-translation}"
            lower.contains("gloss") || lower.contains("def") || lower.contains("meaning") || lower == "back" -> "{glossary}"
            lower == "sentence" || lower.contains("sentence") -> "{cloze-prefix}<b>{cloze-body}</b>{cloze-suffix}"
            lower.contains("pic") || lower.contains("img") || lower.contains("image") || lower.contains("screen") -> "{screenshot}"
            lower.contains("pitchpos") || lower.contains("pitchaccent") -> "{pitch-accent-positions}"
            lower.contains("pitchcat") -> "{pitch-accent-categories}"
            lower.contains("freqsort") -> "{frequency-harmonic-rank}"
            lower.contains("freq") -> "{frequencies}"
            lower.contains("misc") || lower.contains("source") || lower.contains("title") -> "{document-title}"
            else -> ""
        }
    }
}
