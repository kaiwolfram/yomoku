package app.yomoku

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.yomoku.shared.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StatisticsDatasetTest {
    @Test
    fun allTimeframesPreserveOpeningLifetimeValuesAndEveryLine() {
        StatisticsTimeframe.entries.forEach { timeframe ->
            val data = statisticsFixture(timeframe)
            val occurrences = StatisticsDataset(data, StatisticsChart.OCCURRENCES)
            assertEquals(
                listOf(85_000UL, 90_000UL, 100_000UL),
                occurrences.points.map { it.values.single() },
            )
            assertEquals(85_000UL, occurrences.minimum)
            assertEquals(100_000UL, occurrences.maximum)
            assertEquals(listOf(0f, 0.25f, 1f), occurrences.points.map { occurrences.x(it) })
            assertEquals(1f, occurrences.y(85_000UL))
            assertEquals(0f, occurrences.y(100_000UL))
            val statuses = StatisticsDataset(data, StatisticsChart.STATUSES)
            assertEquals(listOf(10UL, 20UL, 30UL, 40UL, 50UL), statuses.points.first().values)
            assertEquals(listOf(30UL, 0UL, 20UL, 60UL, 40UL), statuses.points.last().values)
            assertEquals(0UL, statuses.minimum)
            assertEquals(60UL, statuses.maximum)
            // Displaying charts never changes the transport's hidden completed time.
        }
    }

    @Test
    fun dailyAverageUsesTheIntervalDeltaAndIncludesIdleAndPartialDates() {
        val day = 86_400_000L
        fun average(timeframe: StatisticsTimeframe, elapsed: Long, words: ULong): ULong? {
            val fixture = statisticsFixture(timeframe)
            val end = elapsed + 1
            val opening =
                fixture.opening.copy(reading = LifetimeReadingTotals(ULong.MAX_VALUE - words))
            val closing = opening.copy(reading = LifetimeReadingTotals(ULong.MAX_VALUE))
            val data =
                fixture.copy(
                    startUnixMs = 0,
                    endExclusiveUnixMs = end,
                    opening = opening,
                    buckets = listOf(StatisticsBucket(0, end, closing)),
                )
            assertNull(StatisticsDataset(data, StatisticsChart.STATUSES).dailyAverage)
            return StatisticsDataset(data, StatisticsChart.OCCURRENCES).dailyAverage
        }
        assertNull(average(StatisticsTimeframe.ALLTIME, day - 1, 23UL))
        assertEquals(ULong.MAX_VALUE, average(StatisticsTimeframe.TODAY, day, ULong.MAX_VALUE))
        assertEquals(3UL, average(StatisticsTimeframe.LASTWEEK, 6 * day + day / 2, 20UL))
        assertEquals(0UL, average(StatisticsTimeframe.LASTMONTH, 31 * day, 0UL))
        assertEquals(2UL, average(StatisticsTimeframe.ALLTIME, day, 3UL))
        assertEquals(1UL, average(StatisticsTimeframe.LASTYEAR, 365 * day, 367UL))
    }

    @Test
    fun unsignedExtremesRemainExactAndSmallDistancesDoNotCollapse() {
        val fixture = statisticsFixture()
        val data =
            fixture.copy(
                opening =
                    fixture.opening.copy(reading = LifetimeReadingTotals(ULong.MAX_VALUE - 2UL)),
                buckets =
                    fixture.buckets.mapIndexed { index, bucket ->
                        bucket.copy(
                            values =
                                bucket.values.copy(
                                    reading =
                                        LifetimeReadingTotals(
                                            ULong.MAX_VALUE - 1UL + index.toULong()
                                        )
                                )
                        )
                    },
            )
        val chart = StatisticsDataset(data, StatisticsChart.OCCURRENCES)
        assertEquals(ULong.MAX_VALUE, chart.maximum)
        assertEquals(listOf(1f, 0.5f, 0f), chart.points.map { chart.y(it.values.single()) })
    }

    @Test
    fun emptyAndConstantLinesHaveFiniteCoordinatesAndUtcDates() {
        val fixture = statisticsFixture()
        val zero =
            StatisticsValues(
                LifetimeReadingTotals(0UL),
                WordStatusCounts(0UL, 0UL, 0UL, 0UL, 0UL),
            )
        val data =
            fixture.copy(opening = zero, buckets = fixture.buckets.map { it.copy(values = zero) })
        StatisticsChart.entries.forEach { chart ->
            val dataset = StatisticsDataset(data, chart)
            dataset.points.forEach { point ->
                assertTrue(dataset.x(point).isFinite())
                point.values.forEach { assertEquals(0.5f, dataset.y(it)) }
            }
        }
        assertEquals("1970-01-01", statisticsDate(0))
        assertEquals("1970-01-01", statisticsDate(86_399_999))
        assertEquals("1970-01-02", statisticsDate(86_400_000))
    }

    @Test
    fun statusBoundsUseOnlyVisibleLinesAcrossTheWholeInterval() {
        val data = statisticsFixture()
        val filtered =
            StatisticsDataset(
                data,
                StatisticsChart.STATUSES,
                listOf(VocabularyStatus.LEARNING, VocabularyStatus.KNOWN),
            )
        assertEquals(listOf(0, 2, 4), filtered.visibleLines)
        assertEquals(10UL, filtered.minimum)
        assertEquals(50UL, filtered.maximum)
        assertEquals(0f, filtered.y(50UL))
        assertEquals(1f, filtered.y(10UL))

        val empty = StatisticsDataset(data, StatisticsChart.STATUSES, VocabularyStatus.entries)
        assertTrue(empty.visibleLines.isEmpty())
        assertNull(empty.minimum)
        assertNull(empty.maximum)

        val occurrences =
            StatisticsDataset(data, StatisticsChart.OCCURRENCES, VocabularyStatus.entries)
        assertEquals(85_000UL, occurrences.minimum)
        assertEquals(100_000UL, occurrences.maximum)
    }
}

internal fun statisticsFixture(
    timeframe: StatisticsTimeframe = StatisticsTimeframe.ALLTIME
): StatisticsBuckets {
    val start = 1_700_000_000_000L
    val opening =
        StatisticsValues(
            LifetimeReadingTotals(85_000UL),
            WordStatusCounts(10UL, 20UL, 30UL, 40UL, 50UL),
        )
    return StatisticsBuckets(
        timeframe,
        when (timeframe) {
            StatisticsTimeframe.ALLTIME,
            StatisticsTimeframe.TODAY -> StatisticsGrouping.HOURLY
            StatisticsTimeframe.LASTWEEK,
            StatisticsTimeframe.LASTMONTH -> StatisticsGrouping.DAILY
            StatisticsTimeframe.LASTQUARTER,
            StatisticsTimeframe.LASTYEAR -> StatisticsGrouping.WEEKLY
        },
        start,
        start + 4000,
        opening,
        listOf(
            StatisticsBucket(
                start,
                start + 1000,
                StatisticsValues(
                    LifetimeReadingTotals(90_000UL),
                    WordStatusCounts(20UL, 10UL, 30UL, 50UL, 40UL),
                ),
            ),
            StatisticsBucket(
                start + 1000,
                start + 4000,
                StatisticsValues(
                    LifetimeReadingTotals(100_000UL),
                    WordStatusCounts(30UL, 0UL, 20UL, 60UL, 40UL),
                ),
            ),
        ),
    )
}
