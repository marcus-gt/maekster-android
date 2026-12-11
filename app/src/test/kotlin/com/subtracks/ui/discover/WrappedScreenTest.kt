package com.subtracks.ui.discover

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasNoClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.ext.junit.runners.AndroidJUnit4
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.asImage
import coil3.test.FakeImageLoaderEngine
import com.github.takahirom.roborazzi.captureRoboImage
import com.subtracks.data.audiomuse.AudioMuseMoodScores
import com.subtracks.data.audiomuse.QueueBuilderMood
import com.subtracks.data.model.CoverArtRef
import com.subtracks.data.wrapped.StorySlide
import com.subtracks.data.wrapped.WrappedHistorySource
import com.subtracks.data.wrapped.WrappedMoodProfile
import com.subtracks.data.wrapped.WrappedMoodScore
import com.subtracks.data.wrapped.WrappedPeriod
import com.subtracks.data.wrapped.WrappedPlay
import com.subtracks.data.wrapped.WrappedPlaysChart
import com.subtracks.data.wrapped.aggregateWrapped
import com.subtracks.data.wrapped.wrappedArtistTimeline
import com.subtracks.data.wrapped.wrappedMoodProfile
import com.subtracks.playback.WrappedPreview
import com.subtracks.playback.WrappedPreviewState
import com.subtracks.ui.theme.MaeksterTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "en-rUS-w411dp-h891dp-xhdpi")
class WrappedScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val today = LocalDate.of(2026, 5, 12)
    private val month = WrappedPeriod.Month(YearMonth.from(today))

    @Test fun discoverOpensWrappedPeriodsAndStoriesDirectly() {
        val selected = mutableListOf<WrappedPeriod>()
        val stories = mutableListOf<Int>()
        var gridOpens = 0
        rule.setContent {
            MaeksterTheme {
                Surface {
                    DiscoverScreen(
                        state = DiscoverState(),
                        busy = false,
                        onShuffle = {},
                        onStation = {},
                        onOpenSettings = {},
                        wrappedContent = {
                            WrappedShelf(
                                firstYear = 2024,
                                today = today,
                                onOpenYears = { gridOpens++ },
                                onPeriod = { selected += it },
                                onStory = { stories += it },
                            )
                        },
                    )
                }
            }
        }

        rule.onNodeWithTag("openWrappedYears").performClick()
        rule.onNodeWithText("All Time").performClick()
        rule.onNodeWithText("2026").performClick()
        rule.onNodeWithContentDescription("Play 2026 Wrapped story").assertDoesNotExist()
        rule.onRoot().captureRoboImage("src/test/screenshots/wrapped_discover.png")
        rule.onNodeWithTag("wrappedPeriods").performScrollToNode(hasText("2024"))
        rule.onNodeWithContentDescription("Play 2024 Wrapped story").performClick()
        rule.onNodeWithText("2024").performClick()
        rule.onNodeWithText("2023").assertDoesNotExist()
        rule.runOnIdle {
            assertEquals(1, gridOpens)
            assertEquals(listOf(WrappedPeriod.AllTime, WrappedPeriod.Year(2026), WrappedPeriod.Year(2024)), selected)
            assertEquals(listOf(2024), stories)
        }
    }

    @Test fun discoverHidesTheWrappedShelfWhileOffline() {
        var offline by mutableStateOf(false)
        rule.setContent {
            MaeksterTheme {
                Surface {
                    DiscoverScreen(
                        state = DiscoverState(offline = offline),
                        busy = false,
                        onShuffle = {},
                        onStation = {},
                        onOpenSettings = {},
                        queueBuilderContent = { Spacer(Modifier.height(2_000.dp)) },
                        wrappedContent = { WrappedShelf(2024, today, {}, {}, {}) },
                    )
                }
            }
        }

        rule.onNodeWithTag("openWrappedYears").assertIsDisplayed()
        rule.runOnIdle { offline = true }
        rule.onNodeWithTag("openWrappedYears").assertDoesNotExist()
        rule.onNodeWithText("All Time").assertDoesNotExist()
        rule.runOnIdle { offline = false }
        rule.onNodeWithTag("openWrappedYears").assertIsDisplayed()
    }

    @Test fun yearIndexOpensHistoricalRecapsAndCurrentListeningStats() {
        val selected = mutableListOf<WrappedPeriod>()
        var statsOpened = false
        var storyYear: Int? = null
        rule.setContent {
            MaeksterTheme {
                WrappedYearsScreen(
                    firstYear = 2024,
                    today = today,
                    onBack = {},
                    onPeriod = { selected += it },
                    onStats = { statsOpened = true },
                    onStory = { storyYear = it },
                )
            }
        }

        rule.onNodeWithContentDescription("Play 2024 Wrapped story").performClick()
        rule.onNodeWithContentDescription("Play 2026 Wrapped story").assertDoesNotExist()
        rule.onNodeWithText("2027").assertDoesNotExist()
        rule.onNodeWithText("2023").assertDoesNotExist()
        rule.onRoot().captureRoboImage("src/test/screenshots/wrapped_years.png")
        rule.onNodeWithText("All Time").performClick()
        rule.onNodeWithText("2024").performClick()
        rule.onNodeWithText("View listening stats").performClick()
        rule.runOnIdle {
            assertEquals(listOf(WrappedPeriod.AllTime, WrappedPeriod.Year(2024)), selected)
            assertEquals(true, statsOpened)
            assertEquals(2024, storyYear)
        }
    }

    @Test fun recapOpensLibraryDetailsAndPlaysRankedTracks() {
        val year = WrappedPeriod.Year(today.year)
        val content =
            storyContent(year, diverse = true).copy(
                artists = mapOf("artist" to null),
                albums = mapOf("album" to null),
                tracks = mapOf("song" to null, "song1" to null, "song2" to null),
                playableTrackIds = listOf("song", "song1"),
            )
        val artists = mutableListOf<String>()
        val albums = mutableListOf<String>()
        val playback = mutableListOf<Pair<String?, Boolean>>()
        rule.setContent {
            MaeksterTheme {
                WrappedScreen(
                    WrappedUiState(year, loading = false, content = content),
                    today,
                    onBack = {},
                    onPeriod = {},
                    onRefresh = {},
                    onArtist = { artists += it },
                    onAlbum = { albums += it },
                    onTopTracks = { startAt, shuffled -> playback += startAt to shuffled },
                )
            }
        }

        val recap = rule.onNodeWithTag("wrappedRecap")
        recap.performScrollToNode(hasText("Top artists", ignoreCase = true))
        rule.onNode(hasText("Bill Evans") and hasText("4 min") and hasClickAction()).performClick()
        rule.onNode(hasText("Artist 1") and hasNoClickAction()).assertIsDisplayed()
        recap.performScrollToNode(hasText("Shuffle"))
        rule.onNodeWithText("Play").performClick()
        rule.onNodeWithText("Shuffle").performClick()
        recap.performScrollToNode(hasText("Song 1"))
        rule.onNode(hasText("Song 1") and hasClickAction()).performClick()
        recap.performScrollToNode(hasText("Song 2"))
        rule.onNode(hasText("Song 2") and hasNoClickAction()).assertIsDisplayed()
        recap.performScrollToNode(hasText("Everybody Digs Bill Evans") and hasClickAction())
        rule.onNode(hasText("Everybody Digs Bill Evans") and hasClickAction()).performClick()
        rule.runOnIdle {
            assertEquals(listOf("artist"), artists)
            assertEquals(listOf("album"), albums)
            assertEquals(listOf(null to false, null to true, "song1" to false), playback)
        }
    }

    @Test fun recapRadioButtonStartsPlayback() {
        val year = WrappedPeriod.Year(today.year)
        val content = storyContent(year).copy(sourceId = 1, radioPlayCounts = mapOf("song" to 1))
        var starts = 0
        rule.setContent {
            MaeksterTheme {
                WrappedScreen(
                    WrappedUiState(year, loading = false, content = content),
                    today,
                    onBack = {},
                    onPeriod = {},
                    onRefresh = {},
                    onRadio = { starts++ },
                )
            }
        }
        rule.onNodeWithTag("wrappedRecap").performScrollToNode(hasContentDescription("Play Wrapped Radio"))
        rule.onNodeWithContentDescription("Play Wrapped Radio").performClick()
        rule.runOnIdle { assertEquals(1, starts) }
    }

    @Test fun storyUnlocksOnDecember1ForTheCurrentYear() {
        val unlock = LocalDate.of(2026, 12, 1)
        assertEquals(true, wrappedStoryAvailable(2025, unlock.minusDays(1)))
        assertEquals(false, wrappedStoryAvailable(2026, unlock.minusDays(1)))
        assertEquals(true, wrappedStoryAvailable(2026, unlock))
        assertEquals(false, wrappedStoryAvailable(2027, unlock))
    }

    @Test fun storyPagesUseYearlyHistoryAndCanBeClosed() {
        val year = WrappedPeriod.Year(today.year)
        val content = storyContent(year, diverse = true)
        var chooser: Intent? = null
        var closed = false
        rule.mainClock.autoAdvance = false
        rule.setContent {
            MaeksterTheme {
                WrappedStoryScreen(
                    today.year,
                    WrappedUiState(year, loading = false, content = content),
                    onClose = { closed = true },
                    onRetry = {},
                    onShare = { recap ->
                        assertEquals(content.recap, recap)
                        chooser = createWrappedShareIntent(rule.activity, today.year, recap)
                    },
                )
            }
        }
        rule.onNodeWithText("2026 Wrapped").assertIsDisplayed()
        rule.onNodeWithText("Share Wrapped").assertDoesNotExist()
        rule.onNodeWithText("Next").performClick()
        rule.mainClock.advanceTimeBy(500)
        rule.onNodeWithText("Minutes listened", ignoreCase = true).assertIsDisplayed()
        rule.onNodeWithText("16").assertIsDisplayed()
        rule.onRoot().captureRoboImage("src/test/screenshots/wrapped_story_minutes_counting.png")
        rule.mainClock.advanceTimeBy(1_300)
        rule.onNodeWithText("16").assertIsDisplayed()
        rule.onRoot().captureRoboImage("src/test/screenshots/wrapped_story_minutes.png")
        rule.onNodeWithText("Previous").performClick()
        rule.mainClock.advanceTimeBy(1_000)
        rule.onNodeWithText("2026 Wrapped").assertIsDisplayed()
        listOf("Minutes listened", "Peace Piece", "Top artists", "Top albums", "Jazz", "Discoveries", "Your 2026 Wrapped")
            .forEach { title ->
                rule.onNodeWithText("Next").performClick()
                rule.mainClock.advanceTimeBy(if (title == "Discoveries") 500 else 1_000)
                rule.onNodeWithText(title, ignoreCase = true).assertIsDisplayed()
                when (title) {
                    "Jazz" -> {
                        rule.onNodeWithText("59% of tagged listening").assertIsDisplayed()
                        rule.onNodeWithText("Electronic").assertIsDisplayed()
                        rule.onNodeWithText("23%").assertIsDisplayed()
                        rule.onRoot().captureRoboImage("src/test/screenshots/wrapped_story_genre_stats.png")
                    }

                    "Discoveries" -> {
                        rule.onAllNodesWithText("0", useUnmergedTree = true).assertCountEquals(3)
                        rule.onNodeWithText("6 Different songs").assertIsDisplayed()
                        rule.onNodeWithText("6 Different artists").assertIsDisplayed()
                        rule.onNodeWithText("6 Different albums").assertIsDisplayed()
                        rule.onRoot().captureRoboImage("src/test/screenshots/wrapped_story_discoveries_counting.png")
                        rule.mainClock.advanceTimeBy(1_300)
                        rule.onAllNodesWithText("6", useUnmergedTree = true).assertCountEquals(3)
                        rule.onRoot().captureRoboImage("src/test/screenshots/wrapped_story_discoveries.png")
                    }
                }
            }
        rule.onNodeWithText("Artist 5").assertIsDisplayed()
        rule.onNodeWithText("Song 4").assertIsDisplayed()
        rule.onNodeWithText("16 min").assertIsDisplayed()
        rule.onNodeWithText("6").assertIsDisplayed()
        rule.onNodeWithText("Jazz").assertIsDisplayed()
        rule.onRoot().captureRoboImage("src/test/screenshots/wrapped_story_closing.png")
        rule.onNodeWithText("Share Wrapped").assertIsDisplayed().performClick()
        rule.runOnIdle {
            val share = requireNotNull(chooser)
            assertEquals(Intent.ACTION_CHOOSER, share.action)
            val send = requireNotNull(IntentCompat.getParcelableExtra(share, Intent.EXTRA_INTENT, Intent::class.java))
            assertEquals(Intent.ACTION_SEND, send.action)
            assertEquals("image/png", send.type)
            assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val uri = requireNotNull(IntentCompat.getParcelableExtra(send, Intent.EXTRA_STREAM, Uri::class.java))
            assertEquals("content", uri.scheme)
            assertEquals(uri, send.clipData?.getItemAt(0)?.uri)
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            rule.activity.contentResolver
                .openInputStream(uri)
                .use { BitmapFactory.decodeStream(it, null, options) }
            assertEquals("image/png", options.outMimeType)
            assertEquals(1080, options.outWidth)
            assertEquals(1920, options.outHeight)
        }
        rule.onNodeWithText("Close").performClick()
        rule.runOnIdle { assertEquals(true, closed) }
    }

    @OptIn(DelicateCoilApi::class)
    @Test
    fun storyLoadsDifferentArtForTheIntroAndGenreBackgrounds() {
        val year = WrappedPeriod.Year(today.year)
        val album = CoverArtRef("year-cover", "year-cover")
        val genre = List(3) { CoverArtRef("genre-cover-$it", "genre-cover-$it") }
        val content = storyContent(year).copy(albums = mapOf("album" to album), storyGenreAlbums = genre)
        val requests = ConcurrentHashMap.newKeySet<Any>()
        val image = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }.asImage()
        val engine =
            FakeImageLoaderEngine
                .Builder()
                .requestTransformer {
                    requests += it.data
                    it
                }.default(image)
                .build()
        SingletonImageLoader.reset()
        SingletonImageLoader.setUnsafe(ImageLoader.Builder(rule.activity).components { add(engine) }.build())
        try {
            rule.mainClock.autoAdvance = false
            rule.setContent {
                MaeksterTheme {
                    WrappedStoryScreen(
                        today.year,
                        WrappedUiState(year, loading = false, content = content),
                        onClose = {},
                        onRetry = {},
                    )
                }
            }
            rule.onNodeWithText("2026 Wrapped").assertIsDisplayed()
            rule.waitUntil(5_000) { album.url in requests }
            assertEquals(false, genre.any { it.url in requests })
            repeat(5) {
                rule.onNodeWithText("Next").performClick()
                rule.mainClock.advanceTimeBy(1_000)
            }
            rule.onNodeWithText("Jazz").assertIsDisplayed()
            rule.waitUntil(5_000) { genre.all { it.url in requests } }
            rule.onRoot().captureRoboImage("src/test/screenshots/wrapped_story_genre.png")
        } finally {
            SingletonImageLoader.reset()
        }
    }

    @Test fun discoveryCountersStayAtZeroBeforeTheirPageSettles() {
        val recap = storyContent(WrappedPeriod.Year(today.year), diverse = true).recap
        var active by mutableStateOf(false)
        rule.mainClock.autoAdvance = false
        rule.setContent { MaeksterTheme { StoryDiscoveries(recap, active) } }

        rule.onAllNodesWithText("0", useUnmergedTree = true).assertCountEquals(3)
        rule.onNodeWithText("6 Different songs").assertIsDisplayed()
        rule.runOnIdle { active = true }
        rule.mainClock.advanceTimeByFrame()
        rule.onAllNodesWithText("0", useUnmergedTree = true).assertCountEquals(3)
        rule.mainClock.advanceTimeBy(1_300)
        rule.onAllNodesWithText("6", useUnmergedTree = true).assertCountEquals(3)
    }

    @Test fun storyTimerPausesForTouchAndLifecycleAndResetsAfterNavigation() {
        val year = WrappedPeriod.Year(today.year)
        val introPreview = WrappedPreview(1, "intro", 240_000)
        val minutesPreview = WrappedPreview(1, "minutes", 210_000)
        val content = storyContent(year).copy(previews = mapOf(StorySlide.Intro to introPreview, StorySlide.Minutes to minutesPreview))
        var playback: WrappedPreviewState? = null
        var closed = false
        val owner =
            object : LifecycleOwner {
                override val lifecycle = LifecycleRegistry.createUnsafe(this)
            }
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                MaeksterTheme {
                    WrappedStoryScreen(
                        today.year,
                        WrappedUiState(year, loading = false, content = content),
                        onClose = { closed = true },
                        onRetry = {},
                        onPreviewChanged = { playback = it },
                    )
                }
            }
        }
        rule.mainClock.advanceTimeBy(6_000)
        rule.onNodeWithContentDescription("Mute story").performClick()
        rule.mainClock.advanceTimeBy(250)
        rule.runOnIdle {
            assertEquals(
                WrappedPreviewState(introPreview, foreground = true, playing = true, muted = true, nextPreview = minutesPreview),
                playback,
            )
        }
        val intro = rule.onNodeWithText("2026 Wrapped")
        intro.performTouchInput { down(center) }
        rule.mainClock.advanceTimeBy(12_000)
        intro.assertIsDisplayed()
        rule.runOnIdle { assertEquals(false, playback?.playing) }
        intro.performTouchInput { up() }

        rule.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.STARTED }
        rule.mainClock.advanceTimeBy(12_000)
        intro.assertIsDisplayed()
        rule.runOnIdle { assertEquals(false, playback?.foreground) }
        rule.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        rule.mainClock.advanceTimeBy(3_000)
        intro.assertIsDisplayed()
        rule.mainClock.advanceTimeBy(2_000)
        rule.onNodeWithText("Minutes listened", ignoreCase = true).assertIsDisplayed()
        rule.runOnIdle { assertEquals(WrappedPreviewState(minutesPreview, foreground = true, playing = true, muted = true), playback) }

        rule.mainClock.advanceTimeBy(6_000)
        rule.onNodeWithText("Previous").performClick()
        rule.mainClock.advanceTimeBy(64)
        rule.runOnIdle { assertEquals(true, playback?.playing) }
        rule.mainClock.advanceTimeBy(5_936)
        intro.assertIsDisplayed()
        rule.mainClock.advanceTimeBy(5_000)
        rule.onNodeWithText("Minutes listened", ignoreCase = true).assertIsDisplayed()

        repeat(6) { rule.mainClock.advanceTimeBy(11_000) }
        rule.onNodeWithText("Your 2026 Wrapped").assertIsDisplayed()
        rule.mainClock.advanceTimeBy(12_000)
        rule.onNodeWithText("Your 2026 Wrapped").assertIsDisplayed()
        rule.runOnIdle { assertEquals(false, closed) }
    }

    private fun storyContent(
        year: WrappedPeriod.Year,
        diverse: Boolean = false,
    ): WrappedContent {
        val play =
            WrappedPlay(
                playedAt = today.atStartOfDay().toEpochSecond(ZoneOffset.UTC),
                trackId = "song",
                title = "Peace Piece",
                artistName = "Bill Evans",
                artistId = "artist",
                albumId = "album",
                albumTitle = "Everybody Digs Bill Evans",
                genre = "Jazz",
                listenedMs = 240_000,
                trackDurationMs = 240_000,
            )
        val additional =
            if (diverse) {
                listOf("Jazz", "Electronic", "Rock", null, null).mapIndexed { index, genre ->
                    val n = index + 1
                    play.copy(
                        trackId = "song$n",
                        title = "Song $n",
                        artistId = "artist$n",
                        artistName = "Artist $n",
                        albumId = "album$n",
                        genre = genre,
                        listenedMs = if (genre == "Rock") 120_000 else 150_000,
                    )
                }
            } else {
                emptyList()
            }
        val recap = aggregateWrapped(listOf(play) + additional, year, today, ZoneOffset.UTC)
        return WrappedContent(recap, WrappedHistorySource.DEVICE, false, emptyList())
    }

    @Test fun periodControlsAndRefreshRemainAvailableForEmptyHistory() {
        var selected by mutableStateOf<WrappedPeriod>(month)
        var refreshes = 0
        rule.setContent {
            MaeksterTheme {
                WrappedScreen(
                    WrappedUiState(selected, loading = false),
                    today,
                    onBack = {},
                    onPeriod = { selected = it },
                    onRefresh = { refreshes++ },
                )
            }
        }

        rule.onNodeWithText("No plays for this period.").assertExists()
        rule.onNodeWithText("Jun").assertDoesNotExist()
        rule.onNodeWithText("Full year").performClick()
        rule.runOnIdle { assertEquals(WrappedPeriod.Year(2026), selected) }
        rule.onNodeWithText("2026").performClick()
        rule.onNodeWithText("2025").assertDoesNotExist()
        rule.onNodeWithText("All Time").performClick()
        rule.onNodeWithText("Full year").assertDoesNotExist()
        rule.onNodeWithContentDescription("Refresh listening recap").performClick()
        rule.runOnIdle {
            assertEquals(WrappedPeriod.AllTime, selected)
            assertEquals(1, refreshes)
        }
    }

    @Test fun yearMenuOffersHistoryBackToTheFirstYear() {
        var selected by mutableStateOf<WrappedPeriod>(month)
        rule.setContent {
            MaeksterTheme {
                WrappedScreen(
                    WrappedUiState(selected, loading = false, firstYear = 2024),
                    today,
                    onBack = {},
                    onPeriod = { selected = it },
                    onRefresh = {},
                )
            }
        }

        rule.onNodeWithText("2026").performClick()
        rule.onNodeWithText("2023").assertDoesNotExist()
        rule.onNodeWithText("2024").performClick()
        rule.runOnIdle { assertEquals(WrappedPeriod.Year(2024), selected) }
        rule.onNodeWithText("Dec").assertExists()
    }

    @Test fun sourceCaptionTracksHistoryOrigin() {
        var source by mutableStateOf(WrappedHistorySource.LISTENBRAINZ)
        var fallback by mutableStateOf(false)
        val recap = aggregateWrapped(emptyList(), month, today, ZoneOffset.UTC)
        rule.setContent {
            MaeksterTheme {
                WrappedScreen(
                    WrappedUiState(month, loading = false, content = WrappedContent(recap, source, fallback, List(7) { List(24) { 0 } })),
                    today,
                    onBack = {},
                    onPeriod = {},
                    onRefresh = {},
                )
            }
        }
        rule.onNodeWithText("From your ListenBrainz history").assertExists()
        rule.runOnIdle { source = WrappedHistorySource.LISTENBRAINZ_CACHE }
        rule.onNodeWithText("From saved ListenBrainz history").assertExists()
        rule.runOnIdle { source = WrappedHistorySource.DEVICE }
        rule.onNodeWithText("From plays recorded on this device").assertExists()
        rule.runOnIdle { fallback = true }
        rule.onNodeWithText("ListenBrainz is unavailable. Showing plays from this device.").assertExists()
    }

    @Test fun moodCardAtDoubleFontScale() {
        val profile =
            WrappedMoodProfile(
                listOf(WrappedMoodScore(QueueBuilderMood.RELAXED, 0.75), WrappedMoodScore(QueueBuilderMood.HAPPY, 0.5)),
                mapOf(1 to QueueBuilderMood.RELAXED),
                scoredPlays = 8,
                totalPlays = 20,
            )
        rule.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, 2f)) {
                MaeksterTheme { WrappedMoodCard(profile, month, 1..5) }
            }
        }

        rule.onNodeWithText("Top mood: Relaxed").assertIsDisplayed()
        rule.onNodeWithContentDescription("1–7 · Relaxed").assertIsDisplayed()
        rule.onNodeWithContentDescription("8–14 · Not enough analyzed plays").assertIsDisplayed()
        rule.onNodeWithText("AudioMuse analyzed 8 of 20 plays.").assertIsDisplayed()
        rule.onRoot().captureRoboImage("src/test/screenshots/wrapped_mood_large_text.png")
    }

    @Test fun recapScreenshot() {
        val plays =
            List(100) { index ->
                WrappedPlay(
                    playedAt = today.minusDays((index % 12).toLong()).atTime(index % 24, 0).toEpochSecond(ZoneOffset.UTC),
                    trackId = "track-${index % 10}",
                    title = listOf("Peace Piece", "Blue in Green", "Waltz for Debby")[index % 3],
                    artistName = listOf("Bill Evans", "Miles Davis", "Chet Baker")[index % 3],
                    artistId = "artist-${index % 3}",
                    albumId = "album-${index % 5}",
                    albumTitle = listOf("Everybody Digs Bill Evans", "Kind of Blue", "Chet")[index % 3],
                    genre = "Jazz",
                    listenedMs = 240_000,
                    trackDurationMs = 240_000,
                )
            }
        val recap = aggregateWrapped(plays, month, today, ZoneOffset.UTC)
        val clock = List(7) { day -> List(24) { hour -> (day + hour) % 12 } }
        val chart = WrappedPlaysChart(1, List(31) { if (it == 11) 100 else 0 }, List(31) { if (it == 11) 50 else 0 })
        var showMood by mutableStateOf(false)
        val content =
            WrappedContent(
                recap,
                WrappedHistorySource.LISTENBRAINZ_CACHE,
                false,
                clock,
                playsChart = chart,
                artistTimeline = wrappedArtistTimeline(month, plays, ZoneOffset.UTC),
            )
        rule.setContent {
            MaeksterTheme {
                Surface {
                    WrappedScreen(
                        WrappedUiState(
                            month,
                            loading = false,
                            content =
                                content.copy(
                                    moodProfile =
                                        if (showMood) {
                                            wrappedMoodProfile(
                                                month,
                                                plays,
                                                mapOf(
                                                    "track-0" to
                                                        AudioMuseMoodScores(
                                                            mapOf("relaxed" to 0.75, "happy" to 0.5, "danceable" to 0.625),
                                                            emptyList(),
                                                        ),
                                                ),
                                                ZoneOffset.UTC,
                                            )
                                        } else {
                                            null
                                        },
                                ),
                        ),
                        today,
                        onBack = {},
                        onPeriod = {},
                        onRefresh = {},
                    )
                }
            }
        }
        rule.onNodeWithText("400").assertExists()
        rule.onRoot().captureRoboImage("src/test/screenshots/wrapped_recap.png")
        rule.onNodeWithTag("wrappedInsights").performTouchInput { swipeLeft() }
        rule.onNodeWithText("Plays").assertIsDisplayed()
        rule.onNodeWithText("+100% vs. 2025").assertIsDisplayed()
        rule.onNodeWithText("2025 · 50 plays").assertExists()
        rule.onRoot().captureRoboImage("src/test/screenshots/wrapped_plays.png")
        rule.onNodeWithTag("wrappedInsights").performTouchInput { swipeLeft() }
        rule.onNodeWithText("Top Artists Over Time").assertIsDisplayed()
        rule.onNodeWithText("Bill Evans led the way").assertIsDisplayed()
        rule.onRoot().captureRoboImage("src/test/screenshots/wrapped_artists_over_time.png")
        rule.onNodeWithTag("wrappedInsights").performTouchInput { swipeLeft() }
        rule.onNodeWithText("Most plays on Monday", substring = true).assertIsDisplayed()
        rule.onRoot().captureRoboImage("src/test/screenshots/wrapped_clock.png")
        rule.onNodeWithTag("wrappedInsights").performTouchInput { swipeLeft() }
        rule.onNodeWithText("Most plays on Monday", substring = true).assertIsDisplayed()
        rule.onNodeWithText("Mood").assertDoesNotExist()

        rule.runOnIdle { showMood = true }
        rule.onNodeWithTag("wrappedInsights").performTouchInput { swipeLeft() }
        rule.onNodeWithText("Top mood: Relaxed").assertIsDisplayed()
        rule.onNodeWithText("AudioMuse analyzed 10 of 100 plays.").assertIsDisplayed()
        rule.onNodeWithContentDescription("1–7 · Happy").assertIsDisplayed()
        rule.onRoot().captureRoboImage("src/test/screenshots/wrapped_mood.png")
    }
}
