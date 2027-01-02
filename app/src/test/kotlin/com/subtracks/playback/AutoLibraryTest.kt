package com.subtracks.playback

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.session.MediaConstants
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.subtracks.R
import com.subtracks.awaitUntil
import com.subtracks.cancelAndJoinBlocking
import com.subtracks.data.audiomuse.MoodRadioResult
import com.subtracks.data.db.LetterBucket
import com.subtracks.data.db.SubtracksDatabase
import com.subtracks.data.db.createTestDatabase
import com.subtracks.data.download.ArtworkStore
import com.subtracks.data.download.FakeDownloadEngine
import com.subtracks.data.mix.InstantMix
import com.subtracks.data.mix.SmartShuffle
import com.subtracks.data.model.Album
import com.subtracks.data.model.Artist
import com.subtracks.data.model.DownloadStatus
import com.subtracks.data.model.Playlist
import com.subtracks.data.model.PlaylistSong
import com.subtracks.data.model.Song
import com.subtracks.data.model.SongDownload
import com.subtracks.data.model.Source
import com.subtracks.data.model.SubsonicSource
import com.subtracks.data.prefs.SortNameMode
import com.subtracks.data.prefs.fakeUserPreferences
import com.subtracks.data.repo.DownloadRepository
import com.subtracks.data.repo.QueueRepository
import com.subtracks.data.repo.SourceRepository
import com.subtracks.data.security.FakeCredentialStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.Executors

/**
 * AA-04: the car's Library tab reads the phone's lists, in bounded windows, and never shows a list over 100 rows.
 * AA-05: Now Playing's Instant Mix and the messages a driver gets when a tap can't start.
 */
@RunWith(AndroidJUnit4::class)
class AutoLibraryTest {
    private val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val controllerScope = CoroutineScope(SupervisorJob() + dispatcher)
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val sortNameMode = MutableStateFlow(SortNameMode.SortName)

    private lateinit var db: SubtracksDatabase
    private lateinit var sources: SourceRepository
    private lateinit var controller: PlaybackController
    private lateinit var router: AutoPlayRouter
    private lateinit var queues: QueueRepository
    private val moodsConfigured = MutableStateFlow(false)

    @Before
    fun setUp() {
        db = createTestDatabase()
        sources =
            SourceRepository(
                db,
                OkHttpClient(),
                fakeUserPreferences(),
                ArtworkStore(File(context.cacheDir, "art")),
                FakeCredentialStore(),
                scope = repoScope,
            )
        queues = QueueRepository(db)
        val downloads =
            DownloadRepository(
                db,
                sources,
                FakeDownloadEngine(),
                File(context.cacheDir, "downloads-${System.nanoTime()}"),
                artworkStore = ArtworkStore(File(context.cacheDir, "art")),
                artworkFetcher = { ByteArray(0) },
                scope = repoScope,
            ).also { it.start() }
        controller =
            PlaybackController(
                sources,
                queues,
                FakePlayerConnection(FakePlayerHandle()),
                downloads,
                scope = controllerScope,
                networkAvailable = MutableStateFlow(true),
            )
        val active = sources::activeSourceIdOnce
        val downloadedOnly = { controller.offline }
        val mixes =
            AutoMixes(
                SmartShufflePlayer.of(SmartShuffle(db.mixDao()), active, downloadedOnly, controller),
                InstantMixPlayer.of(
                    InstantMix(db.mixDao(), { _, _, _ -> emptyList() }, SmartShuffle(db.mixDao())),
                    active,
                    downloadedOnly,
                    { _, _ -> "Artist" },
                    controller,
                ),
                MoodRadioPlayer({ _, _ -> MoodRadioResult.Unavailable }, active) { _, _, _ -> },
                moodsConfigured = { moodsConfigured },
            )
        router = AutoPlayRouter(db, sources, controller, downloads, queues, mixes, sortNameMode)
        seedSource()
    }

    @After
    fun tearDown() {
        cancelAndJoinBlocking(controllerScope, repoScope)
        db.close()
        dispatcher.close()
    }

    @Test
    fun aLongLetterIsSplitIntoPartsOfAtMostAHundred() {
        val buckets = listOf(LetterBucket("A", 0), LetterBucket("B", 30), LetterBucket("S", 50))
        assertEquals(
            listOf(
                LetterPart("A", 0..29, 1, 1),
                LetterPart("B", 30..49, 1, 1),
                LetterPart("S", 50..149, 1, 3),
                LetterPart("S", 150..249, 2, 3),
                LetterPart("S", 250..299, 3, 3),
            ),
            letterParts(buckets, total = 300),
        )
    }

    @Test
    fun aLibraryTooBigForOneListOfPartsGetsOneRowPerLetter() {
        val parts = letterParts(listOf(LetterBucket("A", 0), LetterBucket("B", 250)), total = 400, size = 100)
        // Five parts fit a list of five; a list of four gets the letters, each spanning all of its parts.
        assertEquals(parts, letterRows(parts, limit = 5))
        assertEquals(listOf(LetterPart("A", 0..249, 1, 1), LetterPart("B", 250..399, 1, 1)), letterRows(parts, limit = 4))
    }

    @Test
    fun aSmallLibraryShowsItsAlbumsAsOneGridByName() {
        albums("Zebra", "apple", "Mango")
        val library = children(AutoPlayRouter.LIBRARY)
        assertEquals(listOf(AutoPlayRouter.LIB_ALBUMS, AutoPlayRouter.LIB_ARTISTS), library.map { it.mediaId })
        assertEquals(MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM, library.first().browsableStyle())
        assertEquals(listOf("apple", "Mango", "Zebra"), children(AutoPlayRouter.LIB_ALBUMS).map { it.title() })
    }

    @Test
    fun aBigLibraryIsListedByLetterAndEveryPartHoldsAtMostAHundred() {
        val names = (1..40).map { "Alpha %03d".format(it) } + (1..230).map { "Sierra %03d".format(it) } + listOf("9 Lives")
        albums(*names.shuffled().toTypedArray())
        assertEquals(
            MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
            children(AutoPlayRouter.LIBRARY).first { it.mediaId == AutoPlayRouter.LIB_ALBUMS }.browsableStyle(),
        )
        val letters = children(AutoPlayRouter.LIB_ALBUMS)
        assertEquals(listOf("#", "A", "S (1 of 3)", "S (2 of 3)", "S (3 of 3)"), letters.map { it.title() })
        val parts = letters.map { children(it.mediaId) }
        assertTrue(parts.all { it.size <= AutoPlayRouter.MORE_LIMIT })
        // Together the parts are the whole list, in the Library's name order.
        assertEquals(listOf("9 Lives") + names.filter { it != "9 Lives" }.sorted(), parts.flatten().map { it.title() })
        // The car can look a part up by id, as it does after a reconnect.
        assertEquals("S (2 of 3)", item(letters[3].mediaId)?.title())
    }

    @Test
    fun aPartFromAnotherServerOrTooLongGivesNothing() {
        albums("Alpha", "Beta")
        for (id in listOf("library/albums/2/0/1", "library/albums/1/-1/1", "library/albums/1/5/1", "library/songs/1/0/1")) {
            assertEquals(id, emptyList<MediaItem>(), children(id))
        }
        assertEquals(2, children("library/albums/1/0/99").size)
        // A stretch over a hundred never lists its tiles; it opens its letter parts.
        assertEquals(listOf("A", "B"), children("library/albums/1/0/100").map { it.title() })
    }

    @Test
    fun whilePlayingLibraryStartsWithTheCurrentAlbumAndArtist() {
        albums("Record")
        controller.playAlbum(1, "al1", 0)
        awaitUntil("the album plays") {
            controller.state.value.item
                ?.albumId == "al1"
        }
        val library = children(AutoPlayRouter.LIBRARY)
        assertEquals(listOf("album/1/al1", "artist/1/ar1"), library.take(2).map { it.mediaId })
        assertEquals(listOf("Current album", "Current artist"), library.take(2).map { it.title() })
        assertEquals(listOf("Record", "Artist"), library.take(2).map { it.mediaMetadata.subtitle.toString() })
        // They open the normal album and artist nodes.
        assertEquals("act/play/album/1/al1", children("album/1/al1").first().mediaId)
        assertEquals("act/shuffle/artist/1/ar1", children("artist/1/ar1").first().mediaId)
    }

    @Test
    fun playlistsFollowTheHomeOrderOnlineAndOnlyDownloadedOnesOffline() {
        albums("Record")
        runBlocking {
            val library = db.libraryDao()
            library.upsertPlaylists(
                listOf(
                    Playlist(1, "old", "Old", null, null, 1, created = 0, changed = 10),
                    Playlist(1, "new", "New", null, null, 1, created = 0, changed = 20),
                ),
            )
            library.upsertPlaylistSongs(listOf(PlaylistSong(1, "old", "s1", 0), PlaylistSong(1, "new", "s2", 0)))
            db.downloadDao().upsert(SongDownload(1, "s1", DownloadStatus.Completed))
        }
        assertEquals(listOf("playlist/1/new", "playlist/1/old"), children(AutoPlayRouter.LIB_PLAYLISTS).map { it.mediaId })

        sources.setOfflineMode(true)
        awaitUntil("offline mode") { controller.offline }
        assertEquals(listOf("playlist/1/old"), children(AutoPlayRouter.LIB_PLAYLISTS).map { it.mediaId })
        // Offline, Albums lists the downloaded album only; nothing else is downloaded.
        assertEquals(listOf("album/1/al1"), children(AutoPlayRouter.LIB_ALBUMS).map { it.mediaId })
    }

    @Test
    fun instantMixStartsFromThePlayingSongAsTheSongMenuDoes() {
        albums(*(1..12).map { "Record $it" }.toTypedArray())
        assertEquals(R.string.mix_empty, failure { router.mixFromPlaying() })

        controller.playAlbum(1, "al3", 0)
        awaitUntil("the album plays") {
            controller.state.value.item
                ?.id == "s3"
        }
        runBlocking(dispatcher) { router.mixFromPlaying() }
        awaitUntil("the mix plays") { runBlocking { queues.sourceLabel() } == QueueCollection.InstantMix.storedLabel }
        val queued = runBlocking { queues.snapshot().entries.map { it.entry.refId } }
        // The local Instant Mix of a song keeps the seed song in the mix.
        assertTrue(queued.toString(), "s3" in queued)
    }

    @Test
    fun aTapThatCannotStartTellsTheDriverWhy() {
        // No songs at all: Smart shuffle has nothing to mix, as the phone's message says.
        assertEquals(R.string.mix_empty, failure { router.play("act/smartshuffle/1") {} })
        // AudioMuse is set up but unreachable: the mood radio's own reason.
        moodsConfigured.value = true
        assertEquals(R.string.mood_radio_unavailable, failure { router.play("act/moodradio/1/focus") {} })
        // A stale or unknown tile.
        assertEquals(R.string.auto_item_unavailable, failure { router.play("act/play/album/1/gone") {} })
        assertEquals(R.string.auto_item_unavailable, failure { router.play("act/moodradio/1/nomood") {} })
        // Anything else gets a generic try again.
        assertEquals(context.getString(R.string.auto_play_failed), driverError(context, IllegalStateException("boom")).message)
    }

    @Test
    fun searchFindsLocalMatchesAndASongPlaysItsAlbumFromThere() {
        albums("Blue Train", "Kind of Blue", "Giant Steps")
        val results = runBlocking { router.search(context, "blue") }
        val albums = results.filter { it.mediaId.startsWith("album/") }
        assertEquals(listOf("album/1/al1", "album/1/al2"), albums.map { it.mediaId }.sorted())
        assertTrue(albums.all { it.group() == "Albums" })

        val song = runBlocking { router.search(context, "Song 2") }.first { it.mediaId.startsWith("song/") }
        assertEquals("song/1/s2/album/al2/0", song.mediaId)
        var published = 0
        runBlocking(dispatcher) { router.play(song.mediaId) { published++ } }
        assertEquals(1, published)
        assertEquals(listOf("Album" to "al2"), queued())
        assertEquals(emptyList<MediaItem>(), runBlocking { router.search(context, "  ") })
    }

    @Test
    fun playFromSearchStartsTheBestMatchAsItsTileWould() {
        albums("Blue Train", "Kind of Blue", "Giant Steps")
        // An exact album name plays that album in order, though another album also matches.
        playFromSearch("kind of blue")
        assertEquals(listOf("Album" to "al2"), queued())
        assertEquals(false, runBlocking { queues.snapshot().shuffled })
        // The assistant said it is an artist: the artist shuffles.
        playFromSearch(
            "artist",
            android.os.Bundle().apply {
                putString(android.provider.MediaStore.EXTRA_MEDIA_FOCUS, android.provider.MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE)
            },
        )
        assertEquals(listOf("Artist" to "ar1"), queued())
        assertEquals(true, runBlocking { queues.snapshot().shuffled })
        // Nothing matches: the driver hears why, and the queue stays.
        assertEquals(R.string.auto_search_nothing, failure { router.playFromSearch("zzzz", null) {} })
        assertEquals(listOf("Artist" to "ar1"), queued())
    }

    @Test
    fun anEmptySearchWithNothingSavedStartsSmartShuffle() {
        albums(*(1..12).map { "Record $it" }.toTypedArray())
        playFromSearch("")
        assertEquals(QueueCollection.SmartShuffle.storedLabel, runBlocking { queues.sourceLabel() })
    }

    private fun playFromSearch(
        query: String,
        extras: android.os.Bundle? = null,
    ) {
        var published = 0
        runBlocking(dispatcher) { router.playFromSearch(query, extras) { published++ } }
        assertEquals(query, 1, published)
    }

    private fun queued(): List<Pair<String, String>> =
        runBlocking { queues.snapshot().entries.map { it.entry.kind.name to it.entry.refId } }

    private fun MediaItem.group(): String? = mediaMetadata.extras?.getString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE)

    /** Runs [block] on the controller's thread and returns the message id the driver would see. */
    private fun failure(block: suspend () -> Unit): Int {
        val error = runCatching { runBlocking(dispatcher) { block() } }.exceptionOrNull()
        requireNotNull(error) { "expected a failure" }
        val shown = driverError(context, error).message
        return listOf(
            R.string.mix_empty,
            R.string.mix_failed,
            R.string.mood_radio_unavailable,
            R.string.mood_radio_empty,
            R.string.mood_radio_failed,
            R.string.auto_item_unavailable,
            R.string.auto_play_failed,
            R.string.auto_casting,
            R.string.auto_search_nothing,
        ).first { context.getString(it) == shown }
    }

    private fun children(parent: String): List<MediaItem> = runBlocking { router.children(context, parent) }

    private fun item(mediaId: String): MediaItem? = runBlocking { router.item(context, mediaId) }

    private fun MediaItem.title() = mediaMetadata.title.toString()

    private fun MediaItem.browsableStyle() = mediaMetadata.extras?.getInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE)

    private fun seedSource() {
        runBlocking {
            db.sourcesDao().upsertSource(Source(1, "home", "http://127.0.0.1:9", isActive = true, createdAt = 0))
            db.sourcesDao().upsertSubsonicSource(SubsonicSource(1, "driver", "", useTokenAuth = false))
            db.libraryDao().upsertArtists(listOf(Artist(1, "ar1", "Artist", albumCount = 1, starred = null)))
        }
        awaitUntil("the active source") { sources.activeSource.value == 1L }
    }

    /** Albums al1, al2, ... named [names], each with one song s1, s2, ... by ar1. */
    private fun albums(vararg names: String) =
        runBlocking {
            val library = db.libraryDao()
            library.upsertAlbums(
                names.mapIndexed { i, name -> Album(1, "al${i + 1}", "ar1", name, "Artist", 1, "cv${i + 1}", null, 1995, null, 1) },
            )
            library.upsertSongs(
                names.mapIndexed { i, name ->
                    Song(1, "s${i + 1}", "al${i + 1}", "ar1", "Song ${i + 1}", name, "Artist", 200, 1, 1, null)
                },
            )
        }
}
