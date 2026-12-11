package com.subtracks.data.wrapped

import java.time.Instant
import java.time.ZoneId

internal data class WrappedPlaysChart(
    val firstBucket: Int,
    val current: List<Int>,
    val previous: List<Int>?,
)

internal fun WrappedPeriod.previousYear(): WrappedPeriod? =
    when (this) {
        is WrappedPeriod.Month -> WrappedPeriod.Month(value.minusYears(1))
        is WrappedPeriod.Year -> WrappedPeriod.Year(value - 1)
        WrappedPeriod.AllTime -> null
    }

internal fun wrappedPlaysChart(
    period: WrappedPeriod,
    current: WrappedHistoryResult,
    previous: WrappedHistoryResult?,
    zone: ZoneId,
): WrappedPlaysChart {
    val comparison =
        previous?.takeIf {
            period != WrappedPeriod.AllTime &&
                (current.source == WrappedHistorySource.DEVICE) == (it.source == WrappedHistorySource.DEVICE)
        }
    val currentCounts = countPlays(period, current.plays, zone)
    val previousCounts = comparison?.let { countPlays(period, it.plays, zone) }
    val buckets =
        when (period) {
            is WrappedPeriod.Month -> {
                val previousDays = if (comparison != null) period.value.minusYears(1).lengthOfMonth() else 0
                1..maxOf(period.value.lengthOfMonth(), previousDays)
            }

            is WrappedPeriod.Year -> {
                1..12
            }

            WrappedPeriod.AllTime -> {
                (currentCounts.keys.minOrNull() ?: 0)..(currentCounts.keys.maxOrNull() ?: -1)
            }
        }
    return WrappedPlaysChart(
        firstBucket = buckets.first,
        current = buckets.map { currentCounts[it] ?: 0 },
        previous = previousCounts?.let { counts -> buckets.map { counts[it] ?: 0 } },
    )
}

private fun countPlays(
    period: WrappedPeriod,
    plays: List<WrappedPlay>,
    zone: ZoneId,
): Map<Int, Int> =
    plays
        .groupingBy { play ->
            val date = Instant.ofEpochSecond(play.playedAt).atZone(zone)
            when (period) {
                is WrappedPeriod.Month -> date.dayOfMonth
                is WrappedPeriod.Year -> date.monthValue
                WrappedPeriod.AllTime -> date.year
            }
        }.eachCount()
