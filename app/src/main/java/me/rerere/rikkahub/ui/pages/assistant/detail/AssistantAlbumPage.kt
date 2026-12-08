package me.rerere.rikkahub.ui.pages.assistant.detail

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import java.time.YearMonth
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.repository.AssistantAlbumImage
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.ImagePreviewDialog
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf

@Composable
internal fun AssistantAlbumPage(id: String) {
    val vm: AssistantAlbumVM = koinViewModel(parameters = { parametersOf(id) })
    val images by vm.images.collectAsStateWithLifecycle()
    val deleting by vm.deleting.collectAsStateWithLifecycle()
    val deleteError by vm.deleteError.collectAsStateWithLifecycle()

    var previewKey by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDelete by remember { mutableStateOf<AssistantAlbumImage?>(null) }
    val months = remember(images) { images.orEmpty().groupBy { YearMonth.of(it.createdAt.year, it.createdAt.month.ordinal + 1) } }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.assistant_album_title)) },
                navigationIcon = { BackButton() },
            )
        },
    ) { padding ->
        when {
            images == null -> Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            months.isEmpty() -> Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                Text(
                    text = stringResource(R.string.assistant_album_empty),
                    modifier = Modifier.padding(24.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            else -> LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                contentPadding = padding + PaddingValues(12.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                months.forEach { (month, entries) ->
                    item(key = "month-$month", span = { GridItemSpan(maxLineSpan) }) {
                        Text(
                            text = stringResource(R.string.assistant_album_month, month.year, month.monthValue),
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                    }
                    items(entries, key = AssistantAlbumImage::stableKey) { image ->
                        AsyncImage(
                            model = image.imageUrl,
                            contentDescription = stringResource(
                                R.string.assistant_album_date,
                                image.createdAt.year, image.createdAt.month.ordinal + 1, image.createdAt.day,
                            ),
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .aspectRatio(1f)
                                .clip(MaterialTheme.shapes.medium)
                                .clickable { previewKey = image.stableKey },
                        )
                    }
                }
            }
        }
    }

    val previewImages = images.orEmpty()
    previewKey?.let { key ->
        if (images != null) {
            if (previewImages.isEmpty()) {
                LaunchedEffect(Unit) { previewKey = null }
            } else {
                val context = LocalContext.current
                val urls = remember(previewImages) { previewImages.map(AssistantAlbumImage::imageUrl) }
                val keys = remember(previewImages) { previewImages.map(AssistantAlbumImage::stableKey) }
                ImagePreviewDialog(
                    images = urls,
                    imageKeys = keys,
                    initialPage = previewImages.indexOfFirst { it.stableKey == key }.coerceAtLeast(0),
                    headerTitle = { index ->
                        val day = previewImages[index].createdAt
                        context.getString(R.string.assistant_album_date, day.year, day.month.ordinal + 1, day.day)
                    },
                    onDelete = if (deleting) null else { index -> pendingDelete = previewImages.getOrNull(index) },
                    onDismissRequest = { previewKey = null },
                )
            }
        }
    }

    pendingDelete?.let { image ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.assistant_album_delete_title)) },
            text = { Text(stringResource(R.string.assistant_album_delete_message)) },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    vm.delete(image)
                }) {
                    Text(stringResource(R.string.assistant_album_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
    deleteError?.let { message ->
        AlertDialog(
            onDismissRequest = vm::clearDeleteError,
            text = { Text(stringResource(message)) },
            confirmButton = {
                TextButton(onClick = vm::clearDeleteError) { Text(stringResource(android.R.string.ok)) }
            },
        )
    }
}
