package app.yomoku

import android.database.sqlite.SQLiteDatabase
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.yomoku.shared.*
import app.yomoku.theme.YomokuTheme
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DictionaryPartsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private lateinit var core: CoreSession
    private val queries = AtomicInteger()
    private val sentences = CopyOnWriteArrayList<String>()

    private fun send(event: Event) = compose.runOnUiThread { core.dispatch(event) }

    private fun await(predicate: (ViewModel) -> Boolean) {
        compose.waitUntil(90_000) {
            check(core.view.documentError == null) { core.view.documentError.toString() }
            !core.view.storageBusy && predicate(core.view)
        }
        compose.waitForIdle()
    }

    private fun click(tag: String) {
        val node = compose.onNodeWithTag(tag)
        if (tag != "word_sheet_back") node.performScrollTo()
        node.performClick()
    }

    private fun choose(surface: String, vocabulary: Boolean = false) {
        val lookup =
            if (vocabulary) core.view.vocabulary.word!!.lookup
            else core.view.effectiveReaderWord!!.details!!.lookup
        val index = lookup.parts.indexOfFirst { it.surface == surface }
        assertTrue(index >= 0)
        click("dictionary_part_$index")
        await {
            val current =
                if (vocabulary) it.vocabulary.word!!.lookup
                else it.effectiveReaderWord!!.details!!.lookup
            !current.loading && current.error == null && current.query.surface == surface
        }
        compose.onNodeWithTag("word_surface").assertTextEquals(surface)
        compose.onNodeWithTag("word_sheet_back").assertContentDescriptionEquals("Back")
    }

    private fun addEntry() {
        await {
            it.ankiEntries.isNotEmpty() &&
                it.ankiEntries.all { entry -> entry.phase != AnkiEntryPhase.Checking }
        }
        val entry = core.view.ankiEntries.first { it.phase == AnkiEntryPhase.Add }
        click("anki_entry_${ankiEntryTag(entry.key)}")
        await { it.ankiEntries.any { entry -> entry.phase is AnkiEntryPhase.Existing } }
    }

    private fun checkStatusWrites(database: File, vocabulary: Boolean) {
        fun lookup() =
            if (vocabulary) core.view.vocabulary.word!!.lookup
            else core.view.effectiveReaderWord!!.details!!.lookup
        fun candidates() =
            if (vocabulary) core.view.vocabulary.word!!.candidates
            else core.view.effectiveReaderWord!!.details!!.candidates
        fun pending() = core.view.dictionaryPartStatus != null
        val selected = lookup()
        val definitions = candidates()
        val reads = queries.get()
        val child = selected.parts.indexOfFirst { it.primary }
        fun assertRetained() {
            assertEquals(selected.copy(part = lookup().part), lookup())
            assertEquals(definitions, candidates())
            assertEquals(reads, queries.get())
            compose.onNodeWithTag("word_surface").assertTextEquals(selected.query.surface)
            compose.onNodeWithTag("word_lookup_error").assertDoesNotExist()
            if (pending()) {
                compose.onNodeWithTag("word_sheet_back").assertIsEnabled()
                if (child >= 0) compose.onNodeWithTag("dictionary_part_$child").assertIsNotEnabled()
                compose.onNodeWithTag("word_status_FAMILIAR").assertIsNotEnabled()
            }
        }
        val lock =
            ProcessBuilder(
                    "/system/bin/app_process",
                    "/system/bin",
                    "app.yomoku.SqliteWriteLock",
                    database.path,
                )
                .apply {
                    environment()["CLASSPATH"] = instrumentation.context.applicationInfo.sourceDir
                    redirectErrorStream(true)
                }
                .start()
        try {
            CompletableFuture.runAsync {
                    val output = lock.inputStream.bufferedReader()
                    while (true) {
                        val line = output.readLine() ?: error("Writer exited before locking")
                        if (line == "locked") break
                    }
                }
                .get(20, TimeUnit.SECONDS)
            compose.onNodeWithTag("word_status_LEARNING").performScrollTo()
            val scroll =
                compose
                    .onNodeWithTag("word_sheet_scroll")
                    .fetchSemanticsNode()
                    .config[SemanticsProperties.VerticalScrollAxisRange]
                    .value()
            compose.onNodeWithTag("word_status_LEARNING").performClick()
            assertTrue(pending())
            assertRetained()
            assertEquals(
                scroll,
                compose
                    .onNodeWithTag("word_sheet_scroll")
                    .fetchSemanticsNode()
                    .config[SemanticsProperties.VerticalScrollAxisRange]
                    .value(),
            )
        } finally {
            lock.outputStream.close()
            if (!lock.waitFor(10, TimeUnit.SECONDS)) lock.destroyForcibly()
        }
        await { !pending() }
        compose.onNodeWithTag("word_status_LEARNING").assertIsSelected()
        assertRetained()
        SQLiteDatabase.openDatabase(database.path, null, SQLiteDatabase.OPEN_READWRITE).use { sql ->
            sql.execSQL(
                "CREATE TRIGGER fail_parts_status BEFORE INSERT ON vocabulary_status_events BEGIN SELECT RAISE(ABORT, 'test status'); END"
            )
            try {
                click("word_status_KNOWN")
                await { it.dictionaryPartStatus?.error != null }
                assertRetained()
                val pill = compose.onNodeWithTag("word_status_pill").getUnclippedBoundsInRoot()
                val error =
                    compose.onNodeWithTag("dictionary_part_status_error").getUnclippedBoundsInRoot()
                assertEquals(pill.bottom.value + 12f, error.top.value, 1f)
                sql.execSQL("DROP TRIGGER fail_parts_status")
                click("dictionary_part_status_retry")
                await { !pending() }
                compose.onNodeWithTag("word_status_KNOWN").assertIsSelected()
                assertRetained()
            } finally {
                sql.execSQL("DROP TRIGGER IF EXISTS fail_parts_status")
            }
        }
    }

    @Test
    fun childHeaderStaysVisibleAtTheEndOfDefinitions() {
        var wentBack = false
        compose.setContent {
            YomokuTheme {
                ReaderWordPanel(
                    surface = "公務員",
                    status = VocabularyStatus.NEW,
                    enabled = true,
                    onClose = {},
                    onStatus = {},
                    frameId = 2UL,
                    onBack = { wentBack = true },
                ) {
                    repeat(40) { index -> Text("Definition ${index + 1}") }
                    Text("Last definition", Modifier.testTag("last_definition"))
                }
            }
        }
        compose.onNodeWithTag("last_definition").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("word_surface").assertIsDisplayed()
        compose.onNodeWithTag("word_copy").assertIsDisplayed()
        compose.onNodeWithTag("word_sheet_back").assertIsDisplayed().performClick()
        compose.runOnIdle { assertTrue(wentBack) }
    }

    @Test
    fun bookmarksRegisterExactPartsAndFilterVocabulary() {
        compose.runOnUiThread {
            core = CoreSession(":memory:", sudachiDictionaryProvider(instrumentation.targetContext))
        }
        try {
            await { it.readerTypography != null }
            send(Event.CreatePaste("国家公務員。"))
            await { it.documents.size == 1 }
            send(Event.OpenReader(core.view.documents.single().documentId))
            await { it.reader != null }
            compose.setContent {
                YomokuTheme { YomokuApp(core.view, core.sessionKey, core::dispatch) }
            }
            await { it.effectiveReaderTokens != null }
            val token = core.view.effectiveReaderTokens!!.tokens.single { it.surface == "国家公務員" }
            val text =
                compose
                    .onNodeWithTag("reader_text")
                    .fetchSemanticsNode()
                    .config[SemanticsProperties.Text]
                    .single()
            val link =
                text
                    .getLinkAnnotations(0, text.length)
                    .single {
                        (it.item as? androidx.compose.ui.text.LinkAnnotation.Clickable)?.tag ==
                            "reader_token_${token.segmentIndex}"
                    }
                    .item
            compose.runOnUiThread { link.linkInteractionListener!!.onClick(link) }
            await { it.effectiveReaderWord?.details != null }
            val root = core.view.effectiveReaderWord!!.details!!
            val bookmark = compose.onNodeWithTag("word_bookmark")
            captureUiTrial(compose, "word-sheet")
            bookmark.assertContentDescriptionEquals("Bookmark word").performClick()
            await { it.effectiveReaderWord?.details?.bookmarked == true }
            bookmark.assertContentDescriptionEquals("Remove bookmark")
            assertEquals(root.lookup, core.view.effectiveReaderWord!!.details!!.lookup)
            assertEquals(root.encountered, core.view.effectiveReaderWord!!.details!!.encountered)

            choose("公務員")
            assertNull(core.view.effectiveReaderWord!!.details!!.lookup.part!!.row)
            bookmark.assertContentDescriptionEquals("Bookmark word").performClick()
            await { it.effectiveReaderWord?.details?.lookup?.part?.row?.bookmarked == true }
            val part = core.view.effectiveReaderWord!!.details!!.lookup.part!!.row!!
            captureUiTrial(compose, "word-sheet-part")
            assertEquals(VocabularyStatus.NEW, part.status)
            assertEquals(0UL, part.encounteredCount)
            bookmark.assertContentDescriptionEquals("Remove bookmark")
            click("word_sheet_back")
            bookmark.assertContentDescriptionEquals("Remove bookmark")
            send(Event.DismissReaderWord)
            send(Event.CloseDocument)
            await { it.reader == null }
            send(Event.SelectDestination(Destination.VOCABULARY))
            await { it.vocabulary.matchingCount == 2UL }
            click("vocabulary_bookmarked")
            await { it.vocabulary.query.bookmarkedOnly && it.vocabulary.matchingCount == 2UL }
            compose.onNodeWithTag("vocabulary_bookmarked").assertIsSelected()
            click("vocabulary_row_${part.id.value}")
            await { it.vocabulary.word?.candidates != null }
            bookmark.assertContentDescriptionEquals("Remove bookmark").performClick()
            await {
                it.vocabulary.matchingCount == 1UL && it.vocabulary.word?.row?.bookmarked == false
            }
            bookmark.assertContentDescriptionEquals("Bookmark word")
            compose.onNodeWithTag("word_surface").assertTextEquals("公務員")
            send(Event.DismissVocabularyWord)
            click("vocabulary_bookmarked")
            await { !it.vocabulary.query.bookmarkedOnly && it.vocabulary.matchingCount == 2UL }
            assertEquals(
                part.copy(bookmarked = false),
                core.view.vocabulary.rows.single { it.id == part.id },
            )
        } finally {
            compose.runOnUiThread {
                compose.activity.setContent {}
                core.close()
            }
        }
    }

    @Test
    fun readerAndVocabularyDrillDownSaveExactPartsAndRestoreParents() {
        val directory =
            File(instrumentation.targetContext.noBackupFilesDir, "parts-${System.nanoTime()}")
                .apply { mkdirs() }
        val database = File(directory, "user.sqlite3")
        compose.runOnUiThread {
            core =
                CoreSession(
                    database.path,
                    sudachiDictionaryProvider(instrumentation.targetContext),
                    readAnkiPreflight = { operation ->
                        if (operation.surface.isNotEmpty()) queries.incrementAndGet()
                        AnkiPreflightResult.Complete(
                            AnkiPreflightObservation(
                                listOf(AnkiPreflightDeck(7, false)),
                                emptyList(),
                                listOf(AnkiPreflightModel(9, operation.layout.name, true)),
                            )
                        )
                    },
                    invokeAnkiLive = { operation ->
                        val note = operation as AnkiLiveOperation.InsertNote
                        sentences.add(note.fields[3])
                        AnkiLiveResult.NoteAdded(88L + sentences.size)
                    },
                )
        }
        try {
            await { it.ankiSettings.phase == AnkiSettingsPhase.READY }
            send(Event.OpenSettings)
            send(Event.SetAnkiDefaultDeck(7))
            await { it.ankiSetup == AnkiSetupPhase.Ready }
            send(Event.CloseSettings)
            send(Event.CreatePaste("国家公務員。"))
            await { it.documents.size == 1 }
            val id = core.view.documents.single().documentId
            send(Event.OpenReader(id))
            await { it.reader != null }
            compose.setContent {
                YomokuTheme { YomokuApp(core.view, core.sessionKey, core::dispatch) }
            }
            await { it.effectiveReaderTokens != null }
            val token = core.view.effectiveReaderTokens!!.tokens.single { it.surface == "国家公務員" }
            fun tapWord() {
                val text =
                    compose
                        .onNodeWithTag("reader_text")
                        .fetchSemanticsNode()
                        .config[SemanticsProperties.Text]
                        .single()
                val link =
                    text
                        .getLinkAnnotations(0, text.length)
                        .single {
                            (it.item as? androidx.compose.ui.text.LinkAnnotation.Clickable)?.tag ==
                                "reader_token_${token.segmentIndex}"
                        }
                        .item
                compose.runOnUiThread { link.linkInteractionListener!!.onClick(link) }
                await { it.effectiveReaderWord?.details != null }
            }
            tapWord()
            compose.onNodeWithTag("word_surface").assertTextEquals("国家公務員")
            compose.onNodeWithTag("word_sheet_back").assertDoesNotExist()
            val root = core.view.effectiveReaderWord!!.details!!
            val shorter = root.lookup.parts.indexOfFirst { !it.primary }
            assertTrue(shorter >= 0)
            compose.onNodeWithTag("dictionary_part_$shorter").assertDoesNotExist()
            click("dictionary_more_parts")
            compose.onNodeWithTag("dictionary_part_$shorter").assertExists()

            choose("公務員")
            compose.onNodeWithTag("word_status_NEW").assertIsSelected()
            compose.onNodeWithTag("word_encountered").assertTextEquals("Seen 0 times")
            assertCopiedWord(compose, compose.activity, "公務員")
            choose("公務")
            androidx.test.espresso.Espresso.pressBack()
            compose.onNodeWithTag("word_surface").assertTextEquals("公務員")
            click("word_status_NEW")
            compose.onNodeWithTag("word_surface").assertTextEquals("公務員")
            assertNull(core.view.effectiveReaderWord!!.details!!.lookup.part!!.row)
            click("word_sheet_back")
            compose.onNodeWithTag("word_surface").assertTextEquals("国家公務員")
            compose.onNodeWithTag("dictionary_part_$shorter").assertExists()
            compose.onNodeWithTag("dictionary_more_parts").assertDoesNotExist()

            choose("公務員")
            await {
                it.ankiEntries.isNotEmpty() &&
                    it.ankiEntries.all { entry -> entry.phase != AnkiEntryPhase.Checking }
            }
            checkStatusWrites(database, vocabulary = false)
            assertEquals(
                root.token.vocabulary,
                core.view.effectiveReaderWord!!.details!!.token.vocabulary,
            )
            addEntry()
            assertEquals(
                listOf("国家<strong class=\"yomoku-target\">公務員</strong>。"),
                sentences.toList(),
            )
            click("word_sheet_back")
            compose.onNodeWithTag("word_status_NEW").assertIsSelected()
            androidx.test.espresso.Espresso.pressBack()
            compose.onNodeWithTag("word_surface").assertDoesNotExist()

            send(Event.CloseDocument)
            await { it.reader == null }
            send(Event.SelectDestination(Destination.VOCABULARY))
            await { it.vocabulary.matchingCount == 2UL }
            val row = core.view.vocabulary.rows.single { it.surface == "国家公務員" }
            click("vocabulary_row_${row.id.value}")
            await { it.vocabulary.word?.candidates != null }
            choose("公務員", vocabulary = true)
            compose.onNodeWithTag("word_status_KNOWN").assertIsSelected()
            assertEquals(row, core.view.vocabulary.word!!.row)
            addEntry()
            assertEquals("", sentences.last())
            choose("公務", vocabulary = true)
            assertCopiedWord(compose, compose.activity, "公務")
            compose.onNodeWithTag("word_status_NEW").assertIsSelected()
            click("word_status_FAMILIAR")
            await { it.vocabulary.matchingCount == 3UL }
            compose.onNodeWithTag("word_status_FAMILIAR").assertIsSelected()
            click("word_sheet_back")
            compose.onNodeWithTag("word_surface").assertTextEquals("公務員")
            androidx.test.espresso.Espresso.pressBack()
            compose.onNodeWithTag("word_surface").assertTextEquals("国家公務員")
            compose.onNodeWithTag("word_status_NEW").assertIsSelected()

            SQLiteDatabase.openDatabase(database.path, null, SQLiteDatabase.OPEN_READONLY).use { sql
                ->
                sql.rawQuery("SELECT surface, status FROM vocabulary", null).use { rows ->
                    val saved = buildMap {
                        while (rows.moveToNext()) put(rows.getString(0), rows.getString(1))
                    }
                    assertEquals(
                        mapOf("国家公務員" to "new", "公務員" to "known", "公務" to "familiar"),
                        saved,
                    )
                }
                sql.rawQuery("SELECT COUNT(*) FROM reading_occurrences", null).use { rows ->
                    assertTrue(rows.moveToFirst())
                    assertEquals(0, rows.getInt(0))
                }
            }
        } finally {
            compose.runOnUiThread {
                compose.activity.setContent {}
                core.close()
            }
        }
    }
}
