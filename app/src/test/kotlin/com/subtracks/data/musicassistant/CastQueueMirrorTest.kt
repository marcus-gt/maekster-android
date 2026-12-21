package com.subtracks.data.musicassistant

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.subtracks.data.db.createTestDatabase
import com.subtracks.data.model.MusicFolder
import com.subtracks.data.model.Song
import com.subtracks.data.model.Source
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CastQueueMirrorTest {
    @Test
    fun roomLookupUsesOnlyVisibleSongsFromTheCastingSource() =
        runTest {
            val db = createTestDatabase()
            try {
                val sources = db.sourcesDao()
                val active = sources.insertSource(Source(name = "active", address = "https://active.test", isActive = true, createdAt = 0))
                val other = sources.insertSource(Source(name = "other", address = "https://other.test", isActive = false, createdAt = 0))
                db.musicFolderDao().reconcile(
                    active,
                    listOf(MusicFolder(active, "hidden", "Hidden", 0), MusicFolder(active, "visible", "Visible", 1)),
                )
                assertEquals(1, db.musicFolderDao().setEnabled(active, "hidden", false))
                db.libraryDao().upsertSongs(
                    listOf(
                        Song(active, "visible", null, null, "Active title", null, null, null, null, null, null),
                        Song(other, "visible", null, null, "Other title", null, null, null, null, null, null),
                        Song(active, "excluded", null, null, "Hidden title", null, null, null, null, null, null, libraryId = "hidden"),
                        Song(other, "excluded", null, null, "Other source title", null, null, null, null, null, null),
                    ),
                )
                val mapper = CastQueueMapper(db.queueDao()::visibleSongs) { _, _ -> null }
                val items =
                    listOf("visible", "excluded").map { id ->
                        MaQueueItem(id, name = "MA title", streamDetails = MaStreamDetails("opensubsonic", id))
                    }

                assertEquals(listOf("Active title", "MA title"), mapper.map(active, items).map { it.title })
            } finally {
                db.close()
            }
        }
}
