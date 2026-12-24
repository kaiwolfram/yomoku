package app.yomoku

import android.database.sqlite.SQLiteDatabase
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.yomoku.shared.*
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StatisticsProductionTest {
    @get:Rule(order = 0) val compose = createEmptyComposeRule()
    @get:Rule(order = 1) internal val isolated = IsolatedMainActivity()

    private fun core() = isolated.core

    private fun idle() {
        compose.waitForIdle()
        compose.waitUntil(90_000) {
            val view = core().view
            !view.storageBusy &&
                !view.completionSavePending &&
                (view.destination != Destination.STATISTICS ||
                    view.statistics.data?.let {
                        it.timeframe == view.statistics.timeframe &&
                            it.endExclusiveUnixMs - 1 == view.statistics.query?.asOfUnixMs
                    } == true ||
                    view.statistics.error != null)
        }
        assertNull(core().view.statistics.error)
    }

    private fun visit(): StatisticsBuckets {
        compose.onNode(hasText("Statistics") and hasClickAction()).performClick()
        idle()
        return checkNotNull(core().view.statistics.data)
    }

    private fun totals() = checkNotNull(core().view.statistics.data).buckets.last().values

    private fun open(id: DocumentId): EffectiveReaderPage {
        compose.runOnUiThread { core().dispatch(Event.OpenReader(id)) }
        compose.waitUntil(90_000) {
            core().view.effectiveReaderTokens?.identity?.base?.documentId == id &&
                !core().view.storageBusy
        }
        return checkNotNull(core().view.effectiveReaderTokens)
    }

    @Test
    fun chartsRefreshAfterImportManualStatusReadingAndRecreationInEveryTimeframe() {
        idle()
        val initial = visit()
        compose.onNodeWithTag("statistics_timeframe").assertTextContains("All time")
        assertEquals(StatisticsTimeframe.ALLTIME, initial.timeframe)
        assertEquals(StatisticsGrouping.HOURLY, initial.grouping)
        compose.onNodeWithText("Hourly · UTC · lifetime values").assertIsDisplayed()
        val before = totals()
        compose.onNode(hasText("Library") and hasClickAction()).performClick()
        idle()
        compose.runOnUiThread {
            core().dispatch(Event.CreatePaste("Statistics-${System.nanoTime()}\n猫 猫 犬"))
        }
        idle()
        val id = checkNotNull(core().view.importSummary).documentId
        compose.runOnUiThread { core().dispatch(Event.DismissImportSummary) }
        visit()
        val imported = totals()
        assertEquals(before.reading, imported.reading)
        assertEquals(before.statuses.new + 2UL, imported.statuses.new)

        compose.onNode(hasText("Library") and hasClickAction()).performClick()
        idle()
        val page = open(id)
        assertEquals(3, page.tokens.size)
        val token = page.tokens.first()
        val old = checkNotNull(token.vocabulary).status
        val chosen =
            if (old == VocabularyStatus.KNOWN) VocabularyStatus.LEARNING else VocabularyStatus.KNOWN
        compose.runOnUiThread {
            core()
                .dispatch(
                    Event.SetEffectiveReaderStatus(
                        EffectiveReaderSelection(page.identity, token.segmentIndex),
                        checkNotNull(token.vocabulary).id,
                        chosen,
                        System.currentTimeMillis(),
                    )
                )
        }
        idle()
        compose.runOnUiThread { core().dispatch(Event.CloseDocument) }
        idle()
        visit()
        val changed = totals()
        assertEquals(imported.reading, changed.reading)
        assertEquals(
            if (chosen == VocabularyStatus.KNOWN) imported.statuses.known + 1UL
            else imported.statuses.known - 1UL,
            changed.statuses.known,
        )

        compose.onNode(hasText("Library") and hasClickAction()).performClick()
        idle()
        open(id)
        compose.onNodeWithTag("reader_scroll").performScrollToNode(hasTestTag("next_page"))
        compose.onNodeWithTag("next_page").performClick()
        compose.waitUntil(90_000) { core().view.contentRoute == ContentRoute.MAIN }
        idle()
        visit()
        val completed = totals()
        assertEquals(
            before.reading.japaneseOccurrences + 3UL,
            completed.reading.japaneseOccurrences,
        )

        StatisticsTimeframe.entries.forEach { timeframe ->
            compose.onNodeWithTag("statistics_timeframe").performClick()
            compose.onNodeWithTag("statistics_timeframe_${timeframe.name}").performClick()
            idle()
            val data = checkNotNull(core().view.statistics.data)
            assertEquals(timeframe, data.timeframe)
            assertEquals(completed, totals())
            val graph = StatisticsDataset(data, StatisticsChart.OCCURRENCES)
            assertEquals(
                data.opening.reading.japaneseOccurrences,
                graph.points.first().values.single(),
            )
            assertEquals(completed.reading.japaneseOccurrences, graph.points.last().values.single())
        }

        compose.onNodeWithTag("statistics_card_OCCURRENCES").assertIsDisplayed()
        val original = core()
        val query = checkNotNull(original.view.statistics.query)
        isolated.recreate()
        idle()
        assertSame(original, core())
        assertEquals(query, core().view.statistics.query)
        assertEquals(StatisticsTimeframe.TODAY, core().view.statistics.timeframe)
        compose.onNodeWithTag("statistics_card_OCCURRENCES").assertIsDisplayed()
        compose.onNodeWithText("Settings").performClick()
        compose.onNodeWithTag("screen_title").assertTextEquals("Settings")
        compose.runOnUiThread { isolated.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag("screen_title").assertTextEquals("Statistics")
        idle()
        compose.onNodeWithTag("statistics_card_OCCURRENCES").assertIsDisplayed()
        val fromBack = checkNotNull(core().view.statistics.query)
        assertTrue(fromBack.asOfUnixMs > query.asOfUnixMs)
        assertEquals(completed, totals())

        compose.onNodeWithText("Settings").performClick()
        compose.onNodeWithTag("screen_title").assertTextEquals("Settings")
        val fromSettings = visit()
        assertEquals(StatisticsTimeframe.TODAY, fromSettings.timeframe)
        assertTrue(fromSettings.endExclusiveUnixMs - 1 > fromBack.asOfUnixMs)
        assertEquals(completed, totals())

        compose.onNode(hasText("Library") and hasClickAction()).performClick()
        idle()
        val reentered = visit()
        assertEquals(StatisticsTimeframe.TODAY, reentered.timeframe)
        assertEquals(86_400_000L, reentered.endExclusiveUnixMs - 1 - reentered.startUnixMs)
        assertTrue(reentered.endExclusiveUnixMs > fromSettings.endExclusiveUnixMs)
        assertEquals(completed, totals())
    }

    @Test
    fun closeWaitsForTheLatestVisibilityChoiceToReachDisk() {
        val directory =
            Files.createTempDirectory(isolated.activity.cacheDir.toPath(), "statistics-").toFile()
        val path = File(directory, "statistics.sqlite3").absolutePath
        val dictionary = sudachiDictionaryProvider(isolated.activity.application)
        var session: CoreSession? = null
        try {
            lateinit var active: CoreSession
            compose.runOnUiThread { active = CoreSession(path, dictionary) }
            session = active
            compose.waitUntil(30_000) { !active.view.backupStorageBusy }
            compose.runOnUiThread {
                active.dispatch(Event.SelectDestination(Destination.STATISTICS))
                active.dispatch(Event.LoadStatistics(System.currentTimeMillis()))
            }
            compose.waitUntil(30_000) { active.view.statistics.data != null }

            SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE).use { database ->
                database.beginTransactionNonExclusive()
                try {
                    compose.runOnUiThread {
                        active.dispatch(Event.ToggleStatisticsStatus(VocabularyStatus.KNOWN))
                        active.dispatch(Event.ToggleStatisticsStatus(VocabularyStatus.IGNORED))
                        assertTrue(active.view.statistics.savingPreferences)
                        active.close()
                        assertFalse(active.isClosed)
                    }
                } finally {
                    database.endTransaction()
                }
            }
            compose.waitUntil(30_000) { active.isClosed }

            lateinit var reopened: CoreSession
            compose.runOnUiThread { reopened = CoreSession(path, dictionary) }
            session = reopened
            compose.waitUntil(30_000) {
                reopened.view.statistics.hiddenStatuses ==
                    listOf(VocabularyStatus.KNOWN, VocabularyStatus.IGNORED)
            }
        } finally {
            session?.let { active ->
                compose.runOnUiThread { active.close() }
                compose.waitUntil(30_000) { active.isClosed }
            }
            directory.deleteRecursively()
        }
    }
}
