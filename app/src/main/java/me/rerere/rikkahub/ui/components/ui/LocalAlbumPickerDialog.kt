package me.rerere.rikkahub.ui.components.ui

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import java.time.YearMonth
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.AssistantAlbumImage
import me.rerere.rikkahub.data.repository.AssistantAlbumRepository
import me.rerere.rikkahub.ui.context.LocalSettings
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

@Composable
internal fun LocalAlbumPickerDialog(
    maxSelection: Int = 1,
    allowMultiple: Boolean = maxSelection > 1,
    onImagesSelected: (List<Uri>) -> Unit,
    onDismiss: () -> Unit,
) {
    val repository: AssistantAlbumRepository = koinInject()
    val filesManager: FilesManager = koinInject()
    val state = remember(repository, filesManager, maxSelection) {
        LocalAlbumPickerState(repository, filesManager, maxSelection.coerceAtLeast(1))
    }
    val groups by state.groups.collectAsStateWithLifecycle(initialValue = null)
    val assistants = LocalSettings.current.assistants.associateBy { it.id }
    val scope = rememberCoroutineScope()
    var openAlbumId by remember { mutableStateOf<Uuid?>(null) }
    val currentAlbum = groups?.firstOrNull { it.assistantId == openAlbumId }
    val multiSelect = allowMultiple
    fun select(images: List<AssistantAlbumImage>) {
        scope.launch {
            state.resolveSelection(images)?.let { uris ->
                onImagesSelected(uris)
                onDismiss()
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(if (openAlbumId == null) stringResource(R.string.local_album_picker_title)
                else localAlbumTitle(assistants[openAlbumId]))
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (openAlbumId != null) {
                    TextButton(onClick = { openAlbumId = null }, enabled = !state.resolving) {
                        Text(stringResource(R.string.local_album_back))
                    }
                }
                if (multiSelect) {
                    Text(stringResource(R.string.local_album_remaining, state.maxSelection - state.selected.size))
                }
                Box(Modifier.fillMaxWidth().height(360.dp)) {
                    when {
                        groups == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                        openAlbumId == null -> {
                            if (groups.orEmpty().isEmpty()) {
                                Text(stringResource(R.string.local_album_empty), Modifier.align(Alignment.Center))
                            } else {
                                LazyColumn {
                                    items(groups.orEmpty(), key = { it.assistantId.toString() }) { group ->
                                        val title = localAlbumTitle(assistants[group.assistantId])
                                        ListItem(
                                            headlineContent = { Text(title) },
                                            trailingContent = { Text(stringResource(R.string.local_album_image_count, group.images.size)) },
                                            modifier = Modifier.clickable(enabled = !state.resolving) { openAlbumId = group.assistantId },
                                        )
                                    }
                                }
                            }
                        }
                        else -> {
                            val months = remember(currentAlbum?.images) {
                                currentAlbum?.images.orEmpty().groupBy {
                                    YearMonth.of(it.createdAt.year, it.createdAt.month.ordinal + 1)
                                }.toSortedMap(compareByDescending { it })
                            }
                            if (months.isEmpty()) {
                                Text(stringResource(R.string.local_album_empty), Modifier.align(Alignment.Center))
                            } else {
                                LazyVerticalGrid(
                                    columns = GridCells.Fixed(3),
                                    contentPadding = PaddingValues(2.dp),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    months.forEach { (month, images) ->
                                        item(key = "month-$month", span = { GridItemSpan(maxLineSpan) }) {
                                            Text(stringResource(R.string.assistant_album_month, month.year, month.monthValue), Modifier.padding(vertical = 8.dp))
                                        }
                                        items(images, key = AssistantAlbumImage::stableKey) { image ->
                                            val selectedIndex = state.selected.indexOfFirst { it.stableKey == image.stableKey }
                                            LocalAlbumThumbnail(
                                                image = image,
                                                state = state,
                                                selectedNumber = if (selectedIndex >= 0) selectedIndex + 1 else null,
                                                enabled = !state.resolving && (!multiSelect || selectedIndex >= 0 || state.selected.size < state.maxSelection),
                                                onClick = { if (multiSelect) state.toggle(image) else select(listOf(image)) },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (state.unavailable) {
                    Text(stringResource(R.string.local_album_image_unavailable), color = MaterialTheme.colorScheme.error)
                }
                if (state.resolving) CircularProgressIndicator(Modifier.size(20.dp))
            }
        },
        confirmButton = {
            if (multiSelect) {
                TextButton(onClick = { select(state.selected.toList()) }, enabled = state.selected.isNotEmpty() && !state.resolving) {
                    Text(stringResource(R.string.local_album_confirm, state.selected.size))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) }
        },
    )
}

@Composable
private fun LocalAlbumThumbnail(
    image: AssistantAlbumImage,
    state: LocalAlbumPickerState,
    selectedNumber: Int?,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val uri by produceState<Uri?>(null, image.imageUrl) { value = state.resolveImage(image) }
    val description = stringResource(
        R.string.assistant_album_date,
        image.createdAt.year, image.createdAt.month.ordinal + 1, image.createdAt.day,
    )
    Box(
        Modifier.aspectRatio(1f).clip(MaterialTheme.shapes.small)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .semantics(mergeDescendants = true) {
                contentDescription = description
                selected = selectedNumber != null
            }
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        if (uri != null) {
            AsyncImage(model = uri, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize())
        }
        selectedNumber?.let { number ->
            Box(Modifier.align(Alignment.TopEnd).padding(4.dp).size(24.dp).clip(MaterialTheme.shapes.small).background(MaterialTheme.colorScheme.primary), contentAlignment = Alignment.Center) {
                Text(number.toString(), color = MaterialTheme.colorScheme.onPrimary)
            }
        }
    }
}

@Composable
private fun localAlbumTitle(assistant: Assistant?): String = if (assistant == null) {
    stringResource(R.string.local_album_deleted_assistant)
} else {
    stringResource(R.string.local_album_name, assistant.name.ifBlank {
        stringResource(R.string.assistant_page_default_assistant)
    })
}
