package com.anilocal.app.ui.player

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.text.BidiFormatter
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.text.TextUtils
import android.text.style.BackgroundColorSpan
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalDensity
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import com.anilocal.app.domain.model.SubtitleBackground
import com.anilocal.app.domain.model.SubtitleEdge
import com.anilocal.app.domain.model.SubtitleFont
import com.anilocal.app.domain.model.SubtitleOverlap
import com.anilocal.app.domain.model.SubtitleStyle
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Caption text size as a fraction of the video frame's height at scale 1 — what the player used
 *  before it drew its own captions (Media3 SubtitleView's default). */
const val CAPTION_TEXT_SIZE_FRACTION = 0.0533f

/**
 * Draws [cues] over the video frame this fills, in [style]. Text is [CAPTION_TEXT_SIZE_FRACTION] ×
 * the style's scale of the frame's height, unless [textSizePx] pins an absolute size (the Settings
 * preview). Embedded styling (fonts, colours, sizes) is ignored so every source's captions look the
 * same; bitmap cues (PGS/VobSub) are drawn where they say.
 *
 * Placement: a cue the source positions (a sign, a top-aligned line) goes where it says. Ordinary
 * dialogue — no position, WebVTT's default lines, SSA/SRT bottom alignment — sits [SubtitleStyle.bottomMargin]
 * above the bottom, and each line on screen keeps a slot of its own, so two lines showing at once
 * (two people talking) never draw over each other: the second goes to the top of the picture, or
 * just above the first ([SubtitleStyle.overlap]).
 */
@OptIn(UnstableApi::class)
@Composable
fun Captions(cues: List<Cue>, style: SubtitleStyle, modifier: Modifier = Modifier, textSizePx: Float? = null) {
    val density = LocalDensity.current.density
    val painter = remember(density) { CaptionPainter(density) }
    Spacer(
        modifier.drawBehind {
            val textSize = textSizePx ?: (CAPTION_TEXT_SIZE_FRACTION * style.scale * size.height)
            drawIntoCanvas { canvas ->
                painter.draw(canvas.nativeCanvas, cues, style, textSize, size.width.toInt(), size.height.toInt())
            }
        },
    )
}

/** The platform typeface for a caption font. */
fun SubtitleFont.typeface(bold: Boolean = false): Typeface {
    val weight = if (bold) Typeface.BOLD else Typeface.NORMAL
    val family = when (this) {
        // The system's own default, so a device-wide font choice still applies.
        SubtitleFont.DEFAULT -> return Typeface.create(Typeface.DEFAULT, weight)
        SubtitleFont.MEDIUM -> "sans-serif-medium"
        SubtitleFont.CONDENSED -> "sans-serif-condensed"
        SubtitleFont.SERIF -> "serif"
        SubtitleFont.MONOSPACE -> "monospace"
        SubtitleFont.CASUAL -> "casual"
        SubtitleFont.CURSIVE -> "cursive"
        SubtitleFont.SMALL_CAPS -> "sans-serif-smallcaps"
    }
    return Typeface.create(family, weight)
}

/**
 * The text/bitmap layout and drawing — a port of the parts of Media3's SubtitlePainter the app uses
 * (its edge types, the per-line background box), plus a whole-caption box and the dialogue slots.
 * The default style draws exactly what Media3's SubtitleView did.
 */
@OptIn(UnstableApi::class)
private class CaptionPainter(density: Float) {
    private val twoDp = (2f * density).roundToInt().toFloat()
    private val textPaint = TextPaint().apply { isAntiAlias = true; isSubpixelText = true }
    private val boxPaint = Paint().apply { isAntiAlias = true; style = Paint.Style.FILL }
    private val bitmapPaint = Paint().apply { isAntiAlias = true; isFilterBitmap = true }
    private val slots = DialogueSlots()
    private val typefaces = HashMap<Pair<SubtitleFont, Boolean>, Typeface>()

    fun draw(canvas: Canvas, cues: List<Cue>, style: SubtitleStyle, textSizePx: Float, width: Int, height: Int) {
        val dialogue = ArrayList<Cue>()
        val positioned = ArrayList<Cue>()
        for (cue in cues) {
            val bitmap = cue.bitmap
            when {
                bitmap != null -> drawBitmap(canvas, cue, bitmap, width, height)
                TextUtils.isEmpty(cue.text) -> Unit
                cue.isDialogue() -> dialogue.add(cue)
                else -> positioned.add(cue)
            }
        }
        // The same line twice at once (a converter's layered copies) is drawn once, not stacked.
        val lines = dialogue.distinctBy { it.text.toString() }
        val held = slots.update(lines.map { it.text.toString() }, SystemClock.uptimeMillis())
        if (textSizePx <= 0f || width <= 0 || height <= 0 || (lines.isEmpty() && positioned.isEmpty())) return

        textPaint.textSize = textSizePx
        textPaint.typeface = typefaces.getOrPut(style.font to style.bold) { style.font.typeface(style.bold) }

        // Source-positioned cues first, where they say; dialogue then keeps clear of them.
        val obstacles = ArrayList<RectF>()
        for (cue in positioned) {
            val block = layout(cue, style, textSizePx, width) ?: continue
            val top = sourceTop(cue, block, height)
            drawBlock(canvas, block, top, style, textSizePx, width)
            obstacles += RectF(block.left.toFloat(), top.toFloat(), (block.left + block.width).toFloat(), (top + block.height).toFloat())
        }
        if (lines.isEmpty()) return

        val blocks = lines.map { layout(it, style, textSizePx, width) }
        // A slot is a stack and a level in it: with TOP the first line on screen is at the bottom,
        // the second at the top, then each stack grows inward; with STACK they all build upward.
        val bottomStack = ArrayList<Int>()
        val topStack = ArrayList<Int>()
        held.indices.sortedBy { held[it] }.forEach { i ->
            if (style.overlap == SubtitleOverlap.TOP && held[i] % 2 == 1) topStack += i else bottomStack += i
        }
        val gap = (textSizePx * STACK_GAP_RATIO).roundToInt()
        var edge = height - (height * style.bottomMargin.coerceIn(0f, 1f)).toInt()
        for (i in bottomStack) {
            val block = blocks[i] ?: continue
            var top = edge - block.height
            // Climb above anything the source put in the way.
            obstacles.filter { it.overlapsColumns(block) }.sortedByDescending { it.bottom }.forEach { o ->
                if (top < o.bottom && top + block.height > o.top) top = o.top.toInt() - block.height
            }
            top = top.coerceAtLeast(0)
            drawBlock(canvas, block, top, style, textSizePx, width)
            edge = top - gap
        }
        edge = (height * TOP_MARGIN_FRACTION).toInt()
        for (i in topStack) {
            val block = blocks[i] ?: continue
            var top = edge
            obstacles.filter { it.overlapsColumns(block) }.sortedBy { it.top }.forEach { o ->
                if (top < o.bottom && top + block.height > o.top) top = o.bottom.toInt()
            }
            top = top.coerceAtMost(height - block.height).coerceAtLeast(0)
            drawBlock(canvas, block, top, style, textSizePx, width)
            edge = top + block.height + gap
        }
    }

    /** One text cue laid out at its horizontal place; its vertical place is decided by the caller. */
    private class TextBlock(
        val text: StaticLayout,
        val edge: StaticLayout,
        val left: Int,
        val width: Int,
        val height: Int,
        val firstLineHeight: Int,
    )

    private fun layout(cue: Cue, style: SubtitleStyle, textSizePx: Float, parentWidth: Int): TextBlock? {
        // Embedded styling is dropped: only the plain text is laid out.
        val plain = cue.text?.toString()?.let(::bidiWrap)
        if (TextUtils.isEmpty(plain)) return null
        val textPaddingX = (textSizePx * INNER_PADDING_RATIO + 0.5f).toInt()
        var availableWidth = parentWidth - textPaddingX * 2
        if (cue.size != Cue.DIMEN_UNSET) availableWidth = (availableWidth * cue.size).toInt()
        if (availableWidth <= 0) return null

        val alignment = cue.textAlignment ?: Layout.Alignment.ALIGN_CENTER
        val text = SpannableStringBuilder(plain)
        val edgeText = SpannableStringBuilder(plain)
        val boxColor = style.backgroundArgb
        if (style.background == SubtitleBackground.LINES && boxColor ushr 24 != 0) {
            // As Media3 does: with an outline (or raised/depressed) edge the box goes on the edge
            // layout, so it sits behind the edge; otherwise on the text itself.
            val target = when (style.edge) {
                SubtitleEdge.NONE, SubtitleEdge.DROP_SHADOW -> text
                else -> edgeText
            }
            target.setSpan(BackgroundColorSpan(boxColor), 0, target.length, Spanned.SPAN_PRIORITY)
        }
        resetPaint()
        val measure = staticLayout(text, availableWidth, alignment)
        var textWidth = 0
        for (i in 0 until measure.lineCount) textWidth = max(ceil(measure.getLineWidth(i)).toInt(), textWidth)
        if (cue.size != Cue.DIMEN_UNSET && textWidth < availableWidth) textWidth = availableWidth
        textWidth += textPaddingX * 2

        val textLeft: Int
        val textRight: Int
        if (cue.position != Cue.DIMEN_UNSET) {
            val anchor = (parentWidth * cue.position).roundToInt()
            val left = when (cue.positionAnchor) {
                Cue.ANCHOR_TYPE_END -> anchor - textWidth
                Cue.ANCHOR_TYPE_MIDDLE -> (anchor * 2 - textWidth) / 2
                else -> anchor
            }
            textLeft = max(left, 0)
            textRight = min(textLeft + textWidth, parentWidth)
        } else {
            textLeft = (parentWidth - textWidth) / 2
            textRight = textLeft + textWidth
        }
        textWidth = textRight - textLeft
        if (textWidth <= 0) return null

        val layout = staticLayout(text, textWidth, alignment)
        return TextBlock(
            text = layout,
            edge = staticLayout(edgeText, textWidth, alignment),
            left = textLeft,
            width = textWidth,
            height = layout.height,
            firstLineHeight = layout.getLineBottom(0) - layout.getLineTop(0),
        )
    }

    /** Where the source puts a positioned cue's top — Media3's line/anchor rules. */
    private fun sourceTop(cue: Cue, block: TextBlock, parentHeight: Int): Int {
        var textTop = if (cue.lineType == Cue.LINE_TYPE_FRACTION) {
            val anchor = (parentHeight * cue.line).roundToInt()
            when (cue.lineAnchor) {
                Cue.ANCHOR_TYPE_END -> anchor - block.height
                Cue.ANCHOR_TYPE_MIDDLE -> (anchor * 2 - block.height) / 2
                else -> anchor
            }
        } else if (cue.line >= 0) {
            (cue.line * block.firstLineHeight).roundToInt()
        } else {
            ((cue.line + 1) * block.firstLineHeight).roundToInt() + parentHeight - block.height
        }
        if (textTop + block.height > parentHeight) textTop = parentHeight - block.height
        else if (textTop < 0) textTop = 0
        return textTop
    }

    private fun drawBlock(canvas: Canvas, block: TextBlock, top: Int, style: SubtitleStyle, textSizePx: Float, parentWidth: Int) {
        val save = canvas.save()
        canvas.translate(block.left.toFloat(), top.toFloat())
        val boxColor = style.backgroundArgb
        if (style.background == SubtitleBackground.BOX && boxColor ushr 24 != 0) {
            // One rounded box around every line, as wide as the longest (but not past the frame).
            val layout = block.text
            var left = Float.MAX_VALUE
            var right = 0f
            for (i in 0 until layout.lineCount) {
                left = min(left, layout.getLineLeft(i))
                right = max(right, layout.getLineRight(i))
            }
            val padX = textSizePx * BOX_PADDING_RATIO
            val radius = textSizePx * BOX_CORNER_RATIO
            boxPaint.color = boxColor
            canvas.drawRoundRect(
                max(left - padX, -block.left.toFloat()), 0f,
                min(right + padX, (parentWidth - block.left).toFloat()), layout.height.toFloat(),
                radius, radius, boxPaint,
            )
        }

        resetPaint()
        val edgeColor = style.edgeColor
        when (style.edge) {
            SubtitleEdge.NONE -> Unit
            SubtitleEdge.OUTLINE, SubtitleEdge.THICK_OUTLINE -> {
                textPaint.strokeJoin = Paint.Join.ROUND
                textPaint.strokeWidth = if (style.edge == SubtitleEdge.THICK_OUTLINE) twoDp * 2 else twoDp
                textPaint.color = edgeColor
                textPaint.style = Paint.Style.FILL_AND_STROKE
                block.edge.draw(canvas)
            }
            SubtitleEdge.DROP_SHADOW -> textPaint.setShadowLayer(twoDp, twoDp, twoDp, edgeColor)
            SubtitleEdge.RAISED, SubtitleEdge.DEPRESSED -> {
                val raised = style.edge == SubtitleEdge.RAISED
                val offset = twoDp / 2f
                textPaint.color = style.textColor
                textPaint.style = Paint.Style.FILL
                textPaint.setShadowLayer(twoDp, -offset, -offset, if (raised) android.graphics.Color.WHITE else edgeColor)
                block.edge.draw(canvas)
                textPaint.setShadowLayer(twoDp, offset, offset, if (raised) edgeColor else android.graphics.Color.WHITE)
            }
        }
        textPaint.color = style.textColor
        textPaint.style = Paint.Style.FILL
        block.text.draw(canvas)
        textPaint.clearShadowLayer()
        canvas.restoreToCount(save)
    }

    private fun resetPaint() {
        textPaint.style = Paint.Style.FILL
        textPaint.clearShadowLayer()
    }

    private fun drawBitmap(canvas: Canvas, cue: Cue, bitmap: android.graphics.Bitmap, parentWidth: Int, parentHeight: Int) {
        if (cue.position == Cue.DIMEN_UNSET || cue.line == Cue.DIMEN_UNSET || cue.size == Cue.DIMEN_UNSET) return
        val anchorX = parentWidth * cue.position
        val anchorY = parentHeight * cue.line
        val width = (parentWidth * cue.size).roundToInt()
        if (width <= 0 || bitmap.width <= 0) return
        val height = if (cue.bitmapHeight != Cue.DIMEN_UNSET) (parentHeight * cue.bitmapHeight).roundToInt()
        else (width * (bitmap.height.toFloat() / bitmap.width)).roundToInt()
        val x = when (cue.positionAnchor) {
            Cue.ANCHOR_TYPE_END -> anchorX - width
            Cue.ANCHOR_TYPE_MIDDLE -> anchorX - width / 2
            else -> anchorX
        }.roundToInt()
        val y = when (cue.lineAnchor) {
            Cue.ANCHOR_TYPE_END -> anchorY - height
            Cue.ANCHOR_TYPE_MIDDLE -> anchorY - height / 2
            else -> anchorY
        }.roundToInt()
        canvas.drawBitmap(bitmap, null, Rect(x, y, x + width, y + height), bitmapPaint)
    }

    private fun RectF.overlapsColumns(block: TextBlock): Boolean =
        left < block.left + block.width && block.left < right

    /**
     * Right-to-left text is wrapped line by line with Unicode direction marks, exactly as Media3's
     * BidiUtils did, so neutral characters (punctuation at a line's edge) land where they always have.
     */
    private fun bidiWrap(text: String): String {
        if (!text.any { Character.getDirectionality(it).let { d -> d in RTL_DIRECTIONS } }) return text
        val eol = if (text.contains("\r\n")) "\r\n" else "\n"
        val formatter = BidiFormatter.getInstance()
        return text.split(eol).joinToString(eol) { formatter.unicodeWrap(it, TextDirectionHeuristics.LTR) }
    }

    private fun staticLayout(text: CharSequence, width: Int, alignment: Layout.Alignment): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, textPaint, width)
            .setAlignment(alignment)
            .setLineSpacing(0f, 1f)
            .setIncludePad(true)
            .build()

    private companion object {
        val RTL_DIRECTIONS = setOf(
            Character.DIRECTIONALITY_RIGHT_TO_LEFT,
            Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC,
            Character.DIRECTIONALITY_RIGHT_TO_LEFT_EMBEDDING,
            Character.DIRECTIONALITY_RIGHT_TO_LEFT_OVERRIDE,
        )
        const val INNER_PADDING_RATIO = 0.125f
        const val BOX_PADDING_RATIO = 0.3f
        const val BOX_CORNER_RATIO = 0.2f
        const val STACK_GAP_RATIO = 0.1f
        const val TOP_MARGIN_FRACTION = 0.05f
    }
}

/**
 * Ordinary dialogue rather than a cue the source placed: no line, WebVTT's default lines (Media3
 * numbers simultaneous ones -1, -2… from the bottom — one line apart, so a two-line caption still
 * overlapped the next), or a line in the bottom fifth (SSA's and SRT's bottom alignment).
 */
@OptIn(UnstableApi::class)
private fun Cue.isDialogue(): Boolean = when {
    verticalType != Cue.TYPE_UNSET -> false
    line == Cue.DIMEN_UNSET -> true
    lineType == Cue.LINE_TYPE_NUMBER -> line < 0
    else -> line >= BOTTOM_REGION
}

private const val BOTTOM_REGION = 0.8f

/**
 * Which slot each dialogue line on screen holds: a line keeps its slot until it goes, and a new line
 * takes the lowest free one — so the first line stays put at the bottom while a second shows, and a
 * line never jumps because another ended. The one exception is a line that only got a higher slot
 * because the previous one was still finishing — subtitles timed to overlap by a few frames, not two
 * people talking: it drops into the freed slot if that happens within [SETTLE_MS] of its showing.
 */
private class DialogueSlots {
    private class Held(var slot: Int, val since: Long)
    private val held = HashMap<String, Held>()

    /** The slot of each of [keys] (the lines on screen now, in the order they're listed). */
    fun update(keys: List<String>, now: Long): IntArray {
        held.keys.retainAll(keys.toSet())
        held.values.sortedBy { it.slot }.forEach { line ->
            if (now - line.since <= SETTLE_MS) {
                val free = lowestFree()
                if (free < line.slot) line.slot = free
            }
        }
        for (key in keys) if (key !in held) held[key] = Held(lowestFree(), now)
        return IntArray(keys.size) { held.getValue(keys[it]).slot }
    }

    private fun lowestFree(): Int {
        var slot = 0
        while (held.values.any { it.slot == slot }) slot++
        return slot
    }

    private companion object {
        const val SETTLE_MS = 350L
    }
}
