package com.subtracks.playback

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import androidx.paging.PagingSource
import com.subtracks.R
import com.subtracks.data.db.SubtracksDatabase
import com.subtracks.data.model.Album
import com.subtracks.data.repo.DownloadRepository
import com.subtracks.data.repo.QueueRepository
import com.subtracks.data.repo.SourceRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

@OptIn(UnstableApi::class)
internal class AutoPlayRouter(
    private val db: SubtracksDatabase,
    private val sources: SourceRepository,
    private val playback: PlaybackController,
    private val downloads: DownloadRepository,
    private val queues: QueueRepository,
) {
    suspend fun children(
        context: Context,
        parent: String,
    ): List<MediaItem> {
        if (parent == "root") {
            return listOf(
                browseItem("home", context.getString(R.string.navigation_tabs_home)),
                browseItem("library", context.getString(R.string.navigation_tabs_library)),
            )
        }
        val source =
            sources.activeConfig().first()?.takeUnless { it.needsSignIn }
                ?: return listOf(browseItem("setup", context.getString(R.string.auto_open_phone), browsable = false))
        if (parent == "home" || parent == "library") {
            val album = firstAlbum(source.id) ?: return emptyList()
            val art = album.coverArt?.let { AutoArtUris.cover(context, source.id, it) }
            return listOf(browseItem("album/${source.id}/${Uri.encode(album.id)}", album.name, artwork = art))
        }
        val prefix = "album/${source.id}/"
        if (!parent.startsWith(prefix)) return emptyList()
        val albumId = Uri.decode(parent.removePrefix(prefix))
        val tracks = tracks(source.id, albumId, context)
        if (tracks.isEmpty()) return emptyList()
        return listOf(browseItem("act/play/$parent", context.getString(R.string.controls_play), playable = true)) +
            tracks.map { it.item }
    }

    private suspend fun firstAlbum(sourceId: Long): Album? {
        val library = db.libraryDao()
        if (!playback.offline) return library.recentlyAddedAlbums(sourceId, 1).first().firstOrNull()
        val page = library.downloadedAlbums(sourceId).load(PagingSource.LoadParams.Refresh(null, 1, false))
        return (page as? PagingSource.LoadResult.Page)?.data?.firstOrNull()
    }

    private data class Track(
        val item: MediaItem,
        val ordinal: Long,
    )

    /** The album's rows; with a [context] they carry artwork for the car. */
    private suspend fun tracks(
        sourceId: Long,
        albumId: String,
        context: Context? = null,
    ): List<Track> {
        val dao = db.queueDao()
        val rows = dao.albumSongs(sourceId, albumId, offset = 0, limit = 99)
        val downloaded = if (playback.offline) dao.completedSongIds(sourceId, rows.map { it.song.id }).toSet() else null
        return rows.mapIndexedNotNull { index, row ->
            val song = row.song
            if (downloaded != null && song.id !in downloaded) return@mapIndexedNotNull null
            val id = "song/$sourceId/${Uri.encode(song.id)}/album/${Uri.encode(albumId)}/$index"
            val art = context?.let { row.coverArt?.let { AutoArtUris.cover(context, sourceId, it) } }
            Track(browseItem(id, song.title, playable = true, artwork = art), index.toLong())
        }
    }

    suspend fun play(
        mediaId: String,
        publish: (MediaItemsWithStartPosition) -> Unit,
    ) {
        val sourceId = playableSource()
        val parts = mediaId.split('/')
        val albumId =
            when {
                parts.size == 5 && mediaId.startsWith("act/play/album/$sourceId/") -> Uri.decode(parts[4])
                parts.size == 6 && parts[0] == "song" && parts[1] == sourceId.toString() && parts[3] == "album" -> Uri.decode(parts[4])
                else -> throw IllegalArgumentException("Unknown or stale library item")
            }
        require(db.libraryDao().albumOnce(sourceId, albumId) != null)
        val tracks = tracks(sourceId, albumId)
        require(tracks.isNotEmpty())
        val ordinal = if (parts[0] == "act") 0L else tracks.first { it.item.mediaId == mediaId }.ordinal
        playback.sessionAlbum(sourceId, albumId, ordinal) { publish(it.mediaItems(sourceId)) }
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
}

internal fun browseItem(
    id: String,
    title: String,
    playable: Boolean = false,
    browsable: Boolean = !playable,
    artwork: Uri? = null,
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
                .build(),
        ).build()
