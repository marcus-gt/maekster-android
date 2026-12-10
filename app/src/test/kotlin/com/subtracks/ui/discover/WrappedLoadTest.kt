package com.subtracks.ui.discover

import com.subtracks.data.wrapped.WrappedHistoryResult
import com.subtracks.data.wrapped.WrappedHistorySource
import com.subtracks.data.wrapped.WrappedPeriod
import com.subtracks.data.wrapped.aggregateWrapped
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.time.Duration.Companion.seconds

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
    fun returningToAnUnchangedRecapKeepsItsContentWhileItReloads() =
        runTest {
            val gates = mutableListOf<CompletableDeferred<WrappedContent>>()
            val recap =
                wrappedRecapState(backgroundScope, MutableStateFlow(period to "source"), WrappedUiState(period)) { selected, _ ->
                    flow {
                        val gate = CompletableDeferred<WrappedContent>().also { gates += it }
                        emit(WrappedUiState(selected))
                        emit(WrappedUiState(selected, loading = false, content = gate.await()))
                    }
                }
            val seen = mutableListOf<WrappedUiState>()
            val firstVisit = backgroundScope.launch { recap.collect { seen += it } }
            runCurrent()
            gates.single().complete(content)
            runCurrent()
            assertEquals(content, recap.value.content)

            firstVisit.cancel()
            advanceTimeBy(6.seconds)
            seen.clear()
            backgroundScope.launch { recap.collect { seen += it } }
            runCurrent()
            assertEquals(2, gates.size)
            assertEquals(listOf(content), seen.map { it.content })
            assertFalse(seen.any { it.loading })

            val reloaded = content.copy(fellBackToDevice = true)
            gates.last().complete(reloaded)
            runCurrent()
            assertEquals(reloaded, recap.value.content)
            assertFalse(seen.any { it.loading })
        }

    @Test
    fun changedRecapInputsShowLoadingInsteadOfTheRetainedRecap() =
        runTest {
            val selections = MutableStateFlow(period to WrappedScope(1, setOf("music"), online = true))
            val gates = mutableListOf<CompletableDeferred<WrappedContent>>()
            val recap =
                wrappedRecapState(backgroundScope, selections, WrappedUiState(period)) { selected, _ ->
                    flow {
                        val gate = CompletableDeferred<WrappedContent>().also { gates += it }
                        emit(WrappedUiState(selected))
                        emit(WrappedUiState(selected, loading = false, content = gate.await()))
                    }
                }
            backgroundScope.launch { recap.collect {} }
            runCurrent()
            gates.single().complete(content)
            runCurrent()

            selections.value = period to WrappedScope(1, setOf("music"), online = false)
            runCurrent()
            assertEquals(2, gates.size)
            assertEquals(true, recap.value.loading)
            assertNull(recap.value.content)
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
