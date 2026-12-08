package com.subtracks.data.wrapped

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId

class WrappedPlaysChartTest {
    private val zone = ZoneId.of("America/Los_Angeles")

    @Test
    fun alignsCalendarDaysAndPreservesLeapDayFromThePriorYear() {
        val period = WrappedPeriod.Month(YearMonth.of(2025, 2))
        val current = history(WrappedHistorySource.LISTENBRAINZ, "2025-02-02T01:00:00Z", "2025-02-28T22:00:00Z")
        val previous = history(WrappedHistorySource.LISTENBRAINZ_CACHE, "2024-02-29T22:00:00Z")
        val chart = wrappedPlaysChart(period, current, previous, zone)

        assertEquals(WrappedPeriod.Month(YearMonth.of(2024, 2)), period.previousYear())
        assertEquals(29, chart.current.size)
        assertEquals(1, chart.current.first())
        assertEquals(1, chart.current[27])
        assertEquals(2, chart.current.sum())
        assertEquals(1, chart.previous?.last())
        assertEquals(1, chart.previous?.sum())
    }

    @Test
    fun yearDistinguishesAnEmptyComparisonFromIncompatibleHistory() {
        val period = WrappedPeriod.Year(2026)
        val current = history(WrappedHistorySource.DEVICE, "2026-03-01T01:00:00Z")
        val incompatible = history(WrappedHistorySource.LISTENBRAINZ, "2025-02-01T20:00:00Z")

        assertEquals(WrappedPeriod.Year(2025), period.previousYear())
        val chart = wrappedPlaysChart(period, current, incompatible, zone)
        assertEquals(List(12) { if (it == 1) 1 else 0 }, chart.current)
        assertNull(chart.previous)
        val empty = wrappedPlaysChart(period, current, history(WrappedHistorySource.DEVICE), zone)
        assertEquals(List(12) { 0 }, empty.previous)
    }

    @Test
    fun allTimeBucketsByYearWithoutComparison() {
        val period = WrappedPeriod.AllTime
        val current = history(WrappedHistorySource.DEVICE, "2023-06-01T12:00:00Z", "2025-06-01T12:00:00Z")
        val chart = wrappedPlaysChart(period, current, current, zone)

        assertNull(period.previousYear())
        assertEquals(2023, chart.firstBucket)
        assertEquals(listOf(1, 0, 1), chart.current)
        assertNull(chart.previous)
    }

    private fun history(
        source: WrappedHistorySource,
        vararg timestamps: String,
    ) = WrappedHistoryResult(
        timestamps.map {
            WrappedPlay(Instant.parse(it).epochSecond, "song", "Song", "Artist", listenedMs = 1, trackDurationMs = 1)
        },
        source,
    )
}
