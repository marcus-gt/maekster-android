package com.subtracks.data.sync

import com.subtracks.data.db.SubtracksDatabase
import com.subtracks.data.source.MusicSource

/** Albums asked for per refresh: Home shows far fewer, and one page is a small request. */
internal const val RECENT_PLAYS_PAGE = 50

/**
 * Brings the play data behind Home's "Recently played" up to date without a full sync. Plays made while casting reach
 * the server through Music Assistant, never through maekster, so this is how they arrive between syncs.
 *
 * Reads one page of the server's recently played albums, and for each album the server played later than the local
 * copy (and only albums already in the database), reads its songs and raises their play data. Album and artist play
 * data are then derived from the songs exactly as a full recompute would, so a later recompute keeps the result.
 * Returns how many albums changed.
 */
internal suspend fun refreshRecentPlays(
    db: SubtracksDatabase,
    source: MusicSource,
): Int {
    val recent = source.recentlyPlayedAlbums(RECENT_PLAYS_PAGE).filter { it.played != null }.distinctBy { it.albumId }
    if (recent.isEmpty()) return 0
    val dao = db.libraryDao()
    val local = dao.albumPlayed(source.id, recent.map { it.albumId }).associate { it.id to it.played }
    val changed =
        recent.filter { album ->
            album.albumId in local && (local[album.albumId] ?: Long.MIN_VALUE) < checkNotNull(album.played)
        }
    if (changed.isEmpty()) return 0
    val songs = changed.flatMap { source.albumSongs(it.albumId) }
    dao.applyServerPlays(source.id, changed.map { it.albumId }, songs)
    return changed.size
}
