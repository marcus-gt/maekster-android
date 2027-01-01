package com.subtracks.playback

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import androidx.annotation.OptIn
import androidx.annotation.StringRes
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import androidx.paging.PagingSource
import com.subtracks.R
import com.subtracks.data.audiomuse.MoodRadioResult
import com.subtracks.data.audiomuse.RadioMood
import com.subtracks.data.db.LetterBucket
import com.subtracks.data.db.SubtracksDatabase
import com.subtracks.data.db.albumsPageQuery
import com.subtracks.data.db.artistsPageQuery
import com.subtracks.data.db.letterBucketsQuery
import com.subtracks.data.db.libraryCountQuery
import com.subtracks.data.db.playlistsPageQuery
import com.subtracks.data.mix.MixSeed
import com.subtracks.data.model.Album
import com.subtracks.data.model.PinKind
import com.subtracks.data.model.PinnedItem
import com.subtracks.data.model.Playlist
import com.subtracks.data.prefs.AlbumSort
import com.subtracks.data.prefs.ArtistSort
import com.subtracks.data.prefs.LibraryListTab
import com.subtracks.data.prefs.ListQuery
import com.subtracks.data.prefs.PlaylistSort
import com.subtracks.data.prefs.SortNameMode
import com.subtracks.data.repo.DownloadRepository
import com.subtracks.data.repo.QueueRepository
import com.subtracks.data.repo.SourceRepository
import com.subtracks.ui.discover.moodRadioMessage
import com.subtracks.ui.discover.title
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeout

/** A car play or mix that could not start, with the message the driver sees (the phone's own where one exists). */
internal class AutoPlayException(
    @param:StringRes val messageRes: Int,
    cause: Throwable? = null,
) : Exception(null, cause)

/**
 * The mixes the car's Home offers. Players start through the session (see [PlaybackController.sessionMix]); everything
 * else is a Room or preference read. The Queue Builder is not in the car (AA-03c): picking needs toggles on one screen,
 * which the media browse screens cannot show.
 */
internal class AutoMixes(
    val smartShuffle: SmartShufflePlayer,
    val instantMix: InstantMixPlayer,
    val moodRadio: MoodRadioPlayer,
    /** AudioMuse is set up for the server (whether the app is online is checked separately). */
    val moodsConfigured: (sourceId: Long) -> Flow<Boolean>,
)

/**
 * The Android Auto browse tree and its play routing. Browsing reads Room only; a play id goes through the same queue
 * calls as the phone, in their session form, so the car leaves the queue tables exactly as the phone would.
 *
 * Ids: `home/<node>`, `album|playlist|artist/<src>/<id>`, `song/<src>/<songId>/<album|playlist>/<ctx>/<n>` (n is the album
 * ordinal or the playlist position) and `act/<verb>/...`. Every path segment is [Uri.encode]d.
 */
@OptIn(UnstableApi::class)
internal class AutoPlayRouter(
    private val db: SubtracksDatabase,
    private val sources: SourceRepository,
    private val playback: PlaybackController,
    private val downloads: DownloadRepository,
    private val queues: QueueRepository,
    private val mixes: AutoMixes,
    /** The phone's name sort setting, so the car's A-Z lists match the Library's. */
    private val sortNameMode: Flow<SortNameMode> = flowOf(SortNameMode.SortName),
) {
    suspend fun children(
        context: Context,
        parent: String,
    ): List<MediaItem> {
        if (parent == ROOT) {
            return listOf(
                browseItem(HOME, context.getString(R.string.navigation_tabs_home), extras = gridChildren()),
                browseItem(LIBRARY, context.getString(R.string.navigation_tabs_library), extras = listChildren()),
            )
        }
        val source =
            sources.activeConfig().first()?.takeUnless { it.needsSignIn }
                ?: return listOf(browseItem("setup", context.getString(R.string.auto_open_phone), browsable = false))
        val src = source.id
        val parts = parent.split('/').map(Uri::decode)
        return when {
            parent == HOME -> home(context, src)
            parent == LIBRARY -> library(context, src)
            parent == LIB_PLAYLISTS -> playlists(context, src)
            parent == LIB_ALBUMS -> lettered(context, src, artists = false)
            parent == LIB_ARTISTS -> lettered(context, src, artists = true)
            parts.size == 5 && parts[0] == LIBRARY -> letterPart(context, src, parts)
            parent == ADDED -> albums(src, MORE_LIMIT, recentlyPlayed = false).map { albumTile(context, src, it) }
            parent == PLAYED -> albums(src, MORE_LIMIT, recentlyPlayed = true).map { albumTile(context, src, it) }
            parent == STATIONS -> stations(context, src)
            parent == MOOD_RADIO -> moodRadios(context, src)
            parts.size != 3 || parts[1] != src.toString() -> emptyList()
            parts[0] == "album" -> album(context, src, parts[2])
            parts[0] == "playlist" -> playlist(context, src, parts[2])
            parts[0] == "artist" -> artist(context, src, parts[2])
            else -> emptyList()
        }
    }

    /** One item by id: a browsable node directly, a playable one from its parent's children. */
    suspend fun item(
        context: Context,
        mediaId: String,
    ): MediaItem? {
        if (mediaId in setOf(HOME, LIBRARY)) return children(context, ROOT).firstOrNull { it.mediaId == mediaId }
        if (mediaId.startsWith("$HOME/")) return homeNode(context, mediaId)
        if (mediaId.startsWith("$LIBRARY/")) {
            val segments = mediaId.split('/')
            val parent = if (segments.size > 2) segments.take(2).joinToString("/") else LIBRARY
            return children(context, parent).firstOrNull { it.mediaId == mediaId }
        }
        val parts = mediaId.split('/').map(Uri::decode)
        val parent =
            when {
                parts.size == 3 && parts[0] in NODE_KINDS -> {
                    return node(context, parts[0], parts[1].toLongOrNull() ?: return null, parts[2])
                }

                parts.size == 6 && parts[0] == "song" -> {
                    nodeId(parts[3], parts[1], parts[4])
                }

                parts.size == 5 && parts[0] == "act" && parts[1] in setOf("play", "shuffle", "radio") -> {
                    nodeId(parts[2], parts[3], parts[4])
                }

                parts.size == 4 && parts[0] == "act" && parts[1] == "moodradio" -> {
                    MOOD_RADIO
                }

                else -> {
                    HOME
                }
            }
        return children(context, parent).firstOrNull { it.mediaId == mediaId }
    }

    private fun homeNode(
        context: Context,
        mediaId: String,
    ): MediaItem? {
        val title =
            when (mediaId) {
                ADDED -> R.string.home_section_recently_added
                PLAYED -> R.string.resources_sort_by_recently_played
                STATIONS -> R.string.artist_radio
                MOOD_RADIO -> R.string.mood_radio
                else -> return null
            }
        return browseItem(mediaId, context.getString(title), extras = if (mediaId == ADDED || mediaId == PLAYED) gridChildren() else null)
    }

    // ---- Home ----

    private suspend fun home(
        context: Context,
        src: Long,
    ): List<MediaItem> {
        val offline = playback.offline
        val moods = moodsAvailable(src)
        val items = mutableListOf<MediaItem>()

        val pinned = context.getString(R.string.home_pinned)
        items += pins(src, offline).map { pinTile(context, it, pinned) }

        if (!offline) {
            for ((more, recentlyPlayed, title) in listOf(
                Triple(ADDED, false, R.string.home_section_recently_added),
                Triple(PLAYED, true, R.string.resources_sort_by_recently_played),
            )) {
                val group = context.getString(title)
                val albums = albums(src, SHELF_LIMIT + 1, recentlyPlayed)
                items += albums.take(SHELF_LIMIT).map { albumTile(context, src, it, group) }
                if (albums.size >
                    SHELF_LIMIT
                ) {
                    items += browseItem(more, context.getString(R.string.controls_more), extras = groupExtras(group))
                }
            }
        }

        val radio = context.getString(R.string.auto_radio)
        items += action("act/smartshuffle/$src", context.getString(R.string.smart_shuffle_title), context, AutoIcon.SmartShuffle, radio)
        if (db
                .mixDao()
                .stationArtists(src)
                .first()
                .isNotEmpty()
        ) {
            items += category(STATIONS, R.string.artist_radio, context, AutoIcon.ArtistRadio, radio)
        }
        if (moods) items += category(MOOD_RADIO, R.string.mood_radio, context, AutoIcon.MoodRadio, radio)
        return items
    }

    /** Mood picks and mood radios need AudioMuse and the network, as on the widgets. */
    private suspend fun moodsAvailable(src: Long): Boolean = !playback.offline && mixes.moodsConfigured(src).first()

    private suspend fun pins(
        src: Long,
        offline: Boolean,
    ): List<PinnedItem> {
        val pins = db.pinDao()
        val page = (if (offline) pins.downloadedPins(src) else pins.resolvedPins(src)).firstPage(PIN_LIMIT)
        return page.take(PIN_LIMIT)
    }

    private suspend fun albums(
        src: Long,
        limit: Int,
        recentlyPlayed: Boolean,
    ): List<Album> {
        if (playback.offline) return emptyList()
        val library = db.libraryDao()
        return (if (recentlyPlayed) library.recentlyPlayedAlbums(src, limit) else library.recentlyAddedAlbums(src, limit)).first()
    }

    // ---- Library ----

    /** The playing album and artist (when the library has them), then Playlists, Albums and Artists; empty rows hidden. */
    private suspend fun library(
        context: Context,
        src: Long,
    ): List<MediaItem> {
        val library = db.libraryDao()
        val items = mutableListOf<MediaItem>()
        val playing =
            playback.state.value.item
                ?.takeIf { (it.sourceId ?: src) == src }
        val nowPlaying = context.getString(R.string.now_playing_header)
        playing?.albumId?.let { library.albumOnce(src, it) }?.let { album ->
            items +=
                browseItem(
                    nodeId("album", src.toString(), album.id),
                    context.getString(R.string.auto_current_album),
                    subtitle = album.name,
                    artwork = album.coverArt?.let { AutoArtUris.cover(context, src, it) },
                    extras = groupExtras(nowPlaying),
                )
        }
        playing?.artistId?.let { library.artistOnce(src, it) }?.let { artist ->
            items +=
                browseItem(
                    nodeId("artist", src.toString(), artist.id),
                    context.getString(R.string.auto_current_artist),
                    subtitle = artist.name,
                    artwork = AutoArtUris.artist(context, src, artist.id),
                    extras = groupExtras(nowPlaying).apply { putAll(gridChildren(browsableOnly = true)) },
                )
        }
        val group = context.getString(R.string.navigation_tabs_library)
        if (playlistRows(src, 1).isNotEmpty()) {
            items +=
                browseItem(
                    LIB_PLAYLISTS,
                    context.getString(R.string.resources_playlist_name),
                    extras = groupExtras(group).apply { putAll(gridChildren()) },
                )
        }
        for ((id, title, artists) in listOf(
            Triple(LIB_ALBUMS, R.string.resources_album_name, false),
            Triple(LIB_ARTISTS, R.string.resources_artist_name, true),
        )) {
            val total = count(src, artists)
            if (total == 0L) continue
            // Letters are a list of rows; a short list shows its albums or artists straight away as a grid.
            val style = if (total > LETTER_THRESHOLD) listChildren() else gridChildren(browsableOnly = true)
            items += browseItem(id, context.getString(title), extras = groupExtras(group).apply { putAll(style) })
        }
        return items
    }

    /** Online the phone's Home order (newest change first); offline the downloaded ones by name, as the phone's offline Home. */
    private suspend fun playlistRows(
        src: Long,
        limit: Int,
    ): List<Playlist> {
        val library = db.libraryDao()
        if (!playback.offline) return library.recentlyChangedPlaylists(src, limit).first()
        return library.playlistsWindow(playlistsPageQuery(src, "", PlaylistSort.Name, false, downloaded = true, window = 0 until limit))
    }

    private suspend fun playlists(
        context: Context,
        src: Long,
    ): List<MediaItem> = playlistRows(src, MORE_LIMIT).map { playlistTile(context, src, it.id, it.name, it.coverArt) }

    private suspend fun count(
        src: Long,
        artists: Boolean,
    ): Long = db.libraryDao().countOnce(libraryCountQuery(src, artists, playback.offline))

    /**
     * Albums or Artists by name. Up to [LETTER_THRESHOLD] they show directly; above it, one row per letter, as the
     * Library's letter index, and a letter with more than [MORE_LIMIT] entries is split into numbered parts, so no car
     * list is longer than [MORE_LIMIT]. See [letterRows] for libraries too big for that.
     */
    private suspend fun lettered(
        context: Context,
        src: Long,
        artists: Boolean,
    ): List<MediaItem> {
        val total = count(src, artists).toInt()
        if (total <= LETTER_THRESHOLD) return window(context, src, artists, 0 until total)
        return letterRows(letterParts(src, artists, total)).map { partItem(context, src, artists, it) }
    }

    /**
     * `library/<albums|artists>/<src>/<first>/<last>`: that stretch of the name-sorted list, or, for a whole letter of
     * a very large library, that letter's parts.
     */
    private suspend fun letterPart(
        context: Context,
        src: Long,
        parts: List<String>,
    ): List<MediaItem> {
        val first = parts[3].toIntOrNull()
        val last = parts[4].toIntOrNull()
        val artists =
            when (parts[1]) {
                "albums" -> false
                "artists" -> true
                else -> return emptyList()
            }
        if (parts[2] != src.toString() || first == null || last == null || first < 0 || last < first) return emptyList()
        if (last - first < MORE_LIMIT) return window(context, src, artists, first..last)
        return letterParts(src, artists, count(src, artists).toInt())
            .filter { it.range.first >= first && it.range.last <= last }
            .take(MORE_LIMIT)
            .map { partItem(context, src, artists, it) }
    }

    private suspend fun letterParts(
        src: Long,
        artists: Boolean,
        total: Int,
    ): List<LetterPart> {
        val tab = if (artists) LibraryListTab.Artists else LibraryListTab.Albums
        val query = ListQuery(sort = AlbumSort.Name.name, downloaded = playback.offline)
        return letterParts(db.libraryDao().letterBucketsOnce(letterBucketsQuery(src, tab, query, "", sortNameMode.first())), total)
    }

    private fun partItem(
        context: Context,
        src: Long,
        artists: Boolean,
        part: LetterPart,
    ) = browseItem(
        "$LIBRARY/${if (artists) "artists" else "albums"}/$src/${part.range.first}/${part.range.last}",
        if (part.count == 1) part.letter else context.getString(R.string.auto_letter_part, part.letter, part.index, part.count),
        // A whole letter of a very large library opens a list of its parts; anything else opens its tiles.
        extras = if (part.range.last - part.range.first >= MORE_LIMIT) listChildren() else gridChildren(browsableOnly = true),
    )

    /** Rows [range] of the Library's name-sorted Albums or Artists list (offline, the downloaded list). */
    private suspend fun window(
        context: Context,
        src: Long,
        artists: Boolean,
        range: IntRange,
    ): List<MediaItem> {
        if (range.isEmpty()) return emptyList()
        val mode = sortNameMode.first()
        val offline = playback.offline
        val library = db.libraryDao()
        return if (artists) {
            library
                .artistsWindow(artistsPageQuery(src, 0, "", ArtistSort.Name, false, offline, mode, range))
                .map { artistTile(context, src, it.id, it.name) }
        } else {
            library
                .albumsWindow(albumsPageQuery(src, 0, "", AlbumSort.Name, false, offline, mode, range))
                .map { albumTile(context, src, it) }
        }
    }

    // ---- Search ----

    /**
     * The car's search (AA-05b): the phone's local FTS5 search, offline the downloaded matches only, grouped as
     * Artists, Albums, Songs and Playlists. A song plays its album from that song, as a track tap does. No server call.
     */
    suspend fun search(
        context: Context,
        query: String,
    ): List<MediaItem> {
        val q = query.trim()
        val src =
            sources
                .activeConfig()
                .first()
                ?.takeUnless { it.needsSignIn }
                ?.id
        if (q.isEmpty() || src == null) return emptyList()
        val found = matches(src, q)
        val artists = context.getString(R.string.resources_artist_name)
        val albums = context.getString(R.string.resources_album_name)
        val songs = context.getString(R.string.resources_song_name)
        val playlists = context.getString(R.string.resources_playlist_name)
        return found.artists.map { artistTile(context, src, it.id, it.name, artists) } +
            found.albums.map { albumTile(context, src, it, albums) } +
            found.songs.mapNotNull { row ->
                val song = row.song
                val albumId = song.albumId ?: return@mapNotNull null
                browseItem(
                    songId(src, song.id, albumId, albumOrdinal(src, albumId, song.id)),
                    song.title,
                    playable = true,
                    artwork = row.coverArt?.let { AutoArtUris.cover(context, src, it) },
                    extras = groupExtras(songs),
                    subtitle = song.artist,
                )
            } +
            found.playlists.map { playlistTile(context, src, it.id, it.name, it.coverArt, playlists) }
    }

    private data class Matches(
        val artists: List<com.subtracks.data.model.Artist>,
        val albums: List<Album>,
        val songs: List<com.subtracks.data.model.AlbumSongItem>,
        val playlists: List<Playlist>,
    )

    private suspend fun matches(
        src: Long,
        q: String,
    ): Matches {
        val library = db.libraryDao()
        val offline = playback.offline
        val mode = sortNameMode.first().name
        return Matches(
            library.searchArtists(src, q, SEARCH_LIMIT, mode, offline).first(),
            library.searchAlbums(src, q, SEARCH_LIMIT, mode, offline).first(),
            library.searchSongs(src, q, SEARCH_LIMIT, mode, offline).first(),
            library.searchPlaylists(src, q, SEARCH_LIMIT, offline).first(),
        )
    }

    /**
     * "Play <something> on maekster": the best local match, started exactly as the matching car tile would start it.
     * The assistant's focus (artist, album, song, playlist) picks the kind; otherwise an exact artist, album or
     * playlist name wins, then the first song, album, artist or playlist. An artist shuffles, as its Shuffle row; an
     * album or playlist plays in order; a song plays its album from that song. An empty query resumes the saved queue,
     * or starts Smart shuffle when there is none.
     */
    suspend fun playFromSearch(
        query: String,
        extras: Bundle?,
        publish: (MediaItemsWithStartPosition) -> Unit,
    ) {
        val src = playableSource()
        val q = query.trim()
        if (q.isEmpty()) {
            // Never replace a saved queue: if it can't resume, the driver gets the generic try again.
            if (queues.snapshot().size > 0) resume(forPlayback = true, publish) else play("act/smartshuffle/$src", publish)
            return
        }
        val focus = extras?.getString(MediaStore.EXTRA_MEDIA_FOCUS)

        fun term(key: String) = extras?.getString(key)?.trim()?.takeIf { it.isNotEmpty() } ?: q
        val artistId: (com.subtracks.data.model.Artist) -> String = { nodeId("artist", src.toString(), it.id) }
        val id =
            when (focus) {
                MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE -> {
                    matches(src, term(MediaStore.EXTRA_MEDIA_ARTIST)).artists.firstOrNull()?.let { "act/shuffle/${artistId(it)}" }
                }

                MediaStore.Audio.Albums.ENTRY_CONTENT_TYPE -> {
                    matches(src, term(MediaStore.EXTRA_MEDIA_ALBUM)).albums.firstOrNull()?.let {
                        "act/play/${nodeId("album", src.toString(), it.id)}"
                    }
                }

                PLAYLIST_FOCUS -> {
                    matches(src, term(PLAYLIST_EXTRA)).playlists.firstOrNull()?.let {
                        "act/play/${nodeId("playlist", src.toString(), it.id)}"
                    }
                }

                MediaStore.Audio.Media.ENTRY_CONTENT_TYPE -> {
                    matches(src, term(MediaStore.EXTRA_MEDIA_TITLE)).songs.firstNotNullOfOrNull { songPlayId(src, it) }
                }

                else -> {
                    val found = matches(src, q)
                    found.artists.firstOrNull { it.name.equals(q, ignoreCase = true) }?.let { "act/shuffle/${artistId(it)}" }
                        ?: found.albums.firstOrNull { it.name.equals(q, ignoreCase = true) }?.let {
                            "act/play/${nodeId("album", src.toString(), it.id)}"
                        }
                        ?: found.playlists.firstOrNull { it.name.equals(q, ignoreCase = true) }?.let {
                            "act/play/${nodeId("playlist", src.toString(), it.id)}"
                        }
                        ?: found.songs.firstNotNullOfOrNull { songPlayId(src, it) }
                        ?: found.albums.firstOrNull()?.let { "act/play/${nodeId("album", src.toString(), it.id)}" }
                        ?: found.artists.firstOrNull()?.let { "act/shuffle/${artistId(it)}" }
                        ?: found.playlists.firstOrNull()?.let { "act/play/${nodeId("playlist", src.toString(), it.id)}" }
                }
            } ?: throw AutoPlayException(R.string.auto_search_nothing)
        play(id, publish)
    }

    private suspend fun songPlayId(
        src: Long,
        row: com.subtracks.data.model.AlbumSongItem,
    ): String? {
        val albumId = row.song.albumId ?: return null
        return songId(src, row.song.id, albumId, albumOrdinal(src, albumId, row.song.id))
    }

    /** The song's place in its album, as the phone's album page numbers it (the track ids of [album] use it). */
    private suspend fun albumOrdinal(
        src: Long,
        albumId: String,
        songId: String,
    ): Long = db.queueDao().albumRank(src, albumId, songId) ?: 0L

    // ---- Radio ----

    private suspend fun stations(
        context: Context,
        src: Long,
    ): List<MediaItem> =
        db.mixDao().stationArtists(src).first().take(MORE_LIMIT).map { artist ->
            browseItem(
                "act/radio/artist/$src/${Uri.encode(artist.id)}",
                context.getString(R.string.artist_radio_queue, artist.name),
                playable = true,
                artwork = AutoArtUris.artist(context, src, artist.id),
            )
        }

    private suspend fun moodRadios(
        context: Context,
        src: Long,
    ): List<MediaItem> {
        if (!moodsAvailable(src)) return emptyList()
        return RadioMood.entries.map { mood ->
            action("act/moodradio/$src/${mood.key}", context.getString(mood.title()), context, AutoIcon.of(mood))
        }
    }

    // ---- Album, playlist and artist nodes ----

    private suspend fun node(
        context: Context,
        kind: String,
        src: Long,
        id: String,
    ): MediaItem? {
        if (src != sources.activeSourceIdOnce()) return null
        val library = db.libraryDao()
        return when (kind) {
            "album" -> library.albumOnce(src, id)?.let { albumTile(context, src, it) }
            "playlist" -> library.playlist(src, id).first()?.let { playlistTile(context, src, it.id, it.name, it.coverArt) }
            "artist" -> library.artistOnce(src, id)?.let { artistTile(context, src, it.id, it.name) }
            else -> null
        }
    }

    private suspend fun nodeExists(
        kind: String,
        src: Long,
        id: String,
    ): Boolean {
        val library = db.libraryDao()
        return when (kind) {
            "album" -> library.albumOnce(src, id) != null
            "playlist" -> library.playlist(src, id).first() != null
            "artist" -> library.artistOnce(src, id) != null
            else -> false
        }
    }

    private suspend fun album(
        context: Context,
        src: Long,
        albumId: String,
    ): List<MediaItem> {
        val tracks = albumTracks(src, albumId, context)
        if (tracks.isEmpty()) return emptyList()
        val node = nodeId("album", src.toString(), albumId)
        return playAndShuffle(context, node) + tracks.map { it.item }
    }

    private suspend fun playlist(
        context: Context,
        src: Long,
        playlistId: String,
    ): List<MediaItem> {
        val tracks = playlistTracks(src, playlistId, context)
        if (tracks.isEmpty()) return emptyList()
        val node = nodeId("playlist", src.toString(), playlistId)
        return playAndShuffle(context, node) + tracks
    }

    private suspend fun artist(
        context: Context,
        src: Long,
        artistId: String,
    ): List<MediaItem> {
        val library = db.libraryDao()
        val albums =
            (if (playback.offline) library.albumsForArtistDownloaded(src, artistId) else library.albumsForArtist(src, artistId))
                .first()
                .take(MORE_LIMIT)
        if (albums.isEmpty()) return emptyList()
        val node = nodeId("artist", src.toString(), artistId)
        return listOf(
            browseItem("act/shuffle/$node", context.getString(R.string.controls_shuffle), playable = true),
            browseItem("act/radio/$node", context.getString(R.string.artist_radio), playable = true),
        ) + albums.map { albumTile(context, src, it) }
    }

    private fun playAndShuffle(
        context: Context,
        node: String,
    ) = listOf(
        browseItem("act/play/$node", context.getString(R.string.controls_play), playable = true),
        browseItem("act/shuffle/$node", context.getString(R.string.controls_shuffle), playable = true),
    )

    private data class Track(
        val item: MediaItem,
        val ordinal: Long,
    )

    /** The album's rows (offline, only downloaded ones); with a [context] they carry artwork for the car. */
    private suspend fun albumTracks(
        sourceId: Long,
        albumId: String,
        context: Context? = null,
    ): List<Track> {
        val dao = db.queueDao()
        val rows = dao.albumSongs(sourceId, albumId, offset = 0, limit = TRACK_LIMIT)
        val downloaded = if (playback.offline) dao.completedSongIds(sourceId, rows.map { it.song.id }).toSet() else null
        return rows.mapIndexedNotNull { index, row ->
            val song = row.song
            if (downloaded != null && song.id !in downloaded) return@mapIndexedNotNull null
            val id = "song/$sourceId/${Uri.encode(song.id)}/album/${Uri.encode(albumId)}/$index"
            val art = context?.let { row.coverArt?.let { AutoArtUris.cover(context, sourceId, it) } }
            Track(browseItem(id, song.title, playable = true, artwork = art), index.toLong())
        }
    }

    private suspend fun playlistTracks(
        sourceId: Long,
        playlistId: String,
        context: Context,
    ): List<MediaItem> {
        val dao = db.queueDao()
        val rows = dao.playlistSongs(sourceId, playlistId, offset = 0, limit = TRACK_LIMIT)
        val downloaded = if (playback.offline) dao.completedSongIds(sourceId, rows.map { it.song.id }).toSet() else null
        return rows.mapNotNull { row ->
            val song = row.song
            if (downloaded != null && song.id !in downloaded) return@mapNotNull null
            val id = "song/$sourceId/${Uri.encode(song.id)}/playlist/${Uri.encode(playlistId)}/${row.position}"
            browseItem(id, song.title, playable = true, artwork = row.coverArt?.let { AutoArtUris.cover(context, sourceId, it) })
        }
    }

    // ---- Tiles ----

    private fun albumTile(
        context: Context,
        src: Long,
        album: Album,
        group: String? = null,
    ) = browseItem(
        nodeId("album", src.toString(), album.id),
        album.name,
        artwork = album.coverArt?.let { AutoArtUris.cover(context, src, it) },
        extras = group?.let(::groupExtras),
    )

    private fun playlistTile(
        context: Context,
        src: Long,
        id: String,
        name: String,
        coverArt: String?,
        group: String? = null,
    ) = browseItem(
        nodeId("playlist", src.toString(), id),
        name,
        artwork = coverArt?.let { AutoArtUris.cover(context, src, it) },
        extras = group?.let(::groupExtras),
    )

    private fun artistTile(
        context: Context,
        src: Long,
        id: String,
        name: String,
        group: String? = null,
    ) = browseItem(
        nodeId("artist", src.toString(), id),
        name,
        artwork = AutoArtUris.artist(context, src, id),
        extras = (group?.let(::groupExtras) ?: Bundle()).apply { putAll(gridChildren(browsableOnly = true)) },
    )

    private fun pinTile(
        context: Context,
        pin: PinnedItem,
        group: String,
    ): MediaItem =
        when (pin.kind) {
            PinKind.Album -> {
                browseItem(
                    nodeId("album", pin.sourceId.toString(), pin.refId),
                    pin.name,
                    artwork = pin.coverArt?.let { AutoArtUris.cover(context, pin.sourceId, it) },
                    extras = groupExtras(group),
                )
            }

            PinKind.Playlist -> {
                playlistTile(context, pin.sourceId, pin.refId, pin.name, pin.coverArt, group)
            }

            PinKind.Artist -> {
                artistTile(context, pin.sourceId, pin.refId, pin.name, group)
            }
        }

    private fun action(
        id: String,
        title: String,
        context: Context,
        icon: AutoIcon,
        group: String? = null,
    ) = browseItem(id, title, playable = true, artwork = AutoArtUris.icon(context, icon), extras = categoryExtras(group))

    private fun category(
        id: String,
        title: Int,
        context: Context,
        icon: AutoIcon,
        group: String,
    ) = browseItem(id, context.getString(title), artwork = AutoArtUris.icon(context, icon), extras = categoryExtras(group))

    // ---- Playback ----

    suspend fun play(
        mediaId: String,
        publish: (MediaItemsWithStartPosition) -> Unit,
    ) {
        val src = playableSource()
        val p = mediaId.split('/').map(Uri::decode)
        val deliver: (PlaybackWindow) -> Unit = { publish(it.mediaItems(src)) }
        val sessionMix: suspend (Long, List<String>, String) -> Unit = { sourceId, songIds, label ->
            playback.sessionMix(sourceId, songIds, label, deliver)
        }
        require(p.size >= 3 && (p[0] == "act" || p[0] == "song")) { UNKNOWN }
        if (p[0] == "song") {
            require(p.size == 6 && p[1] == src.toString()) { UNKNOWN }
            val ordinal = p[5].toLong()
            when (p[3]) {
                "album" -> {
                    require(albumTracks(src, p[4]).any { it.ordinal == ordinal && it.item.mediaId == mediaId }) { UNKNOWN }
                    playback.sessionAlbum(src, p[4], ordinal, deliver)
                }

                "playlist" -> {
                    require(db.libraryDao().playlist(src, p[4]).first() != null) { UNKNOWN }
                    val start = queues.playlistOrdinal(src, p[4], ordinal)
                    playback.sessionPlay(listOf(queues.playlistEntry(src, p[4])), start, deliver)
                }

                else -> {
                    throw IllegalArgumentException(UNKNOWN)
                }
            }
            return
        }
        val verb = p[1]
        if (verb in setOf("play", "shuffle", "radio")) {
            require(p.size == 5 && p[3] == src.toString() && nodeExists(p[2], src, p[4])) { UNKNOWN }
            val id = p[4]
            when {
                verb == "play" && p[2] == "album" -> {
                    playback.sessionPlay(listOf(queues.albumEntry(src, id)), 0, deliver, disableShuffle = true)
                }

                verb == "play" && p[2] == "playlist" -> {
                    playback.sessionPlay(listOf(queues.playlistEntry(src, id)), 0, deliver, disableShuffle = true)
                }

                verb == "shuffle" -> {
                    val entry =
                        when (p[2]) {
                            "album" -> queues.albumEntry(src, id)
                            "playlist" -> queues.playlistEntry(src, id)
                            else -> queues.artistEntry(src, id)
                        }
                    playback.sessionShuffle(listOf(entry), deliver)
                }

                verb == "radio" && p[2] == "artist" -> {
                    mix(R.string.mix_failed) { mixes.instantMix.play(MixSeed.Artist(id), src, sessionMix) }
                }

                else -> {
                    throw IllegalArgumentException(UNKNOWN)
                }
            }
            return
        }
        when (verb) {
            "smartshuffle" -> {
                require(p.size == 3 && p[2] == src.toString()) { UNKNOWN }
                mix(R.string.mix_failed) {
                    mixes.smartShuffle.play { sourceId, songIds ->
                        sessionMix(sourceId, songIds, QueueCollection.SmartShuffle.storedLabel)
                    }
                }
            }

            "moodradio" -> {
                require(p.size == 4 && p[2] == src.toString() && moodsAvailable(src)) { UNKNOWN }
                val mood = requireNotNull(RadioMood.entries.firstOrNull { it.key == p[3] }) { UNKNOWN }
                var result: MoodRadioResult? = null
                // A mood radio that finds nothing says why, as on the phone (no matches, not in the library, no AudioMuse).
                mix(R.string.mood_radio_failed, moodMessage = { result?.let(::moodRadioMessage) }) {
                    result =
                        mixes.moodRadio.play(mood) { sourceId, songIds, picked ->
                            sessionMix(sourceId, songIds, QueueCollection.forMood(picked).storedLabel)
                        }
                    result is MoodRadioResult.Ready
                }
            }

            else -> {
                throw IllegalArgumentException(UNKNOWN)
            }
        }
    }

    /**
     * Runs a mix start. Nothing to mix becomes [R.string.mix_empty] (or the mood radio's own reason, via [moodMessage]),
     * any other failure [failed], so the driver gets the phone's message.
     */
    private suspend fun mix(
        @StringRes failed: Int,
        moodMessage: () -> Int? = { null },
        start: suspend () -> Boolean,
    ) {
        val started =
            try {
                start()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: AutoPlayException) {
                throw error
            } catch (error: Exception) {
                throw AutoPlayException(failed, error)
            }
        if (!started) throw AutoPlayException(moodMessage() ?: R.string.mix_empty)
    }

    /**
     * Now Playing's Instant Mix button: a mix seeded on the playing song, as the song menu's Instant Mix on the phone.
     * Online it may ask the server; offline it uses the cached or local mix of downloaded songs.
     */
    suspend fun mixFromPlaying() {
        val item = playback.state.value.item ?: throw AutoPlayException(R.string.mix_empty)
        mix(R.string.mix_failed) { mixes.instantMix.play(MixSeed.Song(item.id), item.sourceId) }
    }

    /**
     * Loads the saved queue paused, as opening the app does, so after a cold start the car's media card shows the
     * last track with Play enabled. Does nothing when the controller is already connected or connecting.
     */
    fun prepareResume() = playback.connect()

    suspend fun resume(
        forPlayback: Boolean,
        publish: (MediaItemsWithStartPosition) -> Unit,
    ) {
        if (!forPlayback) {
            val song = requireNotNull(queues.itemAt(queues.snapshot(), queues.cursor())).song
            require(song.sourceId == sources.activeSourceIdOnce())
            publish(MediaItemsWithStartPosition(listOf(browseItem(song.id, song.title, playable = true)), 0, queues.cursorPositionMs()))
            return
        }
        val sourceId = playableSource()
        playback.sessionResume { publish(it.mediaItems(sourceId)) }
    }

    /**
     * Fires when what Home shows may have changed: server, offline mode, pins, the recent rows, AudioMuse or the stations. The caller debounces it, so the grid doesn't reorder under the driver's finger.
     */
    @kotlin.OptIn(ExperimentalCoroutinesApi::class)
    fun homeChanges(): Flow<Any> =
        combine(sources.activeSourceId(), sources.offline) { id, offline -> id to offline }
            .distinctUntilChanged()
            .flatMapLatest { (src, offline) ->
                if (src == null) {
                    flowOf(listOf<Any?>(null, offline))
                } else {
                    val library = db.libraryDao()
                    combine(
                        db.pinDao().pins(src, PIN_LIMIT),
                        library.recentlyAddedAlbums(src, SHELF_LIMIT + 1).map { albums -> albums.map { it.id } },
                        library.recentlyPlayedAlbums(src, SHELF_LIMIT + 1).map { albums -> albums.map { it.id } },
                        mixes.moodsConfigured(src),
                        db.mixDao().stationArtists(src).map { it.isEmpty() },
                    ) { pins, added, played, moods, noStations -> listOf(src, offline, pins, added, played, moods, noStations) }
                }
            }.distinctUntilChanged()

    /**
     * Fires when what Library shows may have changed: server, offline mode, the name sort, the playing album or artist,
     * or the lists themselves (their letter index moves whenever a sync adds or removes an entry).
     */
    @kotlin.OptIn(ExperimentalCoroutinesApi::class)
    fun libraryChanges(): Flow<Any> =
        combine(sources.activeSourceId(), sources.offline, sortNameMode) { id, offline, mode -> Triple(id, offline, mode) }
            .distinctUntilChanged()
            .flatMapLatest { (src, offline, mode) ->
                if (src == null) {
                    flowOf(listOf<Any?>(null, offline))
                } else {
                    val library = db.libraryDao()
                    val query = ListQuery(sort = AlbumSort.Name.name, downloaded = offline)
                    combine(
                        playback.state
                            .map {
                                it.item?.let { item ->
                                    listOf(item.sourceId, item.albumId, item.artistId)
                                }
                            }.distinctUntilChanged(),
                        library.letterBuckets(letterBucketsQuery(src, LibraryListTab.Albums, query, "", mode)),
                        library.letterBuckets(letterBucketsQuery(src, LibraryListTab.Artists, query, "", mode)),
                        library.recentlyChangedPlaylists(src, MORE_LIMIT).map { playlists -> playlists.map { it.id to it.name } },
                    ) { playing, albums, artists, playlists -> listOf(src, offline, mode, playing, albums, artists, playlists) }
                }
            }.distinctUntilChanged()

    private suspend fun playableSource(): Long {
        if (playback.target.value != PlaybackTarget.Phone) throw AutoPlayException(R.string.auto_casting)
        val source = requireNotNull(sources.activeConfig().first()?.takeUnless { it.needsSignIn })
        withTimeout(10_000) { sources.activeSource.first { it == source.id } }
        return source.id
    }

    private fun PlaybackWindow.mediaItems(sourceId: Long): MediaItemsWithStartPosition {
        check(sources.activeSource.value == sourceId && items.all { it.sourceId == sourceId })
        val media = items.map { it.toMediaItem(sources, downloads) }
        check(media[startIndex].localConfiguration != null)
        return MediaItemsWithStartPosition(media, startIndex, startPositionMs)
    }

    companion object {
        const val ROOT = "root"
        const val HOME = "home"
        const val LIBRARY = "library"
        const val ADDED = "home/added"
        const val PLAYED = "home/played"
        const val STATIONS = "home/stations"
        const val MOOD_RADIO = "home/moodradio"
        const val LIB_PLAYLISTS = "library/playlists"
        const val LIB_ALBUMS = "library/albums"
        const val LIB_ARTISTS = "library/artists"

        /** Albums or artists above this count get A-Z rows instead of one grid. */
        const val LETTER_THRESHOLD = 60

        /** Tiles per Home shelf before More. */
        const val SHELF_LIMIT = 6
        const val PIN_LIMIT = 12

        /** No car list holds more than this. */
        const val MORE_LIMIT = 100
        private const val TRACK_LIMIT = 99
        private val NODE_KINDS = setOf("album", "playlist", "artist")
        private const val UNKNOWN = "Unknown or stale library item"

        private fun nodeId(
            kind: String,
            src: String,
            id: String,
        ) = "$kind/$src/${Uri.encode(id)}"

        /** A song of an album, at its album ordinal: plays the album from that song. */
        private fun songId(
            src: Long,
            songId: String,
            albumId: String,
            ordinal: Long,
        ) = "song/$src/${Uri.encode(songId)}/album/${Uri.encode(albumId)}/$ordinal"

        /** Results per kind in the car's search. */
        private const val SEARCH_LIMIT = 10

        /** The assistant's playlist focus (`MediaStore.Audio.Playlists.ENTRY_CONTENT_TYPE`). */
        private const val PLAYLIST_FOCUS = "vnd.android.cursor.item/playlist"

        /** The assistant's playlist name (`MediaStore.EXTRA_MEDIA_PLAYLIST`, deprecated but still sent). */
        private const val PLAYLIST_EXTRA = "android.intent.extra.playlist"

        private fun groupExtras(group: String) = Bundle().apply { putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, group) }

        /** An action tile: the car draws its icon tinted, in the category grid style. */
        private fun categoryExtras(group: String?) =
            (group?.let(::groupExtras) ?: Bundle()).apply {
                putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_SINGLE_ITEM, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_CATEGORY_GRID_ITEM)
            }

        /** A node whose browsable children the car shows as plain rows. */
        private fun listChildren() =
            Bundle().apply {
                putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM)
            }

        /** A node whose children the car shows as an artwork grid. */
        private fun gridChildren(browsableOnly: Boolean = false) =
            Bundle().apply {
                putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM)
                if (!browsableOnly) {
                    putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM)
                }
            }
    }
}

internal data class LetterPart(
    val letter: String,
    /** Positions in the name-sorted list, inclusive. */
    val range: IntRange,
    /** 1-based part of the letter, of [count]. */
    val index: Int,
    val count: Int,
)

/** Splits the letter index of a [total]-row list into parts of at most [size] rows, in list order. */
internal fun letterParts(
    buckets: List<LetterBucket>,
    total: Int,
    size: Int = AutoPlayRouter.MORE_LIMIT,
): List<LetterPart> =
    buckets.flatMapIndexed { i, bucket ->
        val end = (buckets.getOrNull(i + 1)?.position ?: total).coerceAtMost(total)
        if (end <= bucket.position) return@flatMapIndexed emptyList()
        val count = (end - bucket.position + size - 1) / size
        (0 until count).map { part ->
            val first = bucket.position + part * size
            LetterPart(bucket.letter, first..minOf(first + size, end) - 1, part + 1, count)
        }
    }

/**
 * The rows of the car's Albums or Artists list: every part while they fit one list of [limit], else one row per letter
 * (each opening its parts), so even a library of many thousand albums stays reachable within bounded lists.
 */
internal fun letterRows(
    parts: List<LetterPart>,
    limit: Int = AutoPlayRouter.MORE_LIMIT,
): List<LetterPart> {
    if (parts.size <= limit) return parts
    return parts
        .groupBy { it.letter }
        .map { (letter, ofLetter) -> LetterPart(letter, ofLetter.first().range.first..ofLetter.last().range.last, 1, 1) }
        .take(limit)
}

private suspend fun <T : Any> PagingSource<Int, T>.firstPage(size: Int): List<T> =
    (load(PagingSource.LoadParams.Refresh(null, size, false)) as? PagingSource.LoadResult.Page)?.data.orEmpty()

internal fun browseItem(
    id: String,
    title: String,
    playable: Boolean = false,
    browsable: Boolean = !playable,
    artwork: Uri? = null,
    extras: Bundle? = null,
    subtitle: String? = null,
): MediaItem =
    MediaItem
        .Builder()
        .setMediaId(id)
        .setMediaMetadata(
            MediaMetadata
                .Builder()
                .setTitle(title)
                .setSubtitle(subtitle)
                .setIsBrowsable(browsable)
                .setIsPlayable(playable)
                .setArtworkUri(artwork)
                .setExtras(extras)
                .build(),
        ).build()
