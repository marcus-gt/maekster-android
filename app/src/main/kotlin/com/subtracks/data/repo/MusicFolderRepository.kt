package com.subtracks.data.repo

import com.subtracks.data.db.MusicFolderDao
import com.subtracks.data.model.MusicFolder
import kotlinx.coroutines.flow.Flow

class MusicFolderRepository(
    private val dao: MusicFolderDao,
) {
    fun folders(sourceId: Long): Flow<List<MusicFolder>> = dao.folders(sourceId)

    suspend fun setEnabled(
        sourceId: Long,
        folderId: String,
        enabled: Boolean,
    ): Boolean = dao.setEnabled(sourceId, folderId, enabled) != 0
}
