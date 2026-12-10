package com.anilocal.app.ui.common

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.anilocal.app.domain.model.Season
import com.anilocal.app.ui.icons.AppIcons
import com.anilocal.app.ui.kit.DropdownMenu
import com.anilocal.app.ui.kit.Icon
import com.anilocal.app.ui.kit.Surface
import com.anilocal.app.ui.kit.Text
import com.anilocal.app.ui.theme.AppTheme

/** True when [animeId] is one of [seasons], i.e. a season picker has something to show it in. */
fun List<Season>.hasSeason(animeId: String?): Boolean = animeId != null && any { it.anime.id == animeId }

/**
 * The season dropdown in the row above an episode list: "Season N" and a chevron. Its menu lists
 * every season — number, the entry's own title (sequels are often named "Part 2" or "Final Season",
 * so the number alone isn't enough), year and episode count — with a check on [selectedId].
 */
@Composable
fun SeasonPicker(
    seasons: List<Season>,
    selectedId: String,
    onSelect: (Season) -> Unit,
    modifier: Modifier = Modifier,
) {
    val selected = seasons.firstOrNull { it.anime.id == selectedId } ?: return
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        Surface(
            onClick = { open = true },
            shape = RoundedCornerShape(100.dp),
            color = AppTheme.colors.surfaceContainerHigh,
            border = BorderStroke(1.dp, AppTheme.colors.outlineVariant),
            modifier = Modifier
                .height(40.dp)
                .semantics { contentDescription = "Season ${selected.number}, choose a season" },
        ) {
            Row(
                Modifier.padding(start = 16.dp, end = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    "Season ${selected.number}",
                    style = AppTheme.type.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Icon(AppIcons.Filled.ExpandMore, null, modifier = Modifier.size(20.dp))
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            seasons.forEach { season ->
                SeasonRow(
                    season = season,
                    selected = season.anime.id == selectedId,
                    onClick = {
                        open = false
                        if (season.anime.id != selectedId) onSelect(season)
                    },
                )
            }
        }
    }
}

@Composable
private fun SeasonRow(season: Season, selected: Boolean, onClick: () -> Unit) {
    val meta = if (season.upcoming) "Upcoming" else listOfNotNull(
        season.year?.toString(),
        season.anime.episodes?.let { "$it ep${if (it == 1) "" else "s"}" },
    ).joinToString(" · ")
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) { this.selected = selected }
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(22.dp), contentAlignment = Alignment.Center) {
            if (selected) Icon(AppIcons.Filled.Check, null, tint = AppTheme.colors.tertiary, modifier = Modifier.size(20.dp))
        }
        Column(Modifier.weight(1f).widthIn(max = 280.dp), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Season ${season.number}",
                    style = AppTheme.type.bodyMedium,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    color = if (selected) AppTheme.colors.tertiary else AppTheme.colors.onSurface,
                    maxLines = 1,
                )
                if (meta.isNotEmpty()) {
                    Text(
                        meta,
                        style = AppTheme.type.labelSmall,
                        color = AppTheme.colors.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
            Text(
                season.anime.title,
                style = AppTheme.type.bodySmall,
                color = AppTheme.colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
