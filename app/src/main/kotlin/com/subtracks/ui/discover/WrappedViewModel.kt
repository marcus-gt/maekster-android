package com.subtracks.ui.discover

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.subtracks.R
import com.subtracks.UiMessage
import com.subtracks.data.audiomuse.AudioMuseMoodCache
import com.subtracks.data.audiomuse.AudioMuseScoreFetcher
import com.subtracks.data.db.LibraryDao
import com.subtracks.data.db.MixDao
import com.subtracks.data.model.CoverArtRef
import com.subtracks.data.repo.MusicFolderRepository
import com.subtracks.data.repo.SourceRepository
import com.subtracks.data.wrapped.StorySlide
import com.subtracks.data.wrapped.WrappedArtistTimeline
import com.subtracks.data.wrapped.WrappedHistory
import com.subtracks.data.wrapped.WrappedHistoryResult
import com.subtracks.data.wrapped.WrappedHistorySource
import com.subtracks.data.wrapped.WrappedMoodProfile
import com.subtracks.data.wrapped.WrappedPeriod
import com.subtracks.data.wrapped.WrappedPlaysChart
import com.subtracks.data.wrapped.WrappedRecap
import com.subtracks.data.wrapped.aggregateWrapped
import com.subtracks.data.wrapped.previousYear
import com.subtracks.data.wrapped.wrappedArtistTimeline
import com.subtracks.data.wrapped.wrappedMoodProfile
import com.subtracks.data.wrapped.wrappedMoodTrackIds
import com.subtracks.data.wrapped.wrappedPlaysChart
import com.subtracks.data.wrapped.wrappedRadioSeedIds
import com.subtracks.data.wrapped.wrappedRadioTracks
import com.subtracks.data.wrapped.wrappedSoundtrack
import com.subtracks.playback.PlaybackController
import com.subtracks.playback.QueueCollection
import com.subtracks.playback.WrappedPreview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

internal data class WrappedContent(
    val recap: WrappedRecap,
    val source: WrappedHistorySource,
    val fellBackToDevice: Boolean,
    val listeningClock: List<List<Int>>,
    // An entry identifies a local library match even when it has no artwork.
    val artists: Map<String, CoverArtRef?> = emptyMap(),
    val tracks: Map<String, CoverArtRef?> = emptyMap(),
    val albums: Map<String, CoverArtRef?> = emptyMap(),
    val playsChart: WrappedPlaysChart? = null,
    val artistTimeline: WrappedArtistTimeline? = null,
    val moodProfile: WrappedMoodProfile? = null,
    val previews: Map<StorySlide, WrappedPreview> = emptyMap(),
    val sourceId: Long? = null,
    val playableTrackIds: List<String> = emptyList(),
    val radioPlayCounts: Map<String, Int> = emptyMap(),
    val storyGenreAlbums: List<CoverArtRef> = emptyList(),
)

internal data class WrappedUiState(
    val period: WrappedPeriod,
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val failed: Boolean = false,
    val content: WrappedContent? = null,
    val firstYear: Int? = null,
)

@OptIn(ExperimentalCoroutinesApi::class)
internal class WrappedViewModel(
    private val savedState: SavedStateHandle,
    private val sources: SourceRepository,
    private val history: WrappedHistory,
    private val library: LibraryDao,
    folders: MusicFolderRepository,
    private val online: Flow<Boolean>,
    private val moodCache: AudioMuseMoodCache,
    private val moodFetcher: AudioMuseScoreFetcher,
    private val mixes: MixDao,
    private val playback: PlaybackController,
    private val showMessage: (UiMessage) -> Unit,
) : ViewModel() {
    private val zone = ZoneId.systemDefault()
    val today: LocalDate get() = LocalDate.now(zone)
    private val storyYear = savedState.get<String>("wrappedStoryYear")?.toIntOrNull()
    private val initialPeriod = storyYear?.let { WrappedPeriod.Year(it) } ?: WrappedPeriod.Month(YearMonth.from(today))
    private val period = savedState.getStateFlow<String?>("wrappedPeriod", null)
    private val refreshes = Channel<Unit>(Channel.CONFLATED)
    private val _startingRadio = MutableStateFlow(false)
    val startingRadio = _startingRadio.asStateFlow()
    private val activeScope =
        combine(
            sources.activeSource.flatMapLatest { id ->
                if (id == null) {
                    flowOf(null)
                } else {
                    folders
                        .folders(id)
                        .map { list -> id to list.filter { it.enabled }.map { it.id }.toSet() }
                        .distinctUntilChanged()
                }
            },
            online.distinctUntilChanged(),
        ) { active, isOnline -> active?.let { (id, libraries) -> WrappedScope(id, libraries, isOnline) } }

    val firstYear =
        activeScope.flatMapLatest { active ->
            if (active == null) flowOf(today.year) else firstYear(active.sourceId, refresh = false)
        }

    val state =
        wrappedRecapState(
            viewModelScope,
            combine(period, activeScope) { key, active -> (key ?: initialPeriod.toStringKey()).toWrappedPeriod() to active },
            WrappedUiState(period.value?.toWrappedPeriod() ?: initialPeriod),
        ) { selected, active ->
            val sourceId = active.sourceId
            refreshes
                .receiveAsFlow()
                .map { true }
                .onStart { emit(false) }
                .flatMapLatest { refresh ->
                    val recap = load(sourceId, selected, refresh)
                    if (storyYear != null) {
                        recap
                    } else {
                        val years: Flow<Int?> = firstYear(sourceId, refresh)
                        recap.combine(years.onStart { emit(null) }) { state, firstYear ->
                            state.copy(firstYear = firstYear)
                        }
                    }
                }
        }

    private fun firstYear(
        sourceId: Long,
        refresh: Boolean,
    ): Flow<Int> = history.firstYear(sourceId, Instant.now(), zone, refresh).catch { emit(today.year) }

    fun select(period: WrappedPeriod) {
        savedState["wrappedPeriod"] = period.toStringKey()
    }

    fun refresh() {
        refreshes.trySend(Unit)
    }

    fun playTopTracks(
        startAt: String?,
        shuffled: Boolean,
    ) {
        val content = state.value.content ?: return
        val sourceId = content.sourceId ?: return
        if (sources.activeSource.value != sourceId) return
        val trackIds = content.playableTrackIds
        val startIndex = if (startAt == null) 0 else trackIds.indexOf(startAt)
        if (startIndex >= 0) playback.playSongs(sourceId, trackIds, startIndex, shuffled)
    }

    fun playRadio() {
        val content = state.value.content ?: return
        val sourceId = content.sourceId ?: return
        if (_startingRadio.value || sources.activeSource.value != sourceId) return
        _startingRadio.value = true
        val playbackIntent = playback.currentPlaybackIntent()
        viewModelScope.launch {
            try {
                val downloadedOnly = !online.first()
                val tracks =
                    withContext(Dispatchers.Default) {
                        wrappedRadioTracks(content.radioPlayCounts, playableIds = { ids ->
                            mixes.existing(sourceId, ids, downloadedOnly).map { it.id }.toSet()
                        })
                    }
                if (sources.activeSource.value != sourceId || playback.currentPlaybackIntent() != playbackIntent) return@launch
                if (tracks.isEmpty()) {
                    showMessage(UiMessage(R.string.wrapped_radio_empty))
                } else {
                    val seedIds =
                        withContext(Dispatchers.Default) {
                            wrappedRadioSeedIds(content.radioPlayCounts) { ids ->
                                mixes.existing(sourceId, ids, downloadedOnly = false).map { it.id }.toSet()
                            }
                        }
                    if (sources.activeSource.value != sourceId || playback.currentPlaybackIntent() != playbackIntent) return@launch
                    playback.playMix(sourceId, tracks, QueueCollection.WrappedRadio, QueueCollection.wrappedRadioLabel(seedIds))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                showMessage(UiMessage(R.string.wrapped_radio_failed))
            } finally {
                _startingRadio.value = false
            }
        }
    }

    private fun load(
        sourceId: Long,
        period: WrappedPeriod,
        refresh: Boolean,
    ): Flow<WrappedUiState> =
        flow {
            emit(WrappedUiState(period, refreshing = refresh))
            val now = Instant.now()
            var fetchMoods = refresh
            val currentHistory =
                history
                    .plays(sourceId, period, now, zone, refresh)
                    .transform { current ->
                        val recap = aggregateWrapped(current.plays, period, now.atZone(zone).toLocalDate(), zone)
                        val listeningClock =
                            if (storyYear == null) {
                                val counts = Array(7) { IntArray(24) }
                                for (play in current.plays) {
                                    val time = Instant.ofEpochSecond(play.playedAt).atZone(zone)
                                    counts[time.dayOfWeek.value - 1][time.hour]++
                                }
                                counts.map { it.toList() }
                            } else {
                                emptyList()
                            }
                        val albums =
                            buildMap {
                                for (rank in recap.topAlbums) {
                                    val album = library.albumOnce(sourceId, rank.id) ?: continue
                                    put(rank.id, coverArt(sourceId, album.coverArt))
                                }
                            }
                        val tracks =
                            buildMap {
                                for (rank in recap.topTracks) {
                                    val song = library.songOnce(sourceId, rank.id) ?: continue
                                    val art = song.albumId?.let { id -> if (id in albums) albums[id] else albumArt(sourceId, id) }
                                    put(rank.id, art)
                                }
                            }
                        val playableTrackIds =
                            when {
                                storyYear != null || tracks.isEmpty() -> {
                                    emptyList()
                                }

                                online.first() -> {
                                    tracks.keys.toList()
                                }

                                else -> {
                                    val downloads =
                                        mixes
                                            .existing(
                                                sourceId,
                                                tracks.keys.toList(),
                                                downloadedOnly = true,
                                            ).map { it.id }
                                            .toSet()
                                    tracks.keys.filter { it in downloads }
                                }
                            }
                        val artists =
                            buildMap {
                                for (rank in recap.topArtists) {
                                    val artist = library.artistOnce(sourceId, rank.id) ?: continue
                                    val art =
                                        if (sources.activeSource.value == sourceId) {
                                            sources.artistImage(artist.id, artist.artistImageUrl)
                                                ?: sources.coverArt(artist.coverArt ?: artist.coverArts.firstOrNull(), thumbnail = true)
                                        } else {
                                            null
                                        }
                                    put(rank.id, art)
                                }
                            }
                        val trackIds = if (storyYear == null) wrappedMoodTrackIds(current.plays) else emptyList()
                        val cached = if (trackIds.isEmpty()) emptyMap() else moodCache.read(sourceId, trackIds)
                        val previews =
                            if (storyYear == null) {
                                emptyMap()
                            } else {
                                wrappedSoundtrack(current.plays, recap) { id ->
                                    library.songOnce(sourceId, id)?.let { song ->
                                        WrappedPreview(sourceId, song.id, (song.duration ?: 0) * 1_000)
                                    }
                                }
                            }
                        val state =
                            WrappedUiState(
                                period,
                                loading = false,
                                content =
                                    WrappedContent(
                                        recap,
                                        current.source,
                                        current.fellBackToDevice,
                                        listeningClock,
                                        artists,
                                        tracks,
                                        albums,
                                        artistTimeline =
                                            if (storyYear ==
                                                null
                                            ) {
                                                wrappedArtistTimeline(period, current.plays, zone)
                                            } else {
                                                null
                                            },
                                        moodProfile =
                                            if (cached.isEmpty()) null else wrappedMoodProfile(period, current.plays, cached, zone),
                                        previews = previews,
                                        storyGenreAlbums =
                                            if (storyYear == null) {
                                                emptyList()
                                            } else {
                                                wrappedGenreAlbumIds(current.plays, recap.dominantGenre).mapNotNull { id ->
                                                    if (id in albums) albums[id] else albumArt(sourceId, id)
                                                }
                                            },
                                        sourceId = sourceId.takeIf { storyYear == null },
                                        playableTrackIds = playableTrackIds,
                                        radioPlayCounts =
                                            if (storyYear ==
                                                null
                                            ) {
                                                current.plays.groupingBy { it.trackId }.eachCount()
                                            } else {
                                                emptyMap()
                                            },
                                    ),
                            )
                        emit(current to state)
                        if (fetchMoods && trackIds.any { it !in cached }) {
                            fetchMoods = false
                            val scores = fetchMoodScores(sourceId, trackIds)
                            if (scores != null && scores != cached) {
                                val profile = wrappedMoodProfile(period, current.plays, scores, zone)
                                emit(current to state.copy(content = state.content?.copy(moodProfile = profile)))
                            }
                        }
                    }
            val prior = period.previousYear()?.takeIf { storyYear == null }?.let { history.plays(sourceId, it, now, zone, refresh) }
            emitAll(currentHistory.withWrappedPlaysChart(period, zone, prior, includeChart = storyYear == null))
        }.catch {
            emit(WrappedUiState(period, loading = false, failed = true))
        }.flowOn(Dispatchers.Default)

    private suspend fun fetchMoodScores(
        sourceId: Long,
        trackIds: List<String>,
    ) = try {
        moodFetcher.fetch(sourceId, trackIds).scores
    } catch (_: CancellationException) {
        currentCoroutineContext().ensureActive()
        null
    } catch (_: Exception) {
        null
    }

    private suspend fun albumArt(
        sourceId: Long,
        albumId: String,
    ): CoverArtRef? = coverArt(sourceId, library.albumOnce(sourceId, albumId)?.coverArt)

    private fun coverArt(
        sourceId: Long,
        cover: String?,
    ): CoverArtRef? = if (sources.activeSource.value == sourceId) sources.coverArt(cover, thumbnail = true) else null
}

internal data class WrappedScope(
    val sourceId: Long,
    val libraries: Set<String>,
    val online: Boolean,
)

/**
 * Shares the recap for each selected period and [WrappedScope]. A re-subscription to an unchanged selection
 * shows the last loaded recap instead of its loading states while it reloads, so returning from a detail
 * screen keeps the content and scroll position.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun <S : Any> wrappedRecapState(
    scope: CoroutineScope,
    selections: Flow<Pair<WrappedPeriod, S?>>,
    initial: WrappedUiState,
    load: (WrappedPeriod, S) -> Flow<WrappedUiState>,
): StateFlow<WrappedUiState> {
    var retained: Pair<Pair<WrappedPeriod, S>, WrappedUiState>? = null
    return selections
        .flatMapLatest { (period, selected) ->
            if (selected == null) {
                flowOf(WrappedUiState(period, loading = false))
            } else {
                val key = period to selected
                val previous = retained?.takeIf { it.first == key }?.second
                var reloading = previous != null
                load(period, selected)
                    .transform { state ->
                        if (!reloading || !state.loading) {
                            reloading = false
                            emit(state)
                        }
                    }.onStart { if (previous != null) emit(previous) }
                    .onEach { state -> if (!state.loading && !state.failed && state.content != null) retained = key to state }
            }
        }.stateIn(scope, SharingStarted.WhileSubscribed(5_000), initial)
}

internal fun Flow<Pair<WrappedHistoryResult, WrappedUiState>>.withWrappedPlaysChart(
    period: WrappedPeriod,
    zone: ZoneId,
    prior: Flow<WrappedHistoryResult>?,
    includeChart: Boolean,
): Flow<WrappedUiState> {
    if (!includeChart) return map { (_, state) -> state }
    if (prior == null) {
        return map { (current, state) ->
            state.copy(content = state.content?.copy(playsChart = wrappedPlaysChart(period, current, null, zone)))
        }
    }
    return flow {
        val firstRecap = CompletableDeferred<Unit>()
        val comparison =
            flow<WrappedHistoryResult?> {
                emit(null)
                firstRecap.await()
                emitAll(prior)
            }.catch { emit(null) }
        emitAll(
            combine(comparison) { (current, state), previous ->
                state.copy(content = state.content?.copy(playsChart = wrappedPlaysChart(period, current, previous, zone)))
            }.transform { state ->
                emit(state)
                firstRecap.complete(Unit)
            },
        )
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

internal fun wrappedYears(
    firstYear: Int,
    today: LocalDate,
): IntProgression = today.year downTo firstYear.coerceIn(1970, today.year)

internal fun wrappedPeriods(
    year: Int,
    today: LocalDate,
): List<WrappedPeriod> {
    val lastMonth = if (year == today.year) today.monthValue else 12
    return listOf(WrappedPeriod.Year(year)) +
        (lastMonth downTo 1).map { WrappedPeriod.Month(YearMonth.of(year, it)) }
}
