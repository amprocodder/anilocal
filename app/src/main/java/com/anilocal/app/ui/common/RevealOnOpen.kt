package com.anilocal.app.ui.common

import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.node.LayoutAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.requireDensity
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.relocation.bringIntoView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * For something that opens in place, like an expanding settings group: each time [open] turns true,
 * the list it's in scrolls just far enough to show all of it (what opened included), with [margin]
 * to spare below. If it's taller than the list, it stays in view from its top. Without this, a group
 * near the bottom of the screen opens off screen and the user has to scroll to find what they opened.
 *
 * Only an opening moves the list. Something already open when it's composed (restored state, or
 * scrolled back into view) leaves it alone, so it can't fight the user's own scrolling.
 */
fun Modifier.revealOnOpen(open: Boolean, margin: Dp = 16.dp): Modifier = this then RevealOnOpenElement(open, margin)

private data class RevealOnOpenElement(val open: Boolean, val margin: Dp) : ModifierNodeElement<RevealOnOpenNode>() {
    override fun create() = RevealOnOpenNode(open, margin)

    override fun update(node: RevealOnOpenNode) = node.update(open, margin)

    override fun InspectorInfo.inspectableProperties() {
        name = "revealOnOpen"
        properties["open"] = open
        properties["margin"] = margin
    }
}

private class RevealOnOpenNode(private var open: Boolean, private var margin: Dp) :
    Modifier.Node(), LayoutAwareModifierNode {
    private var size = IntSize.Zero
    private var reveal: Job? = null

    override fun onRemeasured(size: IntSize) {
        this.size = size
    }

    fun update(open: Boolean, margin: Dp) {
        val opened = open && !this.open
        this.open = open
        this.margin = margin
        if (!open) reveal?.cancel()
        if (!opened || !isAttached) return
        reveal?.cancel()
        reveal = coroutineScope.launch {
            withFrameNanos { }   // by the next frame, what opened has been laid out
            val marginPx = with(requireDensity()) { this@RevealOnOpenNode.margin.toPx() }
            bringIntoView { Rect(0f, 0f, size.width.toFloat(), size.height + marginPx) }
        }
    }
}
