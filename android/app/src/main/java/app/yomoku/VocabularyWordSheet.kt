package app.yomoku

import androidx.compose.runtime.Composable
import app.yomoku.shared.*

@Composable
internal fun VocabularyWordSheet(
    view: ViewModel,
    dispatch: (Event) -> Unit,
    ankiBrowser: AnkiNoteBrowser? = null,
) {
    val state = view.vocabulary
    val word = state.word
    val enabled =
        !view.storageBusy &&
            state.wordStatus == null &&
            view.dictionaryPartStatus == null &&
            view.bookmarkWrite == null
    val selection = word?.selection?.let { AnkiSelection.Vocabulary(it) }
    ObserveReaderAnkiEntries(
        selection,
        view.ankiSetup,
        enabled && word?.candidates != null && !word.lookup.loading && word.lookup.error == null,
        dispatch,
    )
    if (word == null) return
    val lookup = word.lookup
    val part = lookup.part
    ReaderWordPanel(
        surface = if (part != null) lookup.query.surface else word.row.surface,
        status = if (part != null) lookup.partStatus else word.row.status,
        enabled = enabled,
        onClose = { dispatch(Event.DismissVocabularyWord) },
        onStatus = {
            val now = System.currentTimeMillis()
            dispatch(
                if (part != null) {
                    Event.SetDictionaryPartStatus(checkNotNull(selection), it, now)
                } else {
                    Event.SetVocabularyWordStatus(VocabularyWordStatusCommand(word.row.id, it, now))
                }
            )
        },
        bookmarked = if (part != null) part.row?.bookmarked == true else word.row.bookmarked,
        onBookmark =
            if (
                selection != null &&
                    word.candidates != null &&
                    !lookup.loading &&
                    lookup.error == null
            ) {
                { bookmarked ->
                    dispatch(
                        Event.SetWordBookmark(selection, bookmarked, System.currentTimeMillis())
                    )
                }
            } else null,
        frameId = lookup.frameId.takeIf { word.candidates != null },
        onBack =
            if (part != null) {
                { dispatch(Event.BackDictionaryPart(checkNotNull(selection))) }
            } else null,
        choices = { expanded, expand ->
            DictionaryPartChoices(
                lookup,
                enabled,
                expanded,
                expand,
                statusWritePending = state.wordStatus != null || view.dictionaryPartStatus != null,
            ) {
                dispatch(Event.ChooseDictionaryPart(checkNotNull(selection), it))
            }
        },
        statusActions = {
            VocabularyWordStatusRetry(view, dispatch)
            DictionaryPartStatusRetry(view, dispatch)
        },
    ) {
        val candidates = word.candidates
        if (candidates != null && !word.lookup.loading && word.lookup.error == null)
            ReaderDictionary(
                if (part != null) part.row?.encounteredCount ?: 0UL else word.row.encounteredCount,
                candidates,
                lastSeenUnixMs =
                    if (part != null) part.row?.lastSeenUnixMs else word.row.lastSeenUnixMs,
                ankiSelection = selection,
                ankiEntries = view.ankiEntries,
                enabled = enabled,
                dispatch = dispatch,
                ankiBrowser = ankiBrowser,
            )
        else
            ReaderWordLookupState(word.error != null || word.lookup.error != null, enabled) {
                if (part != null) dispatch(Event.RetryDictionaryPart(checkNotNull(selection)))
                else dispatch(Event.RetryVocabularyWord)
            }
    }
}

@Composable
internal fun VocabularyWordStatusRetry(view: ViewModel, dispatch: (Event) -> Unit) {
    if (view.vocabulary.wordStatusError == null) return
    WordStatusRetry(
        "vocabulary_word_status",
        !view.storageBusy,
        Event.RetryVocabularyWordStatus,
        Event.CancelVocabularyWordStatus,
        dispatch,
    )
}
