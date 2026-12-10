package com.subtracks.ui.discover

import androidx.annotation.StringRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.subtracks.R
import com.subtracks.data.wrapped.WrappedRank
import com.subtracks.data.wrapped.WrappedRecap
import java.text.NumberFormat

private val secondaryStoryText = Color.White.copy(alpha = 0.8f)

@Composable
internal fun WrappedMinutesCounter(
    total: Long,
    active: Boolean,
) {
    val current = animatedWrappedCount(total, active)
    val finalText = stringResource(R.string.wrapped_total_minutes, total)
    Text(
        stringResource(R.string.wrapped_total_minutes, current),
        Modifier.fillMaxWidth().clearAndSetSemantics { text = AnnotatedString(finalText) },
        style = MaterialTheme.typography.displayLarge,
        autoSize = TextAutoSize.StepBased(minFontSize = 28.sp, maxFontSize = 64.sp),
        fontWeight = FontWeight.Black,
        color = Color.White,
        maxLines = 1,
    )
}

@Composable
private fun animatedWrappedCount(
    total: Long,
    active: Boolean,
): Long {
    val progress = remember(total, active) { Animatable(0f) }
    LaunchedEffect(progress) {
        if (active) progress.animateTo(1f, tween(1_200, easing = FastOutSlowInEasing))
    }
    return if (!active || progress.value == 1f) total else (total * progress.value.toDouble()).toLong()
}

@Composable
internal fun StoryMinutes(
    recap: WrappedRecap,
    active: Boolean,
) {
    val minutes = recap.listenedMs / 60_000
    val hours = (minutes / 60).toInt()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        StoryLabel(R.string.wrapped_minutes_listened)
        Text(
            stringResource(R.string.wrapped_story_minutes_intro),
            style = MaterialTheme.typography.headlineSmall,
            color = secondaryStoryText,
        )
        WrappedMinutesCounter(minutes, active)
        Text(stringResource(R.string.wrapped_story_minutes_unit), style = MaterialTheme.typography.titleLarge, color = secondaryStoryText)
        if (hours > 0) {
            Text(
                pluralStringResource(R.plurals.wrapped_story_hours, hours, hours),
                style = MaterialTheme.typography.bodyLarge,
                color = secondaryStoryText,
            )
        }
    }
}

@Composable
internal fun StoryGenre(recap: WrappedRecap) {
    StoryLabel(R.string.wrapped_story_sound, Modifier.fillMaxWidth())
    val leading = recap.topGenres.firstOrNull()
    if (leading == null) {
        Text(stringResource(R.string.wrapped_no_genre), color = Color.White)
        return
    }
    val locale = LocalConfiguration.current.locales[0]
    val percentages = remember(locale) { NumberFormat.getPercentInstance(locale) }
    Column(Modifier.fillMaxWidth().padding(vertical = 20.dp)) {
        Text(stringResource(R.string.wrapped_story_genre_intro), style = MaterialTheme.typography.titleLarge, color = secondaryStoryText)
        Text(
            leading.name,
            Modifier.semantics { heading() },
            style = MaterialTheme.typography.displayLarge,
            fontWeight = FontWeight.Black,
            color = Color.White,
        )
        Text(
            stringResource(R.string.wrapped_story_genre_share, percentages.format(leading.share)),
            style = MaterialTheme.typography.titleMedium,
            color = secondaryStoryText,
        )
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        recap.topGenres.drop(1).forEachIndexed { index, genre ->
            Column(
                Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    RankNumber(index + 2)
                    Text(genre.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = Color.White)
                    Text(percentages.format(genre.share), style = MaterialTheme.typography.bodyMedium, color = secondaryStoryText)
                }
                Box(
                    Modifier
                        .padding(start = 32.dp)
                        .fillMaxWidth((genre.share / leading.share).toFloat())
                        .height(5.dp)
                        .background(secondaryStoryText, CircleShape),
                )
            }
        }
    }
}

@Composable
internal fun StoryDiscoveries(
    recap: WrappedRecap,
    active: Boolean,
) {
    StoryLabel(R.string.wrapped_discoveries, Modifier.fillMaxWidth())
    Text(
        stringResource(R.string.wrapped_story_discoveries_intro),
        Modifier.fillMaxWidth().padding(vertical = 20.dp),
        style = MaterialTheme.typography.headlineMedium,
        color = secondaryStoryText,
    )
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        DiscoveryCount(recap.uniqueTracks, R.string.wrapped_story_different_songs, active)
        DiscoveryCount(recap.uniqueArtists, R.string.wrapped_story_different_artists, active)
        DiscoveryCount(recap.uniqueAlbums, R.string.wrapped_story_different_albums, active)
    }
}

@Composable
private fun DiscoveryCount(
    count: Int,
    @StringRes label: Int,
    active: Boolean,
) {
    val current = animatedWrappedCount(count.toLong(), active)
    val finalText = stringResource(R.string.wrapped_total_minutes, count)
    val labelText = stringResource(label)
    Row(
        Modifier.fillMaxWidth().clearAndSetSemantics { text = AnnotatedString("$finalText $labelText") },
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            stringResource(R.string.wrapped_total_minutes, current),
            Modifier.alignByBaseline(),
            style = MaterialTheme.typography.displayMedium,
            fontWeight = FontWeight.Black,
            color = Color.White,
        )
        Text(
            labelText,
            Modifier.weight(1f).alignByBaseline(),
            style = MaterialTheme.typography.titleLarge,
            color = secondaryStoryText,
        )
    }
}

@Composable
internal fun StoryClosing(
    year: Int,
    recap: WrappedRecap,
) {
    Column(
        Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(painterResource(R.drawable.ic_maekster_mark), null, Modifier.size(64.dp, 34.dp), tint = Color.White)
        Text(
            stringResource(R.string.wrapped_story_summary, year.toString()),
            Modifier.semantics { heading() },
            style = MaterialTheme.typography.headlineLarge,
            fontWeight = FontWeight.Black,
            textAlign = TextAlign.Center,
            color = Color.White,
        )
    }
    Row(
        Modifier.fillMaxWidth().padding(vertical = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        ClosingRanking(R.string.wrapped_top_artists, recap.topArtists, Modifier.weight(1f))
        ClosingRanking(R.string.wrapped_story_top_songs, recap.topTracks, Modifier.weight(1f))
    }
    val minutes = recap.listenedMs / 60_000
    val duration =
        if (minutes < 60) {
            stringResource(R.string.wrapped_minutes, minutes)
        } else {
            stringResource(R.string.wrapped_story_duration, minutes / 60, minutes % 60)
        }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ClosingStat(duration, stringResource(R.string.wrapped_story_listened), Modifier.weight(1f))
        ClosingStat(
            stringResource(R.string.wrapped_total_minutes, recap.playCount),
            pluralStringResource(R.plurals.wrapped_story_play_unit, recap.playCount),
            Modifier.weight(1f),
        )
        ClosingStat(
            recap.dominantGenre ?: stringResource(R.string.wrapped_story_no_stat),
            stringResource(R.string.wrapped_share_top_genre),
            Modifier.weight(1f),
        )
    }
}

@Composable
private fun ClosingRanking(
    @StringRes title: Int,
    ranks: List<WrappedRank>,
    modifier: Modifier,
) {
    if (ranks.isEmpty()) return
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        StoryLabel(title)
        ranks.take(5).forEachIndexed { index, entry ->
            Row(
                Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RankNumber(index + 1)
                Text(
                    entry.title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ClosingStat(
    value: String,
    label: String,
    modifier: Modifier,
) {
    Column(
        modifier
            .background(Color.White.copy(alpha = 0.16f), RoundedCornerShape(14.dp))
            .padding(horizontal = 6.dp, vertical = 12.dp)
            .semantics(mergeDescendants = true) {},
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            value,
            style = MaterialTheme.typography.titleLarge,
            autoSize = TextAutoSize.StepBased(minFontSize = 12.sp, maxFontSize = 22.sp),
            fontWeight = FontWeight.Black,
            color = Color.White,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(label, style = MaterialTheme.typography.labelMedium, color = secondaryStoryText, textAlign = TextAlign.Center)
    }
}

@Composable
private fun RankNumber(rank: Int) {
    Text(
        rank.toString(),
        Modifier.width(24.dp),
        style = MaterialTheme.typography.labelLarge,
        color = secondaryStoryText,
    )
}

@Composable
internal fun StoryLabel(
    @StringRes title: Int,
    modifier: Modifier = Modifier,
) {
    Text(
        stringResource(title).uppercase(LocalConfiguration.current.locales[0]),
        modifier.semantics { heading() },
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.Bold,
        letterSpacing = 1.5.sp,
        color = secondaryStoryText,
    )
}
