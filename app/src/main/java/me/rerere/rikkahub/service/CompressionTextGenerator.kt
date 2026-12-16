package me.rerere.rikkahub.service

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.prompts.COMPRESS_FACT_QUALITY_RULES
import me.rerere.rikkahub.data.ai.prompts.COMPRESS_SPEAKER_RULES
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_COMPRESS_PROMPT
import me.rerere.rikkahub.data.ai.prompts.VOICE_CALL_COMPRESS_PROMPT
import me.rerere.rikkahub.data.datastore.CompressOpenAIConfig
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import me.rerere.rikkahub.utils.applyPlaceholders
import java.util.Locale

internal data class CompressionSpeakers(val userName: String, val assistantName: String) {
    companion object {
        fun from(userName: String, assistantName: String) = CompressionSpeakers(
            userName.trim().ifBlank { "用户" }, assistantName.trim().ifBlank { "助手" },
        )
    }
}

internal class CompressionTextGenerator(
    providerManager: ProviderManager,
    private val settings: Settings,
    private val speakers: CompressionSpeakers? = null,
    chatModel: Model? = settings.getCurrentChatModel(),
) {
    private val compressionModel = resolveCompressionModel(settings, chatModel)
        ?: throw IllegalStateException("No model available for compression")
    private val compressionProvider = if (settings.compressOpenAIConfig.enabled) {
        ProviderSetting.OpenAI().withCompressionApiOverride(settings.compressOpenAIConfig)
    } else {
        compressionModel.findProvider(settings.providers) ?: throw IllegalStateException("Provider not found")
    }
    private val providerHandler = providerManager.getProviderByType(compressionProvider)

    suspend fun generate(
        content: String,
        targetTokens: Int?,
        additionalContext: String,
        requiredInstructions: String = "",
    ): String? {
        val prompt = renderCompressionPrompt(
            settings = settings,
            content = content,
            targetTokens = targetTokens,
            additionalContext = additionalContext,
            requiredInstructions = requiredInstructions,
            speakers = speakers,
        )
        return generatePrompt(prompt)
    }

    suspend fun generatePrompt(prompt: String): String? {
        return providerHandler.generateText(
            providerSetting = compressionProvider,
            messages = listOf(UIMessage.user(prompt)),
            params = TextGenerationParams(model = compressionModel, maxTokens = null),
        ).choices.firstOrNull()?.message?.toText()?.let(::cleanCompressionSummary)
            ?.takeIf { it.isNotBlank() }
    }
}

private fun CompressionSpeakers.rules() = COMPRESS_SPEAKER_RULES.applyPlaceholders(
    "user_name" to userName, "assistant_name" to assistantName,
)

internal fun renderVoiceCallCompressionPrompt(
    speakers: CompressionSpeakers,
    content: String,
    knownContext: String,
    instructions: String,
): String = VOICE_CALL_COMPRESS_PROMPT.applyPlaceholders(
    "speaker_rules" to speakers.rules(),
    "fact_quality_rules" to COMPRESS_FACT_QUALITY_RULES,
    "content" to content,
) + "\n\n$knownContext\n\n$instructions"

internal fun renderCompressionPrompt(
    // Keep existing callers compatible while ignoring templates restored from old backups.
    @Suppress("UNUSED_PARAMETER") settings: Settings,
    content: String,
    targetTokens: Int?,
    additionalContext: String,
    locale: String = Locale.getDefault().displayName,
    requiredInstructions: String = "",
    speakers: CompressionSpeakers? = null,
): String {
    val rendered = DEFAULT_COMPRESS_PROMPT.applyPlaceholders(
        "content" to content,
        "additional_context" to additionalContext,
        "locale" to locale,
        "speaker_rules" to speakers?.rules().orEmpty(),
        "fact_quality_rules" to COMPRESS_FACT_QUALITY_RULES,
    )
    return buildString {
        append(rendered)
        if (requiredInstructions.isNotBlank()) append("\n\n$requiredInstructions")
        if (targetTokens != null) {
            append("\n\nSummary budget: approximately $targetTokens tokens; use complete sentences.")
        }
    }
}

internal fun cleanCompressionSummary(text: String): String = text
    .replace(Regex("<think\\b[^>]*>.*?(?:</think\\s*>|$)", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)), "")
    .trim()

internal fun ProviderSetting.withCompressionApiOverride(
    config: CompressOpenAIConfig,
): ProviderSetting {
    if (!config.enabled) return this
    return ProviderSetting.OpenAI(
        apiKey = config.apiKey,
        baseUrl = config.baseUrl,
        chatCompletionsPath = config.chatCompletionsPath,
        useResponseApi = config.useResponseApi,
    )
}

internal fun Model.withCompressionModelOverride(
    config: CompressOpenAIConfig,
): Model {
    if (!config.enabled || config.modelId.isBlank()) return this
    return copy(
        modelId = config.modelId.trim(),
        contextLength = config.contextLength,
        contextLengthFallbackConfirmed = config.contextLengthFallbackConfirmed,
        contextLengthFromApi = config.contextLengthFromApi,
    )
}
