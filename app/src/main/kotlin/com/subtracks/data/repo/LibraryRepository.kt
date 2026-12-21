package com.subtracks.data.repo

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingSource
import com.subtracks.R
import com.subtracks.UiMessage
import com.subtracks.data.db.LetterBucket
import com.subtracks.data.db.LibraryCounts
import com.subtracks.data.db.SongListSpec
import com.subtracks.data.db.SubtracksDatabase
import com.subtracks.data.db.albumCollectionsPageQuery
import com.subtracks.data.db.albumsPageQuery
import com.subtracks.data.db.artistsPageQuery
import com.subtracks.data.db.collectionAlbumsQuery
import com.subtracks.data.db.genreAlbumSummaryQuery
import com.subtracks.data.db.genreGroupsQuery
import com.subtracks.data.db.genreMapping
import com.subtracks.data.db.groupedGenreAlbumsQuery
import com.subtracks.data.db.hasDownloadedCollectionsQuery
import com.subtracks.data.db.heavyRotationAlbumsQuery
import com.subtracks.data.db.homeGenreAlbumsQuery
import com.subtracks.data.db.letterBucketsQuery
import com.subtracks.data.db.playlistsPageQuery
import com.subtracks.data.db.rediscoverAlbumsQuery
import com.subtracks.data.db.songsPageQuery
import com.subtracks.data.mix.ArtistPicker
import com.subtracks.data.model.Album
import com.subtracks.data.model.AlbumCollectionKind
import com.subtracks.data.model.AlbumCollectionSummary
import com.subtracks.data.model.AlbumFacets
import com.subtracks.data.model.AlbumSongItem
import com.subtracks.data.model.Artist
import com.subtracks.data.model.ArtistAlbums
import com.subtracks.data.model.ArtistBio
import com.subtracks.data.model.Disc
import com.subtracks.data.model.HomeGenreShelf
import com.subtracks.data.model.ListTotals
import com.subtracks.data.model.PinRef
import com.subtracks.data.model.PinnedItem
import com.subtracks.data.model.Playlist
import com.subtracks.data.model.PlaylistSongItem
import com.subtracks.data.model.SearchHistoryEntry
import com.subtracks.data.model.Song
import com.subtracks.data.prefs.AlbumSort
import com.subtracks.data.prefs.ArtistSort
import com.subtracks.data.prefs.CollectionSort
import com.subtracks.data.prefs.LibraryListTab
import com.subtracks.data.prefs.ListQuery
import com.subtracks.data.prefs.PlaylistSort
import com.subtracks.data.prefs.StarredFilter
import com.subtracks.data.prefs.UserPreferences
import com.subtracks.data.source.ServerActionSink
import com.subtracks.data.source.StarType
import com.subtracks.log.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val LIKED_SONGS_LIMIT = 25

// Bundled SQLite's NOCASE is ASCII-only. Match a literal name with Unicode case variants.
internal fun artistNamePattern(name: String): String =
    buildString {
        name.codePoints().forEach { codePoint ->
            val lower = Character.toLowerCase(codePoint)
            val upper = Character.toUpperCase(codePoint)
            when {
                codePoint == '['.code || codePoint == '*'.code || codePoint == '?'.code -> {
                    append('[').appendCodePoint(codePoint).append(']')
                }

                lower != upper -> {
                    append('[').appendCodePoint(lower).appendCodePoint(upper).append(']')
                }

                else -> {
                    appendCodePoint(codePoint)
                }
            }
        }
    }

@OptIn(ExperimentalCoroutinesApi::class)
class LibraryRepository(
    private val db: SubtracksDatabase,
    private val sourceRepository: SourceRepository,
    private val serverActions: ServerActionSink,
    private val userPreferences: UserPreferences,
    private val showMessage: (UiMessage) -> Unit = {},
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    val activeSourceId: Flow<Long?> = sourceRepository.activeSourceId()

    /** Home's Artist picks for the local epoch [day], as on iOS. [now] is in epoch seconds. */
    fun artistPicks(
        sourceId: Long,
        day: Long,
        now: Long,
    ): Flow<List<Artist>> {
        val dao = db.mixDao()
        return dao
            .artistPickEarliestPlay(sourceId)
            .map { earliest -> now - ArtistPicker.dormancy(earliest, now) }
            .distinctUntilChanged()
            .flatMapLatest { cutoff ->
                combine(
                    dao.artistPickPlayed(sourceId),
                    dao.artistPickDormant(sourceId, cutoff),
                    dao.artistPickFresh(sourceId, day),
                ) { played, dormant, fresh -> ArtistPicker.pick(played, dormant, fresh, ArtistPicker.seed(sourceId, day)) }
            }
    }

    fun pinnedItems(sourceId: Long): Flow<PagingData<PinnedItem>> =
        Pager(PagingConfig(pageSize = 30, enablePlaceholders = false)) { db.pinDao().resolvedPins(sourceId) }.flow

    fun downloadedPinnedItems(sourceId: Long): Flow<PagingData<PinnedItem>> =
        Pager(PagingConfig(pageSize = 30, enablePlaceholders = false)) { db.pinDao().downloadedPins(sourceId) }.flow

    fun isPinned(ref: PinRef): Flow<Boolean> = db.pinDao().isPinned(ref.sourceId, ref.kind, ref.refId)

    suspend fun setPinned(
        ref: PinRef,
        pinned: Boolean,
    ) {
        if (pinned) {
            db.pinDao().pin(ref.sourceId, ref.kind, ref.refId)
        } else {
            db.pinDao().unpin(ref.sourceId, ref.kind, ref.refId)
        }
    }

    fun searchHistory(sourceId: Long): Flow<List<PinnedItem>> =
        sourceRepository.offline.flatMapLatest { downloaded -> db.searchHistoryDao().recent(sourceId, downloaded = downloaded) }

    suspend fun recordSearchVisit(
        ref: PinRef,
        visitedAt: Long = System.currentTimeMillis(),
    ) {
        db.searchHistoryDao().record(SearchHistoryEntry(ref.sourceId, ref.kind, ref.refId, visitedAt))
    }

    suspend fun clearSearchHistory(sourceId: Long) {
        db.searchHistoryDao().clear(sourceId)
    }

    fun hasAlbumPlayCount(sourceId: Long): Flow<Boolean> = db.libraryDao().hasAlbumPlayCount(sourceId)

    fun hasAlbumPlayed(sourceId: Long): Flow<Boolean> = db.libraryDao().hasAlbumPlayed(sourceId)

    /** The Library lists with something downloaded, so the Library can hide the empty ones while offline. */
    fun downloadedLists(sourceId: Long): Flow<Set<LibraryListTab>> {
        val dao = db.libraryDao()
        return combine(
            dao.hasDownloadedAlbums(sourceId, StarredFilter.Any.ordinal, search = ""),
            dao.hasDownloadedArtists(sourceId, StarredFilter.Any.ordinal, search = ""),
            dao.hasDownloadedPlaylists(sourceId, search = ""),
            dao.hasDownloadedSongs(sourceId),
            combine(
                dao.hasDownloadedCollections(hasDownloadedCollectionsQuery(sourceId, AlbumCollectionKind.Genre)),
                dao.hasDownloadedCollections(hasDownloadedCollectionsQuery(sourceId, AlbumCollectionKind.Label)),
            ) { genres, labels -> genres to labels },
        ) { albums, artists, playlists, songs, (genres, labels) ->
            buildSet {
                if (albums) add(LibraryListTab.Albums)
                if (artists) add(LibraryListTab.Artists)
                if (playlists) add(LibraryListTab.Playlists)
                if (songs) add(LibraryListTab.Songs)
                if (genres) add(LibraryListTab.Genres)
                if (labels) add(LibraryListTab.Labels)
            }
        }
    }

    fun recentlyPlayedAlbums(
        sourceId: Long,
        limit: Int,
    ): Flow<List<Album>> = db.libraryDao().recentlyPlayedAlbums(sourceId, limit)

    fun recentlyPlayedArtists(
        sourceId: Long,
        limit: Int,
    ): Flow<List<Artist>> = db.libraryDao().recentlyPlayedArtists(sourceId, limit)

    fun heavyRotationAlbums(sourceId: Long): Flow<List<Album>> = db.libraryDao().heavyRotationAlbums(sourceId)

    fun mostPlayedArtists(
        sourceId: Long,
        limit: Int,
    ): Flow<List<Artist>> = db.libraryDao().mostPlayedArtists(sourceId, limit)

    fun recentlyAddedAlbums(
        sourceId: Long,
        limit: Int,
    ): Flow<List<Album>> = db.libraryDao().recentlyAddedAlbums(sourceId, limit)

    fun favoriteAlbums(
        sourceId: Long,
        limit: Int,
    ): Flow<List<Album>> = db.libraryDao().favoriteAlbums(sourceId, limit)

    fun recentlyChangedPlaylists(
        sourceId: Long,
        limit: Int,
    ): Flow<List<Playlist>> = db.libraryDao().recentlyChangedPlaylists(sourceId, limit)

    fun rediscoverAlbums(sourceId: Long): Flow<List<Album>> = db.libraryDao().rediscoverAlbums(sourceId)

    fun recentlyStarredSongs(
        sourceId: Long,
        limit: Int,
    ): Flow<List<AlbumSongItem>> = db.libraryDao().recentlyStarredSongs(sourceId, limit)

    fun genresByMostPlayed(sourceId: Long): Flow<List<String>> = db.libraryDao().genresByMostPlayed(sourceId)

    fun decades(sourceId: Long): Flow<List<Long>> = db.libraryDao().decades(sourceId)

    fun heavyRotationAlbumsPage(sourceId: Long): Flow<PagingData<Album>> =
        pager(40) { db.libraryDao().albumsPaging(heavyRotationAlbumsQuery(sourceId)) }

    fun rediscoverAlbumsPage(sourceId: Long): Flow<PagingData<Album>> =
        pager(40) { db.libraryDao().albumsPaging(rediscoverAlbumsQuery(sourceId)) }

    fun starredSongs(sourceId: Long): Flow<PagingData<AlbumSongItem>> = pager(60) { db.libraryDao().starredSongs(sourceId) }

    fun downloadedSongs(
        sourceId: Long,
        limit: Int,
    ): Flow<List<AlbumSongItem>> = db.libraryDao().downloadedSongs(sourceId, limit)

    /** How many of [sourceId]'s songs can play offline. */
    fun downloadedSongCount(sourceId: Long): Flow<Int> = db.downloadDao().completedCount(sourceId)

    fun downloadedSongsPage(sourceId: Long): Flow<PagingData<AlbumSongItem>> = pager(60) { db.libraryDao().homeDownloadedSongs(sourceId) }

    fun searchAlbums(
        sourceId: Long,
        query: String,
    ): Flow<List<Album>> =
        combine(userPreferences.sortNameMode(), sourceRepository.offline) { mode, downloaded -> mode to downloaded }
            .flatMapLatest { (mode, downloaded) ->
                db.libraryDao().searchAlbums(sourceId, query, SEARCH_RESULT_LIMIT, mode.name, downloaded)
            }

    fun searchArtists(
        sourceId: Long,
        query: String,
    ): Flow<List<Artist>> =
        combine(userPreferences.sortNameMode(), sourceRepository.offline) { mode, downloaded -> mode to downloaded }
            .flatMapLatest { (mode, downloaded) ->
                db.libraryDao().searchArtists(sourceId, query, SEARCH_RESULT_LIMIT, mode.name, downloaded)
            }

    fun searchPlaylists(
        sourceId: Long,
        query: String,
    ): Flow<List<Playlist>> =
        sourceRepository.offline.flatMapLatest { downloaded ->
            db.libraryDao().searchPlaylists(sourceId, query, SEARCH_RESULT_LIMIT, downloaded)
        }

    fun searchSongs(
        sourceId: Long,
        query: String,
    ): Flow<List<AlbumSongItem>> =
        combine(userPreferences.sortNameMode(), sourceRepository.offline) { mode, downloaded -> mode to downloaded }
            .flatMapLatest { (mode, downloaded) ->
                db.libraryDao().searchSongs(sourceId, query, SEARCH_RESULT_LIMIT, mode.name, downloaded)
            }

    fun downloadedAlbumsPage(sourceId: Long): Flow<PagingData<Album>> = pager(40) { db.libraryDao().downloadedAlbums(sourceId) }

    fun downloadedArtistsPage(sourceId: Long): Flow<PagingData<Artist>> = pager(60) { db.libraryDao().downloadedArtists(sourceId) }

    fun songsByGenre(
        sourceId: Long,
        genre: String,
    ): Flow<PagingData<AlbumSongItem>> = pager(60) { db.libraryDao().songsByGenre(sourceId, genre) }

    suspend fun genreSongOrdinal(
        sourceId: Long,
        genre: String,
        sortName: String,
        id: String,
    ): Long = db.libraryDao().genreSongOrdinal(sourceId, genre, sortName, id)

    suspend fun downloadedSongOrdinal(
        sourceId: Long,
        id: String,
    ): Long = db.libraryDao().downloadedSongOrdinal(sourceId, id)

    suspend fun starredSongOrdinal(
        sourceId: Long,
        id: String,
    ): Long = db.libraryDao().starredSongOrdinal(sourceId, id)

    fun albumsByDecade(
        sourceId: Long,
        decade: Long,
    ): Flow<PagingData<Album>> = pager(40) { db.libraryDao().albumsByDecade(sourceId, decade, decade + 10) }

    fun homeRecentlyPlayedAlbums(sourceId: Long): Flow<PagingData<Album>> = pager(40) { db.libraryDao().homeRecentlyPlayedAlbums(sourceId) }

    fun homeRecentlyAddedAlbums(sourceId: Long): Flow<PagingData<Album>> = pager(40) { db.libraryDao().homeRecentlyAddedAlbums(sourceId) }

    fun homeRecentlyPlayedArtists(sourceId: Long): Flow<PagingData<Artist>> =
        pager(60) { db.libraryDao().homeRecentlyPlayedArtists(sourceId) }

    fun homeMostPlayedArtists(sourceId: Long): Flow<PagingData<Artist>> = pager(60) { db.libraryDao().homeMostPlayedArtists(sourceId) }

    fun albums(
        sourceId: Long,
        sort: AlbumSort,
        descending: Boolean,
        starred: StarredFilter,
        search: String,
        downloaded: Boolean,
    ): Flow<PagingData<Album>> =
        userPreferences.sortNameMode().flatMapLatest { mode ->
            pager(40, enablePlaceholders = true) {
                val dao = db.libraryDao()
                val query =
                    albumsPageQuery(
                        sourceId = sourceId,
                        starredFilter = starred.ordinal,
                        search = search,
                        sort = sort,
                        descending = descending,
                        downloaded = downloaded,
                        sortNameMode = mode,
                    )
                if (downloaded) dao.downloadedAlbumsPaging(query) else dao.albumsPaging(query)
            }
        }

    fun letterBuckets(
        sourceId: Long,
        tab: LibraryListTab,
        query: ListQuery,
        search: String,
    ): Flow<List<LetterBucket>> =
        // Albums, Artists and Songs all call their name sort "Name"; only that sort has a letter index.
        if (query.sort != AlbumSort.Name.name || tab !in LETTER_INDEXED_LISTS) {
            flowOf(emptyList())
        } else {
            userPreferences.sortNameMode().flatMapLatest { mode ->
                db.libraryDao().letterBuckets(letterBucketsQuery(sourceId, tab, query, search, mode))
            }
        }

    fun artists(
        sourceId: Long,
        sort: ArtistSort,
        descending: Boolean,
        starred: StarredFilter,
        search: String,
        downloaded: Boolean,
    ): Flow<PagingData<Artist>> =
        userPreferences.sortNameMode().flatMapLatest { mode ->
            pager(60, enablePlaceholders = true) {
                val dao = db.libraryDao()
                val query =
                    artistsPageQuery(
                        sourceId = sourceId,
                        starredFilter = starred.ordinal,
                        search = search,
                        sort = sort,
                        descending = descending,
                        downloaded = downloaded,
                        sortNameMode = mode,
                    )
                if (downloaded) dao.downloadedArtistsPaging(query) else dao.artistsPaging(query)
            }
        }

    fun playlists(
        sourceId: Long,
        sort: PlaylistSort,
        descending: Boolean,
        search: String,
        downloaded: Boolean,
    ): Flow<PagingData<Playlist>> =
        pager(40) {
            val dao = db.libraryDao()
            val query =
                playlistsPageQuery(
                    sourceId = sourceId,
                    search = search,
                    sort = sort,
                    descending = descending,
                    downloaded = downloaded,
                )
            if (downloaded) dao.downloadedPlaylistsPaging(query) else dao.playlistsPaging(query)
        }

    /** The Library's Songs list; [spec] is also what playing from it queues, so both read the same rows. */
    fun songs(
        sourceId: Long,
        spec: SongListSpec,
    ): Flow<PagingData<AlbumSongItem>> =
        // Placeholders keep a row's index equal to its position in the list, which is where playing it starts.
        pager(60, enablePlaceholders = true) {
            val dao = db.libraryDao()
            val query = songsPageQuery(sourceId, spec)
            if (spec.downloaded) dao.downloadedSongsPaging(query) else dao.songsPaging(query)
        }

    internal fun favoriteSongsPreview(
        sourceId: Long,
        spec: SongListSpec,
        limit: Int,
    ): Flow<List<AlbumSongItem>> = db.libraryDao().observeFavoriteSongs(songsPageQuery(sourceId, spec, offset = 0, limit = limit))

    /** The Genres or Labels list. Offline ([downloaded]) it counts only what has a download. */
    fun albumCollections(
        sourceId: Long,
        kind: AlbumCollectionKind,
        sort: CollectionSort,
        descending: Boolean,
        search: String,
        downloaded: Boolean,
    ): Flow<PagingData<AlbumCollectionSummary>> =
        pager(60) {
            db.libraryDao().albumCollectionsPaging(
                albumCollectionsPageQuery(sourceId, kind, sort, descending, search, downloaded),
            )
        }

    internal fun genreGroups(
        sourceId: Long,
        sort: CollectionSort,
        descending: Boolean,
        search: String,
        downloaded: Boolean,
        main: String? = null,
    ): Flow<PagingData<AlbumCollectionSummary>> =
        genreMapping(sourceId).flatMapLatest { mapping ->
            pager(60) {
                db.libraryDao().albumCollectionsPaging(genreGroupsQuery(sourceId, mapping, sort, descending, search, downloaded, main))
            }
        }

    private fun genreMapping(sourceId: Long) = db.libraryDao().genreTags(sourceId).map(::genreMapping)

    internal fun genreTags(
        sourceId: Long,
        main: String,
        style: String?,
    ) = genreMapping(sourceId).map { mapping ->
        mapping.filter { it.main == main && (style == null || it.style == style) }.map { it.tag }
    }

    internal fun genreAlbumSummary(
        sourceId: Long,
        genre: String,
        downloaded: Boolean,
    ): Flow<AlbumCollectionSummary> =
        genreTags(sourceId, genre, style = null).distinctUntilChanged().flatMapLatest { tags ->
            db.libraryDao().genreAlbumSummary(genreAlbumSummaryQuery(sourceId, genre, tags, downloaded))
        }

    internal fun homeGenreShelves(
        sourceId: Long,
        day: Long,
        downloaded: Boolean,
    ): Flow<List<HomeGenreShelf>> =
        genreMapping(sourceId).distinctUntilChanged().flatMapLatest { mapping ->
            db.libraryDao().homeGenreAlbums(homeGenreAlbumsQuery(sourceId, mapping, day, downloaded)).map { rows ->
                rows.groupBy({ it.shelfGenre }, { it.album }).map { (genre, albums) -> HomeGenreShelf(genre, albums) }
            }
        }

    internal fun groupedGenreAlbums(
        sourceId: Long,
        spec: SongListSpec,
    ): Flow<PagingData<Album>> =
        pager(40) {
            db.libraryDao().collectionAlbumsPaging(
                groupedGenreAlbumsQuery(
                    sourceId,
                    checkNotNull(spec.albumGenreTags),
                    spec.downloaded,
                    spec.albumSort,
                    spec.descending,
                    spec.sortNameMode,
                ),
            )
        }

    /** The albums in one genre or from one label. */
    fun collectionAlbums(
        sourceId: Long,
        kind: AlbumCollectionKind,
        name: String,
        downloaded: Boolean,
    ): Flow<PagingData<Album>> =
        pager(40) { db.libraryDao().collectionAlbumsPaging(collectionAlbumsQuery(sourceId, kind, name, downloaded)) }

    fun album(
        sourceId: Long,
        albumId: String,
    ): Flow<Album?> = db.libraryDao().album(sourceId, albumId)

    fun artist(
        sourceId: Long,
        artistId: String,
    ): Flow<Artist?> = db.libraryDao().artist(sourceId, artistId)

    fun artistName(
        sourceId: Long,
        artistId: String,
    ): Flow<String?> = db.libraryDao().artistName(sourceId, artistId)

    fun artistLikedSongs(
        sourceId: Long,
        artistId: String,
        artistName: String?,
        downloadedOnly: Boolean,
    ): Flow<List<AlbumSongItem>> =
        db.libraryDao().artistLikedSongs(sourceId, artistId, artistName?.let(::artistNamePattern), downloadedOnly, LIKED_SONGS_LIMIT)

    fun artistBio(
        sourceId: Long,
        artistId: String,
    ): Flow<ArtistBio?> =
        db
            .libraryDao()
            .artistBio(sourceId, artistId)
            .map { bio -> bio?.copy(biography = normalizeBiography(bio.biography)) }

    suspend fun refreshArtistBio(
        sourceId: Long,
        artistId: String,
    ): Result<Unit> =
        try {
            val fetched = normalizeBiography(sourceRepository.artistBiography(sourceId, artistId))
            val current = db.libraryDao().artistBioOnce(sourceId, artistId)
            // An empty response can mean the metadata provider is temporarily down, so keep the
            // cached biography instead of erasing it.
            val biography = fetched ?: current?.biography
            if (current == null || current.biography != biography) {
                db.libraryDao().upsertArtistBio(ArtistBio(sourceId, artistId, biography))
            }
            Result.success(Unit)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            Log.w("artist", "failed to refresh bio for $artistId", failure)
            Result.failure(failure)
        }

    fun song(
        sourceId: Long,
        songId: String,
    ): Flow<Song?> = db.libraryDao().song(sourceId, songId)

    fun songGenres(
        sourceId: Long,
        songId: String,
    ): Flow<List<String>> = db.libraryDao().songGenres(sourceId, songId)

    suspend fun bumpPlayCounts(
        songId: String,
        at: Long,
    ) {
        val sourceId = sourceRepository.activeSourceIdOnce() ?: return
        db.libraryDao().bumpPlayCounts(sourceId, songId, at)
    }

    fun artistAlbums(
        sourceId: Long,
        artistId: String,
        downloaded: Boolean = false,
    ): Flow<ArtistAlbums> {
        val albums =
            if (downloaded) {
                db.libraryDao().albumsForArtistDownloaded(sourceId, artistId)
            } else {
                db.libraryDao().albumsForArtist(sourceId, artistId)
            }
        return combine(
            albums,
            db.libraryDao().albumCreditAlbumIds(sourceId, artistId),
            db.libraryDao().artistReleaseTypes(sourceId, artistId),
        ) { list, creditIds, releaseTypes ->
            val credits = creditIds.toHashSet()
            val types = releaseTypes.groupBy({ it.albumId }, { it.type })
            val (albumCredits, appearances) = list.partition { it.id in credits }
            ArtistAlbums(
                albumCredits = albumCredits.map { album -> types[album.id]?.let { album.copy(releaseTypes = it) } ?: album },
                appearances = appearances,
            )
        }
    }

    fun artistCoverArts(
        sourceId: Long,
        artistId: String,
    ): Flow<List<String>> = db.libraryDao().artistCoverArts(sourceId, artistId)

    fun albumDiscs(
        sourceId: Long,
        albumId: String,
    ): Flow<List<Disc>> = db.libraryDao().discs(sourceId, albumId)

    /** The album page's genre and label chips, from Room only; offline, genres count downloaded songs only. */
    fun albumFacets(
        sourceId: Long,
        albumId: String,
        offline: Boolean,
    ): Flow<AlbumFacets> =
        combine(
            db.libraryDao().albumGenres(sourceId, albumId, offline, AlbumFacets.MAX_GENRES),
            db.libraryDao().albumLabels(sourceId, albumId),
        ) { genres, labels -> AlbumFacets(genres, labels.firstOrNull { it.isNotBlank() }) }

    fun albumSongs(
        sourceId: Long,
        albumId: String,
        downloaded: Boolean = false,
    ): Flow<List<Song>> =
        if (downloaded) {
            db.libraryDao().songsByAlbumDownloaded(sourceId, albumId)
        } else {
            db.libraryDao().songsByAlbum(sourceId, albumId)
        }

    suspend fun albumSongOrdinal(
        sourceId: Long,
        albumId: String,
        songId: String,
    ): Long = db.queueDao().albumRank(sourceId, albumId, songId) ?: 0L

    fun playlist(
        sourceId: Long,
        playlistId: String,
    ): Flow<Playlist?> = db.libraryDao().playlist(sourceId, playlistId)

    fun playlistSongs(
        sourceId: Long,
        playlistId: String,
        downloaded: Boolean = false,
    ): Flow<PagingData<PlaylistSongItem>> =
        pager(60) {
            if (downloaded) {
                db.libraryDao().playlistSongsDownloaded(sourceId, playlistId)
            } else {
                db.libraryDao().playlistSongs(sourceId, playlistId)
            }
        }

    /** Count and length of the songs the playlist page shows; offline, only the downloaded ones. */
    fun playlistTotals(
        sourceId: Long,
        playlistId: String,
        downloaded: Boolean,
    ): Flow<ListTotals> = db.libraryDao().playlistTotals(sourceId, playlistId, downloaded)

    /** How many of the playlist's entries belong to libraries that are turned off. */
    fun playlistHiddenCount(
        sourceId: Long,
        playlistId: String,
    ): Flow<Int> = db.libraryDao().playlistHiddenCount(sourceId, playlistId)

    /**
     * The server position of the shown entry one step from [position] ([step] -1 is up, 1 is down), skipping
     * entries of hidden libraries, or null when there is none.
     */
    suspend fun shownPlaylistNeighbour(
        sourceId: Long,
        playlistId: String,
        position: Long,
        step: Int,
    ): Long? =
        if (step < 0) {
            db.libraryDao().previousShownPlaylistPosition(sourceId, playlistId, position)
        } else {
            db.libraryDao().nextShownPlaylistPosition(sourceId, playlistId, position)
        }

    /** How many artists, albums, songs and playlists the mirror holds for [sourceId]. */
    fun libraryCounts(sourceId: Long): Flow<LibraryCounts> = db.libraryDao().libraryCounts(sourceId)

    private val starLock = Mutex()

    fun star(
        type: StarType,
        id: String,
        starred: Boolean,
    ) {
        scope.launch { setStar(type, id, starred) }
    }

    fun toggleStar(
        type: StarType,
        id: String,
        expectedSourceId: Long? = null,
    ) {
        scope.launch {
            starLock.withLock {
                val sourceId = sourceRepository.activeSourceIdOnce() ?: return@withLock
                if (expectedSourceId != null && expectedSourceId != sourceId) return@withLock
                setStarLocked(type, id, starredValue(sourceId, type, id) == null)
            }
        }
    }

    suspend fun setStar(
        type: StarType,
        id: String,
        starred: Boolean,
    ): Result<Unit> = starLock.withLock { setStarLocked(type, id, starred) }

    private suspend fun setStarLocked(
        type: StarType,
        id: String,
        starred: Boolean,
    ): Result<Unit> {
        val sourceId = sourceRepository.activeSourceIdOnce()
        if (sourceId == null) {
            return Result.failure(IllegalStateException("No active server"))
        }
        val previous = starredValue(sourceId, type, id)
        updateStarred(sourceId, type, id, if (starred) System.currentTimeMillis() else null)
        val action = if (starred) "star" else "unstar"
        return try {
            serverActions.setStar(type, id, starred)
            Log.i("star", "$action ${type.name.lowercase()} $id")
            Result.success(Unit)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            withContext(NonCancellable) { updateStarred(sourceId, type, id, previous) }
            showMessage(UiMessage(R.string.star_update_failed))
            Log.w("star", "failed to $action ${type.name.lowercase()} $id", failure)
            Result.failure(failure)
        }
    }

    private suspend fun starredValue(
        sourceId: Long,
        type: StarType,
        id: String,
    ): Long? =
        when (type) {
            StarType.Song -> song(sourceId, id).first()?.starred
            StarType.Album -> album(sourceId, id).first()?.starred
            StarType.Artist -> artist(sourceId, id).first()?.starred
        }

    private suspend fun updateStarred(
        sourceId: Long,
        type: StarType,
        id: String,
        starred: Long?,
    ) {
        val dao = db.libraryDao()
        when (type) {
            StarType.Song -> dao.setSongStar(sourceId, id, starred)
            StarType.Album -> dao.setAlbumStar(sourceId, id, starred)
            StarType.Artist -> dao.setArtistStar(sourceId, id, starred)
        }
    }

    private fun <T : Any> pager(
        pageSize: Int,
        enablePlaceholders: Boolean = false,
        source: () -> PagingSource<Int, T>,
    ): Flow<PagingData<T>> =
        Pager(
            config = PagingConfig(pageSize = pageSize, enablePlaceholders = enablePlaceholders),
            pagingSourceFactory = source,
        ).flow
}

const val SEARCH_RESULT_LIMIT = 50

private val LETTER_INDEXED_LISTS = setOf(LibraryListTab.Albums, LibraryListTab.Artists, LibraryListTab.Songs)

internal fun normalizeBiography(value: String?): String? =
    value
        ?.replace("\r\n", "\n")
        ?.replace('\r', '\n')
        ?.replace(Regex(" {3,}"), "\n\n")
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
