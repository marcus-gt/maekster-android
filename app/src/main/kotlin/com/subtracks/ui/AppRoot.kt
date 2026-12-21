package com.subtracks.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBars
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.dialog
import androidx.navigation.compose.navigation
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.subtracks.R
import com.subtracks.UiMessages
import com.subtracks.data.model.AlbumCollectionKind
import com.subtracks.data.model.ArtistRef
import com.subtracks.data.model.Song
import com.subtracks.data.repo.DownloadRepository
import com.subtracks.data.repo.LibraryRepository
import com.subtracks.data.repo.SourceRepository
import com.subtracks.playback.PlaybackController
import com.subtracks.ui.components.AlbumInfoDialog
import com.subtracks.ui.components.ArtistChooserSheet
import com.subtracks.ui.components.ArtistInfoDialog
import com.subtracks.ui.components.ContextMenuHost
import com.subtracks.ui.components.LoadingState
import com.subtracks.ui.components.LocalQuickPlaylists
import com.subtracks.ui.components.MenuTarget
import com.subtracks.ui.components.PinMenuRoute
import com.subtracks.ui.components.PlaylistInfoDialog
import com.subtracks.ui.components.SongInfoDialog
import com.subtracks.ui.components.statusBarScrim
import com.subtracks.ui.downloads.DownloadsRoute
import com.subtracks.ui.home.HomeListRequest
import com.subtracks.ui.home.HomeListRoute
import com.subtracks.ui.home.HomeRoute
import com.subtracks.ui.home.HomeSection
import com.subtracks.ui.home.OfflineListKind
import com.subtracks.ui.library.AlbumDetailRoute
import com.subtracks.ui.library.ArtistDetailRoute
import com.subtracks.ui.library.FavoritesRoute
import com.subtracks.ui.library.LibraryHubRoute
import com.subtracks.ui.library.LibraryListRoute
import com.subtracks.ui.library.LibraryTab
import com.subtracks.ui.library.PlaylistDetailRoute
import com.subtracks.ui.library.libraryTabFor
import com.subtracks.ui.onboarding.WelcomeScreen
import com.subtracks.ui.playback.MiniPlayer
import com.subtracks.ui.playback.NowPlayingRoute
import com.subtracks.ui.playback.QueueRoute
import com.subtracks.ui.playlist.AddToPlaylistRequest
import com.subtracks.ui.playlist.AddToPlaylistRoute
import com.subtracks.ui.playlist.QuickPlaylistMenuRoute
import com.subtracks.ui.playlist.QuickPlaylistPickerRoute
import com.subtracks.ui.search.SearchRoute
import com.subtracks.ui.settings.AddSourceRoute
import com.subtracks.ui.settings.LibrariesSettingsRoute
import com.subtracks.ui.settings.LicensesRoute
import com.subtracks.ui.settings.SettingsPage
import com.subtracks.ui.settings.SettingsRoute
import com.subtracks.ui.settings.settingsPageFor
import com.subtracks.ui.theme.ArtworkTheme
import com.subtracks.ui.theme.WhiteStatusBarIcons
import com.subtracks.ui.theme.rememberArtworkColors
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel

class RootViewModel(
    sourceRepository: SourceRepository,
) : ViewModel() {
    val hasSource =
        sourceRepository
            .activeSourceId()
            .map { it != null }
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)
}

private const val NAVIGATION_DURATION_MS = 260
private const val OVERLAY_DURATION_MS = 200
private const val FADE_OUT_MS = 150
private const val EXPAND_FADE = 0.1f
private const val QUEUE_BACK_PREVIEW = 0.15f
private const val FLING_VELOCITY = 1000f
private const val MINI_PLAYER_ANIM_MS = 200
private const val NAVIGATION_BAR_ANIM_MS = 200
private const val SCRIM_FADE_START = 0.85f

private object Routes {
    val HOME = TopLevelTab.Home.root
    val LIBRARY = TopLevelTab.Library.root
    val SEARCH = TopLevelTab.Search.root
    const val LIBRARY_LIST = "library/{list}"

    // Not under library/, which LIBRARY_LIST would match.
    const val FAVORITES = "favorites"
    const val COLLECTION = "collection/{kind}/{name}?mode={mode}&style={style}"
    const val WRAPPED = "wrapped"
    const val WRAPPED_STATS = "wrapped/recap"
    const val WRAPPED_STORY = "wrapped/story"
    const val WRAPPED_RECAP = "$WRAPPED_STATS?wrappedPeriod={wrappedPeriod}"

    const val SETTINGS = "settings"
    const val SETTINGS_PAGE = "settings/{page}"
    const val DOWNLOADS = "downloads"
    const val LICENSES = "licenses"
    const val ADD_SERVER = "add-server"
    const val EDIT_SERVER = "edit-server/{sourceId}"
    const val ALBUM_DETAIL = "album/{albumId}?coverArt={coverArt}"
    const val ARTIST_DETAIL = "artist/{artistId}?coverArt={coverArt}"
    const val PLAYLIST_DETAIL = "playlist/{playlistId}"
    const val HOME_SECTION = "home/more/{section}"
    const val HOME_GENRE = "home/genre/{genre}"
    const val HOME_DECADE = "home/decade/{decade}"
    const val HOME_DOWNLOADED = "home/downloaded/{kind}"

    fun wrappedRecap(period: String) = "$WRAPPED_STATS?wrappedPeriod=$period"

    fun wrappedStory(year: Int) = "$WRAPPED_STORY/$year"

    fun album(
        id: String,
        coverArt: String? = null,
    ) = "album/${Uri.encode(id)}?coverArt=${Uri.encode(coverArt.orEmpty())}"

    fun artist(
        id: String,
        coverArt: String? = null,
    ) = "artist/${Uri.encode(id)}?coverArt=${Uri.encode(coverArt.orEmpty())}"

    fun playlist(id: String) = "playlist/${Uri.encode(id)}"

    fun libraryList(list: LibraryTab) = "library/${list.name}"

    fun collection(
        kind: AlbumCollectionKind,
        name: String,
    ) = "collection/${kind.name}/${Uri.encode(name)}"

    fun genreStyles(main: String) = "${collection(AlbumCollectionKind.Genre, main)}?mode=styles"

    fun genreAlbums(
        main: String,
        style: String?,
    ) = "${collection(AlbumCollectionKind.Genre, main)}?mode=albums" + if (style == null) "" else "&style=${Uri.encode(style)}"

    fun settingsPage(page: SettingsPage) = "settings/${page.name}"

    fun editServer(id: Long) = "edit-server/$id"

    fun homeSection(section: HomeSection) = "home/more/${section.name}"

    fun homeGenre(genre: String) = "home/genre/${Uri.encode(genre)}"

    fun homeDecade(decade: Long) = "home/decade/$decade"

    fun homeDownloaded(kind: OfflineListKind) = "home/downloaded/${kind.name}"
}

private val DETAIL_ROUTES =
    setOf(Routes.ALBUM_DETAIL, Routes.ARTIST_DETAIL, Routes.PLAYLIST_DETAIL)

internal fun resetOnSourceSwitch(
    previousSourceId: Long?,
    currentSourceId: Long?,
    route: String?,
    closeNowPlaying: () -> Unit,
    closeQueue: () -> Unit,
    popDetail: () -> Unit,
) {
    if (previousSourceId == null || currentSourceId == null || previousSourceId == currentSourceId) return
    closeNowPlaying()
    closeQueue()
    if (route in DETAIL_ROUTES) popDetail()
}

internal enum class OverlayBack { Queue, Lyrics, NowPlaying }

/**
 * What Back closes first: the queue, then the lyrics pane, then now playing. Null when no overlay is open, so the
 * navigation host pops the route with its own predictive animation.
 */
internal fun overlayBack(
    showingQueue: Boolean,
    nowPlayingOpen: Boolean,
    showingLyrics: Boolean,
): OverlayBack? =
    when {
        showingQueue -> OverlayBack.Queue
        nowPlayingOpen && showingLyrics -> OverlayBack.Lyrics
        nowPlayingOpen -> OverlayBack.NowPlaying
        else -> null
    }

internal data class BackStackKey(
    val route: String?,
    val argument: String?,
)

internal fun focusPops(
    stack: List<BackStackKey>,
    pattern: String,
    value: String,
): Int? {
    val index = stack.indexOfLast { it.route == pattern && it.argument == value }
    return if (index < 0) null else stack.size - 1 - index
}

@Composable
fun SubtracksRoot(root: RootViewModel = koinViewModel()) {
    when (val hasSource = root.hasSource.collectAsStateWithLifecycle().value) {
        null -> {
            LoadingState()
        }

        false -> {
            // No server yet: the welcome screen first, then the server form, with back returning to the welcome.
            var addingServer by rememberSaveable { mutableStateOf(false) }
            if (addingServer) {
                BackHandler { addingServer = false }
                AddSourceRoute(onSaved = {}, onBack = { addingServer = false })
            } else {
                WelcomeScreen(onGetStarted = { addingServer = true })
            }
        }

        true -> {
            val playbackController = koinInject<PlaybackController>()
            LaunchedEffect(Unit) { playbackController.connect() }
            val playbackReady by playbackController.ready.collectAsStateWithLifecycle()
            if (playbackReady) MainNavigation() else LoadingState()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MainNavigation() {
    val navController = rememberNavController()
    val currentRoute =
        navController
            .currentBackStackEntryAsState()
            .value
            ?.destination
            ?.route

    // currentBackStack is restricted to androidx.navigation; it tells which tab root sits under a shared screen.
    @Suppress("RestrictedApi")
    val backStack by navController.currentBackStack.collectAsStateWithLifecycle()

    val selectedTab = currentTab(backStack.map { it.destination.route })
    val playbackController = koinInject<PlaybackController>()
    val nowPlayingLauncher = koinInject<NowPlayingLauncher>()
    val homeSectionLauncher = koinInject<HomeSectionLauncher>()
    val libraryRepository = koinInject<LibraryRepository>()
    val downloadRepository = koinInject<DownloadRepository>()
    val playback by playbackController.state.collectAsStateWithLifecycle()
    val downloads by downloadRepository.states().collectAsStateWithLifecycle()
    var showingQueue by rememberSaveable { mutableStateOf(false) }
    var nowPlayingOpen by rememberSaveable { mutableStateOf(false) }
    var showingLyrics by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(nowPlayingOpen) { if (!nowPlayingOpen) showingLyrics = false }
    var nowPlayingProgress by remember { mutableFloatStateOf(0f) }
    var queueBackProgress by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(showingQueue) { if (showingQueue) queueBackProgress = 0f }
    var miniPlayerTopPx by remember { mutableFloatStateOf(0f) }
    var nowPlayingFadeOut by remember { mutableStateOf(false) }
    var settleJob by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    val contextMenuHost = remember { ContextMenuHost() }
    var infoTarget by remember { mutableStateOf<MenuTarget?>(null) }
    var addToPlaylist by remember { mutableStateOf<AddToPlaylistRequest?>(null) }
    var quickPlaylistSong by remember { mutableStateOf<Song?>(null) }
    var quickPlaylistPicker by remember { mutableStateOf<Long?>(null) }
    var artistChooser by remember { mutableStateOf<List<ArtistRef>?>(null) }
    val offlineMode by koinInject<SourceRepository>().offline.collectAsStateWithLifecycle()
    val openQuickPlaylists = remember(offlineMode) { if (offlineMode) null else { song: Song -> quickPlaylistSong = song } }

    val activeSourceId by libraryRepository.activeSourceId.collectAsStateWithLifecycle(initialValue = null)
    var previousSourceId by rememberSaveable { mutableStateOf<Long?>(null) }
    LaunchedEffect(activeSourceId) {
        val id = activeSourceId
        resetOnSourceSwitch(
            previousSourceId = previousSourceId,
            currentSourceId = id,
            route = currentRoute,
            closeNowPlaying = {
                settleJob?.cancel()
                nowPlayingOpen = false
                nowPlayingProgress = 0f
            },
            closeQueue = { showingQueue = false },
            popDetail = { navController.popBackStack(navController.currentTabNow().root, inclusive = false) },
        )
        if (id != null) previousSourceId = id
    }

    fun settleNowPlaying(open: Boolean) {
        if (open) {
            nowPlayingOpen = true
            nowPlayingFadeOut = false
        }
        settleJob?.cancel()
        settleJob =
            scope.launch {
                animate(nowPlayingProgress, if (open) 1f else 0f, animationSpec = tween(OVERLAY_DURATION_MS)) { value, _ ->
                    nowPlayingProgress = value
                }
                if (!open) nowPlayingOpen = false
            }
    }

    fun fadeNowPlaying() {
        nowPlayingFadeOut = true
        settleJob?.cancel()
        settleJob =
            scope.launch {
                animate(nowPlayingProgress, 0f, animationSpec = tween(FADE_OUT_MS)) { value, _ ->
                    nowPlayingProgress = value
                }
                nowPlayingOpen = false
                nowPlayingFadeOut = false
            }
    }

    // currentBackStack is restricted to androidx.navigation, but it is the only way to find a
    // detail entry by its arguments; popBackStack(route) matches the destination and ignores them.
    @Suppress("RestrictedApi")
    fun navigateDetail(
        pattern: String,
        argument: String,
        value: String,
        route: String,
    ) {
        val stack =
            navController.currentBackStack.value.map {
                BackStackKey(it.destination.route, it.arguments?.getString(argument))
            }
        when (val pops = focusPops(stack, pattern, value)) {
            null -> navController.navigate(route)
            0 -> Unit
            else -> repeat(pops) { navController.popBackStack() }
        }
    }
    LaunchedEffect(Unit) { if (nowPlayingOpen) nowPlayingProgress = 1f }
    LaunchedEffect(homeSectionLauncher, navController) {
        homeSectionLauncher.sections.collect { section ->
            showingQueue = false
            settleNowPlaying(false)
            navigateDetail(Routes.HOME_SECTION, "section", section.name, Routes.homeSection(section))
        }
    }

    val focusManager = LocalFocusManager.current
    val playerVisible = playback.item != null || playback.speakerName != null
    LaunchedEffect(playerVisible) {
        if (!playerVisible) {
            settleJob?.cancel()
            nowPlayingOpen = false
            nowPlayingProgress = 0f
            return@LaunchedEffect
        }
        nowPlayingLauncher.openNowPlaying.collect {
            focusManager.clearFocus()
            contextMenuHost.dismissTransients()
            infoTarget = null
            artistChooser = null
            addToPlaylist = null
            quickPlaylistSong = null
            quickPlaylistPicker = null
            showingQueue = false
            if (navController.currentDestination?.route in DETAIL_ROUTES) {
                navController.popBackStack(navController.currentTabNow().root, inclusive = false)
            }
            settleNowPlaying(true)
        }
    }
    val density = LocalDensity.current
    val keyboardUp = WindowInsets.imeAnimationTarget.getBottom(density) > 0
    val showMiniPlayer = playerVisible && !keyboardUp

    // The navigation bar slides away while you scroll towards the end of a screen and comes back as you scroll
    // back, open another screen, switch tabs or close the keyboard. The mini-player and messages follow it down.
    val barVisibility = rememberNavigationBarVisibility()
    val screenReader = rememberTouchExplorationEnabled()
    val barShown = navigationBarShown(!barVisibility.visible, keyboardUp, screenReader)
    val barFraction = remember { Animatable(1f) }
    val barGone by remember { derivedStateOf { barFraction.value == 0f } }
    val topEntryId = backStack.lastOrNull()?.id
    LaunchedEffect(topEntryId, keyboardUp) { barVisibility.show() }
    LaunchedEffect(barShown, keyboardUp) {
        if (keyboardUp) barFraction.snapTo(0f) else barFraction.animateTo(if (barShown) 1f else 0f, tween(NAVIGATION_BAR_ANIM_MS))
    }
    val systemNavigationBarPx = WindowInsets.navigationBars.getBottom(density)
    // The navigation bar pads the system navigation inset itself, so the screens above it need none.
    val bottomInset = 0.dp
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    var contentHeightPx by remember { mutableIntStateOf(0) }
    val uiMessages = koinInject<UiMessages>()
    val snackbarHostState = remember { SnackbarHostState() }
    val resources = LocalResources.current
    LaunchedEffect(uiMessages) {
        uiMessages.messages.collect { message ->
            val action = message.actionLabel.takeIf { it != 0 }?.let(resources::getString)
            val result =
                snackbarHostState.showSnackbar(
                    message.resolve(resources),
                    actionLabel = action,
                    withDismissAction = action != null,
                )
            if (result == SnackbarResult.ActionPerformed) message.onAction?.invoke()
        }
    }

    val artwork =
        rememberArtworkColors(
            playbackController.coverArt(playback.item, thumbnail = true),
            markActive = true,
            fallbackName = playback.item?.title,
        )
    // The app follows the chosen light or dark theme. Only the artwork-led surfaces (mini-player, Now Playing,
    // queue, album and artist pages) take the playing track's colours, and those are always dark.
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
        contentColor = MaterialTheme.colorScheme.onBackground,
    ) {
        CompositionLocalProvider(LocalQuickPlaylists provides openQuickPlaylists) {
            Box(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize().imePadding()) {
                    NavHost(
                        navController = navController,
                        modifier =
                            Modifier
                                .weight(1f)
                                .consumeWindowInsets(WindowInsets.navigationBars)
                                .nestedScroll(barVisibility.nestedScrollConnection)
                                .onSizeChanged { contentHeightPx = it.height },
                        startDestination = TopLevelTab.Home.graph,
                        enterTransition = {
                            slideInHorizontally(initialOffsetX = { it / 4 }, animationSpec = tween(NAVIGATION_DURATION_MS)) +
                                fadeIn(tween(NAVIGATION_DURATION_MS))
                        },
                        exitTransition = {
                            slideOutHorizontally(targetOffsetX = { -it / 4 }, animationSpec = tween(NAVIGATION_DURATION_MS)) +
                                fadeOut(tween(NAVIGATION_DURATION_MS))
                        },
                        popEnterTransition = {
                            slideInHorizontally(initialOffsetX = { -it / 4 }, animationSpec = tween(NAVIGATION_DURATION_MS)) +
                                fadeIn(tween(NAVIGATION_DURATION_MS))
                        },
                        popExitTransition = {
                            slideOutHorizontally(targetOffsetX = { it / 4 }, animationSpec = tween(NAVIGATION_DURATION_MS)) +
                                fadeOut(tween(NAVIGATION_DURATION_MS))
                        },
                    ) {
                        navigation(startDestination = TopLevelTab.Discover.root, route = TopLevelTab.Discover.graph) {
                            composable(TopLevelTab.Discover.root) {
                                com.subtracks.ui.discover.DiscoverRoute(
                                    onOpenSettings = { navController.navigate(Routes.SETTINGS) },
                                    onOpenWrapped = { navController.navigate(Routes.WRAPPED) { launchSingleTop = true } },
                                    onWrappedPeriod = { navController.navigate(Routes.wrappedRecap(it)) { launchSingleTop = true } },
                                    onWrappedStory = { navController.navigate(Routes.wrappedStory(it)) { launchSingleTop = true } },
                                )
                            }
                            composable(Routes.WRAPPED) {
                                com.subtracks.ui.discover.WrappedYearsRoute(
                                    onBack = { navController.popBackStack() },
                                    onPeriod = { navController.navigate(Routes.wrappedRecap(it)) { launchSingleTop = true } },
                                    onStats = { navController.navigate(Routes.WRAPPED_STATS) { launchSingleTop = true } },
                                    onStory = { navController.navigate(Routes.wrappedStory(it)) { launchSingleTop = true } },
                                )
                            }
                            dialog(
                                route = "${Routes.WRAPPED_STORY}/{wrappedStoryYear}",
                                dialogProperties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
                            ) { entry ->
                                val year = requireNotNull(entry.arguments?.getString("wrappedStoryYear")).toInt()
                                com.subtracks.ui.discover
                                    .WrappedStoryRoute(year, onClose = { navController.popBackStack() })
                            }
                            composable(
                                route = Routes.WRAPPED_RECAP,
                                arguments =
                                    listOf(
                                        navArgument("wrappedPeriod") {
                                            type = NavType.StringType
                                            nullable = true
                                            defaultValue = null
                                        },
                                    ),
                            ) {
                                com.subtracks.ui.discover
                                    .WrappedRoute(
                                        onBack = { navController.popBackStack() },
                                        onArtist = { id ->
                                            navigateDetail(Routes.ARTIST_DETAIL, "artistId", id, Routes.artist(id))
                                        },
                                        onAlbum = { id ->
                                            navigateDetail(Routes.ALBUM_DETAIL, "albumId", id, Routes.album(id))
                                        },
                                    )
                            }
                        }
                        navigation(startDestination = Routes.HOME, route = TopLevelTab.Home.graph) {
                            composable(Routes.HOME) {
                                HomeRoute(
                                    onAlbumClick = { album ->
                                        navigateDetail(Routes.ALBUM_DETAIL, "albumId", album.id, Routes.album(album.id, album.coverArt))
                                    },
                                    onArtistClick = { artist ->
                                        navigateDetail(
                                            Routes.ARTIST_DETAIL,
                                            "artistId",
                                            artist.id,
                                            Routes.artist(artist.id, artist.coverArt ?: artist.coverArts.firstOrNull()),
                                        )
                                    },
                                    onPlaylistClick = { playlist ->
                                        navigateDetail(Routes.PLAYLIST_DETAIL, "playlistId", playlist.id, Routes.playlist(playlist.id))
                                    },
                                    onViewAlbum = { albumId ->
                                        navigateDetail(Routes.ALBUM_DETAIL, "albumId", albumId, Routes.album(albumId))
                                    },
                                    onViewArtist = { artistId ->
                                        navigateDetail(Routes.ARTIST_DETAIL, "artistId", artistId, Routes.artist(artistId))
                                    },
                                    onMore = { section -> navController.navigate(Routes.homeSection(section)) },
                                    onDownloadedMore = { kind -> navController.navigate(Routes.homeDownloaded(kind)) },
                                    onGenreClick = { genre -> navController.navigate(Routes.genreAlbums(genre, style = null)) },
                                    onDecadeClick = { decade -> navController.navigate(Routes.homeDecade(decade)) },
                                    onPlaylistsMore = { navController.navigate(Routes.libraryList(LibraryTab.Playlists)) },
                                    contextMenuHost = contextMenuHost,
                                    setStar = libraryRepository::star,
                                    topInset = statusBarTop,
                                    bottomInset = bottomInset,
                                    onOpenSettings = { navController.navigate(Routes.SETTINGS) },
                                )
                            }
                        }
                        navigation(startDestination = Routes.LIBRARY, route = TopLevelTab.Library.graph) {
                            composable(Routes.LIBRARY) {
                                LibraryHubRoute(
                                    onOpenEntry = { entry ->
                                        navController.navigate(entry.list?.let(Routes::libraryList) ?: Routes.FAVORITES)
                                    },
                                    onOpenSettings = { navController.navigate(Routes.SETTINGS) },
                                )
                            }
                            composable(Routes.FAVORITES) {
                                FavoritesRoute(
                                    onBack = { navController.popBackStack() },
                                    onAlbumClick = { album ->
                                        navigateDetail(Routes.ALBUM_DETAIL, "albumId", album.id, Routes.album(album.id, album.coverArt))
                                    },
                                    onArtistClick = { artist ->
                                        navigateDetail(
                                            Routes.ARTIST_DETAIL,
                                            "artistId",
                                            artist.id,
                                            Routes.artist(artist.id, artist.coverArt ?: artist.coverArts.firstOrNull()),
                                        )
                                    },
                                    onViewAlbum = { albumId ->
                                        navigateDetail(Routes.ALBUM_DETAIL, "albumId", albumId, Routes.album(albumId))
                                    },
                                    onViewArtist = { artistId ->
                                        navigateDetail(Routes.ARTIST_DETAIL, "artistId", artistId, Routes.artist(artistId))
                                    },
                                    setStar = libraryRepository::star,
                                    contextMenuHost = contextMenuHost,
                                )
                            }
                            composable(
                                route = Routes.LIBRARY_LIST,
                                arguments = listOf(navArgument("list") { type = NavType.StringType }),
                            ) { entry ->
                                LibraryListRoute(
                                    list = libraryTabFor(entry.arguments?.getString("list")),
                                    onBack = { navController.popBackStack() },
                                    onAlbumClick = { album ->
                                        navigateDetail(Routes.ALBUM_DETAIL, "albumId", album.id, Routes.album(album.id, album.coverArt))
                                    },
                                    onArtistClick = { artist ->
                                        navigateDetail(
                                            Routes.ARTIST_DETAIL,
                                            "artistId",
                                            artist.id,
                                            Routes.artist(artist.id, artist.coverArt ?: artist.coverArts.firstOrNull()),
                                        )
                                    },
                                    onPlaylistClick = { playlist ->
                                        navigateDetail(Routes.PLAYLIST_DETAIL, "playlistId", playlist.id, Routes.playlist(playlist.id))
                                    },
                                    onViewAlbum = { albumId ->
                                        navigateDetail(Routes.ALBUM_DETAIL, "albumId", albumId, Routes.album(albumId))
                                    },
                                    onViewArtist = { artistId ->
                                        navigateDetail(Routes.ARTIST_DETAIL, "artistId", artistId, Routes.artist(artistId))
                                    },
                                    contextMenuHost = contextMenuHost,
                                    setStar = libraryRepository::star,
                                    bottomInset = bottomInset,
                                    onCollectionClick = { kind, name ->
                                        navController.navigate(
                                            if (kind ==
                                                AlbumCollectionKind.Genre
                                            ) {
                                                Routes.genreStyles(name)
                                            } else {
                                                Routes.collection(kind, name)
                                            },
                                        )
                                    },
                                )
                            }
                            composable(
                                route = Routes.COLLECTION,
                                arguments =
                                    listOf(
                                        navArgument("kind") { type = NavType.StringType },
                                        navArgument("name") { type = NavType.StringType },
                                        navArgument("mode") {
                                            type = NavType.StringType
                                            nullable = true
                                        },
                                        navArgument("style") {
                                            type = NavType.StringType
                                            nullable = true
                                        },
                                    ),
                            ) { entry ->
                                val kind =
                                    AlbumCollectionKind.entries.firstOrNull { it.name == entry.arguments?.getString("kind") }
                                        ?: return@composable
                                val name = entry.arguments?.getString("name") ?: return@composable
                                val mode = entry.arguments?.getString("mode")
                                val style = entry.arguments?.getString("style")
                                HomeListRoute(
                                    request =
                                        HomeListRequest(
                                            title = style ?: name,
                                            collection = kind,
                                            collectionName = name,
                                            showGenreStyles = mode == "styles",
                                            groupedGenre = mode == "albums",
                                            genreStyle = style,
                                        ),
                                    onGenreStyleClick = { navController.navigate(Routes.genreAlbums(name, it)) },
                                    onBack = { navController.popBackStack() },
                                    onAlbumClick = { album ->
                                        navigateDetail(Routes.ALBUM_DETAIL, "albumId", album.id, Routes.album(album.id, album.coverArt))
                                    },
                                    onArtistClick = {},
                                    onViewAlbum = { albumId ->
                                        navigateDetail(Routes.ALBUM_DETAIL, "albumId", albumId, Routes.album(albumId))
                                    },
                                    onViewArtist = { artistId ->
                                        navigateDetail(Routes.ARTIST_DETAIL, "artistId", artistId, Routes.artist(artistId))
                                    },
                                    onGenreClick = {},
                                    onDecadeClick = {},
                                    contextMenuHost = contextMenuHost,
                                    setStar = libraryRepository::star,
                                )
                            }
                        }
                        composable(Routes.SETTINGS) {
                            SettingsRoute(
                                onAddServer = { navController.navigate(Routes.ADD_SERVER) },
                                onOpenDownloads = { navController.navigate(Routes.DOWNLOADS) },
                                onOpenLicenses = { navController.navigate(Routes.LICENSES) },
                                onEditServer = { id -> navController.navigate(Routes.editServer(id)) },
                                onBack = { navController.popBackStack() },
                                dismissals = contextMenuHost.dismissals,
                                onOpenPage = { page -> navController.navigate(Routes.settingsPage(page)) },
                            )
                        }
                        composable(
                            route = Routes.SETTINGS_PAGE,
                            arguments = listOf(navArgument("page") { type = NavType.StringType }),
                        ) { entry ->
                            val page = settingsPageFor(entry.arguments?.getString("page")) ?: return@composable
                            if (page == SettingsPage.Libraries) {
                                LibrariesSettingsRoute(onBack = { navController.popBackStack() })
                                return@composable
                            }
                            SettingsRoute(
                                onAddServer = { navController.navigate(Routes.ADD_SERVER) },
                                onOpenDownloads = { navController.navigate(Routes.DOWNLOADS) },
                                onOpenLicenses = { navController.navigate(Routes.LICENSES) },
                                onEditServer = { id -> navController.navigate(Routes.editServer(id)) },
                                onBack = { navController.popBackStack() },
                                dismissals = contextMenuHost.dismissals,
                                page = page,
                            )
                        }
                        composable(Routes.DOWNLOADS) {
                            DownloadsRoute(
                                onBack = { navController.popBackStack() },
                                dismissals = contextMenuHost.dismissals,
                            )
                        }
                        navigation(startDestination = Routes.SEARCH, route = TopLevelTab.Search.graph) {
                            composable(Routes.SEARCH) {
                                SearchRoute(
                                    onAlbumClick = { album ->
                                        navigateDetail(Routes.ALBUM_DETAIL, "albumId", album.id, Routes.album(album.id, album.coverArt))
                                    },
                                    onArtistClick = { artist ->
                                        navigateDetail(
                                            Routes.ARTIST_DETAIL,
                                            "artistId",
                                            artist.id,
                                            Routes.artist(artist.id, artist.coverArt ?: artist.coverArts.firstOrNull()),
                                        )
                                    },
                                    onPlaylistClick = { playlist ->
                                        navigateDetail(Routes.PLAYLIST_DETAIL, "playlistId", playlist.id, Routes.playlist(playlist.id))
                                    },
                                    onViewAlbum = { albumId ->
                                        navigateDetail(Routes.ALBUM_DETAIL, "albumId", albumId, Routes.album(albumId))
                                    },
                                    onViewArtist = { artistId ->
                                        navigateDetail(Routes.ARTIST_DETAIL, "artistId", artistId, Routes.artist(artistId))
                                    },
                                    contextMenuHost = contextMenuHost,
                                    setStar = libraryRepository::star,
                                    onBack = null,
                                    onOpenSettings = { navController.navigate(Routes.SETTINGS) },
                                )
                            }
                        }
                        composable(Routes.LICENSES) {
                            LicensesRoute(onBack = { navController.popBackStack() })
                        }
                        composable(
                            route = Routes.ALBUM_DETAIL,
                            arguments =
                                listOf(
                                    navArgument("albumId") { type = NavType.StringType },
                                    navArgument("coverArt") {
                                        type = NavType.StringType
                                        defaultValue = ""
                                    },
                                ),
                        ) { entry ->
                            AlbumDetailRoute(
                                albumId = entry.arguments?.getString("albumId").orEmpty(),
                                coverArtId =
                                    entry.arguments
                                        ?.getString("coverArt")
                                        .orEmpty()
                                        .ifEmpty { null },
                                onBack = { navController.popBackStack() },
                                onViewArtist = { artistId ->
                                    navigateDetail(Routes.ARTIST_DETAIL, "artistId", artistId, Routes.artist(artistId))
                                },
                                contextMenuHost = contextMenuHost,
                                setStar = libraryRepository::star,
                                onCollectionClick = { kind, name -> navController.navigate(Routes.collection(kind, name)) },
                            )
                        }
                        composable(
                            route = Routes.ARTIST_DETAIL,
                            arguments =
                                listOf(
                                    navArgument("artistId") { type = NavType.StringType },
                                    navArgument("coverArt") {
                                        type = NavType.StringType
                                        defaultValue = ""
                                    },
                                ),
                        ) { entry ->
                            ArtistDetailRoute(
                                artistId = entry.arguments?.getString("artistId").orEmpty(),
                                coverArtId =
                                    entry.arguments
                                        ?.getString("coverArt")
                                        .orEmpty()
                                        .ifEmpty { null },
                                onBack = { navController.popBackStack() },
                                onAlbumClick = { album ->
                                    navigateDetail(Routes.ALBUM_DETAIL, "albumId", album.id, Routes.album(album.id, album.coverArt))
                                },
                                onViewAlbum = { albumId -> navigateDetail(Routes.ALBUM_DETAIL, "albumId", albumId, Routes.album(albumId)) },
                                onViewArtist = { id -> navigateDetail(Routes.ARTIST_DETAIL, "artistId", id, Routes.artist(id)) },
                                contextMenuHost = contextMenuHost,
                                setStar = libraryRepository::star,
                            )
                        }
                        composable(
                            route = Routes.PLAYLIST_DETAIL,
                            arguments = listOf(navArgument("playlistId") { type = NavType.StringType }),
                        ) { entry ->
                            PlaylistDetailRoute(
                                playlistId = entry.arguments?.getString("playlistId").orEmpty(),
                                onBack = { navController.popBackStack() },
                                onViewAlbum = { albumId -> navigateDetail(Routes.ALBUM_DETAIL, "albumId", albumId, Routes.album(albumId)) },
                                onViewArtist = { artistId ->
                                    navigateDetail(Routes.ARTIST_DETAIL, "artistId", artistId, Routes.artist(artistId))
                                },
                                contextMenuHost = contextMenuHost,
                                setStar = libraryRepository::star,
                            )
                        }
                        composable(
                            route = Routes.HOME_SECTION,
                            arguments = listOf(navArgument("section") { type = NavType.StringType }),
                        ) { entry ->
                            val section = HomeSection.fromRoute(entry.arguments?.getString("section")) ?: return@composable
                            HomeListRoute(
                                request = HomeListRequest(title = stringResource(section.title), section = section),
                                onBack = { navController.popBackStack() },
                                onAlbumClick = { album ->
                                    navigateDetail(Routes.ALBUM_DETAIL, "albumId", album.id, Routes.album(album.id, album.coverArt))
                                },
                                onArtistClick = { artist ->
                                    navigateDetail(
                                        Routes.ARTIST_DETAIL,
                                        "artistId",
                                        artist.id,
                                        Routes.artist(
                                            artist.id,
                                            artist.coverArt ?: artist.coverArts.firstOrNull(),
                                        ),
                                    )
                                },
                                onViewAlbum = { albumId -> navigateDetail(Routes.ALBUM_DETAIL, "albumId", albumId, Routes.album(albumId)) },
                                onViewArtist = { artistId ->
                                    navigateDetail(Routes.ARTIST_DETAIL, "artistId", artistId, Routes.artist(artistId))
                                },
                                onGenreClick = { genre -> navController.navigate(Routes.homeGenre(genre)) },
                                onDecadeClick = { decade -> navController.navigate(Routes.homeDecade(decade)) },
                                contextMenuHost = contextMenuHost,
                                setStar = libraryRepository::star,
                            )
                        }
                        composable(
                            route = Routes.HOME_GENRE,
                            arguments = listOf(navArgument("genre") { type = NavType.StringType }),
                        ) { entry ->
                            val genre = entry.arguments?.getString("genre").orEmpty()
                            HomeListRoute(
                                request = HomeListRequest(title = genre, genre = genre),
                                onBack = { navController.popBackStack() },
                                onAlbumClick = { album ->
                                    navigateDetail(Routes.ALBUM_DETAIL, "albumId", album.id, Routes.album(album.id, album.coverArt))
                                },
                                onArtistClick = { artist ->
                                    navigateDetail(
                                        Routes.ARTIST_DETAIL,
                                        "artistId",
                                        artist.id,
                                        Routes.artist(
                                            artist.id,
                                            artist.coverArt ?: artist.coverArts.firstOrNull(),
                                        ),
                                    )
                                },
                                onViewAlbum = { albumId -> navigateDetail(Routes.ALBUM_DETAIL, "albumId", albumId, Routes.album(albumId)) },
                                onViewArtist = { artistId ->
                                    navigateDetail(Routes.ARTIST_DETAIL, "artistId", artistId, Routes.artist(artistId))
                                },
                                onGenreClick = { value -> navController.navigate(Routes.homeGenre(value)) },
                                onDecadeClick = { decade -> navController.navigate(Routes.homeDecade(decade)) },
                                contextMenuHost = contextMenuHost,
                                setStar = libraryRepository::star,
                            )
                        }
                        composable(
                            route = Routes.HOME_DECADE,
                            arguments = listOf(navArgument("decade") { type = NavType.LongType }),
                        ) { entry ->
                            val decade = entry.arguments?.getLong("decade") ?: return@composable
                            HomeListRoute(
                                request = HomeListRequest(title = stringResource(R.string.home_decade, decade), decade = decade),
                                onBack = { navController.popBackStack() },
                                onAlbumClick = { album ->
                                    navigateDetail(Routes.ALBUM_DETAIL, "albumId", album.id, Routes.album(album.id, album.coverArt))
                                },
                                onArtistClick = { artist ->
                                    navigateDetail(
                                        Routes.ARTIST_DETAIL,
                                        "artistId",
                                        artist.id,
                                        Routes.artist(
                                            artist.id,
                                            artist.coverArt ?: artist.coverArts.firstOrNull(),
                                        ),
                                    )
                                },
                                onViewAlbum = { albumId -> navigateDetail(Routes.ALBUM_DETAIL, "albumId", albumId, Routes.album(albumId)) },
                                onViewArtist = { artistId ->
                                    navigateDetail(Routes.ARTIST_DETAIL, "artistId", artistId, Routes.artist(artistId))
                                },
                                onGenreClick = { genre -> navController.navigate(Routes.homeGenre(genre)) },
                                onDecadeClick = { value -> navController.navigate(Routes.homeDecade(value)) },
                                contextMenuHost = contextMenuHost,
                                setStar = libraryRepository::star,
                            )
                        }
                        composable(
                            route = Routes.HOME_DOWNLOADED,
                            arguments = listOf(navArgument("kind") { type = NavType.StringType }),
                        ) { entry ->
                            val kind =
                                OfflineListKind.entries.firstOrNull { it.name == entry.arguments?.getString("kind") }
                                    ?: return@composable
                            HomeListRoute(
                                request = HomeListRequest(title = stringResource(kind.title), downloaded = kind),
                                onBack = { navController.popBackStack() },
                                onAlbumClick = { album ->
                                    navigateDetail(Routes.ALBUM_DETAIL, "albumId", album.id, Routes.album(album.id, album.coverArt))
                                },
                                onArtistClick = { artist ->
                                    navigateDetail(
                                        Routes.ARTIST_DETAIL,
                                        "artistId",
                                        artist.id,
                                        Routes.artist(
                                            artist.id,
                                            artist.coverArt ?: artist.coverArts.firstOrNull(),
                                        ),
                                    )
                                },
                                onPlaylistClick = { playlist ->
                                    navigateDetail(Routes.PLAYLIST_DETAIL, "playlistId", playlist.id, Routes.playlist(playlist.id))
                                },
                                onViewAlbum = { albumId -> navigateDetail(Routes.ALBUM_DETAIL, "albumId", albumId, Routes.album(albumId)) },
                                onViewArtist = { artistId ->
                                    navigateDetail(Routes.ARTIST_DETAIL, "artistId", artistId, Routes.artist(artistId))
                                },
                                onGenreClick = { genre -> navController.navigate(Routes.homeGenre(genre)) },
                                onDecadeClick = { decade -> navController.navigate(Routes.homeDecade(decade)) },
                                contextMenuHost = contextMenuHost,
                                setStar = libraryRepository::star,
                            )
                        }
                        composable(Routes.ADD_SERVER) {
                            AddSourceRoute(
                                onSaved = { navController.popBackStack() },
                                onBack = { navController.popBackStack() },
                                dismissals = contextMenuHost.dismissals,
                            )
                        }
                        composable(
                            route = Routes.EDIT_SERVER,
                            arguments = listOf(navArgument("sourceId") { type = NavType.LongType }),
                        ) { entry ->
                            AddSourceRoute(
                                onSaved = { navController.popBackStack() },
                                onBack = { navController.popBackStack() },
                                sourceId = entry.arguments?.getLong("sourceId"),
                                dismissals = contextMenuHost.dismissals,
                            )
                        }
                    }

                    AnimatedVisibility(
                        visible = showMiniPlayer,
                        enter = expandVertically(tween(MINI_PLAYER_ANIM_MS), expandFrom = Alignment.Bottom),
                        exit = shrinkVertically(tween(MINI_PLAYER_ANIM_MS), shrinkTowards = Alignment.Bottom),
                    ) {
                        val positionMs by playbackController.positionMs.collectAsStateWithLifecycle()
                        val miniArt = playbackController.coverArt(playback.item, thumbnail = true)
                        MiniPlayer(
                            state = playback,
                            positionMs = positionMs,
                            coverArt = miniArt,
                            artwork = artwork,
                            onExpand = { settleNowPlaying(true) },
                            onPlayPause = playbackController::togglePlayPause,
                            onNext = playbackController::next,
                            navigationBarFraction = { 1f - barFraction.value },
                            onExpandDrag = { dragUpPx ->
                                nowPlayingOpen = true
                                settleJob?.cancel()
                                if (miniPlayerTopPx > 0f) {
                                    nowPlayingProgress = (dragUpPx / miniPlayerTopPx).coerceIn(0f, 1f)
                                }
                            },
                            onExpandRelease = { velocity -> settleNowPlaying(nowPlayingProgress > 0.05f || velocity < -FLING_VELOCITY) },
                            modifier = Modifier.onGloballyPositioned { miniPlayerTopPx = it.positionInRoot().y },
                        )
                    }

                    if (!barGone) {
                        MaeksterNavigationBar(
                            current = selectedTab,
                            onSelect = { tab ->
                                focusManager.clearFocus()
                                barVisibility.show()
                                navController.selectTab(tab, selectedTab)
                            },
                            modifier = Modifier.revealHeight { barFraction.value },
                        )
                    }

                    // With nothing playing and the bar away, keep the screens clear of the system navigation area.
                    if (!playerVisible && !keyboardUp) {
                        Spacer(
                            Modifier
                                .fillMaxWidth()
                                .layoutHeight { (systemNavigationBarPx * (1f - barFraction.value)).toInt() },
                        )
                    }
                }

                if (nowPlayingOpen) {
                    Box(
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    translationY = if (nowPlayingFadeOut) 0f else (1f - nowPlayingProgress) * miniPlayerTopPx
                                    alpha =
                                        if (nowPlayingFadeOut) nowPlayingProgress else (nowPlayingProgress / EXPAND_FADE).coerceAtMost(1f)
                                }.draggable(
                                    orientation = Orientation.Vertical,
                                    state =
                                        rememberDraggableState { delta ->
                                            settleJob?.cancel()
                                            if (miniPlayerTopPx > 0f) {
                                                nowPlayingProgress = (nowPlayingProgress - delta / miniPlayerTopPx).coerceIn(0f, 1f)
                                            }
                                        },
                                    onDragStopped = { velocity ->
                                        settleNowPlaying(nowPlayingProgress > 0.9f && velocity < FLING_VELOCITY)
                                    },
                                ),
                    ) {
                        NowPlayingRoute(
                            onBack = { settleNowPlaying(false) },
                            onQueue = { showingQueue = true },
                            onViewAlbum = { albumId ->
                                navigateDetail(Routes.ALBUM_DETAIL, "albumId", albumId, Routes.album(albumId))
                                fadeNowPlaying()
                            },
                            onViewArtist = { artistId ->
                                navigateDetail(Routes.ARTIST_DETAIL, "artistId", artistId, Routes.artist(artistId))
                                fadeNowPlaying()
                            },
                            contextMenuHost = contextMenuHost,
                            setStar = libraryRepository::star,
                            modifier = Modifier.fillMaxSize(),
                            showLyrics = showingLyrics,
                            onShowLyrics = { showingLyrics = it },
                        )
                    }

                    Box(
                        modifier =
                            Modifier
                                .align(Alignment.TopCenter)
                                .graphicsLayer {
                                    alpha = ((nowPlayingProgress - SCRIM_FADE_START) / (1f - SCRIM_FADE_START)).coerceIn(0f, 1f)
                                }.statusBarScrim(dark = true),
                    )
                }

                AnimatedVisibility(
                    visible = showingQueue,
                    enter = slideInVertically(initialOffsetY = { it }) + fadeIn(tween(OVERLAY_DURATION_MS)),
                    exit = slideOutVertically(targetOffsetY = { it }) + fadeOut(tween(OVERLAY_DURATION_MS)),
                ) {
                    val queueStoreOwner =
                        remember {
                            object : ViewModelStoreOwner {
                                override val viewModelStore = ViewModelStore()
                            }
                        }
                    DisposableEffect(queueStoreOwner) { onDispose { queueStoreOwner.viewModelStore.clear() } }
                    CompositionLocalProvider(LocalViewModelStoreOwner provides queueStoreOwner) {
                        ArtworkTheme(artwork) {
                            WhiteStatusBarIcons()
                            QueueRoute(
                                open = showingQueue,
                                onBack = { showingQueue = false },
                                modifier =
                                    Modifier
                                        .fillMaxSize()
                                        .graphicsLayer { translationY = queueBackProgress * QUEUE_BACK_PREVIEW * size.height },
                            )
                        }
                    }
                }

                contextMenuHost.target?.let { target ->
                    PinMenuRoute(
                        target = target,
                        actions = contextMenuHost.actions,
                        onDismiss = { contextMenuHost.dismiss() },
                        onInfo = { infoTarget = it },
                        onChooseArtists = { artistChooser = it },
                        onAddToPlaylist = { song -> addToPlaylist = AddToPlaylistRequest(song.sourceId, listOf(song.id)) },
                        onInstantMix = koinViewModel<com.subtracks.ui.components.MixMenuViewModel>()::start,
                    )
                }

                addToPlaylist?.let { request ->
                    AddToPlaylistRoute(request = request, onDismiss = { addToPlaylist = null })
                }

                quickPlaylistSong?.let { song ->
                    QuickPlaylistMenuRoute(
                        song = song,
                        onDismiss = { quickPlaylistSong = null },
                        onChoose = {
                            quickPlaylistSong = null
                            quickPlaylistPicker = song.sourceId
                        },
                        onAddToPlaylist = { chosen ->
                            quickPlaylistSong = null
                            addToPlaylist = AddToPlaylistRequest(chosen.sourceId, listOf(chosen.id))
                        },
                    )
                }

                quickPlaylistPicker?.let { sourceId ->
                    QuickPlaylistPickerRoute(sourceId = sourceId, onDismiss = { quickPlaylistPicker = null })
                }

                artistChooser?.let { artists ->
                    ArtistChooserSheet(
                        artists = artists,
                        onArtistClick = { artist ->
                            artistChooser = null
                            navigateDetail(
                                Routes.ARTIST_DETAIL,
                                "artistId",
                                artist.id,
                                Routes.artist(artist.id),
                            )
                        },
                        onDismiss = { artistChooser = null },
                    )
                }

                when (val target = infoTarget) {
                    is MenuTarget.Song -> {
                        val song = target.song
                        val genres by
                            remember(song.sourceId, song.id) { libraryRepository.songGenres(song.sourceId, song.id) }
                                .collectAsStateWithLifecycle(initialValue = emptyList())
                        SongInfoDialog(
                            song = song,
                            download = downloads[song.id],
                            localFile = downloadRepository.localFile(song.id),
                            streamEncoding = playbackController.currentAudioEncoding().takeIf { playback.item?.id == song.id },
                            onDismiss = { infoTarget = null },
                            genres = genres,
                        )
                    }

                    is MenuTarget.Album -> {
                        AlbumInfoDialog(
                            album = target.album,
                            download = target.download,
                            onDismiss = { infoTarget = null },
                        )
                    }

                    is MenuTarget.Artist -> {
                        ArtistInfoDialog(
                            artist = target.artist,
                            onDismiss = { infoTarget = null },
                        )
                    }

                    is MenuTarget.Playlist -> {
                        PlaylistInfoDialog(
                            playlist = target.playlist,
                            onDismiss = { infoTarget = null },
                        )
                    }

                    null -> {
                        Unit
                    }
                }

                // Messages appear just above the mini-player and navigation bar, over every screen and overlay.
                Box(
                    modifier =
                        Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .height(with(density) { contentHeightPx.toDp() }),
                ) {
                    SnackbarHost(snackbarHostState, Modifier.align(Alignment.BottomCenter))
                }
            }
        }
    }

    // The NavHost registers its back callback after ours, so on a pushed route it wins and pops the
    // route under the now playing overlay. Re-register ours on every navigation so it is the most
    // recent callback in the dispatcher and gets the back first. It is enabled only while an overlay
    // is open; otherwise the NavHost pops the route with its predictive animation.
    val backDispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    val backCallback =
        remember {
            OverlayBackCallback(
                target = { overlayBack(showingQueue, nowPlayingOpen, showingLyrics) },
                onPreview = { overlay, progress ->
                    when (overlay) {
                        OverlayBack.Queue -> {
                            queueBackProgress = progress
                        }

                        OverlayBack.NowPlaying -> {
                            settleJob?.cancel()
                            nowPlayingProgress = nowPlayingBackPreview(progress)
                        }

                        OverlayBack.Lyrics -> {
                            Unit
                        }
                    }
                },
                onCancel = { overlay ->
                    when (overlay) {
                        OverlayBack.Queue -> scope.launch { animate(queueBackProgress, 0f) { value, _ -> queueBackProgress = value } }
                        OverlayBack.NowPlaying -> settleNowPlaying(true)
                        OverlayBack.Lyrics -> Unit
                    }
                },
                onCommit = { overlay ->
                    when (overlay) {
                        OverlayBack.Queue -> showingQueue = false
                        OverlayBack.Lyrics -> showingLyrics = false
                        OverlayBack.NowPlaying -> settleNowPlaying(false)
                    }
                },
            )
        }
    SideEffect {
        backCallback.isEnabled = overlayBack(showingQueue, nowPlayingOpen, showingLyrics) != null
    }
    DisposableEffect(backDispatcher, currentRoute, showingQueue, nowPlayingOpen, showingLyrics) {
        backDispatcher?.addCallback(backCallback)
        onDispose { backCallback.remove() }
    }
}
