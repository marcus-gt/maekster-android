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

    /** One page of the server's most recently played albums, newest first. Empty where the server has no such list. */
    suspend fun recentlyPlayedAlbums(count: Int): List<RecentAlbumPlay> = emptyList()

    /** One album's songs with the server's play data. */
    suspend fun albumSongs(albumId: String): List<Song> = emptyList()
}

/** When the server last played an album; [played] is null when it doesn't say. */
data class RecentAlbumPlay(
    val albumId: String,
    val played: Long?,
)

enum class StarType {
    Song,
    Album,
    Artist,
}
