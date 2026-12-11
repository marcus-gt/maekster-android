package com.subtracks.data.wrapped

import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

internal data class WrappedArtistTimeline(
    val buckets: IntRange,
    val artists: List<WrappedArtistTrend>,
)

internal data class WrappedArtistTrend(
    val name: String,
    val ranks: Map<Int, Int>,
)

internal const val WRAPPED_ARTIST_RANK_LIMIT = 10

internal fun WrappedPeriod.timelineBucket(date: ZonedDateTime): Int =
    when (this) {
        is WrappedPeriod.Month -> (date.dayOfMonth - 1) / 7 + 1
        is WrappedPeriod.Year -> date.monthValue
        WrappedPeriod.AllTime -> date.year
    }

internal fun wrappedArtistTimeline(
    period: WrappedPeriod,
    plays: List<WrappedPlay>,
    zone: ZoneId,
): WrappedArtistTimeline {
    val names = mutableMapOf<String, String>()
    val totals = mutableMapOf<String, Long>()
    val byBucket = sortedMapOf<Int, MutableMap<String, Long>>()
    for (play in plays) {
        val date = Instant.ofEpochSecond(play.playedAt).atZone(zone)
        val bucket = period.timelineBucket(date)
        val id = play.artistId ?: "name:${play.artistName}"
        val duration = play.effectiveDurationMs
        names.putIfAbsent(id, play.artistName)
        totals[id] = totals.getOrDefault(id, 0L) + duration
        val bucketTotals = byBucket.getOrPut(bucket) { mutableMapOf() }
        bucketTotals[id] = bucketTotals.getOrDefault(id, 0L) + duration
    }

    val buckets =
        when (period) {
            is WrappedPeriod.Month -> 1..((period.value.lengthOfMonth() - 1) / 7 + 1)
            is WrappedPeriod.Year -> 1..12
            WrappedPeriod.AllTime -> if (byBucket.isEmpty()) IntRange.EMPTY else byBucket.firstKey()..byBucket.lastKey()
        }
    val byDuration = compareByDescending<Map.Entry<String, Long>> { it.value }.thenBy { it.key }
    val top = totals.entries.sortedWith(byDuration).take(5)
    val ranks = top.associate { it.key to mutableMapOf<Int, Int>() }
    for ((bucket, durations) in byBucket) {
        durations.entries.sortedWith(byDuration).take(WRAPPED_ARTIST_RANK_LIMIT).forEachIndexed { index, artist ->
            ranks[artist.key]?.put(bucket, index + 1)
        }
    }
    return WrappedArtistTimeline(
        buckets,
        top.map { WrappedArtistTrend(names.getValue(it.key), ranks.getValue(it.key)) },
    )
}
