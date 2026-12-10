package com.subtracks.ui.discover

import android.content.ActivityNotFoundException
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import com.subtracks.R
import com.subtracks.data.model.CoverArtRef
import com.subtracks.data.repo.DownloadRepository
import com.subtracks.data.repo.SourceRepository
import com.subtracks.data.wrapped.StorySlide
import com.subtracks.data.wrapped.WrappedRank
import com.subtracks.data.wrapped.WrappedRecap
import com.subtracks.playback.WrappedPreviewPlayer
import com.subtracks.playback.WrappedPreviewState
import com.subtracks.ui.components.CoverArt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import java.io.IOException

@Composable
internal fun WrappedStoryRoute(
    year: Int,
    onClose: () -> Unit,
    viewModel: WrappedViewModel = koinViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val appContext = context.applicationContext
    val scope = rememberCoroutineScope()
    var sharing by remember { mutableStateOf(false) }
    val sources = koinInject<SourceRepository>()
    val downloads = koinInject<DownloadRepository>()
    val http = koinInject<OkHttpClient>()
    val audio =
        remember(appContext, sources, downloads, http) {
            WrappedPreviewPlayer(appContext, http) { preview ->
                if (sources.activeSource.value != preview.sourceId) {
                    null
                } else {
                    downloads
                        .states()
                        .value[preview.songId]
                        ?.takeIf { it.sourceId == preview.sourceId }
                        ?.let { downloads.localUri(it.songId) }
                        ?: sources.streamUri(preview.songId, preview.durationMs, sources.quality.value)
                }
            }
        }
    DisposableEffect(audio) {
        onDispose(audio::close)
    }
    WrappedStoryScreen(
        year,
        state,
        onClose,
        viewModel::refresh,
        audio::update,
        sharing = sharing,
        onShare = { recap ->
            if (!sharing) {
                sharing = true
                scope.launch {
                    try {
                        val chooser = withContext(Dispatchers.IO) { createWrappedShareIntent(appContext, year, recap) }
                        context.startActivity(chooser)
                    } catch (_: IOException) {
                        Toast.makeText(context, R.string.wrapped_share_failed, Toast.LENGTH_SHORT).show()
                    } catch (_: ActivityNotFoundException) {
                        Toast.makeText(context, R.string.wrapped_share_failed, Toast.LENGTH_SHORT).show()
                    } finally {
                        sharing = false
                    }
                }
            }
        },
    )
}

@Composable
internal fun WrappedStoryScreen(
    year: Int,
    state: WrappedUiState,
    onClose: () -> Unit,
    onRetry: () -> Unit,
    onPreviewChanged: (WrappedPreviewState) -> Unit = {},
    sharing: Boolean = false,
    onShare: (WrappedRecap) -> Unit = {},
) {
    val content = state.content
    val pager = rememberPagerState { StorySlide.entries.size }
    val scope = rememberCoroutineScope()
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val ready = !state.loading && !state.failed && content != null && content.recap.playCount > 0
    val page = pager.settledPage
    var held by remember { mutableStateOf(false) }
    var muted by rememberSaveable { mutableStateOf(false) }
    var elapsedNanos by remember(year, page) { mutableLongStateOf(0L) }
    val foreground = lifecycleState == Lifecycle.State.RESUMED
    val running = ready && foreground && !held && !pager.isScrollInProgress
    val previews = content?.previews.orEmpty()
    val preview = if (ready) previews[StorySlide.entries[page]] else null
    val nextPreview = if (ready) StorySlide.entries.getOrNull(page + 1)?.let(previews::get) else null
    val audioPlaying = ready && foreground && (!held || pager.isScrollInProgress)
    val previewState = WrappedPreviewState(preview, foreground, audioPlaying, muted, nextPreview)
    SideEffect { onPreviewChanged(previewState) }
    LaunchedEffect(year, page, running) {
        if (running && page < StorySlide.entries.lastIndex) {
            var previousFrame = withFrameNanos { it }
            while (elapsedNanos < STORY_SLIDE_DURATION_NANOS) {
                val frame = withFrameNanos { it }
                elapsedNanos += frame - previousFrame
                previousFrame = frame
            }
            scope.launch { pager.animateScrollToPage(page + 1) }
        }
    }
    Box(Modifier.fillMaxSize()) {
        WrappedStoryBackdrop(year, StorySlide.entries[page], content.takeIf { ready })
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (ready) {
                    val position = stringResource(R.string.wrapped_story_progress, pager.currentPage + 1, StorySlide.entries.size)
                    Row(
                        Modifier.weight(1f).semantics { stateDescription = position },
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        StorySlide.entries.forEachIndexed { index, _ ->
                            Box(
                                Modifier
                                    .weight(1f)
                                    .height(4.dp)
                                    .clip(CircleShape)
                                    .background(Color.White.copy(alpha = 0.3f))
                                    .drawBehind {
                                        val fraction =
                                            when {
                                                index < page || page == StorySlide.entries.lastIndex -> 1f
                                                index == page -> (elapsedNanos.toFloat() / STORY_SLIDE_DURATION_NANOS).coerceAtMost(1f)
                                                else -> 0f
                                            }
                                        drawRect(Color.White, size = Size(size.width * fraction, size.height))
                                    },
                            )
                        }
                    }
                } else {
                    Box(Modifier.weight(1f))
                }
                if (ready && previews.isNotEmpty()) {
                    IconButton(onClick = { muted = !muted }) {
                        Icon(
                            if (muted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                            stringResource(if (muted) R.string.wrapped_unmute_story else R.string.wrapped_mute_story),
                            tint = Color.White,
                        )
                    }
                }
                IconButton(onClick = onClose) {
                    Icon(Icons.Rounded.Close, stringResource(R.string.wrapped_close_story), tint = Color.White)
                }
            }

            when {
                state.loading -> {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = Color.White)
                    }
                }

                state.failed || content == null || content.recap.playCount == 0 -> {
                    Column(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterHorizontally) {
                        StoryText(stringResource(if (state.failed) R.string.wrapped_failed else R.string.wrapped_empty))
                        if (state.failed) {
                            TextButton(onClick = onRetry) { StoryText(stringResource(R.string.wrapped_retry)) }
                        }
                    }
                }

                else -> {
                    HorizontalPager(
                        state = pager,
                        modifier =
                            Modifier.weight(1f).pointerInput(Unit) {
                                awaitEachGesture {
                                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                    held = true
                                    try {
                                        do {
                                            val event = awaitPointerEvent(PointerEventPass.Initial)
                                        } while (event.changes.any { it.pressed })
                                    } finally {
                                        held = false
                                    }
                                }
                            },
                    ) { index ->
                        val slide = StorySlide.entries[index]
                        val spread = slide == StorySlide.Genre || slide == StorySlide.Discoveries || slide == StorySlide.Closing
                        BoxWithConstraints(Modifier.fillMaxSize()) {
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .verticalScroll(rememberScrollState())
                                    .heightIn(min = maxHeight)
                                    .padding(vertical = 24.dp),
                                verticalArrangement =
                                    if (spread) {
                                        Arrangement.SpaceBetween
                                    } else {
                                        Arrangement.spacedBy(12.dp, Alignment.CenterVertically)
                                    },
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                StoryPage(slide, year, content, active = index == page)
                                if (slide == StorySlide.Closing) {
                                    StoryShareAction(sharing) { onShare(content.recap) }
                                } else if (slide == StorySlide.Genre || slide == StorySlide.Discoveries) {
                                    StoryFooter(year)
                                }
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(
                            enabled = pager.currentPage > 0,
                            onClick = { scope.launch { pager.animateScrollToPage(pager.currentPage - 1) } },
                        ) {
                            Text(
                                stringResource(R.string.wrapped_previous_slide),
                                color = Color.White.copy(alpha = if (pager.currentPage > 0) 1f else 0.45f),
                            )
                        }
                        TextButton(onClick = {
                            if (pager.currentPage == StorySlide.entries.lastIndex) {
                                onClose()
                            } else {
                                scope.launch { pager.animateScrollToPage(pager.currentPage + 1) }
                            }
                        }) {
                            StoryText(
                                stringResource(
                                    if (pager.currentPage ==
                                        StorySlide.entries.lastIndex
                                    ) {
                                        R.string.info_close
                                    } else {
                                        R.string.wrapped_next_slide
                                    },
                                ),
                            )
                        }
                    }
                }
            }
        }
    }
}

private const val STORY_SLIDE_DURATION_NANOS = 10_000_000_000L

@Composable
private fun StoryPage(
    slide: StorySlide,
    year: Int,
    content: WrappedContent,
    active: Boolean,
) {
    val recap = content.recap
    when (slide) {
        StorySlide.Intro -> {
            Icon(painterResource(R.drawable.ic_maekster_mark), null, Modifier.size(84.dp), tint = Color.White)
            StoryHeadline(stringResource(R.string.wrapped_story_title, year.toString()))
        }

        StorySlide.Minutes -> {
            StoryMinutes(recap, active)
        }

        StorySlide.Track -> {
            StoryRanking(R.string.wrapped_top_tracks, recap.topTracks, content.tracks)
        }

        StorySlide.Artist -> {
            StoryRanking(R.string.wrapped_top_artists, recap.topArtists, content.artists)
        }

        StorySlide.Album -> {
            StoryRanking(R.string.wrapped_top_albums, recap.topAlbums, content.albums)
        }

        StorySlide.Genre -> {
            StoryGenre(recap)
        }

        StorySlide.Discoveries -> {
            StoryDiscoveries(recap, active)
        }

        StorySlide.Closing -> {
            StoryClosing(year, recap)
        }
    }
}

@Composable
private fun StoryHeadline(text: String) {
    Text(
        text,
        Modifier.semantics { heading() },
        color = Color.White,
        style = MaterialTheme.typography.displaySmall,
        fontWeight = FontWeight.Black,
        textAlign = TextAlign.Center,
    )
}

@Composable
private fun StoryRanking(
    title: Int,
    ranks: List<WrappedRank>,
    art: Map<String, CoverArtRef?>,
) {
    StoryLabel(title)
    val leader = ranks.firstOrNull()
    if (leader == null) {
        StoryText(stringResource(R.string.wrapped_no_ranking))
        return
    }

    val shape = if (title == R.string.wrapped_top_artists) CircleShape else RoundedCornerShape(16.dp)
    CoverArt(art[leader.id], leader.title, Modifier.size(168.dp).clip(shape))
    StoryHeadline(leader.title)
    if (title != R.string.wrapped_top_artists) StoryText(leader.artistName)

    ranks.drop(1).take(4).forEachIndexed { index, rank ->
        Row(
            Modifier.widthIn(max = 360.dp).fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StoryText(stringResource(R.string.wrapped_artist_timeline_rank, index + 2))
            CoverArt(art[rank.id], rank.title, Modifier.size(32.dp).clip(shape))
            Text(rank.title, Modifier.weight(1f), color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
            StoryText(pluralStringResource(R.plurals.wrapped_plays, rank.playCount, rank.playCount))
        }
    }
}

@Composable
private fun StoryFooter(year: Int) {
    Row(
        Modifier.padding(top = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_maekster_mark), null, Modifier.size(26.dp, 16.dp), tint = Color.White)
        Text(
            stringResource(R.string.wrapped_story_footer, year.toString()),
            color = Color.White.copy(alpha = 0.8f),
            style = MaterialTheme.typography.labelLarge,
        )
    }
}

@Composable
private fun StoryShareAction(
    sharing: Boolean,
    onShare: () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().padding(top = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            stringResource(R.string.wrapped_story_thanks),
            color = Color.White.copy(alpha = 0.8f),
            textAlign = TextAlign.Center,
        )
        Button(
            onClick = onShare,
            modifier = Modifier.fillMaxWidth(),
            enabled = !sharing,
            colors = ButtonDefaults.buttonColors(containerColor = Color.White.copy(alpha = 0.2f), contentColor = Color.White),
        ) {
            Icon(Icons.Rounded.Share, null, Modifier.size(18.dp))
            Text(stringResource(R.string.wrapped_share_story), Modifier.padding(start = 8.dp))
        }
    }
}

@Composable
private fun StoryText(text: String) {
    Text(text, color = Color.White, style = MaterialTheme.typography.bodyLarge)
}
