package com.subtracks.data.db

import androidx.paging.PagingSource
import androidx.room3.Transactor
import androidx.room3.useWriterConnection
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.subtracks.data.listenbrainz.HistoryListen
import com.subtracks.data.listenbrainz.ListenTrack
import com.subtracks.data.model.Artist
import com.subtracks.data.model.ArtistRef
import com.subtracks.data.model.DownloadStatus
import com.subtracks.data.model.PinKind
import com.subtracks.data.model.Playlist
import com.subtracks.data.model.PlaylistSong
import com.subtracks.data.model.SongDownload
import com.subtracks.data.model.Source
import com.subtracks.data.model.latestRelease
import com.subtracks.data.prefs.AlbumSort
import com.subtracks.data.prefs.LibraryListTab
import com.subtracks.data.prefs.ListQuery
import com.subtracks.data.prefs.PlaylistSort
import com.subtracks.data.prefs.SortNameMode
import com.subtracks.data.repo.MusicFolderRepository
import com.subtracks.data.wrapped.DeviceWrappedHistory
import com.subtracks.data.wrapped.WrappedListenMatcher
import com.subtracks.data.wrapped.WrappedPeriod
import com.subtracks.data.wrapped.WrappedRecap
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset

@RunWith(AndroidJUnit4::class)
class LibraryVisibilityTest {
    @Test
    fun togglingOfflineFiltersReadsAndInvalidatesFlowAndPaging() =
        runBlocking {
            val db = createFileTestDatabase("visibility.db")
            try {
                val id = db.sourcesDao().insertSource(Source(name = "test", address = "http://localhost", isActive = true, createdAt = 0))
                db.useWriterConnection { writer ->
                    writer.execute("INSERT INTO music_folders (sourceId, id, name, position) VALUES ($id, 'a', 'A', 0), ($id, 'b', 'B', 1)")
                    for ((folder, name) in listOf("a" to "Alpha", "b" to "Beta")) {
                        writer.execute(
                            "INSERT INTO library_albums " +
                                "(sourceId, id, artistId, name, sortName, created, songCount, " +
                                "starred, played, libraryId, coverArt, year) " +
                                "VALUES ($id, '$folder', 'shared', '$name Album', '$name Album', " +
                                "1, 1, 1, 1, '$folder', '$folder-art', ${if (folder == "a") 2000 else 2020})",
                        )
                        writer.execute(
                            "INSERT INTO library_songs (sourceId, id, albumId, title, libraryId, starred, playCount, played) " +
                                "VALUES ($id, '$folder', '$folder', '$name Track', '$folder', 1, 5, 1)",
                        )
                        writer.execute("INSERT INTO library_song_genres VALUES ($id, '$folder', 0, '$name')")
                        writer.execute("INSERT INTO library_discs VALUES ($id, '$folder', 1, '$name')")
                        writer.execute("INSERT INTO library_album_labels VALUES ($id, '$folder', 0, '$name')")
                        writer.execute("INSERT INTO library_album_release_types VALUES ($id, '$folder', 0, 'album')")
                        writer.execute("INSERT INTO library_album_artists VALUES ($id, '$folder', 0, 'shared', 'Shared')")
                        writer.execute("INSERT INTO library_song_artists VALUES ($id, '$folder', 0, 'shared', 'Shared')")
                        val guest = if (folder == "a") "featured" else "hidden"
                        writer.execute("INSERT INTO library_song_artists VALUES ($id, '$folder', 1, '$guest', '$guest')")
                    }
                }
                db.useWriterConnection { writer ->
                    writer.execute(
                        "INSERT INTO library_songs (sourceId, id, albumId, title, libraryId, playCount, played) " +
                            "VALUES ($id, 'bonus', 'a', 'Bonus', 'b', 3, 2)",
                    )
                }
                val dao = db.libraryDao()
                val repository = MusicFolderRepository(db)
                val download = SongDownload(id, "b", DownloadStatus.Completed)
                db.downloadDao().upsert(download)
                db.downloadDao().upsert(SongDownload(id, "a", DownloadStatus.Completed))
                dao.upsertArtists(listOf("shared", "featured", "hidden", "uncredited").map { Artist(id, it, it, 0, null) })
                dao.replacePlaylist(
                    Playlist(id, "hidden-download", "Mix", null, null, 0, 1),
                    listOf(PlaylistSong(id, "hidden-download", "b", 0)),
                )
                db.pinDao().pin(id, PinKind.Playlist, "hidden-download")
                db.searchHistoryDao().upsert(id, PinKind.Playlist, "hidden-download", 1)
                assertEquals(2, db.downloadDao().completedCount(id).first())
                assertEquals(0L, dao.libraryCounts(id).first().hiddenDownloads)
                dao.recomputeAggregates(id)
                db.sourcesDao().setCreditsStale(id, false)
                db.topSongsDao().replace(id, "shared", listOf("b", "a"), 1)
                assertEquals(2L, dao.artistOnce(id, "shared")?.albumCount)
                assertEquals("b", latestRelease(dao.albumsForArtist(id, "shared").first())?.id)
                assertEquals(
                    8L,
                    dao
                        .albumsForArtist(id, "shared")
                        .first()
                        .single { it.id == "a" }
                        .playCount,
                )
                assertEquals(false, dao.artistOnce(id, "uncredited")?.credited)
                assertEquals(listOf("hidden"), dao.searchArtists(id, "hidden", 10).first().map { it.id })
                assertTrue(
                    db
                        .mixDao()
                        .artistPickPlayed(id)
                        .first()
                        .any { it.id == "hidden" },
                )
                assertTrue(
                    db
                        .mixDao()
                        .stationArtists(id)
                        .first()
                        .any { it.id == "hidden" },
                )
                val query = albumsPageQuery(id, 0, "", AlbumSort.Name, descending = false, downloaded = false)
                val page = dao.albumsPaging(query)
                val params = PagingSource.LoadParams.Refresh<Int>(null, 20, false)
                val invalidated = Channel<Unit>(Channel.UNLIMITED)
                page.registerInvalidatedCallback { invalidated.trySend(Unit) }
                val initial = page.load(params) as PagingSource.LoadResult.Page
                assertEquals(listOf("a", "b"), initial.data.map { it.id })
                val discography = Channel<List<String>>(Channel.UNLIMITED)
                val observer = launch { dao.albumsForArtist(id, "shared").collect { discography.send(it.map { album -> album.id }) } }
                try {
                    withTimeout(10_000) {
                        assertEquals(setOf("a", "b"), discography.receive().toSet())
                        assertTrue(repository.setEnabled(id, "b", false))
                        assertEquals(listOf("a"), discography.receive())
                        val artists = dao.artistPages(id, 0, "").load(params) as PagingSource.LoadResult.Page
                        assertEquals(setOf("featured", "shared"), artists.data.map { it.id }.toSet())
                        assertTrue(dao.searchArtists(id, "hidden", 10).first().isEmpty())
                        db.sourcesDao().setCreditsStale(id, true)
                        assertTrue(dao.searchArtists(id, "hidden", 10).first().isEmpty())
                        db.sourcesDao().setCreditsStale(id, false)
                        assertTrue(
                            db
                                .mixDao()
                                .artistPickPlayed(id)
                                .first()
                                .none { it.id == "hidden" },
                        )
                        assertTrue(
                            db
                                .mixDao()
                                .stationArtists(id)
                                .first()
                                .none { it.id == "hidden" },
                        )
                        val shared = requireNotNull(dao.artistOnce(id, "shared"))
                        assertEquals(1L, shared.albumCount)
                        assertEquals(5L, shared.playCount)
                        val visibleAlbums = dao.albumsForArtist(id, "shared").first()
                        assertEquals("a", latestRelease(visibleAlbums)?.id)
                        assertEquals(5L, visibleAlbums.single().playCount)
                        assertEquals(false, dao.artistOnce(id, "uncredited")?.credited)
                        assertEquals(listOf("a-art"), shared.coverArts)
                        assertEquals(listOf("a-art"), shared.downloadedCoverArts)
                        assertEquals(listOf("a"), dao.albumsForArtist(id, "featured").first().map { it.id })
                        assertTrue(dao.albumCreditAlbumIds(id, "featured").first().isEmpty())
                        assertEquals(listOf("a"), dao.artistLikedSongs(id, "featured", null, false, 10).first().map { it.song.id })
                        assertEquals(listOf("a"), dao.artistLikedSongs(id, "shared", null, false, 10).first().map { it.song.id })
                        assertEquals(
                            listOf("a"),
                            db
                                .topSongsDao()
                                .songs(id, "shared", false)
                                .first()
                                .map { it.song.id },
                        )
                        invalidated.receive()
                        assertEquals(listOf("a"), (dao.albumsPaging(query).load(params) as PagingSource.LoadResult.Page).data.map { it.id })
                        assertEquals(listOf("a"), dao.favoriteAlbums(id, 10).first().map { it.id })
                        assertEquals(listOf("a"), dao.recentlyPlayedAlbums(id, 10).first().map { it.id })
                        assertEquals(listOf("a"), dao.recentlyAddedAlbums(id, 10).first().map { it.id })
                        assertEquals(listOf("a"), dao.searchAlbums(id, "Album", 10).first().map { it.id })
                        assertEquals(1, dao.searchSongs(id, "Track", 10).first().size)
                        assertEquals(listOf("Alpha"), dao.genreTags(id).first())
                        assertTrue(dao.discs(id, "b").first().isEmpty())
                        val buckets = letterBucketsQuery(id, LibraryListTab.Albums, ListQuery("Name"), "", SortNameMode.SortName)
                        assertEquals(listOf("A"), dao.letterBuckets(buckets).first().map { it.letter })
                        assertEquals(download, db.downloadDao().find(id, "b"))
                        assertEquals(1, db.downloadDao().completedCount(id).first())
                        val offlinePins = db.pinDao().downloadedPins(id).load(params) as PagingSource.LoadResult.Page
                        assertTrue(offlinePins.data.isEmpty())
                        assertTrue(dao.searchPlaylists(id, "Mix", 10, downloaded = true).first().isEmpty())
                        assertTrue(
                            db
                                .searchHistoryDao()
                                .recent(id, downloaded = true)
                                .first()
                                .isEmpty(),
                        )
                        assertEquals(false, dao.hasDownloadedPlaylists(id, "").first())
                        assertEquals(1L, dao.libraryCounts(id).first().hiddenDownloads)
                        assertEquals(
                            listOf("a"),
                            db
                                .downloadDao()
                                .downloadedSongs(id)
                                .first()
                                .map { it.songId },
                        )
                        assertTrue(repository.setEnabled(id, "b", true))
                        assertEquals(setOf("a", "b"), discography.receive().toSet())
                        assertEquals(2, db.downloadDao().completedCount(id).first())
                        assertEquals(0L, dao.libraryCounts(id).first().hiddenDownloads)
                        val restoredPins = db.pinDao().downloadedPins(id).load(params) as PagingSource.LoadResult.Page
                        assertEquals(listOf("hidden-download"), restoredPins.data.map { it.refId })
                        assertEquals(listOf("hidden-download"), dao.searchPlaylists(id, "Mix", 10, downloaded = true).first().map { it.id })
                        assertEquals(
                            listOf("hidden-download"),
                            db
                                .searchHistoryDao()
                                .recent(id, downloaded = true)
                                .first()
                                .map { it.refId },
                        )
                        assertEquals(true, dao.hasDownloadedPlaylists(id, "").first())
                        val playlistQuery = playlistsPageQuery(id, "", PlaylistSort.Name, descending = false, downloaded = true)
                        dao.replacePlaylist(
                            Playlist(id, "mixed", "Both", null, null, 0, 1),
                            listOf(PlaylistSong(id, "mixed", "a", 0), PlaylistSong(id, "mixed", "b", 1)),
                        )
                        val playlistPage = dao.downloadedPlaylistsPaging(playlistQuery)
                        val playlistInvalidated = Channel<Unit>(Channel.CONFLATED)
                        playlistPage.registerInvalidatedCallback { playlistInvalidated.trySend(Unit) }
                        val beforeHide = playlistPage.load(params) as PagingSource.LoadResult.Page
                        assertEquals(2L, beforeHide.data.single { it.id == "mixed" }.songCount)
                        assertTrue(repository.setEnabled(id, "b", false))
                        playlistInvalidated.receive()
                        val afterHide = dao.downloadedPlaylistsPaging(playlistQuery).load(params) as PagingSource.LoadResult.Page
                        assertEquals(listOf("mixed" to 1L), afterHide.data.map { it.id to it.songCount })
                        assertEquals(listOf("a"), discography.receive())
                        assertTrue(repository.setEnabled(id, "b", true))
                        assertEquals(setOf("a", "b"), discography.receive().toSet())
                        assertEquals(listOf("A", "B"), dao.letterBuckets(buckets).first().map { it.letter })
                        assertEquals(2, dao.searchSongs(id, "Track", 10).first().size)
                        val restored = requireNotNull(dao.artistOnce(id, "shared"))
                        assertEquals(2L, restored.albumCount)
                        assertEquals(13L, restored.playCount)
                        assertEquals(
                            8L,
                            dao
                                .albumsForArtist(id, "shared")
                                .first()
                                .single { it.id == "a" }
                                .playCount,
                        )
                        assertEquals(setOf("a-art", "b-art"), restored.downloadedCoverArts.toSet())
                    }
                } finally {
                    observer.cancel()
                }
            } finally {
                db.close()
            }
        }

    @Test
    fun wrappedRecapTracksVisibleDeviceHistory() =
        runBlocking {
            val db = createFileTestDatabase("wrapped-visibility.db")
            try {
                val id = db.sourcesDao().insertSource(Source(name = "test", address = "http://localhost", isActive = true, createdAt = 0))
                val other = db.sourcesDao().insertSource(Source(name = "other", address = "http://other", isActive = false, createdAt = 0))
                db.useWriterConnection { writer ->
                    writer.execute("INSERT INTO music_folders (sourceId, id, name, position) VALUES ($id, 'a', 'A', 0), ($id, 'b', 'B', 1)")
                    writer.execute(
                        "INSERT INTO library_songs (sourceId, id, albumId, artistId, title, album, artist, libraryId, duration) VALUES " +
                            "($id, 'a', 'album-a', 'artist-a', 'Alpha', 'Album A', 'Artist A', 'a', 60), " +
                            "($id, 'b', 'album-b', 'artist-b', 'Beta', 'Album B', 'Artist B', 'b', 120), " +
                            "($id, 'pruned', NULL, NULL, 'Pruned', NULL, NULL, 'a', NULL), " +
                            "($other, 'b', NULL, NULL, 'Other server', NULL, NULL, NULL, 600)",
                    )
                    writer.execute(
                        "INSERT INTO library_song_genres VALUES ($id, 'a', 0, 'Jazz'), ($id, 'a', 1, 'Fusion'), ($id, 'b', 0, 'Rock')",
                    )
                }
                val dao = db.libraryDao()
                val year = WrappedPeriod.Year(2025)
                val today = LocalDate.of(2026, 1, 1)
                val zone = ZoneOffset.UTC
                val bounds = year.bounds(today, zone)
                dao.insertPlayEvent(id, "a", bounds.from - 1)
                dao.insertPlayEvent(id, "a", bounds.from)
                dao.insertPlayEvent(id, "b", bounds.from + 1)
                dao.insertPlayEvent(id, "pruned", bounds.from + 2)
                dao.insertPlayEvent(id, "b", bounds.until)
                dao.insertPlayEvent(other, "b", bounds.from - 2)
                dao.deleteSongs(id, listOf("pruned"))

                val history = DeviceWrappedHistory(db.playEventDao())
                val updates = Channel<WrappedRecap>(Channel.UNLIMITED)
                val observer = launch { history.recap(id, year, today, zone).collect { updates.send(it) } }
                val folders = MusicFolderRepository(db)
                try {
                    withTimeout(10_000) {
                        val both = updates.receive()
                        assertEquals(3, both.playCount)
                        assertEquals(180_000L, both.listenedMs)
                        assertEquals("Rock", both.dominantGenre)
                        assertEquals("Pruned", both.last?.title)
                        assertEquals(listOf("album-b", "album-a"), both.topAlbums.map { it.id })
                        assertEquals(listOf("artist-b", "artist-a"), both.topArtists.map { it.id })

                        assertTrue(folders.setEnabled(id, "b", false))
                        val visible = updates.receive()
                        assertEquals(2, visible.playCount)
                        assertEquals(60_000L, visible.listenedMs)
                        assertEquals("Jazz", visible.dominantGenre)
                        assertEquals(setOf("a", "pruned"), visible.topTracks.map { it.id }.toSet())
                        assertEquals(5L, db.playEventDao().count(id))

                        assertTrue(folders.setEnabled(id, "b", true))
                        assertEquals(both, updates.receive())

                        assertEquals(bounds.from - 1, history.oldestPlayAt(id, bounds.until).first())
                        assertTrue(folders.setEnabled(id, "a", false))
                        assertEquals(bounds.from + 1, history.oldestPlayAt(id, bounds.until).first())
                        assertEquals(null, history.oldestPlayAt(id, bounds.from - 2).first())
                    }
                } finally {
                    observer.cancel()
                }
            } finally {
                db.close()
            }
        }

    @Test
    fun wrappedListensMatchWithinSourceAndExcludeHiddenSongs() =
        runBlocking {
            val db = createFileTestDatabase("wrapped-listens.db")
            try {
                val id = db.sourcesDao().insertSource(Source(name = "test", address = "http://localhost", isActive = true, createdAt = 0))
                val other = db.sourcesDao().insertSource(Source(name = "other", address = "http://other", isActive = false, createdAt = 0))
                db.useWriterConnection { writer ->
                    writer.execute("INSERT INTO music_folders (sourceId, id, name, position) VALUES ($id, 'a', 'A', 0), ($id, 'b', 'B', 1)")
                    writer.execute(
                        "INSERT INTO library_songs (sourceId, id, title, artist, libraryId, musicBrainzId, duration) VALUES " +
                            "($id, 'visible', 'Alpha (Take 2)', 'Artist A', NULL, NULL, 60), " +
                            "($id, 'hidden', 'Beta', 'Artist B', 'b', 'recording', 120), " +
                            "($id, 'a-split', 'Duet', 'Artist D', 'a', NULL, 90), " +
                            "($id, 'z-exact', 'Duet', 'Artist D & Guest', 'b', NULL, 100), " +
                            "($other, 'foreign', 'Outside', 'Artist C', NULL, NULL, 600)",
                    )
                    writer.execute("INSERT INTO library_song_genres VALUES ($id, 'visible', 0, 'Jazz')")
                }
                val library = db.libraryDao()
                val credited = requireNotNull(library.songOnce(id, "visible"))
                library.upsertSongs(listOf(credited.copy(artists = listOf(ArtistRef("guest", "Coeur d’Artiste")))))
                val matcher = WrappedListenMatcher(library)
                val listens =
                    listOf(
                        HistoryListen(1, ListenTrack("Alpha - Live / Take 2", "Artist A & Guest")),
                        HistoryListen(2, ListenTrack("Renamed Beta", "An Alias"), "RECORDING"),
                        HistoryListen(3, ListenTrack("Duet", "Artist D & Guest")),
                        HistoryListen(4, ListenTrack("Outside", "Artist C", durationMs = 75_000)),
                        HistoryListen(5, ListenTrack("Alpha (Take 2)", "Cœur d’Artiste")),
                        HistoryListen(6, ListenTrack("Outside", "Artist C", durationMs = 120_000)),
                    )
                val both = matcher.plays(id, listens)
                val external = "lb:track:outside|artist c"
                assertEquals(listOf("visible", "hidden", "z-exact", external, "visible", external), both.map { it.trackId })
                assertEquals("Jazz", both.first().genre)
                assertEquals(60_000L, both.first().trackDurationMs)
                assertEquals(75_000L, both[3].trackDurationMs)
                assertEquals(120_000L, both[5].trackDurationMs)

                val folders = MusicFolderRepository(db)
                assertTrue(folders.setEnabled(id, "b", false))
                assertEquals(listOf(both[0], both[3], both[4], both[5]), matcher.plays(id, listens))
                assertTrue(folders.setEnabled(id, "b", true))
                assertEquals(both, matcher.plays(id, listens))
            } finally {
                db.close()
            }
        }

    private suspend fun Transactor.execute(sql: String) {
        usePrepared(sql) { it.step() }
    }

    @Test
    fun daoReadsUseVisibilityViewsUnlessTheyMaintainTheMirror() {
        val root = listOf(File("src/main/kotlin"), File("app/src/main/kotlin")).first(File::isDirectory)
        val allowed =
            mapOf(
                "LibraryDao.kt" to
                    setOf(
                        "FROM library_artists AS artists",
                        "FROM library_artists mirrored WHERE mirrored.sourceId = :sourceId",
                        "SELECT id FROM library_artists WHERE sourceId = :sourceId AND id > :afterId",
                        "FROM library_album_artists WHERE sourceId = artists.sourceId",
                        "FROM library_song_artists WHERE sourceId = artists.sourceId",
                        "FROM library_album_artists aa",
                        "FROM library_song_artists sa",
                        "FROM library_albums a JOIN library_album_artists credit",
                        "FROM library_songs s JOIN library_song_artists credit",
                        "SELECT id FROM library_albums WHERE sourceId = :sourceId AND id > :afterId",
                        "SELECT id FROM library_songs WHERE sourceId = :sourceId AND id > :afterId",
                        "SELECT id, title, musicBrainzId FROM library_songs",
                        "SELECT id, artist, artistId, album, artists FROM library_songs WHERE sourceId = :sourceId AND id IN (:ids)",
                        "SELECT albumId, disc FROM library_discs WHERE sourceId = :sourceId",
                        "JOIN library_songs mirrored ON mirrored.sourceId = playlist_songs.sourceId",
                    ),
                "QueueDao.kt" to
                    setOf(
                        "FROM library_songs WHERE sourceId = :sourceId AND id = :songId",
                        "FROM library_songs songs ",
                        "LEFT JOIN library_albums albums ON albums.sourceId = songs.sourceId",
                    ),
                "MixDao.kt" to setOf("SELECT id, artistId FROM library_songs WHERE sourceId = :sourceId AND id IN (:ids)"),
                "PlayEventDao.kt" to setOf("SELECT 1 FROM library_songs mirrored WHERE mirrored.sourceId = event.sourceId"),
                "SyncService.kt" to setOf("SELECT id, sortName FROM library_artists"),
                "DownloadDao.kt" to
                    setOf(
                        "LEFT JOIN library_songs s ON s.sourceId = d.sourceId AND s.id = d.songId",
                        "LEFT JOIN library_albums al ON al.sourceId = s.sourceId AND al.id = s.albumId",
                    ),
            )
        val baseRead =
            Regex(
                """(?i)(?<!DELETE )\b(?:FROM|JOIN)\s+`?library_(?:artists|albums|songs|discs|album_artists|song_artists|song_genres|album_labels|album_release_types)\b""",
            )
        val leaks =
            root
                .walkTopDown()
                .filter { it.extension == "kt" && it.name != "LibraryVisibility.kt" && it.name != "Migrations.kt" }
                .flatMap { file ->
                    file.readLines().mapIndexedNotNull { index, line ->
                        if (baseRead.containsMatchIn(line) && allowed[file.name].orEmpty().none(line::contains)) {
                            "${file.name}:${index + 1}: ${line.trim()}"
                        } else {
                            null
                        }
                    }
                }.toList()
        assertTrue(leaks.joinToString("\n"), leaks.isEmpty())
    }
}
