package com.anilocal.app.domain.model

/**
 * How captions look and where they sit (Settings → Subtitle style). The defaults are the look the
 * player always had: white text, a black outline, a translucent black box behind each line. Colours
 * are ARGB.
 */
data class SubtitleStyle(
    /** Text-size multiplier (1.0 = default). */
    val scale: Float = 1f,
    val font: SubtitleFont = SubtitleFont.DEFAULT,
    val bold: Boolean = false,
    val textColor: Int = WHITE,
    val edge: SubtitleEdge = SubtitleEdge.OUTLINE,
    /** Colour of the outline/shadow. */
    val edgeColor: Int = BLACK,
    val background: SubtitleBackground = SubtitleBackground.LINES,
    val backgroundColor: Int = BLACK,
    /** Opacity of the background, 0..1. */
    val backgroundOpacity: Float = DEFAULT_BACKGROUND_OPACITY,
    /** Gap between the bottom of the video and the lowest caption, as a fraction of its height. */
    val bottomMargin: Float = DEFAULT_BOTTOM_MARGIN,
    /** Where a line that shows while another is already on screen goes. */
    val overlap: SubtitleOverlap = SubtitleOverlap.TOP,
) {
    /** [backgroundColor] with [backgroundOpacity] as its alpha. */
    val backgroundArgb: Int
        get() = ((backgroundOpacity.coerceIn(0f, 1f) * 255 + 0.5f).toInt() shl 24) or (backgroundColor and 0xFFFFFF)

    companion object {
        const val WHITE: Int = 0xFFFFFFFF.toInt()
        const val BLACK: Int = 0xFF000000.toInt()
        /** 160/255: the box the player always drew. */
        const val DEFAULT_BACKGROUND_OPACITY: Float = 160f / 255f
        const val DEFAULT_BOTTOM_MARGIN: Float = 0.08f
        const val MAX_BOTTOM_MARGIN: Float = 0.25f
    }
}

/** Caption typefaces — the families every Android device ships (the system caption settings' list). */
enum class SubtitleFont(val label: String) {
    DEFAULT("Default"),
    MEDIUM("Medium"),
    CONDENSED("Condensed"),
    SERIF("Serif"),
    MONOSPACE("Monospace"),
    CASUAL("Casual"),
    CURSIVE("Cursive"),
    SMALL_CAPS("Small caps"),
}

/** What sets the text off from the picture. */
enum class SubtitleEdge(val label: String) {
    NONE("None"),
    OUTLINE("Outline"),
    THICK_OUTLINE("Thick outline"),
    DROP_SHADOW("Shadow"),
    RAISED("Raised"),
    DEPRESSED("Depressed"),
}

/** The box behind the text: none, one hugging each line, or one around the whole caption. */
enum class SubtitleBackground(val label: String) {
    NONE("None"),
    LINES("Behind lines"),
    BOX("Box"),
}

/**
 * Where a caption goes when another is already showing (two people talking at once): to the top of
 * the picture, or stacked just above the first.
 */
enum class SubtitleOverlap(val label: String) {
    TOP("Top of screen"),
    STACK("Stacked above"),
}
