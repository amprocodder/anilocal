package com.anilocal.app.ui.player

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import com.anilocal.app.ui.theme.Motion
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Where a swipe down takes the player: one step out at a time. */
internal enum class SwipeKind {
    /** From fullscreen, anywhere on the player: out to the watch page. */
    ExitFullscreen,

    /** From the watch page, starting on the video: away to Home, which rises beneath it. */
    Home,
}

/** What the swipe tells the player screen as it goes (see [SwipeDownState]). */
internal interface SwipeDownEvents {
    /**
     * Whether leaving fullscreen glides the video to its place on the watch page (a tablet), so the
     * drag eases back over the glide, rather than snapping there (a phone, whose rotation is the
     * transition). Asked when the swipe lets go.
     */
    val exitGlides: Boolean

    /** A drag took hold. Swiping [SwipeKind.Home], the player still covers the screen; Home should come up beneath it. */
    fun onStart(kind: SwipeKind)

    /** The drag crossed the point past which letting go goes through with it. */
    fun onArmed()

    /** Let go short, and the player has sprung back into place. */
    fun onReturned()

    /** Let go to leave fullscreen ([SwipeKind.ExitFullscreen]): switch to the watch page now. */
    fun onExitFullscreen()

    /** Let go to go Home ([SwipeKind.Home]), and the player is off the bottom edge. */
    fun onGone()
}

/**
 * Swipe down, one step out at a time: fullscreen → the watch page → Home.
 *
 * Out of fullscreen ([SwipeKind.ExitFullscreen]) the video gives under the finger, shrinking a
 * little, but holds back more the further it's pulled — this step only goes as far as the watch
 * page. Let go far enough down ([EXIT_DISTANCE]) or with a downward fling and fullscreen is left;
 * otherwise it springs back.
 *
 * To Home ([SwipeKind.Home]) the video comes away under the finger: the point you grabbed stays
 * under it while the video shrinks, narrows to its own 16:9 frame (dropping any letterbox) and
 * rounds its corners, and Home rises out of the page behind it ([progress] drives that reveal). Let
 * go far enough down ([LEAVE_DISTANCE]) or with a downward fling and the player drops off the bottom
 * edge, carrying on from the release speed; otherwise it springs back.
 *
 * All of it is a transform of the video box's layer ([applyTo]): a uniform scale + move, which the
 * video's SurfaceView follows, and (to Home) a rounded clip, which its hole in the window follows
 * (what's drawn around it — Home — is opaque, so the video below the window shows only through the
 * hole). Nothing is re-laid out while it moves.
 */
@Stable
internal class SwipeDownState {
    enum class Phase { Idle, Dragging, Returning, Exiting, Leaving }

    var phase by mutableStateOf(Phase.Idle)
        private set

    /** What the current swipe does (or the last one did). */
    var kind by mutableStateOf(SwipeKind.Home)
        private set

    /** The player's size in px (fed from its layout). */
    var playerSize by mutableStateOf(Size.Zero)

    /** The video box, untransformed, in the player's px (fed from its layout). A swipe starts on it. */
    var videoBounds by mutableStateOf(Rect.Zero)

    /** True from the moment a drag takes hold until the video is back in place (or gone). */
    val engaged: Boolean get() = phase != Phase.Idle

    /**
     * How far Home is revealed: 0 = the video in place … 1 = shrunk to its smallest, Home in full.
     * Always 0 swiping out of fullscreen, which reveals nothing.
     */
    val progress: Float
        get() = if (kind != SwipeKind.Home || playerSize.height <= 0f) 0f
        else (position.y / (playerSize.height * REVEAL_DISTANCE)).coerceIn(0f, 1f)

    // How far the finger has pulled the video from its place, in px: the finger's while dragging,
    // then the animation's. Swiping Home the video moves by exactly this; out of fullscreen, by less.
    private var dragged by mutableStateOf(Offset.Zero)
    private val offset = Animatable(Offset.Zero, Offset.VectorConverter)
    private val position: Offset get() = if (phase == Phase.Dragging) dragged else offset.value

    // Where the drag started, in the video box's px: the point the video scales around.
    private var origin by mutableStateOf(Offset.Zero)

    private val armed: Boolean
        get() = position.y >= playerSize.height * if (kind == SwipeKind.Home) LEAVE_DISTANCE else EXIT_DISTANCE

    // Out of fullscreen the video's drop eases toward exitTravel however far it's pulled (pulled up,
    // the drag already gives only a little), and it shrinks toward EXIT_MIN_SCALE as it goes.
    private val exitTravel: Float get() = (playerSize.height * EXIT_TRAVEL).coerceAtLeast(1f)
    private val exitDrop: Float
        get() = position.y.let { if (it <= 0f) it else exitTravel * (1f - exp(-it / exitTravel)) }

    // The video's scale (around origin) and move from its place, as it's drawn now.
    private val shownScale: Float
        get() = when (kind) {
            SwipeKind.Home -> scale(progress)
            SwipeKind.ExitFullscreen -> 1f - (1f - EXIT_MIN_SCALE) * (exitDrop / exitTravel).coerceIn(0f, 1f)
        }
    private val shownOffset: Offset
        get() = when (kind) {
            SwipeKind.Home -> position
            SwipeKind.ExitFullscreen -> Offset(0f, exitDrop)
        }

    /** Where the video box is drawn now, in the player's px (ignoring the rounded clip). */
    private fun shownBounds(): Rect {
        val s = shownScale
        val pivot = videoBounds.topLeft + origin
        val move = shownOffset
        return Rect(pivot + (videoBounds.topLeft - pivot) * s + move, pivot + (videoBounds.bottomRight - pivot) * s + move)
    }

    /** Draws the video box where the swipe has it (in place when there's none). */
    fun applyTo(layer: GraphicsLayerScope) {
        if (phase == Phase.Idle) return
        with(layer) {
            val s = shownScale
            transformOrigin = TransformOrigin(origin.x / size.width, origin.y / size.height)
            scaleX = s
            scaleY = s
            translationX = shownOffset.x
            translationY = shownOffset.y
            if (kind == SwipeKind.Home) {
                val m = morph(progress)
                // Radius in the layer's own px, so it's CORNER on screen at any scale.
                shape = CardShape(lerp(Rect(Offset.Zero, size), frame(size), m), CORNER.toPx() * m / s)
                clip = true
            }
        }
    }

    /**
     * Follows a drag that sets off downward on the video, then settles it — run from the player's
     * pointerInput. [offered] is the swipe the player offers at that touch, or null for none.
     */
    suspend fun PointerInputScope.track(
        offered: () -> SwipeKind?,
        events: SwipeDownEvents,
    ): Unit = coroutineScope {
        var motion: Job? = null
        val tracker = VelocityTracker()
        val throwSpeed = THROW_VELOCITY.toPx()
        val maxSpeed = viewConfiguration.maximumFlingVelocity
        awaitEachGesture {
            // Not requiring an unconsumed down: the tap layer and buttons under the finger take the
            // down themselves, and only consume what they act on — a seek-bar drag cancels this.
            val down = awaitFirstDown(requireUnconsumed = false)
            if (phase == Phase.Exiting || phase == Phase.Leaving) return@awaitEachGesture
            val swipe = offered() ?: return@awaitEachGesture
            // Caught on its way back, it carries on as the swipe it was — where it's drawn now.
            if (phase == Phase.Returning && swipe != kind) return@awaitEachGesture
            if (!shownBounds().contains(down.position)) return@awaitEachGesture
            tracker.resetTracking()
            tracker.addPointerInputChange(down)
            // Only a drag that sets off more down than sideways; anything else is left to the taps.
            val slop = awaitTouchSlopOrCancellation(down.id) { change, over ->
                if (over.y > abs(over.x)) change.consume()
            } ?: return@awaitEachGesture
            tracker.addPointerInputChange(slop)

            val from = if (phase == Phase.Returning) offset.value else Offset.Zero
            motion?.cancel()
            if (phase == Phase.Idle) {
                kind = swipe
                origin = down.position - videoBounds.topLeft
                events.onStart(swipe)
            }
            dragged = from
            phase = Phase.Dragging
            var wasArmed = armed
            fun follow(at: Offset) {
                val d = from + at - down.position
                // Pulled up past where it started, it gives only a little.
                dragged = Offset(d.x, if (d.y < 0f) d.y * UPWARD_GIVE else d.y)
                if (armed != wasArmed) {
                    wasArmed = armed
                    if (wasArmed) events.onArmed()
                }
            }
            follow(slop.position)
            val completed = drag(slop.id) { change ->
                tracker.addPointerInputChange(change)
                follow(change.position)
                change.consume()
            }
            val velocity = if (!completed) Velocity.Zero else tracker.calculateVelocity().let {
                Velocity(it.x.coerceIn(-maxSpeed, maxSpeed), it.y.coerceIn(-maxSpeed, maxSpeed))
            }
            val through = completed && (velocity.y > throwSpeed || (armed && velocity.y > -throwSpeed))
            motion = launch {
                when {
                    !through -> settle(velocity, events)
                    kind == SwipeKind.Home -> leave(velocity, events)
                    else -> exitFullscreen(events)
                }
            }
        }
    }

    private suspend fun settle(velocity: Velocity, events: SwipeDownEvents) {
        phase = Phase.Returning
        offset.snapTo(dragged)
        offset.animateTo(
            Offset.Zero,
            spring(dampingRatio = RETURN_DAMPING, stiffness = Spring.StiffnessMediumLow),
            initialVelocity = Offset(velocity.x, velocity.y),
        )
        if (phase == Phase.Returning) {
            phase = Phase.Idle
            events.onReturned()
        }
    }

    /**
     * Leaves fullscreen from where the drag let go. A tablet's glide to the watch page starts from
     * the video in place, so the drag eases back over the same time and curve as the glide runs,
     * and the two meet there; a phone's layout switches at once (its rotation is the transition),
     * so the drag is dropped with it.
     */
    private suspend fun exitFullscreen(events: SwipeDownEvents) {
        phase = Phase.Exiting
        offset.snapTo(dragged)
        events.onExitFullscreen()
        if (events.exitGlides) offset.animateTo(Offset.Zero, tween(Motion.FULLSCREEN_MS, easing = Motion.Standard))
        else offset.snapTo(Offset.Zero)
        phase = Phase.Idle
    }

    /**
     * Drops the player off the bottom edge as a thrown thing falls: on from the release speed and
     * gathering pace, taking [Motion.PLAYER_SWIPE_OUT_MS] from a standstill (a fling is quicker), and
     * done the moment the video's top edge clears the screen.
     */
    private suspend fun leave(velocity: Velocity, events: SwipeDownEvents) {
        phase = Phase.Leaving
        val start = dragged
        offset.snapTo(start)
        val height = playerSize.height
        val box = videoBounds
        // The video's top edge at its smallest, fully narrowed: box.top + origin + (frame.top - origin) * scale + y.
        val endY = max(height * REVEAL_DISTANCE, height - box.top - origin.y - (frame(box.size).top - origin.y) * MIN_SCALE)
        val distance = endY - start.y
        if (distance > 0f) {
            val v0 = velocity.y.coerceAtLeast(0f) / 1000f                       // px/ms
            val t0 = Motion.PLAYER_SWIPE_OUT_MS.toFloat()
            val a = 2f * distance / (t0 * t0)                                    // px/ms²
            val duration = ((-v0 + sqrt(v0 * v0 + 2f * a * distance)) / a).coerceAtLeast(MIN_SWIPE_OUT_MS)
            // y(t) = v0·t + ½·a·t², as a fraction of the way over the duration.
            val linear = (v0 * duration / distance).coerceIn(0f, 1f)
            val fall = Easing { t -> linear * t + (1f - linear) * t * t }
            val drift = velocity.x / 1000f * duration / 2f
            offset.animateTo(Offset(start.x + drift, endY), tween(duration.roundToInt(), easing = fall))
        }
        events.onGone()
    }

    private companion object {
        /** Let go past this share of the player's height (not flicked back up) and fullscreen is left. */
        const val EXIT_DISTANCE = 0.15f

        /** Out of fullscreen, the video's drop eases toward this share of the height, however far it's pulled. */
        const val EXIT_TRAVEL = 0.25f

        /** And it shrinks toward this. */
        const val EXIT_MIN_SCALE = 0.85f

        /** Dragged this share of the player's height down, Home is fully revealed. */
        const val REVEAL_DISTANCE = 0.5f

        /** Let go past this share of the height (not flicked back up) and it leaves for Home. */
        const val LEAVE_DISTANCE = 0.2f

        /** A downward fling this fast goes through with either swipe from anywhere. */
        val THROW_VELOCITY = 1000.dp

        /** How small the video gets, fully dragged towards Home. */
        const val MIN_SCALE = 0.6f

        /** How far into the reveal it has narrowed to the video frame and rounded its corners. */
        const val MORPH_PROGRESS = 0.3f

        /** The card's corner radius on screen. */
        val CORNER = 20.dp

        /** Dragging up past the start moves it this much of the way. */
        const val UPWARD_GIVE = 0.25f

        /** Springing back overshoots a touch. */
        const val RETURN_DAMPING = 0.8f

        /** Even a hard fling stays on screen long enough to be seen leaving. */
        const val MIN_SWIPE_OUT_MS = 110f

        fun scale(p: Float) = 1f - (1f - MIN_SCALE) * p
        fun morph(p: Float) = (p / MORPH_PROGRESS).coerceIn(0f, 1f)

        /** Where a 16:9 video sits in a box of [size] (as the fullscreen glide has it). */
        fun frame(size: Size) = Rect(Offset.Zero, size).fitAspect(16f / 9f)
    }
}

/**
 * Swipe down out of fullscreen, then Home ([SwipeDownState]); [offered] is asked at each touch, so
 * read state in it.
 */
internal fun Modifier.swipeDown(state: SwipeDownState, offered: () -> SwipeKind?, events: SwipeDownEvents) =
    pointerInput(state) { with(state) { track(offered, events) } }

private class CardShape(private val rect: Rect, private val radius: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density) =
        Outline.Rounded(RoundRect(rect, CornerRadius(radius)))
}
