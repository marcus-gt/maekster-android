package com.subtracks.data.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.subtracks.TEST_TIMEOUT_MS
import com.subtracks.awaitUntil
import com.subtracks.cancelAndJoinBlocking
import com.subtracks.data.db.SubtracksDatabase
import com.subtracks.data.db.createTestDatabase
import com.subtracks.data.download.ArtworkStore
import com.subtracks.data.model.PlayEvent
import com.subtracks.data.prefs.SyncMode
import com.subtracks.data.prefs.UserPreferences
import com.subtracks.data.prefs.fakeUserPreferences
import com.subtracks.data.repo.NetworkServerActionSink
import com.subtracks.data.repo.QueueRepository
import com.subtracks.data.repo.SourceRepository
import com.subtracks.data.security.FakeCredentialStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Home's recent plays between full syncs (cast plays reach the server through Music Assistant, not maekster). */
@RunWith(AndroidJUnit4::class)
class RecentPlaysTest {
    private lateinit var db: SubtracksDatabase
    private lateinit var sourceRepository: SourceRepository
    private lateinit var manager: SyncManager
    private lateinit var preferences: UserPreferences
    private lateinit var scope: CoroutineScope
    private val server = MockWebServer()

    @Volatile
    private var clock = 1_000_000L

    @Volatile
    private var recent = albumList()

    @Volatile
    private var holdArtists: CountDownLatch? = null

    @Volatile
    private var artistsStarted = CountDownLatch(1)
    private val albumSongs = ConcurrentHashMap<String, String>()
    private val requests = CopyOnWriteArrayList<String>()
    private val albumFetches = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = createTestDatabase()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        sourceRepository =
            SourceRepository(
                db,
                OkHttpClient(),
                fakeUserPreferences(),
                ArtworkStore(File(context.cacheDir, "art")),
                FakeCredentialStore(),
                scope = scope,
            )
        preferences = fakeUserPreferences()
        manager =
            SyncManager(
                db,
                sourceRepository,
                QueueRepository(db),
                NetworkServerActionSink(sourceRepository),
                preferences = preferences,
                scope = scope,
                now = { clock },
                afterCastDelayMs = 200,
            )
        server.dispatcher = dispatcher()
        server.start()
    }

    @After
    fun tearDown() {
        holdArtists?.countDown()
        cancelAndJoinBlocking(scope)
        db.close()
        server.shutdown()
    }

    @Test
    fun aNewerServerPlayMovesTheAlbumAndItsArtistToTheFrontAndSurvivesARecompute() =
        runBlocking {
            seed()
            assertEquals(listOf("al2", "al1"), recentAlbums())
            assertEquals(listOf("ar2", "ar1"), recentArtists())

            recent = albumList(album("al1", T3))
            albumSongs["al1"] = songs(song("s1", "al1", "ar1", T3, playCount = 4))
            assertTrue(manager.refreshRecentPlaysNow(throttled = false))

            assertEquals(listOf("al1", "al2"), recentAlbums())
            assertEquals(listOf("ar1", "ar2"), recentArtists())
            assertEquals(4L, db.libraryDao().songOnce(1, "s1")?.playCount)

            db.libraryDao().recomputeVisibleAggregates(1)
            assertEquals(listOf("al1", "al2"), recentAlbums())
            assertEquals(listOf("ar1", "ar2"), recentArtists())
        }

    @Test
    fun olderServerPlayDataNeverMovesLocalPlayDataBack() =
        runBlocking {
            seed()
            recent = albumList(album("al2", T1))
            assertTrue(manager.refreshRecentPlaysNow(throttled = false))
            assertEquals(emptyList<String>(), albumFetches)
            assertEquals(listOf("al2", "al1"), recentAlbums())

            // The album reads newer, but its song's server values are older than the local ones.
            recent = albumList(album("al1", T3))
            albumSongs["al1"] = songs(song("s1", "al1", "ar1", T0, playCount = 1))
            assertTrue(manager.refreshRecentPlaysNow(throttled = false))
            val song = checkNotNull(db.libraryDao().songOnce(1, "s1"))
            assertEquals(seconds(T1), song.played)
            assertEquals(3L, song.playCount)
            assertEquals(listOf("al2", "al1"), recentAlbums())
        }

    @Test
    fun onlyPlayColumnsChangeAndAlbumsMissingLocallyAreSkipped() =
        runBlocking {
            seed()
            val dao = db.libraryDao()
            val album = checkNotNull(dao.albumOnce(1, "al1"))
            val song = checkNotNull(dao.songOnce(1, "s1"))
            val artist = checkNotNull(dao.artistOnce(1, "ar1"))

            recent = albumList(album("al9", T3), album("al1", T3))
            albumSongs["al1"] = songs(song("s1", "al1", "ar1", T3, playCount = 4, title = "Renamed on the server"))
            albumSongs["al9"] = songs(song("s9", "al9", "ar1", T3, playCount = 1))
            assertTrue(manager.refreshRecentPlaysNow(throttled = false))

            val albumAfter = checkNotNull(dao.albumOnce(1, "al1"))
            val songAfter = checkNotNull(dao.songOnce(1, "s1"))
            val artistAfter = checkNotNull(dao.artistOnce(1, "ar1"))
            assertNotEquals(album.played, albumAfter.played)
            assertEquals(album.copy(played = albumAfter.played, playCount = albumAfter.playCount), albumAfter)
            assertEquals(song.copy(played = songAfter.played, playCount = songAfter.playCount), songAfter)
            assertEquals(artist.copy(played = artistAfter.played, playCount = artistAfter.playCount), artistAfter)
            assertEquals(setOf("al1", "al2"), dao.albumIds(1).toSet())
            assertEquals(listOf("al1"), albumFetches)
        }

    @Test
    fun skippedWhenOfflineOrWithSyncModeOff() =
        runBlocking {
            seed()
            recent = albumList(album("al1", T3))
            preferences.setSyncMode(SyncMode.Off)
            assertFalse(manager.refreshRecentPlaysNow(throttled = false))
            preferences.setSyncMode(SyncMode.WifiOnly)

            sourceRepository.setOfflineMode(true)
            withTimeout(TEST_TIMEOUT_MS) { sourceRepository.offline.first { it } }
            assertFalse(manager.refreshRecentPlaysNow(throttled = false))
            assertEquals(0, recentRequests())

            sourceRepository.setOfflineMode(false)
            withTimeout(TEST_TIMEOUT_MS) { sourceRepository.offline.first { !it } }
            // Wi-Fi only still allows it: it is one small request, not a sync.
            assertTrue(manager.refreshRecentPlaysNow(throttled = false))
            assertEquals(1, recentRequests())
        }

    @Test
    fun homeRefreshesAtMostOnceAMinute() =
        runBlocking {
            seed()
            assertTrue(manager.refreshRecentPlaysNow(throttled = true))
            assertFalse(manager.refreshRecentPlaysNow(throttled = true))
            clock += RECENT_PLAYS_MIN_INTERVAL_MS - 1
            assertFalse(manager.refreshRecentPlaysNow(throttled = true))
            clock += 1
            assertTrue(manager.refreshRecentPlaysNow(throttled = true))
            assertEquals(2, recentRequests())
        }

    @Test
    fun skippedWhileAFullSyncRuns() =
        runBlocking {
            seed()
            val release = CountDownLatch(1)
            holdArtists = release
            artistsStarted = CountDownLatch(1)
            manager.requestSync()
            assertTrue(artistsStarted.await(10, TimeUnit.SECONDS))

            assertFalse(manager.refreshRecentPlaysNow(throttled = false))
            release.countDown()
            awaitUntil("waiting for the sync") { manager.status.value is SyncStatus.Success }
            assertEquals(0, recentRequests())
        }

    @Test
    fun aFinishedCastPlayRefreshesRecentPlaysButNeverScrobbles() =
        runBlocking {
            seed()
            // A Home refresh just ran, so only the cast trigger can explain the next one.
            assertTrue(manager.refreshRecentPlaysNow(throttled = true))
            recent = albumList(album("al1", T3))
            albumSongs["al1"] = songs(song("s1", "al1", "ar1", T3, playCount = 4))

            castPlayRecorder(db.playEventDao(), manager)(
                PlayEvent(
                    sourceId = 1,
                    songId = "s1",
                    playedAt = 1_800_000_000,
                    title = "Song One",
                    artist = null,
                    album = null,
                    durationMs = null,
                ),
            )

            assertEquals(1, db.playEventDao().between(1, 0, Long.MAX_VALUE).size)
            awaitUntil("waiting for the refresh after the cast play") { runBlocking { recentAlbums() } == listOf("al1", "al2") }
            assertEquals(2, recentRequests())
            assertEquals(emptyList<String>(), requests.filter { it.startsWith("/rest/scrobble") })
        }

    private suspend fun seed() {
        sourceRepository.addSource("Local", server.url("/").toString(), "u", "p", useTokenAuth = false)
        manager.requestSync()
        withTimeout(TEST_TIMEOUT_MS) { manager.status.first { it is SyncStatus.Success } }
        requests.clear()
        albumFetches.clear()
    }

    private suspend fun recentAlbums() =
        db
            .libraryDao()
            .recentlyPlayedAlbums(1, 10)
            .first()
            .map { it.id }

    private suspend fun recentArtists() =
        db
            .libraryDao()
            .recentlyPlayedArtists(1, 10)
            .first()
            .map { it.id }

    private fun recentRequests() = requests.count { it.startsWith("/rest/getAlbumList2.view") && "type=recent" in it }

    private fun dispatcher() =
        object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requests += path
                val url = request.requestUrl
                return when {
                    path.startsWith("/rest/getArtists.view") -> {
                        artistsStarted.countDown()
                        holdArtists?.await(10, TimeUnit.SECONDS)
                        MockResponse().setBody(ARTISTS)
                    }

                    path.startsWith("/rest/getAlbumList2.view") -> {
                        when (url?.queryParameter("type")) {
                            "newest" -> MockResponse().setBody(ALBUMS)
                            "recent" -> MockResponse().setBody(recent)
                            else -> MockResponse().setBody(albumList())
                        }
                    }

                    path.startsWith("/rest/search3.view") -> {
                        MockResponse().setBody(
                            "<subsonic-response status=\"ok\"><searchResult3>" +
                                song("s1", "al1", "ar1", T1, playCount = 3, starred = T0) +
                                song("s2", "al2", "ar2", T2, playCount = 1) +
                                "</searchResult3></subsonic-response>",
                        )
                    }

                    path.startsWith("/rest/getAlbum.view") -> {
                        albumFetches += url?.queryParameter("id").orEmpty()
                        MockResponse().setBody(albumSongs[url?.queryParameter("id")] ?: songs())
                    }

                    path.startsWith("/rest/getPlaylists.view") -> {
                        MockResponse().setBody("<subsonic-response status=\"ok\"><playlists></playlists></subsonic-response>")
                    }

                    else -> {
                        MockResponse().setResponseCode(404)
                    }
                }
            }
        }

    private companion object {
        // Fixed, made-up dates.
        const val T0 = "2026-11-30T10:00:00Z"
        const val T1 = "2026-12-01T10:00:00Z"
        const val T2 = "2026-12-02T10:00:00Z"
        const val T3 = "2026-12-03T10:00:00Z"

        const val ARTISTS =
            "<subsonic-response status=\"ok\" version=\"1.16.1\"><artists>" +
                "<artist id=\"ar1\" name=\"Artist One\" albumCount=\"1\"/>" +
                "<artist id=\"ar2\" name=\"Artist Two\" albumCount=\"1\"/>" +
                "</artists></subsonic-response>"

        const val ALBUMS =
            "<subsonic-response status=\"ok\" version=\"1.16.1\"><albumList2>" +
                "<album id=\"al1\" artistId=\"ar1\" name=\"Album One\" artist=\"Artist One\" songCount=\"1\" " +
                "year=\"1999\" starred=\"$T0\"/>" +
                "<album id=\"al2\" artistId=\"ar2\" name=\"Album Two\" artist=\"Artist Two\" songCount=\"1\"/>" +
                "</albumList2></subsonic-response>"

        /** `played` is stored in epoch seconds. */
        fun seconds(date: String) = Instant.parse(date).epochSecond

        fun album(
            id: String,
            played: String,
        ) = "<album id=\"$id\" name=\"$id\" played=\"$played\"/>"

        fun albumList(vararg albums: String) =
            "<subsonic-response status=\"ok\"><albumList2>${albums.joinToString("")}</albumList2></subsonic-response>"

        fun song(
            id: String,
            albumId: String,
            artistId: String,
            played: String,
            playCount: Int,
            title: String = "Song $id",
            starred: String? = null,
        ) = "<song id=\"$id\" title=\"$title\" albumId=\"$albumId\" artistId=\"$artistId\" track=\"1\" " +
            "played=\"$played\" playCount=\"$playCount\"${starred?.let { " starred=\"$it\"" }.orEmpty()}/>"

        fun songs(vararg songs: String) =
            "<subsonic-response status=\"ok\"><album id=\"x\">${songs.joinToString("")}</album></subsonic-response>"
    }
}
