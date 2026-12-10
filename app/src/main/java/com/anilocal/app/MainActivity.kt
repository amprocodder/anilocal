package com.anilocal.app

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.createSavedStateHandle
import com.anilocal.app.domain.model.ContinueWatching
import com.anilocal.app.ui.common.ContinueWatchingBar
import com.anilocal.app.ui.details.DetailsScreen
import com.anilocal.app.ui.downloads.DownloadsScreen
import com.anilocal.app.ui.explore.ExploreScreen
import com.anilocal.app.ui.extensions.ExtensionsScreen
import com.anilocal.app.ui.home.HomeScreen
import com.anilocal.app.ui.library.LibraryScreen
import com.anilocal.app.ui.more.MoreScreen
import com.anilocal.app.ui.more.SubtitleStyleScreen
import com.anilocal.app.ui.navigation.AppNavigation
import com.anilocal.app.ui.navigation.NavDisplay
import com.anilocal.app.ui.navigation.Route
import com.anilocal.app.ui.navigation.TopTab
import com.anilocal.app.ui.player.PlayerScreen
import com.anilocal.app.ui.player.PlayerViewModel
import com.anilocal.app.ui.player.playerViewModel
import com.anilocal.app.ui.source.SourcePreferencesScreen
import com.anilocal.app.ui.theme.AniLocalTheme
import com.anilocal.app.ui.kit.NavigationBar
import com.anilocal.app.ui.kit.NavigationBarItem
import com.anilocal.app.ui.kit.Surface
import com.anilocal.app.ui.theme.AppTheme
import com.anilocal.app.ui.theme.Motion
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    /**
     * Set by the screen on display to see hardware keys before focus routing does (the player's
     * Space bar = play/pause, which has to win over whatever button keyboard navigation focused;
     * Home's F = resume). Returns true to consume the event. Whoever sets it clears it on leaving,
     * only if it's still theirs, so screens handing over in one frame can't clear each other's.
     */
    var keyInterceptor: ((KeyEvent) -> Boolean)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent { AniLocalTheme { AppRoot() } }
    }

    // androidx.core's ComponentActivity tags its override of this framework method library-internal;
    // overriding and calling Activity.dispatchKeyEvent is ordinary, so lint's RestrictedApi is wrong.
    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        keyInterceptor?.invoke(event) == true || super.dispatchKeyEvent(event)
}

@Composable
private fun AppRoot() {
    val appVm: AppViewModel = appViewModel { AppViewModel(it.mal, it.progress) }
    // MAL sync on every app open: each time the app comes to the foreground, not just when the
    // activity is created — since Android 12, Back and Home leave it alive, so reopening the app
    // rarely creates it again.
    LifecycleStartEffect(appVm) {
        appVm.onAppOpen()
        onStopOrDispose { }
    }
    val resumeItem by appVm.resumeBar.collectAsStateWithLifecycle()
    val nav: AppNavigation = appViewModel { AppNavigation(createSavedStateHandle()) }
    val navigator = nav.navigator
    val current = navigator.current
    // The bar shows on a tab's root screen only; the player is fullscreen/immersive, so it bleeds
    // under where the system bars were and gets no inset padding.
    val showBottomBar = navigator.atTabRoot
    val isPlayer = current.route is Route.Player

    // The bottom bar (resume bar + tabs) gets out of the player's way: it sinks off the bottom edge
    // as the player rises over the screen, and rises back as the player sinks away. It slides over
    // the screen's bottom edge and claims its space only once fully up, so the screen above it is
    // re-laid out once, not every frame. Every other change shows or hides it at once, as before.
    // 1 = in place, 0 = below the screen.
    val barSlide = remember { Animatable(1f) }
    val barUp by remember { derivedStateOf { barSlide.value >= 1f } }
    // The player opened over the bar: it stays on screen until it has sunk away.
    var barSinking by remember { mutableStateOf(false) }
    LaunchedEffect(isPlayer) {
        when {
            isPlayer -> try {
                if (barSinking) barSlide.animateTo(0f, tween(BAR_SINK_MS, easing = Motion.Accelerate))
                else barSlide.snapTo(0f)
            } finally {
                barSinking = false
            }
            showBottomBar -> barSlide.animateTo(1f, tween(Motion.PLAYER_CLOSE_MS, easing = Motion.Standard))
            else -> barSlide.snapTo(1f)
        }
    }
    // Swiping the player down to Home brings the bar up with Home, as far as the swipe has gone. It's
    // kept in step here so that landing on Home carries on from where it is; let go short, and it's
    // back under the player.
    val revealing = navigator.revealed != null
    LaunchedEffect(revealing) {
        if (revealing) snapshotFlow { navigator.revealProgress }.collect { barSlide.snapTo(it) }
        else if (isPlayer) barSlide.snapTo(0f)
    }

    // The resume bar's episode is the likeliest thing to be played next: once the app is open and
    // its first screen has settled, build that episode's player off screen — resolved, buffered and
    // paused at the saved position — so Resume just carries on, no loading (AppNavigation keeps it,
    // as it keeps a closed player). Rebuilt once its link may have expired; released whenever the
    // app leaves the foreground, so no decoder or buffer is held in the background.
    val graph = appGraph()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val warmRoute = resumeItem?.takeUnless { isPlayer }?.let { Route.Player(it.anime.id, it.episodeNumber, it.positionMs) }
    LaunchedEffect(warmRoute) {
        val route = warmRoute ?: return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            delay(WARM_UP_DELAY_MS)
            while (true) {
                nav.warmUp(route, PlayerViewModel::class, WARM_UP_MAX_AGE_MS) { playerViewModel(graph, route, startHidden = true) }
                delay(WARM_UP_MAX_AGE_MS)
            }
        }
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) nav.releaseWarm() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    // A second tap landing on the screen under the rising player must not stack another player.
    val openPlayer: (Route.Player) -> Unit = { route ->
        if (navigator.current.route !is Route.Player) {
            barSinking = navigator.atTabRoot
            navigator.navigate(route)
        }
    }
    val resumeFromBar: (ContinueWatching) -> Unit = { item ->
        openPlayer(Route.Player(item.anime.id, item.episodeNumber, item.positionMs))
    }

    // A hardware keyboard's F on Home resumes the resume bar's episode, as tapping the bar does
    // (the player opens fullscreen). Home has no text field for the key to be typed into; with no
    // bar showing, F passes through. The player installs its own keys once it's up.
    val host = LocalActivity.current as? MainActivity
    val homeResume = resumeItem.takeIf { current.route == Route.Home }
    DisposableEffect(host, homeResume) {
        val item = homeResume
        if (host == null || item == null) return@DisposableEffect onDispose {}
        val onKey: (KeyEvent) -> Boolean = onKey@{ event ->
            if (event.keyCode != KeyEvent.KEYCODE_F || !event.hasNoModifiers()) return@onKey false
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) resumeFromBar(item)
            true
        }
        host.keyInterceptor = onKey
        onDispose { if (host.keyInterceptor === onKey) host.keyInterceptor = null }
    }

    // Vertical insets are handled per-screen so edge-to-edge art (Home hero, Details header) can
    // draw under the status bar while other screens use statusBarsPadding() (or their own top
    // bar). Horizontal bars/cutouts (landscape 3-button nav, corner cutouts) are padded here for
    // every screen but the player — no screen wants content under those — and per screen, so one
    // showing beneath the player (as it opens, closes, or is swiped away to Home) already sits
    // where it will once the player has gone.
    // Surface: the screen's background and default content colour (what Material's Scaffold gave).
    Surface(Modifier.fillMaxSize(), color = AppTheme.colors.background) {
        Column(Modifier.fillMaxSize()) {
            val sideInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Horizontal)
            Box(Modifier.weight(1f)) {
                NavDisplay(nav, modifier = Modifier.fillMaxSize()) { entry ->
                    val openDetail: (String) -> Unit = { navigator.navigate(Route.Detail(it)) }
                    val play: (String, Int) -> Unit = { animeId, ep -> openPlayer(Route.Player(animeId, ep)) }
                    val resume: (String, Int, Long) -> Unit = { id, ep, pos -> openPlayer(Route.Player(id, ep, pos)) }
                    Box(
                        Modifier.fillMaxSize().then(if (entry.route is Route.Player) Modifier else Modifier.windowInsetsPadding(sideInsets)),
                        propagateMinConstraints = true,
                    ) {
                        when (val route = entry.route) {
                            Route.Home -> HomeScreen(
                                onOpen = openDetail,
                                onResume = resume,
                                onExplore = { navigator.selectTab(TopTab.Explore) },
                            )
                            Route.Explore -> ExploreScreen(onOpen = openDetail)
                            Route.Library -> LibraryScreen(onOpen = openDetail)
                            Route.Downloads -> DownloadsScreen(onPlay = play)
                            Route.Settings -> MoreScreen(
                                onBrowseExtensions = { navigator.navigate(Route.Extensions) },
                                onConfigureSource = { navigator.navigate(Route.SourcePreferences(it)) },
                                onSubtitleStyle = { navigator.navigate(Route.SubtitleStyle) },
                            )
                            Route.Extensions -> ExtensionsScreen(onBack = { navigator.back() })
                            is Route.SourcePreferences -> SourcePreferencesScreen(route.sourceId, onBack = { navigator.back() })
                            Route.SubtitleStyle -> SubtitleStyleScreen(onBack = { navigator.back() })
                            is Route.Detail -> DetailsScreen(
                                animeId = route.animeId,
                                onPlay = play,
                                onResume = resume,
                                onOpenDetail = openDetail,
                                onBack = { navigator.back() },
                            )
                            is Route.Player -> PlayerScreen(
                                route = route,
                                // False while it slides away on close: Back then belongs to the screen beneath.
                                active = entry.id == navigator.current.id,
                                onBack = { navigator.back() },
                                // Kept on the route so a restored stack reopens the episode that was playing.
                                onEpisodeChanged = { id, ep -> navigator.update(entry.id, route.copy(animeId = id, episode = ep, startMs = 0L)) },
                                // Swiping the watch page's video down drags it away to Home, shown beneath it.
                                onRevealHome = navigator::revealHome,
                                onCancelReveal = navigator::cancelReveal,
                                onGoHome = navigator::goHome,
                            )
                        }
                    }
                }
            }
            if (showBottomBar || barSinking || revealing) {
                Box(
                    Modifier.layout { measurable, constraints ->
                        val bar = measurable.measure(constraints)
                        val claimed = if (barUp && showBottomBar) bar.height else 0
                        // Read straight from the swipe while it's on, so the bar moves in the same frame.
                        val slide = if (revealing) navigator.revealProgress else barSlide.value
                        layout(bar.width, claimed) {
                            bar.place(0, claimed - (bar.height * slide).roundToInt())
                        }
                    },
                ) {
                    Column {
                        resumeItem?.let { item ->
                            ContinueWatchingBar(
                                item = item,
                                onResume = { resumeFromBar(item) },
                                onDismiss = appVm::dismissBar,
                            )
                        }
                        NavigationBar {
                            TopTab.entries.forEach { tab ->
                                NavigationBarItem(
                                    // Rising with Home under a swipe, it's Home's bar already.
                                    selected = (if (revealing) TopTab.Home else navigator.tab) == tab,
                                    onClick = { navigator.selectTab(tab) },
                                    icon = tab.icon,
                                    label = tab.label,
                                )
                            }
                        }
                    }
                    // Sinking under the player (or rising with a swipe still under way): it takes no
                    // taps (a tab switch would strand the player).
                    if (!showBottomBar) {
                        Box(Modifier.matchParentSize().pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } })
                    }
                }
            }
        }
    }
}

/** The bottom bar sinking away under the opening player — quicker than the player's rise, so it's
 *  gone by the time the player has covered the screen. */
private const val BAR_SINK_MS = 200

/** The resume bar's episode is warmed up this long after the app opens, once its first screen has settled. */
private const val WARM_UP_DELAY_MS = 1_500L

/** A warmed-up player older than this is rebuilt: its link (tokenized, short-lived) may have expired. */
private const val WARM_UP_MAX_AGE_MS = 600_000L
