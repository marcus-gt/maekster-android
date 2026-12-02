package com.subtracks.data.repo

import androidx.room3.immediateTransaction
import androidx.room3.useWriterConnection
import com.subtracks.data.db.SubtracksDatabase
import com.subtracks.data.model.MusicFolder
import kotlinx.coroutines.flow.Flow

class MusicFolderRepository(
    private val db: SubtracksDatabase,
) {
    fun folders(sourceId: Long): Flow<List<MusicFolder>> = db.musicFolderDao().folders(sourceId)

    suspend fun setEnabled(
        sourceId: Long,
        folderId: String,
        enabled: Boolean,
    ): Boolean =
        db.useWriterConnection { connection ->
            connection.immediateTransaction {
                val changed = db.musicFolderDao().setEnabled(sourceId, folderId, enabled) != 0
                if (changed) db.libraryDao().recomputeVisibleAggregates(sourceId)
                changed
            }
        }
}
