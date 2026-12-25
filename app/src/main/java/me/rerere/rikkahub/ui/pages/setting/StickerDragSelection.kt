package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.grid.LazyGridItemInfo
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal fun Modifier.stickerDragSelection(
    grid: LazyGridState,
    ids: List<String>,
    scope: CoroutineScope,
    readSelection: () -> Set<String>,
    onSelection: (Set<String>) -> Unit,
): Modifier = pointerInput(grid, ids) {
    var anchor: Int? = null
    var initialSelection = emptySet<String>()
    var pointer = Offset.Zero
    var lastEnd: Int? = null
    var edgeScroll: Job? = null

    fun selectThrough(end: Int) {
        val start = anchor ?: return
        if (end != lastEnd) {
            lastEnd = end
            onSelection(stickerDragSelection(ids, initialSelection, start, end))
        }
    }

    fun finish() {
        edgeScroll?.cancel()
        edgeScroll = null
        anchor = null
        lastEnd = null
    }

    try {
        detectDragGesturesAfterLongPress(
            onDragStart = { start ->
                val item = grid.layoutInfo.visibleItemsInfo.firstOrNull { it.distanceTo(start) == 0f }
                if (item != null) {
                    anchor = item.index
                    initialSelection = readSelection()
                    pointer = start
                    selectThrough(item.index)
                    val edge = 48.dp.toPx()
                    val speed = 260.dp.toPx()
                    edgeScroll = scope.launch {
                        var previous = withFrameNanos { it }
                        while (true) {
                            val frame = withFrameNanos { it }
                            val seconds = ((frame - previous) / 1_000_000_000f).coerceAtMost(0.05f)
                            previous = frame
                            val edgeWidth = minOf(edge, size.height / 2f)
                            if (edgeWidth <= 0f) continue
                            val direction = when {
                                pointer.y < edgeWidth -> (pointer.y / edgeWidth - 1f).coerceAtLeast(-1f)
                                pointer.y > size.height - edgeWidth ->
                                    ((pointer.y - size.height + edgeWidth) / edgeWidth).coerceAtMost(1f)
                                else -> 0f
                            }
                            if (direction != 0f && grid.scrollBy(direction * speed * seconds) != 0f) {
                                grid.layoutInfo.visibleItemsInfo.minByOrNull { it.distanceTo(pointer) }
                                    ?.let { selectThrough(it.index) }
                            }
                        }
                    }
                }
            },
            onDragEnd = ::finish,
            onDragCancel = ::finish,
            onDrag = { change, _ ->
                if (anchor != null) {
                    pointer = change.position
                    grid.layoutInfo.visibleItemsInfo.minByOrNull { it.distanceTo(pointer) }
                        ?.let { selectThrough(it.index) }
                    change.consume()
                }
            },
        )
    } finally {
        finish()
    }
}

private fun LazyGridItemInfo.distanceTo(point: Offset): Float {
    val dx = point.x - point.x.coerceIn(offset.x.toFloat(), (offset.x + size.width).toFloat())
    val dy = point.y - point.y.coerceIn(offset.y.toFloat(), (offset.y + size.height).toFloat())
    return dx * dx + dy * dy
}
