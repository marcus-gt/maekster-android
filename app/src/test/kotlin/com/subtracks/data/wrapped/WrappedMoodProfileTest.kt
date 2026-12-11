package com.subtracks.data.wrapped

import com.subtracks.data.audiomuse.AudioMuseMoodScores
import com.subtracks.data.audiomuse.QueueBuilderMood
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

class WrappedMoodProfileTest {
    private val zone = ZoneOffset.ofHours(2)
    private val period = WrappedPeriod.Year(2026)
    private val scores =
        mapOf(
            "calm" to AudioMuseMoodScores(mapOf("relaxed" to 0.7, "aggressive" to 0.5), emptyList()),
            "loud" to AudioMuseMoodScores(mapOf("relaxed" to 0.5, "aggressive" to 0.7, "happy" to 0.4), emptyList()),
            "style-only" to AudioMuseMoodScores(mapOf("unknown" to 0.9), emptyList()),
        )

    @Test fun averagesByPlayAndFindsStandoutsRelativeToTheRecap() {
        val plays =
            List(5) { play("calm", 1) } + List(6) { play("loud", 2) } +
                List(4) { play("calm", 3) } + listOf(play("style-only", 3), play("missing", 3))
        val profile = requireNotNull(wrappedMoodProfile(period, plays, scores, zone))
        assertEquals(15, profile.scoredPlays)
        assertEquals(17, profile.totalPlays)
        assertEquals(QueueBuilderMood.RELAXED, profile.scores.first().mood)
        assertEquals(0.62, profile.scores.first().value, 0.0001)
        assertEquals(0.4, profile.scores.last().value, 0.0001)
        assertEquals(mapOf(1 to QueueBuilderMood.RELAXED, 2 to QueueBuilderMood.AGGRESSIVE), profile.standouts)
    }

    @Test fun missingOrUnrecognizedScoresDoNotProduceACard() {
        val plays = listOf(play("style-only", 1), play("missing", 1))
        assertNull(wrappedMoodProfile(period, plays, scores, zone))
        assertNull(wrappedMoodProfile(period, listOf(play("calm", 1)), emptyMap(), zone))
    }

    @Test fun scoreRequestsAreBoundedAndPrioritizeRepeatedLocalTracks() {
        val plays =
            List(301) { play("local-${it.toString().padStart(3, '0')}", 1) } +
                List(3) { play("lb:track:unmatched", 1) } + play("local-300", 2)

        val ids = wrappedMoodTrackIds(plays)
        assertEquals(300, ids.size)
        assertEquals("local-300", ids.first())
        assertEquals("local-298", ids.last())
    }

    private fun play(
        id: String,
        month: Int,
    ): WrappedPlay =
        WrappedPlay(
            playedAt = LocalDate.of(2026, month, 1).atStartOfDay().toEpochSecond(zone),
            trackId = id,
            title = id,
            artistName = "Artist",
            listenedMs = 1_000,
            trackDurationMs = 1_000,
        )
}
