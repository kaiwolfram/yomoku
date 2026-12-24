package app.yomoku

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.yomoku.shared.*
import app.yomoku.shared.TextRange
import app.yomoku.theme.YomokuTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the actual shell with compact native projections, without activating production. */
@RunWith(AndroidJUnit4::class)
class EffectiveReaderNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val events = mutableListOf<Event>()
    private val owner = mutableStateOf("session-one")
    private val frame = mutableStateOf(fixture())

    private fun fixture(): ViewModel {
        val anchor =
            TextAnchor(
                SourceId(1),
                ChapterId(1),
                TextRange(TextOffset(6), TextOffset(9)),
            )
        val page =
            ReaderPage(
                DocumentId(1),
                "Compact navigation",
                false,
                "猫",
                anchor,
                ReadingPosition(anchor.sourceId, anchor.chapterId, anchor.range.start),
                2UL,
                3UL,
                emptyList(),
                emptyList(),
            )
        val analysis = ReaderAnalysis.Available(AnalysisId(1))
        val identity =
            EffectivePageIdentity(
                ULong.MAX_VALUE,
                ReaderTokenKey(page.documentId, anchor, analysis),
            )
        val token =
            EffectivePageToken(
                ULong.MAX_VALUE,
                anchor,
                TextRange(TextOffset(0), TextOffset(3)),
                "猫",
                EffectiveTokenEligibility.ANALYZERJAPANESE,
                null,
                null,
                null,
            )
        return ViewModel(
            ankiAddedNotice = null,
            ankiSettings = AnkiSettingsView(AnkiSettingsPhase.UNLOADED, null, null),
            ankiSetup = app.yomoku.shared.AnkiSetupPhase.Unchecked,
            ankiEntries = emptyList(),
            vocabulary =
                VocabularyState(
                    VocabularyQuery(
                        "",
                        VocabularyStatus.entries.toList(),
                        VocabularySort.NEWEST,
                        false,
                    ),
                    rows = emptyList(),
                    loading = false,
                ),
            statistics =
                StatisticsState(
                    StatisticsTimeframe.LASTWEEK,
                    loading = false,
                    hiddenStatuses = emptyList(),
                    savingPreferences = false,
                ),
            destination = Destination.LIBRARY,
            settingsOpen = false,
            documents = emptyList(),
            librarySort = LibrarySort.LASTREAD,
            storageBusy = false,
            backupStorageBusy = false,
            contentRoute = ContentRoute.READER,
            reader = page,
            readerAnalysis = analysis,
            completionSavePending = false,
            effectiveReaderTokens = EffectiveReaderPage(identity, listOf(token)),
            effectiveReaderWord = EffectiveReaderWordState(busy = false),
            effectiveReaderStatus = EffectiveStatusState(pending = false, busy = false),
        )
    }

    private fun show() {
        compose.setContent {
            YomokuTheme { YomokuApp(frame.value, owner.value, events::add) }
        }
        compose.waitForIdle()
    }

    private fun click(tag: String) = compose.onNodeWithTag(tag).performScrollTo().performClick()

    private fun complete(): Event.CompleteEffectiveReaderPage =
        events.filterIsInstance<Event.CompleteEffectiveReaderPage>().last()

    @Test
    fun nextLongPressOpensSkipWithoutCompletingAndDismissalDoesNotAdvance() {
        show()
        fun openMenu() {
            compose.onNodeWithTag("next_page").performScrollTo().performTouchInput { longClick() }
            compose.onNodeWithTag("skip_page").assertIsDisplayed()
            assertTrue(events.isEmpty())
        }
        openMenu()
        androidx.test.espresso.Espresso.pressBack()
        compose.waitForIdle()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("skip_page").fetchSemanticsNodes().isEmpty()
        }
        assertTrue(events.isEmpty())
        openMenu()
        // Route this tap through Android's window manager so the popup receives
        // ACTION_OUTSIDE; Compose root-local injection bypasses that routing.
        val bounds = compose.onNodeWithTag("reader_scroll").fetchSemanticsNode().boundsInWindow
        val downTime = android.os.SystemClock.uptimeMillis()
        for (action in
            listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
            val touch =
                android.view.MotionEvent.obtain(
                    downTime,
                    android.os.SystemClock.uptimeMillis(),
                    action,
                    bounds.left + 8f,
                    bounds.top + 8f,
                    0,
                )
            touch.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
                .sendPointerSync(touch)
            touch.recycle()
        }
        compose.waitForIdle()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("skip_page").fetchSemanticsNodes().isEmpty()
        }
        assertTrue(events.isEmpty())
        openMenu()
        compose.onNodeWithTag("skip_page").performClick()
        val page = frame.value.reader!!
        assertEquals(
            Event.SkipReaderPage(page.documentId, page.anchor, page.position),
            events.single(),
        )
        compose.runOnUiThread {
            events.clear()
            frame.value = frame.value.copy(reader = page.copy(pageNumber = 3UL))
        }
        compose
            .onNodeWithTag("next_page")
            .assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnLongClick))
        compose.onNodeWithTag("skip_page").assertDoesNotExist()
    }

    @Test
    fun pageCounterOpensDialogAndDispatchesPositionOnlyJump() {
        show()
        click("page_counter")
        val input = compose.onNodeWithTag("page_jump_input")
        val go = compose.onNodeWithTag("page_jump_go")
        go.assertIsNotEnabled()
        for (invalid in listOf("0", "2", "4", "999999999999999999999999")) {
            input.performTextReplacement(invalid)
            go.assertIsNotEnabled()
        }
        input.performTextReplacement("3")
        go.assertIsEnabled().performClick()
        val page = frame.value.reader!!
        assertEquals(
            Event.JumpToReaderPage(page.documentId, page.anchor, page.position, 3UL),
            events.single(),
        )
    }

    @Test
    fun navigationButtonsAlignToEdgesAndCounterStaysCenteredForNextAndFinish() {
        show()
        for (number in listOf(2UL, 3UL)) {
            compose.runOnUiThread {
                frame.value =
                    frame.value.copy(reader = frame.value.reader!!.copy(pageNumber = number))
            }
            compose.onNodeWithTag("page_counter").performScrollTo()
            val row = compose.onNodeWithTag("reader_navigation").getUnclippedBoundsInRoot()
            val previous = compose.onNodeWithTag("previous_page").getUnclippedBoundsInRoot()
            val next = compose.onNodeWithTag("next_page").getUnclippedBoundsInRoot()
            val counter = compose.onNodeWithTag("page_counter").getUnclippedBoundsInRoot()
            assertEquals(row.left.value, previous.left.value, 0.5f)
            assertEquals(row.right.value, next.right.value, 0.5f)
            assertEquals(
                (row.left.value + row.right.value) / 2,
                (counter.left.value + counter.right.value) / 2,
                0.5f,
            )
            assertTrue(previous.right <= counter.left)
            assertTrue(counter.right <= next.left)
            assertTrue(previous.right - previous.left < (row.right - row.left) / 2)
            assertTrue(next.right - next.left < (row.right - row.left) / 2)
            compose.onNodeWithText(if (number == 3UL) "Finish Book" else "Next").assertIsDisplayed()
        }
    }

    @Test
    fun appUsesButtonsForCompactCompletionAndIgnoresHorizontalSwipes() {
        show()
        compose.onNodeWithTag("bottom_navigation").assertDoesNotExist()
        compose.onNodeWithTag("navigation_rail").assertDoesNotExist()
        val text =
            compose
                .onNodeWithTag("reader_text")
                .fetchSemanticsNode()
                .config[SemanticsProperties.Text]
                .single()
        val link = text.getLinkAnnotations(0, text.length).single().item
        compose.runOnUiThread { link.linkInteractionListener!!.onClick(link) }
        compose.waitForIdle()
        assertEquals(
            Event.LoadEffectiveReaderWord(
                EffectiveReaderSelection(
                    frame.value.effectiveReaderTokens!!.identity,
                    ULong.MAX_VALUE,
                )
            ),
            events.single(),
        )
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
            .sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        click("next_page")
        val page = frame.value.reader!!
        assertEquals(frame.value.effectiveReaderTokens!!.identity, complete().identity)
        assertEquals(page.position, complete().position)
        assertTrue(complete().completedAtUnixMs > 0)
        click("previous_page")
        assertEquals(
            Event.PreviousReaderPage(page.documentId, page.anchor, page.position),
            events.last(),
        )
        val beforeSwipes = events.toList()
        compose.onNodeWithTag("reader_scroll").performTouchInput { swipeLeft() }
        compose.onNodeWithTag("reader_scroll").performTouchInput { swipeRight() }
        assertEquals(beforeSwipes, events)
        compose.runOnUiThread {
            frame.value = frame.value.copy(reader = page.copy(pageNumber = 3UL))
        }
        compose.onNodeWithText("Finish Book").performScrollTo().performClick()
        assertEquals(2, events.filterIsInstance<Event.CompleteEffectiveReaderPage>().size)
    }

    @Test
    fun missingRetiredForeignAndMalformedPagesNeverCompleteUsingOriginalB() {
        show()
        val ready = frame.value
        val snapshot = ready.effectiveReaderTokens!!
        val invalid =
            listOf(
                ready.copy(effectiveReaderTokens = null, documentError = DocumentError.UNAVAILABLE),
                ready.copy(effectiveReaderTokens = null),
                ready.copy(
                    readerAnalysis = ReaderAnalysis.Missing,
                    effectiveReaderTokens =
                        snapshot.copy(
                            identity =
                                snapshot.identity.copy(
                                    base =
                                        snapshot.identity.base.copy(
                                            analysis = ReaderAnalysis.Missing
                                        )
                                ),
                            tokens = emptyList(),
                        ),
                ),
                ready.copy(
                    effectiveReaderTokens =
                        snapshot.copy(
                            identity =
                                snapshot.identity.copy(
                                    base =
                                        snapshot.identity.base.copy(
                                            analysis = ReaderAnalysis.Available(AnalysisId(2))
                                        )
                                )
                        )
                ),
                ready.copy(
                    effectiveReaderTokens =
                        snapshot.copy(
                            tokens =
                                snapshot.tokens.map {
                                    it.copy(displayRange = TextRange(TextOffset(1), TextOffset(2)))
                                }
                        )
                ),
            )
        for (view in invalid) {
            compose.runOnUiThread { frame.value = view }
            compose.onNodeWithTag("next_page").performScrollTo().assertIsNotEnabled()
            compose.onNodeWithTag("previous_page").assertIsEnabled()
            compose.onNodeWithTag("reader_scroll").performTouchInput { swipeLeft() }
            click("previous_page")
            assertTrue(events.last() is Event.PreviousReaderPage)
        }
        assertTrue(
            events.none {
                it is Event.CompleteEffectiveReaderPage
            }
        )
        compose.runOnUiThread {
            // An empty valid partition (e.g. punctuation) can complete without word metadata.
            frame.value = ready.copy(effectiveReaderTokens = snapshot.copy(tokens = emptyList()))
        }
        click("next_page")
        assertEquals(snapshot.identity, complete().identity)
    }

    @Test
    fun retainedButtonSemanticsUseCurrentRevisionAndGates() {
        show()
        fun nextAction() =
            compose
                .onNodeWithTag("next_page")
                .fetchSemanticsNode()
                .config[SemanticsActions.OnClick]
                .action!!
        val old = nextAction()
        val ready = frame.value
        compose.runOnUiThread { frame.value = ready.copy(completionSavePending = true) }
        compose.waitForIdle()
        compose.runOnUiThread { old() }
        assertTrue(events.isEmpty())
        compose.runOnUiThread {
            frame.value =
                ready.copy(
                    effectiveReaderTokens =
                        ready.effectiveReaderTokens!!.copy(
                            identity = ready.effectiveReaderTokens.identity.copy(revision = 1UL)
                        )
                )
        }
        compose.waitForIdle()
        compose.runOnUiThread { old() }
        // Compose's retained semantics wrapper invokes the button's current callback.
        assertEquals(1UL, complete().identity.revision)
        compose.runOnUiThread {
            val snapshot = frame.value.effectiveReaderTokens!!
            frame.value =
                frame.value.copy(
                    effectiveReaderTokens =
                        snapshot.copy(identity = snapshot.identity.copy(revision = 2UL))
                )
        }
        // The button must use the new identity even when page geometry has not changed.
        click("next_page")
        assertEquals(2UL, complete().identity.revision)
        val text =
            compose
                .onNodeWithTag("reader_text")
                .fetchSemanticsNode()
                .config[SemanticsProperties.Text]
                .single()
        val link = text.getLinkAnnotations(0, text.length).single().item
        compose.runOnUiThread { link.linkInteractionListener!!.onClick(link) }
        compose.onNodeWithTag("reader_word_panel").assertExists()
        compose.runOnUiThread { owner.value = "replacement-session" }
        compose.waitForIdle()
        compose.onNodeWithTag("reader_word_panel").assertDoesNotExist()
        click("next_page")
        assertEquals(3, events.filterIsInstance<Event.CompleteEffectiveReaderPage>().size)
    }

    @Test
    fun longTitleUsesOneLineAccessibleBackAndCounterStaysCenteredForFinish() {
        frame.value =
            frame.value.copy(reader = frame.value.reader!!.copy(title = "長い本の題名".repeat(30)))
        show()
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNodeWithTag("screen_title").performSemanticsAction(
            SemanticsActions.GetTextLayoutResult
        ) {
            it(layouts)
        }
        assertEquals(1, layouts.single().lineCount)
        assertTrue(layouts.single().isLineEllipsized(0))
        fun checkCounter() {
            compose.onNodeWithTag("page_counter").performScrollTo()
            val reader = compose.onNodeWithTag("reader_scroll").fetchSemanticsNode().boundsInRoot
            val counter = compose.onNodeWithTag("page_counter").fetchSemanticsNode().boundsInRoot
            assertEquals(reader.center.x, counter.center.x, 1f)
        }
        checkCounter()
        compose.runOnUiThread {
            frame.value = frame.value.copy(reader = frame.value.reader!!.copy(pageNumber = 3UL))
        }
        compose.onNodeWithText("Finish Book").assertExists()
        checkCounter()
        compose.onNodeWithContentDescription("Back").performClick()
        assertEquals(Event.CloseDocument, events.last())
    }
}
