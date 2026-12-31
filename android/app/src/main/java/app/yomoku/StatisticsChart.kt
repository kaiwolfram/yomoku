package app.yomoku

import app.yomoku.shared.StatisticsBuckets
import app.yomoku.shared.StatisticsGrouping
import app.yomoku.shared.StatisticsTimeframe
import app.yomoku.shared.StatisticsValues
import app.yomoku.shared.VocabularyStatus
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class StatisticsChart(val title: Int, val lines: List<Int>) {
    OCCURRENCES(R.string.statistics_occurrences, listOf(R.string.statistics_occurrences)),
    STATUSES(
        R.string.statistics_statuses,
        listOf(
            R.string.status_new,
            R.string.status_learning,
            R.string.status_familiar,
            R.string.status_known,
            R.string.status_ignored,
        ),
    );

    fun values(value: StatisticsValues): List<ULong> =
        when (this) {
            OCCURRENCES -> listOf(value.reading.japaneseOccurrences)
            STATUSES ->
                value.statuses.let {
                    listOf(it.new, it.learning, it.familiar, it.known, it.ignored)
                }
        }
}

internal data class StatisticsPoint(val unixMs: Long, val values: List<ULong>)

/** Preserve exact unsigned lifetime values; convert only relative drawing distances. */
internal class StatisticsDataset(
    data: StatisticsBuckets,
    chart: StatisticsChart,
    hiddenStatuses: List<VocabularyStatus> = emptyList(),
) {
    val points =
        listOf(StatisticsPoint(data.startUnixMs, chart.values(data.opening))) +
            data.buckets.map { StatisticsPoint(it.endExclusiveUnixMs, chart.values(it.values)) }
    val dailyAverage = if (chart == StatisticsChart.OCCURRENCES) data.averageWordsPerDay() else null
    val visibleLines =
        when (chart) {
            StatisticsChart.OCCURRENCES -> listOf(0)
            StatisticsChart.STATUSES ->
                VocabularyStatus.entries.indices.filter {
                    VocabularyStatus.entries[it] !in hiddenStatuses
                }
        }
    val minimum = visibleLines.minOfOrNull { line -> points.minOf { it.values[line] } }
    val maximum = visibleLines.maxOfOrNull { line -> points.maxOf { it.values[line] } }

    fun x(point: StatisticsPoint): Float {
        val span = points.last().unixMs - points.first().unixMs
        return if (span == 0L) 0f
        else ((point.unixMs - points.first().unixMs).toDouble() / span.toDouble()).toFloat()
    }

    fun y(value: ULong): Float {
        val minimum = minimum ?: return 0.5f
        val maximum = checkNotNull(maximum)
        return if (maximum == minimum) 0.5f
        else (1.0 - (value - minimum).toDouble() / (maximum - minimum).toDouble()).toFloat()
    }
}

private const val DAY_MS = 86_400_000L

private fun StatisticsBuckets.averageWordsPerDay(): ULong? {
    val cutoff = endExclusiveUnixMs - 1
    if (cutoff - startUnixMs < DAY_MS) return null
    // Last 24h is a rolling day. Other ranges count all UTC dates, including idle days.
    val days =
        if (timeframe == StatisticsTimeframe.TODAY) 1UL
        else (cutoff / DAY_MS - startUnixMs / DAY_MS + 1).toULong()
    val words =
        buckets.last().values.reading.japaneseOccurrences - opening.reading.japaneseOccurrences
    // Round half up without adding to a potentially maximal lifetime count.
    return words / days + if (words % days * 2UL >= days) 1UL else 0UL
}

internal fun statisticsDate(unixMs: Long): String =
    Instant.ofEpochMilli(unixMs).atOffset(ZoneOffset.UTC).toLocalDate().toString()

private val utcDateAndTime =
    DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm", Locale.ROOT).withZone(ZoneOffset.UTC)

internal fun statisticsEndpoint(unixMs: Long, grouping: StatisticsGrouping): String =
    if (grouping == StatisticsGrouping.HOURLY) utcDateAndTime.format(Instant.ofEpochMilli(unixMs))
    else statisticsDate(unixMs)
