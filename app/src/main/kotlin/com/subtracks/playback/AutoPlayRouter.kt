package com.subtracks.playback

import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import androidx.paging.PagingSource
import com.subtracks.R
import com.subtracks.data.audiomuse.MoodRadioResult
import com.subtracks.data.audiomuse.QueueBuilderMood
import com.subtracks.data.audiomuse.RadioMood
import com.subtracks.data.db.SubtracksDatabase
import com.subtracks.data.mix.MixSeed
import com.subtracks.data.mix.QueueBuilderIndex
import com.subtracks.data.mix.QueueBuilderPicks
import com.subtracks.data.mix.QueueBuilderSelection
import com.subtracks.data.mix.available
import com.subtracks.data.model.Album
import com.subtracks.data.model.PinKind
import com.subtracks.data.model.PinnedItem
import com.subtracks.data.repo.DownloadRepository
import com.subtracks.data.repo.QueueRepository
import com.subtracks.data.repo.SourceRepository
import com.subtracks.ui.discover.title
import com.subtracks.widget.DecadeGroup
import com.subtracks.widget.widgetGenres
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeout

/**
 * The mixes and Queue Builder state the car's Home offers. Players start through the session (see
 * [PlaybackController.sessionMix]); everything else is a Room or preference read.
 */
internal class AutoMixes(
    val queueBuilder: QueueBuilderPlayer,
    val smartShuffle: SmartShufflePlayer,
    val instantMix: InstantMixPlayer,
    val moodRadio: MoodRadioPlayer,
    val index: suspend (sourceId: Long, downloadedOnly: Boolean) -> QueueBuilderIndex,
    val picks: (sourceId: Long) -> Flow<QueueBuilderPicks>,
    val builtPicks: (sourceId: Long) -> Flow<QueueBuilderPicks?>,
    /** AudioMuse is set up for the server (whether the app is online is checked separately). */
    val moodsConfigured: (sourceId: Long) -> Flow<Boolean>,
)

/**
 * The Android Auto browse tree and its play routing. Browsing reads Room only; a play id goes through the same queue
 * calls as the phone, in their session form, so the car leaves the queue tables exactly as the phone would.
 *
 * Ids: `home/<node>`, `album|playlist|artist/<src>/<id>`, `song/<src>/<songId>/<album|playlist>/<ctx>/<n>` (n is the album
 * ordinal or the playlist position), `qb/<src>/<genres>/<decades>/<moods>` (a Queue Builder page, see [AutoPicks]) and
 * `act/<verb>/...`. Every path segment is [Uri.encode]d.
 */
@OptIn(UnstableApi::class)
internal class AutoPlayRouter(
    private val db: SubtracksDatabase,
    private val sources: SourceRepository,
    private val playback: PlaybackController,
    private val downloads: DownloadRepository,
    private val queues: QueueRepository,
    private val mixes: AutoMixes,
) {
    suspend fun children(
        context: Context,
        parent: String,
    ): List<MediaItem> {
        if (parent == ROOT) {
            return listOf(
                browseItem(HOME, context.getString(R.string.navigation_tabs_home), extras = gridChildren()),
                browseItem(QUEUE_BUILDER, context.getString(R.string.queue_builder_title), extras = categoryGridChildren()),
                browseItem(LIBRARY, context.getString(R.string.navigation_tabs_library)),
            )
        }
        val source =
            sources.activeConfig().first()?.takeUnless { it.needsSignIn }
                ?: return listOf(browseItem("setup", context.getString(R.string.auto_open_phone), browsable = false))
        val src = source.id
        if (parent == QUEUE_BUILDER) return builderPage(context, src, AutoPicks())
        if (parent.startsWith("$BUILDER_PAGE/")) {
            val (pageSrc, picks) = AutoPicks.parse(parent.removePrefix("$BUILDER_PAGE/")) ?: return emptyList()
            return if (pageSrc == src) builderPage(context, src, picks) else emptyList()
        }
        val parts = parent.split('/').map(Uri::decode)
        return when {
            parent == HOME -> home(context, src)
            parent == LIBRARY -> listOfNotNull(firstAlbum(src)?.let { albumTile(context, src, it) })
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
        if (mediaId in setOf(HOME, QUEUE_BUILDER, LIBRARY)) return children(context, ROOT).firstOrNull { it.mediaId == mediaId }
        if (mediaId.startsWith("$HOME/")) return homeNode(context, mediaId)
        if (mediaId.startsWith("$BUILDER_PAGE/")) {
            val (src, picks) = AutoPicks.parse(mediaId.removePrefix("$BUILDER_PAGE/")) ?: return null
            if (src != sources.activeSourceIdOnce()) return null
            val title = picksTitle(context, picks, mixes.index(src, playback.offline), moodsAvailable(src))
            return browseItem(mediaId, title ?: context.getString(R.string.queue_builder_title), extras = categoryGridChildren())
        }
        if (mediaId.startsWith("act/$BUILDER_PAGE/")) {
            return children(context, mediaId.removePrefix("act/")).firstOrNull { it.mediaId == mediaId }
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

                parts.size >= 3 && parts[0] == "act" && parts[1] == "build" -> {
                    QUEUE_BUILDER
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

    // ---- Queue Builder tab ----

    /**
     * One Queue Builder page: Play (or Last build before the first pick), then the widget's chips. A chip opens the same
     * page with that chip toggled, so the picks live in the id, Back undoes the last tap and browsing saves nothing.
     */
    private suspend fun builderPage(
        context: Context,
        src: Long,
        picks: AutoPicks,
    ): List<MediaItem> {
        val index = mixes.index(src, playback.offline)
        val moods = moodsAvailable(src)
        val items = mutableListOf<MediaItem>()
        val title = picksTitle(context, picks, index, moods)
        if (title != null) {
            // The play icon says Play; the car cuts long tile titles, so the title is only the picks.
            items += action("act/$BUILDER_PAGE/${picks.path(src)}", title, context, AutoIcon.BuildPlay)
        } else if (mixes.builtPicks(src).first() != null) {
            items += action("act/build/last/$src", context.getString(R.string.auto_last_build), context, AutoIcon.LastBuild)
        }
        val genres = context.getString(R.string.queue_builder_genres)
        items +=
            index.widgetGenres().map { main ->
                chip(context, src, picks.toggleGenre(main), main, main in picks.genres, AutoIcon.Genres, genres)
            }
        val decades = context.getString(R.string.queue_builder_decades)
        items +=
            decadeGroups(index).map { group ->
                chip(
                    context,
                    src,
                    picks.toggleDecade(group),
                    context.getString(group.label),
                    group in picks.decades,
                    AutoIcon.Decades,
                    decades,
                )
            }
        if (moods) {
            val group = context.getString(R.string.queue_builder_moods)
            items +=
                QueueBuilderMood.entries.map { mood ->
                    chip(
                        context,
                        src,
                        picks.toggleMood(mood),
                        context.getString(mood.title()),
                        mood in picks.moods,
                        AutoIcon.of(mood),
                        group,
                    )
                }
        }
        return items
    }

    private fun chip(
        context: Context,
        src: Long,
        next: AutoPicks,
        title: String,
        picked: Boolean,
        icon: AutoIcon,
        group: String,
    ) = browseItem(
        "$BUILDER_PAGE/${next.path(src)}",
        title,
        artwork = AutoArtUris.icon(context, if (picked) AutoIcon.Picked else icon),
        extras = categoryExtras(group).apply { putAll(categoryGridChildren()) },
    )

    /** The picks this library still offers, as the widget builds them; empty when none is left. */
    private fun AutoPicks.selection(
        index: QueueBuilderIndex,
        moodsAvailable: Boolean,
    ): QueueBuilderSelection =
        index.available(
            QueueBuilderSelection(
                mains = genres,
                decades = index.decades.keys.filterTo(mutableSetOf()) { decade -> decades.any { it.contains(decade) } },
                moods = moods,
            ),
            moodsAvailable,
        )

    /** "Jazz · 90s · Happy" for the picks still on offer, or null when there are none. */
    private fun picksTitle(
        context: Context,
        picks: AutoPicks,
        index: QueueBuilderIndex,
        moodsAvailable: Boolean,
    ): String? {
        val selection = picks.selection(index, moodsAvailable)
        if (selection.isEmpty) return null
        val names =
            index.columns.map { it.main }.filter { it in selection.mains } +
                DecadeGroup.entries.filter { group -> selection.decades.any(group::contains) }.map { context.getString(it.label) } +
                QueueBuilderMood.entries.filter { it in selection.moods }.map { context.getString(it.title()) }
        return names.joinToString(" · ")
    }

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

    private fun decadeGroups(index: QueueBuilderIndex): List<DecadeGroup> =
        DecadeGroup.entries.filter { group -> index.decades.keys.any(group::contains) }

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

    private suspend fun firstAlbum(sourceId: Long): Album? {
        val library = db.libraryDao()
        if (!playback.offline) return library.recentlyAddedAlbums(sourceId, 1).first().firstOrNull()
        return library.downloadedAlbums(sourceId).firstPage(1).firstOrNull()
    }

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
                    check(mixes.instantMix.play(MixSeed.Artist(id), src, sessionMix)) { EMPTY }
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
                check(
                    mixes.smartShuffle.play {
                        sourceId,
                        songIds,
                        ->
                        sessionMix(sourceId, songIds, QueueCollection.SmartShuffle.storedLabel)
                    },
                ) {
                    EMPTY
                }
            }

            "moodradio" -> {
                require(p.size == 4 && p[2] == src.toString() && moodsAvailable(src)) { UNKNOWN }
                val mood = RadioMood.entries.first { it.key == p[3] }
                val result =
                    mixes.moodRadio.play(mood) { sourceId, songIds, picked ->
                        sessionMix(sourceId, songIds, QueueCollection.forMood(picked).storedLabel)
                    }
                check(result is MoodRadioResult.Ready) { EMPTY }
            }

            "build" -> {
                lastBuild(src, p, sessionMix)
            }

            BUILDER_PAGE -> {
                val (pageSrc, picks) = requireNotNull(AutoPicks.parse(mediaId.removePrefix("act/$BUILDER_PAGE/"))) { UNKNOWN }
                require(pageSrc == src) { UNKNOWN }
                val selection = picks.selection(mixes.index(src, playback.offline), moodsAvailable(src))
                require(!selection.isEmpty) { UNKNOWN }
                val outcome =
                    mixes.queueBuilder.play(selection, mixes.picks(src).first().length) { sourceId, songIds ->
                        sessionMix(sourceId, songIds, QueueCollection.QueueBuilder.storedLabel)
                    }
                check(outcome.started) { EMPTY }
            }

            else -> {
                throw IllegalArgumentException(UNKNOWN)
            }
        }
    }

    /** Last build: the picks and length the last Queue Builder queue was built from, as far as the library still has them. */
    private suspend fun lastBuild(
        src: Long,
        p: List<String>,
        sessionMix: suspend (Long, List<String>, String) -> Unit,
    ) {
        require(p.size == 4 && p[2] == "last" && p[3] == src.toString()) { UNKNOWN }
        val built = requireNotNull(mixes.builtPicks(src).first()) { UNKNOWN }
        val selection = mixes.index(src, playback.offline).available(built.selection, moodsAvailable(src))
        val outcome =
            mixes.queueBuilder.play(selection, built.length) { sourceId, songIds ->
                sessionMix(sourceId, songIds, QueueCollection.QueueBuilder.storedLabel)
            }
        check(outcome.started) { EMPTY }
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
     * Fires when what Home shows may have changed: server, offline mode, pins, the recent rows, the last build, AudioMuse
     * or the stations. The caller debounces it, so the grid doesn't reorder under the driver's finger.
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
                        mixes.builtPicks(src).map { it != null },
                        combine(mixes.moodsConfigured(src), db.mixDao().stationArtists(src).map { it.isEmpty() }) { a, b -> a to b },
                    ) { pins, added, played, built, more -> listOf(src, offline, pins, added, played, built, more) }
                }
            }.distinctUntilChanged()

    private suspend fun playableSource(): Long {
        check(playback.target.value == PlaybackTarget.Phone)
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
        const val QUEUE_BUILDER = "queuebuilder"

        /** The prefix of a Queue Builder page with picks; its Play tile is `act/qb/...`. */
        const val BUILDER_PAGE = "qb"
        const val ADDED = "home/added"
        const val PLAYED = "home/played"
        const val STATIONS = "home/stations"
        const val MOOD_RADIO = "home/moodradio"

        /** Tiles per Home shelf before More. */
        const val SHELF_LIMIT = 6
        const val PIN_LIMIT = 12

        /** No car list holds more than this. */
        const val MORE_LIMIT = 100
        private const val TRACK_LIMIT = 99
        private val NODE_KINDS = setOf("album", "playlist", "artist")
        private const val UNKNOWN = "Unknown or stale library item"
        private const val EMPTY = "Nothing to play"

        private fun nodeId(
            kind: String,
            src: String,
            id: String,
        ) = "$kind/$src/${Uri.encode(id)}"

        private fun groupExtras(group: String) = Bundle().apply { putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, group) }

        /** An action tile: the car draws its icon tinted, in the category grid style. */
        private fun categoryExtras(group: String?) =
            (group?.let(::groupExtras) ?: Bundle()).apply {
                putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_SINGLE_ITEM, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_CATEGORY_GRID_ITEM)
            }

        /** A node whose children the car shows as icon tiles (the Queue Builder pages). */
        private fun categoryGridChildren() =
            Bundle().apply {
                putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_CATEGORY_GRID_ITEM)
                putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_CATEGORY_GRID_ITEM)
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

private suspend fun <T : Any> PagingSource<Int, T>.firstPage(size: Int): List<T> =
    (load(PagingSource.LoadParams.Refresh(null, size, false)) as? PagingSource.LoadResult.Page)?.data.orEmpty()

internal fun browseItem(
    id: String,
    title: String,
    playable: Boolean = false,
    browsable: Boolean = !playable,
    artwork: Uri? = null,
    extras: Bundle? = null,
): MediaItem =
    MediaItem
        .Builder()
        .setMediaId(id)
        .setMediaMetadata(
            MediaMetadata
                .Builder()
                .setTitle(title)
                .setIsBrowsable(browsable)
                .setIsPlayable(playable)
                .setArtworkUri(artwork)
                .setExtras(extras)
                .build(),
        ).build()
