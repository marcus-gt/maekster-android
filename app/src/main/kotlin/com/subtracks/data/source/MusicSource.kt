package com.subtracks.data.source

import com.subtracks.data.model.Album
import com.subtracks.data.model.Artist
import com.subtracks.data.model.MusicFolder
import com.subtracks.data.model.Playlist
import com.subtracks.data.model.PlaylistSong
import com.subtracks.data.model.Song
import kotlinx.coroutines.flow.Flow

const val DEFAULT_FETCH_CONCURRENCY = 4

interface MusicSource {
    val id: Long

    suspend fun ping()

    /** Null means discovery failed, so sync should retain its previous snapshot. */
    suspend fun musicFolders(): List<MusicFolder>? = emptyList()

    suspend fun setStar(
        type: StarType,
        id: String,
        starred: Boolean,
    )

    suspend fun scrobble(
        songId: String,
        submission: Boolean,
        time: Long? = null,
    )

    suspend fun artistBiography(artistId: String): String? = null

    fun artists(): Flow<List<Artist>>

    fun albums(): Flow<List<Album>>

    fun albums(libraryId: String?): Flow<List<Album>> {
        require(libraryId == null)
        return albums()
    }

    fun songs(): Flow<List<Song>>

    fun songs(libraryId: String?): Flow<List<Song>> {
        require(libraryId == null)
        return songs()
    }

    fun playlists(): Flow<List<Playlist>>

    fun playlistSongs(playlistIds: List<String>): Flow<List<PlaylistSong>>
}

enum class StarType {
    Song,
    Album,
    Artist,
}
