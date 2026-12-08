package com.subtracks.data.wrapped

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.OffsetDateTime
import java.time.YearMonth
import java.time.ZoneOffset

class WrappedArtistTimelineTest {
    @Test fun monthlyRanksUseLocalSevenDayBucketsAndEffectiveDuration() {
        val plays =
            listOf(
                play("a", "2024-02-07T23:30:00Z", 90, trackMs = 30),
                play("b", "2024-02-08T00:00:00Z", 40),
                play("a", "2024-02-29T00:00:00Z", 20),
            )
        val chart = wrappedArtistTimeline(WrappedPeriod.Month(YearMonth.of(2024, 2)), plays, ZoneOffset.ofHours(1))

        assertEquals(1..5, chart.buckets)
        assertEquals(
            listOf(WrappedArtistTrend("a", mapOf(2 to 2, 5 to 1)), WrappedArtistTrend("b", mapOf(2 to 1))),
            chart.artists,
        )
    }

    @Test fun yearlyRanksIncludeArtistsOutsideTheFiveDisplayedAndCutOffAfterTenth() {
        val january = "2026-01-01T00:00:00Z"
        val february = "2026-02-01T00:00:00Z"
        val plays =
            listOf(play("leader", january, 900), play("leader", february, 1)) +
                (1..10).map { play("artist-$it", february, 10) }
        val chart = wrappedArtistTimeline(WrappedPeriod.Year(2026), plays, ZoneOffset.UTC)

        assertEquals(1..12, chart.buckets)
        assertEquals(listOf("leader", "artist-1", "artist-10", "artist-2", "artist-3"), chart.artists.map { it.name })
        assertEquals(mapOf(1 to 1), chart.artists.first().ranks)
        assertEquals(mapOf(2 to 4), chart.artists.last().ranks)
    }

    @Test fun allTimeKeepsEmptyYearsAndGroupsMissingIdsByName() {
        val plays =
            listOf(
                play("Unknown", "2022-01-01T00:00:00Z", 10).copy(artistId = null),
                play("Unknown", "2024-01-01T00:00:00Z", 10).copy(artistId = null),
            )
        val chart = wrappedArtistTimeline(WrappedPeriod.AllTime, plays, ZoneOffset.UTC)

        assertEquals(2022..2024, chart.buckets)
        assertEquals(listOf(WrappedArtistTrend("Unknown", mapOf(2022 to 1, 2024 to 1))), chart.artists)
    }

    private fun play(
        artist: String,
        date: String,
        listenedMs: Long,
        trackMs: Long = listenedMs,
    ) = WrappedPlay(
        playedAt = OffsetDateTime.parse(date).toEpochSecond(),
        trackId = artist,
        title = artist,
        artistName = artist,
        artistId = artist,
        listenedMs = listenedMs,
        trackDurationMs = trackMs,
    )
}
