package com.subtracks.ui.discover

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.subtracks.data.db.LibraryDao
import com.subtracks.data.model.CoverArtRef
import com.subtracks.data.repo.MusicFolderRepository
import com.subtracks.data.repo.SourceRepository
import com.subtracks.data.wrapped.WrappedHistory
import com.subtracks.data.wrapped.WrappedHistorySource
import com.subtracks.data.wrapped.WrappedPeriod
import com.subtracks.data.wrapped.WrappedRecap
import com.subtracks.data.wrapped.aggregateWrapped
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

internal data class WrappedContent(
    val recap: WrappedRecap,
    val source: WrappedHistorySource,
    val fellBackToDevice: Boolean,
    val listeningClock: List<List<Int>>,
    val artists: Map<String, CoverArtRef?> = emptyMap(),
    val tracks: Map<String, CoverArtRef?> = emptyMap(),
    val albums: Map<String, CoverArtRef?> = emptyMap(),
)

internal data class WrappedUiState(
    val period: WrappedPeriod,
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val failed: Boolean = false,
    val content: WrappedContent? = null,
)

@OptIn(ExperimentalCoroutinesApi::class)
internal class WrappedViewModel(
    private val savedState: SavedStateHandle,
    private val sources: SourceRepository,
    private val history: WrappedHistory,
    private val library: LibraryDao,
    folders: MusicFolderRepository,
    online: Flow<Boolean>,
) : ViewModel() {
    private val zone = ZoneId.systemDefault()
    val today: LocalDate get() = LocalDate.now(zone)
    private val initialPeriod = WrappedPeriod.Month(YearMonth.from(today))
    private val period = savedState.getStateFlow("wrappedPeriod", initialPeriod.toStringKey())
    private val refreshes = Channel<Unit>(Channel.CONFLATED)
    private val activeLibraries =
        sources.activeSource.flatMapLatest { id ->
            if (id == null) {
                flowOf(null)
            } else {
                folders
                    .folders(id)
                    .map { list -> id to list.filter { it.enabled }.map { it.id }.toSet() }
                    .distinctUntilChanged()
            }
        }

    val state =
        combine(period, activeLibraries, online.distinctUntilChanged()) { key, active, _ -> key.toWrappedPeriod() to active?.first }
            .flatMapLatest { (selected, sourceId) ->
                if (sourceId == null) {
                    flowOf(WrappedUiState(selected, loading = false))
                } else {
                    refreshes
                        .receiveAsFlow()
                        .map { true }
                        .onStart { emit(false) }
                        .flatMapLatest { refresh -> load(sourceId, selected, refresh) }
                }
            }.stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000, replayExpirationMillis = 0),
                WrappedUiState(period.value.toWrappedPeriod()),
            )

    fun select(period: WrappedPeriod) {
        savedState["wrappedPeriod"] = period.toStringKey()
    }

    fun refresh() {
        refreshes.trySend(Unit)
    }

    private fun load(
        sourceId: Long,
        period: WrappedPeriod,
        refresh: Boolean,
    ): Flow<WrappedUiState> =
        flow {
            emit(WrappedUiState(period, refreshing = refresh))
            val now = Instant.now()
            emitAll(
                history.plays(sourceId, period, now, zone, refresh).map { history ->
                    val recap = aggregateWrapped(history.plays, period, now.atZone(zone).toLocalDate(), zone)
                    val listeningClock = Array(7) { IntArray(24) }
                    for (play in history.plays) {
                        val time = Instant.ofEpochSecond(play.playedAt).atZone(zone)
                        listeningClock[time.dayOfWeek.value - 1][time.hour]++
                    }
                    val albums = recap.topAlbums.associate { it.id to albumArt(sourceId, it.id) }
                    val tracks =
                        recap.topTracks.associate { rank ->
                            rank.id to
                                library.songOnce(sourceId, rank.id)?.albumId?.let { id ->
                                    if (id in albums) albums[id] else albumArt(sourceId, id)
                                }
                        }
                    val artists =
                        recap.topArtists.associate { rank ->
                            val artist = library.artistOnce(sourceId, rank.id)
                            rank.id to
                                artist?.takeIf { sources.activeSource.value == sourceId }?.let {
                                    sources.artistImage(it.id, it.artistImageUrl)
                                        ?: sources.coverArt(it.coverArt ?: it.coverArts.firstOrNull(), thumbnail = true)
                                }
                        }
                    WrappedUiState(
                        period,
                        loading = false,
                        content =
                            WrappedContent(
                                recap,
                                history.source,
                                history.fellBackToDevice,
                                listeningClock.map { it.toList() },
                                artists,
                                tracks,
                                albums,
                            ),
                    )
                },
            )
        }.catch {
            emit(WrappedUiState(period, loading = false, failed = true))
        }.flowOn(Dispatchers.Default)

    private suspend fun albumArt(
        sourceId: Long,
        albumId: String,
    ): CoverArtRef? {
        val cover = library.albumOnce(sourceId, albumId)?.coverArt
        return if (sources.activeSource.value == sourceId) sources.coverArt(cover, thumbnail = true) else null
    }
}

internal fun WrappedPeriod.toStringKey(): String =
    when (this) {
        WrappedPeriod.AllTime -> "all"
        is WrappedPeriod.Month -> value.toString()
        is WrappedPeriod.Year -> value.toString()
    }

internal fun String.toWrappedPeriod(): WrappedPeriod =
    when {
        this == "all" -> WrappedPeriod.AllTime
        length == 4 -> WrappedPeriod.Year(toInt())
        else -> WrappedPeriod.Month(YearMonth.parse(this))
    }

internal fun wrappedPeriods(
    year: Int,
    today: LocalDate,
): List<WrappedPeriod> {
    val lastMonth = if (year == today.year) today.monthValue else 12
    return listOf(WrappedPeriod.Year(year)) +
        (lastMonth downTo 1).map { WrappedPeriod.Month(YearMonth.of(year, it)) }
}
