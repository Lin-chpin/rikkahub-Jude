package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.dokar.sonner.ToastType
import me.rerere.ai.provider.ModelType
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Notebook01
import me.rerere.hugeicons.stroke.Tools
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.findSelectedMcpToolSemanticModel
import me.rerere.rikkahub.data.ai.tools.isMcpEmbeddingModel
import me.rerere.rikkahub.data.ai.tools.selectedEmbeddingModelId
import me.rerere.rikkahub.data.ai.tools.supportsMcpEmbeddings
import me.rerere.rikkahub.data.datastore.McpToolSemanticConfig
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.components.ai.ModelSelector
import me.rerere.rikkahub.ui.components.ui.FormItem
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.hooks.rememberTextFieldDraft

@Composable
internal fun DefaultMcpToolSemanticSetting(settings: Settings, vm: SettingVM) {
    var showModal by remember { mutableStateOf(false) }
    val config = settings.mcpToolSemanticConfig
    val toaster = LocalToaster.current
    val enableHint = stringResource(R.string.setting_model_page_mcp_semantic_enable_first)
    fun updateConfig(updated: McpToolSemanticConfig) = vm.updateSettings { current ->
        current.copy(mcpToolSemanticConfig = updated)
    }

    ModelFeatureCard(
        title = { Text(stringResource(R.string.setting_model_page_mcp_semantic_model)) },
        icon = { Icon(HugeIcons.Notebook01, null) },
        actions = {
            Box(modifier = Modifier.weight(1f)) {
                when {
                    !config.enabled -> TextButton(onClick = { toaster.show(enableHint, type = ToastType.Error) }) {
                        Text(stringResource(R.string.model_list_select_model))
                    }

                    config.useSeparateApi -> SeparateOpenAIModelSelector(
                        providerName = stringResource(R.string.setting_model_page_mcp_semantic_provider_name),
                        modelId = config.selectedEmbeddingModelId(),
                        apiKey = config.apiKey,
                        baseUrl = config.baseUrl,
                        onModelIdChange = { updateConfig(config.copy(embeddingModelId = it)) },
                        modelType = ModelType.EMBEDDING,
                        modifier = Modifier.wrapContentWidth(),
                    )

                    else -> {
                        val providers = remember(settings.providers) {
                            settings.providers.filter { it.supportsMcpEmbeddings() }.map { provider ->
                                provider.copyProvider(
                                    models = provider.models.filter { model ->
                                        model.isMcpEmbeddingModel() &&
                                            model.providerOverwrite?.supportsMcpEmbeddings() != false
                                    }.map { it.copy(type = ModelType.EMBEDDING) },
                                )
                            }
                        }
                        ModelSelector(
                            modelId = settings.findSelectedMcpToolSemanticModel()?.id,
                            type = ModelType.EMBEDDING,
                            onSelect = { model ->
                                updateConfig(config.copy(modelUuid = model.id.takeIf { model.modelId.isNotBlank() }))
                            },
                            providers = providers,
                            allowClear = true,
                            unselectedLabel = stringResource(R.string.setting_model_page_mcp_semantic_select_embedding),
                            modifier = Modifier.wrapContentWidth(),
                        )
                    }
                }
            }
            IconButton(
                onClick = { showModal = true },
                colors = IconButtonDefaults.filledTonalIconButtonColors(),
            ) {
                Icon(HugeIcons.Tools, contentDescription = stringResource(R.string.setting_model_page_mcp_semantic_api))
            }
        },
    )

    if (showModal) {
        ModelSettingsSheet(onDismissRequest = { showModal = false }) {
            McpSemanticApiForm(config = config, onUpdate = ::updateConfig)
        }
    }
}

@Composable
private fun McpSemanticApiForm(config: McpToolSemanticConfig, onUpdate: (McpToolSemanticConfig) -> Unit) {
    var showEnableHint by remember { mutableStateOf(false) }
    Column(
        modifier = Modifier.fillMaxWidth().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FormItem(
            label = { Text(stringResource(R.string.setting_model_page_mcp_semantic_model)) },
            description = { Text(stringResource(R.string.setting_model_page_mcp_semantic_model_desc)) },
        ) {
            McpConfigSwitch(
                label = stringResource(R.string.setting_model_page_mcp_semantic_enabled),
                checked = config.enabled,
                onCheckedChange = {
                    showEnableHint = false
                    onUpdate(config.copy(enabled = it))
                },
            )
        }
        FormItem(
            label = { Text(stringResource(R.string.setting_model_page_mcp_semantic_api)) },
            description = { Text(stringResource(R.string.setting_model_page_mcp_semantic_api_desc)) },
        ) {
            McpConfigSwitch(
                label = stringResource(R.string.setting_model_page_mcp_semantic_separate_api),
                checked = config.enabled && config.useSeparateApi,
                onCheckedChange = {
                    if (config.enabled) {
                        onUpdate(config.copy(useSeparateApi = it))
                    } else {
                        showEnableHint = true
                    }
                },
            )
            if (showEnableHint && !config.enabled) {
                Text(
                    text = stringResource(R.string.setting_model_page_mcp_semantic_enable_first),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (config.enabled && config.useSeparateApi) {
                val apiKeyDraft = rememberTextFieldDraft(
                    key = "mcpToolSemanticApiKey",
                    externalValue = config.apiKey,
                    onCommit = { value -> onUpdate(config.copy(apiKey = value)); true },
                )
                OutlinedTextField(
                    value = apiKeyDraft.value,
                    onValueChange = apiKeyDraft::updateValue,
                    label = { Text(stringResource(R.string.setting_provider_page_api_key)) },
                    modifier = Modifier.fillMaxWidth().onFocusChanged { apiKeyDraft.updateFocus(it.isFocused) },
                )
                val baseUrlDraft = rememberTextFieldDraft(
                    key = "mcpToolSemanticBaseUrl",
                    externalValue = config.baseUrl,
                    onCommit = { value -> onUpdate(config.copy(baseUrl = value)); true },
                )
                OutlinedTextField(
                    value = baseUrlDraft.value,
                    onValueChange = baseUrlDraft::updateValue,
                    label = { Text(stringResource(R.string.setting_provider_page_api_base_url)) },
                    modifier = Modifier.fillMaxWidth().onFocusChanged { baseUrlDraft.updateFocus(it.isFocused) },
                )
            }
        }
    }
}

@Composable
private fun McpConfigSwitch(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label)
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
