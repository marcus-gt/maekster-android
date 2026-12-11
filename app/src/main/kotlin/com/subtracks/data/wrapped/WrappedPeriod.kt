package com.subtracks.data.wrapped

import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

sealed interface WrappedPeriod {
    data class Month(
        val value: YearMonth,
    ) : WrappedPeriod

    data class Year(
        val value: Int,
    ) : WrappedPeriod

    data object AllTime : WrappedPeriod

    fun bounds(
        today: LocalDate,
        zone: ZoneId,
    ): WrappedBounds {
        val (start, end) =
            when (this) {
                is Month -> value.atDay(1) to value.plusMonths(1).atDay(1)
                is Year -> LocalDate.of(value, 1, 1) to LocalDate.of(value + 1, 1, 1)
                AllTime -> null to today.plusDays(1)
            }
        return WrappedBounds(
            from = start?.atStartOfDay(zone)?.toEpochSecond() ?: 0,
            until = end.atStartOfDay(zone).toEpochSecond(),
            streakEnd = if (start != null && (today < start || today >= end)) end.minusDays(1) else today,
        )
    }
}

data class WrappedBounds(
    val from: Long,
    val until: Long,
    val streakEnd: LocalDate,
)
