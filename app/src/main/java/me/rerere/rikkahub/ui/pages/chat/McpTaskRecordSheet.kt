package me.rerere.rikkahub.ui.pages.chat

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import me.rerere.ai.ui.McpTaskStepKind
import me.rerere.ai.ui.McpTaskStepRecord
import me.rerere.ai.ui.UIMessageAnnotation.McpTaskRecord
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.rikkahub.data.mcp.cacheHitPercent
import me.rerere.rikkahub.data.mcp.compactProgress
import me.rerere.rikkahub.ui.components.message.mcpTaskTitle
import me.rerere.rikkahub.ui.components.message.formatCompactTokenCount
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun McpTaskRecordSheet(
    record: McpTaskRecord,
    compressing: Boolean,
    onFinish: () -> Unit,
    onRetry: () -> Unit,
    onSave: (String, (Boolean) -> Unit) -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by rememberSaveable(record.taskId) { mutableStateOf<String?>(null) }
    var saving by remember(record.taskId) { mutableStateOf(false) }
    var error by remember(record.taskId) { mutableStateOf<String?>(null) }
    var filter by rememberSaveable(record.taskId) { mutableStateOf<McpTaskStepKind?>(null) }
    val steps = remember(record.steps, filter) { record.steps.filter { filter == null || it.kind == filter } }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().imePadding(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        record.mcpTaskTitle(), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                    if (record.active) {
                        TextButton(onClick = onFinish) { Text("结束任务") }
                    }
                    IconButton(onClick = onDismiss) { Icon(HugeIcons.Cancel01, "关闭") }
                }
                Caption("共享当前窗口缓存 · 独立于滚动摘要 · 截图/大日志不留存")
            }
            item { TaskBilling(record) }
            item {
                TaskPanel {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("精简过程记忆", style = MaterialTheme.typography.titleSmall)
                            Caption("事件格式 · 独立注入")
                        }
                        if (draft == null) {
                            TextButton(onClick = {
                                error = null
                                draft = record.compactProgress()
                            }) { Text("编辑") }
                        }
                    }
                    val editing = draft
                    if (editing == null) {
                        TaskMemory(record.compactProgress())
                    } else {
                        OutlinedTextField(
                            value = editing, onValueChange = { draft = it },
                            label = { Text("编辑过程记忆") }, placeholder = { Text("- 事件名：内容") },
                            minLines = 3, maxLines = 8, modifier = Modifier.fillMaxWidth(),
                            enabled = !saving, isError = editing.length > 2000,
                            supportingText = { Text("${editing.length} / 2000") },
                        )
                        Row(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(enabled = !saving, onClick = { error = null; draft = null }) { Text("取消") }
                            Button(
                                enabled = !saving && editing.isNotBlank() && editing.length <= 2000,
                                onClick = {
                                    saving = true
                                    error = null
                                    onSave(editing.trim()) { saved ->
                                        saving = false
                                        if (saved) draft = null else error = "保存失败，请重试。"
                                    }
                                }
                            ) { Text(if (saving) "保存中" else "保存") }
                        }
                    }
                    if (compressing) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                            Caption("正在整理过程记忆…")
                        }
                    } else if (record.needsSummaryRetry()) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween) {
                            Caption("自动整理未完成")
                            TextButton(enabled = draft == null, onClick = onRetry) { Text("重试") }
                        }
                    }
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                    Caption("过程记忆就是下一轮真正注入给 AI 的文本。")
                }
            }
            item {
                Text("每一步动作时间线", style = MaterialTheme.typography.titleSmall)
                Caption("点击工具卡片展开详情，最多保留最近 120 步")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(null to "全部", McpTaskStepKind.TOOL to "工具动作", McpTaskStepKind.AI to "AI 发言")
                        .forEach { (kind, title) ->
                            FilterChip(
                                selected = filter == kind, onClick = { filter = kind },
                                label = { Text(title) }, shape = CircleShape,
                            )
                        }
                }
            }
            if (steps.isEmpty()) item { Caption("暂无对应记录") }
            items(steps, key = { it.id }) { step -> TaskStep(step) }
        }
    }
}

internal fun McpTaskRecord.needsSummaryRetry(): Boolean =
    !active && summary.isNullOrBlank() && (summaryFailed || steps.isNotEmpty() || rollingNotes.isNotEmpty())

@Composable
private fun Caption(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun TaskPanel(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }
}

@Composable
private fun TaskBilling(record: McpTaskRecord) {
    TaskPanel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("本次任务 Token 独立账单", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            Caption(if (record.active) "实时累计" else "本次汇总")
        }
        val metrics = listOf(
            "输入" to record.promptTokens, "缓存命中" to record.cachedTokens,
            "输出" to record.completionTokens, "总计" to record.totalTokens,
        )
        FlowRow(
            maxItemsInEachRow = 2,
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            metrics.forEachIndexed { index, (label, value) ->
                Column(
                    Modifier.weight(1f).background(MaterialTheme.colorScheme.surface, RoundedCornerShape(10.dp)).padding(10.dp)
                ) {
                    Caption(if (index == 1) "$label · ${record.cacheHitPercent}%" else label)
                    Text(
                        formatCompactTokenCount(value), style = MaterialTheme.typography.titleMedium,
                        color = if (index == 1) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
        LinearProgressIndicator(progress = { record.cacheHitPercent / 100f }, modifier = Modifier.fillMaxWidth())
        Caption("推理 ${record.inferenceCount} 轮 · 工具动作 ${record.toolCallCount} 次 · [PASS] ${record.passCount} 轮")
    }
}

@Composable
private fun TaskMemory(progress: String) {
    if (progress.isBlank()) {
        Caption("还没有重要进展")
        return
    }
    val accent = MaterialTheme.colorScheme.primary
    SelectionContainer {
        Text(
            buildAnnotatedString {
                progress.lines().filter(String::isNotBlank).forEachIndexed { index, line ->
                    if (index != 0) append("\n")
                    val content = line.trim().removePrefix("-").trimStart()
                    val colon = content.indexOf('：')
                    append("- ")
                    withStyle(SpanStyle(color = accent, fontWeight = FontWeight.Medium)) {
                        append(if (colon > 0) content.take(colon + 1) else "进展：")
                    }
                    append(if (colon > 0) content.drop(colon + 1) else content)
                }
            },
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

private val taskStepTime = DateTimeFormatter.ofPattern("HH:mm:ss")

@Composable
private fun TaskStep(step: McpTaskStepRecord) {
    val time = remember(step.timestampMs) {
        taskStepTime.format(Instant.ofEpochMilli(step.timestampMs).atZone(ZoneId.systemDefault()))
    }
    if (step.kind == McpTaskStepKind.AI) {
        TaskPanel {
            Caption("$time · AI 发言")
            SelectionContainer { Text(step.summaryText, style = MaterialTheme.typography.bodyMedium) }
        }
        return
    }
    var expanded by rememberSaveable(step.id) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val statusColor = when {
        !step.succeeded -> colors.error
        colors.surface.luminance() > 0.5f -> Color(0xFF146735)
        else -> Color(0xFF92E8A3)
    }
    Surface(
        shape = RoundedCornerShape(12.dp), color = colors.surfaceContainerHigh,
        border = BorderStroke(1.dp, if (!step.succeeded) colors.error.copy(alpha = 0.5f)
            else if (expanded) colors.primary else colors.outlineVariant),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Column(
                Modifier.fillMaxWidth().clickable(
                    role = Role.Button, onClickLabel = if (expanded) "收起详情" else "展开详情",
                    onClick = { expanded = !expanded },
                ).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Caption(time)
                    Box(Modifier.size(7.dp).background(statusColor, CircleShape))
                    Text(
                        step.toolName.orEmpty(),
                        Modifier.weight(1f).background(colors.surface, RoundedCornerShape(6.dp)).padding(4.dp),
                        style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace,
                        maxLines = if (expanded) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis,
                    )
                    Text(if (step.succeeded) "成功" else "失败", color = statusColor, style = MaterialTheme.typography.labelMedium)
                    Icon(if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01, null, Modifier.size(16.dp))
                }
                if (!expanded) Text(
                    step.argumentsJson?.takeIf { it.isNotBlank() && it != "{}" } ?: step.summaryText,
                    style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            if (expanded) StepDetails(step)
        }
    }
}

@Composable
private fun StepDetails(step: McpTaskStepRecord) {
    val context = LocalContext.current
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1800)
            copied = false
        }
    }
    Column(Modifier.padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val arguments = step.argumentsJson.orEmpty().ifBlank { "{}" }
        val output = step.outputText.orEmpty().ifBlank { "无文本返回" }
        CodeBlock("入参", arguments)
        CodeBlock("返回", output)
        step.trimNote?.let { Caption(if (it == "trimmedMediaOrLog") "截图未保留或长日志已截断" else it) }
        TextButton(
            modifier = Modifier.align(Alignment.End),
            onClick = {
                val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return@TextButton
                clipboard.setPrimaryClip(
                    ClipData.newPlainText("工具动作", "${step.toolName}\n入参\n$arguments\n返回\n$output")
                )
                copied = true
            },
        ) { Text(if (copied) "已复制" else "复制本步") }
    }
}

@Composable
private fun CodeBlock(label: String, code: String) {
    Caption(label)
    SelectionContainer {
        Text(
            code, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface, RoundedCornerShape(8.dp)).padding(10.dp),
        )
    }
}
