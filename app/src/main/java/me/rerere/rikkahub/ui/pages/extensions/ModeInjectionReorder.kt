package me.rerere.rikkahub.ui.pages.extensions

import androidx.compose.foundation.lazy.LazyListItemInfo
import me.rerere.rikkahub.data.model.PromptInjection

internal fun reorderModeInjections(
    injections: List<PromptInjection.ModeInjection>,
    from: LazyListItemInfo,
    to: LazyListItemInfo,
): List<PromptInjection.ModeInjection>? {
    // 固定置顶卡片也计入 LazyColumn 下标；按稳定 key 在当前数据中定位。
    val fromIndex = injections.indexOfFirst { it.id.toString() == from.key.toString() }
    val toIndex = injections.indexOfFirst { it.id.toString() == to.key.toString() }
    if (fromIndex < 0 || toIndex < 0 || fromIndex == toIndex) return null
    if (injections[fromIndex].folderId != injections[toIndex].folderId) return null

    val groupFolderId = injections[fromIndex].folderId
    val groupIndices = injections.indices.filter { injections[it].folderId == groupFolderId }
    val group = groupIndices.map(injections::get).toMutableList()
    val fromGroupIndex = groupIndices.indexOf(fromIndex)
    val toGroupIndex = groupIndices.indexOf(toIndex)
    group.add(toGroupIndex, group.removeAt(fromGroupIndex))

    var groupIndex = 0
    return injections.map { injection ->
        if (injection.folderId == groupFolderId) group[groupIndex++] else injection
    }
}
