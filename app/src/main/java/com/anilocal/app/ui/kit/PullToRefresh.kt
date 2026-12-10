package com.anilocal.app.ui.kit

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import com.anilocal.app.ui.theme.AppTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Pull down from the top to refresh. A downward drag that [content] can't scroll any further (a list
 * already at its top, through nested scroll) or that lands on something that doesn't scroll at all (a
 * header, an empty state) pulls a round indicator down from the box's top edge, its arc filling as it
 * nears the trigger point; let go past it and [onRefresh] runs, the indicator spinning at its rest
 * until [refreshing] turns false, then going back up. Let go short and it goes back up at once. The
 * content itself never moves, and while [refreshing] a pull does nothing.
 */
@Composable
fun PullToRefreshBox(
    refreshing: Boolean,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val currentOnRefresh by rememberUpdatedState(onRefresh)
    val currentRefreshing = rememberUpdatedState(refreshing)
    val state = remember(density, scope) {
        with(density) {
            PullState(
                scope, IndicatorSize.toPx(), TriggerDistance.toPx(), RestDistance.toPx(),
                isRefreshing = { currentRefreshing.value },
                onArmed = { haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate) },
            )
        }
    }
    // A refresh that started from a pull is already at rest; one that ends sends the indicator home.
    LaunchedEffect(state, refreshing) { if (!state.pulling) state.settle(if (refreshing) state.restPx else 0f) }

    val connection = remember(state) {
        object : NestedScrollConnection {
            // Scrolling back up while the indicator is out takes it in before the content scrolls.
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset =
                if (source == NestedScrollSource.UserInput && available.y < 0f && state.pulling) {
                    Offset(0f, state.pull(available.y))
                } else Offset.Zero

            // What the content couldn't scroll at its top pulls the indicator out.
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset =
                if (source == NestedScrollSource.UserInput && available.y > 0f) {
                    Offset(0f, state.pull(available.y))
                } else Offset.Zero

            // The release: a pull swallows the fling, so the list doesn't fling under the indicator.
            override suspend fun onPreFling(available: Velocity): Velocity =
                if (state.release(currentOnRefresh)) Velocity(0f, available.y) else Velocity.Zero
        }
    }

    Box(
        modifier
            .nestedScroll(connection)
            // Drags nothing inside took (children that scroll consume theirs first) pull too.
            .draggable(
                state = rememberDraggableState { delta -> state.pull(delta) },
                orientation = Orientation.Vertical,
                onDragStopped = { state.release(currentOnRefresh) },
            ),
    ) {
        content()
        // Clipped to the box, so the indicator comes out from under its top edge.
        Box(Modifier.matchParentSize().clipToBounds(), contentAlignment = Alignment.TopCenter) {
            Indicator(state, refreshing)
        }
    }
}

@Composable
private fun Indicator(state: PullState, refreshing: Boolean) {
    Surface(
        modifier = Modifier
            .size(IndicatorSize)
            .graphicsLayer {
                translationY = state.distance - state.sizePx
                alpha = if (state.distance > 0f) 1f else 0f
            },
        shape = CircleShape,
        color = AppTheme.colors.surfaceContainerHighest,
        border = BorderStroke(1.dp, AppTheme.colors.outlineVariant),
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (refreshing) {
                CircularProgressIndicator(Modifier.size(ArcSize), strokeWidth = ArcStroke)
            } else {
                val color = AppTheme.colors.tertiary
                Canvas(Modifier.size(ArcSize)) {
                    val progress = state.progress
                    if (progress <= 0f) return@Canvas
                    val stroke = ArcStroke.toPx()
                    drawArc(
                        color = color.copy(alpha = 0.4f + 0.6f * progress),
                        // Turns as it fills, so the pull reads as winding up the spinner.
                        startAngle = -90f + 180f * progress,
                        sweepAngle = 300f * progress,
                        useCenter = false,
                        topLeft = Offset(stroke / 2f, stroke / 2f),
                        size = Size(size.width - stroke, size.height - stroke),
                        style = Stroke(stroke, cap = StrokeCap.Round),
                    )
                }
            }
        }
    }
}

/**
 * Where the indicator is — [distance], how far its bottom edge sits below the box's top — and how far
 * the finger has pulled it. The finger's travel counts half, and past the trigger point less and less.
 */
private class PullState(
    private val scope: CoroutineScope,
    val sizePx: Float,
    private val triggerPx: Float,
    val restPx: Float,
    private val isRefreshing: () -> Boolean,
    private val onArmed: () -> Unit,
) {
    var distance by mutableFloatStateOf(0f)
        private set

    /** The finger's travel this pull, before resistance; > 0 while a pull is under way. */
    private var travel = 0f
    private var settling: Job? = null

    val pulling: Boolean get() = travel > 0f

    /** How close the pull is to the trigger point, 0..1. */
    val progress: Float get() = (distance / triggerPx).coerceIn(0f, 1f)

    /** Moves the pull by [delta] px of finger travel; returns how much of it was used. */
    fun pull(delta: Float): Float {
        if (isRefreshing()) return 0f
        val next = (travel + delta).coerceAtLeast(0f)
        val used = next - travel
        if (used == 0f) return 0f
        settling?.cancel()
        val wasArmed = distance >= triggerPx
        travel = next
        distance = resist(travel)
        if (!wasArmed && distance >= triggerPx) onArmed()
        return used
    }

    /** Ends a pull, refreshing if it got far enough; false if there was no pull to end. */
    fun release(onRefresh: () -> Unit): Boolean {
        if (!pulling) return false
        travel = 0f
        if (distance < triggerPx) {
            settle(0f)
            return true
        }
        onRefresh()
        settling?.cancel()
        settling = scope.launch {
            animateTo(restPx)
            // A caller that chose not to refresh (or was done before the indicator got there).
            if (!isRefreshing()) animateTo(0f)
        }
        return true
    }

    fun settle(to: Float) {
        settling?.cancel()
        settling = scope.launch { animateTo(to) }
    }

    private suspend fun animateTo(to: Float) {
        if (distance != to) animate(distance, to, animationSpec = tween(SETTLE_MS)) { value, _ -> distance = value }
    }

    private fun resist(travel: Float): Float {
        val d = travel * DRAG_RATE
        if (d <= triggerPx) return d
        val over = d - triggerPx
        return triggerPx + over / (1f + over / triggerPx)
    }

    private companion object {
        const val DRAG_RATE = 0.5f
        const val SETTLE_MS = 220
    }
}

private val IndicatorSize = 40.dp
private val ArcSize = 22.dp
private val ArcStroke = 2.5.dp
/** How far down the indicator has to come for a release to refresh. */
private val TriggerDistance = 80.dp
/** Where the indicator waits while refreshing. */
private val RestDistance = 64.dp
