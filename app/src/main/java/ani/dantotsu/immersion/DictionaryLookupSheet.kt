package ani.dantotsu.immersion

import android.content.DialogInterface
import android.os.Bundle
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ani.dantotsu.R
import ani.dantotsu.copyToClipboard
import ani.dantotsu.snackString
import ani.dantotsu.ui.components.ComposeBottomSheetFragment
import ani.dantotsu.ui.theme.PoppinsFamily
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Interactive single-tap Japanese dictionary lookup sheet for both anime subtitles and manga OCR text.
 */
class DictionaryLookupSheet : ComposeBottomSheetFragment() {

    override val opensOverImmersiveScreen: Boolean get() = true

    var onDismissCallback: (() -> Unit)? = null

    override fun onDismiss(dialog: DialogInterface) {
        super.onDismiss(dialog)
        onDismissCallback?.invoke()
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    override fun Content() {
        val context = LocalContext.current
        val sentence = arguments?.getString(ARG_SENTENCE).orEmpty()
        val initialOffset = arguments?.getInt(ARG_OFFSET, 0) ?: 0

        var selectedOffset by remember(sentence) { mutableIntStateOf(initialOffset.coerceIn(0, (sentence.length - 1).coerceAtLeast(0))) }
        var loading by remember { mutableStateOf(true) }
        var matches by remember { mutableStateOf<List<LookupMatch>>(emptyList()) }

        LaunchedEffect(sentence, selectedOffset) {
            loading = true
            matches = withContext(Dispatchers.IO) {
                JapaneseLookupEngine.lookupAtOffset(context, sentence, selectedOffset)
            }
            loading = false
        }

        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = getString(R.string.immersion_lookup_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontFamily = PoppinsFamily,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = {
                            copyToClipboard(sentence, false)
                            snackString(getString(R.string.immersion_copied), activity)
                        }) {
                            Text(
                                text = getString(R.string.immersion_copy),
                                fontFamily = PoppinsFamily,
                            )
                        }
                        TextButton(onClick = {
                            DictionaryManagerSheet().show(parentFragmentManager, "DictionaryManagerSheet")
                        }) {
                            Text(
                                text = getString(R.string.immersion_dictionaries_short),
                                fontFamily = PoppinsFamily,
                            )
                        }
                    }
                }

                // Tappable characters so switching words takes 1 tap.
                if (sentence.isNotBlank()) {
                    FlowRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                            .padding(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        sentence.forEachIndexed { idx, ch ->
                            if (ch == '\n') return@forEachIndexed
                            val isSelected = idx == selectedOffset
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(
                                        if (isSelected) MaterialTheme.colorScheme.primaryContainer
                                        else MaterialTheme.colorScheme.surfaceContainerHigh
                                    )
                                    .clickable { selectedOffset = idx }
                                    .padding(horizontal = 4.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = ch.toString(),
                                    fontSize = 18.sp,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                    color = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer
                                    else MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))

                when {
                    loading -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(140.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(28.dp))
                        }
                    }
                    matches.isEmpty() -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 28.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = getString(R.string.immersion_lookup_no_results),
                                style = MaterialTheme.typography.bodyMedium,
                                fontFamily = PoppinsFamily,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    else -> {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 360.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            itemsIndexed(matches, key = { idx, m -> "${idx}_${m.dictionaryTitle}_${m.term}_${m.reading}" }) { _, match ->
                                MatchCard(match)
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun MatchCard(match: LookupMatch) {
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
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.Bottom,
                ) {
                    Text(
                        text = match.term,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (match.reading.isNotBlank() && match.reading != match.term) {
                        Text(
                            text = match.reading,
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                Text(
                    text = match.dictionaryTitle,
                    fontSize = 11.sp,
                    fontFamily = PoppinsFamily,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (match.tags.isNotBlank()) {
                Text(
                    text = match.tags,
                    fontSize = 11.sp,
                    fontFamily = PoppinsFamily,
                    color = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 6.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
            )
            match.glossaries.take(6).forEachIndexed { idx, gloss ->
                Text(
                    text = "${idx + 1}. $gloss",
                    fontSize = 13.sp,
                    fontFamily = PoppinsFamily,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(bottom = 2.dp),
                )
            }
        }
    }

    companion object {
        private const val ARG_SENTENCE = "sentence"
        private const val ARG_OFFSET = "offset"

        fun newInstance(sentence: String, offset: Int = 0): DictionaryLookupSheet =
            DictionaryLookupSheet().apply {
                arguments = Bundle().apply {
                    putString(ARG_SENTENCE, sentence)
                    putInt(ARG_OFFSET, offset)
                }
            }
    }
}
