package app.yomoku

import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.yomoku.shared.*
import app.yomoku.theme.YomokuTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StatisticsScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val events = mutableListOf<Event>()
    private val frame = mutableStateOf(statisticsView())

    private fun render() {
        compose.setContent {
            YomokuTheme { YomokuApp(frame.value, "statistics-test", events::add) }
        }
    }

    @Test
    fun mainScreenContentStartsAtToolbarBottom() {
        frame.value =
            frame.value.copy(
                documents =
                    (1L..2L).map {
                        LibraryDocument(
                            documentId = DocumentId(it),
                            title = "Book $it",
                            progressPercent = 0UL,
                            isRead = false,
                        )
                    },
                readerTypography =
                    ReaderTypography(ReaderFontSize.SP16, ReaderLineSpacing.PERCENT150),
            )
        render()
        fun assertTop(node: SemanticsNodeInteraction) {
            val toolbar = compose.onNodeWithTag("app_toolbar").getUnclippedBoundsInRoot()
            assertEquals(toolbar.bottom.value, node.getUnclippedBoundsInRoot().top.value, 0.5f)
        }
        assertTop(compose.onNodeWithTag("statistics_header"))
        compose.runOnUiThread { frame.value = frame.value.copy(destination = Destination.LIBRARY) }
        assertTop(compose.onNodeWithTag("library_sort_controls"))
        compose.runOnUiThread {
            frame.value = frame.value.copy(destination = Destination.VOCABULARY)
        }
        assertTop(compose.onNodeWithTag("vocabulary_search"))
        compose.runOnUiThread { frame.value = frame.value.copy(settingsOpen = true) }
        assertTop(compose.onNodeWithText("Reader"))
    }

    @Test
    fun persistedIntervalIsVisibleAndDropdownSelectionPreservesVerticalScroll() {
        frame.value = statisticsView(StatisticsTimeframe.LASTWEEK)
        render()
        compose.onNodeWithTag("statistics_timeframe").assertTextContains("Last week")
        compose.onNodeWithTag("statistics_scroll").performSemanticsAction(
            SemanticsActions.ScrollBy
        ) {
            assertTrue(it(0f, 12f))
        }
        compose.waitForIdle()
        fun vertical() =
            compose
                .onNodeWithTag("statistics_scroll")
                .fetchSemanticsNode()
                .config[SemanticsProperties.VerticalScrollAxisRange]
                .value()
        val y = vertical()
        compose.onNodeWithTag("statistics_timeframe").performTouchInput { click() }
        compose.onNodeWithTag("statistics_timeframe_LASTWEEK").assertIsSelected()
        compose.onNodeWithTag("statistics_timeframe_TODAY").performClick()
        compose.onNodeWithTag("statistics_timeframe_TODAY").assertDoesNotExist()
        assertEquals(
            StatisticsTimeframe.TODAY,
            (events.last() as Event.SetStatisticsTimeframe).timeframe,
        )
        compose.runOnUiThread {
            frame.value =
                frame.value.copy(
                    statistics =
                        frame.value.statistics.copy(
                            timeframe = StatisticsTimeframe.TODAY,
                            data = statisticsFixture(StatisticsTimeframe.TODAY),
                        )
                )
        }
        compose.waitForIdle()
        compose.onNodeWithTag("statistics_timeframe").assertTextContains("Last 24h")
        assertEquals(y, vertical(), 0.5f)
    }

    @Test
    fun todayIsFirstAndBothChartsLabelTheUtcDayAndTimeAtEachEnd() {
        val start = 1_709_166_600_123L // 2024-02-29 00:30 UTC
        val cutoff = start + 86_400_000
        val fixture = statisticsFixture(StatisticsTimeframe.TODAY)
        val data =
            fixture.copy(
                startUnixMs = start,
                endExclusiveUnixMs = cutoff + 1,
                buckets =
                    (0..24).map { hour ->
                        val hourStart = 1_709_164_800_000L + hour * 3_600_000L
                        StatisticsBucket(
                            maxOf(start, hourStart),
                            minOf(cutoff + 1, hourStart + 3_600_000L),
                            fixture.opening,
                        )
                    },
            )
        frame.value =
            frame.value.copy(
                statistics =
                    StatisticsState(
                        StatisticsTimeframe.TODAY,
                        StatisticsQuery(StatisticsTimeframe.TODAY, cutoff),
                        loading = false,
                        data = data,
                        hiddenStatuses = emptyList(),
                        savingPreferences = false,
                    )
            )
        render()
        compose.onNodeWithTag("statistics_timeframe").assertTextContains("Last 24h").performClick()
        val today = compose.onNodeWithTag("statistics_timeframe_TODAY").assertIsSelected()
        val lastWeek = compose.onNodeWithTag("statistics_timeframe_LASTWEEK")
        assertTrue(today.getUnclippedBoundsInRoot().top < lastWeek.getUnclippedBoundsInRoot().top)
        today.performClick()
        compose.onNodeWithText("Hourly · UTC · lifetime values").assertIsDisplayed()
        assertChartEndpoints("2024-02-29 00:30", "2024-03-01 00:30")
    }

    @Test
    fun allTimeCaptionsAndEndpointsFollowTheLoadedGrouping() {
        val fixture = statisticsFixture()
        val start = 1_709_164_800_000L // 2024-02-29 00:00 UTC
        val end = start + 30 * 60_000L + 1
        val data =
            fixture.copy(
                startUnixMs = start,
                endExclusiveUnixMs = end,
                buckets = listOf(StatisticsBucket(start, end, fixture.buckets.last().values)),
            )
        frame.value =
            frame.value.copy(
                statistics =
                    StatisticsState(
                        StatisticsTimeframe.ALLTIME,
                        loading = true,
                        hiddenStatuses = emptyList(),
                        savingPreferences = false,
                    )
            )
        render()
        val header = compose.onNodeWithTag("statistics_header")
        fun headerHeight() = header.getUnclippedBoundsInRoot().let { it.bottom - it.top }
        val initialHeight = headerHeight()
        compose.onNodeWithText("UTC · lifetime values", substring = true).assertDoesNotExist()
        for ((grouping, label) in
            listOf(
                StatisticsGrouping.DAILY to "Daily",
                StatisticsGrouping.WEEKLY to "Weekly",
                StatisticsGrouping.MONTHLY to "Monthly",
                StatisticsGrouping.QUARTERLY to "Quarterly",
                StatisticsGrouping.YEARLY to "Yearly",
                StatisticsGrouping.HOURLY to "Hourly",
            )) {
            compose.runOnUiThread {
                frame.value =
                    frame.value.copy(
                        statistics =
                            frame.value.statistics.copy(
                                query = StatisticsQuery(StatisticsTimeframe.ALLTIME, end - 1),
                                loading = false,
                                data = data.copy(grouping = grouping),
                            )
                    )
            }
            compose.onNodeWithText("$label · UTC · lifetime values").assertIsDisplayed()
            assertEquals(initialHeight, headerHeight())
            if (grouping == StatisticsGrouping.YEARLY) {
                compose.onNodeWithText("2024-02-29 – 2024-02-29 (UTC)").assertIsDisplayed()
            }
        }
        assertChartEndpoints("2024-02-29 00:00", "2024-02-29 00:30")
    }

    private fun assertChartEndpoints(start: String, end: String) {
        val scroll = compose.onNodeWithTag("statistics_scroll")
        StatisticsChart.entries.forEach { chart ->
            val card = hasTestTag("statistics_card_${chart.name}")
            for (label in listOf(start, end)) {
                val endpoint = hasText(label) and hasAnyAncestor(card)
                scroll.performScrollToNode(endpoint)
                compose.onNode(endpoint).assertIsDisplayed()
            }
        }
    }

    @Test
    fun shortViewportKeepsChartAnchorAcrossPendingSelectionsAndFailureRetry() {
        compose.setContent {
            YomokuTheme {
                Box(Modifier.height(260.dp)) {
                    StatisticsScreen(frame.value, "short-statistics", events::add)
                }
            }
        }
        val list = compose.onNodeWithTag("statistics_scroll")
        val chart = compose.onNodeWithTag("statistics_card_STATUSES")
        list.performScrollToKey(StatisticsChart.STATUSES.name)
        fun chartTop() = chart.assertIsDisplayed().getUnclippedBoundsInRoot().top.value
        val top = chartTop()
        val previous = checkNotNull(frame.value.statistics.data)
        fun show(
            timeframe: StatisticsTimeframe,
            loading: Boolean,
            data: StatisticsBuckets,
            error: DocumentError? = null,
        ) {
            compose.runOnUiThread {
                frame.value =
                    frame.value.copy(
                        storageBusy = loading,
                        statistics =
                            StatisticsState(
                                timeframe,
                                StatisticsQuery(timeframe, data.endExclusiveUnixMs - 1),
                                loading,
                                error,
                                data,
                                hiddenStatuses = emptyList(),
                                savingPreferences = false,
                            ),
                    )
            }
        }
        show(StatisticsTimeframe.LASTMONTH, true, previous)
        assertEquals(top, chartTop(), 0.5f)
        show(StatisticsTimeframe.LASTYEAR, true, previous)
        assertEquals(top, chartTop(), 0.5f)
        show(StatisticsTimeframe.ALLTIME, false, previous, DocumentError.UNAVAILABLE)
        compose.onNodeWithTag("statistics_error").assertIsDisplayed()
        compose.onNodeWithText("Retry").performClick()
        assertEquals(Event.RetryStatistics, events.last())
        show(StatisticsTimeframe.ALLTIME, true, previous)
        assertEquals(top, chartTop(), 0.5f)
        show(
            StatisticsTimeframe.ALLTIME,
            false,
            statisticsFixture().copy(grouping = StatisticsGrouping.QUARTERLY),
        )
        assertEquals(top, chartTop(), 0.5f)
        list.performScrollToKey("header")
        compose.onNodeWithText("Quarterly · UTC · lifetime values").assertIsDisplayed()
    }

    @Test
    fun overviewChartsHaveNoDetailActionsAndAllTimeframeEvents() {
        render()
        compose.onNodeWithTag("statistics_card_KNOWN").assertDoesNotExist()
        compose.onNodeWithTag("statistics_timeframe").assertTextContains("All time")
        captureUiTrial(compose, "statistics")
        StatisticsTimeframe.entries.forEach { timeframe ->
            compose.onNodeWithTag("statistics_timeframe").performTouchInput { click() }
            compose.onNodeWithTag("statistics_timeframe_${timeframe.name}").performTouchInput {
                click()
            }
            val event = events.last() as Event.SetStatisticsTimeframe
            assertEquals(timeframe, event.timeframe)
            assertTrue(event.asOfUnixMs > 0)
            compose.runOnUiThread {
                val data = statisticsFixture(timeframe)
                frame.value =
                    frame.value.copy(
                        statistics =
                            StatisticsState(
                                timeframe,
                                StatisticsQuery(timeframe, data.endExclusiveUnixMs - 1),
                                false,
                                data = data,
                                hiddenStatuses = emptyList(),
                                savingPreferences = false,
                            )
                    )
            }
            compose.onNodeWithTag("statistics_timeframe_${timeframe.name}").assertDoesNotExist()
            compose.onNodeWithTag("statistics_timeframe").performClick()
            compose.onNodeWithTag("statistics_timeframe_${timeframe.name}").assertIsSelected()
            if (timeframe == StatisticsTimeframe.ALLTIME) captureUiTrial(compose, "statistics-menu")
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
                .sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            compose.onNodeWithTag("statistics_timeframe_${timeframe.name}").assertDoesNotExist()
        }
        StatisticsChart.entries.forEach { chart ->
            compose
                .onNodeWithTag("statistics_scroll")
                .performScrollToNode(hasTestTag("statistics_card_${chart.name}"))
            compose.onNodeWithTag("statistics_card_${chart.name}").assertHasNoClickAction()
            compose.onNodeWithText("View details").assertDoesNotExist()
            val fixture = statisticsFixture()
            val description =
                compose.activity.getString(chart.title) +
                    ": " +
                    chart.lines
                        .mapIndexed { index, label ->
                            "${compose.activity.getString(label)} ${chart.values(fixture.opening)[index].formatWordCount()} → ${chart.values(fixture.buckets.last().values)[index].formatWordCount()}"
                        }
                        .joinToString(", ")
            compose
                .onNodeWithTag("statistics_scroll")
                .performScrollToNode(hasTestTag("statistics_chart_${chart.name}"))
            compose
                .onNodeWithTag("statistics_chart_${chart.name}")
                .assertContentDescriptionEquals(description)
        }
    }

    @Test
    fun readingChartShowsTheClosingCountOnTheAxisWithoutALegend() {
        render()
        val title = compose.activity.getString(R.string.statistics_occurrences)
        val count =
            statisticsFixture().buckets.last().values.reading.japaneseOccurrences.formatWordCount()
        val card = hasAnyAncestor(hasTestTag("statistics_card_OCCURRENCES"))
        compose.onNode(card and hasText(title)).assertExists()
        compose.onNode(card and hasText(count)).assertExists()
        compose.onNodeWithText("$title: $count").assertDoesNotExist()
    }

    @Test
    fun averageIsShownOnlyForIntervalsSpanningAtLeastADay() {
        render()
        compose.onNodeWithText("Average words per day", substring = true).assertDoesNotExist()
        val fixture = statisticsFixture(StatisticsTimeframe.TODAY)
        val end = fixture.startUnixMs + 86_400_001L
        val data =
            fixture.copy(
                endExclusiveUnixMs = end,
                buckets =
                    listOf(
                        fixture.buckets
                            .last()
                            .copy(startUnixMs = fixture.startUnixMs, endExclusiveUnixMs = end)
                    ),
            )
        compose.runOnUiThread {
            frame.value =
                frame.value.copy(
                    statistics =
                        frame.value.statistics.copy(
                            timeframe = data.timeframe,
                            query = StatisticsQuery(data.timeframe, end - 1),
                            data = data,
                        )
                )
        }
        val label = "Average words per day: ${15_000UL.formatWordCount()}"
        compose.onNodeWithTag("statistics_scroll").performScrollToNode(hasText(label))
        compose.onNodeWithText(label).assertIsDisplayed()
    }

    @Test
    fun wordStatusLegendShowsPercentagesOfTheClosingTotal() {
        val fixture = statisticsFixture()
        val lastBucket = fixture.buckets.last()
        fun data(closing: WordStatusCounts) =
            fixture.copy(
                opening =
                    fixture.opening.copy(statuses = WordStatusCounts(12UL, 0UL, 0UL, 0UL, 0UL)),
                buckets =
                    fixture.buckets.dropLast(1) +
                        lastBucket.copy(values = lastBucket.values.copy(statuses = closing)),
            )
        fun assertLegend(label: String) {
            compose.onNodeWithTag("statistics_scroll").performScrollToNode(hasText(label))
            compose.onNodeWithText(label).assertIsDisplayed()
        }
        frame.value =
            frame.value.copy(
                statistics =
                    frame.value.statistics.copy(
                        data = data(WordStatusCounts(4900UL, 5000UL, 5000UL, 4600UL, 0UL))
                    )
            )
        render()
        assertLegend("New: 4900 (25.1%)")
        assertLegend("Ignored: 0 (0.0%)")
        compose.runOnUiThread {
            frame.value =
                frame.value.copy(
                    statistics =
                        frame.value.statistics.copy(
                            data = data(WordStatusCounts(0UL, 0UL, 0UL, 0UL, 0UL))
                        )
                )
        }
        for (status in listOf("New", "Learning", "Familiar", "Known", "Ignored")) {
            assertLegend("$status: 0 (0.0%)")
        }
    }

    @Test
    fun wordStatusLegendTogglesLinesRescalesAndCanRecoverFromAnEmptyChart() {
        compose.setContent {
            YomokuTheme {
                StatisticsScreen(
                    frame.value,
                    "visibility-test",
                    { event ->
                        events.add(event)
                        if (event is Event.ToggleStatisticsStatus) {
                            val state = frame.value.statistics
                            val hidden = state.hiddenStatuses.toMutableSet()
                            if (!hidden.add(event.value)) hidden.remove(event.value)
                            frame.value =
                                frame.value.copy(
                                    statistics = state.copy(hiddenStatuses = hidden.toList())
                                )
                        }
                    },
                )
            }
        }
        val scroll = compose.onNodeWithTag("statistics_scroll")
        val card = hasAnyAncestor(hasTestTag("statistics_card_STATUSES"))
        val plot = hasTestTag("statistics_chart_STATUSES")

        fun status(status: VocabularyStatus): SemanticsNodeInteraction {
            val row = hasTestTag("statistics_status_${status.name}")
            scroll.performScrollToNode(row)
            return compose.onNode(row)
        }

        fun assertBound(value: String) {
            val bound = hasText(value) and card
            scroll.performScrollToNode(bound)
            compose.onNode(bound).assertIsDisplayed()
        }

        fun assertStrikeThrough(choice: VocabularyStatus, expected: String?) {
            val text = status(choice).fetchSemanticsNode().config[SemanticsProperties.Text].single()
            val struck =
                text.spanStyles.filter { it.item.textDecoration == TextDecoration.LineThrough }
            assertEquals(
                listOfNotNull(expected),
                struck.map { text.text.substring(it.start, it.end) },
            )
        }

        assertBound("60")
        assertBound("0")
        assertStrikeThrough(VocabularyStatus.NEW, null)
        status(VocabularyStatus.LEARNING)
            .assertIsOn()
            .performClick()
            .assertIsOff()
            .assertTextEquals("Learning: 0 (0.0%)")
        status(VocabularyStatus.KNOWN)
            .assertIsOn()
            .performClick()
            .assertIsOff()
            .assertTextEquals("Known: 60 (40.0%)")
        assertStrikeThrough(VocabularyStatus.KNOWN, "Known")
        captureUiTrial(compose, "statistics-hidden")
        assertBound("50")
        assertBound("10")
        scroll.performScrollToNode(plot)
        compose
            .onNode(plot)
            .assertContentDescriptionEquals(
                "Word statuses: New 10 → 30, Familiar 30 → 20, Ignored 50 → 40"
            )

        for (visible in
            listOf(VocabularyStatus.NEW, VocabularyStatus.FAMILIAR, VocabularyStatus.IGNORED)) {
            status(visible).performClick().assertIsOff()
        }
        val empty = hasText("Select a status to show.")
        scroll.performScrollToNode(empty)
        compose.onNode(empty).assertIsDisplayed()
        compose.onNode(hasText("50") and card).assertDoesNotExist()
        compose.onNode(hasText("10") and card).assertDoesNotExist()
        status(VocabularyStatus.NEW).assertIsOff().performClick().assertIsOn()
        assertStrikeThrough(VocabularyStatus.NEW, null)
        scroll.performScrollToNode(plot)
        compose.onNode(plot).assertContentDescriptionEquals("Word statuses: New 10 → 30")
        compose.onNode(empty).assertDoesNotExist()
        assertBound("30")
        assertBound("10")
        assertEquals(1, events.count { it is Event.LoadStatistics })
        assertEquals(6, events.count { it is Event.ToggleStatisticsStatus })
    }

    @Test
    fun wordStatusOverlapUsesLatestCountsAndStatusOrder() {
        val fixture = statisticsFixture()
        val sharedCounts = WordStatusCounts(30UL, 30UL, 30UL, 30UL, 30UL)
        val lastBucket = fixture.buckets.last()
        val cases =
            listOf(
                WordStatusCounts(20UL, 35UL, 45UL, 25UL, 25UL) to VocabularyStatus.FAMILIAR,
                WordStatusCounts(20UL, 40UL, 40UL, 25UL, 25UL) to VocabularyStatus.LEARNING,
                sharedCounts to VocabularyStatus.NEW,
                WordStatusCounts(20UL, 30UL, 35UL, 25UL, 40UL) to VocabularyStatus.IGNORED,
            )
        render()
        val chartTag = "statistics_chart_STATUSES"
        compose.onNodeWithTag("statistics_scroll").performScrollToNode(hasTestTag(chartTag))
        val dark =
            (compose.activity.resources.configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        for ((latestCounts, expectedStatus) in cases) {
            val data =
                fixture.copy(
                    opening = fixture.opening.copy(statuses = sharedCounts),
                    buckets =
                        listOf(
                            fixture.buckets.first(),
                            lastBucket.copy(
                                values = lastBucket.values.copy(statuses = latestCounts)
                            ),
                        ),
                )
            compose.runOnUiThread {
                frame.value =
                    frame.value.copy(statistics = frame.value.statistics.copy(data = data))
            }
            val pixels = compose.onNodeWithTag(chartTag).captureToImage().toPixelMap()
            // The first segment spans a quarter of the plot. Its shared count of 30 is midway
            // between the extrema of 10 and 50, which the first bucket supplies in every case.
            assertEquals(
                "Top status for $latestCounts should be $expectedStatus",
                vocabularyBackground(expectedStatus, dark),
                pixels[pixels.width / 8, pixels.height / 2],
            )
        }
    }

    @Test
    fun visibleIdleLoadingUsesOneCutoffAndErrorNeedsExplicitRetry() {
        frame.value =
            frame.value.copy(
                storageBusy = true,
                statistics =
                    StatisticsState(
                        StatisticsTimeframe.LASTWEEK,
                        loading = false,
                        hiddenStatuses = emptyList(),
                        savingPreferences = false,
                    ),
            )
        render()
        compose.waitForIdle()
        assertTrue(events.isEmpty())
        compose.runOnUiThread { frame.value = frame.value.copy(storageBusy = false) }
        compose.waitForIdle()
        val requested = events.single() as Event.LoadStatistics
        compose.runOnUiThread { frame.value = frame.value.copy(storageBusy = true) }
        compose.runOnUiThread { frame.value = frame.value.copy(storageBusy = false) }
        compose.waitForIdle()
        assertEquals(requested, events.last())
        compose.runOnUiThread {
            frame.value =
                frame.value.copy(
                    statistics =
                        StatisticsState(
                            StatisticsTimeframe.LASTWEEK,
                            StatisticsQuery(StatisticsTimeframe.LASTWEEK, requested.asOfUnixMs),
                            false,
                            DocumentError.UNAVAILABLE,
                            hiddenStatuses = emptyList(),
                            savingPreferences = false,
                        )
                )
        }
        compose.onNodeWithTag("statistics_error").assertIsDisplayed()
        val count = events.size
        compose.mainClock.advanceTimeBy(1000)
        compose.waitForIdle()
        assertEquals(count, events.size)
        assertFalse(events.contains(Event.RetryStatistics))
        compose.onNodeWithText("Retry").performClick()
        assertEquals(Event.RetryStatistics, events.last())
        compose.runOnUiThread { frame.value = frame.value.copy(settingsOpen = true) }
        compose.onNodeWithTag("statistics_error").assertDoesNotExist()
        compose.waitForIdle()
        assertEquals(Event.RetryStatistics, events.last())
        compose.runOnUiThread { frame.value = frame.value.copy(settingsOpen = false) }
        compose.onNodeWithTag("statistics_error").assertIsDisplayed()
        assertEquals(requested, events.last())
        assertEquals(1, events.count { it == Event.RetryStatistics })
    }

    @Test
    fun dropdownDismissesOnOutsideTapAndWhenLoadingGuardDisablesIt() {
        render()
        compose.onNodeWithTag("statistics_timeframe").performTouchInput { click() }
        compose.onNodeWithTag("statistics_timeframe_ALLTIME").assertIsSelected()
        tapBelowPopup(compose.activity)
        compose.onNodeWithTag("statistics_timeframe_ALLTIME").assertDoesNotExist()
        compose.onNodeWithTag("statistics_timeframe").performClick()
        compose.runOnUiThread { frame.value = frame.value.copy(storageBusy = true) }
        compose.onNodeWithTag("statistics_timeframe_ALLTIME").assertDoesNotExist()
        compose.onNodeWithTag("statistics_timeframe").assertIsNotEnabled()
        compose.runOnUiThread {
            frame.value = frame.value.copy(statistics = frame.value.statistics.copy(loading = true))
        }
        compose.onNodeWithTag("statistics_timeframe").assertIsEnabled().performTouchInput {
            click()
        }
        compose.onNodeWithTag("statistics_timeframe_LASTMONTH").performTouchInput { click() }
        assertEquals(
            StatisticsTimeframe.LASTMONTH,
            (events.last() as Event.SetStatisticsTimeframe).timeframe,
        )
    }

    @Test
    fun settingsKeepTheOverview() {
        render()
        compose.onNodeWithTag("statistics_card_OCCURRENCES").assertIsDisplayed()
        compose.runOnUiThread { frame.value = frame.value.copy(settingsOpen = true) }
        compose.onNodeWithTag("statistics_chart_OCCURRENCES").assertDoesNotExist()
        compose.runOnUiThread { frame.value = frame.value.copy(settingsOpen = false) }
        compose.onNodeWithTag("statistics_card_OCCURRENCES").assertIsDisplayed()
        compose.onNodeWithText("View details").assertDoesNotExist()
    }
}

private fun statisticsView(
    timeframe: StatisticsTimeframe = StatisticsTimeframe.ALLTIME
): ViewModel {
    val data = statisticsFixture(timeframe)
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
                timeframe,
                StatisticsQuery(timeframe, data.endExclusiveUnixMs - 1),
                false,
                data = data,
                hiddenStatuses = emptyList(),
                savingPreferences = false,
            ),
        destination = Destination.STATISTICS,
        settingsOpen = false,
        documents = emptyList(),
        librarySort = LibrarySort.LASTREAD,
        storageBusy = false,
        backupStorageBusy = false,
        contentRoute = ContentRoute.MAIN,
        completionSavePending = false,
    )
}
