package com.subtracks.data.musicassistant

import org.junit.Assert.assertEquals
import org.junit.Test

class CastClockTest {
    @Test
    fun estimatesClockOffsetAndAdvancesOnMonotonicTime() {
        val queue = MaPlayerQueue("speaker", state = MaPlaybackState.Playing, elapsedTime = 12.5, elapsedTimeLastUpdated = 900.0)
        val clock = CastClock.fromQueue(queue, wallTimeMs = 1_000_000, nowMs = 15_000)
        assertEquals(100_000L, clock.serverClockOffsetMs)
        assertEquals(12_500L, clock.positionAt(15_000))
        assertEquals(15_500L, clock.positionAt(18_000))
        assertEquals(1_250L, clock.seek(0.25, 18_000).positionAt(19_000))
    }

    @Test
    fun pausedPositionStaysFixedEvenAfterASeek() {
        val queue = MaPlayerQueue("speaker", state = MaPlaybackState.Paused, elapsedTime = 10.0)
        val clock = CastClock.fromQueue(queue, wallTimeMs = 1_000_000, nowMs = 15_000)
        assertEquals(10_000L, clock.positionAt(50_000))
        assertEquals(25_500L, clock.seek(25.5, 50_000).positionAt(60_000))
    }
}
