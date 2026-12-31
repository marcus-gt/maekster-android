package com.subtracks.playback

import android.os.Bundle
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaItem.ClippingConfiguration
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import com.subtracks.R
import com.subtracks.UiMessage
import com.subtracks.data.model.ArtistRef
import com.subtracks.data.model.ArtistRefsCodec
import com.subtracks.data.model.AudioEncoding
import com.subtracks.data.model.PlayEvent
import com.subtracks.data.repo.DownloadRepository
import com.subtracks.data.repo.SourceRepository
import com.subtracks.log.Log

class Media3PlayerHandle(
    private val controller: Player,
    private val sourceRepository: SourceRepository,
    private val downloads: DownloadRepository,
) : PlayerHandle {
    override val itemCount: Int get() = controller.mediaItemCount

    override val currentIndex: Int get() = controller.currentMediaItemIndex

    override val isIdle: Boolean get() = controller.playbackState == Player.STATE_IDLE

    override val isEnded: Boolean get() = controller.playbackState == Player.STATE_ENDED

    override val isBuffering: Boolean get() = controller.playbackState == Player.STATE_BUFFERING

    override val isPlaying: Boolean get() = controller.isPlaying

    override val playWhenReady: Boolean get() = controller.playWhenReady

    override val durationMs: Long
        get() = controller.duration.takeIf { it != C.TIME_UNSET } ?: 0

    override val currentPositionMs: Long get() = controller.currentPosition.coerceAtLeast(0)

    override val currentItem: QueueItem? get() = controller.currentMediaItem?.let(::toQueueItem)

    override val playbackOrigin: PlaybackOrigin? get() = controller.currentMediaItem.playbackOrigin()

    @get:UnstableApi
    override val audioEncoding: AudioEncoding?
        get() =
            controller.currentTracks.groups
                .firstOrNull { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }
                ?.let { group ->
                    (0 until group.length)
                        .firstOrNull { group.isTrackSelected(it) }
                        ?.let(group::getTrackFormat)
                }?.let { format ->
                    AudioEncoding(
                        mimeType = format.sampleMimeType,
                        bitrate = format.bitrate.takeIf { it != Format.NO_VALUE },
                        sampleRate = format.sampleRate.takeIf { it != Format.NO_VALUE },
                        channels = format.channelCount.takeIf { it != Format.NO_VALUE },
                    )
                }

    override fun setWindow(
        items: List<QueueItem>,
        startIndex: Int,
        startPositionMs: Long,
    ) = controller.setMediaItems(items.map(::toMediaItem), startIndex, startPositionMs)

    override fun addFirst(item: QueueItem) = controller.addMediaItems(0, listOf(toMediaItem(item)))

    override fun addLast(item: QueueItem) = controller.addMediaItems(controller.mediaItemCount, listOf(toMediaItem(item)))

    override fun insertAt(
        index: Int,
        item: QueueItem,
    ) = controller.addMediaItems(index, listOf(toMediaItem(item)))

    override fun removeFirst() = controller.removeMediaItem(0)

    override fun removeLast() = controller.removeMediaItem(controller.mediaItemCount - 1)

    override fun removeAt(index: Int) = controller.removeMediaItem(index)

    override fun move(
        from: Int,
        to: Int,
    ) = controller.moveMediaItem(from, to)

    override fun prepare() = controller.prepare()

    override fun play() = controller.play()

    override fun pause() = controller.pause()

    override fun stop() = controller.stop()

    override fun clear() = controller.clearMediaItems()

    override fun itemUris(): List<String?> =
        (0 until controller.mediaItemCount).map {
            controller
                .getMediaItemAt(it)
                .localConfiguration
                ?.uri
                ?.toString()
        }

    override fun itemIds(): List<String> = (0 until controller.mediaItemCount).map { toQueueItem(controller.getMediaItemAt(it)).id }

    override fun replaceItem(
        index: Int,
        item: QueueItem,
    ) = controller.replaceMediaItem(index, toMediaItem(item))

    override fun seekToIndex(index: Int) {
        Log.d(
            "playback",
            "seekToIndex($index) position=${controller.currentPosition} duration=${duration(
                controller.duration,
            )} state=${controller.playbackState}",
        )
        controller.seekTo(index, 0)
    }

    override fun seekTo(positionMs: Long) {
        Log.d(
            "playback",
            "seekTo(${positionMs}ms) from=${controller.currentPosition} duration=${duration(controller.duration)} " +
                "itemDuration=${currentItem?.durationMs} state=${controller.playbackState}",
        )
        controller.seekTo(positionMs)
    }

    override fun setRepeatOne(enabled: Boolean) {
        controller.repeatMode = if (enabled) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
    }

    override fun addListener(listener: PlayerHandle.Listener) {
        controller.addListener(
            object : Player.Listener {
                override fun onMediaItemTransition(
                    mediaItem: MediaItem?,
                    reason: Int,
                ) {
                    Log.i("playback", "${describe(mediaItem)} transition=${transitionReason(reason)}")
                    listener.onTransition()
                }

                override fun onEvents(
                    player: Player,
                    events: Player.Events,
                ) = listener.onEvents()

                override fun onPlayerError(error: PlaybackException) {
                    Log.w(
                        "playback",
                        "error ${error.errorCodeName} ${describe(controller.currentMediaItem)} " +
                            "position=${controller.currentPosition} duration=${duration(controller.duration)}",
                        error,
                    )
                    listener.onError(playbackErrorMessage(error), playbackFailure(error))
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    Log.d(
                        "playback",
                        "state=$playbackState position=${controller.currentPosition} " +
                            "duration=${duration(controller.duration)} itemDuration=${currentItem?.durationMs}",
                    )
                    if (playbackState == Player.STATE_ENDED) {
                        Log.i("playback", "ended ${describe(controller.currentMediaItem)}")
                    }
                }
            },
        )
    }

    private fun describe(mediaItem: MediaItem?): String {
        if (mediaItem == null) return "item=none"
        val metadata = mediaItem.mediaMetadata
        val artist =
            metadata.artist
                ?.toString()
                ?.takeIf { it.isNotBlank() }
                ?.let { " artist=\"$it\"" }
                .orEmpty()
        val album =
            metadata.albumTitle
                ?.toString()
                ?.takeIf { it.isNotBlank() }
                ?.let { " album=\"$it\"" }
                .orEmpty()
        val source =
            when (mediaItem.localConfiguration?.uri?.scheme) {
                "file", "content" -> "file"
                "http", "https" -> "http"
                null -> "none"
                else -> "other"
            }
        return "item id=${mediaItem.mediaId} title=\"${metadata.title?.toString().orEmpty()}\"$artist$album source=$source"
    }

    private fun duration(value: Long): String = if (value == C.TIME_UNSET) "unset" else "${value}ms"

    private fun transitionReason(reason: Int): String =
        when (reason) {
            Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT -> "repeat"
            Player.MEDIA_ITEM_TRANSITION_REASON_AUTO -> "auto"
            Player.MEDIA_ITEM_TRANSITION_REASON_SEEK -> "seek"
            Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED -> "playlist"
            else -> reason.toString()
        }

    private fun toMediaItem(item: QueueItem): MediaItem = item.toMediaItem(sourceRepository, downloads)

    private fun toQueueItem(mediaItem: MediaItem): QueueItem =
        QueueItem(
            id = mediaItem.mediaId,
            title =
                mediaItem.mediaMetadata.title
                    ?.toString()
                    .orEmpty(),
            artist = mediaItem.mediaMetadata.artist?.toString(),
            album = mediaItem.mediaMetadata.albumTitle?.toString(),
            albumId = mediaItem.mediaMetadata.extras?.getString(EXTRA_ALBUM_ID),
            sourceId = mediaItem.historySourceId(),
            libraryId = mediaItem.mediaMetadata.extras?.getString(EXTRA_LIBRARY_ID),
            artistId = mediaItem.mediaMetadata.extras?.getString(EXTRA_ARTIST_ID),
            artists = mediaItem.artistRefs(),
            coverArtId = mediaItem.mediaMetadata.extras?.getString(EXTRA_COVER_ART_ID),
            durationMs =
                mediaItem.mediaMetadata.extras
                    ?.takeIf { it.containsKey(EXTRA_DURATION_MS) }
                    ?.getLong(EXTRA_DURATION_MS),
            replayGain = mediaItem.replayGain(),
        )
}

internal fun MediaItem.artistRefs(): List<ArtistRef> =
    mediaMetadata.extras
        ?.getString(EXTRA_ARTISTS)
        ?.let(ArtistRefsCodec::decode)
        .orEmpty()

private const val EXTRA_PLAYBACK_ORIGIN = "playbackOrigin"

internal fun MediaItem?.playbackOrigin(): PlaybackOrigin? =
    this
        ?.mediaMetadata
        ?.extras
        ?.getString(EXTRA_PLAYBACK_ORIGIN)
        ?.let { name -> PlaybackOrigin.entries.firstOrNull { it.name == name } }

private const val EXTRA_COVER_ART_ID = "coverArtId"
private const val EXTRA_ARTISTS = "artists"
private const val EXTRA_ALBUM_ID = "albumId"
private const val EXTRA_DURATION_MS = "durationMs"
private const val EXTRA_SOURCE_ID = "sourceId"
private const val EXTRA_LIBRARY_ID = "libraryId"
private const val EXTRA_ARTIST_ID = "artistId"

private fun MediaItem.historySourceId(): Long? =
    mediaMetadata.extras
        ?.takeIf { it.containsKey(EXTRA_SOURCE_ID) }
        ?.getLong(EXTRA_SOURCE_ID)

@androidx.annotation.OptIn(UnstableApi::class)
internal fun MediaItem.playHistorySnapshot(startedAtMs: Long): PlayEvent? {
    val sourceId = historySourceId() ?: return null
    val metadata = mediaMetadata
    return PlayEvent(
        sourceId = sourceId,
        songId = mediaId,
        playedAt = startedAtMs / 1000,
        title = metadata.title?.toString().orEmpty(),
        artist = metadata.artist?.toString(),
        album = metadata.albumTitle?.toString(),
        durationMs = metadata.durationMs?.takeIf { it > 0 },
        libraryId = metadata.extras?.getString(EXTRA_LIBRARY_ID),
        artistId = metadata.extras?.getString(EXTRA_ARTIST_ID),
        albumId = metadata.extras?.getString(EXTRA_ALBUM_ID),
    )
}

private const val EXTRA_REPLAY_GAIN_TRACK_GAIN = "replayGainTrackGain"
private const val EXTRA_REPLAY_GAIN_ALBUM_GAIN = "replayGainAlbumGain"
private const val EXTRA_REPLAY_GAIN_TRACK_PEAK = "replayGainTrackPeak"
private const val EXTRA_REPLAY_GAIN_ALBUM_PEAK = "replayGainAlbumPeak"
private const val EXTRA_ALBUM_CONTEXT = "albumContext"

internal fun MediaItem?.replayGain(): ReplayGain {
    val extras = this?.mediaMetadata?.extras ?: return ReplayGain()
    return ReplayGain(
        trackGain = extras.gain(EXTRA_REPLAY_GAIN_TRACK_GAIN),
        albumGain = extras.gain(EXTRA_REPLAY_GAIN_ALBUM_GAIN),
        trackPeak = extras.gain(EXTRA_REPLAY_GAIN_TRACK_PEAK),
        albumPeak = extras.gain(EXTRA_REPLAY_GAIN_ALBUM_PEAK),
    )
}

internal fun MediaItem?.albumContext(): Boolean = this?.mediaMetadata?.extras?.getBoolean(EXTRA_ALBUM_CONTEXT) ?: false

private fun Bundle.putGain(
    key: String,
    value: Float?,
) {
    if (value != null) putFloat(key, value)
}

private fun Bundle.gain(key: String): Float? = if (containsKey(key)) getFloat(key) else null

internal fun QueueItem.toMediaItem(
    sources: SourceRepository,
    downloads: DownloadRepository,
): MediaItem {
    val quality = sources.quality.value
    return queueMediaItem(
        item = this,
        local = downloads.localUri(id),
        stream = sources.streamUri(id, durationMs, quality),
        transcode = quality.transcodes,
    )
}

internal fun queueMediaItem(
    item: QueueItem,
    local: String?,
    stream: String?,
    transcode: Boolean,
): MediaItem {
    val metadata =
        MediaMetadata
            .Builder()
            .setTitle(item.title)
            .setArtist(item.artist)
            .setAlbumTitle(item.album)
            .setArtworkUri(item.coverArtId?.takeIf { it.isNotEmpty() }?.let { CoverArtArtwork.uri(it, item.sourceId) })
            .setDurationMs(item.durationMs)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setExtras(
                Bundle().apply {
                    putString(EXTRA_COVER_ART_ID, item.coverArtId)
                    putString(EXTRA_ALBUM_ID, item.albumId)
                    item.sourceId?.let { putLong(EXTRA_SOURCE_ID, it) }
                    putString(EXTRA_LIBRARY_ID, item.libraryId)
                    putString(EXTRA_ARTIST_ID, item.artistId)
                    putString(EXTRA_ARTISTS, ArtistRefsCodec.encode(item.artists))
                    item.durationMs?.let { putLong(EXTRA_DURATION_MS, it) }
                    putGain(EXTRA_REPLAY_GAIN_TRACK_GAIN, item.replayGain.trackGain)
                    putGain(EXTRA_REPLAY_GAIN_ALBUM_GAIN, item.replayGain.albumGain)
                    putGain(EXTRA_REPLAY_GAIN_TRACK_PEAK, item.replayGain.trackPeak)
                    putGain(EXTRA_REPLAY_GAIN_ALBUM_PEAK, item.replayGain.albumPeak)
                    putBoolean(EXTRA_ALBUM_CONTEXT, item.albumContext)
                    val origin =
                        when {
                            local != null -> PlaybackOrigin.Downloaded
                            stream == null -> null
                            transcode -> PlaybackOrigin.Transcoding
                            else -> PlaybackOrigin.Streaming
                        }
                    putString(EXTRA_PLAYBACK_ORIGIN, origin?.name)
                },
            ).build()
    val builder =
        MediaItem
            .Builder()
            .setMediaId(item.id)
            .setUri(local ?: stream)
            .setMediaMetadata(metadata)
    if (local == null && transcode) {
        item.durationMs?.takeIf { it > 0 }?.let { duration ->
            builder.setClippingConfiguration(
                ClippingConfiguration.Builder().setEndPositionMs(duration).build(),
            )
        }
    }
    return builder.build()
}

/**
 * Item-specific failures: the stream or file is gone (HTTP 404/410, a missing local file) or the audio cannot be
 * read. Auth and server errors (401, 403, 5xx) would fail every item alike, so they are not item-specific.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun playbackFailure(error: PlaybackException): PlaybackFailure =
    when (error.errorCode) {
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        -> {
            PlaybackFailure.Network
        }

        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> {
            val status = (error.cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode
            if (status == 404 || status == 410) PlaybackFailure.Unplayable else PlaybackFailure.Other
        }

        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        -> {
            PlaybackFailure.Unplayable
        }

        else -> {
            PlaybackFailure.Other
        }
    }

internal fun playbackErrorMessage(error: PlaybackException): UiMessage =
    when (error.errorCode) {
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        -> UiMessage(R.string.playback_error_network)

        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> UiMessage(R.string.playback_error_refused)

        else -> UiMessage(R.string.playback_error, listOf(error.errorCodeName))
    }
