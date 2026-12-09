package com.subtracks.data.db

import androidx.room3.Dao
import androidx.room3.Query
import com.subtracks.data.model.PlayEvent
import com.subtracks.data.wrapped.WrappedPlay
import kotlinx.coroutines.flow.Flow

/** Reads the local play history; plays are written by [LibraryDao.recordPlay]. */
@Dao
interface PlayEventDao {
    /** Plays on [sourceId] in [from, to) epoch seconds, oldest first. */
    @Query(
        "SELECT * FROM play_events WHERE sourceId = :sourceId AND playedAt >= :from AND playedAt < :to " +
            "ORDER BY playedAt, id",
    )
    suspend fun between(
        sourceId: Long,
        from: Long,
        to: Long,
    ): List<PlayEvent>

    /** Enriches surviving snapshots from the mirror and skips songs still present in a hidden folder. */
    @Query(
        """
        SELECT event.playedAt, event.songId AS trackId, event.title,
               COALESCE(event.artist, '') AS artistName, song.albumId, event.album AS albumTitle,
               song.artistId,
               (SELECT genre FROM song_genres
                WHERE sourceId = song.sourceId AND songId = song.id ORDER BY position LIMIT 1) AS genre,
               COALESCE(event.durationMs, 0) AS listenedMs, COALESCE(event.durationMs, 0) AS trackDurationMs
        FROM play_events event
        LEFT JOIN songs song ON song.sourceId = event.sourceId AND song.id = event.songId
        WHERE event.sourceId = :sourceId AND event.playedAt >= :from AND event.playedAt < :to
          AND $VISIBLE_WRAPPED_EVENT
        ORDER BY event.playedAt, event.id
        """,
    )
    fun wrappedPlays(
        sourceId: Long,
        from: Long,
        to: Long,
    ): Flow<List<WrappedPlay>>

    @Query(
        """
        SELECT MIN(event.playedAt) FROM play_events event
        LEFT JOIN songs song ON song.sourceId = event.sourceId AND song.id = event.songId
        WHERE event.sourceId = :sourceId AND event.playedAt BETWEEN 0 AND :now
          AND $VISIBLE_WRAPPED_EVENT
        """,
    )
    fun oldestWrappedPlayAt(
        sourceId: Long,
        now: Long,
    ): Flow<Long?>

    @Query("SELECT COUNT(*) FROM play_events WHERE sourceId = :sourceId")
    suspend fun count(sourceId: Long): Long
}

private const val VISIBLE_WRAPPED_EVENT =
    "(song.id IS NOT NULL OR NOT EXISTS (" +
        "SELECT 1 FROM library_songs mirrored WHERE mirrored.sourceId = event.sourceId AND mirrored.id = event.songId))"
