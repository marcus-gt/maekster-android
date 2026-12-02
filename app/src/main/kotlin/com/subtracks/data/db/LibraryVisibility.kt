package com.subtracks.data.db

import androidx.room3.DatabaseView

internal const val VISIBLE_ALBUMS_SQL =
    "SELECT albums.rowid AS rowid, albums.* FROM library_albums albums WHERE albums.libraryId IS NULL OR NOT " +
        "EXISTS (SELECT 1 FROM music_folders folder WHERE folder.sourceId = albums.sourceId AND folder.id = " +
        "albums.libraryId AND folder.enabled = 0)"

@DatabaseView(viewName = "albums", value = VISIBLE_ALBUMS_SQL)
class VisibleAlbum

internal const val VISIBLE_SONGS_SQL =
    "SELECT songs.rowid AS rowid, songs.* FROM library_songs songs WHERE songs.libraryId IS NULL OR NOT EXISTS " +
        "(SELECT 1 FROM music_folders folder WHERE folder.sourceId = songs.sourceId AND folder.id = songs.libraryId " +
        "AND folder.enabled = 0)"

@DatabaseView(viewName = "songs", value = VISIBLE_SONGS_SQL)
class VisibleSong

internal const val VISIBLE_DISCS_SQL =
    "SELECT discs.* FROM library_discs discs WHERE EXISTS (SELECT 1 FROM albums parent WHERE parent.sourceId = " +
        "discs.sourceId AND parent.id = discs.albumId)"

@DatabaseView(viewName = "discs", value = VISIBLE_DISCS_SQL)
class VisibleDisc

internal const val VISIBLE_ALBUM_ARTISTS_SQL =
    "SELECT album_artists.* FROM library_album_artists album_artists WHERE EXISTS (SELECT 1 FROM albums parent " +
        "WHERE parent.sourceId = album_artists.sourceId AND parent.id = album_artists.albumId)"

@DatabaseView(viewName = "album_artists", value = VISIBLE_ALBUM_ARTISTS_SQL)
class VisibleAlbumArtistRef

internal const val VISIBLE_SONG_ARTISTS_SQL =
    "SELECT song_artists.* FROM library_song_artists song_artists WHERE EXISTS (SELECT 1 FROM songs parent WHERE " +
        "parent.sourceId = song_artists.sourceId AND parent.id = song_artists.songId)"

@DatabaseView(viewName = "song_artists", value = VISIBLE_SONG_ARTISTS_SQL)
class VisibleSongArtistRef

internal const val VISIBLE_SONG_GENRES_SQL =
    "SELECT song_genres.* FROM library_song_genres song_genres WHERE EXISTS (SELECT 1 FROM songs parent WHERE " +
        "parent.sourceId = song_genres.sourceId AND parent.id = song_genres.songId)"

@DatabaseView(viewName = "song_genres", value = VISIBLE_SONG_GENRES_SQL)
class VisibleSongGenre

internal const val VISIBLE_ALBUM_LABELS_SQL =
    "SELECT album_labels.* FROM library_album_labels album_labels WHERE EXISTS (SELECT 1 FROM albums parent " +
        "WHERE parent.sourceId = album_labels.sourceId AND parent.id = album_labels.albumId)"

@DatabaseView(viewName = "album_labels", value = VISIBLE_ALBUM_LABELS_SQL)
class VisibleAlbumLabel

internal const val VISIBLE_ALBUM_RELEASE_TYPES_SQL =
    "SELECT album_release_types.* FROM library_album_release_types album_release_types WHERE EXISTS (SELECT 1 " +
        "FROM albums parent WHERE parent.sourceId = album_release_types.sourceId AND parent.id = " +
        "album_release_types.albumId)"

@DatabaseView(viewName = "album_release_types", value = VISIBLE_ALBUM_RELEASE_TYPES_SQL)
class VisibleAlbumReleaseType

internal const val VISIBLE_ARTISTS_SQL =
    """
    SELECT artist.rowid AS rowid, artist.* FROM library_artists artist
    WHERE NOT EXISTS (SELECT 1 FROM music_folders WHERE sourceId = artist.sourceId AND enabled = 0)
       OR EXISTS (SELECT 1 FROM albums WHERE sourceId = artist.sourceId AND artistId = artist.id)
       OR EXISTS (SELECT 1 FROM songs WHERE sourceId = artist.sourceId AND artistId = artist.id)
       OR EXISTS (SELECT 1 FROM album_artists WHERE sourceId = artist.sourceId AND artistId = artist.id)
       OR EXISTS (SELECT 1 FROM song_artists WHERE sourceId = artist.sourceId AND artistId = artist.id)
       OR (NOT EXISTS (SELECT 1 FROM library_albums WHERE sourceId = artist.sourceId AND artistId = artist.id)
           AND NOT EXISTS (SELECT 1 FROM library_songs WHERE sourceId = artist.sourceId AND artistId = artist.id)
           AND NOT EXISTS (SELECT 1 FROM library_album_artists WHERE sourceId = artist.sourceId AND artistId = artist.id)
           AND NOT EXISTS (SELECT 1 FROM library_song_artists WHERE sourceId = artist.sourceId AND artistId = artist.id))
    """

@DatabaseView(viewName = "artists", value = VISIBLE_ARTISTS_SQL)
class VisibleArtist
