package app.yomoku.tests

import app.yomoku.nativebridge.EffectsListener
import app.yomoku.nativebridge.FfiError
import app.yomoku.nativebridge.NativeBridge
import app.yomoku.shared.*
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Real Full + production JNI: edits must affect the same reader, Library and completion. */
internal fun verifyEffectiveReaderBridge() {
    val directory = Files.createTempDirectory("yomoku-effective-jni-").toFile()
    val callbacks = LinkedBlockingQueue<Thread>()
    val listener =
        object : EffectsListener {
            override fun onEffects(requests: ByteArray) {
                check(
                    Requests.bincodeDeserialize(requests).value.single().effect
                        is ShellEffect.Render
                )
                callbacks.add(Thread.currentThread())
            }

            override fun onError(error: FfiError) {
                throw error
            }
        }
    fun view(bridge: NativeBridge) = ViewModel.bincodeDeserialize(bridge.view())
    fun dispatch(bridge: NativeBridge, event: Event, count: Int = 1): ViewModel {
        bridge.update(event.bincodeSerialize())
        repeat(count) {
            check(checkNotNull(callbacks.poll(60, TimeUnit.SECONDS)) != Thread.currentThread())
        }
        return view(bridge).also { check(!it.storageBusy && it.documentError == null) }
    }
    fun reload(bridge: NativeBridge): ViewModel {
        val current = view(bridge)
        val page = checkNotNull(current.reader)
        return dispatch(
            bridge,
            Event.LoadReaderTokens(
                ReaderTokenKey(page.documentId, page.anchor, checkNotNull(current.readerAnalysis))
            ),
        )
    }
    try {
        NativeBridge(directory.resolve("reader.sqlite3").path, listener, HostDictionary()).use {
            bridge ->
            val id =
                checkNotNull(dispatch(bridge, Event.CreatePaste("国家公務員。国家公務員。")).importSummary)
                    .documentId
            dispatch(bridge, Event.OpenReader(id))
            val current = reload(bridge)
            val snapshot = checkNotNull(current.effectiveReaderTokens)
            check(snapshot.tokens.map { it.surface } == listOf("国家公務員", "国家公務員"))
            val selection =
                EffectiveReaderSelection(snapshot.identity, snapshot.tokens.first().segmentIndex)
            val word =
                checkNotNull(
                    dispatch(bridge, Event.LoadEffectiveReaderWord(selection), count = 2)
                        .effectiveReaderWord
                        ?.details
                )
            check(word.token.surface == "国家公務員")
            val forms = word.candidates.words.flatMap { it.forms }.map { it.form }.toSet()
            check(forms == setOf("国家公務員"))
            check(word.lookup.parts.map { it.surface }.containsAll(listOf("国家", "公務員", "公務", "員")))
            check(word.encountered == 1UL && !word.seenEarlierOnPage)
            val rootBookmarked =
                dispatch(
                        bridge,
                        Event.SetWordBookmark(
                            AnkiSelection.Effective(selection, word.lookup.revision),
                            true,
                            100,
                        ),
                    )
                    .effectiveReaderWord!!
                    .details!!
            check(rootBookmarked.bookmarked && rootBookmarked.encountered == word.encountered)
            check(
                rootBookmarked.lookup == word.lookup && rootBookmarked.candidates == word.candidates
            )
            val index = word.lookup.parts.indexOfFirst { it.surface == "公務員" }.toULong()
            val chosen =
                checkNotNull(
                    dispatch(
                            bridge,
                            Event.ChooseDictionaryPart(
                                AnkiSelection.Effective(selection, word.lookup.revision),
                                index,
                            ),
                        )
                        .effectiveReaderWord
                        ?.details
                )
            check(chosen.lookup.part?.row == null && chosen.lookup.revision > word.lookup.revision)
            check(chosen.token == word.token && chosen.encountered == word.encountered)
            check(chosen.candidates.words.flatMap { it.forms }.all { it.form == "公務員" })
            check(chosen.candidates.words.isNotEmpty())
            fun owner(details: EffectiveWordDetails) =
                AnkiSelection.Effective(selection, details.lookup.revision)
            val nested =
                dispatch(
                        bridge,
                        Event.ChooseDictionaryPart(
                            owner(chosen),
                            chosen.lookup.parts.indexOfFirst { it.surface == "公務" }.toULong(),
                        ),
                    )
                    .effectiveReaderWord!!
                    .details!!
            check(nested.lookup.query.surface == "公務")
            check(nested.lookup.part!!.range == TextRange(TextOffset(6), TextOffset(12)))
            val registered =
                dispatch(bridge, Event.SetWordBookmark(owner(nested), true, 123))
                    .effectiveReaderWord!!
                    .details!!
            val partRow = checkNotNull(registered.lookup.part?.row)
            check(
                partRow.bookmarked &&
                    partRow.status == VocabularyStatus.NEW &&
                    partRow.encounteredCount == 0UL
            )
            check(
                registered.candidates == nested.candidates &&
                    registered.lookup.revision == nested.lookup.revision
            )
            val saved =
                dispatch(
                        bridge,
                        Event.SetDictionaryPartStatus(
                            owner(registered),
                            VocabularyStatus.LEARNING,
                            124,
                        ),
                    )
                    .effectiveReaderWord!!
                    .details!!
            val added = checkNotNull(saved.lookup.part!!.row)
            check(
                added.surface == "公務" &&
                    added.status == VocabularyStatus.LEARNING &&
                    added.bookmarked
            )
            check(added.encounteredCount == 0UL && added.registeredAtUnixMs == 123L)
            check(saved.lookup.revision == nested.lookup.revision)
            val parent =
                dispatch(bridge, Event.BackDictionaryPart(owner(saved)), count = 0)
                    .effectiveReaderWord!!
                    .details!!
            check(parent.lookup.query.surface == "公務員" && parent.lookup.part!!.row == null)
            val restored =
                dispatch(bridge, Event.BackDictionaryPart(owner(parent)), count = 0)
                    .effectiveReaderWord!!
                    .details!!
            check(restored.lookup.part == null && restored.candidates == word.candidates)
            check(restored.token.vocabulary == word.token.vocabulary && restored.bookmarked)

            dispatch(bridge, Event.DismissReaderWord, count = 0)
            dispatch(bridge, Event.CloseDocument, count = 0)
            dispatch(bridge, Event.SelectDestination(Destination.VOCABULARY), count = 0)
            val vocabulary = dispatch(bridge, Event.LoadVocabulary).vocabulary
            check(vocabulary.rows.map { it.surface }.toSet() == setOf("国家公務員", "公務"))
            check(vocabulary.rows.single { it.surface == "公務" } == added)
            check(vocabulary.rows.all { it.bookmarked })
        }
        println(
            "PASS: Mode C JNI nested dictionary sheets, exact part registration and parent restoration"
        )
    } finally {
        directory.deleteRecursively()
    }
}
