package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items as rowItems
import androidx.compose.material3.FilterChip
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.ui.components.ui.StickerImage
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.Sticker
import me.rerere.rikkahub.data.model.normalizeStickerGroupName
import me.rerere.rikkahub.ui.pages.setting.resolvedStickerGroups
import me.rerere.rikkahub.service.stickerDescriptionMatchesQuery
import me.rerere.rikkahub.ui.components.ui.StickerPreview
import me.rerere.rikkahub.ui.theme.LiquidGlassModalBottomSheet

internal fun List<Sticker>.filterStickers(group: String?, keyword: String): List<Sticker> {
    val query = keyword.trim()
    return filter { sticker ->
        val name = sticker.group.orEmpty().trim()
        (group == null || group == name) &&
            (query.isEmpty() || stickerDescriptionMatchesQuery(sticker.description, query, emotionTags = sticker.emotionTags)
                || name.contains(query, ignoreCase = true))
    }
}

internal fun stickerPickerGroups(stickers: List<Sticker>, savedGroups: List<String>): List<String> {
    val populated = stickers.map { normalizeStickerGroupName(it.group) }.toSet()
    return resolvedStickerGroups(stickers, savedGroups).filter { it in populated } +
        if (null in populated) listOf("") else emptyList()
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
internal fun StickerPicker(
    stickers: List<Sticker>,
    onDismiss: () -> Unit,
    onPick: (Sticker) -> Unit,
    savedGroups: List<String> = emptyList(),
) {
    val groups = remember(stickers, savedGroups) { stickerPickerGroups(stickers, savedGroups) }
    var selectedGroup by remember(groups) { mutableStateOf<String?>(null) }
    var keyword by remember { mutableStateOf("") }
    val visible = remember(stickers, selectedGroup, keyword) { stickers.filterStickers(selectedGroup, keyword) }
    var preview by remember { mutableStateOf<String?>(null) }
    var picked by remember { mutableStateOf(false) }
    LiquidGlassModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Text(
            text = stringResource(R.string.sticker_picker_title),
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
        )
        if (stickers.isNotEmpty()) {
            OutlinedTextField(
                value = keyword,
                onValueChange = { keyword = it },
                label = { Text(stringResource(R.string.sticker_picker_search)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            )
            if (groups.isNotEmpty()) {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    item {
                        FilterChip(
                            selected = selectedGroup == null,
                            onClick = { selectedGroup = null },
                            label = { Text(stringResource(R.string.sticker_picker_all)) },
                        )
                    }
                    rowItems(groups) { name ->
                        FilterChip(
                            selected = selectedGroup == name,
                            onClick = { selectedGroup = name },
                            label = { Text(if (name.isBlank()) stringResource(R.string.sticker_picker_ungrouped) else name) },
                        )
                    }
                }
            }
        }
        if (visible.isEmpty()) {
            Text(
                text = stringResource(if (stickers.isEmpty()) R.string.sticker_picker_empty else R.string.sticker_picker_no_matches),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().padding(20.dp),
            )
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(4),
                modifier = Modifier.fillMaxWidth().fillMaxHeight(.4f),
                contentPadding = PaddingValues(12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(visible, key = Sticker::id) { sticker ->
                    var failed by remember(sticker.url) { mutableStateOf(false) }
                    Box(
                        modifier = Modifier.aspectRatio(1f).clip(RoundedCornerShape(12.dp))
                            .combinedClickable(
                                role = Role.Button,
                                onClickLabel = stringResource(R.string.sticker_picker_send),
                                onLongClickLabel = stringResource(R.string.sticker_picker_preview),
                                onLongClick = { preview = sticker.url },
                                onClick = {
                                    if (!picked) {
                                        picked = true
                                        onPick(sticker)
                                    }
                                },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        StickerImage(
                            url = sticker.url,
                            description = sticker.description,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Fit,
                            showFailureIcon = false,
                            onLoaded = { failed = !it },
                        )
                        if (failed) {
                            Text(
                                text = sticker.description,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
        preview?.let { url ->
            StickerPreview(url) { preview = null }
        }
    }
}
