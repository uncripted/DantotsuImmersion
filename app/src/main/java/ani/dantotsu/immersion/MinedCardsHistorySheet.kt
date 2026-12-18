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
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import ani.dantotsu.R
import ani.dantotsu.copyToClipboard
import ani.dantotsu.snackString
import ani.dantotsu.ui.components.ComposeBottomSheetFragment
import ani.dantotsu.ui.theme.PoppinsFamily
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Displays locally logged manual & auto-mined flashcards (with Gemini translations,
 * clip timestamps, and Anki sync status) and allows 1-tap TSV copy for Anki import.
 */
class MinedCardsHistorySheet : ComposeBottomSheetFragment() {

    override val opensOverImmersiveScreen: Boolean get() = true

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val store = remember(context) { AnkiKnownWordsStore.getInstance(context) }
        val rev by store.revision.collectAsState()
        var cards by remember { mutableStateOf<List<MinedCardRecord>>(emptyList()) }

        LaunchedEffect(rev) {
            cards = withContext(Dispatchers.IO) { store.listMinedCards() }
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
                        text = getString(R.string.immersion_mined_history),
                        style = MaterialTheme.typography.titleMedium,
                        fontFamily = PoppinsFamily,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Button(
                        enabled = cards.isNotEmpty(),
                        onClick = {
                            lifecycleScope.launch(Dispatchers.IO) {
                                val tsv = store.buildTsvExport()
                                withContext(Dispatchers.Main) {
                                    copyToClipboard(tsv, false)
                                    snackString(getString(R.string.immersion_tsv_copied, cards.size), activity)
                                }
                            }
                        },
                    ) {
                        Text(getString(R.string.immersion_export_tsv), fontFamily = PoppinsFamily)
                    }
                }

                Spacer(Modifier.height(10.dp))

                if (cards.isEmpty()) {
                    Text(
                        text = getString(R.string.immersion_mined_history_empty),
                        fontSize = 13.sp,
                        fontFamily = PoppinsFamily,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 20.dp),
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 400.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(cards, key = { it.id }) { card ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(MaterialTheme.colorScheme.surfaceContainer)
                                    .padding(12.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Bottom) {
                                            Text(
                                                text = card.expression,
                                                fontSize = 16.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = MaterialTheme.colorScheme.onSurface,
                                            )
                                            if (card.reading.isNotBlank() && card.reading != card.expression) {
                                                Text(
                                                    text = card.reading,
                                                    fontSize = 12.sp,
                                                    color = MaterialTheme.colorScheme.primary,
                                                )
                                            }
                                        }
                                        val meta = listOfNotNull(
                                            if (card.exportedToAnki) "Synced to AnkiDroid" else "Saved locally",
                                            card.sourceTitle.takeIf { it.isNotBlank() },
                                            card.clipWindow.takeIf { it.isNotBlank() },
                                        ).joinToString(" • ")
                                        Text(
                                            text = meta,
                                            fontSize = 11.sp,
                                            fontFamily = PoppinsFamily,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    IconButton(onClick = {
                                        lifecycleScope.launch(Dispatchers.IO) {
                                            store.deleteMinedCard(card.id)
                                        }
                                    }) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_round_delete_24),
                                            contentDescription = getString(R.string.immersion_dict_delete),
                                            tint = MaterialTheme.colorScheme.error,
                                        )
                                    }
                                }
                                Text(
                                    text = card.meaning,
                                    fontSize = 12.sp,
                                    fontFamily = PoppinsFamily,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.padding(top = 4.dp),
                                )
                                if (card.sentence.isNotBlank()) {
                                    Text(
                                        text = card.sentence,
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(top = 4.dp),
                                    )
                                }
                                if (card.sentenceTranslation.isNotBlank()) {
                                    Text(
                                        text = card.sentenceTranslation,
                                        fontSize = 12.sp,
                                        fontStyle = FontStyle.Italic,
                                        fontFamily = PoppinsFamily,
                                        color = MaterialTheme.colorScheme.secondary,
                                        modifier = Modifier.padding(top = 2.dp),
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
