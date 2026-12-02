package com.subtracks.data.db

import androidx.room3.Dao
import androidx.room3.Query
import androidx.room3.Transaction
import androidx.room3.Upsert
import com.subtracks.data.model.MusicFolder
import kotlinx.coroutines.flow.Flow

@Dao
abstract class MusicFolderDao {
    @Query("SELECT * FROM music_folders WHERE sourceId = :sourceId ORDER BY position, id")
    abstract fun folders(sourceId: Long): Flow<List<MusicFolder>>

    @Query("SELECT * FROM music_folders WHERE sourceId = :sourceId")
    protected abstract suspend fun snapshot(sourceId: Long): List<MusicFolder>

    @Upsert
    protected abstract suspend fun store(folders: List<MusicFolder>)

    @Query("DELETE FROM music_folders WHERE sourceId = :sourceId AND id = :id")
    protected abstract suspend fun delete(
        sourceId: Long,
        id: String,
    )

    @Transaction
    open suspend fun reconcile(
        sourceId: Long,
        folders: List<MusicFolder>,
    ) {
        val existing = snapshot(sourceId).associateBy { it.id }
        val incoming = folders.associateBy { it.id }
        val merged = incoming.values.map { folder -> folder.copy(enabled = existing[folder.id]?.enabled ?: true) }
        store(merged.filter { existing[it.id] != it })
        for (id in existing.keys - incoming.keys) delete(sourceId, id)
    }

    @Transaction
    @Query(
        """
        UPDATE music_folders SET enabled = :enabled
        WHERE sourceId = :sourceId AND id = :folderId AND enabled != :enabled
          AND (:enabled = 1 OR EXISTS (
              SELECT 1 FROM music_folders
              WHERE sourceId = :sourceId AND id != :folderId AND enabled = 1
          ))
        """,
    )
    abstract suspend fun setEnabled(
        sourceId: Long,
        folderId: String,
        enabled: Boolean,
    ): Int
}
