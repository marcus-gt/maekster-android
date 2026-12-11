package com.subtracks.data.wrapped

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

class WrappedSoundtrackTest {
    @Test
    fun skipsExternalAndMissingTracksAndUsesContextualPicks() =
        runTest {
            val today = LocalDate.of(2025, 12, 31)
            val zone = ZoneOffset.UTC
            val play =
                WrappedPlay(
                    today.atStartOfDay().toEpochSecond(zone),
                    "top",
                    "Track",
                    "Artist",
                    listenedMs = 60_000,
                    trackDurationMs = 60_000,
                )
            val featured = play.copy(trackId = "featured", artistId = "artist", albumId = "album", genre = "Jazz")
            val plays =
                List(5) { play.copy(trackId = "lb:track:external") } +
                    List(4) { play.copy(trackId = "missing") } +
                    List(3) { play } +
                    List(2) { featured } +
                    play.copy(trackId = "spare")
            val recap = aggregateWrapped(plays, WrappedPeriod.Year(2025), today, zone)
            val attempted = mutableListOf<String>()
            val soundtrack =
                wrappedSoundtrack(plays, recap) { id ->
                    attempted += id
                    id.takeUnless { it == "missing" }
                }
            assertEquals(
                mapOf(
                    StorySlide.Intro to "spare",
                    StorySlide.Minutes to "top",
                    StorySlide.Track to "top",
                    StorySlide.Artist to "featured",
                    StorySlide.Album to "featured",
                    StorySlide.Genre to "featured",
                    StorySlide.Discoveries to "top",
                    StorySlide.Closing to "top",
                ),
                soundtrack,
            )
            assertEquals(listOf("missing", "top", "featured", "spare"), attempted)
        }
}
