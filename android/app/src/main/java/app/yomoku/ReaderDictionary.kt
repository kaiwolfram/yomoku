package app.yomoku

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.yomoku.shared.AnkiEntryKey
import app.yomoku.shared.AnkiEntryView
import app.yomoku.shared.AnkiSelection
import app.yomoku.shared.DictionaryCandidates
import app.yomoku.shared.Event
import app.yomoku.shared.Reading
import app.yomoku.shared.ReadingMatch
import app.yomoku.shared.Spelling
import app.yomoku.shared.Translation
import app.yomoku.shared.WordCandidate

/** Source labels are already expanded English, so unknown labels remain readable. */
internal fun compactPartOfSpeech(label: String): String =
    when {
        label == "noun (common) (futsuumeishi)" -> "noun"
        label == "noun (temporal) (jisoumeishi)" -> "temporal noun"
        label == "adjectival nouns or quasi-adjectives (keiyodoshi)" -> "na-adjective"
        label == "adjective (keiyoushi)" -> "i-adjective"
        label == "adverb (fukushi)" -> "adverb"
        label == "adverb taking the 'to' particle" -> "to-adverb"
        label.startsWith("Godan verb") ->
            label.substringBefore(" with").substringBefore(" (irregular")
        label.startsWith("Ichidan verb") -> "Ichidan verb"
        label == "suru verb - included" -> "suru verb"
        label == "suru verb - special class" -> "suru verb (special)"
        label == "Kuru verb - special class" -> "kuru verb"
        else -> label
    }

internal fun dictionaryReadingLabel(
    kanji: List<Spelling>,
    readings: List<Reading>,
    match: ReadingMatch,
): String {
    val reading = readings[match.readingIndex.toInt()].text
    val spelling = match.spellingIndex?.let { kanji[it.toInt()].text }
    return if (spelling == null || spelling == reading) reading else "$spelling【$reading】"
}

/** Union only licensed pairs for this sense, retaining source order and all readings. */
internal fun applicableSenseReadings(candidate: WordCandidate, senseIndex: Int): List<String> =
    candidate.forms
        .flatMap { it.matches }
        .filter { senseIndex.toULong() in it.senseIndices }
        .map { dictionaryReadingLabel(candidate.entry.kanji, candidate.entry.readings, it.reading) }
        .distinct()

private fun translationText(translation: Translation): String {
    val qualifiers = listOfNotNull(translation.gType, translation.gGend)
    return if (qualifiers.isEmpty()) translation.text
    else "${translation.text} (${qualifiers.joinToString(", ")})"
}

@Composable
internal fun ReaderDictionary(
    encountered: ULong,
    candidates: DictionaryCandidates,
    lastSeenUnixMs: Long? = null,
    seenEarlierOnPage: Boolean = false,
    ankiSelection: AnkiSelection?,
    ankiEntries: List<AnkiEntryView>,
    enabled: Boolean,
    dispatch: (Event) -> Unit,
    ankiBrowser: AnkiNoteBrowser? = null,
) {
    val entries = ankiEntries.filter { it.selection == ankiSelection }.associateBy { it.key }
    Text(
        seenHistory(encountered, lastSeenUnixMs, seenEarlierOnPage = seenEarlierOnPage),
        modifier = Modifier.testTag("word_encountered"),
    )
    if (candidates.words.isEmpty() && candidates.names.isEmpty()) {
        Text(stringResource(R.string.word_no_match), Modifier.testTag("word_no_match"))
    }
    for (candidate in candidates.words) {
        HorizontalDivider()
        val matches = candidate.forms.flatMap { it.matches }.distinctBy { it.reading }
        for (match in matches) {
            val entry = entries[AnkiEntryKey.Word(candidate.entryId, match.reading)]
            DictionaryHeadword(
                candidate.entry.kanji,
                candidate.entry.readings,
                match.reading,
                match.highPriority,
                action = { AnkiEntryAction(entry, enabled, dispatch, ankiBrowser) },
            )
            AnkiEntryNotice(entry, ankiBrowser)
        }
        val senseReadings =
            candidate.entry.senses.indices.map { applicableSenseReadings(candidate, it) }
        val showSenseReadings = senseReadings.distinct().size > 1
        var number = 0
        for ((index, sense) in candidate.entry.senses.withIndex()) {
            val readings = senseReadings[index]
            if (readings.isEmpty()) continue
            number++
            DictionaryDefinition(
                number,
                (sense.pos.map(::compactPartOfSpeech) + sense.field + sense.misc + sense.dial)
                    .distinct(),
                sense.glosses,
                Modifier.testTag("word_sense_${candidate.entryId}_$index"),
                readings = if (showSenseReadings) readings else emptyList(),
                notes = sense.sInf,
            )
        }
    }
    for (candidate in candidates.names) {
        HorizontalDivider()
        for (pair in candidate.forms.flatMap { it.matches }.distinct()) {
            val entry = entries[AnkiEntryKey.Name(candidate.entryId, pair)]
            DictionaryHeadword(
                candidate.entry.kanji,
                candidate.entry.readings,
                pair,
                false,
                action = { AnkiEntryAction(entry, enabled, dispatch, ankiBrowser) },
            )
            AnkiEntryNotice(entry, ankiBrowser)
        }
        for ((index, group) in candidate.entry.names.withIndex()) {
            DictionaryDefinition(
                index + 1,
                group.nameType,
                group.translations,
                Modifier.testTag("word_name_${candidate.entryId}_$index"),
            )
        }
    }
}

@Composable
private fun DictionaryDefinition(
    number: Int,
    labels: List<String>,
    translations: List<Translation>,
    modifier: Modifier,
    readings: List<String> = emptyList(),
    notes: List<String> = emptyList(),
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (readings.isNotEmpty()) {
            Text(readings.joinToString("、"), style = MaterialTheme.typography.titleSmall)
        }
        if (labels.isNotEmpty()) {
            Text(labels.joinToString(" · "), style = MaterialTheme.typography.labelMedium)
        }
        Text("$number. ${translations.joinToString("; ", transform = ::translationText)}")
        for (note in notes) Text(note, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun DictionaryHeadword(
    kanji: List<Spelling>,
    readings: List<Reading>,
    pair: ReadingMatch,
    highPriority: Boolean,
    action: @Composable () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            dictionaryReadingLabel(kanji, readings, pair),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.weight(1f),
        )
        if (highPriority)
            Icon(
                painterResource(R.drawable.ic_dictionary_priority),
                contentDescription = stringResource(R.string.dictionary_high_priority),
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(16.dp),
            )
        action()
    }
}
