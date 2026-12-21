package com.subtracks.data.repo

import androidx.room3.deferredTransaction
import androidx.room3.immediateTransaction
import androidx.room3.useReaderConnection
import androidx.room3.useWriterConnection
import com.subtracks.data.db.SongListSpec
import com.subtracks.data.db.SubtracksDatabase
import com.subtracks.data.db.songsExistQuery
import com.subtracks.data.model.PlaybackCursor
import com.subtracks.data.model.QueueEntry
import com.subtracks.data.model.QueueKind
import com.subtracks.data.model.SongItem
import com.subtracks.data.model.StoredQueueOrder
import com.subtracks.data.model.StoredQueueOrderEntry
import com.subtracks.data.model.UpNextEntry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

const val QUEUE_CHUNK = 60

private const val LENGTH_CACHE_LIMIT = 512

private data class EntryLengthKey(
    val version: Long,
    val sourceId: Long,
    val kind: QueueKind,
    val refId: String,
    val offset: Long,
    val count: Long?,
)

private data class LoadedSnapshot(
    val entries: List<ResolvedQueueEntry>,
    val upNext: List<ResolvedQueueEntry>,
    val shuffle: ShuffleState?,
    val anchor: Long,
    val orders: Map<Long, RetainedQueueOrder>,
    val extensionStart: Long?,
)

private data class QueueRef(
    val kind: QueueKind,
    val sourceId: Long,
    val refId: String,
)

private data class OrderKey(
    val id: String,
    val disc: Long? = null,
    val track: Long? = null,
    val position: Long? = null,
)

private data class KeyCursor(
    val ordinal: Long,
    val key: OrderKey,
)

data class ResolvedQueueEntry(
    val entry: QueueEntry,
    val length: Long,
)

/**
 * A shuffled order over a fixed domain of [domain] tracks, plus the domain positions removed since
 * the order was created. The permutation stays fixed and removals are subtracted (sparsely, in
 * memory) rather than re-derived, so editing a shuffled queue keeps the remaining tracks in place.
 * Seed, domain and sparse removals are persisted with the queue so edits retain this order on restart.
 */
class ShuffleState(
    val seed: Long,
    val domain: Long,
    private val removedFlats: LongArray = LongArray(0),
    private val removedSlots: LongArray = LongArray(0),
    val linear: Boolean = false,
) {
    fun flatFor(play: Long): Long {
        val domainFlat = if (linear) liveSlot(play) else Shuffle.toFlat(seed, domain, liveSlot(play))
        return domainFlat - removedFlats.count { it < domainFlat }
    }

    fun playFor(canonical: Long): Long {
        val slot = if (linear) liveFlat(canonical) else Shuffle.toSequence(seed, domain, liveFlat(canonical))
        return slot - removedSlots.count { it < slot }
    }

    fun domainFor(canonical: Long): Long = liveFlat(canonical)

    val liveSize: Long get() = domain - removedFlats.size.toLong()

    fun withRemoved(domainFlat: Long): ShuffleState =
        ShuffleState(
            seed,
            domain,
            (removedFlats + domainFlat).sortedArray(),
            (removedSlots + if (linear) domainFlat else Shuffle.toSequence(seed, domain, domainFlat)).sortedArray(),
            linear,
        )

    fun encodeRemoved(): String = removedFlats.joinToString(",")

    companion object {
        fun restore(
            seed: Long,
            domain: Long,
            encoded: String?,
            linear: Boolean = false,
        ): ShuffleState? {
            if (domain !in 0..(1L shl 40)) return null
            if (encoded.isNullOrEmpty()) return ShuffleState(seed, domain, linear = linear)
            val flats = encoded.split(',').map { it.toLongOrNull() ?: return null }
            if (flats.any { it !in 0 until domain } || flats.zipWithNext().any { (a, b) -> a >= b }) return null
            val slots = flats.map { if (linear) it else Shuffle.toSequence(seed, domain, it) }.sorted().toLongArray()
            return ShuffleState(seed, domain, flats.toLongArray(), slots, linear)
        }
    }

    private fun liveSlot(play: Long): Long {
        var slot = play
        while (true) {
            val next = play + removedSlots.count { it <= slot }
            if (next <= slot) return slot
            slot = next
        }
    }

    private fun liveFlat(canonical: Long): Long {
        var flat = canonical
        while (true) {
            val next = canonical + removedFlats.count { it <= flat }
            if (next <= flat) return flat
            flat = next
        }
    }
}

data class QueueSnapshot(
    val entries: List<ResolvedQueueEntry>,
    val upNext: List<ResolvedQueueEntry> = emptyList(),
    val shuffle: ShuffleState? = null,
    val upNextAnchor: Long = 0,
    val version: Long = 0,
    val orders: Map<Long, RetainedQueueOrder> = emptyMap(),
    val extensionStart: Long? = null,
) {
    val contextSize: Long = entries.sumOf { it.length }

    val upNextSize: Long = upNext.sumOf { it.length }

    val size: Long = contextSize + upNextSize

    val shuffled: Boolean get() = shuffle != null

    val shuffleSeed: Long? get() = shuffle?.seed

    val anchorPlay: Long =
        (
            when {
                shuffle == null -> upNextAnchor
                else -> playContext(upNextAnchor) ?: -1L
            }
        ).coerceAtMost(contextSize - 1L)

    fun isUpNext(position: Long): Boolean = upNextSize > 0L && position > anchorPlay && position <= anchorPlay + upNextSize

    fun upNextIndex(position: Long): Long = position - anchorPlay - 1L

    fun contextPlay(position: Long): Long = if (position <= anchorPlay) position else position - upNextSize

    fun anchorContextPlay(position: Long): Long = if (isUpNext(position)) anchorPlay else contextPlay(position)

    fun combined(contextPlay: Long): Long = if (contextPlay <= anchorPlay) contextPlay else contextPlay + upNextSize

    fun flatContext(contextPlay: Long): Long? {
        if (contextPlay !in 0 until contextSize) return null
        return shuffle?.flatFor(contextPlay) ?: contextPlay
    }

    fun playContext(flat: Long): Long? {
        if (flat !in 0 until contextSize) return null
        return shuffle?.playFor(flat) ?: flat
    }

    fun locate(position: Long): Pair<QueueEntry, Long>? {
        if (isUpNext(position)) return resolveOrder(locateIn(upNext, upNextIndex(position)))
        return locateContext(contextPlay(position))
    }

    fun locateContext(contextPlay: Long): Pair<QueueEntry, Long>? = resolveOrder(locateIn(entries, flatContext(contextPlay) ?: return null))

    private fun resolveOrder(located: Pair<QueueEntry, Long>?): Pair<QueueEntry, Long>? {
        var current = located ?: return null
        val visited = mutableSetOf<Long>()
        while (current.first.kind == QueueKind.Order) {
            val entry = current.first
            val id = entry.refId.toLongOrNull() ?: return null
            if (!visited.add(id)) return null
            val order = orders[id]?.takeIf { it.sourceId == entry.sourceId } ?: return null
            val flat = order.prefix.flatFor(entry.offset + current.second) ?: return null
            current = locateIn(order.entries, flat) ?: return null
        }
        return current
    }

    fun isAlbumContext(position: Long): Boolean = locate(position)?.first?.kind == QueueKind.Album

    /** The combined position of the hidden song left to finish playing, or null when there is none. */
    fun finishingPosition(): Long? {
        var start = 0L
        for (resolved in upNext) {
            if (resolved.entry.kind == QueueKind.Finishing && resolved.length > 0L) return anchorPlay + 1 + start
            start += resolved.length
        }
        start = 0L
        for (resolved in entries) {
            if (resolved.entry.kind == QueueKind.Finishing && resolved.length > 0L) {
                return playContext(start)?.let(::combined)
            }
            start += resolved.length
        }
        return null
    }

    /** Whether [position] plays a song autoplay appended after the original queue ran out. */
    fun isGenerated(position: Long): Boolean {
        val start = extensionStart ?: return false
        if (shuffled || isUpNext(position)) return false
        val flat = flatContext(contextPlay(position)) ?: return false
        val entry = locateIn(entries, flat)?.first ?: return false
        return entry.position >= start
    }
}

private fun entryIndexAfter(
    entries: List<ResolvedQueueEntry>,
    index: Long,
): Int {
    var start = 0L
    entries.forEachIndexed { position, resolved ->
        if (index < start + resolved.length) return position + 1
        start += resolved.length
    }
    return entries.size
}

private fun locateIn(
    entries: List<ResolvedQueueEntry>,
    index: Long,
): Pair<QueueEntry, Long>? {
    var remaining = index
    for (resolved in entries) {
        if (remaining < resolved.length) return resolved.entry to remaining
        remaining -= resolved.length
    }
    return null
}

data class QueueModes(
    val shuffle: Boolean,
    val repeat: Int,
)

data class QueueWindowItem(
    val position: Long,
    val item: SongItem,
    val playlistPosition: Long? = null,
    val upNext: Boolean = false,
)

data class Reanchored(
    val position: Long,
    val changed: Boolean,
)

private interface QueueKindResolver {
    fun supportsKeyset(key: OrderKey): Boolean = false

    suspend fun length(
        dao: com.subtracks.data.db.QueueDao,
        entry: QueueEntry,
    ): Long

    suspend fun rows(
        dao: com.subtracks.data.db.QueueDao,
        entry: QueueEntry,
        offset: Long,
        limit: Int,
    ): List<SongItem>

    suspend fun rowsFrom(
        dao: com.subtracks.data.db.QueueDao,
        entry: QueueEntry,
        key: OrderKey,
        skip: Long,
        limit: Int,
    ): List<SongItem>? = null

    suspend fun rowsBefore(
        dao: com.subtracks.data.db.QueueDao,
        entry: QueueEntry,
        key: OrderKey,
        skip: Long,
        limit: Int,
    ): List<SongItem>? = null

    suspend fun rank(
        dao: com.subtracks.data.db.QueueDao,
        entry: QueueEntry,
        songId: String,
    ): Long? = null
}

private val queueKindResolvers =
    mapOf<QueueKind, QueueKindResolver>(
        QueueKind.Song to
            object : QueueKindResolver {
                override suspend fun length(
                    dao: com.subtracks.data.db.QueueDao,
                    entry: QueueEntry,
                ) = dao.songLength(entry.sourceId, entry.refId)

                override suspend fun rows(
                    dao: com.subtracks.data.db.QueueDao,
                    entry: QueueEntry,
                    offset: Long,
                    limit: Int,
                ) = dao.song(entry.sourceId, entry.refId, offset, limit)

                override suspend fun rank(
                    dao: com.subtracks.data.db.QueueDao,
                    entry: QueueEntry,
                    songId: String,
                ) = if (entry.refId == songId && length(dao, entry) > 0) 0L else null
            },
        QueueKind.Playlist to
            object : QueueKindResolver {
                override fun supportsKeyset(key: OrderKey) = key.position != null

                override suspend fun length(
                    dao: com.subtracks.data.db.QueueDao,
                    entry: QueueEntry,
                ) = dao.playlistLength(entry.sourceId, entry.refId)

                override suspend fun rows(
                    dao: com.subtracks.data.db.QueueDao,
                    entry: QueueEntry,
                    offset: Long,
                    limit: Int,
                ) = dao.playlistSongs(entry.sourceId, entry.refId, offset, limit)

                override suspend fun rowsFrom(
                    dao: com.subtracks.data.db.QueueDao,
                    entry: QueueEntry,
                    key: OrderKey,
                    skip: Long,
                    limit: Int,
                ) = dao.playlistSongsFrom(entry.sourceId, entry.refId, key.position!!, skip, limit)

                override suspend fun rowsBefore(
                    dao: com.subtracks.data.db.QueueDao,
                    entry: QueueEntry,
                    key: OrderKey,
                    skip: Long,
                    limit: Int,
                ) = dao.playlistSongsBefore(entry.sourceId, entry.refId, key.position!!, skip, limit)

                override suspend fun rank(
                    dao: com.subtracks.data.db.QueueDao,
                    entry: QueueEntry,
                    songId: String,
                ) = dao.playlistRank(entry.sourceId, entry.refId, songId)
            },
        QueueKind.Album to
            object : QueueKindResolver {
                override fun supportsKeyset(key: OrderKey) = key.disc != null && key.track != null

                override suspend fun length(
                    dao: com.subtracks.data.db.QueueDao,
                    entry: QueueEntry,
                ) = dao.albumLength(entry.sourceId, entry.refId)

                override suspend fun rows(
                    dao: com.subtracks.data.db.QueueDao,
                    entry: QueueEntry,
                    offset: Long,
                    limit: Int,
                ) = dao.albumSongs(entry.sourceId, entry.refId, offset, limit)

                override suspend fun rowsFrom(
                    dao: com.subtracks.data.db.QueueDao,
                    entry: QueueEntry,
                    key: OrderKey,
                    skip: Long,
                    limit: Int,
                ) = dao.albumSongsFrom(entry.sourceId, entry.refId, key.disc!!, key.track!!, key.id, skip, limit)

                override suspend fun rowsBefore(
                    dao: com.subtracks.data.db.QueueDao,
                    entry: QueueEntry,
                    key: OrderKey,
                    skip: Long,
                    limit: Int,
                ) = dao.albumSongsBefore(entry.sourceId, entry.refId, key.disc!!, key.track!!, key.id, skip, limit)

                override suspend fun rank(
                    dao: com.subtracks.data.db.QueueDao,
                    entry: QueueEntry,
                    songId: String,
                ) = dao.albumRank(entry.sourceId, entry.refId, songId)
            },
        QueueKind.Artist to
            object : QueueKindResolver {
                override suspend fun length(
                    dao: com.subtracks.data.db.QueueDao,
                    entry: QueueEntry,
                ) = dao.artistLength(entry.sourceId, entry.refId)

                override suspend fun rows(
                    dao: com.subtracks.data.db.QueueDao,
                    entry: QueueEntry,
                    offset: Long,
                    limit: Int,
                ) = dao.artistSongs(entry.sourceId, entry.refId, offset, limit)
            },
        QueueKind.ArtistAppearances to
            object : QueueKindResolver {
                override suspend fun length(
                    dao: com.subtracks.data.db.QueueDao,
                    entry: QueueEntry,
                ) = dao.artistAppearancesLength(entry.sourceId, entry.refId)

                override suspend fun rows(
                    dao: com.subtracks.data.db.QueueDao,
                    entry: QueueEntry,
                    offset: Long,
                    limit: Int,
                ) = dao.artistAppearanceSongs(entry.sourceId, entry.refId, offset, limit)
            },
        QueueKind.Genre to
            object : QueueKindResolver {
                override suspend fun length(
                    dao: com.subtracks.data.db.QueueDao,
                    entry: QueueEntry,
                ) = dao.genreLength(entry.sourceId, entry.refId)

                override suspend fun rows(
                    dao: com.subtracks.data.db.QueueDao,
                    entry: QueueEntry,
                    offset: Long,
                    limit: Int,
                ) = dao.genreSongs(entry.sourceId, entry.refId, offset, limit)
            },
        QueueKind.Downloaded to
            object : QueueKindResolver {
                override suspend fun length(
                    dao: com.subtracks.data.db.QueueDao,
                    entry: QueueEntry,
                ) = dao.downloadedLength(entry.sourceId)

                override suspend fun rows(
                    dao: com.subtracks.data.db.QueueDao,
                    entry: QueueEntry,
                    offset: Long,
                    limit: Int,
                ) = dao.downloadedSongs(entry.sourceId, offset, limit)
            },
        QueueKind.Starred to
            object : QueueKindResolver {
                override suspend fun length(
                    dao: com.subtracks.data.db.QueueDao,
                    entry: QueueEntry,
                ) = dao.starredLength(entry.sourceId)

                override suspend fun rows(
                    dao: com.subtracks.data.db.QueueDao,
                    entry: QueueEntry,
                    offset: Long,
                    limit: Int,
                ) = dao.starredSongs(entry.sourceId, offset, limit)
            },
        QueueKind.Library to
            object : QueueKindResolver {
                override suspend fun length(
                    dao: com.subtracks.data.db.QueueDao,
                    entry: QueueEntry,
                ) = dao.libraryLength(entry.sourceId, entry.refId)

                override suspend fun rows(
                    dao: com.subtracks.data.db.QueueDao,
                    entry: QueueEntry,
                    offset: Long,
                    limit: Int,
                ) = dao.librarySongs(entry.sourceId, entry.refId, offset, limit)
            },
        QueueKind.Finishing to
            object : QueueKindResolver {
                override suspend fun length(
                    dao: com.subtracks.data.db.QueueDao,
                    entry: QueueEntry,
                ) = dao.finishingLength(entry.sourceId, entry.refId)

                override suspend fun rows(
                    dao: com.subtracks.data.db.QueueDao,
                    entry: QueueEntry,
                    offset: Long,
                    limit: Int,
                ) = dao.finishingSong(entry.sourceId, entry.refId, offset, limit)

                override suspend fun rank(
                    dao: com.subtracks.data.db.QueueDao,
                    entry: QueueEntry,
                    songId: String,
                ) = if (entry.refId == songId && length(dao, entry) > 0) 0L else null
            },
    )

private fun resolverFor(kind: QueueKind): QueueKindResolver = queueKindResolvers.getValue(kind)

class QueueRepository(
    private val db: SubtracksDatabase,
) {
    private val dao get() = db.queueDao()

    private val queueVersion = AtomicLong()

    @Volatile
    private var shuffleRemoved: ShuffleState? = null

    private val lengthCache = ConcurrentHashMap<EntryLengthKey, Long>()

    private val keyCache = ConcurrentHashMap<QueueRef, KeyCursor>()

    internal var keysetSeeks = 0L
        private set

    internal var offsetSeeks = 0L
        private set

    internal var resolvedRowCount = 0L
        private set

    private val cursorMutex = Mutex()
    private val orderCache = ConcurrentHashMap<Long, RetainedQueueOrder>()

    internal suspend fun recordPlaylistStart(entry: QueueEntry) {
        if (entry.kind == QueueKind.Playlist) {
            db.libraryDao().recordPlaylistUse(entry.sourceId, entry.refId, System.currentTimeMillis())
        }
    }

    fun playlistEntry(
        sourceId: Long,
        playlistId: String,
    ) = QueueEntry(position = 0, sourceId = sourceId, kind = QueueKind.Playlist, refId = playlistId)

    fun albumEntry(
        sourceId: Long,
        albumId: String,
    ) = QueueEntry(position = 0, sourceId = sourceId, kind = QueueKind.Album, refId = albumId)

    fun artistEntry(
        sourceId: Long,
        artistId: String,
    ) = QueueEntry(position = 0, sourceId = sourceId, kind = QueueKind.Artist, refId = artistId)

    fun artistAppearancesEntry(
        sourceId: Long,
        artistId: String,
    ) = QueueEntry(position = 0, sourceId = sourceId, kind = QueueKind.ArtistAppearances, refId = artistId)

    fun songEntry(
        sourceId: Long,
        songId: String,
    ) = QueueEntry(position = 0, sourceId = sourceId, kind = QueueKind.Song, refId = songId)

    fun genreEntry(
        sourceId: Long,
        genre: String,
    ) = QueueEntry(position = 0, sourceId = sourceId, kind = QueueKind.Genre, refId = genre)

    fun downloadedEntry(sourceId: Long) = QueueEntry(position = 0, sourceId = sourceId, kind = QueueKind.Downloaded, refId = "")

    fun starredEntry(sourceId: Long) = QueueEntry(position = 0, sourceId = sourceId, kind = QueueKind.Starred, refId = "")

    internal suspend fun hasLibrarySongs(entry: QueueEntry): Boolean {
        val spec = SongListSpec.decode(entry.refId) ?: return false
        return dao.count(songsExistQuery(entry.sourceId, spec)) != 0L
    }

    fun libraryEntry(
        sourceId: Long,
        spec: SongListSpec,
    ) = QueueEntry(position = 0, sourceId = sourceId, kind = QueueKind.Library, refId = spec.encode())

    suspend fun sourceName(
        kind: QueueKind,
        sourceId: Long,
        refId: String,
    ): String? {
        val library = db.libraryDao()
        return when (kind) {
            QueueKind.Album -> {
                library
                    .album(sourceId, refId)
                    .first()
                    ?.name
                    ?.takeIf { it.isNotBlank() }
            }

            QueueKind.Playlist -> {
                library
                    .playlist(sourceId, refId)
                    .first()
                    ?.name
                    ?.takeIf { it.isNotBlank() }
            }

            QueueKind.Artist, QueueKind.ArtistAppearances -> {
                library
                    .artist(sourceId, refId)
                    .first()
                    ?.name
                    ?.takeIf { it.isNotBlank() }
            }

            // A song entry can be a single or a track reordered out of a playlist, artist or
            // genre, so label it by its album rather than losing the context name.
            QueueKind.Song -> {
                library
                    .song(sourceId, refId)
                    .first()
                    ?.album
                    ?.takeIf { it.isNotBlank() }
            }

            QueueKind.Genre -> {
                refId.takeIf { it.isNotBlank() }
            }

            QueueKind.Downloaded -> {
                null
            }

            QueueKind.Starred -> {
                null
            }

            QueueKind.Library, QueueKind.Order, QueueKind.Finishing -> {
                null
            }
        }
    }

    suspend fun replace(
        entries: List<QueueEntry>,
        shuffleSeed: Long? = null,
        upNext: List<QueueEntry> = emptyList(),
        upNextAnchor: Long = 0,
        sourceLabel: String? = null,
        shuffleOrder: ShuffleState? = null,
    ) {
        write(entries)
        writeUpNext(upNext)
        if (shuffleOrder == null) setShuffle(shuffleSeed) else setShuffleOrder(shuffleOrder)
        cursorMutex.withLock {
            dao.setCursor(
                cursorRow().copy(
                    queuePosition = 0,
                    positionMs = 0,
                    upNextAnchor = upNextAnchor,
                    sourceLabel = sourceLabel,
                    extensionStart = null,
                ),
            )
        }
        db.queueOrderDao().prune()
        orderCache.clear()
    }

    internal suspend fun replaceWithSpeakerQueue(
        sourceId: Long,
        songIds: List<String>,
        cursor: Int,
        positionMs: Long,
    ) {
        cursorMutex.withLock {
            db.useWriterConnection { transactor ->
                transactor.immediateTransaction {
                    dao.clear()
                    dao.clearUpNext()
                    dao.insert(songIds.mapIndexed { index, id -> songEntry(sourceId, id).copy(position = index.toLong()) })
                    dao.setCursor(
                        cursorRow().copy(
                            queuePosition = cursor.toLong(),
                            positionMs = positionMs,
                            positionSongId = songIds[cursor],
                            upNextAnchor = 0,
                            sourceLabel = null,
                            extensionStart = null,
                            shuffleEnabled = false,
                            shuffleSeed = 0,
                            shuffleSize = 0,
                            shuffleRemoved = null,
                            shuffleLinear = false,
                        ),
                    )
                    db.queueOrderDao().prune()
                }
            }
            shuffleRemoved = null
            queueVersion.incrementAndGet()
            orderCache.clear()
        }
    }

    suspend fun snapshot(): QueueSnapshot {
        val version = queueVersion.get()
        val loaded =
            db.useReaderConnection { transactor ->
                transactor.deferredTransaction {
                    val entries = dao.entries().map { ResolvedQueueEntry(it, lengthOf(it, version)) }
                    val upNext =
                        dao.upNextEntries().map {
                            val entry = it.toQueueEntry()
                            ResolvedQueueEntry(entry, lengthOf(entry, version))
                        }
                    val row = dao.cursor()
                    val size = entries.sumOf { it.length }
                    val state = shuffleRemoved
                    val shuffle =
                        if (row != null && row.shuffleEnabled && size > 0L) {
                            when {
                                state != null && state.seed == row.shuffleSeed && state.domain == row.shuffleSize &&
                                    state.liveSize == size && state.linear == row.shuffleLinear -> {
                                    state
                                }

                                else -> {
                                    ShuffleState
                                        .restore(
                                            row.shuffleSeed,
                                            row.shuffleSize,
                                            row.shuffleRemoved,
                                            row.shuffleLinear,
                                        )?.takeIf { it.liveSize == size }
                                }
                            }
                        } else {
                            null
                        }
                    LoadedSnapshot(entries, upNext, shuffle, row?.upNextAnchor ?: 0L, orderCache.toMap(), row?.extensionStart)
                }
            }
        return QueueSnapshot(
            loaded.entries,
            loaded.upNext,
            loaded.shuffle,
            loaded.anchor,
            version,
            loaded.orders,
            loaded.extensionStart,
        )
    }

    internal suspend fun resolveEntries(entries: List<QueueEntry>): QueueSnapshot =
        db.useReaderConnection { transactor ->
            transactor.deferredTransaction {
                val version = queueVersion.get()
                val resolved = entries.map { ResolvedQueueEntry(it, lengthOf(it, version)) }
                QueueSnapshot(resolved, version = version, orders = orderCache.toMap())
            }
        }

    suspend fun modes(): QueueModes {
        val row = dao.cursor() ?: return QueueModes(shuffle = false, repeat = 0)
        return QueueModes(row.shuffleEnabled, row.repeatMode)
    }

    suspend fun setShuffle(seed: Long?) {
        val size = if (seed != null) contextSize() else 0L
        cursorMutex.withLock {
            dao.setCursor(
                cursorRow().copy(
                    shuffleEnabled = seed != null,
                    shuffleSeed = seed ?: 0L,
                    shuffleSize = size,
                    shuffleRemoved = null,
                    shuffleLinear = false,
                ),
            )
        }
        shuffleRemoved = seed?.let { ShuffleState(it, size) }
    }

    private suspend fun setShuffleOrder(order: ShuffleState) {
        cursorMutex.withLock {
            dao.setCursor(
                cursorRow().copy(
                    shuffleEnabled = true,
                    shuffleSeed = order.seed,
                    shuffleSize = order.domain,
                    shuffleRemoved = order.encodeRemoved(),
                    shuffleLinear = order.linear,
                ),
            )
        }
        shuffleRemoved = order
    }

    fun invalidateLibraryCache() {
        lengthCache.clear()
        keyCache.clear()
        orderCache.clear()
        shuffleRemoved = null
        queueVersion.incrementAndGet()
    }

    suspend fun setRepeat(mode: Int) = cursorMutex.withLock { dao.setCursor(cursorRow().copy(repeatMode = mode)) }

    suspend fun itemAt(
        snapshot: QueueSnapshot,
        position: Long,
    ): SongItem? {
        val (entry, offset) = snapshot.locate(position) ?: return null
        return rows(entry, entry.offset + offset, 1).firstOrNull()
    }

    suspend fun combinedIndexOf(
        snapshot: QueueSnapshot,
        songId: String,
    ): Long? {
        val upIndex = flatIndexOf(snapshot.upNext, songId)
        if (upIndex != null) return snapshot.anchorPlay + 1 + upIndex
        return combinedContextIndexOf(snapshot, songId)
    }

    suspend fun combinedContextIndexOf(
        snapshot: QueueSnapshot,
        songId: String,
    ): Long? {
        val flat = flatIndexOf(snapshot.entries, songId) ?: return null
        return snapshot.playContext(flat)?.let { snapshot.combined(it) }
    }

    /** The unshuffled context index of [songId]'s first occurrence, or null when no entry holds it. */
    suspend fun contextIndexOf(
        snapshot: QueueSnapshot,
        songId: String,
    ): Long? = flatIndexOf(snapshot.entries, songId)

    /** Whether the mirror holds [songId] in a library that is turned off. */
    suspend fun isHidden(
        sourceId: Long,
        songId: String,
    ): Boolean = dao.isHidden(sourceId, songId) == true

    /** The queue ordinal of the entry at playlist [position]: entries whose songs are hidden or missing don't count. */
    suspend fun playlistOrdinal(
        sourceId: Long,
        playlistId: String,
        position: Long,
    ): Long = dao.playlistOrdinal(sourceId, playlistId, position)

    /**
     * Puts the playing song, whose library was just hidden, into the context at unshuffled index [flat] as a
     * one-song Finishing entry, so it plays out at a real position.
     */
    suspend fun insertFinishing(
        snapshot: QueueSnapshot,
        flat: Long,
        songId: String,
    ) {
        val sourceId =
            snapshot.entries
                .firstOrNull()
                ?.entry
                ?.sourceId ?: return
        val finishing = ResolvedQueueEntry(finishingEntry(sourceId, songId), 1L)
        write(insertEntry(snapshot.entries, flat.coerceIn(0, snapshot.contextSize), finishing).map { it.entry })
    }

    /** As [insertFinishing], for a playing up-next song: it goes to the front of the block. */
    suspend fun insertFinishingUpNext(
        snapshot: QueueSnapshot,
        songId: String,
    ) {
        val sourceId = (snapshot.upNext.firstOrNull() ?: snapshot.entries.firstOrNull())?.entry?.sourceId ?: return
        writeUpNext(listOf(finishingEntry(sourceId, songId)) + snapshot.upNext.map { it.entry })
    }

    /** Removes every Finishing entry; returns whether there was one. */
    suspend fun dropFinishing(): Boolean {
        val entries = dao.entries()
        val upNext = dao.upNextEntries()
        val context = entries.any { it.kind == QueueKind.Finishing }
        val block = upNext.any { it.kind == QueueKind.Finishing }
        if (context) write(entries.filter { it.kind != QueueKind.Finishing })
        if (block) writeUpNext(upNext.filter { it.kind != QueueKind.Finishing }.map { it.toQueueEntry() })
        return context || block
    }

    private fun finishingEntry(
        sourceId: Long,
        songId: String,
    ) = QueueEntry(position = 0, sourceId = sourceId, kind = QueueKind.Finishing, refId = songId)

    suspend fun range(
        snapshot: QueueSnapshot,
        first: Long,
        last: Long,
    ): List<QueueWindowItem> {
        val from = first.coerceAtLeast(0)
        val to = last.coerceAtMost(snapshot.size - 1)
        if (from > to) return emptyList()
        val anchor = snapshot.anchorPlay
        val block = snapshot.upNextSize
        val items = mutableListOf<QueueWindowItem>()
        val beforeEnd = minOf(to, anchor)
        if (from <= beforeEnd) items += contextPlayRange(snapshot, from, beforeEnd)
        val blockFirst = maxOf(from, anchor + 1)
        val blockLast = minOf(to, anchor + block)
        if (blockFirst <= blockLast) items += blockPlayRange(snapshot, blockFirst - anchor - 1, blockLast - anchor - 1)
        val afterFirst = maxOf(from, anchor + block + 1)
        if (afterFirst <= to) items += contextPlayRange(snapshot, afterFirst - block, to - block)
        return items
    }

    /**
     * Song IDs for saving a captured queue as a playlist, in combined playback order. Each emission is bounded;
     * the collector must consume a batch before the next is resolved. Queue/library edits invalidate the export.
     */
    fun playlistBatches(
        snapshot: QueueSnapshot,
        sourceId: Long,
        batchSize: Int = 100,
    ): Flow<List<String>> =
        flow {
            require(batchSize in 1..100) { "Playlist batches must contain 1 to 100 songs" }
            require(snapshot.entries.all { it.entry.sourceId == sourceId } && snapshot.upNext.all { it.entry.sourceId == sourceId }) {
                "A server playlist cannot contain another source's songs"
            }
            var position = 0L
            check(snapshot.version == queueVersion.get()) { "Queue or library changed during playlist export" }
            while (position < snapshot.size) {
                check(snapshot.version == queueVersion.get()) { "Queue or library changed during playlist export" }
                val count = minOf(batchSize.toLong(), snapshot.size - position).toInt()
                val batch = range(snapshot, position, position + count - 1)
                check(batch.size == count && batch.indices.all { batch[it].position == position + it }) {
                    "A song disappeared during playlist export"
                }
                require(batch.all { it.item.song.sourceId == sourceId }) { "A server playlist cannot contain another source's songs" }
                check(snapshot.version == queueVersion.get()) { "Queue or library changed during playlist export" }
                // A song left to finish after its library was hidden is no longer part of the queue.
                val kept = batch.filter { snapshot.locate(it.position)?.first?.kind != QueueKind.Finishing }
                if (kept.isNotEmpty()) emit(kept.map { it.item.song.id })
                position += count
            }
            check(snapshot.version == queueVersion.get()) { "Queue or library changed during playlist export" }
        }

    suspend fun window(
        snapshot: QueueSnapshot,
        center: Long,
        radius: Long,
    ): List<QueueWindowItem> {
        if (snapshot.size == 0L) return emptyList()
        return range(snapshot, (center - radius).coerceAtLeast(0), (center + radius).coerceAtMost(snapshot.size - 1))
    }

    /** Appends a bounded generated batch only if the context used to build it is still current. */
    suspend fun appendExtension(
        snapshot: QueueSnapshot,
        sourceId: Long,
        songIds: List<String>,
    ): Boolean {
        require(songIds.size <= 50) { "An autoplay batch may contain at most 50 songs" }
        if (songIds.isEmpty() || snapshot.entries.isEmpty() || snapshot.shuffled) return false
        return cursorMutex.withLock {
            val appended =
                db.useWriterConnection { connection ->
                    connection.immediateTransaction {
                        val cursor = cursorRow()
                        if (snapshot.version != queueVersion.get() || cursor.shuffleEnabled || cursor.repeatMode != 0 ||
                            snapshot.entries.any { it.entry.sourceId != sourceId } ||
                            dao.entries() != snapshot.entries.map { it.entry }
                        ) {
                            return@immediateTransaction false
                        }
                        if (songIds.any { dao.songLength(sourceId, it) != 1L }) return@immediateTransaction false
                        val start =
                            snapshot.entries
                                .last()
                                .entry.position + 1
                        dao.insert(songIds.mapIndexed { index, id -> songEntry(sourceId, id).copy(position = start + index) })
                        dao.setCursor(cursor.copy(extensionStart = cursor.extensionStart ?: start))
                        true
                    }
                }
            if (appended) queueVersion.incrementAndGet()
            appended
        }
    }

    /** Removes only the unplayed generated suffix, retaining the current song and the manual block. */
    suspend fun truncateExtension(snapshot: QueueSnapshot): Boolean =
        cursorMutex.withLock {
            val truncated =
                db.useWriterConnection { connection ->
                    connection.immediateTransaction {
                        val cursor = cursorRow()
                        val boundary = cursor.extensionStart ?: return@immediateTransaction false
                        if (snapshot.version != queueVersion.get() || snapshot.shuffled || cursor.shuffleEnabled ||
                            dao.entries() != snapshot.entries.map { it.entry }
                        ) {
                            return@immediateTransaction false
                        }
                        if (cursor.queuePosition !in 0 until snapshot.size ||
                            cursor.upNextAnchor != snapshot.upNextAnchor
                        ) {
                            return@immediateTransaction false
                        }
                        var flat =
                            if (snapshot.isUpNext(cursor.queuePosition)) {
                                snapshot.upNextAnchor
                            } else {
                                snapshot.contextPlay(cursor.queuePosition)
                            }
                        val current =
                            if (flat < 0) {
                                null
                            } else {
                                snapshot.entries.firstOrNull { resolved ->
                                    if (flat < resolved.length) {
                                        true
                                    } else {
                                        flat -= resolved.length
                                        false
                                    }
                                }
                            }
                        val keepThrough = current?.entry?.position?.plus(1) ?: 0L
                        dao.deleteContextFrom(maxOf(boundary, keepThrough))
                        dao.setCursor(cursor.copy(extensionStart = null))
                        true
                    }
                }
            if (truncated) queueVersion.incrementAndGet()
            truncated
        }

    suspend fun addUpNext(
        snapshot: QueueSnapshot,
        currentPosition: Long,
        entry: QueueEntry,
        playNext: Boolean,
    ): Long {
        val list = snapshot.upNext.map { it.entry }.toMutableList()
        val insertIndex =
            when {
                playNext && snapshot.isUpNext(currentPosition) -> {
                    entryIndexAfter(snapshot.upNext, snapshot.upNextIndex(currentPosition))
                }

                playNext -> {
                    0
                }

                else -> {
                    list.size
                }
            }.coerceIn(0, list.size)
        list.add(insertIndex, entry.copy(id = 0, position = 0))
        val anchor =
            if (snapshot.upNextSize == 0L) {
                val play = snapshot.anchorContextPlay(currentPosition)
                snapshot.flatContext(play) ?: 0L
            } else {
                snapshot.upNextAnchor
            }
        writeUpNext(list)
        cursorMutex.withLock { dao.setCursor(cursorRow().copy(upNextAnchor = anchor)) }
        if (snapshot.upNextSize == 0L) return currentPosition
        val before = snapshot.upNext.take(insertIndex).sumOf { it.length }
        return if (currentPosition >= snapshot.anchorPlay + 1 + before) currentPosition + 1 else currentPosition
    }

    suspend fun reanchorFor(
        snapshot: QueueSnapshot,
        target: Long,
    ): Reanchored {
        if (snapshot.upNextSize == 0L || snapshot.isUpNext(target)) return Reanchored(target, false)
        val play = snapshot.contextPlay(target)
        val flat = snapshot.flatContext(play) ?: return Reanchored(target, false)
        if (flat == snapshot.upNextAnchor) return Reanchored(target, false)
        cursorMutex.withLock { dao.setCursor(cursorRow().copy(upNextAnchor = flat)) }
        return Reanchored(play, true)
    }

    suspend fun setUpNextAnchor(anchor: Long) = cursorMutex.withLock { dao.setCursor(cursorRow().copy(upNextAnchor = anchor)) }

    suspend fun clearUpNext() {
        writeUpNext(emptyList())
    }

    /** Keeps history and the current position, trimming reference ranges without resolving songs. */
    suspend fun clearUpcoming(
        snapshot: QueueSnapshot,
        currentPosition: Long,
    ): Boolean {
        if (currentPosition !in 0 until snapshot.size || currentPosition == snapshot.size - 1) return false
        val inBlock = snapshot.isUpNext(currentPosition)
        val contextCount = if (inBlock) snapshot.anchorPlay + 1 else snapshot.contextPlay(currentPosition) + 1
        val blockCount =
            when {
                inBlock -> snapshot.upNextIndex(currentPosition) + 1
                currentPosition <= snapshot.anchorPlay -> 0
                else -> snapshot.upNextSize
            }
        if (snapshot.shuffled && snapshot.entries
                .map { it.entry.sourceId }
                .distinct()
                .size != 1
        ) {
            return false
        }
        val entries = if (snapshot.shuffled) emptyList() else prefixEntries(snapshot.entries, contextCount)
        val block = prefixEntries(snapshot.upNext, blockCount)
        cursorMutex.withLock {
            db.useWriterConnection { transactor ->
                transactor.immediateTransaction {
                    val cursor = cursorRow()
                    val keptEntries =
                        if (snapshot.shuffled && contextCount > 0) {
                            val source =
                                snapshot.entries
                                    .first()
                                    .entry.sourceId
                            val orderId =
                                db.queueOrderDao().insertOrder(
                                    StoredQueueOrder(sourceId = source, prefix = ShufflePrefix(snapshot.shuffle!!, contextCount).encode()),
                                )
                            db.queueOrderDao().insertEntries(
                                snapshot.entries.mapIndexed { index, resolved ->
                                    val entry = resolved.entry
                                    StoredQueueOrderEntry(
                                        orderId,
                                        index.toLong(),
                                        entry.sourceId,
                                        entry.kind,
                                        entry.refId,
                                        entry.rangeStart,
                                        entry.rangeEnd,
                                        resolved.length,
                                    )
                                },
                            )
                            listOf(QueueEntry(position = 0, sourceId = source, kind = QueueKind.Order, refId = orderId.toString()))
                        } else {
                            entries
                        }
                    dao.clear()
                    dao.insert(keptEntries.mapIndexed { index, entry -> entry.copy(id = 0, position = index.toLong()) })
                    dao.clearUpNext()
                    dao.insertUpNext(block.mapIndexed { index, entry -> UpNextEntry.from(entry).copy(id = 0, position = index.toLong()) })
                    dao.setCursor(
                        cursor.copy(
                            queuePosition = currentPosition,
                            positionMs = if (cursor.queuePosition == currentPosition) cursor.positionMs else 0,
                            upNextAnchor = snapshot.anchorPlay.coerceAtMost(contextCount - 1),
                            shuffleSeed = if (snapshot.shuffled) 0 else cursor.shuffleSeed,
                            shuffleSize = if (snapshot.shuffled) contextCount else cursor.shuffleSize,
                            shuffleRemoved = if (snapshot.shuffled) null else cursor.shuffleRemoved,
                            shuffleLinear = snapshot.shuffled || cursor.shuffleLinear,
                            extensionStart = null,
                        ),
                    )
                }
            }
        }
        queueVersion.incrementAndGet()
        return true
    }

    private fun prefixEntries(
        entries: List<ResolvedQueueEntry>,
        count: Long,
    ): List<QueueEntry> {
        var remaining = count
        return buildList {
            for (resolved in entries) {
                if (remaining <= 0) break
                if (resolved.length == 0L) continue
                val keep = minOf(remaining, resolved.length)
                add(resolved.entry.range(resolved.entry.offset, resolved.entry.offset + keep - 1))
                remaining -= keep
            }
        }
    }

    suspend fun removeUpNextAt(
        snapshot: QueueSnapshot,
        index: Long,
    ) {
        if (index !in 0 until snapshot.upNextSize) return
        writeUpNext(compact(removeEntry(snapshot.upNext, index)).map { it.entry })
    }

    suspend fun removeAt(
        snapshot: QueueSnapshot,
        position: Long,
    ) {
        if (snapshot.isUpNext(position)) {
            removeUpNextAt(snapshot, snapshot.upNextIndex(position))
            return
        }
        val play = snapshot.contextPlay(position)
        if (snapshot.shuffled) {
            // Subtract the track from the fixed shuffle order instead of re-deriving it, so the
            // tracks that remain keep their positions.
            val order = snapshot.shuffle ?: return
            val flat = snapshot.flatContext(play) ?: return
            val predecessor = if (play <= 0L) -1L else snapshot.flatContext(play - 1L) ?: -1L
            val updatedOrder = order.withRemoved(order.domainFor(flat))
            val entries = compact(removeEntry(snapshot.entries, flat)).map { it.entry }
            cursorMutex.withLock {
                db.useWriterConnection { transactor ->
                    transactor.immediateTransaction {
                        val cursor = cursorRow()
                        val anchor = cursor.upNextAnchor
                        val adjustedAnchor =
                            when {
                                anchor == flat -> if (predecessor > flat) predecessor - 1 else predecessor
                                anchor > flat -> anchor - 1
                                else -> anchor
                            }
                        dao.clear()
                        dao.insert(entries.mapIndexed { index, entry -> entry.copy(id = 0, position = index.toLong()) })
                        dao.setCursor(
                            cursor.copy(
                                shuffleRemoved = updatedOrder.encodeRemoved(),
                                upNextAnchor = adjustedAnchor,
                                extensionStart = null,
                            ),
                        )
                    }
                }
            }
            shuffleRemoved = updatedOrder
            queueVersion.incrementAndGet()
        } else {
            val removed = compact(removeEntry(snapshot.entries, play))
            write(removed.map { it.entry })
            adjustAnchorOnRemove(play)
        }
    }

    private suspend fun adjustAnchorOnRemove(removedFlat: Long) =
        cursorMutex.withLock {
            val row = cursorRow()
            val anchor = row.upNextAnchor
            // Removing the track the block sits behind leaves the block next in line, so move the
            // anchor back to the preceding track (or in front of the whole context, -1, when the
            // anchor was the first track) rather than letting the following track play first.
            val adjusted = if (anchor >= removedFlat) anchor - 1 else anchor
            if (adjusted != anchor) dao.setCursor(row.copy(upNextAnchor = adjusted))
        }

    private suspend fun adjustAnchorOnMove(
        flatFrom: Long,
        flatTo: Long,
    ) = cursorMutex.withLock {
        val row = cursorRow()
        val anchor = row.upNextAnchor
        val moved =
            when {
                flatFrom == anchor -> flatTo
                flatFrom < anchor && flatTo >= anchor -> anchor - 1
                flatFrom > anchor && flatTo <= anchor -> anchor + 1
                else -> anchor
            }
        if (moved != anchor) dao.setCursor(row.copy(upNextAnchor = moved))
    }

    suspend fun move(
        snapshot: QueueSnapshot,
        from: Long,
        to: Long,
    ): Boolean {
        val fromUpNext = snapshot.isUpNext(from)
        val toUpNext = snapshot.isUpNext(to)
        if (fromUpNext && toUpNext) {
            val song = itemAt(snapshot, from) ?: return false
            val located = snapshot.locate(from) ?: return false
            val removed = removeEntry(snapshot.upNext, snapshot.upNextIndex(from))
            val moved = ResolvedQueueEntry(movedEntry(located.first, song.song.id, located.second), 1L)
            writeUpNext(compact(insertEntry(removed, snapshot.upNextIndex(to), moved)).map { it.entry })
            return true
        }
        if (fromUpNext != toUpNext) return false
        // Reordering the context while shuffled would have to make the derived order match the
        // drop, which needs materialising the order again. The queue view disables context drags
        // while shuffled; manual ordering goes through the up-next block instead.
        if (snapshot.shuffled) return false
        val playFrom = snapshot.contextPlay(from)
        val playTo = snapshot.contextPlay(to)
        val located = snapshot.locateContext(playFrom) ?: return false
        val song = itemAt(snapshot, from) ?: return false
        val removed = removeEntry(snapshot.entries, playFrom)
        val moved = ResolvedQueueEntry(movedEntry(located.first, song.song.id, located.second), 1L)
        val insertAt = playTo.coerceIn(0, removed.sumOf { it.length })
        write(compact(insertEntry(removed, insertAt, moved)).map { it.entry })
        adjustAnchorOnMove(playFrom, insertAt)
        return true
    }

    suspend fun cursor(): Long = dao.cursor()?.queuePosition ?: 0

    suspend fun cursorPositionMs(): Long = dao.cursor()?.positionMs ?: 0

    suspend fun sourceLabel(): String? = dao.cursor()?.sourceLabel

    /** The stored label of what the queue plays from (an artist or mood radio, say), as it changes. */
    fun sourceLabels(): Flow<String?> = dao.observeSourceLabel().distinctUntilChanged()

    suspend fun extensionStart(): Long? = dao.cursor()?.extensionStart

    /** The song the saved position belongs to, or null when unknown (older rows, or nothing saved yet). */
    suspend fun positionSongId(): String? = dao.cursor()?.positionSongId

    /** Saves the playback time in [songId], so a restore can tell when the queue shifted under it. */
    suspend fun setPosition(
        positionMs: Long,
        songId: String? = null,
    ) = cursorMutex.withLock {
        dao.setCursor(cursorRow().copy(positionMs = positionMs.coerceAtLeast(0), positionSongId = songId))
    }

    suspend fun setCursor(position: Long) =
        cursorMutex.withLock {
            val row = cursorRow()
            dao.setCursor(
                if (row.queuePosition == position) {
                    row
                } else {
                    row.copy(queuePosition = position, positionMs = 0, positionSongId = null)
                },
            )
        }

    private suspend fun cursorRow(): PlaybackCursor = dao.cursor() ?: PlaybackCursor(queuePosition = 0)

    private suspend fun contextSize(): Long = dao.entries().sumOf { it.resolvedLength() }

    private suspend fun write(entries: List<QueueEntry>) {
        db.useWriterConnection { transactor ->
            transactor.immediateTransaction {
                dao.clear()
                dao.insert(entries.mapIndexed { index, entry -> entry.copy(id = 0, position = index.toLong()) })
                dao.setCursor(cursorRow().copy(extensionStart = null))
            }
        }
        queueVersion.incrementAndGet()
    }

    private suspend fun writeUpNext(entries: List<QueueEntry>) {
        db.useWriterConnection { transactor ->
            transactor.immediateTransaction {
                dao.clearUpNext()
                dao.insertUpNext(
                    entries.mapIndexed { index, entry ->
                        UpNextEntry.from(entry).copy(id = 0, position = index.toLong())
                    },
                )
            }
        }
        queueVersion.incrementAndGet()
    }

    private suspend fun flatIndexOf(
        entries: List<ResolvedQueueEntry>,
        songId: String,
    ): Long? {
        var start = 0L
        for (resolved in entries) {
            val entry = resolved.entry
            val rank = if (entry.kind == QueueKind.Order) null else resolverFor(entry.kind).rank(dao, entry, songId)
            if (rank != null && rank >= entry.offset && rank < entry.offset + resolved.length) {
                return start + rank - entry.offset
            }
            val fallback = fallbackRank(entry, resolved.length, songId)
            if (fallback != null) return start + fallback - entry.offset
            start += resolved.length
        }
        return null
    }

    private suspend fun fallbackRank(
        entry: QueueEntry,
        length: Long,
        songId: String,
    ): Long? {
        var offset = entry.offset
        val end = entry.offset + length
        while (offset < end) {
            val limit = minOf(QUEUE_CHUNK.toLong(), end - offset).toInt()
            val batch = rows(entry, offset, limit)
            val index = batch.indexOfFirst { it.song.id == songId }
            if (index >= 0) return offset + index
            if (batch.size < limit) return null
            offset += batch.size
        }
        return null
    }

    private suspend fun contextPlayRange(
        snapshot: QueueSnapshot,
        first: Long,
        last: Long,
    ): List<QueueWindowItem> {
        if (first > last) return emptyList()
        val items = mutableListOf<QueueWindowItem>()
        if (snapshot.shuffled || snapshot.orders.isNotEmpty()) {
            for (play in first..last) {
                val located = snapshot.locateContext(play) ?: continue
                val item = rows(located.first, located.first.offset + located.second, 1).firstOrNull() ?: continue
                items += QueueWindowItem(snapshot.combined(play), item, playlistPosition = item.playlistPosition)
            }
            return items
        }
        var start = 0L
        for (resolved in snapshot.entries) {
            val end = start + resolved.length - 1
            val entryStart = start
            start += resolved.length
            if (resolved.length == 0L || end < first || entryStart > last) continue
            val from = maxOf(first, entryStart)
            val to = minOf(last, end)
            val offset = resolved.entry.offset + (from - entryStart)
            rows(resolved.entry, offset, (to - from + 1).toInt()).forEachIndexed { index, item ->
                items += QueueWindowItem(snapshot.combined(from + index), item, playlistPosition = item.playlistPosition)
            }
        }
        return items
    }

    private suspend fun blockPlayRange(
        snapshot: QueueSnapshot,
        first: Long,
        last: Long,
    ): List<QueueWindowItem> {
        if (first > last) return emptyList()
        val items = mutableListOf<QueueWindowItem>()
        var start = 0L
        for (resolved in snapshot.upNext) {
            val end = start + resolved.length - 1
            val entryStart = start
            start += resolved.length
            if (resolved.length == 0L || end < first || entryStart > last) continue
            val from = maxOf(first, entryStart)
            val to = minOf(last, end)
            val offset = resolved.entry.offset + (from - entryStart)
            rows(resolved.entry, offset, (to - from + 1).toInt()).forEachIndexed { index, item ->
                items +=
                    QueueWindowItem(
                        snapshot.anchorPlay + 1 + from + index,
                        item,
                        playlistPosition = item.playlistPosition,
                        upNext = true,
                    )
            }
        }
        return items
    }

    private suspend fun rows(
        entry: QueueEntry,
        offset: Long,
        limit: Int,
    ): List<SongItem> {
        if (entry.kind == QueueKind.Order) {
            val order = loadOrder(entry) ?: return emptyList()
            return buildList {
                for (play in offset until minOf(order.prefix.size, offset + limit)) {
                    val flat = order.prefix.flatFor(play) ?: continue
                    val (child, relative) = locateIn(order.entries, flat) ?: continue
                    addAll(rows(child, child.offset + relative, 1))
                }
            }
        }
        if (entry.kind == QueueKind.Song) {
            offsetSeeks++
            return resolverFor(entry.kind).rows(dao, entry, offset, limit).also { resolvedRowCount += it.size }
        }
        val ref = QueueRef(entry.kind, entry.sourceId, entry.refId)
        val anchored = keyCache[ref]?.let { keyedRows(entry, offset, limit, it) }
        if (anchored != null) {
            keysetSeeks++
            if (anchored.isNotEmpty()) remember(ref, offset, anchored)
            resolvedRowCount += anchored.size
            return anchored
        }
        offsetSeeks++
        val fresh = resolverFor(entry.kind).rows(dao, entry, offset, limit)
        if (fresh.isNotEmpty()) remember(ref, offset, fresh)
        resolvedRowCount += fresh.size
        return fresh
    }

    private fun remember(
        ref: QueueRef,
        offset: Long,
        resolved: List<SongItem>,
    ) {
        if (keyCache.size >= LENGTH_CACHE_LIMIT) keyCache.clear()
        keyCache[ref] = KeyCursor(offset + resolved.size - 1, orderKey(ref.kind, resolved.last()))
    }

    private fun orderKey(
        kind: QueueKind,
        row: SongItem,
    ): OrderKey =
        when (kind) {
            QueueKind.Album -> OrderKey(row.song.id, disc = row.song.disc, track = row.song.track)
            QueueKind.Playlist -> OrderKey(row.song.id, position = row.playlistPosition)
            QueueKind.Artist -> OrderKey(row.song.id)
            QueueKind.ArtistAppearances -> OrderKey(row.song.id)
            QueueKind.Genre -> OrderKey(row.song.id)
            QueueKind.Downloaded -> OrderKey(row.song.id)
            QueueKind.Starred -> OrderKey(row.song.id)
            QueueKind.Library, QueueKind.Order -> OrderKey(row.song.id)
            QueueKind.Song, QueueKind.Finishing -> OrderKey(row.song.id)
        }

    private suspend fun keyedRows(
        entry: QueueEntry,
        offset: Long,
        limit: Int,
        cursor: KeyCursor,
    ): List<SongItem>? {
        if (!resolverFor(entry.kind).supportsKeyset(cursor.key)) return null
        val from = cursor.ordinal
        // A backward seek from a far cursor is not cheaper than the offset query: the album
        // predicate is not sargable (it has to include NULL disc/track), so it scans the partition
        // back to `offset` instead of using a range. Fall back when the anchor is more than twice
        // the offset away, matching the documented far-jump behaviour.
        if (from > offset && from - offset >= offset) return null
        return if (offset >= from) {
            rowsFrom(entry, cursor.key, offset - from, limit)
        } else {
            val end = offset + limit - 1
            if (end < from) {
                rowsBefore(entry, cursor.key, from - end - 1, limit).asReversed()
            } else {
                val head = rowsBefore(entry, cursor.key, 0, (from - offset).toInt()).asReversed()
                val tail = rowsFrom(entry, cursor.key, 0, (end - from + 1).toInt())
                head + tail
            }
        }
    }

    private suspend fun rowsFrom(
        entry: QueueEntry,
        key: OrderKey,
        skip: Long,
        limit: Int,
    ): List<SongItem> = resolverFor(entry.kind).rowsFrom(dao, entry, key, skip, limit) ?: emptyList()

    private suspend fun rowsBefore(
        entry: QueueEntry,
        key: OrderKey,
        skip: Long,
        limit: Int,
    ): List<SongItem> = resolverFor(entry.kind).rowsBefore(dao, entry, key, skip, limit) ?: emptyList()

    private suspend fun lengthOf(
        entry: QueueEntry,
        version: Long,
    ): Long {
        val key = entry.lengthKey(version)
        lengthCache[key]?.let { return it }
        val length = entry.resolvedLength()
        if (lengthCache.size >= LENGTH_CACHE_LIMIT) lengthCache.clear()
        lengthCache[key] = length
        return length
    }

    private fun QueueEntry.lengthKey(version: Long) =
        EntryLengthKey(
            version = version,
            sourceId = sourceId,
            kind = kind,
            refId = refId,
            offset = offset,
            count = count,
        )

    private suspend fun QueueEntry.resolvedLength(): Long {
        val total = if (kind == QueueKind.Order) loadOrder(this)?.prefix?.size ?: 0L else resolverFor(kind).length(dao, this)
        val available = (total - offset).coerceAtLeast(0)
        return count?.coerceAtMost(available) ?: available
    }

    private suspend fun loadOrder(entry: QueueEntry): RetainedQueueOrder? {
        val id = entry.refId.toLongOrNull()?.takeIf { it > 0 } ?: return null
        orderCache[id]?.let { return it.takeIf { order -> order.sourceId == entry.sourceId } }
        val stored = db.queueOrderDao().order(entry.sourceId, id) ?: return null
        val prefix = ShufflePrefix.decode(stored.prefix) ?: return null
        val references = db.queueOrderDao().entries(id)
        if (references.any {
                it.sourceId != entry.sourceId || it.length <= 0 ||
                    (it.kind == QueueKind.Order && (it.refId.toLongOrNull()?.let { child -> child in 1 until id } != true))
            }
        ) {
            return null
        }
        val entries = references.map { ResolvedQueueEntry(it.toQueueEntry(), it.length) }
        if (entries.sumOf { it.length } != prefix.canonicalSize) return null
        for (resolved in entries) {
            if (resolved.entry.resolvedLength() != resolved.length) return null
        }
        return RetainedQueueOrder(entry.sourceId, prefix, entries).also { orderCache[id] = it }
    }

    private fun movedEntry(
        source: QueueEntry,
        songId: String,
        offsetInEntry: Long,
    ): QueueEntry =
        if (source.kind == QueueKind.Album) {
            val offset = source.offset + offsetInEntry
            source.range(offset, offset)
        } else {
            songEntry(source.sourceId, songId)
        }

    private fun QueueEntry.range(
        start: Long,
        end: Long,
    ) = copy(id = 0, position = 0, rangeStart = start, rangeEnd = end)

    private fun removeEntry(
        entries: List<ResolvedQueueEntry>,
        index: Long,
    ): List<ResolvedQueueEntry> {
        val result = mutableListOf<ResolvedQueueEntry>()
        var start = 0L
        for (resolved in entries) {
            val end = start + resolved.length - 1
            if (index in start..end) {
                val offset = resolved.entry.offset + (index - start)
                val first = resolved.entry.offset
                val last = first + resolved.length - 1
                if (offset > first) {
                    result += ResolvedQueueEntry(resolved.entry.range(first, offset - 1), offset - first)
                }
                if (offset < last) {
                    result += ResolvedQueueEntry(resolved.entry.range(offset + 1, last), last - offset)
                }
            } else {
                result += resolved
            }
            start += resolved.length
        }
        return result
    }

    private fun insertEntry(
        entries: List<ResolvedQueueEntry>,
        index: Long,
        newEntry: ResolvedQueueEntry,
    ): List<ResolvedQueueEntry> {
        val result = mutableListOf<ResolvedQueueEntry>()
        var start = 0L
        var placed = false
        for (resolved in entries) {
            val end = start + resolved.length - 1
            when {
                !placed && index <= start -> {
                    result += newEntry
                    result += resolved
                    placed = true
                }

                !placed && index in start..end -> {
                    val cut = index - start
                    val offset = resolved.entry.offset
                    if (cut > 0) {
                        result += ResolvedQueueEntry(resolved.entry.range(offset, offset + cut - 1), cut)
                    }
                    result += newEntry
                    if (cut < resolved.length) {
                        result +=
                            ResolvedQueueEntry(
                                resolved.entry.range(offset + cut, offset + resolved.length - 1),
                                resolved.length - cut,
                            )
                    }
                    placed = true
                }

                else -> {
                    result += resolved
                }
            }
            start += resolved.length
        }
        if (!placed) result += newEntry
        return result
    }

    private fun compact(entries: List<ResolvedQueueEntry>): List<ResolvedQueueEntry> {
        val merged = mutableListOf<ResolvedQueueEntry>()
        for (resolved in entries) {
            val previous = merged.lastOrNull()
            if (previous != null && previous.contiguousWith(resolved)) {
                merged[merged.size - 1] =
                    ResolvedQueueEntry(
                        previous.entry.range(previous.entry.offset, resolved.entry.offset + resolved.length - 1),
                        previous.length + resolved.length,
                    )
            } else {
                merged += resolved
            }
        }
        return merged
    }

    private fun ResolvedQueueEntry.contiguousWith(next: ResolvedQueueEntry): Boolean =
        entry.kind == next.entry.kind &&
            entry.sourceId == next.entry.sourceId &&
            entry.refId == next.entry.refId &&
            entry.offset + length == next.entry.offset
}
