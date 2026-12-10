package com.subtracks.ui.discover

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.subtracks.data.model.CoverArtRef
import com.subtracks.data.wrapped.StorySlide
import com.subtracks.data.wrapped.WrappedPlay
import com.subtracks.ui.components.imageRequest

internal fun wrappedGenreAlbumIds(
    plays: List<WrappedPlay>,
    genre: String?,
): List<String> {
    if (genre == null) return emptyList()
    return plays
        .asSequence()
        .filter { it.genre == genre }
        .mapNotNull { it.albumId }
        .groupingBy { it }
        .eachCount()
        .entries
        .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
        .take(10)
        .map { it.key }
}

@Composable
internal fun WrappedStoryBackdrop(
    year: Int,
    slide: StorySlide,
    content: WrappedContent?,
) {
    Box(
        Modifier
            .fillMaxSize()
            .clipToBounds()
            .background(Brush.linearGradient(wrappedGradient(year)))
            .background(Color.Black.copy(alpha = 0.32f)),
    ) {
        if (content == null) return@Box
        val recap = content.recap
        when (slide) {
            StorySlide.Track -> {
                recap.topTracks.firstOrNull()?.let { StoryHero(content.tracks[it.id]) }
            }

            StorySlide.Artist -> {
                recap.topArtists.firstOrNull()?.let { StoryHero(content.artists[it.id]) }
            }

            StorySlide.Album -> {
                recap.topAlbums.firstOrNull()?.let { StoryHero(content.albums[it.id]) }
            }

            StorySlide.Intro, StorySlide.Minutes, StorySlide.Genre, StorySlide.Discoveries, StorySlide.Closing -> {
                val yearCovers = recap.topAlbums.mapNotNull { content.albums[it.id] }.distinctBy { it.cacheKey }
                val genreCovers = content.storyGenreAlbums.distinctBy { it.cacheKey }
                val covers =
                    when (slide) {
                        StorySlide.Genre -> genreCovers.takeIf { it.size >= 3 } ?: yearCovers
                        StorySlide.Discoveries -> yearCovers.asReversed()
                        else -> yearCovers
                    }
                if (covers.isNotEmpty()) StoryCoverMosaic(covers)
            }
        }
    }
}

@Composable
private fun StoryHero(art: CoverArtRef?) {
    if (art == null) return
    StoryBackdropImage(art, Modifier.fillMaxSize().blur(36.dp), darkness = 0.7f)
}

@Composable
private fun StoryCoverMosaic(covers: List<CoverArtRef>) {
    Column(
        Modifier
            .fillMaxSize()
            .graphicsLayer {
                rotationZ = -12f
                scaleX = 1.25f
                scaleY = 1.25f
                alpha = 0.55f
            },
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        repeat(5) { row ->
            Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                repeat(3) { column ->
                    val cover = covers[(row * 3 + column) % covers.size]
                    StoryBackdropImage(
                        cover,
                        Modifier.weight(1f).fillMaxSize().clip(RoundedCornerShape(8.dp)),
                        darkness = 0.55f,
                    )
                }
            }
        }
    }
}

@Composable
private fun StoryBackdropImage(
    art: CoverArtRef,
    modifier: Modifier,
    darkness: Float,
) {
    val context = LocalContext.current
    AsyncImage(
        model = remember(art.cacheKey) { imageRequest(context, art, crossfade = false) },
        contentDescription = null,
        modifier = modifier,
        contentScale = ContentScale.Crop,
        colorFilter = ColorFilter.tint(Color.Black.copy(alpha = darkness), BlendMode.SrcAtop),
    )
}
