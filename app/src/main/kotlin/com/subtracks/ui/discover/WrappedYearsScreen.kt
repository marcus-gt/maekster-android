package com.subtracks.ui.discover

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.subtracks.R
import com.subtracks.data.wrapped.WrappedPeriod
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
                WrappedYearTile(stringResource(R.string.wrapped_all_time), wrappedGradient(null)) {
                    onPeriod(WrappedPeriod.AllTime)
                }
            }
            items(wrappedYears(firstYear, today).toList(), key = { it }) { year ->
                Box {
                    WrappedYearTile(year.toString(), wrappedGradient(year)) {
                        onPeriod(WrappedPeriod.Year(year))
                    }
                    if (wrappedStoryAvailable(year, today)) {
                        IconButton(
                            onClick = { onStory(year) },
                            modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp),
                        ) {
                            Icon(
                                Icons.Rounded.PlayCircleFilled,
                                contentDescription = stringResource(R.string.wrapped_play_story, year.toString()),
                                tint = Color.White,
                            )
                        }
                    }
                }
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
    label: String,
    colors: List<Color>,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier.aspectRatio(1f),
    ) {
        Box(Modifier.background(Brush.linearGradient(colors)).padding(16.dp), contentAlignment = Alignment.BottomStart) {
            Text(
                label,
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = Color.White,
            )
        }
    }
}
