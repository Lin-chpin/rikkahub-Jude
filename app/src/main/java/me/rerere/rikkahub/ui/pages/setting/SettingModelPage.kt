package me.rerere.rikkahub.ui.pages.setting

import android.util.Log
import me.rerere.ai.core.ReasoningLevel
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Earth
import me.rerere.hugeicons.stroke.View
import me.rerere.hugeicons.stroke.FileZip
import me.rerere.hugeicons.stroke.Image03
import me.rerere.hugeicons.stroke.Mortarboard01
import me.rerere.hugeicons.stroke.Message01
import me.rerere.hugeicons.stroke.MessageMultiple01
import me.rerere.hugeicons.stroke.Notebook01
import me.rerere.hugeicons.stroke.Tools
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import me.rerere.rikkahub.data.datastore.withSelectedModelContext
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.ModelType
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.util.safeFailureDiagnostic
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_COMPRESS_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_OCR_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_SUGGESTION_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_TITLE_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_TRANSLATION_PROMPT
import me.rerere.rikkahub.ui.components.ai.ReasoningButton
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.ui.components.ai.ModelSelector
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.FormItem
import me.rerere.rikkahub.ui.hooks.rememberTextFieldDraft
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

@Composable
fun SettingModelPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = {
                    Text(stringResource(R.string.setting_model_page_title))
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
    ) { contentPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = contentPadding + PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                DefaultChatModelSetting(settings = settings, vm = vm)
            }

            item {
                DefaultTitleModelSetting(settings = settings, vm = vm)
            }

            item {
                DefaultSuggestionModelSetting(settings = settings, vm = vm)
            }

            item {
                DefaultTranslationModelSetting(settings = settings, vm = vm)
            }

            item {
                DefaultOcrModelSetting(settings = settings, vm = vm)
            }

            item {
                DefaultImageGenerationModelSetting(settings = settings, vm = vm)
            }

            item {
                DefaultCompressModelSetting(settings = settings, vm = vm)
            }

            item {
                DefaultMcpToolSemanticSetting(settings = settings, vm = vm)
            }
        }
    }
}

@Composable
private fun DefaultTranslationModelSetting(
    settings: Settings,
    vm: SettingVM
) {
    var showModal by remember { mutableStateOf(false) }
    ModelFeatureCard(
        title = {
            Text(
                stringResource(R.string.setting_model_page_translate_model),
                maxLines = 1
            )
        },
        description = {
            Text(stringResource(R.string.setting_model_page_translate_model_desc))
        },
        icon = {
            Icon(HugeIcons.Earth, null)
        },
        actions = {
            Box(modifier = Modifier.weight(1f)) {
                ModelSelector(
                    modelId = settings.translateModeId,
                    type = ModelType.CHAT,
                    onSelect = {
                        vm.updateSettings(
                            settings.copy(
                                translateModeId = it.id
                            )
                        )
                    },
                    providers = settings.providers,
                    modifier = Modifier.wrapContentWidth()
                )
            }
            IconButton(
                onClick = {
                    showModal = true
                },
                colors = IconButtonDefaults.filledTonalIconButtonColors()
            ) {
                Icon(HugeIcons.Tools, null)
            }
        }
    )

    if (showModal) {
        ModelSettingsSheet(
            onDismissRequest = {
                showModal = false
            },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FormItem(
                    label = {
                        Text(stringResource(R.string.assistant_page_thinking_budget))
                    },
                ) {
                    ReasoningButton(
                        reasoningLevel = ReasoningLevel.fromBudgetTokens(settings.translateThinkingBudget),
                        onUpdateReasoningLevel = {
                            vm.updateSettings(settings.copy(translateThinkingBudget = it.budgetTokens))
                        }
                    )
                }

                FormItem(
                    label = {
                        Text(stringResource(R.string.setting_model_page_prompt))
                    },
                    description = {
                        Text(stringResource(R.string.setting_model_page_translate_prompt_vars))
                    }
                ) {
                    val draft = rememberTextFieldDraft(
                        key = "translatePrompt",
                        externalValue = settings.translatePrompt,
                        onCommit = { value ->
                            vm.updateSettings { current -> current.copy(translatePrompt = value) }
                            true
                        },
                    )
                    OutlinedTextField(
                        value = draft.value,
                        onValueChange = draft::updateValue,
                        modifier = Modifier.fillMaxWidth().onFocusChanged {
                            draft.updateFocus(it.isFocused)
                        },
                    )
                    TextButton(
                        onClick = {
                            draft.updateValue(DEFAULT_TRANSLATION_PROMPT)
                            draft.commit()
                        }
                    ) {
                        Text(stringResource(R.string.setting_model_page_reset_to_default))
                    }
                }
            }
        }
    }
}

@Composable
private fun DefaultSuggestionModelSetting(
    settings: Settings,
    vm: SettingVM
) {
    var showModal by remember { mutableStateOf(false) }
    ModelFeatureCard(
        title = {
            Text(
                text = stringResource(R.string.setting_model_page_suggestion_model),
                maxLines = 1
            )
        },
        description = {
            Text(stringResource(R.string.setting_model_page_suggestion_model_desc))
        },
        icon = {
            Icon(HugeIcons.MessageMultiple01, null)
        },
        actions = {
            Box(modifier = Modifier.weight(1f)) {
                ModelSelector(
                    modelId = settings.suggestionModelId,
                    type = ModelType.CHAT,
                    onSelect = {
                        vm.updateSettings(
                            settings.copy(
                                suggestionModelId = it.id
                            )
                        )
                    },
                    providers = settings.providers,
                    allowClear = true,
                    modifier = Modifier.wrapContentWidth()
                )
            }
            IconButton(
                onClick = {
                    showModal = true
                },
                colors = IconButtonDefaults.filledTonalIconButtonColors()
            ) {
                Icon(HugeIcons.Tools, null)
            }
        }
    )

    if (showModal) {
        ModelSettingsSheet(
            onDismissRequest = {
                showModal = false
            },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FormItem(
                    label = {
                        Text(stringResource(R.string.setting_model_page_prompt))
                    },
                    description = {
                        Text(stringResource(R.string.setting_model_page_suggestion_prompt_vars))
                    }
                ) {
                    val draft = rememberTextFieldDraft(
                        key = "suggestionPrompt",
                        externalValue = settings.suggestionPrompt,
                        onCommit = { value ->
                            vm.updateSettings { current -> current.copy(suggestionPrompt = value) }
                            true
                        },
                    )
                    OutlinedTextField(
                        value = draft.value,
                        onValueChange = draft::updateValue,
                        modifier = Modifier.fillMaxWidth().onFocusChanged {
                            draft.updateFocus(it.isFocused)
                        },
                    )
                    TextButton(
                        onClick = {
                            draft.updateValue(DEFAULT_SUGGESTION_PROMPT)
                            draft.commit()
                        }
                    ) {
                        Text(stringResource(R.string.setting_model_page_reset_to_default))
                    }
                }
            }
        }
    }
}

@Composable
private fun DefaultTitleModelSetting(
    settings: Settings,
    vm: SettingVM
) {
    var showModal by remember { mutableStateOf(false) }
    ModelFeatureCard(
        title = {
            Text(stringResource(R.string.setting_model_page_title_model), maxLines = 1)
        },
        description = {
            Text(stringResource(R.string.setting_model_page_title_model_desc))
        },
        icon = {
            Icon(HugeIcons.Notebook01, null)
        },
        actions = {
            Box(modifier = Modifier.weight(1f)) {
                ModelSelector(
                    modelId = settings.titleModelId,
                    type = ModelType.CHAT,
                    onSelect = {
                        vm.updateSettings(
                            settings.copy(
                                titleModelId = it.id
                            )
                        )
                    },
                    providers = settings.providers,
                    allowClear = true,
                    modifier = Modifier.wrapContentWidth()
                )
            }
            IconButton(
                onClick = {
                    showModal = true
                },
                colors = IconButtonDefaults.filledTonalIconButtonColors()
            ) {
                Icon(HugeIcons.Tools, null)
            }
        }
    )

    if (showModal) {
        ModelSettingsSheet(
            onDismissRequest = {
                showModal = false
            },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FormItem(
                    label = {
                        Text(stringResource(R.string.setting_model_page_prompt))
                    },
                    description = {
                        Text(stringResource(R.string.setting_model_page_suggestion_prompt_vars))
                    }
                ) {
                    val draft = rememberTextFieldDraft(
                        key = "titlePrompt",
                        externalValue = settings.titlePrompt,
                        onCommit = { value ->
                            vm.updateSettings { current -> current.copy(titlePrompt = value) }
                            true
                        },
                    )
                    OutlinedTextField(
                        value = draft.value,
                        onValueChange = draft::updateValue,
                        modifier = Modifier.fillMaxWidth().onFocusChanged {
                            draft.updateFocus(it.isFocused)
                        },
                    )
                    TextButton(
                        onClick = {
                            draft.updateValue(DEFAULT_TITLE_PROMPT)
                            draft.commit()
                        }
                    ) {
                        Text(stringResource(R.string.setting_model_page_reset_to_default))
                    }
                }
            }
        }
    }
}

@Composable
private fun DefaultChatModelSetting(
    settings: Settings,
    vm: SettingVM
) {
    ModelFeatureCard(
        icon = {
            Icon(HugeIcons.Message01, null)
        },
        title = {
            Text(stringResource(R.string.setting_model_page_chat_model), maxLines = 1)
        },
        description = {
            Text(stringResource(R.string.setting_model_page_chat_model_desc))
        },
        actions = {
            Box(modifier = Modifier.weight(1f)) {
                ModelSelector(
                    modelId = settings.chatModelId,
                    type = ModelType.CHAT,
                    onSelect = {
                        vm.updateSettings(
                            settings.copy(
                                chatModelId = it.id
                            )
                        )
                    },
                    providers = settings.providers,
                    modifier = Modifier.wrapContentWidth()
                )
            }
        }
    )
}

@Composable
private fun DefaultOcrModelSetting(
    settings: Settings,
    vm: SettingVM
) {
    var showModal by remember { mutableStateOf(false) }
    ModelFeatureCard(
        title = {
            Text(
                stringResource(R.string.setting_model_page_ocr_model),
                maxLines = 1
            )
        },
        description = {
            Text(stringResource(R.string.setting_model_page_ocr_model_desc))
        },
        icon = {
            Icon(HugeIcons.View, null)
        },
        actions = {
            Box(modifier = Modifier.weight(1f)) {
                if (settings.ocrOpenAIConfig.enabled) {
                    OcrOpenAIModelSelector(
                        settings = settings,
                        vm = vm,
                        modifier = Modifier.wrapContentWidth()
                    )
                } else {
                    ModelSelector(
                        modelId = settings.ocrModelId ?: settings.chatModelId,
                        type = ModelType.CHAT,
                        onSelect = { model ->
                            vm.updateSettings(
                                settings.copy(
                                    ocrModelId = model.modelId.takeIf { it.isNotBlank() }?.let { model.id }
                                )
                            )
                        },
                        providers = settings.providers,
                        allowClear = settings.ocrModelId != null,
                        modifier = Modifier.wrapContentWidth()
                    )
                }
            }
            IconButton(
                onClick = {
                    showModal = true
                },
                colors = IconButtonDefaults.filledTonalIconButtonColors()
            ) {
                Icon(HugeIcons.Tools, null)
            }
        }
    )

    if (showModal) {
        ModelSettingsSheet(
            onDismissRequest = {
                showModal = false
            },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OcrOpenAIConfigForm(settings = settings, vm = vm)

                FormItem(
                    label = {
                        Text(stringResource(R.string.setting_model_page_prompt))
                    },
                    description = {
                        Text(stringResource(R.string.setting_model_page_ocr_prompt_vars))
                    }
                ) {
                    val draft = rememberTextFieldDraft(
                        key = "ocrPrompt",
                        externalValue = settings.ocrPrompt,
                        onCommit = { value ->
                            vm.updateSettings { current -> current.copy(ocrPrompt = value) }
                            true
                        },
                    )
                    OutlinedTextField(
                        value = draft.value,
                        onValueChange = draft::updateValue,
                        modifier = Modifier.fillMaxWidth().onFocusChanged {
                            draft.updateFocus(it.isFocused)
                        },
                    )
                    TextButton(
                        onClick = {
                            draft.updateValue(DEFAULT_OCR_PROMPT)
                            draft.commit()
                        }
                    ) {
                        Text(stringResource(R.string.setting_model_page_reset_to_default))
                    }
                }
            }
        }
    }
}

@Composable
private fun OcrOpenAIModelSelector(
    settings: Settings,
    vm: SettingVM,
    modifier: Modifier = Modifier,
) {
    val config = settings.ocrOpenAIConfig
    SeparateOpenAIModelSelector(
        providerName = "OCR 专用 OpenAI API",
        modelId = config.modelId,
        apiKey = config.apiKey,
        baseUrl = config.baseUrl,
        chatCompletionsPath = config.chatCompletionsPath,
        useResponseApi = config.useResponseApi,
        onModelIdChange = { modelId ->
            vm.updateSettings(
                settings.copy(
                    ocrOpenAIConfig = config.copy(modelId = modelId)
                )
            )
        },
        modifier = modifier,
    )
}

@Composable
private fun OcrOpenAIConfigForm(
    settings: Settings,
    vm: SettingVM
) {
    val config = settings.ocrOpenAIConfig
    SeparateOpenAIConfigForm(
        title = "OCR 专用 OpenAI API",
        description = "开启后，图片 OCR 会使用这里的 OpenAI API，不影响当前对话模型 API。",
        toggleLabel = "单独使用 OCR API",
        enabled = config.enabled,
        apiKey = config.apiKey,
        baseUrl = config.baseUrl,
        chatCompletionsPath = config.chatCompletionsPath,
        useResponseApi = config.useResponseApi,
        onEnabledChange = { enabled ->
            vm.updateSettings(
                settings.copy(ocrOpenAIConfig = config.copy(enabled = enabled))
            )
        },
        onApiKeyChange = { apiKey ->
            vm.updateSettings(
                settings.copy(ocrOpenAIConfig = config.copy(apiKey = apiKey))
            )
        },
        onBaseUrlChange = { baseUrl ->
            vm.updateSettings(
                settings.copy(ocrOpenAIConfig = config.copy(baseUrl = baseUrl))
            )
        },
        onChatCompletionsPathChange = { path ->
            vm.updateSettings(
                settings.copy(ocrOpenAIConfig = config.copy(chatCompletionsPath = path))
            )
        },
        onUseResponseApiChange = { useResponseApi ->
            vm.updateSettings(
                settings.copy(ocrOpenAIConfig = config.copy(useResponseApi = useResponseApi))
            )
        },
    )
}

@Composable
private fun DefaultCompressModelSetting(
    settings: Settings,
    vm: SettingVM
) {
    var showModal by remember { mutableStateOf(false) }
    ModelFeatureCard(
        title = {
            Text(
                stringResource(R.string.setting_model_page_compress_model),
                maxLines = 1
            )
        },
        description = {
            Text(stringResource(R.string.setting_model_page_compress_model_desc))
        },
        icon = {
            Icon(HugeIcons.FileZip, null)
        },
        actions = {
            Box(modifier = Modifier.weight(1f)) {
                if (settings.compressOpenAIConfig.enabled) {
                    CompressOpenAIModelSelector(
                        settings = settings,
                        vm = vm,
                        modifier = Modifier.wrapContentWidth()
                    )
                } else {
                    ModelSelector(
                        modelId = settings.compressModelId ?: settings.chatModelId,
                        type = ModelType.CHAT,
                        onSelect = { model ->
                            vm.updateSettings(
                                settings.copy(
                                    compressModelId = model.modelId.takeIf { it.isNotBlank() }?.let { model.id }
                                )
                            )
                        },
                        providers = settings.providers,
                        allowClear = settings.compressModelId != null,
                        modifier = Modifier.wrapContentWidth()
                    )
                }
            }
            IconButton(
                onClick = {
                    showModal = true
                },
                colors = IconButtonDefaults.filledTonalIconButtonColors()
            ) {
                Icon(HugeIcons.Tools, null)
            }
        }
    )

    if (showModal) {
        ModelSettingsSheet(
            onDismissRequest = {
                showModal = false
            },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CompressOpenAIConfigForm(settings = settings, vm = vm)

                FormItem(
                    label = {
                        Text(stringResource(R.string.setting_model_page_prompt))
                    },
                    description = {
                        Text(stringResource(R.string.setting_model_page_compress_prompt_vars))
                    }
                ) {
                    val draft = rememberTextFieldDraft(
                        key = "compressPrompt",
                        externalValue = settings.compressPrompt,
                        onCommit = { value ->
                            vm.updateSettings { current -> current.copy(compressPrompt = value) }
                            true
                        },
                    )
                    OutlinedTextField(
                        value = draft.value,
                        onValueChange = draft::updateValue,
                        modifier = Modifier.fillMaxWidth().onFocusChanged {
                            draft.updateFocus(it.isFocused)
                        },
                    )
                    TextButton(
                        onClick = {
                            draft.updateValue(DEFAULT_COMPRESS_PROMPT)
                            draft.commit()
                        }
                    ) {
                        Text(stringResource(R.string.setting_model_page_reset_to_default))
                    }
                }
            }
        }
    }
}

@Composable
private fun DefaultImageGenerationModelSetting(
    settings: Settings,
    vm: SettingVM,
) {
    val config = settings.imageGenerationOpenAIConfig
    var showModal by remember { mutableStateOf(false) }
    ModelFeatureCard(
        title = {
            Text(stringResource(R.string.setting_model_page_image_generation_model), maxLines = 1)
        },
        description = {
            Text(stringResource(R.string.setting_model_page_image_generation_model_desc))
        },
        icon = {
            Icon(HugeIcons.Image03, null)
        },
        actions = {
            Box(modifier = Modifier.weight(1f)) {
                if (config.enabled) {
                    ImageGenerationOpenAIModelSelector(
                        settings = settings,
                        vm = vm,
                        modifier = Modifier.wrapContentWidth(),
                    )
                } else {
                    ModelSelector(
                        modelId = settings.findModelById(settings.imageGenerationModelId)
                            ?.takeIf { it.type == ModelType.IMAGE }?.id,
                        type = ModelType.IMAGE,
                        onSelect = { model ->
                            vm.updateSettings(settings.copy(imageGenerationModelId = model.id))
                        },
                        providers = settings.providers,
                        modifier = Modifier.wrapContentWidth(),
                    )
                }
            }
            IconButton(
                onClick = { showModal = true },
                colors = IconButtonDefaults.filledTonalIconButtonColors(),
            ) {
                Icon(HugeIcons.Tools, null)
            }
        },
    )

    if (showModal) {
        ModelSettingsSheet(
            onDismissRequest = { showModal = false },
        ) {
            ImageGenerationOpenAIConfigForm(settings = settings, vm = vm)
        }
    }
}

@Composable
private fun ImageGenerationOpenAIModelSelector(
    settings: Settings,
    vm: SettingVM,
    modifier: Modifier = Modifier,
) {
    val config = settings.imageGenerationOpenAIConfig
    SeparateOpenAIModelSelector(
        providerName = "Image generation API",
        modelId = config.modelId,
        apiKey = config.apiKey,
        baseUrl = config.baseUrl,
        chatCompletionsPath = "/chat/completions",
        useResponseApi = false,
        modelType = ModelType.IMAGE,
        onModelIdChange = { modelId ->
            vm.updateSettings(
                settings.copy(imageGenerationOpenAIConfig = config.copy(modelId = modelId))
            )
        },
        modifier = modifier,
    )
}

@Composable
private fun ImageGenerationOpenAIConfigForm(
    settings: Settings,
    vm: SettingVM,
) {
    val config = settings.imageGenerationOpenAIConfig
    FormItem(
        label = { Text(stringResource(R.string.setting_model_page_image_generation_api_title)) },
        description = { Text(stringResource(R.string.setting_model_page_image_generation_api_desc)) },
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.setting_model_page_image_generation_api_toggle))
            Switch(
                checked = config.enabled,
                onCheckedChange = { enabled ->
                    vm.updateSettings(
                        settings.copy(imageGenerationOpenAIConfig = config.copy(enabled = enabled))
                    )
                },
            )
        }

        if (config.enabled) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val apiKeyDraft = rememberTextFieldDraft(
                    key = "imageGenerationApiKey",
                    externalValue = config.apiKey,
                    onCommit = { value ->
                        vm.updateSettings { current ->
                            current.copy(
                                imageGenerationOpenAIConfig = current.imageGenerationOpenAIConfig.copy(apiKey = value)
                            )
                        }
                        true
                    },
                )
                OutlinedTextField(
                    value = apiKeyDraft.value,
                    onValueChange = apiKeyDraft::updateValue,
                    label = { Text(stringResource(R.string.setting_provider_page_api_key)) },
                    modifier = Modifier.fillMaxWidth().onFocusChanged {
                        apiKeyDraft.updateFocus(it.isFocused)
                    },
                )
                val baseUrlDraft = rememberTextFieldDraft(
                    key = "imageGenerationBaseUrl",
                    externalValue = config.baseUrl,
                    onCommit = { value ->
                        vm.updateSettings { current ->
                            current.copy(
                                imageGenerationOpenAIConfig = current.imageGenerationOpenAIConfig.copy(baseUrl = value)
                            )
                        }
                        true
                    },
                )
                OutlinedTextField(
                    value = baseUrlDraft.value,
                    onValueChange = baseUrlDraft::updateValue,
                    label = { Text(stringResource(R.string.setting_provider_page_api_base_url)) },
                    modifier = Modifier.fillMaxWidth().onFocusChanged {
                        baseUrlDraft.updateFocus(it.isFocused)
                    },
                )
                val sizeDraft = rememberTextFieldDraft(
                    key = "imageGenerationSize",
                    externalValue = config.size,
                    onCommit = { value ->
                        vm.updateSettings { current ->
                            current.copy(
                                imageGenerationOpenAIConfig = current.imageGenerationOpenAIConfig.copy(size = value)
                            )
                        }
                        true
                    },
                )
                OutlinedTextField(
                    value = sizeDraft.value,
                    onValueChange = sizeDraft::updateValue,
                    label = { Text(stringResource(R.string.setting_model_page_image_generation_api_size)) },
                    modifier = Modifier.fillMaxWidth().onFocusChanged {
                        sizeDraft.updateFocus(it.isFocused)
                    },
                    placeholder = { Text("384x384") },
                )
            }
        }
    }
}

@Composable
private fun CompressOpenAIModelSelector(
    settings: Settings,
    vm: SettingVM,
    modifier: Modifier = Modifier,
) {
    val config = settings.compressOpenAIConfig
    SeparateOpenAIModelSelector(
        providerName = "压缩专用 OpenAI API",
        modelId = config.modelId,
        apiKey = config.apiKey,
        baseUrl = config.baseUrl,
        chatCompletionsPath = config.chatCompletionsPath,
        useResponseApi = config.useResponseApi,
        onModelIdChange = {},
        onModelSelected = { model ->
            vm.updateSettings { current ->
                current.copy(compressOpenAIConfig = current.compressOpenAIConfig.withSelectedModelContext(model))
            }
        },
        onModelsLoaded = { models ->
            vm.updateSettings { current ->
                val selected = models.firstOrNull { it.modelId == current.compressOpenAIConfig.modelId }
                if (selected == null) current else current.copy(
                    compressOpenAIConfig = current.compressOpenAIConfig.withSelectedModelContext(selected)
                )
            }
        },
        modifier = modifier,
    )
}

@Composable
private fun CompressOpenAIConfigForm(
    settings: Settings,
    vm: SettingVM
) {
    val config = settings.compressOpenAIConfig
    SeparateOpenAIConfigForm(
        title = "压缩专用 OpenAI API",
        description = "开启后，滚动摘要和手动压缩会使用这里的 OpenAI API，不影响当前对话模型 API。",
        toggleLabel = "单独使用压缩 API",
        enabled = config.enabled,
        apiKey = config.apiKey,
        baseUrl = config.baseUrl,
        chatCompletionsPath = config.chatCompletionsPath,
        useResponseApi = config.useResponseApi,
        onEnabledChange = { enabled ->
            vm.updateSettings { current ->
                current.copy(compressOpenAIConfig = current.compressOpenAIConfig.copy(enabled = enabled))
            }
        },
        onApiKeyChange = { apiKey ->
            vm.updateSettings { current ->
                current.copy(compressOpenAIConfig = current.compressOpenAIConfig.copy(apiKey = apiKey))
            }
        },
        onBaseUrlChange = { baseUrl ->
            vm.updateSettings { current ->
                current.copy(compressOpenAIConfig = current.compressOpenAIConfig.copy(
                    baseUrl = baseUrl,
                    contextLength = current.compressOpenAIConfig.contextLength.takeIf {
                        current.compressOpenAIConfig.baseUrl.trimEnd('/') == baseUrl.trimEnd('/')
                    },
                    contextLengthFromApi = current.compressOpenAIConfig.contextLengthFromApi &&
                        current.compressOpenAIConfig.baseUrl.trimEnd('/') == baseUrl.trimEnd('/'),
                    contextLengthFallbackConfirmed = current.compressOpenAIConfig.contextLengthFallbackConfirmed &&
                        current.compressOpenAIConfig.baseUrl.trimEnd('/') == baseUrl.trimEnd('/'),
                ))
            }
        },
        onChatCompletionsPathChange = { path ->
            vm.updateSettings { current ->
                current.copy(compressOpenAIConfig = current.compressOpenAIConfig.copy(chatCompletionsPath = path))
            }
        },
        onUseResponseApiChange = { useResponseApi ->
            vm.updateSettings { current ->
                current.copy(compressOpenAIConfig = current.compressOpenAIConfig.copy(useResponseApi = useResponseApi))
            }
        },
    )
}


@Composable
internal fun SeparateOpenAIModelSelector(
    providerName: String,
    modelId: String,
    apiKey: String,
    baseUrl: String,
    chatCompletionsPath: String = "/chat/completions",
    useResponseApi: Boolean = false,
    onModelIdChange: (String) -> Unit,
    onModelSelected: ((Model) -> Unit)? = null,
    onModelsLoaded: ((List<Model>) -> Unit)? = null,
    modelType: ModelType = ModelType.CHAT,
    modifier: Modifier = Modifier,
) {
    val providerManager = koinInject<ProviderManager>()
    val provider = remember(apiKey, baseUrl, chatCompletionsPath, useResponseApi) {
        ProviderSetting.OpenAI(
            name = providerName,
            apiKey = apiKey,
            baseUrl = baseUrl.trimEnd('/'),
            chatCompletionsPath = chatCompletionsPath,
            useResponseApi = useResponseApi,
        )
    }
    val availableModels by produceState<List<Model>>(emptyList(), provider) {
        value = emptyList()
        runCatching {
            value = providerManager.getProviderByType(provider)
                .listModels(provider)
                .filter { modelType != ModelType.EMBEDDING || it.type == ModelType.EMBEDDING }
                .map { model ->
                    model.copy(
                        type = modelType,
                        inputModalities = ModelRegistry.MODEL_INPUT_MODALITIES.getData(model.modelId),
                        outputModalities = ModelRegistry.MODEL_OUTPUT_MODALITIES.getData(model.modelId),
                        abilities = ModelRegistry.MODEL_ABILITIES.getData(model.modelId),
                    )
                }
                .sortedBy { it.modelId }
        }.onFailure {
            Log.w("SettingModelPage", "listModels failed: ${it.safeFailureDiagnostic()}")
        }
    }
    LaunchedEffect(availableModels, modelId) {
        if (availableModels.isNotEmpty()) onModelsLoaded?.invoke(availableModels)
    }
    val selectedFallback = remember(modelId, availableModels) {
        modelId
            .takeIf { it.isNotBlank() && availableModels.none { model -> model.modelId == it } }
            ?.let { Model(modelId = it, displayName = it, type = modelType) }
    }
    val models = remember(availableModels, selectedFallback) {
        if (selectedFallback == null) {
            availableModels
        } else {
            listOf(selectedFallback) + availableModels
        }
    }
    val selectedModelId = remember(modelId, models) {
        models.firstOrNull { it.modelId == modelId }?.id
    }

    ModelSelector(
        modelId = selectedModelId,
        type = modelType,
        onSelect = { model ->
            if (onModelSelected != null) onModelSelected(model) else onModelIdChange(model.modelId)
        },
        providers = listOf(provider.copy(models = models)),
        modifier = modifier
    )
}

@Composable
private fun SeparateOpenAIConfigForm(
    title: String,
    description: String,
    toggleLabel: String,
    enabled: Boolean,
    apiKey: String,
    baseUrl: String,
    chatCompletionsPath: String,
    useResponseApi: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    onApiKeyChange: (String) -> Unit,
    onBaseUrlChange: (String) -> Unit,
    onChatCompletionsPathChange: (String) -> Unit,
    onUseResponseApiChange: (Boolean) -> Unit,
) {
    FormItem(
        label = {
            Text(title)
        },
        description = {
            Text(description)
        }
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(toggleLabel)
            Switch(
                checked = enabled,
                onCheckedChange = onEnabledChange
            )
        }

        if (enabled) {
            val apiKeyDraft = rememberTextFieldDraft(
                key = "$title:apiKey",
                externalValue = apiKey,
                onCommit = { value -> onApiKeyChange(value); true },
            )
            val baseUrlDraft = rememberTextFieldDraft(
                key = "$title:baseUrl",
                externalValue = baseUrl,
                onCommit = { value -> onBaseUrlChange(value); true },
            )
            val pathDraft = rememberTextFieldDraft(
                key = "$title:chatCompletionsPath",
                externalValue = chatCompletionsPath,
                onCommit = { value -> onChatCompletionsPathChange(value); true },
            )
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = apiKeyDraft.value,
                    onValueChange = apiKeyDraft::updateValue,
                    label = { Text("API Key") },
                    modifier = Modifier.fillMaxWidth().onFocusChanged {
                        apiKeyDraft.updateFocus(it.isFocused)
                    },
                )
                OutlinedTextField(
                    value = baseUrlDraft.value,
                    onValueChange = baseUrlDraft::updateValue,
                    label = { Text("Base URL") },
                    modifier = Modifier.fillMaxWidth().onFocusChanged {
                        baseUrlDraft.updateFocus(it.isFocused)
                    },
                )
                OutlinedTextField(
                    value = pathDraft.value,
                    onValueChange = pathDraft::updateValue,
                    label = { Text("Chat Completions Path") },
                    modifier = Modifier.fillMaxWidth().onFocusChanged {
                        pathDraft.updateFocus(it.isFocused)
                    },
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("使用 Responses API")
                    Switch(
                        checked = useResponseApi,
                        onCheckedChange = onUseResponseApiChange
                    )
                }
            }
        }
    }
}

@Composable
internal fun ModelFeatureCard(
    modifier: Modifier = Modifier,
    description: @Composable () -> Unit = {},
    icon: @Composable () -> Unit,
    title: @Composable () -> Unit,
    actions: @Composable RowScope.() -> Unit
) {
    OutlinedCard(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.outlinedCardColors(
            containerColor = CustomColors.listItemColors.containerColor
        )
    ) {
        Column(
            modifier = Modifier.padding(16.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    ProvideTextStyle(MaterialTheme.typography.titleMedium) {
                        title()
                    }
                    ProvideTextStyle(
                        MaterialTheme.typography.bodySmall.copy(
                            color = LocalContentColor.current.copy(alpha = 0.6f)
                        )
                    ) {
                        description()
                    }
                }
                Box(
                    modifier = Modifier
                        .size(40.dp),
                    contentAlignment = Alignment.Center
                ) {
                    icon()
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                actions()
            }
        }
    }
}
