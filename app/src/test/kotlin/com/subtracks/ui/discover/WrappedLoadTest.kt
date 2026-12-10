package com.subtracks.ui.discover

import com.subtracks.data.wrapped.WrappedHistoryResult
import com.subtracks.data.wrapped.WrappedHistorySource
import com.subtracks.data.wrapped.WrappedPeriod
import com.subtracks.data.wrapped.aggregateWrapped
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class WrappedLoadTest {
    private val period = WrappedPeriod.Year(2025)
    private val zone = ZoneOffset.UTC
    private val history = WrappedHistoryResult(emptyList(), WrappedHistorySource.LISTENBRAINZ)
    private val content =
        WrappedContent(
            aggregateWrapped(emptyList(), period, LocalDate.of(2026, 12, 10), zone),
            history.source,
            fellBackToDevice = false,
            listeningClock = emptyList(),
        )

    @Test
    fun selectedRecapLoadsBeforeStartingComparison() =
        runTest {
            val currentReady = CompletableDeferred<Unit>()
            val priorReady = CompletableDeferred<Unit>()
            var priorStarted = false
            val current =
                flow {
                    currentReady.await()
                    emit(history to WrappedUiState(period, loading = false, content = content))
                }
            val prior =
                flow {
                    priorStarted = true
                    priorReady.await()
                    emit(history)
                }

            val states = mutableListOf<WrappedUiState>()
            val load = launch { current.withWrappedPlaysChart(period, zone, prior, includeChart = true).take(2).toList(states) }
            runCurrent()
            assertFalse(priorStarted)
            currentReady.complete(Unit)
            runCurrent()
            val firstChart = states.single().content?.playsChart
            assertNotNull(firstChart)
            assertNull(firstChart?.previous)

            priorReady.complete(Unit)
            load.join()
            assertEquals(
                List(12) { 0 },
                states
                    .last()
                    .content
                    ?.playsChart
                    ?.previous,
            )
        }

    @Test
    fun storyDoesNotLoadOrBuildAComparisonChart() =
        runTest {
            val story = WrappedUiState(period, loading = false, content = content)
            val current = flow { emit(history to story) }
            val prior = flow<WrappedHistoryResult> { error("The story has no plays chart") }

            assertEquals(listOf(story), current.withWrappedPlaysChart(period, zone, prior, includeChart = false).toList())
        }
}
