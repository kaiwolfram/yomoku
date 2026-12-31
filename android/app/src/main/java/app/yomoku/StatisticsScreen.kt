package app.yomoku

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import app.yomoku.shared.*

private val timeframeLabels =
    mapOf(
        StatisticsTimeframe.TODAY to R.string.statistics_today,
        StatisticsTimeframe.LASTWEEK to R.string.statistics_week,
        StatisticsTimeframe.LASTMONTH to R.string.statistics_month,
        StatisticsTimeframe.LASTQUARTER to R.string.statistics_quarter,
        StatisticsTimeframe.LASTYEAR to R.string.statistics_year,
        StatisticsTimeframe.ALLTIME to R.string.statistics_all_time,
    )

@Composable
internal fun StatisticsScreen(
    view: ViewModel,
    sessionKey: String,
    dispatch: (Event) -> Unit,
    modifier: Modifier = Modifier,
) {
    val state = view.statistics
    // Capture a new cutoff only when there is no retained query.
    val asOf =
        remember(sessionKey, state.query) { state.query?.asOfUnixMs ?: System.currentTimeMillis() }
    LaunchedEffect(sessionKey, view.storageBusy, state.query) {
        if (!view.storageBusy) dispatch(Event.LoadStatistics(asOf))
    }
    val data = state.data
    val scroll = rememberLazyListState()
    // The error has its own short list. Keep the chart list's index and offset for Retry.
    val errorScroll = remember(sessionKey) { LazyListState() }
    LazyColumn(
        modifier.fillMaxSize().testTag("statistics_scroll"),
        state = if (state.error == null) scroll else errorScroll,
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item(key = "header") {
            Column(Modifier.testTag("statistics_header")) {
                SelectionDropdown(
                    labels = timeframeLabels,
                    selection = state.timeframe,
                    label = stringResource(timeframeLabels.getValue(state.timeframe)),
                    tag = "statistics_timeframe",
                    outlined = true,
                    enabled = !view.storageBusy || state.loading,
                    onSelect = { timeframe ->
                        dispatch(
                            Event.SetStatisticsTimeframe(timeframe, System.currentTimeMillis())
                        )
                    },
                )
                val grouping =
                    state.timeframe.fixedGrouping()
                        ?: data?.takeIf { it.timeframe == state.timeframe }?.grouping
                // Reserve the caption line while an All time query is loading.
                Text(
                    grouping?.let { stringResource(it.label()) }.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        if (data == null && state.error == null)
            item(key = "loading") {
                Text(stringResource(R.string.statistics_loading))
            }
        if (state.error != null)
            item(key = "error") {
                Text(
                    stringResource(R.string.statistics_error),
                    modifier = Modifier.testTag("statistics_error"),
                )
                Button(onClick = { dispatch(Event.RetryStatistics) }, enabled = !view.storageBusy) {
                    Text(stringResource(R.string.retry))
                }
            }
        if (data != null && state.error == null) {
            val startLabel = statisticsEndpoint(data.startUnixMs, data.grouping)
            val endLabel = statisticsEndpoint(data.endExclusiveUnixMs - 1, data.grouping)
            item(key = "range") {
                Text(stringResource(R.string.statistics_range, startLabel, endLabel))
            }
            items(StatisticsChart.entries, key = { it.name }) { chart ->
                val hiddenStatuses =
                    if (chart == StatisticsChart.STATUSES) state.hiddenStatuses else emptyList()
                val dataset =
                    remember(data, chart, hiddenStatuses) {
                        StatisticsDataset(data, chart, hiddenStatuses)
                    }
                OutlinedCard(modifier = Modifier.testTag("statistics_card_${chart.name}")) {
                    Column(
                        Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        StatisticsPlot(dataset, chart, startLabel, endLabel) { status ->
                            dispatch(Event.ToggleStatisticsStatus(status))
                        }
                        dataset.dailyAverage?.let { average ->
                            Text(
                                stringResource(
                                    R.string.statistics_average,
                                    average.formatWordCount(),
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatisticsPlot(
    dataset: StatisticsDataset,
    chart: StatisticsChart,
    startLabel: String,
    endLabel: String,
    onToggleStatus: (VocabularyStatus) -> Unit,
) {
    val dark = isSystemInDarkTheme()
    val colors =
        when (chart) {
            StatisticsChart.OCCURRENCES -> listOf(MaterialTheme.colorScheme.primary)
            StatisticsChart.STATUSES ->
                VocabularyStatus.entries.map { status ->
                    if (status == VocabularyStatus.KNOWN)
                        Color(if (dark) 0xFF438A60 else 0xFF7CCB96)
                    else vocabularyBackground(status, dark)
                }
        }
    val title = stringResource(chart.title)
    val labels = chart.lines.map { stringResource(it) }
    val latestCounts = dataset.points.last().values
    val latestTotal =
        if (chart == StatisticsChart.STATUSES) latestCounts.sumOf { it.toDouble() } else 0.0
    val drawOrder =
        if (chart == StatisticsChart.STATUSES) {
            // Paint higher counts and earlier statuses last so they stay visible at overlaps.
            dataset.visibleLines.sortedWith(
                compareBy<Int> { latestCounts[it] }.thenByDescending { it }
            )
        } else dataset.visibleLines
    val description =
        title +
            ": " +
            dataset.visibleLines
                .map { index ->
                    "${labels[index]} ${dataset.points.first().values[index].formatWordCount()} → ${latestCounts[index].formatWordCount()}"
                }
                .joinToString(", ")
    val axis = MaterialTheme.colorScheme.outline
    val plotModifier =
        Modifier.fillMaxWidth().height(160.dp).testTag("statistics_chart_${chart.name}")
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Text(
            dataset.maximum?.formatWordCount().orEmpty(),
            style = MaterialTheme.typography.labelSmall,
        )
        if (drawOrder.isEmpty()) {
            Box(plotModifier, contentAlignment = Alignment.Center) {
                Text(
                    stringResource(R.string.statistics_select_status),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        } else {
            Canvas(plotModifier.semantics { contentDescription = description }) {
                val inset = 4.dp.toPx()
                val width = (size.width - 2 * inset).coerceAtLeast(0f)
                val height = (size.height - 2 * inset).coerceAtLeast(0f)
                drawLine(axis, Offset(inset, inset), Offset(inset, inset + height))
                drawLine(axis, Offset(inset, inset + height), Offset(inset + width, inset + height))
                drawOrder.forEach { line ->
                    val path = Path()
                    var previousY = inset + dataset.y(dataset.points.first().values[line]) * height
                    path.moveTo(inset, previousY)
                    dataset.points.drop(1).forEach { point ->
                        val x = inset + dataset.x(point) * width
                        val y = inset + dataset.y(point.values[line]) * height
                        path.lineTo(x, previousY)
                        path.lineTo(x, y)
                        previousY = y
                    }
                    drawPath(
                        path,
                        colors[line],
                        style = Stroke(width = 3.dp.toPx()),
                    )
                }
            }
        }
        Text(
            dataset.minimum?.formatWordCount().orEmpty(),
            style = MaterialTheme.typography.labelSmall,
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(startLabel, Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
            Text(
                endLabel,
                Modifier.weight(1f),
                textAlign = TextAlign.End,
                style = MaterialTheme.typography.labelSmall,
            )
        }
        Column {
            labels.forEachIndexed { index, label ->
                val count = latestCounts[index]
                val status =
                    if (chart == StatisticsChart.STATUSES) VocabularyStatus.entries[index] else null
                val visible = index in dataset.visibleLines
                val legend =
                    if (status != null) {
                        val percent =
                            if (latestTotal == 0.0) 0.0 else count.toDouble() / latestTotal * 100
                        stringResource(
                            R.string.statistics_status_legend,
                            label,
                            count.formatWordCount(),
                            percent,
                        )
                    } else "$label: ${count.formatWordCount()}"
                val rowModifier =
                    if (status == null) Modifier
                    else
                        Modifier.fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("statistics_status_${status.name}")
                            .toggleable(value = visible, role = Role.Checkbox) {
                                onToggleStatus(status)
                            }
                Row(
                    rowModifier,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Canvas(Modifier.size(24.dp, 16.dp)) {
                        drawLine(
                            if (visible) colors[index] else axis,
                            Offset(0f, size.height / 2),
                            Offset(size.width, size.height / 2),
                            strokeWidth = 3.dp.toPx(),
                        )
                    }
                    Text(
                        buildAnnotatedString {
                            append(legend)
                            if (status != null && !visible) {
                                val start = legend.indexOf(label)
                                addStyle(
                                    SpanStyle(textDecoration = TextDecoration.LineThrough),
                                    start,
                                    start + label.length,
                                )
                            }
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
}

private fun StatisticsTimeframe.fixedGrouping(): StatisticsGrouping? =
    when (this) {
        StatisticsTimeframe.TODAY -> StatisticsGrouping.HOURLY
        StatisticsTimeframe.LASTWEEK,
        StatisticsTimeframe.LASTMONTH -> StatisticsGrouping.DAILY
        StatisticsTimeframe.LASTQUARTER,
        StatisticsTimeframe.LASTYEAR -> StatisticsGrouping.WEEKLY
        StatisticsTimeframe.ALLTIME -> null
    }

private fun StatisticsGrouping.label(): Int =
    when (this) {
        StatisticsGrouping.HOURLY -> R.string.statistics_hourly
        StatisticsGrouping.DAILY -> R.string.statistics_daily
        StatisticsGrouping.WEEKLY -> R.string.statistics_weekly
        StatisticsGrouping.MONTHLY -> R.string.statistics_monthly
        StatisticsGrouping.QUARTERLY -> R.string.statistics_quarterly
        StatisticsGrouping.YEARLY -> R.string.statistics_yearly
    }
