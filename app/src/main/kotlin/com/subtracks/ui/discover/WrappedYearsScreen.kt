package com.subtracks.ui.discover

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.PlayCircleFilled
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.subtracks.R
import com.subtracks.data.wrapped.WrappedPeriod
import com.subtracks.ui.components.SectionOpenArrow
import com.subtracks.ui.components.sectionOpenAction
import org.koin.compose.viewmodel.koinViewModel
import java.time.LocalDate
import java.time.Month

@Composable
internal fun WrappedYearsRoute(
    onBack: () -> Unit,
    onPeriod: (String) -> Unit,
    onStats: () -> Unit,
    onStory: (Int) -> Unit,
    viewModel: WrappedViewModel = koinViewModel(),
) {
    val today = viewModel.today
    val firstYear by viewModel.firstYear.collectAsStateWithLifecycle(initialValue = today.year)
    WrappedYearsScreen(firstYear, today, onBack, { onPeriod(it.toStringKey()) }, onStats, onStory)
}

internal fun wrappedStoryAvailable(
    year: Int,
    today: LocalDate,
): Boolean = year < today.year || (year == today.year && today >= LocalDate.of(year, Month.DECEMBER, 28))

@Composable
internal fun WrappedShelf(
    firstYear: Int,
    today: LocalDate,
    onOpenYears: () -> Unit,
    onPeriod: (WrappedPeriod) -> Unit,
    onStory: (Int) -> Unit,
) {
    val title = stringResource(R.string.wrapped_title)
    val years = wrappedYears(firstYear, today).take(9)
    Column {
        Row(
            Modifier
                .fillMaxWidth()
                .testTag("openWrappedYears")
                .sectionOpenAction(title, onOpenYears)
                .padding(horizontal = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            SectionOpenArrow()
        }
        LazyRow(
            modifier = Modifier.testTag("wrappedPeriods"),
            contentPadding = PaddingValues(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "all") {
                WrappedYearTile(null, today, onPeriod, onStory, Modifier.width(VIVID_TILE))
            }
            items(years, key = { it }) { year ->
                WrappedYearTile(year, today, onPeriod, onStory, Modifier.width(VIVID_TILE))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WrappedYearsScreen(
    firstYear: Int,
    today: LocalDate,
    onBack: () -> Unit,
    onPeriod: (WrappedPeriod) -> Unit,
    onStats: () -> Unit,
    onStory: (Int) -> Unit,
) {
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        TopAppBar(
            title = { Text(stringResource(R.string.wrapped_title)) },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.navigation_back))
                }
            },
        )
        LazyVerticalGrid(
            columns = GridCells.Adaptive(148.dp),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "all") {
                WrappedYearTile(null, today, onPeriod, onStory)
            }
            items(wrappedYears(firstYear, today).toList(), key = { it }) { year ->
                WrappedYearTile(year, today, onPeriod, onStory)
            }
            item(span = { GridItemSpan(maxLineSpan) }) {
                TextButton(onClick = onStats, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.wrapped_listening_stats))
                }
            }
        }
    }
}

@Composable
private fun WrappedYearTile(
    year: Int?,
    today: LocalDate,
    onPeriod: (WrappedPeriod) -> Unit,
    onStory: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val label = year?.toString() ?: stringResource(R.string.wrapped_all_time)
    val storyYear = year?.takeIf { wrappedStoryAvailable(it, today) }
    Box(modifier.aspectRatio(1f)) {
        Surface(
            onClick = { onPeriod(year?.let { WrappedPeriod.Year(it) } ?: WrappedPeriod.AllTime) },
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier.matchParentSize(),
        ) {
            Box(
                Modifier.background(Brush.linearGradient(wrappedGradient(year))),
                contentAlignment = Alignment.BottomStart,
            ) {
                Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = if (storyYear != null) 48.dp else 12.dp, bottom = 12.dp)) {
                    Text(
                        label,
                        style = MaterialTheme.typography.displaySmall,
                        autoSize = TextAutoSize.StepBased(minFontSize = 14.sp, maxFontSize = 36.sp),
                        fontWeight = FontWeight.Black,
                        color = Color.White,
                        maxLines = 1,
                    )
                    Text(
                        stringResource(R.string.wrapped_title),
                        style = MaterialTheme.typography.labelMedium,
                        autoSize = TextAutoSize.StepBased(minFontSize = 10.sp, maxFontSize = 12.sp),
                        color = Color.White.copy(alpha = 0.88f),
                        maxLines = 1,
                    )
                }
            }
        }
        if (storyYear != null) {
            IconButton(
                onClick = { onStory(storyYear) },
                modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp),
            ) {
                Icon(
                    Icons.Rounded.PlayCircleFilled,
                    contentDescription = stringResource(R.string.wrapped_play_story, label),
                    tint = Color.White,
                )
            }
        }
    }
}
