package com.subtracks.data.wrapped

import com.subtracks.data.audiomuse.AudioMuseMoodScores
import com.subtracks.data.audiomuse.QueueBuilderMood
import java.time.Instant
import java.time.ZoneId

internal data class WrappedMoodProfile(
    val scores: List<WrappedMoodScore>,
    val standouts: Map<Int, QueueBuilderMood>,
    val scoredPlays: Int,
    val totalPlays: Int,
)

internal data class WrappedMoodScore(
    val mood: QueueBuilderMood,
    val value: Double,
)

internal fun wrappedMoodProfile(
    period: WrappedPeriod,
    plays: List<WrappedPlay>,
    scores: Map<String, AudioMuseMoodScores>,
    zone: ZoneId,
): WrappedMoodProfile? {
    val knownScores =
        scores.mapValues { (_, track) ->
            QueueBuilderMood.entries.mapNotNull { mood ->
                track.values[mood.wireName]?.let { WrappedMoodScore(mood, it) }
            }
        }
    val overall = MoodMeans()
    val intervals = mutableMapOf<Int, MoodMeans>()
    for (play in plays) {
        val track = knownScores[play.trackId].orEmpty()
        if (track.isEmpty()) continue
        val bucket = period.timelineBucket(Instant.ofEpochSecond(play.playedAt).atZone(zone))
        overall.add(track)
        intervals.getOrPut(bucket, ::MoodMeans).add(track)
    }
    if (overall.playCount == 0) return null

    val averages = overall.scores().sortedByDescending { it.value }
    val byMood = averages.associate { it.mood to it.value }
    val standouts =
        intervals
            .filterValues { it.playCount >= 5 }
            .mapValues { (_, interval) ->
                interval.scores().maxBy { it.value - byMood.getValue(it.mood) }.mood
            }
    return WrappedMoodProfile(averages, standouts, overall.playCount, plays.size)
}

internal fun wrappedMoodTrackIds(plays: List<WrappedPlay>): List<String> =
    plays
        .asSequence()
        .map { it.trackId }
        .filter { it.isNotBlank() && !it.startsWith("lb:track:") }
        .groupingBy { it }
        .eachCount()
        .entries
        .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
        .take(300)
        .map { it.key }

private class MoodMeans {
    private val sums = DoubleArray(QueueBuilderMood.entries.size)
    private val counts = IntArray(sums.size)
    var playCount = 0
        private set

    fun add(scores: List<WrappedMoodScore>) {
        playCount++
        for ((mood, value) in scores) {
            sums[mood.ordinal] += value
            counts[mood.ordinal]++
        }
    }

    fun scores(): List<WrappedMoodScore> =
        QueueBuilderMood.entries.mapNotNull { mood ->
            val index = mood.ordinal
            counts[index].takeIf { it > 0 }?.let { WrappedMoodScore(mood, sums[index] / it) }
        }
}
