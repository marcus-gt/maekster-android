package com.subtracks.ui.discover

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.subtracks.R
import com.subtracks.data.wrapped.WRAPPED_ARTIST_RANK_LIMIT
import com.subtracks.data.wrapped.WrappedArtistTimeline
import com.subtracks.data.wrapped.WrappedPeriod
import java.time.Month
import java.time.format.TextStyle
import java.util.Locale

private val artistLinesOnDark =
    listOf(Color(0xFF8DC6FF), Color(0xFF83D8AB), Color(0xFFFFAC73), Color(0xFFD9ADFF), Color(0xFFFF94B2))
private val artistLinesOnLight =
    listOf(Color(0xFF005EB3), Color(0xFF18734B), Color(0xFFA64B00), Color(0xFF7637A0), Color(0xFFAB305A))
private val rankTicks = listOf(1, 5, WRAPPED_ARTIST_RANK_LIMIT)

internal fun wrappedTimelineLabel(
    period: WrappedPeriod,
    bucket: Int,
    locale: Locale,
): String =
    when (period) {
        is WrappedPeriod.Month -> {
            val first = (bucket - 1) * 7 + 1
            "$first–${minOf(first + 6, period.value.lengthOfMonth())}"
        }

        is WrappedPeriod.Year -> {
            Month.of(bucket).getDisplayName(TextStyle.SHORT_STANDALONE, locale)
        }

        WrappedPeriod.AllTime -> {
            bucket.toString()
        }
    }

@Composable
internal fun WrappedArtistTimelineCard(
    timeline: WrappedArtistTimeline,
    period: WrappedPeriod,
) {
    val locale = LocalConfiguration.current.locales[0]
    val surface = MaterialTheme.colorScheme.surfaceContainer
    val lineColors = if (surface.luminance() < 0.5f) artistLinesOnDark else artistLinesOnLight
    val labels = timeline.buckets.map { wrappedTimelineLabel(period, it, locale) }

    Surface(
        modifier = Modifier.fillMaxWidth().heightIn(min = 246.dp),
        shape = RoundedCornerShape(24.dp),
        color = surface,
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                stringResource(R.string.wrapped_artist_timeline),
                Modifier.semantics { heading() },
                style = MaterialTheme.typography.labelLarge,
            )
            Text(
                stringResource(R.string.wrapped_artist_timeline_leader, timeline.artists.first().name),
                style = MaterialTheme.typography.headlineSmall,
            )
            ArtistRankPlot(timeline, labels, lineColors)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                timeline.artists.forEachIndexed { index, artist ->
                    val ranks =
                        artist.ranks.entries
                            .map { (bucket, rank) ->
                                stringResource(R.string.wrapped_artist_timeline_rank_at, labels[bucket - timeline.buckets.first], rank)
                            }.joinToString(". ")
                            .ifEmpty { stringResource(R.string.wrapped_artist_timeline_unranked) }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Box(Modifier.size(7.dp).background(lineColors[index], CircleShape))
                        Text(
                            artist.name,
                            Modifier.semantics { contentDescription = "${artist.name}. $ranks" },
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

private fun rankFraction(rank: Int) = (rank - 1).toFloat() / (WRAPPED_ARTIST_RANK_LIMIT - 1)

@Composable
private fun ArtistRankPlot(
    timeline: WrappedArtistTimeline,
    labels: List<String>,
    lineColors: List<Color>,
) {
    val axisColor = MaterialTheme.colorScheme.onSurfaceVariant
    val gridColor = MaterialTheme.colorScheme.outlineVariant
    Row(Modifier.fillMaxWidth().height(110.dp)) {
        BoxWithConstraints(Modifier.width(36.dp).fillMaxHeight()) {
            for (rank in rankTicks) {
                Text(
                    stringResource(R.string.wrapped_artist_timeline_rank, rank),
                    Modifier.absoluteOffset(y = (maxHeight - 18.dp) * rankFraction(rank)),
                    style = MaterialTheme.typography.labelSmall,
                    color = axisColor,
                    maxLines = 1,
                )
            }
        }
        Canvas(Modifier.weight(1f).fillMaxHeight()) {
            val padding = 9.dp.toPx()
            val height = size.height - padding * 2
            val bucketWidth = size.width / labels.size
            for (rank in rankTicks) {
                val y = padding + height * rankFraction(rank)
                drawLine(gridColor, Offset(0f, y), Offset(size.width, y))
            }
            timeline.artists.forEachIndexed { index, artist ->
                val color = lineColors[index]
                var previous: Offset? = null
                for ((bucket, rank) in artist.ranks) {
                    val x = (bucket - timeline.buckets.first + 0.5f) * bucketWidth
                    val point = Offset(x, padding + height * rankFraction(rank))
                    previous?.let { drawLine(color, it, point, strokeWidth = 2.dp.toPx()) }
                    drawCircle(color, radius = 3.dp.toPx(), center = point)
                    previous = point
                }
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(start = 36.dp)) {
        val stride = ((labels.size + 5) / 6).coerceAtLeast(1)
        val width = minOf(44.dp, maxWidth)
        for (index in labels.indices.step(stride)) {
            val center = maxWidth * ((index + 0.5f) / labels.size)
            Text(
                labels[index],
                Modifier.absoluteOffset(x = (center - width / 2).coerceIn(0.dp, maxWidth - width)).width(width),
                style = MaterialTheme.typography.labelSmall,
                color = axisColor,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
