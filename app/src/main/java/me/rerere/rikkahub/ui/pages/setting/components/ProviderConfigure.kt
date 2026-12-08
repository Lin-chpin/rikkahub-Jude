package me.rerere.rikkahub.ui.pages.setting.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Checkbox
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.dokar.sonner.ToastType
import me.rerere.ai.provider.ClaudePromptCacheTtl
import me.rerere.ai.provider.GoogleAuthType
import me.rerere.ai.provider.OPENAI_CODEX_BASE_URL
import me.rerere.ai.provider.OpenAIAuthType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.chatErrorExplanation
import me.rerere.rikkahub.data.ai.openai.OpenAICodexAuthService
import me.rerere.rikkahub.data.ai.openai.OpenAICodexDeviceCode
import me.rerere.rikkahub.data.ai.gemini.GeminiOAuthAccountRepository
import me.rerere.rikkahub.data.datastore.DEFAULT_PROVIDERS
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.View
import me.rerere.hugeicons.stroke.ViewOff
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.hooks.rememberTextFieldDraft
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import kotlin.reflect.KClass

@Composable
fun ProviderConfigure(
    provider: ProviderSetting,
    modifier: Modifier = Modifier,
    onEdit: (provider: ProviderSetting) -> Unit
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = modifier
    ) {
        // Type
        if (!provider.builtIn) {
            SingleChoiceSegmentedButtonRow(
                modifier = Modifier.fillMaxWidth()
            ) {
                ProviderSetting.Types.forEachIndexed { index, type ->
                    SegmentedButton(
                        shape = SegmentedButtonDefaults.itemShape(
                            index = index,
                            count = ProviderSetting.Types.size
                        ),
                        label = {
                            Text(type.simpleName ?: "")
                        },
                        selected = provider::class == type,
                        onClick = {
                            onEdit(provider.convertTo(type))
                        }
                    )
                }
            }
        }

        // [!] just for debugging
        // Text(JsonInstant.encodeToString(provider), fontSize = 10.sp)

        // Provider Configure
        when (provider) {
            is ProviderSetting.OpenAI -> {
                ProviderConfigureOpenAI(provider, onEdit)
            }

            is ProviderSetting.Google -> {
                ProviderConfigureGoogle(provider, onEdit)
            }

            is ProviderSetting.Claude -> {
                ProviderConfigureClaude(provider, onEdit)
            }
        }
    }
}

fun ProviderSetting.convertTo(type: KClass<out ProviderSetting>): ProviderSetting {
    if (this::class == type) {
        return this
    }

    val apiKey = when (this) {
        is ProviderSetting.OpenAI -> this.apiKey
        is ProviderSetting.Google -> this.apiKey
        is ProviderSetting.Claude -> this.apiKey
    }

    val sourceBaseUrl = when (this) {
        is ProviderSetting.OpenAI -> this.baseUrl
        is ProviderSetting.Google -> this.baseUrl
        is ProviderSetting.Claude -> this.baseUrl
    }
    val targetDefaultBaseUrl = when (type) {
        ProviderSetting.OpenAI::class -> ProviderSetting.OpenAI().baseUrl
        ProviderSetting.Google::class -> ProviderSetting.Google().baseUrl
        ProviderSetting.Claude::class -> ProviderSetting.Claude().baseUrl
        else -> error("Unsupported provider type: $type")
    }
    val convertedBaseUrl = sourceBaseUrl.convertToTargetBaseUrl(targetDefaultBaseUrl)

    return when (type) {
        ProviderSetting.OpenAI::class -> ProviderSetting.OpenAI(
            id = this.id,
            enabled = this.enabled,
            name = this.name,
            models = this.models,
            balanceOption = this.balanceOption,
            builtIn = this.builtIn,
            description = this.description,
            shortDescription = this.shortDescription,
            apiKey = apiKey,
            baseUrl = convertedBaseUrl
        )

        ProviderSetting.Google::class -> ProviderSetting.Google(
            id = this.id,
            enabled = this.enabled,
            name = this.name,
            models = this.models,
            balanceOption = this.balanceOption,
            builtIn = this.builtIn,
            description = this.description,
            shortDescription = this.shortDescription,
            apiKey = apiKey,
            baseUrl = convertedBaseUrl
        )

        ProviderSetting.Claude::class -> ProviderSetting.Claude(
            id = this.id,
            enabled = this.enabled,
            name = this.name,
            models = this.models,
            balanceOption = this.balanceOption,
            builtIn = this.builtIn,
            description = this.description,
            shortDescription = this.shortDescription,
            apiKey = apiKey,
            baseUrl = convertedBaseUrl
        )

        else -> error("Unsupported provider type: $type")
    }
}

internal fun ProviderSetting.defaultBaseUrlForReset(): String {
    if (this is ProviderSetting.OpenAI && authType == OpenAIAuthType.CHATGPT_SUBSCRIPTION) {
        return OPENAI_CODEX_BASE_URL
    }
    val defaultProvider = DEFAULT_PROVIDERS.find { it.id == id }
    if (defaultProvider != null) {
        when (this) {
            is ProviderSetting.OpenAI -> if (defaultProvider is ProviderSetting.OpenAI) return defaultProvider.baseUrl
            is ProviderSetting.Google -> if (defaultProvider is ProviderSetting.Google) return defaultProvider.baseUrl
            is ProviderSetting.Claude -> if (defaultProvider is ProviderSetting.Claude) return defaultProvider.baseUrl
        }
    }

    return when (this) {
        is ProviderSetting.OpenAI -> ProviderSetting.OpenAI().baseUrl
        is ProviderSetting.Google -> ProviderSetting.Google().baseUrl
        is ProviderSetting.Claude -> ProviderSetting.Claude().baseUrl
    }
}

internal fun ProviderSetting.resetBaseUrlToDefault(): ProviderSetting {
    val defaultBaseUrl = defaultBaseUrlForReset()
    return when (this) {
        is ProviderSetting.OpenAI -> this.copy(baseUrl = defaultBaseUrl)
        is ProviderSetting.Google -> this.copy(baseUrl = defaultBaseUrl)
        is ProviderSetting.Claude -> this.copy(baseUrl = defaultBaseUrl)
    }
}

internal fun ProviderSetting.isUsingDefaultBaseUrl(): Boolean {
    val baseUrl = when (this) {
        is ProviderSetting.OpenAI -> this.baseUrl
        is ProviderSetting.Google -> this.baseUrl
        is ProviderSetting.Claude -> this.baseUrl
    }
    return baseUrl == defaultBaseUrlForReset()
}

private fun String.convertToTargetBaseUrl(targetDefaultBaseUrl: String): String {
    val sourceUrl = this.toHttpUrlOrNull() ?: return this
    val sourceHost = sourceUrl.host.lowercase()
    if (sourceHost in OFFICIAL_PROVIDER_HOSTS) {
        return targetDefaultBaseUrl
    }

    val targetUrl = targetDefaultBaseUrl.toHttpUrlOrNull() ?: return this
    val convertedPath = sourceUrl.encodedPath.convertToTargetPath(targetUrl.encodedPath)
    return sourceUrl.newBuilder()
        .encodedPath(convertedPath)
        .build()
        .toString()
}

private fun String.convertToTargetPath(targetPath: String): String {
    val source = this.normalizePath()
    val target = targetPath.normalizePath()

    val replaced = when {
        source.lowercase().endsWith(V1_BETA_SUFFIX) -> source.dropLast(V1_BETA_SUFFIX.length) + target
        source.lowercase().endsWith(V1_SUFFIX) -> source.dropLast(V1_SUFFIX.length) + target
        source.isBlank() -> target
        else -> source + target
    }

    return replaced.normalizePath()
}

private fun String.normalizePath(): String {
    val value = this.trim()
    if (value.isEmpty() || value == "/") {
        return ""
    }
    val path = if (value.startsWith("/")) value else "/$value"
    return path.trimEnd('/')
}

private fun String.isValidBaseUrl(): Boolean = this.toHttpUrlOrNull() != null

private const val OPENAI_OFFICIAL_HOST = "api.openai.com"
private const val OPENAI_CODEX_HOST = "chatgpt.com"
private const val GOOGLE_OFFICIAL_HOST = "generativelanguage.googleapis.com"
private const val CLAUDE_OFFICIAL_HOST = "api.anthropic.com"
private const val V1_SUFFIX = "/v1"
private const val V1_BETA_SUFFIX = "/v1beta"
private val OFFICIAL_PROVIDER_HOSTS = setOf(
    OPENAI_OFFICIAL_HOST,
    OPENAI_CODEX_HOST,
    GOOGLE_OFFICIAL_HOST,
    CLAUDE_OFFICIAL_HOST
)

@Composable
private fun rememberProviderTextDraft(
    providerId: Any,
    field: String,
    value: String,
    onCommit: (String) -> Unit,
) = rememberTextFieldDraft(
    key = providerId to field,
    externalValue = value,
    onCommit = { updated ->
        onCommit(updated)
        true
    },
)

internal fun ProviderSetting.OpenAI.supportsChatGPTSubscription(): Boolean {
    return baseUrl.toHttpUrlOrNull()?.host?.lowercase() in setOf(
        OPENAI_OFFICIAL_HOST,
        OPENAI_CODEX_HOST,
    )
}

@Composable
private fun ColumnScope.ProviderConfigureOpenAI(
    provider: ProviderSetting.OpenAI,
    onEdit: (provider: ProviderSetting.OpenAI) -> Unit
) {
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val codexAuthService = koinInject<OpenAICodexAuthService>()
    var authJob by remember(provider.id) { mutableStateOf<Job?>(null) }
    var deviceCode by remember(provider.id) { mutableStateOf<OpenAICodexDeviceCode?>(null) }
    var authError by remember(provider.id) { mutableStateOf<String?>(null) }
    var signingIn by remember(provider.id) { mutableStateOf(false) }
    var showCodexTutorial by remember(provider.id) { mutableStateOf(false) }
    var pendingAuthType by remember(provider.id) { mutableStateOf<OpenAIAuthType?>(null) }
    val selectedAuthType = provider.authType
    val supportedAuthTypes = if (provider.supportsChatGPTSubscription()) {
        OpenAIAuthType.entries
    } else {
        listOf(OpenAIAuthType.API_KEY)
    }
    val hasApiCredentials = provider.apiKey.isNotBlank()
    val hasSubscriptionCredentials = provider.codexCredentials != null
    val hasAuthConflict = hasApiCredentials && hasSubscriptionCredentials

    fun selectAuthType(authType: OpenAIAuthType) {
        if (authType == provider.authType) return
        if (hasAuthConflict) {
            pendingAuthType = authType
        } else {
            onEdit(provider.switchAuthType(authType))
        }
    }

    fun startCodexSignIn() {
        authJob?.cancel()
        authJob = scope.launch {
            signingIn = true
            authError = null
            try {
                val signedIn = codexAuthService.signIn(
                    provider.id,
                    activateSubscription = !hasApiCredentials,
                ) { code ->
                    deviceCode = code
                    context.getSystemService(ClipboardManager::class.java)
                        ?.setPrimaryClip(ClipData.newPlainText("OpenAI Codex device code", code.userCode))
                    launchCodexAuthorization(context, code.verificationUrl)
                }
                deviceCode = null
                val updatedProvider = provider.copy(codexCredentials = signedIn)
                onEdit(updatedProvider)
                if (hasApiCredentials && provider.authType != OpenAIAuthType.CHATGPT_SUBSCRIPTION) {
                    pendingAuthType = OpenAIAuthType.CHATGPT_SUBSCRIPTION
                } else {
                    onEdit(updatedProvider.switchAuthType(OpenAIAuthType.CHATGPT_SUBSCRIPTION))
                }
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (error: Exception) {
                authError = error.chatErrorExplanation()
            } finally {
                signingIn = false
                authJob = null
            }
        }
    }

    provider.description()

    Row(
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(stringResource(id = R.string.setting_provider_page_enable), modifier = Modifier.weight(1f))
        Checkbox(
            checked = provider.enabled,
            onCheckedChange = {
                onEdit(provider.copy(enabled = it))
            }
        )
    }

    val nameDraft = rememberProviderTextDraft(provider.id, "openaiName", provider.name) {
        onEdit(provider.copy(name = it.trim()))
    }
    OutlinedTextField(
        value = nameDraft.value,
        onValueChange = nameDraft::updateValue,
        label = {
            Text(stringResource(id = R.string.setting_provider_page_name))
        },
        modifier = Modifier.fillMaxWidth().onFocusChanged { nameDraft.updateFocus(it.isFocused) },
    )

    Text(stringResource(R.string.setting_provider_page_auth_method))
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        supportedAuthTypes.forEachIndexed { index, authType ->
            SegmentedButton(
                shape = SegmentedButtonDefaults.itemShape(
                    index = index,
                    count = supportedAuthTypes.size,
                ),
                label = {
                    Text(
                        when (authType) {
                            OpenAIAuthType.API_KEY -> stringResource(R.string.setting_provider_page_api_key)
                            OpenAIAuthType.CHATGPT_SUBSCRIPTION -> stringResource(R.string.setting_provider_page_chatgpt_subscription)
                        }
                    )
                },
                selected = provider.authType == authType,
                onClick = { selectAuthType(authType) },
            )
        }
    }

    if (hasAuthConflict) {
        Text(
            text = stringResource(R.string.setting_provider_page_auth_conflict_warning),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }

    when (selectedAuthType) {
        OpenAIAuthType.API_KEY -> {
            var openAiKeyVisible by remember { mutableStateOf(false) }
            val apiKeyDraft = rememberProviderTextDraft(provider.id, "openaiApiKey", provider.apiKey) {
                onEdit(provider.copy(apiKey = it.trim()))
            }
            OutlinedTextField(
                value = apiKeyDraft.value,
                onValueChange = apiKeyDraft::updateValue,
                label = { Text(stringResource(id = R.string.setting_provider_page_api_key)) },
                modifier = Modifier.fillMaxWidth().onFocusChanged { apiKeyDraft.updateFocus(it.isFocused) },
                maxLines = 3,
                visualTransformation = if (openAiKeyVisible) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    IconButton(onClick = { openAiKeyVisible = !openAiKeyVisible }) {
                        Icon(if (openAiKeyVisible) HugeIcons.ViewOff else HugeIcons.View, contentDescription = null)
                    }
                },
            )
        }

        OpenAIAuthType.CHATGPT_SUBSCRIPTION -> {
            Text(
                text = stringResource(R.string.setting_provider_page_chatgpt_subscription_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val credentials = provider.codexCredentials
            if (credentials != null) {
                val accountLabel = listOfNotNull(credentials.email, credentials.planType)
                    .joinToString(" · ")
                    .ifBlank { stringResource(R.string.setting_provider_page_signed_in) }
                Text(
                    text = accountLabel,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedButton(
                    enabled = !signingIn,
                    onClick = {
                        showCodexTutorial = true
                    },
                ) {
                    Text(
                        stringResource(
                            if (signingIn) R.string.setting_provider_page_signing_in
                            else R.string.setting_provider_page_sign_in_chatgpt
                        )
                    )
                }
                if (credentials != null) {
                    TextButton(
                        onClick = {
                            scope.launch {
                                codexAuthService.signOut(provider.id)
                                onEdit(provider.copy(codexCredentials = null))
                            }
                        }
                    ) {
                        Text(stringResource(R.string.setting_provider_page_sign_out))
                    }
                }
            }
            authError?.let { error ->
                Text(
                    text = error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }

    val baseUrlDraft = rememberProviderTextDraft(provider.id, "openaiBaseUrl", provider.baseUrl) {
        onEdit(provider.copy(baseUrl = it.trim(), apiBaseUrl = it.trim()))
    }
    OutlinedTextField(
        value = baseUrlDraft.value,
        onValueChange = baseUrlDraft::updateValue,
        label = {
            Text(stringResource(id = R.string.setting_provider_page_api_base_url))
        },
        modifier = Modifier.fillMaxWidth().onFocusChanged { baseUrlDraft.updateFocus(it.isFocused) },
        isError = baseUrlDraft.value.isNotBlank() && !baseUrlDraft.value.isValidBaseUrl(),
        enabled = selectedAuthType == OpenAIAuthType.API_KEY,
    )

    if (selectedAuthType == OpenAIAuthType.API_KEY) {
        val pathField = if (provider.useResponseApi) "openaiResponsesPath" else "openaiChatPath"
        val pathValue = if (provider.useResponseApi) provider.responsesPath else provider.chatCompletionsPath
        val pathDraft = rememberProviderTextDraft(provider.id, pathField, pathValue) { value ->
            onEdit(
                if (provider.useResponseApi) {
                    provider.copy(responsesPath = value.trim())
                } else {
                    provider.copy(chatCompletionsPath = value.trim())
                }
            )
        }
        OutlinedTextField(
            value = pathDraft.value,
            onValueChange = pathDraft::updateValue,
            label = {
                Text(stringResource(id = R.string.setting_provider_page_api_path))
            },
            modifier = Modifier.fillMaxWidth().onFocusChanged { pathDraft.updateFocus(it.isFocused) },
            enabled = !provider.builtIn
        )
    }

    Row(
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(stringResource(id = R.string.setting_provider_page_response_api), modifier = Modifier.weight(1f))
        val responseAPIWarning = stringResource(id = R.string.setting_provider_page_response_api_warning)
        Checkbox(
            checked = provider.useResponseApi,
            enabled = selectedAuthType == OpenAIAuthType.API_KEY,
            onCheckedChange = {
                onEdit(provider.copy(useResponseApi = it))

                if (it && provider.baseUrl.toHttpUrlOrNull()?.host != "api.openai.com") {
                    toaster.show(
                        message = responseAPIWarning,
                        type = ToastType.Warning
                    )
                }
            }
        )
    }

    deviceCode?.let { code ->
        AlertDialog(
            onDismissRequest = {
                authJob?.cancel()
                deviceCode = null
            },
            title = { Text(stringResource(R.string.setting_provider_page_device_code_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.setting_provider_page_device_code_desc))
                    Text(
                        text = code.userCode,
                        style = MaterialTheme.typography.headlineMedium,
                        fontFamily = JetbrainsMono,
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        authJob?.cancel()
                        deviceCode = null
                    }
                ) {
                    Text(stringResource(R.string.cancel))
                }
            },
            confirmButton = {
                TextButton(onClick = { launchCodexAuthorization(context, code.verificationUrl) }) {
                    Text(stringResource(R.string.setting_provider_page_open_browser))
                }
            },
        )
    }

    CodexLoginTutorialDialog(
        visible = showCodexTutorial,
        onDismiss = { showCodexTutorial = false },
        onSkip = {
            showCodexTutorial = false
            startCodexSignIn()
        },
        onLogin = {
            showCodexTutorial = false
            startCodexSignIn()
        },
    )

    pendingAuthType?.let { authType ->
        AuthModeConflictDialog(
            onDismiss = { pendingAuthType = null },
            onConfirm = {
                pendingAuthType = null
                onEdit(provider.switchAuthType(authType))
            },
        )
    }
}

private fun launchCodexAuthorization(context: android.content.Context, verificationUrl: String) {
    runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(verificationUrl)))
    }
}

@Composable
private fun AuthModeConflictDialog(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.setting_provider_page_auth_conflict_title)) },
        text = { Text(stringResource(R.string.setting_provider_page_auth_conflict_message)) },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.confirm))
            }
        },
    )
}

@Composable
private fun ColumnScope.ProviderConfigureClaude(
    provider: ProviderSetting.Claude,
    onEdit: (provider: ProviderSetting.Claude) -> Unit
) {
    provider.description()

    Row(
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(stringResource(id = R.string.setting_provider_page_enable), modifier = Modifier.weight(1f))
        Checkbox(
            checked = provider.enabled,
            onCheckedChange = {
                onEdit(provider.copy(enabled = it))
            }
        )
    }

    val nameDraft = rememberProviderTextDraft(provider.id, "claudeName", provider.name) {
        onEdit(provider.copy(name = it.trim()))
    }
    OutlinedTextField(
        value = nameDraft.value,
        onValueChange = nameDraft::updateValue,
        label = {
            Text(stringResource(id = R.string.setting_provider_page_name))
        },
        modifier = Modifier.fillMaxWidth().onFocusChanged { nameDraft.updateFocus(it.isFocused) },
        maxLines = 3,
    )

    var claudeKeyVisible by remember { mutableStateOf(false) }
    val apiKeyDraft = rememberProviderTextDraft(provider.id, "claudeApiKey", provider.apiKey) {
        onEdit(provider.copy(apiKey = it.trim()))
    }
    OutlinedTextField(
        value = apiKeyDraft.value,
        onValueChange = apiKeyDraft::updateValue,
        label = {
            Text(stringResource(id = R.string.setting_provider_page_api_key))
        },
        modifier = Modifier.fillMaxWidth().onFocusChanged { apiKeyDraft.updateFocus(it.isFocused) },
        maxLines = 3,
        visualTransformation = if (claudeKeyVisible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = { claudeKeyVisible = !claudeKeyVisible }) {
                Icon(if (claudeKeyVisible) HugeIcons.ViewOff else HugeIcons.View, contentDescription = null)
            }
        },
    )

    val baseUrlDraft = rememberProviderTextDraft(provider.id, "claudeBaseUrl", provider.baseUrl) {
        onEdit(provider.copy(baseUrl = it.trim()))
    }
    OutlinedTextField(
        value = baseUrlDraft.value,
        onValueChange = baseUrlDraft::updateValue,
        label = {
            Text(stringResource(id = R.string.setting_provider_page_api_base_url))
        },
        modifier = Modifier.fillMaxWidth().onFocusChanged { baseUrlDraft.updateFocus(it.isFocused) },
        isError = baseUrlDraft.value.isNotBlank() && !baseUrlDraft.value.isValidBaseUrl()
    )

    Row(
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            stringResource(id = R.string.setting_provider_page_claude_prompt_caching),
            modifier = Modifier.weight(1f)
        )
        Checkbox(
            checked = provider.promptCaching,
            onCheckedChange = {
                onEdit(provider.copy(promptCaching = it))
            }
        )
    }

    if (provider.promptCaching) {
        Text(stringResource(id = R.string.setting_provider_page_claude_prompt_cache_ttl))
        SingleChoiceSegmentedButtonRow(
            modifier = Modifier.fillMaxWidth()
        ) {
            ClaudePromptCacheTtl.entries.forEachIndexed { index, ttl ->
                SegmentedButton(
                    shape = SegmentedButtonDefaults.itemShape(
                        index = index,
                        count = ClaudePromptCacheTtl.entries.size
                    ),
                    label = {
                        Text(
                            when (ttl) {
                                ClaudePromptCacheTtl.FIVE_MINUTES -> {
                                    stringResource(
                                        id = R.string.setting_provider_page_claude_prompt_cache_ttl_5m
                                    )
                                }

                                ClaudePromptCacheTtl.ONE_HOUR -> {
                                    stringResource(
                                        id = R.string.setting_provider_page_claude_prompt_cache_ttl_1h
                                    )
                                }
                            }
                        )
                    },
                    selected = provider.promptCacheTtl == ttl,
                    onClick = {
                        onEdit(provider.copy(promptCacheTtl = ttl))
                    }
                )
            }
        }
    }
}

@Composable
private fun ColumnScope.ProviderConfigureGoogle(
    provider: ProviderSetting.Google,
    onEdit: (provider: ProviderSetting.Google) -> Unit
) {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val accountRepository = koinInject<GeminiOAuthAccountRepository>()
    val subscriptionAccount by accountRepository.account.collectAsState()
    var pendingAuthType by remember(provider.id) { mutableStateOf<GoogleAuthType?>(null) }
    val hasApiCredentials = provider.apiKey.isNotBlank() || (
        provider.vertexAI && provider.useServiceAccount &&
            provider.serviceAccountEmail.isNotBlank() && provider.privateKey.isNotBlank()
        )
    val hasAuthConflict = hasApiCredentials && subscriptionAccount != null

    fun selectAuthType(authType: GoogleAuthType) {
        if (authType == provider.authType) return
        if (hasAuthConflict) {
            pendingAuthType = authType
        } else {
            onEdit(provider.switchAuthType(authType))
        }
    }

    val serviceAccountJsonLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        try {
            val content = context.contentResolver.openInputStream(uri)
                ?.bufferedReader()
                ?.readText()
                ?: return@rememberLauncherForActivityResult
            val json = Json.parseToJsonElement(content).jsonObject
            onEdit(
                provider.copy(
                    projectId = json["project_id"]?.jsonPrimitive?.contentOrNull?.ifEmpty { null }
                        ?: provider.projectId,
                    serviceAccountEmail = json["client_email"]?.jsonPrimitive?.contentOrNull?.ifEmpty { null }
                        ?: provider.serviceAccountEmail,
                    privateKey = json["private_key"]?.jsonPrimitive?.contentOrNull?.ifEmpty { null }
                        ?: provider.privateKey,
                )
            )
            toaster.show("Service account imported", type = ToastType.Success)
        } catch (e: Exception) {
            toaster.show("Failed to import: ${e.message}", type = ToastType.Error)
        }
    }

    provider.description()

    Row(
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(stringResource(id = R.string.setting_provider_page_enable), modifier = Modifier.weight(1f))
        Checkbox(
            checked = provider.enabled,
            onCheckedChange = {
                onEdit(provider.copy(enabled = it))
            }
        )
    }

    val nameDraft = rememberProviderTextDraft(provider.id, "googleName", provider.name) {
        onEdit(provider.copy(name = it.trim()))
    }
    OutlinedTextField(
        value = nameDraft.value,
        onValueChange = nameDraft::updateValue,
        label = {
            Text(stringResource(id = R.string.setting_provider_page_name))
        },
        modifier = Modifier.fillMaxWidth().onFocusChanged { nameDraft.updateFocus(it.isFocused) }
    )

    Text(stringResource(R.string.setting_provider_page_google_authentication))
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        val authTypes = listOf(
            GoogleAuthType.API_KEY to R.string.setting_provider_page_google_auth_api_key,
            GoogleAuthType.GEMINI_SUBSCRIPTION to R.string.setting_provider_page_google_auth_subscription,
        )
        authTypes.forEachIndexed { index, (authType, label) ->
            SegmentedButton(
                selected = provider.authType == authType,
                onClick = { selectAuthType(authType) },
                shape = SegmentedButtonDefaults.itemShape(index = index, count = authTypes.size),
            ) {
                Text(stringResource(label))
            }
        }
    }

    if (hasAuthConflict) {
        Text(
            text = stringResource(R.string.setting_provider_page_auth_conflict_warning),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }

    pendingAuthType?.let { authType ->
        AuthModeConflictDialog(
            onDismiss = { pendingAuthType = null },
            onConfirm = {
                pendingAuthType = null
                onEdit(provider.switchAuthType(authType))
            },
        )
    }

    if (provider.authType == GoogleAuthType.GEMINI_SUBSCRIPTION) {
        GeminiSubscriptionConfigure()
        return
    }

    Row(
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(stringResource(id = R.string.setting_provider_page_vertex_ai), modifier = Modifier.weight(1f))
        Checkbox(
            checked = provider.vertexAI,
            onCheckedChange = {
                onEdit(provider.copy(vertexAI = it))
            }
        )
    }

    if (!(provider.vertexAI && provider.useServiceAccount)) {
        var googleKeyVisible by remember { mutableStateOf(false) }
        val apiKeyDraft = rememberProviderTextDraft(provider.id, "googleApiKey", provider.apiKey) {
            onEdit(provider.copy(apiKey = it.trim()))
        }
        OutlinedTextField(
            value = apiKeyDraft.value,
            onValueChange = apiKeyDraft::updateValue,
            label = {
                Text(stringResource(id = R.string.setting_provider_page_api_key))
            },
            modifier = Modifier.fillMaxWidth().onFocusChanged { apiKeyDraft.updateFocus(it.isFocused) },
            maxLines = 3,
            visualTransformation = if (googleKeyVisible) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                IconButton(onClick = { googleKeyVisible = !googleKeyVisible }) {
                    Icon(if (googleKeyVisible) HugeIcons.ViewOff else HugeIcons.View, contentDescription = null)
                }
            },
        )
    }

    if (!provider.vertexAI) {
        val baseUrlDraft = rememberProviderTextDraft(provider.id, "googleBaseUrl", provider.baseUrl) {
            onEdit(provider.copy(baseUrl = it.trim()))
        }
        OutlinedTextField(
            value = baseUrlDraft.value,
            onValueChange = baseUrlDraft::updateValue,
            label = {
                Text(stringResource(id = R.string.setting_provider_page_api_base_url))
            },
            modifier = Modifier.fillMaxWidth().onFocusChanged { baseUrlDraft.updateFocus(it.isFocused) },
            isError = baseUrlDraft.value.isNotBlank() && (
                !baseUrlDraft.value.isValidBaseUrl() || !baseUrlDraft.value.endsWith("/v1beta")
            ),
            supportingText = if (!baseUrlDraft.value.endsWith("/v1beta")) {
                {
                    Text("The base URL usually ends with `/v1beta`")
                }
            } else null
        )
    } else {
        Row(
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                stringResource(id = R.string.setting_provider_page_use_service_account),
                modifier = Modifier.weight(1f)
            )
            Checkbox(
                checked = provider.useServiceAccount,
                onCheckedChange = {
                    onEdit(provider.copy(useServiceAccount = it))
                }
            )
        }

        if (provider.useServiceAccount) {
            OutlinedButton(
                onClick = { serviceAccountJsonLauncher.launch(arrayOf("application/json", "*/*")) },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(stringResource(R.string.setting_provider_page_import_service_account_json))
            }
            val emailDraft = rememberProviderTextDraft(provider.id, "googleServiceAccountEmail", provider.serviceAccountEmail) {
                onEdit(provider.copy(serviceAccountEmail = it.trim()))
            }
            OutlinedTextField(
                value = emailDraft.value,
                onValueChange = emailDraft::updateValue,
                label = {
                    Text(stringResource(id = R.string.setting_provider_page_service_account_email))
                },
                modifier = Modifier.fillMaxWidth().onFocusChanged { emailDraft.updateFocus(it.isFocused) }
            )
            var privateKeyVisible by remember { mutableStateOf(false) }
            val privateKeyDraft = rememberProviderTextDraft(provider.id, "googlePrivateKey", provider.privateKey) {
                onEdit(provider.copy(privateKey = it.trim()))
            }
            OutlinedTextField(
                value = privateKeyDraft.value,
                onValueChange = privateKeyDraft::updateValue,
                label = {
                    Text(stringResource(id = R.string.setting_provider_page_private_key))
                },
                modifier = Modifier.fillMaxWidth().onFocusChanged { privateKeyDraft.updateFocus(it.isFocused) },
                maxLines = 6,
                minLines = 3,
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = JetbrainsMono),
                visualTransformation = if (privateKeyVisible) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    IconButton(onClick = { privateKeyVisible = !privateKeyVisible }) {
                        Icon(if (privateKeyVisible) HugeIcons.ViewOff else HugeIcons.View, contentDescription = null)
                    }
                },
            )
            val locationDraft = rememberProviderTextDraft(provider.id, "googleLocation", provider.location) {
                onEdit(provider.copy(location = it.trim()))
            }
            OutlinedTextField(
                value = locationDraft.value,
                onValueChange = locationDraft::updateValue,
                label = {
                    // https://cloud.google.com/vertex-ai/generative-ai/docs/learn/locations#available-regions
                    Text(stringResource(id = R.string.setting_provider_page_location))
                },
                modifier = Modifier.fillMaxWidth().onFocusChanged { locationDraft.updateFocus(it.isFocused) }
            )
            val projectIdDraft = rememberProviderTextDraft(provider.id, "googleProjectId", provider.projectId) {
                onEdit(provider.copy(projectId = it.trim()))
            }
            OutlinedTextField(
                value = projectIdDraft.value,
                onValueChange = projectIdDraft::updateValue,
                label = {
                    Text(stringResource(id = R.string.setting_provider_page_project_id))
                },
                modifier = Modifier.fillMaxWidth().onFocusChanged { projectIdDraft.updateFocus(it.isFocused) }
            )
        }
    }
}
