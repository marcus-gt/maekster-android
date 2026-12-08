package com.subtracks.ui.discover

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.subtracks.R
import com.subtracks.data.wrapped.WrappedPeriod
import com.subtracks.data.wrapped.WrappedPlaysChart
import java.text.NumberFormat
import java.time.Month
import java.time.format.TextStyle

@Composable
internal fun WrappedPlaysCard(
    chart: WrappedPlaysChart,
    period: WrappedPeriod,
) {
    val locale = LocalConfiguration.current.locales[0]
    val year =
        when (period) {
            is WrappedPeriod.Month -> period.value.year
            is WrappedPeriod.Year -> period.value
            WrappedPeriod.AllTime -> null
        }
    val currentTotal = chart.current.sum()
    val previousTotal = chart.previous?.sum()
    val plays = pluralStringResource(R.plurals.wrapped_plays, currentTotal, currentTotal)
    val headline =
        when {
            previousTotal == null || year == null -> {
                plays
            }

            previousTotal == 0 -> {
                stringResource(R.string.wrapped_plays_no_previous, plays, year - 1)
            }

            else -> {
                val change = (currentTotal - previousTotal).toDouble() / previousTotal
                val percent = NumberFormat.getPercentInstance(locale).format(change)
                stringResource(R.string.wrapped_plays_change, if (change > 0) "+$percent" else percent, year - 1)
            }
        }
    val currentColor = MaterialTheme.colorScheme.primary
    val previousColor = MaterialTheme.colorScheme.onSurfaceVariant

    Surface(
        modifier = Modifier.fillMaxWidth().heightIn(min = 246.dp),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(
            Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                stringResource(R.string.wrapped_plays_chart),
                Modifier.semantics { heading() },
                style = MaterialTheme.typography.labelLarge,
            )
            Text(headline, style = MaterialTheme.typography.headlineSmall)
            Canvas(Modifier.fillMaxWidth().height(92.dp)) {
                val peak = maxOf(1, chart.current.maxOrNull() ?: 0, chart.previous?.maxOrNull() ?: 0)
                val bucketWidth = size.width / chart.current.size
                val chartHeight = size.height - 2.dp.toPx()

                fun y(count: Int) = chartHeight * (1f - count.toFloat() / peak)
                chart.current.forEachIndexed { index, count ->
                    val top = y(count)
                    drawRect(
                        currentColor,
                        topLeft = Offset(bucketWidth * (index + 0.15f), top),
                        size = Size(bucketWidth * 0.7f, chartHeight - top),
                    )
                }
                chart.previous?.let { counts ->
                    val path = Path()
                    counts.forEachIndexed { index, count ->
                        val x = bucketWidth * (index + 0.5f)
                        if (index == 0) path.moveTo(x, y(count)) else path.lineTo(x, y(count))
                    }
                    drawPath(
                        path,
                        previousColor,
                        style =
                            Stroke(
                                width = 2.dp.toPx(),
                                pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 3.dp.toPx())),
                            ),
                    )
                }
            }
            val stride = (chart.current.size / 6).coerceAtLeast(1)
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                chart.current.indices.step(stride).forEach { index ->
                    val bucket = chart.firstBucket + index
                    val label =
                        if (period is WrappedPeriod.Year) {
                            Month.of(bucket).getDisplayName(TextStyle.SHORT_STANDALONE, locale)
                        } else {
                            bucket.toString()
                        }
                    val labelWidth = minOf(32.dp, maxWidth)
                    val center = maxWidth * ((index + 0.5f) / chart.current.size)
                    val x = (center - labelWidth / 2).coerceIn(0.dp, maxWidth - labelWidth)
                    Text(
                        label,
                        Modifier.absoluteOffset(x = x).width(labelWidth),
                        color = previousColor,
                        style = MaterialTheme.typography.labelSmall,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                    )
                }
            }
            if (previousTotal != null && year != null) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        stringResource(R.string.wrapped_plays_legend, year, plays),
                        color = currentColor,
                        style = MaterialTheme.typography.labelMedium,
                    )
                    Text(
                        stringResource(
                            R.string.wrapped_plays_legend,
                            year - 1,
                            pluralStringResource(R.plurals.wrapped_plays, previousTotal, previousTotal),
                        ),
                        color = previousColor,
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
    }
}
