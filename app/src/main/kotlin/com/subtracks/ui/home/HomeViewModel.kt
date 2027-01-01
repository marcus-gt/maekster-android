package com.subtracks.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import com.subtracks.data.model.Album
import com.subtracks.data.model.AlbumSongItem
import com.subtracks.data.model.Artist
import com.subtracks.data.model.CoverArtRef
import com.subtracks.data.model.HomeGenreShelf
import com.subtracks.data.model.PinnedItem
import com.subtracks.data.model.Playlist
import com.subtracks.data.model.Song
import com.subtracks.data.prefs.HomeLayout
import com.subtracks.data.prefs.HomeShelf
import com.subtracks.data.prefs.PlaylistSort
import com.subtracks.data.prefs.UserPreferences
import com.subtracks.data.repo.LibraryRepository
import com.subtracks.data.repo.SourceRepository
import com.subtracks.data.sync.SyncManager
import com.subtracks.data.sync.SyncStatus
import com.subtracks.playback.PlaybackController
import com.subtracks.ui.components.ArtistArt
import com.subtracks.ui.components.MenuTarget
import com.subtracks.ui.components.artistArt
import com.subtracks.ui.components.resolveMenuTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.ZonedDateTime

const val HOME_ROW_LIMIT = 10
const val HOME_STARRED_LIMIT = 15
const val HOME_DOWNLOADED_LIMIT = 5

data class HomeFeed(
    // First on Home, as on iOS: the playlists changed most recently.
    val yourPlaylists: List<Playlist> = emptyList(),
    val favoriteAlbums: List<Album> = emptyList(),
    val recentlyPlayedAlbums: List<Album> = emptyList(),
    val recentlyPlayedArtists: List<Artist> = emptyList(),
    val mostPlayedAlbums: List<Album> = emptyList(),
    val mostPlayedArtists: List<Artist> = emptyList(),
    val decades: List<Long> = emptyList(),
    val recentlyStarredSongs: List<AlbumSongItem> = emptyList(),
    val recentlyAddedAlbums: List<Album> = emptyList(),
    val rediscoverAlbums: List<Album> = emptyList(),
    val loading: Boolean = false,
)

@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModel(
    private val libraryRepository: LibraryRepository,
    private val sourceRepository: SourceRepository,
    private val syncManager: SyncManager,
    private val playbackController: PlaybackController,
    userPreferences: UserPreferences,
) : ViewModel() {
    val homeLayout = userPreferences.homeLayout().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), HomeLayout())

    /** True while a sync the user asked for is running, so pull to refresh can show it. */
    val refreshing: StateFlow<Boolean> =
        syncManager.status
            .map { it is SyncStatus.Running && !it.silent }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val offline: StateFlow<Boolean> =
        sourceRepository.offline.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    private val activeSource = libraryRepository.activeSourceId.filterNotNull()
    val artistPicks =
        activeSource
            .flatMapLatest { sourceId ->
                localHomeDays().flatMapLatest { day ->
                    libraryRepository.artistPicks(sourceId, day, System.currentTimeMillis() / 1000)
                }
            }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Songs playable offline for the offline Home card; null until counted. */
    val offlineSongCount: StateFlow<Int?> =
        activeSource
            .flatMapLatest { libraryRepository.downloadedSongCount(it) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun turnOffOfflineMode() = sourceRepository.setOfflineMode(false)

    val pins: Flow<PagingData<PinnedItem>> =
        activeSource.flatMapLatest { libraryRepository.pinnedItems(it) }.cachedIn(viewModelScope)

    val downloadedPins: Flow<PagingData<PinnedItem>> =
        activeSource.flatMapLatest { libraryRepository.downloadedPinnedItems(it) }.cachedIn(viewModelScope)

    fun withPinTarget(
        item: PinnedItem,
        action: (MenuTarget) -> Unit,
    ) {
        viewModelScope.launch {
            val target = resolveMenuTarget(item, libraryRepository, sourceRepository)
            if (target != null && libraryRepository.activeSourceId.first() == item.sourceId) action(target)
        }
    }

    val downloadedAlbums: Flow<PagingData<Album>> =
        activeSource.flatMapLatest { libraryRepository.downloadedAlbumsPage(it) }.cachedIn(viewModelScope)

    val downloadedArtists: Flow<PagingData<Artist>> =
        activeSource.flatMapLatest { libraryRepository.downloadedArtistsPage(it) }.cachedIn(viewModelScope)

    val downloadedPlaylists: Flow<PagingData<Playlist>> =
        activeSource
            .flatMapLatest { id ->
                libraryRepository.playlists(
                    sourceId = id,
                    sort = PlaylistSort.Name,
                    descending = false,
                    search = "",
                    downloaded = true,
                )
            }.cachedIn(viewModelScope)

    val downloadedSongs: Flow<List<AlbumSongItem>> =
        activeSource.flatMapLatest { libraryRepository.downloadedSongs(it, HOME_DOWNLOADED_LIMIT) }

    internal fun genreShelves(downloaded: Boolean): Flow<List<HomeGenreShelf>> =
        combine(libraryRepository.activeSourceId, homeLayout) { sourceId, layout ->
            sourceId?.takeIf { HomeShelf.Genres !in layout.hidden }
        }.distinctUntilChanged().flatMapLatest { sourceId ->
            if (sourceId == null) {
                flowOf(emptyList())
            } else {
                localHomeDays()
                    .flatMapLatest { day -> libraryRepository.homeGenreShelves(sourceId, day, downloaded) }
                    .onStart { emit(emptyList()) }
            }
        }

    val feed: StateFlow<HomeFeed> =
        libraryRepository.activeSourceId
            .filterNotNull()
            .flatMapLatest { sourceId ->
                val plays =
                    combine(
                        libraryRepository.recentlyPlayedAlbums(sourceId, HOME_ROW_LIMIT),
                        libraryRepository.recentlyPlayedArtists(sourceId, HOME_ROW_LIMIT),
                        libraryRepository.heavyRotationAlbums(sourceId),
                        libraryRepository.mostPlayedArtists(sourceId, HOME_ROW_LIMIT),
                    ) { albums, artists, frequentAlbums, frequentArtists ->
                        PlayRows(albums, artists, frequentAlbums, frequentArtists)
                    }
                val discovery =
                    combine(
                        libraryRepository.decades(sourceId),
                        libraryRepository.recentlyStarredSongs(sourceId, HOME_STARRED_LIMIT),
                        libraryRepository.recentlyAddedAlbums(sourceId, HOME_ROW_LIMIT),
                        libraryRepository.rediscoverAlbums(sourceId),
                    ) { decades, starred, added, rediscover ->
                        Discovery(decades, starred, added, rediscover)
                    }
                val hasPlayData =
                    combine(
                        libraryRepository.hasAlbumPlayCount(sourceId),
                        libraryRepository.hasAlbumPlayed(sourceId),
                    ) { frequent, recent -> frequent || recent }
                combine(
                    plays,
                    discovery,
                    hasPlayData,
                    libraryRepository.recentlyChangedPlaylists(sourceId, HOME_ROW_LIMIT),
                    libraryRepository.favoriteAlbums(sourceId, HOME_ROW_LIMIT),
                ) { rows, found, played, playlists, favorites ->
                    buildHomeFeed(
                        playlists = playlists,
                        favoriteAlbums = favorites,
                        recentAlbums = rows.recentAlbums,
                        recentArtists = rows.recentArtists,
                        frequentAlbums = rows.frequentAlbums,
                        frequentArtists = rows.frequentArtists,
                        decades = found.decades,
                        starredSongs = found.starredSongs,
                        addedAlbums = found.addedAlbums,
                        rediscover = found.rediscover,
                        hasPlayData = played,
                    )
                }
            }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), HomeFeed(loading = true))

    fun coverArt(
        coverArt: String?,
        thumbnail: Boolean,
    ): CoverArtRef? = sourceRepository.coverArt(coverArt, thumbnail)

    fun artistArt(
        artist: Artist,
        forIcon: Boolean = true,
    ): ArtistArt = sourceRepository.artistArt(artist, forIcon)

    fun playStarred(song: Song) {
        viewModelScope.playStarredList(libraryRepository, playbackController, song)
    }

    fun playDownloaded(song: Song) {
        viewModelScope.playDownloadedList(libraryRepository, playbackController, song)
    }

    fun sync() {
        if (syncManager.status.value !is SyncStatus.Running) syncManager.requestSync()
    }

    /** Quietly brings "Recently played" up to date (throttled; no spinner, failures logged only). */
    fun refreshRecentPlays() {
        syncManager.refreshRecentPlays()
    }

    private data class PlayRows(
        val recentAlbums: List<Album>,
        val recentArtists: List<Artist>,
        val frequentAlbums: List<Album>,
        val frequentArtists: List<Artist>,
    )

    private data class Discovery(
        val decades: List<Long>,
        val starredSongs: List<AlbumSongItem>,
        val addedAlbums: List<Album>,
        val rediscover: List<Album>,
    )
}

private fun localHomeDays(): Flow<Long> =
    flow {
        while (true) {
            val now = ZonedDateTime.now()
            val day = now.toLocalDate()
            emit(day.toEpochDay())
            val midnight = day.plusDays(1).atStartOfDay(now.zone)
            delay(Duration.between(now, midnight).toMillis().coerceIn(1L, 60_000L))
        }
    }.distinctUntilChanged()

internal fun buildHomeFeed(
    recentAlbums: List<Album>,
    recentArtists: List<Artist>,
    frequentAlbums: List<Album>,
    frequentArtists: List<Artist>,
    decades: List<Long>,
    starredSongs: List<AlbumSongItem>,
    addedAlbums: List<Album>,
    rediscover: List<Album>,
    hasPlayData: Boolean,
    playlists: List<Playlist> = emptyList(),
    favoriteAlbums: List<Album> = emptyList(),
): HomeFeed =
    HomeFeed(
        yourPlaylists = playlists,
        favoriteAlbums = favoriteAlbums,
        recentlyPlayedAlbums = recentAlbums.takeIf { hasPlayData }.orEmpty(),
        recentlyPlayedArtists = recentArtists.takeIf { hasPlayData }.orEmpty(),
        mostPlayedAlbums = frequentAlbums.takeIf { hasPlayData }.orEmpty(),
        mostPlayedArtists = frequentArtists.takeIf { hasPlayData }.orEmpty(),
        decades = decades,
        recentlyStarredSongs = starredSongs,
        recentlyAddedAlbums = addedAlbums,
        rediscoverAlbums = rediscover,
    )

internal fun CoroutineScope.playSongInContext(
    libraryRepository: LibraryRepository,
    playbackController: PlaybackController,
    song: Song,
) {
    launch {
        val albumId = song.albumId
        if (albumId == null) {
            playbackController.playSong(song.sourceId, song.id)
        } else {
            val ordinal = libraryRepository.albumSongOrdinal(song.sourceId, albumId, song.id)
            playbackController.playAlbum(song.sourceId, albumId, ordinal)
        }
    }
}

internal fun CoroutineScope.playStarredList(
    libraryRepository: LibraryRepository,
    playbackController: PlaybackController,
    song: Song,
) {
    launch {
        val ordinal = libraryRepository.starredSongOrdinal(song.sourceId, song.id)
        playbackController.playStarred(song.sourceId, ordinal)
    }
}

internal fun CoroutineScope.playGenreList(
    libraryRepository: LibraryRepository,
    playbackController: PlaybackController,
    genre: String,
    song: Song,
) {
    launch {
        val ordinal = libraryRepository.genreSongOrdinal(song.sourceId, genre, song.sortName, song.id)
        playbackController.playGenre(song.sourceId, genre, ordinal)
    }
}

internal fun CoroutineScope.playDownloadedList(
    libraryRepository: LibraryRepository,
    playbackController: PlaybackController,
    song: Song,
) {
    launch {
        val ordinal = libraryRepository.downloadedSongOrdinal(song.sourceId, song.id)
        playbackController.playDownloaded(song.sourceId, ordinal)
    }
}
