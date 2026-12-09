package com.subtracks.data.db

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.Query
import com.subtracks.data.model.PlayEvent
import com.subtracks.data.wrapped.WrappedPlay
import kotlinx.coroutines.flow.Flow

@Dao
interface PlayEventDao {
    @Insert
    suspend fun insert(event: PlayEvent)

    @Query("SELECT genre FROM song_genres WHERE sourceId = :sourceId AND songId = :songId ORDER BY position LIMIT 1")
    suspend fun firstGenre(
        sourceId: Long,
        songId: String,
    ): String?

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

    /** Enriches legacy snapshots from the mirror and skips plays from disabled folders. */
    @Query(
        """
        SELECT event.playedAt, event.songId AS trackId, event.title,
               COALESCE(event.artist, '') AS artistName, COALESCE(event.albumId, song.albumId) AS albumId,
               event.album AS albumTitle, COALESCE(event.artistId, song.artistId) AS artistId,
               COALESCE(event.genre, (SELECT genre FROM song_genres
                WHERE sourceId = song.sourceId AND songId = song.id ORDER BY position LIMIT 1)) AS genre,
               COALESCE(event.listenedMs, event.durationMs, 0) AS listenedMs,
               COALESCE(event.durationMs, 0) AS trackDurationMs
        FROM play_events event
        LEFT JOIN songs song ON song.sourceId = event.sourceId AND song.id = event.songId
        WHERE event.sourceId = :sourceId AND event.playedAt >= :from AND event.playedAt < :to
          AND $VISIBLE_PLAY_EVENT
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
          AND $VISIBLE_PLAY_EVENT
        """,
    )
    fun oldestWrappedPlayAt(
        sourceId: Long,
        now: Long,
    ): Flow<Long?>

    @Query("SELECT COUNT(*) FROM play_events WHERE sourceId = :sourceId")
    suspend fun count(sourceId: Long): Long
}

// Current membership governs mirrored tracks. For pruned tracks, use the folder captured with the event.
internal const val VISIBLE_PLAY_EVENT =
    "(song.id IS NOT NULL OR (NOT EXISTS (" +
        "SELECT 1 FROM library_songs mirrored WHERE mirrored.sourceId = event.sourceId AND mirrored.id = event.songId) " +
        "AND NOT EXISTS (SELECT 1 FROM music_folders folder " +
        "WHERE folder.sourceId = event.sourceId AND folder.id = event.libraryId AND folder.enabled = 0)))"
