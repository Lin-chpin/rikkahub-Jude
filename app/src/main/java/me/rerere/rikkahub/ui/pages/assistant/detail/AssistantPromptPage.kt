package me.rerere.rikkahub.ui.pages.assistant.detail

import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Refresh03
import android.util.Log
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastForEach
import androidx.compose.ui.util.fastForEachIndexed
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.transformers.DefaultPlaceholderProvider
import me.rerere.rikkahub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkahub.data.ai.transformers.TransformerContext
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.data.model.AssistantRegex
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.ui.components.message.ChatMessage
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.FormItem
import me.rerere.rikkahub.ui.components.ui.Select
import me.rerere.rikkahub.ui.components.ui.Tag
import me.rerere.rikkahub.ui.components.ui.TextArea
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.hooks.rememberTextFieldDraft
import me.rerere.rikkahub.ui.theme.ChatFontProvider
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import me.rerere.rikkahub.utils.UiState
import me.rerere.rikkahub.utils.insertAtCursor
import me.rerere.rikkahub.utils.onError
import me.rerere.rikkahub.utils.onSuccess
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import org.koin.core.parameter.parametersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import android.os.SystemClock
import kotlin.uuid.Uuid

@Composable
fun AssistantPromptPage(id: String) {
    val vm: AssistantDetailVM = koinViewModel(
        parameters = {
            parametersOf(id)
        }
    )
    val drafts = LocalPromptDrafts.current
    val assistant by vm.assistant.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var promptToEdit by remember(id) { mutableStateOf<String?>(null) }
    var savingFullPrompt by remember(id) { mutableStateOf(false) }
    val context = LocalContext.current
    val toaster = LocalToaster.current

    // Do not initialize either editor with the VM's temporary, empty assistant.
    if (!settings.init && assistant.id.toString() == id) {
        key(assistant.id) {
            if (promptToEdit != null) {
                AssistantFullPromptEditor(
                    prompt = promptToEdit.orEmpty(),
                    savedPrompt = assistant.systemPrompt,
                    isSaving = savingFullPrompt,
                    onCancel = { promptToEdit = null },
                    onSave = { prompt ->
                        if (!savingFullPrompt) {
                            scope.launch {
                                savingFullPrompt = true
                                try {
                                    vm.saveAssistantSystemPrompt(prompt)
                                    vm.assistant.first { it.systemPrompt == prompt }
                                    drafts.clear(id)
                                    promptToEdit = null
                                } catch (error: Exception) {
                                    if (error is CancellationException) throw error
                                    toaster.show(
                                        context.getString(R.string.assistant_prompt_save_failed),
                                        type = ToastType.Error,
                                    )
                                } finally {
                                    savingFullPrompt = false
                                }
                            }
                        }
                    },
                )
            } else {
                val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
                Scaffold(
                    topBar = {
                        LargeFlexibleTopAppBar(
                            title = {
                                Text(stringResource(R.string.assistant_page_tab_prompt))
                            },
                            navigationIcon = {
                                BackButton()
                            },
                            scrollBehavior = scrollBehavior,
                            colors = CustomColors.topBarColors,
                        )
                    },
                    modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
                    containerColor = CustomColors.topBarColors.containerColor,
                ) { innerPadding ->
                    AssistantPromptContent(
                        modifier = Modifier.padding(innerPadding),
                        assistant = assistant,
                        settings = settings,
                        onUpdate = { vm.update(it, assistant) },
                        onSaveSystemPrompt = vm::saveAssistantSystemPrompt,
                        onEditFullPrompt = { promptToEdit = it },
                    )
                }
            }
        }
    }
}

@Composable
private fun AssistantPromptContent(
    modifier: Modifier = Modifier,
    assistant: Assistant,
    settings: Settings,
    onUpdate: (Assistant) -> Unit,
    onSaveSystemPrompt: suspend (String) -> Unit,
    onEditFullPrompt: (String) -> Unit,
) {
    val context = LocalContext.current
    val templateTransformer = koinInject<TemplateTransformer>()
    val latestAssistant by rememberUpdatedState(assistant)
    val latestOnUpdate by rememberUpdatedState(onUpdate)
    val latestOnSaveSystemPrompt by rememberUpdatedState(onSaveSystemPrompt)
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    var savingPrompt by remember(assistant.id) { mutableStateOf(false) }
    val recoverSavedPrompt = remember(assistant.systemPrompt) {
        needsAssistantPromptRecovery(assistant.systemPrompt)
    }
    val drafts = LocalPromptDrafts.current
    val session = remember(assistant.id) { drafts.Session(assistant.id.toString(), assistant.systemPrompt) }
    val savePrompt: (String) -> Unit = { prompt ->
        scope.launch {
            savingPrompt = true
            try {
                latestOnSaveSystemPrompt(prompt)
                session.saved(prompt)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                toaster.show(
                    context.getString(R.string.assistant_prompt_save_failed),
                    type = ToastType.Error,
                )
            } finally {
                savingPrompt = false
            }
        }
    }

    LaunchedEffect(assistant.id) {
        Log.i("AssistantPromptPage", "opened assistant=${assistant.id} chars=${assistant.systemPrompt.length} recovery=$recoverSavedPrompt")
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp)
            .imePadding()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Card(
            colors = CustomColors.cardColorsOnSurfaceContainer
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (recoverSavedPrompt) {
                    AssistantPromptRecovery(
                        prompt = assistant.systemPrompt,
                        onClear = { onEditFullPrompt("") },
                        onEdit = { onEditFullPrompt(assistant.systemPrompt) },
                    )
                } else {
                    val systemPromptValue = remember(session) { TextFieldState(initialText = session.initial) }
                    androidx.compose.runtime.DisposableEffect(session, systemPromptValue) {
                        onDispose { session.close(systemPromptValue.text.toString()) }
                    }
                    if (needsAssistantPromptRecovery(systemPromptValue.text)) {
                        AssistantPromptRecovery(
                            prompt = systemPromptValue.text.toString(),
                            onClear = { systemPromptValue.edit { replace(0, length, "") } },
                            onEdit = { onEditFullPrompt(systemPromptValue.text.toString()) },
                        )
                    } else {
                        TextArea(
                            state = systemPromptValue,
                            label = stringResource(R.string.assistant_page_system_prompt),
                            minLines = 5,
                            maxLines = 10,
                            headerActions = {
                                val currentPrompt = systemPromptValue.text.toString()
                                TextButton(
                                    enabled = !savingPrompt && currentPrompt != latestAssistant.systemPrompt,
                                    onClick = { savePrompt(systemPromptValue.text.toString()) },
                                ) {
                                    Text(stringResource(R.string.text_area_save))
                                }
                            },
                            onFullscreenSave = savePrompt,
                            supportedFileTypes = arrayOf("text/*", "application/json", "image/*",
                                "application/vnd.openxmlformats-officedocument.wordprocessingml.document", "application/msword"),
                            fileImporter = { uri -> importAssistantPromptFile(context, uri).text },
                        )
                    }

                    Column {
                        Text(
                            text = stringResource(R.string.assistant_page_available_variables),
                            style = MaterialTheme.typography.labelSmall
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            DefaultPlaceholderProvider.placeholders.forEach { (k, info) ->
                                Tag(
                                    onClick = {
                                        systemPromptValue.insertAtCursor("{{$k}}")
                                    }
                                ) {
                                    info.displayName()
                                    Text(": {{$k}}")
                                }
                            }
                        }
                    }
                }
            }
        }

        Card(
            colors = CustomColors.cardColorsOnSurfaceContainer
        ) {
            FormItem(
                modifier = Modifier.padding(8.dp),
                label = {
                    Text(stringResource(R.string.assistant_page_allow_conversation_system_prompt))
                },
                description = {
                    Text(stringResource(R.string.assistant_page_allow_conversation_system_prompt_desc))
                },
                tail = {
                    Switch(
                        checked = assistant.allowConversationSystemPrompt,
                        onCheckedChange = {
                            onUpdate(
                                assistant.copy(
                                    allowConversationSystemPrompt = it
                                )
                            )
                        }
                    )
                }
            )
        }

        Card(
            colors = CustomColors.cardColorsOnSurfaceContainer
        ) {
            FormItem(
                modifier = Modifier.padding(8.dp),
                label = {
                    Text(stringResource(R.string.assistant_page_allow_conversation_prompt_injection))
                },
                description = {
                    Text(stringResource(R.string.assistant_page_allow_conversation_prompt_injection_desc))
                },
                tail = {
                    Switch(
                        checked = assistant.allowConversationPromptInjection,
                        onCheckedChange = {
                            onUpdate(
                                assistant.copy(
                                    allowConversationPromptInjection = it
                                )
                            )
                        }
                    )
                }
            )
        }

        Card(
            colors = CustomColors.cardColorsOnSurfaceContainer
        ) {
            FormItem(
                modifier = Modifier.padding(8.dp),
                label = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(R.string.assistant_page_message_template))
                        Spacer(Modifier.weight(1f))
                        IconButton(
                            onClick = {
                                onUpdate(assistant.copy(messageTemplate = "{{ message }}"))
                            },
                            enabled = assistant.messageTemplate != "{{ message }}",
                        ) {
                            Icon(
                                imageVector = HugeIcons.Refresh03,
                                contentDescription = null,
                            )
                        }
                    }
                },
                content = {
                    val messageTemplateDraft = rememberTextFieldDraft(
                        key = assistant.id to "messageTemplate",
                        externalValue = assistant.messageTemplate,
                        onCommit = { value ->
                            onUpdate(assistant.copy(messageTemplate = value))
                            true
                        },
                    )
                    val missingMessage = "{{ message }}" !in messageTemplateDraft.value
                    OutlinedTextField(
                        value = messageTemplateDraft.value,
                        onValueChange = messageTemplateDraft::updateValue,
                        modifier = Modifier.fillMaxWidth().onFocusChanged {
                            messageTemplateDraft.updateFocus(it.isFocused)
                        },
                        minLines = 5,
                        maxLines = 5,
                        isError = missingMessage,
                        supportingText = {
                            Text(
                                text = if (missingMessage) {
                                    stringResource(R.string.assistant_page_message_template_missing_message)
                                } else {
                                    " "
                                },
                                maxLines = 1,
                            )
                        },
                        textStyle = LocalTextStyle.current.copy(
                            fontSize = 12.sp,
                            fontFamily = JetbrainsMono,
                            lineHeight = 16.sp
                        )
                    )
                },
                description = {
                    Text(stringResource(R.string.assistant_page_message_template_desc))
                    Text(buildAnnotatedString {
                        append(stringResource(R.string.assistant_page_template_variables_label))
                        append(" ")
                        append(stringResource(R.string.assistant_page_template_variable_role))
                        append(": ")
                        withStyle(SpanStyle(color = MaterialTheme.colorScheme.primary)) {
                            append("{{ role }}")
                        }
                        append(", ")
                        append(stringResource(R.string.assistant_page_template_variable_message))
                        append(": ")
                        withStyle(SpanStyle(color = MaterialTheme.colorScheme.primary)) {
                            append("{{ message }}")
                        }
                        append(", ")
                        append(stringResource(R.string.assistant_page_template_variable_time))
                        append(": ")
                        withStyle(SpanStyle(color = MaterialTheme.colorScheme.primary)) {
                            append("{{ time }}")
                        }
                        append(", ")
                        append(stringResource(R.string.assistant_page_template_variable_date))
                        append(": ")
                        withStyle(SpanStyle(color = MaterialTheme.colorScheme.primary)) {
                            append("{{ date }}")
                        }
                    })
                }
            )
            Column(
                modifier = Modifier
                    .padding(8.dp)
                    .clip(MaterialTheme.shapes.small)
                    .background(MaterialTheme.colorScheme.background)
                    .padding(8.dp)
                    .fillMaxWidth()
            ) {
                Text(
                    text = stringResource(R.string.assistant_page_template_preview),
                    style = MaterialTheme.typography.titleSmall
                )
                val rawMessages = listOf(
                    UIMessage.user("你好啊"),
                    UIMessage.assistant("你好，有什么我可以帮你的吗？"),
                )
                val preview by produceState<UiState<List<UIMessage>>>(
                    UiState.Success(rawMessages),
                    assistant.id,
                    assistant.messageTemplate,
                ) {
                    val startedAt = SystemClock.elapsedRealtime()
                    value = runCatching {
                        withContext(Dispatchers.Default) {
                            UiState.Success(
                                templateTransformer.transform(
                                    ctx = TransformerContext(
                                        context = context,
                                        model = Model(modelId = "gpt-4o", displayName = "GPT-4o"),
                                        assistant = assistant,
                                        settings = settings
                                    ),
                                    messages = rawMessages
                                )
                            )
                        }
                    }.getOrElse {
                        if (it is CancellationException) throw it
                        Log.w("AssistantPromptPage", "preview failed assistant=${assistant.id} error=${it::class.simpleName}")
                        UiState.Error(it)
                    }
                    Log.i("AssistantPromptPage", "preview finished assistant=${assistant.id} elapsedMs=${SystemClock.elapsedRealtime() - startedAt}")
                }
                preview.onError {
                    Text(
                        text = it.message ?: it.javaClass.name,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                preview.onSuccess {
                    ChatFontProvider(displaySetting = settings.displaySetting) {
                        it.fastForEach { message ->
                            ChatMessage(
                                node = message.toMessageNode(),
                                onFork = {},
                                onRegenerate = {},
                                onEdit = {},
                                onShare = {},
                                onDelete = {},
                                onUpdate = {},
                                lastMessage = false,
                            )
                        }
                    }
                }
            }
        }

        Card(
            colors = CustomColors.cardColorsOnSurfaceContainer
        ) {
            FormItem(
                modifier = Modifier.padding(8.dp),
                label = {
                    Text(stringResource(R.string.assistant_page_preset_messages))
                },
                description = {
                    Text(stringResource(R.string.assistant_page_preset_messages_desc))
                }
            )
            Column(
                verticalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier.padding(16.dp)
            ) {
                assistant.presetMessages.fastForEachIndexed { index, presetMessage ->
                    Column(
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Select(
                                options = listOf(MessageRole.USER, MessageRole.ASSISTANT),
                                selectedOption = presetMessage.role,
                                onOptionSelected = { role ->
                                    onUpdate(
                                        assistant.copy(
                                            presetMessages = assistant.presetMessages.mapIndexed { i, msg ->
                                                if (i == index) {
                                                    msg.copy(role = role)
                                                } else {
                                                    msg
                                                }
                                            }
                                        )
                                    )
                                },
                                modifier = Modifier.width(160.dp)
                            )
                            Spacer(modifier = Modifier.weight(1f))
                            IconButton(
                                onClick = {
                                    onUpdate(
                                        assistant.copy(
                                            presetMessages = assistant.presetMessages.filterIndexed { i, _ ->
                                                i != index
                                            }
                                        )
                                    )
                                }
                            ) {
                                Icon(HugeIcons.Cancel01, null)
                            }
                        }
                        val presetDraft = rememberTextFieldDraft(
                            key = assistant.id to "presetMessage-$index",
                            externalValue = presetMessage.toText(),
                            onCommit = { text ->
                                onUpdate(
                                    assistant.copy(
                                        presetMessages = assistant.presetMessages.mapIndexed { i, msg ->
                                            if (i == index) {
                                                msg.copy(parts = listOf(UIMessagePart.Text(text)))
                                            } else {
                                                msg
                                            }
                                        }
                                    )
                                )
                                true
                            },
                        )
                        OutlinedTextField(
                            value = presetDraft.value,
                            onValueChange = presetDraft::updateValue,
                            modifier = Modifier.fillMaxWidth().height(150.dp).onFocusChanged {
                                presetDraft.updateFocus(it.isFocused)
                            },
                            maxLines = 6
                        )
                    }
                }
                Button(
                    onClick = {
                        val lastRole = assistant.presetMessages.lastOrNull()?.role ?: MessageRole.ASSISTANT
                        val nextRole = when (lastRole) {
                            MessageRole.USER -> MessageRole.ASSISTANT
                            MessageRole.ASSISTANT -> MessageRole.USER
                            else -> MessageRole.USER
                        }
                        onUpdate(
                            assistant.copy(
                                presetMessages = assistant.presetMessages + UIMessage(
                                    role = nextRole,
                                    parts = listOf(UIMessagePart.Text(""))
                                )
                            )
                        )
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(HugeIcons.Add01, null)
                }
            }
        }

        Card(
            colors = CustomColors.cardColorsOnSurfaceContainer
        ) {
            FormItem(
                modifier = Modifier.padding(8.dp),
                label = {
                    Text(stringResource(R.string.assistant_page_regex_title))
                },
                description = {
                    Text(stringResource(R.string.assistant_page_regex_desc))
                }
            )
            Column(
                verticalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier.padding(horizontal = 8.dp)
            ) {
                assistant.regexes.fastForEachIndexed { index, regex ->
                    AssistantRegexCard(
                        regex = regex,
                        onUpdate = onUpdate,
                        assistant = assistant,
                        index = index
                    )
                }
                Button(
                    onClick = {
                        onUpdate(
                            assistant.copy(
                                regexes = assistant.regexes + AssistantRegex(
                                    id = Uuid.random()
                                )
                            )
                        )
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(HugeIcons.Add01, null)
                }
            }
        }
    }
}

@Composable
private fun AssistantRegexCard(
    regex: AssistantRegex,
    onUpdate: (Assistant) -> Unit,
    assistant: Assistant,
    index: Int
) {
    var expanded by remember {
        mutableStateOf(false)
    }
    ElevatedCard(
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .padding(12.dp)
                .animateContentSize(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = regex.name,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .widthIn(max = 200.dp)
                )
                Switch(
                    checked = regex.enabled,
                    onCheckedChange = { enabled ->
                        onUpdate(
                            assistant.copy(
                                regexes = assistant.regexes.mapIndexed { i, reg ->
                                    if (i == index) {
                                        reg.copy(enabled = enabled)
                                    } else {
                                        reg
                                    }
                                }
                            )
                        )
                    },
                    modifier = Modifier.padding(start = 8.dp)
                )
                IconButton(
                    onClick = {
                        expanded = !expanded
                    }
                ) {
                    Icon(
                        imageVector = if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                        contentDescription = null
                    )
                }
            }

            if (expanded) {
                val nameDraft = rememberTextFieldDraft(
                    key = assistant.id to "regexName-$index",
                    externalValue = regex.name,
                    onCommit = { name ->
                        onUpdate(
                            assistant.copy(
                                regexes = assistant.regexes.mapIndexed { i, reg ->
                                    if (i == index) reg.copy(name = name) else reg
                                }
                            )
                        )
                        true
                    },
                )
                OutlinedTextField(
                    value = nameDraft.value,
                    onValueChange = nameDraft::updateValue,
                    modifier = Modifier.fillMaxWidth().onFocusChanged {
                        nameDraft.updateFocus(it.isFocused)
                    },
                    label = { Text(stringResource(R.string.assistant_page_regex_name)) }
                )

                val findRegexDraft = rememberTextFieldDraft(
                    key = assistant.id to "regexFind-$index",
                    externalValue = regex.findRegex,
                    onCommit = { findRegex ->
                        onUpdate(
                            assistant.copy(
                                regexes = assistant.regexes.mapIndexed { i, reg ->
                                    if (i == index) reg.copy(findRegex = findRegex.trim()) else reg
                                }
                            )
                        )
                        true
                    },
                )
                OutlinedTextField(
                    value = findRegexDraft.value,
                    onValueChange = findRegexDraft::updateValue,
                    modifier = Modifier.fillMaxWidth().onFocusChanged {
                        findRegexDraft.updateFocus(it.isFocused)
                    },
                    label = { Text(stringResource(R.string.assistant_page_regex_find_regex)) },
                    placeholder = { Text("e.g., \\b\\w+@\\w+\\.\\w+\\b") },
                )

                val replaceDraft = rememberTextFieldDraft(
                    key = assistant.id to "regexReplace-$index",
                    externalValue = regex.replaceString,
                    onCommit = { replaceString ->
                        onUpdate(
                            assistant.copy(
                                regexes = assistant.regexes.mapIndexed { i, reg ->
                                    if (i == index) reg.copy(replaceString = replaceString) else reg
                                }
                            )
                        )
                        true
                    },
                )
                OutlinedTextField(
                    value = replaceDraft.value,
                    onValueChange = replaceDraft::updateValue,
                    modifier = Modifier.fillMaxWidth().onFocusChanged {
                        replaceDraft.updateFocus(it.isFocused)
                    },
                    label = { Text(stringResource(R.string.assistant_page_regex_replace_string)) },
                    placeholder = { Text("e.g., [EMAIL]") }
                )

                Column {
                    Text(
                        text = stringResource(R.string.assistant_page_regex_affecting_scopes),
                        style = MaterialTheme.typography.labelMedium
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        AssistantAffectScope.entries.forEach { scope ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Checkbox(
                                    checked = scope in regex.affectingScope,
                                    onCheckedChange = { checked ->
                                        val newScopes = if (checked) {
                                            regex.affectingScope + scope
                                        } else {
                                            regex.affectingScope - scope
                                        }
                                        onUpdate(
                                            assistant.copy(
                                                regexes = assistant.regexes.mapIndexed { i, reg ->
                                                    if (i == index) {
                                                        reg.copy(affectingScope = newScopes)
                                                    } else {
                                                        reg
                                                    }
                                                }
                                            )
                                        )
                                    }
                                )
                                Text(
                                    text = scope.name.lowercase().replaceFirstChar { it.uppercase() },
                                    style = MaterialTheme.typography.labelMedium
                                )
                            }
                        }
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Checkbox(
                        checked = regex.visualOnly,
                        onCheckedChange = { visualOnly ->
                            onUpdate(
                                assistant.copy(
                                    regexes = assistant.regexes.mapIndexed { i, reg ->
                                        if (i == index) {
                                            reg.copy(visualOnly = visualOnly)
                                        } else {
                                            reg
                                        }
                                    }
                                )
                            )
                        }
                    )
                    Text(
                        text = stringResource(R.string.assistant_page_regex_visual_only),
                        style = MaterialTheme.typography.labelMedium
                    )
                }

                TextButton(
                    onClick = {
                        onUpdate(
                            assistant.copy(
                                regexes = assistant.regexes.filterIndexed { i, _ ->
                                    i != index
                                }
                            )
                        )
                    }
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(HugeIcons.Delete01, null)
                        Text(stringResource(R.string.delete))
                    }
                }
            }
        }
    }
}
