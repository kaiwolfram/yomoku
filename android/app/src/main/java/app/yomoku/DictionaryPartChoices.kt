package app.yomoku

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.yomoku.shared.DictionaryLookup
import app.yomoku.shared.VocabularyStatus

@Composable
internal fun DictionaryPartChoices(
    lookup: DictionaryLookup,
    enabled: Boolean,
    expanded: Boolean,
    onExpand: () -> Unit,
    statusWritePending: Boolean = false,
    onChoose: (ULong) -> Unit,
) {
    if (lookup.parts.isEmpty()) return
    val canChoose = enabled && !lookup.loading
    val preserveAppearance = statusWritePending && !lookup.loading
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((index, part) in lookup.parts.withIndex()) {
            if (expanded || part.primary) {
                DictionaryPartChip(
                    onClick = { onChoose(index.toULong()) },
                    enabled = canChoose,
                    preserveAppearance = preserveAppearance,
                    label = part.surface,
                    tag = "dictionary_part_$index",
                )
            }
        }
        if (!expanded && lookup.parts.any { !it.primary }) {
            TextButton(
                onClick = onExpand,
                enabled = canChoose,
                colors =
                    ButtonDefaults.textButtonColors().let { colors ->
                        if (preserveAppearance)
                            colors.copy(disabledContentColor = colors.contentColor)
                        else colors
                    },
                modifier = Modifier.testTag("dictionary_more_parts"),
            ) {
                Text(stringResource(R.string.word_more_parts))
            }
        }
    }
}

@Composable
private fun DictionaryPartChip(
    onClick: () -> Unit,
    enabled: Boolean,
    preserveAppearance: Boolean,
    label: String,
    tag: String,
) {
    // Keep disabled semantics and input guards while status writes retain settled lookup controls.
    FilterChip(
        selected = false,
        onClick = onClick,
        enabled = enabled,
        label = { Text(label) },
        modifier = Modifier.testTag(tag),
        colors =
            FilterChipDefaults.filterChipColors(
                disabledLabelColor =
                    if (preserveAppearance) MaterialTheme.colorScheme.onSurfaceVariant
                    else Color.Unspecified
            ),
        border =
            FilterChipDefaults.filterChipBorder(enabled || preserveAppearance, selected = false),
    )
}

internal val DictionaryLookup.partStatus: VocabularyStatus?
    get() =
        part
            ?.takeIf { !loading && error == null }
            ?.let {
                it.row?.status ?: VocabularyStatus.NEW
            }
