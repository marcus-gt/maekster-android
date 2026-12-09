package com.subtracks.data.db

import androidx.room3.useWriterConnection
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.subtracks.data.model.MusicFolder
import com.subtracks.data.model.Song
import com.subtracks.data.model.Source
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlayHistoryVisibilityTest {
    @Test
    fun hiddenSongsDoNotConsumeRecentHistoryLimit() =
        runTest {
            val db = createTestDatabase()
            try {
                val sourceId = db.sourcesDao().insertSource(Source(name = "s", address = "http://s", isActive = true, createdAt = 0))
                val folders = db.musicFolderDao()
                folders.reconcile(sourceId, listOf(MusicFolder(sourceId, "a", "A", 0), MusicFolder(sourceId, "b", "B", 1)))
                val library = db.libraryDao()
                library.upsertSongs(
                    listOf(
                        Song(sourceId, "visible", null, null, "Visible", null, null, 180, null, null, null, libraryId = "a"),
                        Song(sourceId, "hidden", null, null, "Hidden", null, null, 180, null, null, null, libraryId = "b"),
                    ),
                )
                library.insertPlayEvent(sourceId, "visible", 10)
                library.insertPlayEvent(sourceId, "hidden", 20)
                folders.setEnabled(sourceId, "b", false)

                db.useWriterConnection { connection ->
                    connection.usePrepared(
                        "INSERT INTO play_events (sourceId, songId, playedAt, title, durationMs, listenedMs, " +
                            "libraryId, artistId, albumId, genre) " +
                            "VALUES ($sourceId, 'pruned', 5, 'Pruned', 180000, 40000, 'b', 'artist', 'album', 'Rock')",
                    ) { it.step() }
                }

                val events = db.playEventDao()
                val mix = db.mixDao()
                assertEquals(listOf("visible"), mix.recentPlays(sourceId, 1).map { it.songId })
                val visible = events.wrappedPlays(sourceId, 0, 30).first().single()
                assertEquals("visible", visible.trackId)
                assertEquals(180_000L, visible.listenedMs)
                assertEquals(10L, events.oldestWrappedPlayAt(sourceId, 30).first())

                folders.setEnabled(sourceId, "b", true)
                val recap = events.wrappedPlays(sourceId, 0, 30).first()
                assertEquals(listOf("pruned", "visible", "hidden"), recap.map { it.trackId })
                val measured = recap.first()
                assertEquals(40_000L, measured.listenedMs)
                assertEquals(180_000L, measured.trackDurationMs)
                assertEquals("artist", measured.artistId)
                assertEquals("album", measured.albumId)
                assertEquals("Rock", measured.genre)
                assertEquals(5L, events.oldestWrappedPlayAt(sourceId, 30).first())
                val recent = mix.recentPlays(sourceId, 3)
                assertEquals(listOf("hidden", "visible", "pruned"), recent.map { it.songId })
                assertEquals("Rock", recent.last().genre)
            } finally {
                db.close()
            }
        }
}
