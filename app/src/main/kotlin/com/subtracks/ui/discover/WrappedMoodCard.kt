package com.subtracks.ui.discover

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Celebration
import androidx.compose.material.icons.rounded.Mood
import androidx.compose.material.icons.rounded.MoodBad
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Spa
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.subtracks.R
import com.subtracks.data.audiomuse.QueueBuilderMood
import com.subtracks.data.wrapped.WrappedMoodProfile
import com.subtracks.data.wrapped.WrappedPeriod
import java.text.NumberFormat

@Composable
internal fun WrappedMoodCard(
    profile: WrappedMoodProfile,
    period: WrappedPeriod,
    buckets: IntRange,
) {
    val locale = LocalConfiguration.current.locales[0]
    val columns = if (LocalDensity.current.fontScale >= 1.5f) 3 else 6
    val low = (profile.scores.last().value - 0.02).coerceAtLeast(0.0)
    val high = (profile.scores.first().value + 0.01).coerceAtMost(1.0)
    val dominant =
        stringResource(
            profile.scores
                .first()
                .mood
                .title(),
        )
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                stringResource(R.string.wrapped_mood),
                Modifier.semantics { heading() },
                style = MaterialTheme.typography.labelLarge,
            )
            Text(stringResource(R.string.wrapped_mood_top, dominant), style = MaterialTheme.typography.headlineSmall)
            for ((mood, value) in profile.scores) {
                val name = stringResource(mood.title())
                val score = NumberFormat.getPercentInstance(locale).format(value)
                val description = stringResource(R.string.wrapped_mood_score, name, score)
                Row(
                    Modifier.clearAndSetSemantics { contentDescription = description },
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(name, Modifier.weight(0.4f), style = MaterialTheme.typography.labelMedium)
                    Box(Modifier.weight(0.6f)) {
                        Box(
                            Modifier
                                .fillMaxWidth(((value - low) / (high - low)).toFloat().coerceIn(0.04f, 1f))
                                .height(8.dp)
                                .background(mood.chartColor, CircleShape),
                        )
                    }
                }
            }
            Text(stringResource(R.string.wrapped_mood_standouts), style = MaterialTheme.typography.labelLarge)
            for (row in buckets.chunked(columns)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (bucket in row) {
                        val label = wrappedTimelineLabel(period, bucket, locale)
                        val mood = profile.standouts[bucket]
                        val title = stringResource(mood?.title() ?: R.string.wrapped_mood_too_few_plays)
                        val description = stringResource(R.string.wrapped_mood_score, label, title)
                        Column(
                            Modifier.weight(1f).clearAndSetSemantics { contentDescription = description },
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            if (mood == null) {
                                Text("–", style = MaterialTheme.typography.labelMedium)
                            } else {
                                Icon(mood.chartIcon, contentDescription = null, modifier = Modifier.size(18.dp), tint = mood.chartColor)
                            }
                            Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
            Text(
                pluralStringResource(R.plurals.wrapped_mood_coverage, profile.totalPlays, profile.scoredPlays, profile.totalPlays),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private val QueueBuilderMood.chartColor: Color
    get() =
        when (this) {
            QueueBuilderMood.HAPPY -> Color(0xFFE4A427)
            QueueBuilderMood.SAD -> Color(0xFF689FDF)
            QueueBuilderMood.RELAXED -> Color(0xFF47A87C)
            QueueBuilderMood.AGGRESSIVE -> Color(0xFFE16D65)
            QueueBuilderMood.PARTY -> Color(0xFFBC78D8)
            QueueBuilderMood.DANCEABLE -> Color(0xFF4CA6B3)
        }

private val QueueBuilderMood.chartIcon
    get() =
        when (this) {
            QueueBuilderMood.HAPPY -> Icons.Rounded.Mood
            QueueBuilderMood.SAD -> Icons.Rounded.MoodBad
            QueueBuilderMood.RELAXED -> Icons.Rounded.Spa
            QueueBuilderMood.AGGRESSIVE -> Icons.Rounded.Bolt
            QueueBuilderMood.PARTY -> Icons.Rounded.Celebration
            QueueBuilderMood.DANCEABLE -> Icons.Rounded.MusicNote
        }
