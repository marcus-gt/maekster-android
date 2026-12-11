package com.subtracks.data.wrapped

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

class WrappedRecapTest {
    private val zone = ZoneId.of("Europe/Oslo")
    private val today = LocalDate.of(2026, 4, 1)

    @Test
    fun ranksTracksAndAlbumsByPlaysAndArtistsByTime() {
        val short = play("short", "2026-03-30T22:00:00Z", 60_000)
        val long = play("long", "2026-03-31T21:59:59Z", 300_000)
        val recap = aggregateWrapped(listOf(short, short, long), WrappedPeriod.Year(2026), today, zone)

        assertEquals(listOf("short", "long"), recap.topTracks.map { it.id })
        assertEquals(listOf("short", "long"), recap.topAlbums.map { it.id })
        assertEquals(listOf("long", "short"), recap.topArtists.map { it.id })
        assertEquals(420_000L, recap.listenedMs)
        assertEquals(2, recap.uniqueTracks)
        assertEquals("long", recap.dominantGenre)
    }

    @Test
    fun anchorsStreakAtLocalPeriodEndAndExcludesNextPeriod() {
        val first = play("first", "2026-03-29T22:00:00Z", 60_000)
        val last = play("last", "2026-03-30T22:00:00Z", 60_000)
        val outside = play("outside", "2026-03-31T22:00:00Z", 60_000)
        val period = WrappedPeriod.Month(YearMonth.of(2026, 3))
        val recap = aggregateWrapped(listOf(outside, first, last), period, today, zone)

        assertEquals(2, recap.playCount)
        assertEquals(2, recap.streakDays)
        assertEquals(first, recap.first)
        assertEquals(last, recap.last)
        assertEquals(2, aggregateWrapped(listOf(last, outside), WrappedPeriod.AllTime, today, zone).streakDays)
    }

    @Test
    fun capsDurationsAndBreaksRankingTiesById() {
        val first = play("b", "2026-04-01T00:00:00Z", 60_000).copy(listenedMs = 900_000)
        val second = first.copy(trackId = "a")
        val unknown = first.copy(trackId = "unknown", trackDurationMs = 0)
        val recap = aggregateWrapped(listOf(first, second, unknown), WrappedPeriod.AllTime, today, zone)

        assertEquals(720_000L, recap.listenedMs)
        assertEquals(listOf("unknown", "a", "b"), recap.topTracks.map { it.id })
        assertEquals(3, recap.topArtists.single().uniqueTracks)
    }

    @Test
    fun genreSharesRankByEffectiveTimeAndUseAllTaggedListeningInThePeriod() {
        val inside = "2026-03-31T20:00:00Z"
        val jazz = play("Jazz", inside, 120_000).copy(listenedMs = 240_000)
        val other = listOf("Folk", "Rock", "Soul", "Blues", "Classical").map { play(it, inside, 40_000) }
        val untagged = play("untagged", inside, 900_000).copy(genre = null)
        val blank = untagged.copy(genre = " ")
        val nextMonth = play("Jazz", "2026-03-31T22:00:00Z", 600_000)
        val period = WrappedPeriod.Month(YearMonth.of(2026, 3))

        val recap = aggregateWrapped(other + listOf(jazz, untagged, blank, nextMonth), period, today, zone)

        assertEquals("Jazz", recap.dominantGenre)
        assertEquals(listOf("Jazz", "Blues", "Classical", "Folk", "Rock"), recap.topGenres.map { it.name })
        assertEquals(120.0 / 320, recap.topGenres.first().share, 0.0001)
        assertEquals(40.0 / 320, recap.topGenres.last().share, 0.0001)
        assertEquals(emptyList<WrappedGenre>(), aggregateWrapped(listOf(untagged, blank), period, today, zone).topGenres)
    }

    private fun play(
        id: String,
        timestamp: String,
        durationMs: Long,
    ): WrappedPlay =
        WrappedPlay(
            playedAt = Instant.parse(timestamp).epochSecond,
            trackId = id,
            title = id,
            artistName = id,
            albumId = id,
            artistId = id,
            genre = id,
            listenedMs = durationMs,
            trackDurationMs = durationMs,
        )
}
