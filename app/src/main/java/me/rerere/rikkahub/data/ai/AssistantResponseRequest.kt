package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.flow.transformWhile
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.MessageChunk
import me.rerere.ai.ui.abnormalFinishReason
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

internal class EmptyAssistantResponseException : IllegalStateException("模型接口没有返回可显示的回复，请手动重试。")

internal suspend fun requestAssistantResponse(
    provider: Provider<ProviderSetting>,
    providerSetting: ProviderSetting,
    messages: List<UIMessage>,
    params: TextGenerationParams,
    stream: Boolean,
    stopRequested: () -> Boolean = { false },
    onChunk: suspend (MessageChunk) -> Unit,
) {
    var sawOutput = false
    suspend fun deliver(chunk: MessageChunk) {
        // Use the same acceptance rule for empty-response detection and its diagnostic count.
        val outputParts = chunk.choices.sumOf { choice ->
            val message = choice.delta ?: choice.message
            if (message?.role != MessageRole.ASSISTANT) 0 else message.parts.count { part ->
                when (part) {
                    is UIMessagePart.Text -> part.text.isNotBlank()
                    is UIMessagePart.Reasoning -> part.reasoning.isNotBlank()
                    is UIMessagePart.Image -> part.url.isNotBlank()
                    is UIMessagePart.Video -> part.url.isNotBlank()
                    is UIMessagePart.Audio -> part.url.isNotBlank()
                    is UIMessagePart.Document -> part.url.isNotBlank()
                    else -> true
                }
            }
        }
        sawOutput = sawOutput || outputParts > 0 || abnormalFinishReason(chunk.choices.firstOrNull()?.finishReason) != null
        params.responseDiagnostics?.consumed(chunk, outputParts)
        try {
            onChunk(chunk)
        } catch (failure: Throwable) {
            if (failure !is kotlinx.coroutines.CancellationException) {
                params.responseDiagnostics?.failureStage = "client_processing"
            }
            throw failure
        }
    }
    if (!stream) {
        deliver(provider.generateText(providerSetting, messages, params))
        // Non-streaming calls historically return normally even when the provider supplied no parts.
        if (!sawOutput) params.responseDiagnostics?.failureStage = "empty_output"
        return
    }

    // 请求可能已经在服务端执行；断流或空输出都交给用户决定是否重发。
    provider.streamText(providerSetting, messages, params).transformWhile<MessageChunk, Unit> { chunk ->
        deliver(chunk)
        // Stopping this collector unwinds the provider stream without cancelling its conversation job.
        !stopRequested()
    }.collect {}
    if (!sawOutput) throw EmptyAssistantResponseException()
}
