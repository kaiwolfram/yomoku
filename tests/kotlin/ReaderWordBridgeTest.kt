package app.yomoku.tests

import app.yomoku.nativebridge.EffectsListener
import app.yomoku.nativebridge.FfiError
import app.yomoku.nativebridge.NativeBridge
import app.yomoku.shared.EffectiveReaderSelection
import app.yomoku.shared.Event
import app.yomoku.shared.ReaderTokenKey
import app.yomoku.shared.ViewModel
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

internal fun verifyReaderWordBridge() {
    val directory = Files.createTempDirectory("yomoku-word-jni-").toFile()
    val callbacks = LinkedBlockingQueue<Thread>()
    val listener =
        object : EffectsListener {
            override fun onEffects(requests: ByteArray) {
                callbacks.add(Thread.currentThread())
            }

            override fun onError(error: FfiError) {
                error("Unexpected bridge failure: $error")
            }
        }
    fun dispatch(bridge: NativeBridge, event: Event, count: Int = 1): ViewModel {
        bridge.update(event.bincodeSerialize())
        repeat(count) {
            check(checkNotNull(callbacks.poll(60, TimeUnit.SECONDS)) != Thread.currentThread())
        }
        return ViewModel.bincodeDeserialize(bridge.view()).also { check(!it.storageBusy) }
    }
    val provider = HostDictionary()
    val database = directory.resolve("user.sqlite3")
    try {
        val importedId =
            NativeBridge(database.path, listener, provider).use { bridge ->
                dispatch(bridge, Event.RefreshLibrary)
                check(provider.wordCalls.get() == 0)
                dispatch(bridge, Event.CreatePaste("東京 東京 食べた 猫")).documents.single().documentId
            }
        val savedMarker =
            NativeBridge(database.path, listener, provider).use { bridge ->
                val id = importedId
                val opened = dispatch(bridge, Event.OpenReader(id))
                val page = checkNotNull(opened.reader)
                val key = ReaderTokenKey(id, page.anchor, checkNotNull(opened.readerAnalysis))
                val tokens =
                    checkNotNull(
                        dispatch(bridge, Event.LoadReaderTokens(key)).effectiveReaderTokens
                    )
                check(provider.wordCalls.get() == 1)
                val token = tokens.tokens.last { it.surface == "東京" }
                val selection = EffectiveReaderSelection(tokens.identity, token.segmentIndex)
                val before = database.readBytes()
                provider.failWords = true
                val failed = dispatch(bridge, Event.LoadEffectiveReaderWord(selection))
                check(
                    failed.effectiveReaderWord?.details == null &&
                        failed.effectiveReaderWord?.error != null
                )
                check(failed.documentError == null)
                check(failed.readerWordMarker == token.anchor)
                provider.failWords = false
                provider.fail = true
                val callsBefore = provider.calls.get()
                val single = tokens.tokens.single { it.surface == "猫" }
                val cat =
                    dispatch(
                        bridge,
                        Event.LoadEffectiveReaderWord(
                            EffectiveReaderSelection(tokens.identity, single.segmentIndex)
                        ),
                    )
                check(cat.effectiveReaderWord?.details?.lookup?.parts?.isEmpty() == true)
                check(provider.calls.get() == callsBefore)
                val partial = dispatch(bridge, Event.LoadEffectiveReaderWord(selection), count = 2)
                val retained = checkNotNull(partial.effectiveReaderWord?.details)
                check(
                    partial.effectiveReaderWord.error != null &&
                        retained.candidates.words.isNotEmpty()
                )
                check(provider.calls.get() == callsBefore + 1)
                provider.fail = false
                val loaded = dispatch(bridge, Event.LoadEffectiveReaderWord(selection))
                val word = checkNotNull(loaded.effectiveReaderWord?.details)
                check(
                    word.lookup.frameId == retained.lookup.frameId &&
                        word.candidates == retained.candidates
                )
                check(
                    loaded.effectiveReaderWord.selection == selection &&
                        loaded.effectiveReaderWord.error == null
                )
                check(word.token == token && word.encountered == 2UL && word.seenEarlierOnPage)
                check(word.lastSeenUnixMs == null)
                check(word.candidates.words.isNotEmpty() && word.candidates.names.isNotEmpty())
                check(
                    word.candidates.words.all {
                        it.entry.senses.isNotEmpty() && it.entry.readings.isNotEmpty()
                    }
                )
                check(word.candidates.names.all { it.entry.names.isNotEmpty() })
                check(
                    word.candidates.words.all { candidate ->
                        candidate.forms.all { form ->
                            form.matches.all { match ->
                                match.senseIndices.all { it.toInt() < candidate.entry.senses.size }
                            }
                        }
                    }
                )
                check(ViewModel.bincodeDeserialize(loaded.bincodeSerialize()) == loaded)
                check(
                    !before.contentEquals(database.readBytes())
                ) // First lookup saves the marker and caches A/B analysis.
                val cached = database.readBytes()
                repeat(3) {
                    val repeated = dispatch(bridge, Event.LoadEffectiveReaderWord(selection))
                    check(repeated.effectiveReaderWord?.details?.encountered == 2UL)
                    check(cached.contentEquals(database.readBytes()))
                }
                check(loaded.reader == page && loaded.completionNotice == null)
                check(provider.wordCalls.get() == 3)
                check(provider.wordThreads.all { it != Thread.currentThread() })
                val inflected = tokens.tokens.first { it.surface == "食べた" }
                val inflectedDetails =
                    checkNotNull(
                        dispatch(
                                bridge,
                                Event.LoadEffectiveReaderWord(
                                    EffectiveReaderSelection(
                                        tokens.identity,
                                        inflected.segmentIndex,
                                    )
                                ),
                            )
                            .effectiveReaderWord
                            ?.details
                    )
                check(inflectedDetails.token.surface == "食べた")
                check(inflectedDetails.token.dictionaryForm == "食べる")
                check(inflectedDetails.candidates.dictionaryForm == "食べる")
                check(inflectedDetails.candidates.words.isNotEmpty())
                check(provider.wordCalls.get() == 3) // same worker keeps the immutable index open
                dispatch(
                    bridge,
                    Event.CompleteEffectiveReaderPage(tokens.identity, page.position, 5678L),
                    2,
                )
                inflected.anchor
            }
        val fresh = HostDictionary()
        NativeBridge(database.path, listener, fresh).use { bridge ->
            val opened = dispatch(bridge, Event.OpenReader(importedId))
            check(
                opened.effectiveReaderWord?.details == null &&
                    opened.effectiveReaderWord?.selection == null
            )
            check(opened.readerWordMarker == savedMarker)
            check(opened.effectiveReaderTokens == null)
            check(fresh.calls.get() == 0 && fresh.wordCalls.get() == 0)
            val page = checkNotNull(opened.reader)
            val key = ReaderTokenKey(importedId, page.anchor, checkNotNull(opened.readerAnalysis))
            val tokens =
                checkNotNull(dispatch(bridge, Event.LoadReaderTokens(key)).effectiveReaderTokens)
            val tokyo = tokens.tokens.filter { it.surface == "東京" }
            check(tokyo.size == 2)
            for ((index, token) in tokyo.withIndex().reversed()) {
                val details =
                    checkNotNull(
                        dispatch(
                                bridge,
                                Event.LoadEffectiveReaderWord(
                                    EffectiveReaderSelection(tokens.identity, token.segmentIndex)
                                ),
                                count = if (index == 1) 2 else 1,
                            )
                            .effectiveReaderWord
                            ?.details
                    )
                check(
                    details.encountered == 3UL + index.toULong() && details.lastSeenUnixMs == 5678L
                )
                check(details.seenEarlierOnPage == (index > 0))
            }
            check(fresh.calls.get() == 0 && fresh.wordCalls.get() == 1)
            check(
                ViewModel.bincodeDeserialize(bridge.view()).readerWordMarker == tokyo.first().anchor
            )
        }
        NativeBridge(directory.resolve("missing.sqlite3").path, listener, HostDictionary()).use {
            bridge ->
            val created = dispatch(bridge, Event.CreatePaste("ヌヌヌヌヌヌ"))
            val id = created.documents.single().documentId
            val opened = dispatch(bridge, Event.OpenReader(id))
            val page = checkNotNull(opened.reader)
            val key = ReaderTokenKey(id, page.anchor, checkNotNull(opened.readerAnalysis))
            val tokens =
                checkNotNull(dispatch(bridge, Event.LoadReaderTokens(key)).effectiveReaderTokens)
            val selection =
                EffectiveReaderSelection(tokens.identity, tokens.tokens.single().segmentIndex)
            val missing =
                checkNotNull(
                    dispatch(bridge, Event.LoadEffectiveReaderWord(selection), count = 2)
                        .effectiveReaderWord
                        ?.details
                )
            check(missing.candidates.words.isEmpty() && missing.candidates.names.isEmpty())
        }
    } finally {
        directory.deleteRecursively()
    }
    println("PASS: selected-word JNI word/name payloads, no-match state, count and lazy workers")
}
