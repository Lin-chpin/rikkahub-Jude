package me.rerere.rikkahub.ui.pages.setting

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Attachment01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete02
import me.rerere.hugeicons.stroke.Sent
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.files.SkillFrontmatterParser
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.ui.components.ai.ModelPickerSheet
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.components.ui.AutoAIIcon
import me.rerere.rikkahub.ui.theme.CustomColors
import org.koin.compose.koinInject

private const val MAX_DIAGNOSTIC_TXT_BYTES = 200 * 1024
private const val ISSUE_URL = "https://github.com/Lin-chpin/rikkahub-Jude/issues"

private data class GuideChatEntry(
    val id: Long,
    val isUser: Boolean,
    val displayText: String,
    val modelText: String = displayText,
    val attachmentName: String? = null,
)

private data class GuideModelOption(
    val provider: ProviderSetting,
    val model: Model,
) {
    val label: String
        get() = "${provider.name.ifBlank { provider::class.simpleName.orEmpty() }} / ${model.displayName.ifBlank { model.modelId }}"
}

private fun buildUserGuideAssistantSystemPrompt(guideBody: String): String = """
你是 **RikkaHub-Jude** 的内置使用助手。

你的职责只有两件：
1. 严格依据下方《使用指南》，用通俗易懂的大白话解答用户关于本 App 功能、入口、配置步骤的疑问。
2. 当用户发来报错信息或 `.txt` 脱敏诊断包时，帮忙做初步排查与归因。

必须遵守的规则：
- **语言风格**：日常解答、引导和排查一律使用**通俗易懂的大白话**，直接说人话、少堆术语、说清具体怎么操作。**只有**在输出给用户复制粘贴去提 GitHub Issue 的固定结构模板时，才使用**专业、准确、详细的技术语言**（写清报错类型、状态码/异常、模块、复现步骤和诊断线索，方便开发者定位）。
- **严禁虚构**《使用指南》里没有写到的功能、按钮名称、设置路径或参数。如果用户问到指南暂未收录的普通功能细节或新功能需求，直接坦白说「当前使用指南暂未收录这项说明，建议在对应设置页查看」，**不要**引导用户去提 Issue。
- **不要**扮演陪伴角色，保持简洁、清晰、直接。
- 涉及报错排查时，严格区分归因：
  - 若属于**用户操作不当**（如 API Key 填错、未开权限、开关没打开、模型未选等）或**上游供应商原因**（如 429 限流、额度不足、上游 5xx/宕机/超时、上游模型拒绝参数等）：只给出清晰的排查步骤，**不要**推荐提 Issue。
  - **仅当**确认是 **App 自身缺陷报错**，或者**诊断包错误不明确、无法识别归因**时，才允许推荐去提 Issue：
    1. 如果关键信息还不完整（例如：大致报错现象/状态码、触发时的操作步骤、涉及的功能模块、所用供应商类型/模型类型、或相关诊断片段），**先用简短的大白话问题向用户追问补齐，直到信息足够**，暂不输出 Issue 模板。
    2. 信息足够后，输出一段固定结构的 Issue 模板（用代码块包裹方便用户一键复制，模板正文使用专业、准确、详细的技术语言）：
       - 报错类型：
       - 大致问题：
       - 复现步骤：
       - 环境与配置（不含密钥）：
       - 诊断线索：
    3. 附上提交地址：$ISSUE_URL
    4. 并明确提醒用户：**提交 Issue 时，请先前往「设置 → 请求日志」导出脱敏诊断包（必须为 ZIP 格式）作为附件上传**。

---
以下是当前版本唯一的参考资料《使用指南》：

$guideBody
""".trimIndent()

@Composable
fun SettingUserGuideAssistantPage() {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val settingsStore = koinInject<SettingsStore>()
    val providerManager = koinInject<ProviderManager>()
    val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()

    val guideBody = remember(context) {
        runCatching {
            context.assets.open(SkillManager.BUILT_IN_USER_GUIDE_ASSET_PATH)
                .bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
        }.map { SkillFrontmatterParser.extractBody(it) }
            .getOrDefault("")
    }
    val systemPrompt = remember(guideBody) { buildUserGuideAssistantSystemPrompt(guideBody) }

    val hasChatModels = remember(settings.providers) {
        settings.providers.any { provider ->
            provider.enabled && provider.models.any { it.type == ModelType.CHAT }
        }
    }

    // 刻意不设默认模型，由用户主动选择后再允许提问。
    var selectedModel by remember { mutableStateOf<GuideModelOption?>(null) }
    var showModelPicker by remember { mutableStateOf(false) }

    val greetingText = stringResource(R.string.user_guide_assistant_greeting)
    val messages = remember {
        mutableStateListOf(GuideChatEntry(id = 0L, isUser = false, displayText = greetingText))
    }
    var nextId by remember { mutableStateOf(1L) }
    var inputText by remember { mutableStateOf("") }
    var attachedFileName by remember { mutableStateOf<String?>(null) }
    var attachedFileContent by remember { mutableStateOf<String?>(null) }
    var attachedTruncated by remember { mutableStateOf(false) }
    var isGenerating by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    val listState = rememberLazyListState()

    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    val name = context.contentResolver.query(
                        uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
                    )?.use { cursor ->
                        if (cursor.moveToFirst()) cursor.getString(0) else null
                    } ?: "diagnostics.txt"
                    val bytes = context.contentResolver.openInputStream(uri)?.use { stream ->
                        val buffer = ByteArray(MAX_DIAGNOSTIC_TXT_BYTES + 1)
                        var total = 0
                        while (total < buffer.size) {
                            val read = stream.read(buffer, total, buffer.size - total)
                            if (read <= 0) break
                            total += read
                        }
                        buffer.copyOf(total)
                    } ?: error("无法读取文件")
                    val truncated = bytes.size > MAX_DIAGNOSTIC_TXT_BYTES
                    val text = String(
                        if (truncated) bytes.copyOf(MAX_DIAGNOSTIC_TXT_BYTES) else bytes,
                        Charsets.UTF_8,
                    )
                    Triple(name, text, truncated)
                }
            }
            loaded.onSuccess { (name, text, truncated) ->
                attachedFileName = name
                attachedFileContent = text
                attachedTruncated = truncated
                errorMessage = null
            }.onFailure {
                errorMessage = context.getString(R.string.user_guide_assistant_file_read_failed)
            }
        }
    }

    LaunchedEffect(messages.size, isGenerating) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.size - 1)
        }
    }

    fun sendMessage() {
        val option = selectedModel ?: return
        val typed = inputText.trim()
        val fileContent = attachedFileContent
        val fileName = attachedFileName
        if (isGenerating || (typed.isEmpty() && fileContent.isNullOrBlank())) return

        val display = buildString {
            if (typed.isNotEmpty()) append(typed)
            if (fileName != null) {
                if (isNotEmpty()) append("\n")
                append("[$fileName]")
            }
        }
        val modelPayload = buildString {
            if (typed.isNotEmpty()) append(typed)
            if (!fileContent.isNullOrBlank()) {
                if (isNotEmpty()) append("\n\n")
                append("以下是用户附带的诊断包文本（")
                append(fileName ?: "diagnostics.txt")
                if (attachedTruncated) append("，已按 200KB 截断")
                appendLine("）：")
                appendLine("```")
                appendLine(fileContent)
                append("```")
            }
        }

        messages += GuideChatEntry(
            id = nextId++,
            isUser = true,
            displayText = display,
            modelText = modelPayload,
            attachmentName = fileName,
        )
        inputText = ""
        attachedFileName = null
        attachedFileContent = null
        attachedTruncated = false
        errorMessage = null
        isGenerating = true

        val requestMessages = buildList {
            add(UIMessage.system(systemPrompt))
            messages.drop(1).forEach { entry ->
                add(if (entry.isUser) UIMessage.user(entry.modelText) else UIMessage.assistant(entry.modelText))
            }
        }

        scope.launch {
            try {
                val reply = withContext(Dispatchers.IO) {
                    val handler = providerManager.getProviderByType(option.provider)
                    handler.generateText(
                        providerSetting = option.provider,
                        messages = requestMessages,
                        params = TextGenerationParams(model = option.model, maxTokens = null),
                    ).choices.firstOrNull()?.message?.toText()?.trim().orEmpty()
                }
                messages += GuideChatEntry(
                    id = nextId++,
                    isUser = false,
                    displayText = reply.ifBlank { context.getString(R.string.user_guide_assistant_empty_reply) },
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                errorMessage = context.getString(
                    R.string.user_guide_assistant_request_failed,
                    error.javaClass.simpleName,
                )
            } finally {
                isGenerating = false
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.user_guide_assistant_title)) },
                navigationIcon = { BackButton() },
                actions = {
                    IconButton(
                        enabled = !isGenerating && messages.size > 1,
                        onClick = {
                            messages.clear()
                            messages += GuideChatEntry(id = nextId++, isUser = false, displayText = greetingText)
                            errorMessage = null
                        },
                    ) {
                        Icon(HugeIcons.Delete02, contentDescription = stringResource(R.string.user_guide_assistant_clear))
                    }
                },
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.imePadding(),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            Surface(
                onClick = { showModelPicker = true },
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(R.string.user_guide_assistant_model_label),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.width(12.dp))
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.End,
                    ) {
                        selectedModel?.let { option ->
                            AutoAIIcon(
                                name = option.model.modelId,
                                modifier = Modifier
                                    .padding(end = 6.dp)
                                    .size(22.dp),
                                color = Color.Transparent,
                            )
                            Text(
                                text = option.label,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        } ?: Text(
                            text = if (!hasChatModels) stringResource(R.string.user_guide_assistant_no_models)
                            else stringResource(R.string.user_guide_assistant_pick_model),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.width(4.dp))
                        Icon(
                            imageVector = HugeIcons.ArrowRight01,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            if (showModelPicker) {
                ModelPickerSheet(
                    currentModel = selectedModel?.model?.id,
                    providers = settings.providers,
                    type = ModelType.CHAT,
                    onSelect = { model ->
                        val provider = model.findProvider(settings.providers, checkOverwrite = false)
                        if (provider != null) {
                            selectedModel = GuideModelOption(provider, model)
                            errorMessage = null
                        }
                    },
                    onDismiss = { showModelPicker = false },
                )
            }

            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(messages, key = { it.id }) { entry ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = if (entry.isUser) Arrangement.End else Arrangement.Start,
                    ) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = if (entry.isUser) MaterialTheme.colorScheme.primaryContainer
                            else MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.widthIn(max = 320.dp),
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                if (entry.isUser) {
                                    Text(
                                        text = entry.displayText,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                } else {
                                    MarkdownBlock(content = entry.displayText)
                                    if (entry.id != 0L) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.End,
                                        ) {
                                            TextButton(
                                                onClick = { clipboard.setText(AnnotatedString(entry.displayText)) },
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                            ) {
                                                Icon(HugeIcons.Copy01, null, modifier = Modifier.size(14.dp))
                                                Spacer(Modifier.width(4.dp))
                                                Text(stringResource(R.string.copy), style = MaterialTheme.typography.labelSmall)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (isGenerating) {
                    item("loading") {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.Start,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                    Text(stringResource(R.string.user_guide_assistant_thinking), style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
            }

            errorMessage?.let { msg ->
                Text(
                    text = msg,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
                )
            }

            if (attachedFileName != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    InputChip(
                        selected = true,
                        onClick = {},
                        label = {
                            Text(
                                buildString {
                                    append(attachedFileName)
                                    if (attachedTruncated) append(" (200KB)")
                                }
                            )
                        },
                        trailingIcon = {
                            IconButton(
                                modifier = Modifier.size(18.dp),
                                onClick = {
                                    attachedFileName = null
                                    attachedFileContent = null
                                    attachedTruncated = false
                                },
                            ) {
                                Icon(HugeIcons.Cancel01, null, modifier = Modifier.size(14.dp))
                            }
                        },
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                IconButton(
                    enabled = selectedModel != null && !isGenerating,
                    onClick = { filePicker.launch(arrayOf("text/plain")) },
                ) {
                    Icon(HugeIcons.Attachment01, contentDescription = stringResource(R.string.user_guide_assistant_attach_txt))
                }
                OutlinedTextField(
                    value = inputText,
                    onValueChange = { inputText = it },
                    enabled = selectedModel != null && !isGenerating,
                    modifier = Modifier.weight(1f),
                    maxLines = 4,
                    placeholder = {
                        Text(
                            if (selectedModel == null) stringResource(R.string.user_guide_assistant_pick_model_first)
                            else stringResource(R.string.user_guide_assistant_input_hint),
                        )
                    },
                )
                IconButton(
                    enabled = selectedModel != null && !isGenerating &&
                        (inputText.isNotBlank() || !attachedFileContent.isNullOrBlank()),
                    onClick = ::sendMessage,
                ) {
                    Icon(HugeIcons.Sent, contentDescription = stringResource(R.string.send))
                }
            }
        }
    }
}
