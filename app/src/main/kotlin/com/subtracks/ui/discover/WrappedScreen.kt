package com.subtracks.ui.discover

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.subtracks.R
import com.subtracks.data.model.CoverArtRef
import com.subtracks.data.wrapped.WrappedHistorySource
import com.subtracks.data.wrapped.WrappedPeriod
import com.subtracks.data.wrapped.WrappedRank
import com.subtracks.data.wrapped.WrappedRecap
import com.subtracks.ui.components.CoverArt
import com.subtracks.ui.library.SongListPlaybackActions
import org.koin.compose.viewmodel.koinViewModel
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle

@Composable
internal fun WrappedRoute(
    onBack: () -> Unit,
    onArtist: (String) -> Unit,
    onAlbum: (String) -> Unit,
    viewModel: WrappedViewModel = koinViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val startingRadio by viewModel.startingRadio.collectAsStateWithLifecycle()
    WrappedScreen(
        state,
        viewModel.today,
        onBack,
        viewModel::select,
        viewModel::refresh,
        startingRadio,
        viewModel::playRadio,
        onArtist = onArtist,
        onAlbum = onAlbum,
        onTopTracks = viewModel::playTopTracks,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WrappedScreen(
    state: WrappedUiState,
    today: LocalDate,
    onBack: () -> Unit,
    onPeriod: (WrappedPeriod) -> Unit,
    onRefresh: () -> Unit,
    startingRadio: Boolean = false,
    onRadio: () -> Unit = {},
    onArtist: (String) -> Unit = {},
    onAlbum: (String) -> Unit = {},
    onTopTracks: (startAt: String?, shuffled: Boolean) -> Unit = { _, _ -> },
) {
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        TopAppBar(
            title = { Text(stringResource(R.string.wrapped_title)) },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.navigation_back))
                }
            },
            actions = {
                IconButton(enabled = !state.loading, onClick = onRefresh) {
                    Icon(Icons.Rounded.Refresh, contentDescription = stringResource(R.string.wrapped_refresh))
                }
            },
        )
        PullToRefreshBox(isRefreshing = state.refreshing, onRefresh = onRefresh) {
            val content = state.content
            LazyColumn(
                modifier = Modifier.fillMaxSize().testTag("wrappedRecap"),
                contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                item { WrappedPeriodPicker(state.period, today, state.firstYear ?: today.year, onPeriod) }
                if (content != null) {
                    item {
                        Text(
                            stringResource(wrappedSourceLabel(content.source, content.fellBackToDevice)),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                when {
                    state.loading -> {
                        if (!state.refreshing) {
                            item {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                                    Text(stringResource(R.string.wrapped_loading))
                                }
                            }
                        }
                    }

                    state.failed -> {
                        item {
                            Column {
                                Text(stringResource(R.string.wrapped_failed), style = MaterialTheme.typography.titleMedium)
                                TextButton(onClick = onRefresh) { Text(stringResource(R.string.wrapped_retry)) }
                            }
                        }
                    }

                    content == null || content.recap.playCount == 0 -> {
                        item { Text(stringResource(R.string.wrapped_empty), style = MaterialTheme.typography.titleMedium) }
                    }

                    else -> {
                        item { WrappedInsights(content, state.period) }
                        if (content.recap.topArtists.isNotEmpty()) {
                            item { WrappedArtistShelf(content.recap.topArtists, content.artists, onArtist) }
                        }
                        if (content.recap.topTracks.isNotEmpty()) {
                            item {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    WrappedHeading(stringResource(R.string.wrapped_top_tracks))
                                    if (content.playableTrackIds.isNotEmpty()) {
                                        SongListPlaybackActions(
                                            onPlay = { onTopTracks(null, false) },
                                            onShuffle = { onTopTracks(null, true) },
                                        )
                                    }
                                }
                            }
                            items(content.recap.topTracks.size, key = { "track-${content.recap.topTracks[it].id}" }) { index ->
                                val rank = content.recap.topTracks[index]
                                WrappedTrackRow(
                                    index,
                                    rank,
                                    content.tracks[rank.id],
                                    Modifier.clickableInLibrary(rank.id in content.playableTrackIds) { onTopTracks(rank.id, false) },
                                )
                            }
                        }
                        if (content.recap.topAlbums.isNotEmpty()) {
                            item { WrappedHeading(stringResource(R.string.wrapped_top_albums)) }
                            items(content.recap.topAlbums.chunked(2)) { pair ->
                                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    for (rank in pair) {
                                        Column(
                                            Modifier
                                                .weight(1f)
                                                .clip(RoundedCornerShape(12.dp))
                                                .clickableInLibrary(rank.id in content.albums) { onAlbum(rank.id) },
                                            verticalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            CoverArt(
                                                content.albums[rank.id],
                                                rank.title,
                                                Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(12.dp)),
                                            )
                                            Text(
                                                rank.title,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                style = MaterialTheme.typography.titleSmall,
                                            )
                                            Text(
                                                pluralStringResource(R.plurals.wrapped_plays, rank.playCount, rank.playCount),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                    if (pair.size == 1) Box(Modifier.weight(1f))
                                }
                            }
                        }
                        if (content.radioPlayCounts.isNotEmpty()) {
                            item { WrappedRadioCard(content.recap, state.period, startingRadio, onRadio) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WrappedRadioCard(
    recap: WrappedRecap,
    period: WrappedPeriod,
    starting: Boolean,
    onPlay: () -> Unit,
) {
    val first = recap.first
    val last = recap.last
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(Brush.linearGradient(wrappedGradient(period.yearOrNull())))
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.wrapped_radio),
                Modifier.weight(1f),
                color = Color.White,
                style = MaterialTheme.typography.titleLarge,
            )
            FilledIconButton(enabled = !starting, onClick = onPlay) {
                if (starting) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                } else {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = stringResource(R.string.wrapped_radio_play))
                }
            }
        }
        if (first != null && last != null && first.trackId != last.trackId) {
            Text(
                stringResource(R.string.wrapped_radio_first_last, first.title, last.title),
                color = Color.White,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

internal fun wrappedSourceLabel(
    source: WrappedHistorySource,
    fellBackToDevice: Boolean,
): Int =
    when (source) {
        WrappedHistorySource.LISTENBRAINZ -> R.string.wrapped_source_listenbrainz
        WrappedHistorySource.LISTENBRAINZ_CACHE -> R.string.wrapped_source_cached
        WrappedHistorySource.DEVICE -> if (fellBackToDevice) R.string.wrapped_source_fallback else R.string.wrapped_source_device
    }

@Composable
private fun WrappedPeriodPicker(
    period: WrappedPeriod,
    today: LocalDate,
    firstYear: Int,
    onPeriod: (WrappedPeriod) -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val year = period.yearOrNull()
    val allTime = stringResource(R.string.wrapped_all_time)
    val locale = LocalConfiguration.current.locales[0]
    Column {
        Box {
            TextButton(onClick = { expanded = true }) {
                Text(
                    year?.toString() ?: allTime,
                    style = MaterialTheme.typography.headlineSmall,
                )
                Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = null)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                DropdownMenuItem(
                    text = { Text(allTime) },
                    onClick = {
                        expanded = false
                        onPeriod(WrappedPeriod.AllTime)
                    },
                )
                for (option in wrappedYears(firstYear, today)) {
                    DropdownMenuItem(
                        text = { Text(option.toString()) },
                        onClick = {
                            expanded = false
                            onPeriod(WrappedPeriod.Year(option))
                        },
                    )
                }
            }
        }
        if (year != null) {
            key(year) {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(wrappedPeriods(year, today)) { option ->
                        val label =
                            when (option) {
                                is WrappedPeriod.Month -> option.value.month.getDisplayName(TextStyle.SHORT_STANDALONE, locale)
                                else -> stringResource(R.string.wrapped_full_year)
                            }
                        FilterChip(selected = period == option, onClick = { onPeriod(option) }, label = { Text(label) })
                    }
                }
            }
        }
    }
}

private fun WrappedPeriod.yearOrNull(): Int? =
    when (this) {
        is WrappedPeriod.Year -> value
        is WrappedPeriod.Month -> value.year
        WrappedPeriod.AllTime -> null
    }

private val wrappedGradients =
    listOf(
        listOf(Color(0xFF693479), Color(0xFF202652)),
        listOf(Color(0xFF943B42), Color(0xFF452254)),
        listOf(Color(0xFF285481), Color(0xFF203857)),
        listOf(Color(0xFF306454), Color(0xFF242850)),
    )

internal fun wrappedGradient(year: Int?): List<Color> = wrappedGradients[(year ?: 0) % wrappedGradients.size]

@Composable
private fun WrappedInsights(
    content: WrappedContent,
    period: WrappedPeriod,
) {
    val playsChart = content.playsChart
    val artistTimeline = content.artistTimeline?.takeIf { it.artists.isNotEmpty() }
    val timelinePage = if (playsChart == null) 1 else 2
    val clockPage = if (artistTimeline == null) timelinePage else timelinePage + 1
    val mood = content.moodProfile
    val pager = rememberPagerState { clockPage + if (mood == null) 1 else 2 }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        HorizontalPager(
            state = pager,
            modifier = Modifier.testTag("wrappedInsights"),
            contentPadding = PaddingValues(end = 12.dp),
            pageSpacing = 8.dp,
            verticalAlignment = Alignment.Top,
        ) { page ->
            when {
                page == 0 -> WrappedSummary(content.recap, period, active = pager.settledPage == page)
                page == 1 && playsChart != null -> WrappedPlaysCard(playsChart, period)
                page == timelinePage && artistTimeline != null -> WrappedArtistTimelineCard(artistTimeline, period)
                page == clockPage -> ListeningClock(content.listeningClock)
                mood != null && artistTimeline != null -> WrappedMoodCard(mood, period, artistTimeline.buckets)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally)) {
            repeat(pager.pageCount) { index ->
                Box(
                    Modifier.size(6.dp).background(
                        if (pager.currentPage == index) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                        CircleShape,
                    ),
                )
            }
        }
    }
}

@Composable
private fun WrappedSummary(
    recap: WrappedRecap,
    period: WrappedPeriod,
    active: Boolean,
) {
    val colors = wrappedGradient(period.yearOrNull())
    Column(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 246.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(Brush.linearGradient(colors))
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        WrappedMinutesCounter(recap.listenedMs / 60_000, active)
        Text(
            stringResource(R.string.wrapped_minutes_listened),
            style = MaterialTheme.typography.titleMedium,
            color = Color.White,
        )
        HorizontalDivider(color = Color.White.copy(alpha = 0.25f))
        Text(
            stringResource(
                R.string.wrapped_summary_counts,
                pluralStringResource(R.plurals.wrapped_plays, recap.playCount, recap.playCount),
                pluralStringResource(R.plurals.wrapped_artists, recap.uniqueArtists, recap.uniqueArtists),
                pluralStringResource(R.plurals.wrapped_albums, recap.uniqueAlbums, recap.uniqueAlbums),
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = Color.White,
        )
        if (recap.streakDays > 0) {
            Text(
                pluralStringResource(R.plurals.wrapped_streak, recap.streakDays, recap.streakDays),
                style = MaterialTheme.typography.bodySmall,
                color = Color.White,
            )
        }
        recap.dominantGenre?.let {
            Text(stringResource(R.string.wrapped_top_genre, it), style = MaterialTheme.typography.bodySmall, color = Color.White)
        }
    }
}

@Composable
private fun ListeningClock(days: List<List<Int>>) {
    val peak = days.maxOfOrNull { it.maxOrNull() ?: 0 } ?: return
    if (peak == 0) return
    val peakDay = days.indexOfFirst { peak in it }
    val locale = LocalConfiguration.current.locales[0]
    val peakHour = LocalTime.of(days[peakDay].indexOf(peak), 0)
    val time = peakHour.format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale))
    val day = DayOfWeek.of(peakDay + 1).getDisplayName(TextStyle.FULL, locale)
    Surface(
        modifier = Modifier.fillMaxWidth().heightIn(min = 246.dp),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            WrappedHeading(stringResource(R.string.wrapped_listening_clock))
            Text(stringResource(R.string.wrapped_peak_hour, day, time), style = MaterialTheme.typography.bodySmall)
            for ((index, hours) in days.withIndex()) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        DayOfWeek.of(index + 1).getDisplayName(TextStyle.SHORT, locale),
                        modifier = Modifier.width(36.dp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelSmall,
                    )
                    for (count in hours) {
                        val color =
                            if (count == 0) {
                                MaterialTheme.colorScheme.surfaceVariant
                            } else {
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.30f + count.toFloat() / peak * 0.70f)
                            }
                        Box(Modifier.weight(1f).height(9.dp).background(color, RoundedCornerShape(2.dp)))
                    }
                }
            }
        }
    }
}

@Composable
private fun WrappedHeading(title: String) {
    Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
}

@Composable
private fun WrappedArtistShelf(
    ranks: List<WrappedRank>,
    art: Map<String, CoverArtRef?>,
    onArtist: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        WrappedHeading(stringResource(R.string.wrapped_top_artists))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(ranks, key = { it.id }) { rank ->
                Column(
                    Modifier
                        .width(116.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .clickableInLibrary(rank.id in art) { onArtist(rank.id) },
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    CoverArt(
                        art[rank.id],
                        rank.title,
                        Modifier.size(116.dp).clip(CircleShape),
                    )
                    Text(rank.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                    Text(
                        stringResource(R.string.wrapped_minutes, rank.durationMs / 60_000),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

private fun Modifier.clickableInLibrary(
    inLibrary: Boolean,
    onClick: () -> Unit,
): Modifier = if (inLibrary) clickable(onClick = onClick) else this

@Composable
private fun WrappedTrackRow(
    index: Int,
    rank: WrappedRank,
    art: CoverArtRef?,
    modifier: Modifier,
) {
    Row(
        Modifier.fillMaxWidth().then(modifier).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text((index + 1).toString(), style = MaterialTheme.typography.labelMedium)
        CoverArt(art, rank.title, Modifier.size(44.dp).clip(RoundedCornerShape(6.dp)))
        Column(Modifier.weight(1f)) {
            Text(rank.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
            Text(rank.artistName, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
        }
        Text(pluralStringResource(R.plurals.wrapped_plays, rank.playCount, rank.playCount), style = MaterialTheme.typography.bodySmall)
    }
}
