package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.Dispatchers

internal val LocalWidgetAnswer = compositionLocalOf<((String) -> Flow<String>)?> { null }

internal data class WidgetActions(val question: String, val label: String, val draft: String)

internal fun widgetActions(question: String?, label: String?, draft: String?): WidgetActions? {
    val prompt = question.orEmpty().trim().takeIf { it.length <= 4096 }.orEmpty()
    val text = draft.orEmpty().trim().take(WIDGET_PROMPT_MAX_LENGTH)
    if (prompt.isEmpty() && text.isEmpty()) return null
    val caption = label.orEmpty().trim().lineSequence().first().take(8).ifBlank { "回答" }
    return WidgetActions(prompt, caption, text)
}

@Composable
internal fun WidgetActionBar(actions: WidgetActions, fill: (String) -> Unit) {
    val ask = LocalWidgetAnswer.current ?: return
    var request by remember { mutableStateOf<Any?>(null) }
    val active = request
    val running = active != null
    var result by remember { mutableStateOf("") }
    var failed by remember { mutableStateOf(false) }

    // The surrounding action key disposes the old stream on a new selection or WebView release.
    if (running) {
        LaunchedEffect(active) {
            try {
                ask(actions.question).flowOn(Dispatchers.IO).collect { if (request === active) result = it }
                if (request === active) failed = result.isBlank()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (request === active) {
                    result = ""
                    failed = true
                }
            } finally {
                if (request === active) request = null
            }
        }
    }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (failed) {
            Text("暂时无法生成，请重试。", color = MaterialTheme.colorScheme.error)
        } else if (running || result.isNotBlank()) {
            Text(
                result.ifBlank { "AI 正在生成…" },
                Modifier.heightIn(max = 160.dp).verticalScroll(rememberScrollState()),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (actions.question.isNotEmpty()) {
                Button(
                    onClick = {
                        result = ""
                        failed = false
                        if (request === active) request = if (running) null else Any()
                    },
                    modifier = Modifier.weight(1.6f),
                    contentPadding = PaddingValues(horizontal = 8.dp),
                ) {
                    if (running) Text("停止") else {
                        val label = when {
                            failed -> "重试"
                            result.isNotEmpty() -> "重新生成"
                            else -> actions.label
                        }
                        Text("AI " + label, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(" · 耗 Token", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            if (actions.draft.isNotEmpty()) {
                OutlinedButton(
                    onClick = { fill(actions.draft) },
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 4.dp),
                ) { Text("填入聊天") }
            }
        }
    }
}
