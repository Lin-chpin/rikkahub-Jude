package me.rerere.rikkahub.service

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.Assistant

internal fun widgetAnswer(
    settings: Settings,
    assistant: Assistant,
    providers: ProviderManager,
    prompt: String,
): Flow<String> = widgetAnswer(settings, assistant, prompt, providers::getProviderByType)

internal fun widgetAnswer(
    settings: Settings,
    assistant: Assistant,
    prompt: String,
    resolveProvider: (ProviderSetting) -> Provider<ProviderSetting>,
): Flow<String> = flow {
    require(prompt.length <= 4096 && prompt.isNotBlank())
    val model = checkNotNull(settings.findModelById(assistant.chatModelId ?: settings.chatModelId))
    check(model.type == ModelType.CHAT)
    val provider = checkNotNull(model.findProvider(settings.providers))
    check(provider.enabled)
    val handler = resolveProvider(provider)
    val messages = listOf(UIMessage.user(prompt))
    val params = TextGenerationParams(
        // Custom request bodies can replace messages, inject tools or override the token limit.
        model = model.copy(tools = emptySet(), customBodies = emptyList()),
        maxTokens = 512,
        suppressContentLogs = true,
    )
    val chunks = if (assistant.streamOutput) {
        handler.streamText(provider, messages, params)
    } else {
        flowOf(handler.generateText(provider, messages, params))
    }
    val answer = StringBuilder()
    chunks.collect { chunk ->
        val choice = chunk.choices.firstOrNull() ?: return@collect
        val message = choice.delta ?: choice.message ?: return@collect
        val previousLength = answer.length
        for (part in message.parts) {
            if (part is UIMessagePart.Text) {
                check(part.text.length <= 8192 - answer.length)
                answer.append(part.text)
            }
        }
        if (answer.length > previousLength && answer.isNotBlank()) emit(answer.toString())
    }
    check(answer.isNotBlank())
}
