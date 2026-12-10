package com.anilocal.app.ui.more

import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import com.anilocal.app.appViewModel
import com.anilocal.app.domain.model.SubtitleBackground
import com.anilocal.app.domain.model.SubtitleEdge
import com.anilocal.app.domain.model.SubtitleFont
import com.anilocal.app.domain.model.SubtitleOverlap
import com.anilocal.app.domain.model.SubtitleStyle
import com.anilocal.app.domain.repo.SettingsRepository
import com.anilocal.app.ui.icons.AppIcons
import com.anilocal.app.ui.kit.FilterChip
import com.anilocal.app.ui.kit.HorizontalDivider
import com.anilocal.app.ui.kit.Icon
import com.anilocal.app.ui.kit.Slider
import com.anilocal.app.ui.kit.Text
import com.anilocal.app.ui.kit.TextButton
import com.anilocal.app.ui.kit.TopBar
import com.anilocal.app.ui.player.CAPTION_TEXT_SIZE_FRACTION
import com.anilocal.app.ui.player.Captions
import com.anilocal.app.ui.player.typeface
import com.anilocal.app.ui.theme.AppTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Edits [SubtitleStyle]. The screen shows [pending] — the edit in progress — over the stored style,
 * so a slider drag previews live without a write per frame, and two quick edits can't build on a
 * stale stored value and undo each other.
 */
class SubtitleStyleViewModel(private val settings: SettingsRepository) : ViewModel() {
    private val pending = MutableStateFlow<SubtitleStyle?>(null)

    val style: StateFlow<SubtitleStyle> =
        combine(settings.subtitleStyle, pending) { stored, edit -> edit ?: stored }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SubtitleStyle())

    private val writes = ConflatedSetting(viewModelScope, settings::setSubtitleStyle)

    /** Change the style and save it. */
    fun update(transform: (SubtitleStyle) -> SubtitleStyle) {
        preview(transform)
        commit()
    }

    /** Change the style on screen only (a slider being dragged); [commit] saves it. */
    fun preview(transform: (SubtitleStyle) -> SubtitleStyle) {
        pending.value = transform(style.value)
    }

    fun commit() {
        pending.value?.let(writes::set)
    }

    fun reset() = update { SubtitleStyle() }
}

@kotlin.OptIn(ExperimentalLayoutApi::class)
@Composable
fun SubtitleStyleScreen(
    onBack: () -> Unit,
    vm: SubtitleStyleViewModel = appViewModel { SubtitleStyleViewModel(it.settings) },
) {
    val style by vm.style.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxSize()) {
        TopBar("Subtitle style", onBack = onBack) {
            TextButton(onClick = vm::reset, enabled = style != SubtitleStyle()) { Text("Reset") }
        }
        // The preview stays in view while the options scroll: beside them on a wide screen,
        // above them otherwise.
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().navigationBarsPadding()) {
            if (maxWidth > maxHeight && maxWidth >= 600.dp) {
                Row(Modifier.fillMaxSize()) {
                    Box(Modifier.weight(1f).fillMaxHeight().padding(16.dp), contentAlignment = Alignment.Center) {
                        SubtitlePreview(style, Modifier.aspectRatio(16f / 9f))
                    }
                    StyleOptions(style, vm, Modifier.weight(1f).fillMaxHeight())
                }
            } else {
                val previewMax = maxHeight * 0.4f
                Column(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                        SubtitlePreview(style, Modifier.widthIn(max = 600.dp).heightIn(max = previewMax).aspectRatio(16f / 9f))
                    }
                    HorizontalDivider()
                    StyleOptions(style, vm, Modifier.weight(1f).fillMaxWidth())
                }
            }
        }
    }
}

@kotlin.OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StyleOptions(style: SubtitleStyle, vm: SubtitleStyleViewModel, modifier: Modifier) {
    LazyColumn(
        modifier,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(22.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        item(key = "text", contentType = "group") {
            SettingsGroup("Text") {
                SliderRow(
                    title = "Size",
                    value = style.scale,
                    label = "${(style.scale * 100).roundToInt()}%",
                    range = 0.6f..2.0f,
                    // 0.6→2.0 in 5% increments: 28 intervals ⇒ 27 inner steps.
                    steps = 27,
                    onChange = { v -> vm.preview { it.copy(scale = v) } },
                    onDone = vm::commit,
                )
                RowDivider()
                OptionBlock("Font") {
                    ChipRow {
                        SubtitleFont.entries.forEach { font ->
                            val family = remember(font) { FontFamily(font.typeface()) }
                            FilterChip(
                                selected = style.font == font,
                                onClick = { vm.update { it.copy(font = font) } },
                                label = { Text(font.label, fontFamily = family) },
                            )
                        }
                    }
                }
                SwitchRow("Bold", null, style.bold, { on -> vm.update { it.copy(bold = on) } }, divider = true)
                RowDivider()
                OptionBlock("Colour") {
                    ColorSwatches(style.textColor) { c -> vm.update { it.copy(textColor = c) } }
                }
            }
        }

        item(key = "edge", contentType = "group") {
            SettingsGroup("Edge", "What sets the text off from the picture behind it.") {
                OptionBlock("Style") {
                    ChipRow {
                        SubtitleEdge.entries.forEach { edge ->
                            FilterChip(
                                selected = style.edge == edge,
                                onClick = { vm.update { it.copy(edge = edge) } },
                                label = { Text(edge.label) },
                            )
                        }
                    }
                }
                if (style.edge != SubtitleEdge.NONE) {
                    RowDivider()
                    OptionBlock("Colour") {
                        ColorSwatches(style.edgeColor) { c -> vm.update { it.copy(edgeColor = c) } }
                    }
                }
            }
        }

        item(key = "background", contentType = "group") {
            SettingsGroup("Background") {
                OptionBlock("Style") {
                    ChipRow {
                        SubtitleBackground.entries.forEach { bg ->
                            FilterChip(
                                selected = style.background == bg,
                                onClick = { vm.update { it.copy(background = bg) } },
                                label = { Text(bg.label) },
                            )
                        }
                    }
                }
                if (style.background != SubtitleBackground.NONE) {
                    RowDivider()
                    OptionBlock("Colour") {
                        ColorSwatches(style.backgroundColor) { c -> vm.update { it.copy(backgroundColor = c) } }
                    }
                    RowDivider()
                    SliderRow(
                        title = "Opacity",
                        value = style.backgroundOpacity,
                        label = "${(style.backgroundOpacity * 100).roundToInt()}%",
                        range = 0.1f..1f,
                        // 10→100% in 5% increments: 18 intervals ⇒ 17 inner steps.
                        steps = 17,
                        onChange = { v -> vm.preview { it.copy(backgroundOpacity = v) } },
                        onDone = vm::commit,
                    )
                }
            }
        }

        item(key = "position", contentType = "group") {
            SettingsGroup("Position") {
                SliderRow(
                    title = "Distance from bottom",
                    value = style.bottomMargin,
                    label = "${(style.bottomMargin * 100).roundToInt()}%",
                    range = 0f..SubtitleStyle.MAX_BOTTOM_MARGIN,
                    // 0→25% in 1% increments: 25 intervals ⇒ 24 inner steps.
                    steps = 24,
                    onChange = { v -> vm.preview { it.copy(bottomMargin = v) } },
                    onDone = vm::commit,
                )
                RowDivider()
                OptionBlock(
                    "Two lines at once",
                    "When a line appears while another is still showing — two people talking.",
                ) {
                    ChipRow {
                        SubtitleOverlap.entries.forEach { mode ->
                            FilterChip(
                                selected = style.overlap == mode,
                                onClick = { vm.update { it.copy(overlap = mode) } },
                                label = { Text(mode.label) },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** A titled block inside a group (chips, swatches), padded like the group's rows. */
@Composable
private fun OptionBlock(title: String, detail: String? = null, content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column {
            Text(title, style = AppTheme.type.bodyLarge)
            if (detail != null) Text(detail, style = AppTheme.type.bodySmall, color = AppTheme.colors.onSurfaceVariant)
        }
        content()
    }
}

@kotlin.OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChipRow(content: @Composable () -> Unit) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) { content() }
}

/** A title and its current value over a [Slider]; [onChange] follows the drag, [onDone] ends it. */
@Composable
private fun SliderRow(
    title: String,
    value: Float,
    label: String,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    onChange: (Float) -> Unit,
    onDone: () -> Unit,
) {
    Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = AppTheme.type.bodyLarge, modifier = Modifier.weight(1f))
            Text(label, style = AppTheme.type.bodyLarge.merge(TabularNumbers), color = AppTheme.colors.onSurfaceVariant)
        }
        Slider(value = value, onValueChange = onChange, onValueChangeFinished = onDone, valueRange = range, steps = steps)
    }
}

/** The caption colours on offer (ARGB) and their names. */
internal val SubtitleColors: List<Pair<Int, String>> = listOf(
    0xFFFFFFFF.toInt() to "White",
    0xFFFFE135.toInt() to "Yellow",
    0xFF5CE1E6.toInt() to "Cyan",
    0xFF69F0AE.toInt() to "Green",
    0xFFFF80AB.toInt() to "Pink",
    0xFFFF5252.toInt() to "Red",
    0xFF448AFF.toInt() to "Blue",
    0xFF9E9E9E.toInt() to "Grey",
    0xFF000000.toInt() to "Black",
)

/** The name of a caption colour, or "Custom" for one not on offer. */
internal fun subtitleColorName(argb: Int): String =
    SubtitleColors.firstOrNull { it.first == argb }?.second ?: "Custom"

@kotlin.OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ColorSwatches(selected: Int, onSelect: (Int) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SubtitleColors.forEach { (argb, name) ->
            val isSelected = argb == selected
            val color = Color(argb)
            Box(
                Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .border(2.dp, if (isSelected) AppTheme.colors.tertiary else Color.Transparent, CircleShape)
                    .clickable(role = Role.RadioButton) { onSelect(argb) }
                    .semantics {
                        contentDescription = name
                        this.selected = isSelected
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .size(30.dp)
                        .background(color, CircleShape)
                        .border(1.dp, AppTheme.colors.outline, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    if (isSelected) {
                        Icon(
                            AppIcons.Filled.Check,
                            null,
                            tint = if (color.luminance() > 0.5f) Color.Black else Color.White,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }
}

/**
 * A video frame showing two sample lines at once — one at the bottom, the second where a second
 * line goes — drawn by the player's own [Captions], at the SAME PHYSICAL SIZE as during playback.
 * The player sizes captions as [CAPTION_TEXT_SIZE_FRACTION] × scale of the video frame's height;
 * fullscreen, that frame is the screen's short side tall (or a 16:9 frame's height, on a screen
 * squarer than 16:9). Sizing the text as a fraction of this much smaller frame would be
 * proportionally right but physically tiny, so its pixel size is computed from that frame and pinned.
 */
@OptIn(UnstableApi::class)
@Composable
internal fun SubtitlePreview(style: SubtitleStyle, modifier: Modifier = Modifier) {
    val config = LocalConfiguration.current
    val shortSide = min(config.screenWidthDp, config.screenHeightDp).toFloat()
    val longSide = max(config.screenWidthDp, config.screenHeightDp).toFloat()
    val frameHeightDp = min(shortSide, longSide * 9f / 16f)
    val captionPx = with(LocalDensity.current) { (CAPTION_TEXT_SIZE_FRACTION * style.scale * frameHeightDp).dp.toPx() }
    val sample = remember {
        listOf(
            Cue.Builder().setText("Subtitles look like this").build(),
            Cue.Builder().setText("A second line at the same time").build(),
        )
    }
    Box(
        modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Brush.verticalGradient(listOf(Color(0xFF455A64), Color(0xFF1C242A), Color(0xFF000000)))),
    ) {
        Captions(sample, style, Modifier.fillMaxSize(), textSizePx = captionPx)
    }
}
