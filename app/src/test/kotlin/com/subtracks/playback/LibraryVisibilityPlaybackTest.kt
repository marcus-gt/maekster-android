package com.subtracks.playback

import android.content.Context
import androidx.room3.useWriterConnection
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.subtracks.awaitUntil
import com.subtracks.cancelAndJoinBlocking
import com.subtracks.data.db.SubtracksDatabase
import com.subtracks.data.db.createFileTestDatabase
import com.subtracks.data.download.ArtworkStore
import com.subtracks.data.download.FakeDownloadEngine
import com.subtracks.data.model.DownloadStatus
import com.subtracks.data.model.Playlist
import com.subtracks.data.model.PlaylistSong
import com.subtracks.data.model.QueueKind
import com.subtracks.data.model.Song
import com.subtracks.data.model.SongDownload
import com.subtracks.data.model.Source
import com.subtracks.data.prefs.fakeUserPreferences
import com.subtracks.data.repo.DownloadRepository
import com.subtracks.data.repo.MusicFolderRepository
import com.subtracks.data.repo.PlaylistRepository
import com.subtracks.data.repo.QueueRepository
import com.subtracks.data.repo.SourceRepository
import com.subtracks.data.security.FakeCredentialStore
import com.subtracks.data.source.FakePlaylistWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.Executors

/**
 * D21 Q3: turning a library off while a queue plays. Playlist "mixed" alternates library a and library b:
 * a1, b1, a2, b2, a3.
 */
@RunWith(AndroidJUnit4::class)
class LibraryVisibilityPlaybackTest {
    private lateinit var playbackThread: Thread

    @Volatile
    private var checkingPlayerThread = false
    private val dispatcher =
        Executors.newSingleThreadExecutor { task -> Thread(task).also { playbackThread = it } }.asCoroutineDispatcher()
    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val controllerScope = CoroutineScope(SupervisorJob() + dispatcher)

    private lateinit var context: Context
    private lateinit var db: SubtracksDatabase
    private lateinit var sources: SourceRepository
    private lateinit var queues: QueueRepository
    private lateinit var downloads: DownloadRepository
    private lateinit var handle: FakePlayerHandle
    private lateinit var controller: PlaybackController
    private lateinit var folders: MusicFolderRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = createFileTestDatabase("library-visibility-playback.db")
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
        // Keep background download reconciliation out of these playback and DAO fixtures.
        downloads =
            DownloadRepository(
                db,
                sources,
                FakeDownloadEngine(),
                File(context.cacheDir, "downloads-${System.nanoTime()}"),
                artworkStore = ArtworkStore(File(context.cacheDir, "art")),
                artworkFetcher = { ByteArray(0) },
                scope = repoScope,
            )
        folders = MusicFolderRepository(db)
        handle = FakePlayerHandle()
        controller = newController(handle)
        seed()
    }

    @After
    fun tearDown() {
        cancelAndJoinBlocking(controllerScope, repoScope)
        db.close()
        dispatcher.close()
    }

    @Test
    fun hidingTheUpcomingSongsKeepsThePlayingItemAndDropsThemFromTheWindow() {
        controller.playPlaylist(1, "mixed", 0)
        await {
            controller.state.value.item
                ?.id == "a1" && handle.items.size == 5
        }
        val windows = handle.operations.count { it.startsWith("setWindow") }

        hideLibraryB()

        await { handle.items.map { it.id } == listOf("a1", "a2", "a3") }
        assertEquals(
            "a1",
            controller.state.value.item
                ?.id,
        )
        assertEquals(0, handle.currentIndex)
        assertEquals("the playing item is never reloaded", windows, handle.operations.count { it.startsWith("setWindow") })
        assertEquals(3L, runBlocking { queues.snapshot().size })
        controller.next()
        await {
            controller.state.value.item
                ?.id == "a2"
        }
    }

    @Test
    fun aHiddenPlayingSongFinishesThenTheNextVisibleSongPlaysAndItLeavesTheQueue() {
        controller.playPlaylist(1, "mixed", 1)
        await {
            controller.state.value.item
                ?.id == "b1" && handle.items.size == 5
        }

        hideLibraryB()

        await { handle.items.map { it.id } == listOf("a1", "b1", "a2", "a3") }
        assertEquals(
            "b1",
            controller.state.value.item
                ?.id,
        )
        assertEquals(1L, controller.state.value.position)
        assertEquals(
            QueueKind.Finishing,
            controller.state.value.context
                ?.kind,
        )

        handle.advanceTo(2)
        await { runBlocking { queues.snapshot().size } == 3L && handle.items.map { it.id } == listOf("a1", "a2", "a3") }
        assertEquals(
            "a2",
            controller.state.value.item
                ?.id,
        )
        assertEquals(1L, controller.state.value.position)
        assertEquals(listOf("a1", "a2", "a3"), runBlocking { queues.window(queues.snapshot(), 1, 10).map { it.item.song.id } })
    }

    @Test
    fun aShuffledQueueStaysShuffledOverTheVisibleSongs() {
        controller.shufflePlaylist(1, "mixed")
        await { controller.state.value.item != null && controller.state.value.shuffle && handle.items.size == 5 }
        val playing =
            controller.state.value.item
                ?.id

        hideLibraryB()

        val expected = if (playing!!.startsWith("b")) 4L else 3L
        await { runBlocking { queues.snapshot().size } == expected && handle.items.size == expected.toInt() }
        val snapshot = runBlocking { queues.snapshot() }
        assertTrue("the shuffle survives the toggle", snapshot.shuffled && controller.state.value.shuffle)
        assertEquals(
            playing,
            controller.state.value.item
                ?.id,
        )
        assertEquals(0L, controller.state.value.position)
        assertEquals(playing, handle.items[handle.currentIndex].id)
        assertTrue(handle.items.filter { it.id != playing }.none { it.id.startsWith("b") })
    }

    @Test
    fun restoringAfterTheToggleDoesNotResumeTheHiddenSong() {
        controller.playPlaylist(1, "mixed", 1)
        await {
            controller.state.value.item
                ?.id == "b1" && handle.items.size == 5
        }
        hideLibraryB()
        await {
            controller.state.value.context
                ?.kind == QueueKind.Finishing
        }

        val restoredHandle = FakePlayerHandle()
        val restored = newController(restoredHandle)
        restored.connect()
        await { restored.ready.value && restored.state.value.item != null }
        assertEquals(
            "a2",
            restored.state.value.item
                ?.id,
        )
        assertEquals(listOf("a1", "a2", "a3"), restoredHandle.items.map { it.id })
    }

    @Test
    fun savingTheQueueAsAPlaylistLeavesOutTheHiddenSongStillPlaying() {
        controller.playPlaylist(1, "mixed", 1)
        await {
            controller.state.value.item
                ?.id == "b1" && handle.items.size == 5
        }
        hideLibraryB()
        await {
            controller.state.value.context
                ?.kind == QueueKind.Finishing
        }

        val exported = runBlocking { queues.playlistBatches(queues.snapshot(), 1).toList().flatten() }
        assertEquals(listOf("a1", "a2", "a3"), exported)
    }

    @Test
    fun tappingAPlaylistSongAfterAHiddenEntryPlaysThatSong() {
        runBlocking { folders.setEnabled(1, "b", false) }

        controller.playPlaylist(1, "mixed", 2)

        await {
            controller.state.value.item
                ?.id != null
        }
        assertEquals(
            "a2",
            controller.state.value.item
                ?.id,
        )
        assertEquals(listOf("a1", "a2", "a3"), handle.items.map { it.id })
    }

    @Test
    fun hiddenDownloadsDoNotInflateTheQueueLength() {
        runBlocking {
            db.downloadDao().upsert(SongDownload(1, "a1", DownloadStatus.Completed))
            db.downloadDao().upsert(SongDownload(1, "b1", DownloadStatus.Completed))
            assertTrue(folders.setEnabled(1, "b", false))

            assertEquals(1L, db.queueDao().downloadedLength(1))
        }
    }

    @Test
    fun visiblePlaylistRowsKeepTheirServerPositionsForEdits() {
        runBlocking {
            val server = FakePlaylistWriter(1)
            server.put("mixed", "Mixed", "a1", "b1", "a2", "b2", "a3")
            val repository = PlaylistRepository(db, writerFor = { server })
            assertTrue(folders.setEnabled(1, "b", false))

            val visible = db.queueDao().playlistSongs(1, "mixed", 0, 10)
            assertEquals(listOf("a1", "a2", "a3"), visible.map { it.song.id })
            assertEquals(2, db.libraryDao().playlistHiddenCount(1, "mixed").first())
            val target = visible[1]
            assertEquals(2L, target.position)
            assertEquals(2L, db.libraryDao().nextShownPlaylistPosition(1, "mixed", 0))
            assertEquals(0L, db.libraryDao().previousShownPlaylistPosition(1, "mixed", 2))
            repository.removeEntry(1, "mixed", target.position.toInt(), target.song.id)

            assertEquals(listOf(listOf(2)), server.removed)
            assertEquals(listOf("a1", "b1", "b2", "a3"), server.songs("mixed"))
        }
    }

    private fun hideLibraryB() {
        runBlocking {
            assertTrue(folders.setEnabled(1, "b", false))
            checkingPlayerThread = true
            try {
                controller.applyLibraryVisibility().join()
            } finally {
                checkingPlayerThread = false
            }
        }
    }

    private fun newController(player: FakePlayerHandle) =
        PlaybackController(
            sources,
            queues,
            FakePlayerConnection(
                object : PlayerHandle by player {
                    override val itemCount: Int
                        get() {
                            if (checkingPlayerThread) {
                                assertSame("Player access must use the playback thread", playbackThread, Thread.currentThread())
                            }
                            return player.itemCount
                        }
                },
            ),
            downloads,
            scope = controllerScope,
            networkAvailable = MutableStateFlow(true),
        )

    private fun seed() {
        runBlocking {
            db.sourcesDao().upsertSource(Source(1, "source", "http://localhost:1", true, 1))
            db.useWriterConnection { writer ->
                writer.usePrepared(
                    "INSERT INTO music_folders (sourceId, id, name, position) VALUES (1, 'a', 'A', 0), (1, 'b', 'B', 1)",
                ) { it.step() }
            }
            val ids = listOf("a1", "b1", "a2", "b2", "a3")
            db.libraryDao().upsertSongs(
                ids.mapIndexed { index, id ->
                    Song(
                        sourceId = 1,
                        id = id,
                        albumId = "al-${id.first()}",
                        artistId = "ar1",
                        title = "Song $id",
                        album = "Album ${id.first()}",
                        artist = "Artist",
                        duration = 100,
                        track = index.toLong() + 1,
                        disc = 1,
                        starred = null,
                        genre = null,
                        libraryId = id.first().toString(),
                    )
                },
            )
            db.libraryDao().upsertPlaylists(listOf(Playlist(1, "mixed", "Mixed", null, null, ids.size.toLong(), 0)))
            db.libraryDao().upsertPlaylistSongs(ids.mapIndexed { index, id -> PlaylistSong(1, "mixed", id, index.toLong()) })
        }
    }

    private fun await(predicate: () -> Boolean) = awaitUntil("waiting for the expected playback state", predicate)
}
