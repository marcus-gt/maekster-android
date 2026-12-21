package com.subtracks.data.musicassistant

import com.subtracks.data.model.AlbumSongItem
import com.subtracks.data.model.CoverArtRef
import com.subtracks.data.model.PlayEvent

data class CastQueueItem(
    val queueItemId: String,
    val sourceId: Long,
    val songId: String?,
    val title: String,
    val artists: List<String>,
    val album: String?,
    val durationMs: Long?,
    val coverArtId: String?,
)

class CastQueueMapper(
    private val visibleSongs: suspend (Long, List<String>) -> List<AlbumSongItem>,
    private val coverArt: (Long, String) -> CoverArtRef?,
) {
    suspend fun map(
        sourceId: Long,
        items: List<MaQueueItem>,
    ): List<CastQueueItem> {
        val ids = items.map { it.songId() }
        val songs = visibleSongs(sourceId, ids.filterNotNull().distinct()).associateBy { it.song.id }
        return items.zip(ids) { item, id ->
            val mirror = songs[id]
            val song = mirror?.song
            val media = item.mediaItem
            CastQueueItem(
                queueItemId = item.queueItemId,
                sourceId = sourceId,
                songId = id,
                title = song?.title ?: media?.name ?: item.name.orEmpty(),
                artists =
                    song?.artists?.map { it.name }?.takeIf { it.isNotEmpty() }
                        ?: song?.artist?.let(::listOf) ?: media?.artistNames.orEmpty(),
                album = song?.album ?: media?.album?.name,
                durationMs =
                    song?.duration?.times(1000)
                        ?: (item.durationSeconds ?: media?.durationSeconds)?.toPositionMs(),
                coverArtId =
                    mirror?.coverArt ?: item.image.coverArtId() ?: media?.images.orEmpty().firstNotNullOfOrNull {
                        it
                            .coverArtId()
                    },
            )
        }
    }

    internal suspend fun playHistorySnapshot(
        sourceId: Long,
        item: MaQueueItem,
        startedAtMs: Long,
        listenedMs: Long,
    ): PlayEvent? {
        val id = item.songId() ?: return null
        val song = visibleSongs(sourceId, listOf(id)).singleOrNull()?.song
        val media = item.mediaItem
        return PlayEvent(
            sourceId = sourceId,
            songId = id,
            playedAt = startedAtMs / 1_000,
            title = song?.title ?: media?.name ?: item.name.orEmpty(),
            artist = song?.artist ?: media?.artistNames?.takeIf { it.isNotEmpty() }?.joinToString(", "),
            album = song?.album ?: media?.album?.name,
            durationMs = song?.duration?.times(1_000) ?: (item.durationSeconds ?: media?.durationSeconds)?.toPositionMs(),
            listenedMs = listenedMs,
            libraryId = song?.libraryId,
            artistId = song?.artistId,
            albumId = song?.albumId,
        )
    }

    internal suspend fun mirroredSongIds(
        sourceId: Long,
        items: List<MaQueueItem>,
    ): List<String?> {
        val ids = items.map { it.songId() }
        val visible = visibleSongs(sourceId, ids.filterNotNull().distinct()).mapTo(mutableSetOf()) { it.song.id }
        return ids.map { it?.takeIf(visible::contains) }
    }

    fun artwork(item: CastQueueItem): CoverArtRef? = item.coverArtId?.let { coverArt(item.sourceId, it) }

    private fun MaQueueItem.songId(): String? =
        streamDetails?.itemId?.takeIf { it.isNotBlank() }
            ?: mediaItem?.providerMappings?.firstNotNullOfOrNull {
                it.itemId?.takeIf { id -> it.providerDomain == "opensubsonic" && id.isNotBlank() }
            }

    private fun MaImage?.coverArtId(): String? = this?.path?.takeIf { it.isNotBlank() && !it.contains("://") && !it.startsWith("/") }
}
