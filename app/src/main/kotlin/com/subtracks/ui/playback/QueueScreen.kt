package com.subtracks.ui.playback

import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DragHandle
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import com.subtracks.R
import com.subtracks.data.model.CoverArtRef
import com.subtracks.data.model.SongItem
import com.subtracks.data.musicassistant.CastQueueItem
import com.subtracks.data.repo.DownloadRepository
import com.subtracks.data.repo.QUEUE_CHUNK
import com.subtracks.data.repo.QueueRepository
import com.subtracks.data.repo.QueueWindowItem
import com.subtracks.data.repo.SourceRepository
import com.subtracks.playback.PlaybackController
import com.subtracks.playback.SourceHeading
import com.subtracks.ui.components.EmptyState
import com.subtracks.ui.components.LoadingState
import com.subtracks.ui.components.rememberViewportFill
import com.subtracks.ui.library.SongRow
import com.subtracks.ui.library.TrackRow
import com.subtracks.ui.playlist.SaveQueueRoute
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

private const val LOAD_THRESHOLD = 5
private const val OLDER_LOAD = 30
private const val POSITION_TIMEOUT_MS = 1_000L

internal const val QUEUE_WINDOW_ROWS = QUEUE_CHUNK * 3

// Offline the view hides non-downloaded rows, so a displayed window can span far more positions than
// it shows. Reconcile resolves only this many positions from the head and keeps the rest on screen,
// so a sparse large playlist cannot make a layout change resolve the whole queue.
private const val MAX_SCAN_POSITIONS = QUEUE_WINDOW_ROWS * 4

data class QueueRow(
    val id: Long,
    val position: Long,
    val song: SongItem,
    val upNext: Boolean = false,
)

// Both must match: the position alone can transiently point at the row above while the list
// reconciles, and the song id alone lights up a duplicate elsewhere in the queue.
internal fun QueueRow.isPlaying(
    currentPosition: Long?,
    currentSongId: String?,
): Boolean = position == currentPosition && song.song.id == currentSongId

class QueueViewModel(
    private val queueRepository: QueueRepository,
    private val playbackController: PlaybackController,
    private val sourceRepository: SourceRepository,
    private val downloads: DownloadRepository,
) : ViewModel() {
    val rows = mutableStateListOf<QueueRow>()

    var ready by mutableStateOf(false)
        private set

    var initialIndex by mutableIntStateOf(0)
        private set

    var generation by mutableIntStateOf(0)
        private set

    private var reorderPending = false

    private var nextId = 0L
    private val mutex = Mutex()

    private fun newRow(item: QueueWindowItem) = QueueRow(nextId++, item.position, item.item, item.upNext)

    private fun visible(item: QueueWindowItem): Boolean = !sourceRepository.offline.value || downloads.localUri(item.item.song.id) != null

    private fun reusedIds(): Map<String, MutableList<Long>> =
        rows.groupBy { it.song.song.id }.mapValues { entry -> entry.value.map { it.id }.toMutableList() }

    private fun rowFor(
        item: QueueWindowItem,
        reused: Map<String, MutableList<Long>>,
    ): QueueRow {
        val ids = reused[item.item.song.id]
        val id = if (!ids.isNullOrEmpty()) ids.removeAt(0) else nextId++
        return QueueRow(id, item.position, item.item, item.upNext)
    }

    fun open() {
        viewModelScope.launch {
            mutex.withLock {
                val snapshot = queueRepository.snapshot()
                val reused = reusedIds()
                rows.clear()
                if (snapshot.size > 0L) {
                    val cursor =
                        withTimeoutOrNull(POSITION_TIMEOUT_MS) {
                            playbackController.state.first { it.position != null }.position
                        }?.coerceIn(0, snapshot.size - 1) ?: 0L
                    val start = (cursor - OLDER_LOAD).coerceAtLeast(0)
                    val end = (start + QUEUE_CHUNK - 1).coerceAtMost(snapshot.size - 1)
                    rows.addAll(queueRepository.range(snapshot, start, end).filter(::visible).map { rowFor(it, reused) })
                    initialIndex = rows.indexOfFirst { it.position == cursor }.coerceAtLeast(0)
                }
                ready = true
                generation++
            }
        }
    }

    fun reconcile() {
        viewModelScope.launch { mutex.withLock { reconcileLocked() } }
    }

    private suspend fun reconcileLocked() {
        if (!ready) return
        val snapshot = queueRepository.snapshot()
        if (snapshot.size == 0L) {
            rows.clear()
            return
        }
        val start = (rows.minOfOrNull { it.position } ?: 0L).coerceIn(0, snapshot.size - 1)
        val rawEnd = (rows.maxOfOrNull { it.position } ?: (start + QUEUE_CHUNK - 1)).coerceIn(start, snapshot.size - 1)
        val end = rawEnd.coerceAtMost(start + MAX_SCAN_POSITIONS - 1)
        val loaded = queueRepository.range(snapshot, start, end).filter(::visible)
        val reused = reusedIds()
        val updated = loaded.map { rowFor(it, reused) }
        if (end >= rawEnd) {
            if (updated.size == rows.size) {
                updated.forEachIndexed { index, row -> if (rows[index] != row) rows[index] = row }
            } else {
                rows.clear()
                rows.addAll(updated)
            }
        } else {
            // Only the head of a sparse offline window was resolved; keep the tail on screen,
            // dropping any tail row whose id was reused for a head row.
            val usedIds = updated.mapTo(HashSet()) { it.id }
            val tail = rows.filter { it.position > end && it.id !in usedIds }
            rows.clear()
            rows.addAll(updated)
            rows.addAll(tail)
        }
    }

    fun loadOlder() {
        val top = rows.minOfOrNull { it.position } ?: return
        if (top <= 0L) return
        viewModelScope.launch {
            mutex.withLock {
                val first = rows.minOfOrNull { it.position } ?: return@withLock
                if (first <= 0L) return@withLock
                val snapshot = queueRepository.snapshot()
                val collected = mutableListOf<QueueWindowItem>()
                var end = first - 1
                while (end >= 0L && collected.size < QUEUE_CHUNK) {
                    val start = (end - QUEUE_CHUNK + 1).coerceAtLeast(0)
                    collected.addAll(0, queueRepository.range(snapshot, start, end).filter(::visible))
                    end = start - 1
                }
                if (collected.isEmpty()) return@withLock
                rows.addAll(0, collected.map(::newRow))
                while (rows.size > QUEUE_WINDOW_ROWS) rows.removeAt(rows.size - 1)
            }
        }
    }

    fun loadNewer() {
        if (rows.isEmpty()) return
        viewModelScope.launch {
            mutex.withLock {
                val last = rows.maxOfOrNull { it.position } ?: return@withLock
                val snapshot = queueRepository.snapshot()
                if (last >= snapshot.size - 1) return@withLock
                val collected = mutableListOf<QueueWindowItem>()
                var start = last + 1
                while (start < snapshot.size && collected.size < QUEUE_CHUNK) {
                    val to = (start + QUEUE_CHUNK - 1).coerceAtMost(snapshot.size - 1)
                    collected.addAll(queueRepository.range(snapshot, start, to).filter(::visible))
                    start = to + 1
                }
                if (collected.isEmpty()) return@withLock
                rows.addAll(collected.map(::newRow))
                while (rows.size > QUEUE_WINDOW_ROWS) rows.removeAt(0)
            }
        }
    }

    fun reorder(
        fromIndex: Int,
        toIndex: Int,
    ) {
        if (fromIndex == toIndex) return
        if (fromIndex !in rows.indices || toIndex !in rows.indices) return
        if (rows[fromIndex].upNext != rows[toIndex].upNext) return
        rows.add(toIndex, rows.removeAt(fromIndex))
    }

    fun play(position: Long) {
        viewModelScope.launch { playbackController.playAt(position) }
    }

    fun move(
        from: Long,
        to: Long,
    ): Boolean {
        if (from == to) return false
        if (reorderPending) return false
        reorderPending = true
        viewModelScope.launch {
            try {
                playbackController.move(from, to)
                mutex.withLock { reconcileLocked() }
            } finally {
                reorderPending = false
            }
        }
        return true
    }

    fun remove(position: Long) {
        viewModelScope.launch {
            mutex.withLock {
                val index = rows.indexOfFirst { it.position == position }
                if (index >= 0) rows.removeAt(index)
                playbackController.removeAt(position)
                reconcileLocked()
            }
        }
    }

    fun undo() {
        viewModelScope.launch {
            playbackController.undo()
            mutex.withLock { reconcileLocked() }
        }
    }
}

@Composable
fun QueueRoute(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    open: Boolean = true,
    viewModel: QueueViewModel = koinViewModel(),
    controller: PlaybackController = koinInject(),
    sourceRepository: SourceRepository = koinInject(),
) {
    val playback by controller.state.collectAsStateWithLifecycle()
    val castSession = controller.castSession
    val speaker = playback.speakerName
    if (speaker != null && castSession != null) {
        val activeQueue by castSession.queue.collectAsStateWithLifecycle()
        CastQueueScreen(
            items = castSession.queueItems,
            speaker = speaker,
            activeItemId = activeQueue?.currentItem?.queueItemId?.takeIf { playback.position != null },
            coverArt = castSession::artwork,
            onPlay = controller::playCastItem,
            onBack = onBack,
            modifier = modifier,
        )
        return
    }
    val titleResources = LocalResources.current
    val queueContext = playback.context
    // The item's album keeps the header stable while the async name lookup runs, so it does not
    // flash the fallback when tapping between context and manually queued tracks.
    val fallbackTitle = playback.item?.album?.takeIf { it.isNotBlank() } ?: stringResource(R.string.queue_next_from_here)
    val generated = playback.generated
    val sourceTitle = remember(queueContext, generated) { mutableStateOf(SourceHeading(fallbackTitle)) }
    LaunchedEffect(queueContext, generated, titleResources) {
        sourceTitle.value =
            controller.sourceHeading(queueContext, titleResources, generated)?.takeIf { it.title.isNotBlank() }
                ?: SourceHeading(fallbackTitle)
    }
    LaunchedEffect(playback.shuffle, open) { if (open) viewModel.open() }
    LaunchedEffect(playback.layout) { if (open) viewModel.reconcile() }
    val offline by sourceRepository.offline.collectAsStateWithLifecycle()
    var saveOpening by remember { mutableIntStateOf(0) }
    var savingQueue by remember { mutableStateOf(false) }
    QueueScreen(
        canSaveAsPlaylist = !offline && viewModel.rows.isNotEmpty(),
        onSaveAsPlaylist = {
            saveOpening++
            savingQueue = true
        },
        rows = viewModel.rows,
        ready = viewModel.ready,
        initialIndex = viewModel.initialIndex,
        generation = viewModel.generation,
        currentPosition = playback.position,
        currentSongId = playback.item?.id,
        shuffle = playback.shuffle,
        contextTitle = sourceTitle.value.title,
        contextSimilar = sourceTitle.value.similar,
        onClearUpNext = controller::clearUpNext,
        canClearUpcoming = playback.canClearUpcoming,
        onClearUpcoming = controller::clearUpcoming,
        coverArt = sourceRepository::coverArt,
        onBack = onBack,
        onPlay = viewModel::play,
        onRemove = viewModel::remove,
        onReorder = viewModel::reorder,
        onMove = viewModel::move,
        onLoadOlder = viewModel::loadOlder,
        onLoadNewer = viewModel::loadNewer,
        onUndo = viewModel::undo,
        modifier = modifier,
    )
    if (savingQueue) SaveQueueRoute(key = saveOpening, onDismiss = { savingQueue = false })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CastQueueScreen(
    items: Flow<PagingData<CastQueueItem>>,
    speaker: String,
    activeItemId: String?,
    coverArt: (CastQueueItem) -> CoverArtRef?,
    onPlay: (String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val queue = items.collectAsLazyPagingItems()
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { QueueHeading(stringResource(R.string.cast_playing_on, speaker)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.navigation_back))
                    }
                },
            )
        },
    ) { padding ->
        when {
            queue.itemCount == 0 && queue.loadState.refresh is androidx.paging.LoadState.Loading -> {
                LoadingState(Modifier.padding(padding))
            }

            queue.itemCount == 0 && queue.loadState.refresh is androidx.paging.LoadState.NotLoading -> {
                EmptyState(stringResource(R.string.cast_speaker_queue_empty), Modifier.padding(padding))
            }

            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(padding),
                    contentPadding = PaddingValues(bottom = 16.dp),
                ) {
                    items(queue.itemCount, key = queue.itemKey { it.queueItemId }) { index ->
                        val item = queue[index] ?: return@items
                        TrackRow(
                            title = item.title,
                            artist = item.artists.joinToString(", "),
                            artwork = { coverArt(item) },
                            artworkLabel = item.album ?: item.title,
                            isPlaying = item.queueItemId == activeItemId,
                            modifier = Modifier.clickable { onPlay(item.queueItemId) },
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QueueScreen(
    rows: List<QueueRow>,
    ready: Boolean,
    currentPosition: Long?,
    currentSongId: String?,
    coverArt: (String?, Boolean) -> CoverArtRef?,
    onBack: () -> Unit,
    onPlay: (Long) -> Unit,
    onRemove: (Long) -> Unit,
    onReorder: (Int, Int) -> Unit,
    onMove: (Long, Long) -> Boolean,
    onLoadOlder: () -> Unit,
    onLoadNewer: () -> Unit,
    onUndo: () -> Unit,
    modifier: Modifier = Modifier,
    initialIndex: Int = 0,
    generation: Int = 0,
    shuffle: Boolean = false,
    contextTitle: String? = null,
    contextSimilar: Boolean = false,
    onClearUpNext: () -> Unit = {},
    canClearUpcoming: Boolean = false,
    onClearUpcoming: suspend () -> Boolean = { false },
    canSaveAsPlaylist: Boolean = false,
    onSaveAsPlaylist: () -> Unit = {},
) {
    val listState = rememberLazyListState()
    val fill = rememberViewportFill(listState)
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var dragId by remember { mutableStateOf<Long?>(null) }
    val undoLabel = stringResource(R.string.undo)
    val queueReordered = stringResource(R.string.queue_reordered)
    val queueRemoved = stringResource(R.string.queue_removed)
    val queueCleared = stringResource(R.string.queue_up_next_cleared)
    val upcomingCleared = stringResource(R.string.queue_upcoming_cleared)
    var showOptions by remember { mutableStateOf(false) }

    // One reorder state per run of rows: sh.calvin.reorderable only targets keys registered with
    // the state that started the drag, so a drag can never reach a row in another run. The context
    // sits on both sides of the up-next block, and splitting it there stops a context drag crossing
    // the block (which would move a track over the queued songs and relocate the anchor).
    // scrollThreshold 0 disables auto-scroll: the library keeps scrolling past a run's last valid
    // target with nowhere to drop, and the dragged item can be left off-screen. Scroll to where
    // you want to drop first, then drag.
    val upNextReorder =
        rememberReorderableLazyListState(listState, scrollThreshold = 0.dp) { from, to ->
            onReorder(rows.rowIndexOf(from.key), rows.rowIndexOf(to.key))
        }
    val contextBeforeReorder =
        rememberReorderableLazyListState(listState, scrollThreshold = 0.dp) { from, to ->
            onReorder(rows.rowIndexOf(from.key), rows.rowIndexOf(to.key))
        }
    val contextAfterReorder =
        rememberReorderableLazyListState(listState, scrollThreshold = 0.dp) { from, to ->
            onReorder(rows.rowIndexOf(from.key), rows.rowIndexOf(to.key))
        }

    LaunchedEffect(listState, ready, generation) {
        if (!ready) return@LaunchedEffect
        if (initialIndex > 0) listState.scrollToItem(initialIndex.coerceAtMost((rows.size - 1).coerceAtLeast(0)))
        snapshotFlow {
            val info = listState.layoutInfo
            val first = info.visibleItemsInfo.firstOrNull { it.key is Long }?.let { rows.rowIndexOf(it.key) } ?: -1
            val last = info.visibleItemsInfo.lastOrNull { it.key is Long }?.let { rows.rowIndexOf(it.key) } ?: -1
            first to last
        }.collect { (first, last) ->
            if (first in 0..LOAD_THRESHOLD) onLoadOlder()
            if (last >= 0 && last >= rows.size - 1 - LOAD_THRESHOLD) onLoadNewer()
        }
    }

    val showUndo: (String) -> Unit = { message ->
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            val result = snackbarHostState.showSnackbar(message, actionLabel = undoLabel, duration = SnackbarDuration.Short)
            if (result == SnackbarResult.ActionPerformed) onUndo()
        }
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = {
                    val subtitle =
                        contextTitle?.takeIf { it.isNotBlank() }?.let {
                            if (contextSimilar) it else stringResource(R.string.queue_playing_from, it)
                        }
                    QueueHeading(subtitle)
                },
                actions = {
                    if (canClearUpcoming || rows.any { it.upNext } || canSaveAsPlaylist) {
                        Box {
                            IconButton(onClick = { showOptions = true }) {
                                Icon(Icons.Rounded.MoreVert, contentDescription = stringResource(R.string.queue_options))
                            }
                            DropdownMenu(expanded = showOptions, onDismissRequest = { showOptions = false }) {
                                if (canClearUpcoming) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.queue_clear_upcoming)) },
                                        onClick = {
                                            showOptions = false
                                            scope.launch {
                                                if (onClearUpcoming()) showUndo(upcomingCleared)
                                            }
                                        },
                                    )
                                }
                                if (rows.any { it.upNext }) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.queue_clear_up_next)) },
                                        onClick = {
                                            showOptions = false
                                            onClearUpNext()
                                            showUndo(queueCleared)
                                        },
                                    )
                                }
                                if (canSaveAsPlaylist) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.save_queue_as_playlist)) },
                                        onClick = {
                                            showOptions = false
                                            onSaveAsPlaylist()
                                        },
                                    )
                                }
                            }
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.navigation_back))
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        when {
            !ready -> {
                LoadingState(Modifier.padding(padding))
            }

            rows.isEmpty() -> {
                EmptyState(stringResource(R.string.queue_empty), Modifier.padding(padding))
            }

            else -> {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.padding(padding).fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 16.dp),
                ) {
                    val blockFirst = rows.indexOfFirst { it.upNext }
                    rows.forEachIndexed { index, row ->
                        val enabled = row.upNext || !shuffle
                        val section =
                            when {
                                row.upNext -> upNextReorder
                                blockFirst < 0 || index < blockFirst -> contextBeforeReorder
                                else -> contextAfterReorder
                            }
                        item(key = row.id) {
                            ReorderableItem(
                                state = section,
                                key = row.id,
                                enabled = enabled,
                                animateItemModifier =
                                    Modifier.animateItem(
                                        fadeInSpec = tween(150),
                                        fadeOutSpec = tween(150),
                                        placementSpec = tween(200),
                                    ),
                            ) { isDragging ->
                                val remove = {
                                    onRemove(row.position)
                                    showUndo(queueRemoved)
                                }
                                QueueSwipeRow(
                                    dragging = isDragging,
                                    onRemove = remove,
                                    modifier = Modifier.testTag("queue-row-${row.id}"),
                                ) {
                                    QueueRowItem(
                                        row = row,
                                        isPlaying = row.isPlaying(currentPosition, currentSongId),
                                        floating = isDragging,
                                        coverArt = coverArt,
                                        dragHandle =
                                            if (!enabled) {
                                                null
                                            } else {
                                                Modifier.draggableHandle(
                                                    onDragStarted = { dragId = row.id },
                                                    onDragStopped = {
                                                        dragId?.let { id ->
                                                            rows.dropMoveFor(id)?.let { move ->
                                                                if (onMove(move.from, move.to)) showUndo(queueReordered)
                                                            }
                                                        }
                                                        dragId = null
                                                    },
                                                )
                                            },
                                        onClick = { onPlay(row.position) },
                                        onRemove = remove,
                                    )
                                }
                            }
                        }
                    }
                    item(key = "fill") { Spacer(Modifier.height(fill)) }
                }
            }
        }
    }
}

@Composable
private fun QueueHeading(subtitle: String?) {
    Column {
        Text(stringResource(R.string.queue_title))
        if (subtitle != null) {
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun List<QueueRow>.rowIndexOf(key: Any?): Int {
    val id = key as? Long ?: return -1
    return indexOfFirst { it.id == id }
}

internal fun dropTarget(
    rows: List<QueueRow>,
    index: Int,
    from: Long,
): Long {
    val next = rows.getOrNull(index + 1)
    if (next != null) return next.position - if (next.position > from) 1 else 0
    val before = rows.getOrNull(index - 1)?.position ?: return from
    return (before - if (before > from) 1 else 0) + 1
}

internal data class QueueMove(
    val from: Long,
    val to: Long,
)

internal fun List<QueueRow>.dropMoveFor(draggedId: Long): QueueMove? {
    val index = indexOfFirst { it.id == draggedId }
    if (index < 0) return null
    val from = this[index].position
    val to = dropTarget(this, index, from)
    return if (to == from) null else QueueMove(from, to)
}

@Suppress("ModifierParameter")
@Composable
private fun QueueRowItem(
    row: QueueRow,
    isPlaying: Boolean,
    floating: Boolean,
    coverArt: (String?, Boolean) -> CoverArtRef?,
    dragHandle: Modifier?,
    onClick: () -> Unit,
    onRemove: () -> Unit,
) {
    SongRow(
        song = row.song.song,
        coverArtId = row.song.coverArt,
        coverArt = coverArt,
        isPlaying = isPlaying,
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onRemove) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = stringResource(R.string.queue_remove),
                        modifier = Modifier.size(20.dp),
                    )
                }
                if (dragHandle != null) {
                    Box(modifier = Modifier.size(40.dp).then(dragHandle), contentAlignment = Alignment.Center) {
                        Icon(imageVector = Icons.Rounded.DragHandle, contentDescription = stringResource(R.string.queue_reorder))
                    }
                }
            }
        },
        modifier =
            Modifier
                .background(
                    if (floating) {
                        MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.95f)
                    } else {
                        Color.Transparent
                    },
                ).clickable(onClick = onClick),
    )
}
