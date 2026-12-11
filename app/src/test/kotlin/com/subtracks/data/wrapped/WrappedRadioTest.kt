package com.subtracks.data.wrapped

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class WrappedRadioTest {
    @Test fun prefersFrequentlyPlayedTracksWithoutRepeatingThem() =
        runTest {
            val random = Random(84)
            var favoriteFirst = 0
            repeat(100) {
                val tracks = wrappedRadioTracks(mapOf("favorite" to 20, "other" to 1), { it.toSet() }, random)
                assertEquals(setOf("favorite", "other"), tracks.toSet())
                assertEquals(2, tracks.size)
                if (tracks.first() == "favorite") favoriteFirst++
            }
            assertTrue("Favorite was first only $favoriteFirst times", favoriteFirst > 85)
        }

    @Test fun seedsAreTheTenMostPlayedVisibleTracks() =
        runTest {
            val history = (1..120).associate { "s$it" to it }
            val seeds =
                wrappedRadioSeedIds(history) { batch ->
                    assertTrue(batch.size <= 100)
                    batch.filter { it.removePrefix("s").toInt() <= 20 }.toSet()
                }
            assertEquals((20 downTo 11).map { "s$it" }, seeds)
        }

    @Test fun skipsUnavailableTracksAndCapsTheQueueAfterFiltering() =
        runTest {
            val history = (0..499).associate { it.toString() to 1 }
            val tracks =
                wrappedRadioTracks(
                    history,
                    { batch ->
                        assertTrue(batch.size <= 100)
                        batch.filter { it.toInt() >= 375 }.toSet()
                    },
                    Random(42),
                )
            assertEquals(100, tracks.size)
            assertEquals(100, tracks.toSet().size)
            assertTrue(tracks.all { it.toInt() >= 375 })
        }
}
