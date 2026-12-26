package app.yomoku

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.core.net.toUri
import app.yomoku.shared.AnkiSelection
import app.yomoku.shared.EffectiveReaderSelection
import app.yomoku.shared.Event
import app.yomoku.shared.ReaderTokenKey
import app.yomoku.shared.ViewModel

/** Production word consumers using compact selections owned by the native session. */
@Composable
internal fun EffectiveReaderWords(
    view: ViewModel,
    sessionKey: String,
    dispatch: (Event) -> Unit,
    imageLoader: EpubImageLoader? = null,
    ankiBrowser: AnkiNoteBrowser? = null,
) {
    // Compact revisions belong to one native session. A replacement cannot reuse a selection/draft.
    key(sessionKey) {
        EffectiveReaderWordContent(
            view,
            sessionKey,
            dispatch,
            imageLoader,
            ankiBrowser,
        )
    }
}

@Composable
private fun EffectiveReaderWordContent(
    view: ViewModel,
    sessionKey: String,
    dispatch: (Event) -> Unit,
    imageLoader: EpubImageLoader?,
    ankiBrowser: AnkiNoteBrowser?,
) {
    val page = view.reader ?: return
    val word = view.effectiveReaderWord ?: return
    val base = view.readerAnalysis?.let { ReaderTokenKey(page.documentId, page.anchor, it) }
    val snapshot = view.effectiveReaderTokens?.takeIf { it.identity.base == base }
    val idle = !view.storageBusy && !view.completionSavePending
    val canRead =
        idle &&
            !word.busy &&
            view.effectiveReaderStatus?.pending != true &&
            view.dictionaryPartStatus == null &&
            view.bookmarkWrite == null
    var requested by remember(base, page.position) { mutableStateOf(false) }
    LaunchedEffect(base, page.position, snapshot, canRead, view.documentError) {
        if (snapshot != null) requested = true
        else if (base != null && !requested && canRead && view.documentError == null) {
            requested = true
            dispatch(Event.LoadReaderTokens(base))
        }
    }
    val tokens =
        remember(page, snapshot) {
            snapshot?.let { effectiveDisplayTokens(page, it.identity, it) }
        }
    var selected by
        remember(base, snapshot?.identity, tokens == null) {
            mutableStateOf<EffectiveReaderSelection?>(null)
        }
    var wordRequested by remember(selected) { mutableStateOf(false) }
    val currentDispatch by rememberUpdatedState(dispatch)
    DisposableEffect(Unit) { onDispose { currentDispatch(Event.DismissReaderWord) } }
    LaunchedEffect(selected, canRead, word.selection) {
        val selection = selected
        if (selection != null) {
            if (wordRequested && word.selection != selection) selected = null
            else if (!wordRequested && canRead) {
                wordRequested = true
                dispatch(Event.LoadEffectiveReaderWord(selection))
            }
        }
    }
    val currentTokens by rememberUpdatedState(tokens)

    val dark = isSystemInDarkTheme()
    val foreground = MaterialTheme.colorScheme.onSurface
    val linkColor = MaterialTheme.colorScheme.primary
    val uriHandler = LocalUriHandler.current
    val marker =
        remember(page, view.readerWordMarker) {
            view.readerWordMarker?.let { readerMarker(page, it) }
        }
    val text =
        remember(page, tokens, dark, foreground, linkColor, uriHandler, marker) {
            readerAnnotatedText(
                page.text,
                tokens.orEmpty(),
                dark,
                foreground,
                page.formatting,
                linkColor,
                marker = marker,
                onExternalLink = { target ->
                    try {
                        uriHandler.openUri(target.toUri().normalizeScheme().toString())
                    } catch (_: IllegalArgumentException) {
                        /* No browser handles this source URL. */
                    }
                },
            ) { index ->
                val tapped = tokens?.singleOrNull { it.token.segmentIndex == index }
                // A retained accessibility/link callback cannot select the same index on a newer
                // page.
                if (
                    tapped != null &&
                        currentTokens?.any { it.selection == tapped.selection } == true
                ) {
                    selected = tapped.selection
                }
            }
        }
    ReaderImageContent(
        page,
        text,
        imageLoader,
        view.readerTypography,
    )
    if (
        base != null &&
            (snapshot == null || tokens == null) &&
            (requested || snapshot != null || view.documentError != null) &&
            idle
    ) {
        TextButton(
            onClick = {
                requested = true
                dispatch(Event.LoadReaderTokens(base))
            },
            enabled = canRead,
            modifier = Modifier.testTag("retry_word_lookup"),
        ) {
            Text(stringResource(R.string.retry_word_lookup))
        }
    }
    val display = tokens?.singleOrNull { it.selection == selected }
    // Keep observation ownership outside the sheet and its transient details subtree.
    // Status refreshes and switching sheet layouts must not restart duplicate queries.
    val details =
        word.details?.takeIf {
            it.selection == selected && word.selection == selected && display != null
        }
    // A transient details gap must not retire an already observed lookup.
    // A new choice supplies its new revision immediately; dismissal clears it.
    var retainedAnkiRevision by remember(selected) { mutableStateOf<ULong?>(null) }
    val ankiRevision = details?.lookup?.revision ?: retainedAnkiRevision
    SideEffect { retainedAnkiRevision = ankiRevision }
    val ready = canRead && word.error == null
    ObserveReaderAnkiEntries(
        selected?.let { selection -> ankiRevision?.let { AnkiSelection.Effective(selection, it) } },
        view.ankiSetup,
        ready && details != null && !details.lookup.loading && details.lookup.error == null,
        dispatch,
    )
    if (display != null) {
        val token = display.token
        val lookup = details?.lookup
        val part = lookup?.part
        val ankiSelection = details?.let {
            AnkiSelection.Effective(it.selection, it.lookup.revision)
        }
        ReaderWordPanel(
            surface = lookup?.query?.surface ?: token.surface,
            status = if (part != null) lookup.partStatus else token.vocabulary?.status,
            enabled = ready,
            onClose = {
                selected = null
                dispatch(Event.DismissReaderWord)
            },
            onStatus = { status ->
                if (part != null) {
                    dispatch(
                        Event.SetDictionaryPartStatus(
                            checkNotNull(ankiSelection),
                            status,
                            System.currentTimeMillis(),
                        )
                    )
                } else
                    token.vocabulary?.let {
                        dispatch(
                            Event.SetEffectiveReaderStatus(
                                display.selection,
                                it.id,
                                status,
                                System.currentTimeMillis(),
                            )
                        )
                    }
            },
            bookmarked =
                if (part != null) part.row?.bookmarked == true else details?.bookmarked == true,
            onBookmark =
                if (ankiSelection != null && lookup?.loading == false && lookup.error == null) {
                    { bookmarked ->
                        dispatch(
                            Event.SetWordBookmark(
                                ankiSelection,
                                bookmarked,
                                System.currentTimeMillis(),
                            )
                        )
                    }
                } else null,
            frameId = lookup?.frameId,
            onBack =
                if (part != null) {
                    { dispatch(Event.BackDictionaryPart(checkNotNull(ankiSelection))) }
                } else null,
            choices = { expanded, expand ->
                if (details != null && word.busy) {
                    Text(
                        stringResource(R.string.word_parts_loading),
                        Modifier.testTag("word_parts_loading"),
                        style = MaterialTheme.typography.bodySmall,
                    )
                } else if (details != null && word.error != null) {
                    ReaderWordLookupState(true, canRead) {
                        dispatch(Event.LoadEffectiveReaderWord(display.selection))
                    }
                } else if (lookup != null) {
                    DictionaryPartChoices(
                        lookup,
                        canRead,
                        expanded,
                        expand,
                        statusWritePending =
                            view.effectiveReaderStatus?.pending == true ||
                                view.dictionaryPartStatus != null,
                    ) {
                        dispatch(Event.ChooseDictionaryPart(checkNotNull(ankiSelection), it))
                    }
                }
            },
            statusActions = { EffectiveReaderPendingActions(view, idle, dispatch) },
        ) {
            if (details != null && !details.lookup.loading && details.lookup.error == null) {
                ReaderDictionary(
                    if (part != null) part.row?.encounteredCount ?: 0UL else details.encountered,
                    details.candidates,
                    lastSeenUnixMs =
                        if (part != null) part.row?.lastSeenUnixMs else details.lastSeenUnixMs,
                    seenEarlierOnPage = part == null && details.seenEarlierOnPage,
                    ankiSelection = ankiSelection,
                    ankiEntries = view.ankiEntries,
                    enabled = ready,
                    dispatch = dispatch,
                    ankiBrowser = ankiBrowser,
                )
            } else {
                ReaderWordLookupState(
                    word.error != null || details?.lookup?.error != null,
                    canRead,
                ) {
                    if (part != null)
                        dispatch(Event.RetryDictionaryPart(checkNotNull(ankiSelection)))
                    else dispatch(Event.LoadEffectiveReaderWord(display.selection))
                }
            }
        }
    } else {
        // Accepted commands survive dismissal and page invalidation. Keep Retry/Cancel reachable.
        EffectiveReaderPendingActions(view, idle, dispatch)
    }
}

@Composable
private fun EffectiveReaderPendingActions(
    view: ViewModel,
    idle: Boolean,
    dispatch: (Event) -> Unit,
) {
    DictionaryPartStatusRetry(view, dispatch)
    val status = view.effectiveReaderStatus
    if (status?.pending == true && !status.busy) {
        WordStatusRetry(
            "effective_status",
            idle,
            Event.RetryEffectiveReaderStatus,
            Event.CancelEffectiveReaderStatus,
            dispatch,
        )
    }
}
