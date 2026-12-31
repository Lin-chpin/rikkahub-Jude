package me.rerere.ai.provider.providers.openai

import android.util.Base64
import android.util.Log
import androidx.core.net.toUri
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.supportsReasoning
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.AssistantTurnProtocol
import me.rerere.ai.provider.providers.PartGroup
import me.rerere.ai.provider.providers.isGeminiOpenAiEndpoint
import me.rerere.ai.provider.providers.groupPartsByToolBoundary
import me.rerere.ai.provider.providers.toGeminiToolSchema
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.ui.MessageChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessageChoice
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.ProviderResponseParseException
import me.rerere.ai.util.GenerationTimingTrace
import me.rerere.ai.util.textCharacterCount
import me.rerere.ai.util.configureReferHeaders
import me.rerere.ai.util.decodeAudioFileToWavBytes
import me.rerere.ai.util.encodeAudioBase64
import me.rerere.ai.util.encodeBase64
import me.rerere.common.android.recordToolImages
import me.rerere.ai.util.encodeMedia
import me.rerere.ai.util.json
import me.rerere.ai.util.mergeCustomBody
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import me.rerere.ai.util.reportedProviderError
import me.rerere.ai.util.streamProviderError
import me.rerere.ai.util.toHttpException
import me.rerere.ai.util.safeFailureDiagnostic
import me.rerere.ai.util.recordProviderFailure
import me.rerere.ai.util.stringSafe
import me.rerere.ai.util.toHeaders
import me.rerere.common.http.await
import me.rerere.common.http.withoutAutomaticReplay
import me.rerere.common.http.jsonArrayOrNull
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.jsonPrimitiveOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import me.rerere.common.http.suppressContentLogs
import me.rerere.common.http.privateRequestFailure
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import kotlin.time.Clock

private const val TAG = "ChatCompletionsAPI"

class ChatCompletionsAPI(
    private val client: OkHttpClient,
    keyRoulette: KeyRoulette,
    codexTokenProvider: OpenAICodexTokenProvider? = null,
) : OpenAIImpl {
    private val authenticator = OpenAIRequestAuthenticator(keyRoulette, codexTokenProvider)

    override suspend fun generateText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): MessageChunk = withContext(Dispatchers.IO) {
        val requestBody =
            buildChatCompletionRequest(
                messages = messages,
                params = params,
                providerSetting = providerSetting
            )

        val requestBuilder = Request.Builder()
            .url("${providerSetting.baseUrl}${providerSetting.chatCompletionsPath}")
            .headers(params.customHeaders.toHeaders())
            .suppressContentLogs(params.suppressContentLogs)
            .post(json.encodeToString(requestBody).toRequestBody("application/json".toMediaType()).withoutAutomaticReplay())
            .configureReferHeaders(providerSetting.baseUrl)
        val request = authenticator.authenticate(requestBuilder, providerSetting).build()

        client.newCall(request).await { response ->
            if (!response.isSuccessful) {
                if (params.suppressContentLogs) {
                    val failure = privateRequestFailure(null, response.code, response)
                    response.close()
                    throw failure
                }
                throw response.toHttpException()
            }

            val bodyStr = response.body?.string() ?: ""
            val bodyJson = json.parseToJsonElement(bodyStr).jsonObject
            bodyJson.reportedProviderError()?.let { throw it }

            // 从 JsonObject 中提取必要的信息
            val id = bodyJson["id"]?.jsonPrimitive?.contentOrNull ?: ""
            val model = bodyJson["model"]?.jsonPrimitive?.contentOrNull ?: ""
            val choice = bodyJson["choices"]?.jsonArray?.get(0)?.jsonObject ?: error("choices is null")

            val message = choice["message"]?.jsonObject ?: throw Exception("message is null")
            val finishReason = choice["finish_reason"]
                ?.jsonPrimitive
                ?.content
                ?: "unknown"
            val usage = parseTokenUsage(bodyJson["usage"] as? JsonObject, params)
            val parsedMessage = parseMessage(message)

            MessageChunk(
                id = id,
                model = model,
                choices = listOf(
                    UIMessageChoice(
                        index = 0,
                        delta = null,
                        message = parsedMessage,
                        finishReason = finishReason
                    )
                ),
                usage = usage
            )
        }
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<MessageChunk> = callbackFlow {
        val timing = GenerationTimingTrace("chat_completions:${params.model.id}")
        var receivedCharacters = 0
        val requestBody = buildChatCompletionRequest(
            messages = messages,
            params = params,
            providerSetting = providerSetting,
            stream = true,
        )

        val requestBuilder = Request.Builder()
            .url("${providerSetting.baseUrl}${providerSetting.chatCompletionsPath}")
            .headers(params.customHeaders.toHeaders())
            .suppressContentLogs(params.suppressContentLogs)
            .post(json.encodeToString(requestBody).toRequestBody("application/json".toMediaType()).withoutAutomaticReplay())
            .addHeader("Content-Type", "application/json")
            .configureReferHeaders(providerSetting.baseUrl)
        val request = authenticator.authenticate(requestBuilder, providerSetting).build()

        // just for debugging response body
        // println(client.newCall(request).await().body?.string())

        val completedNormally = AtomicBoolean(false)
        val toolCalls = ChatCompletionToolCalls()
        fun finishToolCalls(): MessageChunk? {
            val tools = try {
                toolCalls.finish()
            } catch (error: Exception) {
                throw ProviderResponseParseException("Chat Completions tool calls could not be parsed", error)
            }
            return if (tools.isNotEmpty()) {
                MessageChunk("", "", listOf(UIMessageChoice(
                    index = 0,
                    delta = UIMessage(role = MessageRole.ASSISTANT, parts = tools),
                    message = null,
                    finishReason = null,
                )))
            } else null
        }
        timing.mark("request_ready")
        val listener = object : EventSourceListener() {
            override fun onEvent(
                eventSource: EventSource,
                id: String?,
                type: String?,
                data: String
            ) {
                val normalizedData = data.trim()
                if (normalizedData == "[DONE]") {
                    val finalTools = try {
                        finishToolCalls()
                    } catch (error: ProviderResponseParseException) {
                        completedNormally.set(true)
                        close(error)
                        return
                    }
                    finalTools?.let { trySendBlocking(it).getOrThrow() }
                    timing.mark("sse_done", characters = receivedCharacters)
                    if (!params.suppressContentLogs) Log.i(TAG, "stream completed: [DONE]")
                    completedNormally.set(true)
                    close()
                    return
                }
                if (normalizedData.isBlank()) return
                timing.markOnce("sse_first_event_received")
                if (!params.suppressContentLogs) Log.d(TAG, "Chat Completions event received (${normalizedData.length} chars)")
                val events = try {
                    normalizedData.split("\n").filter { it.isNotBlank() }
                        .map { json.parseToJsonElement(it).jsonObject }
                } catch (error: Exception) {
                    Log.w(TAG, "Chat Completions response event parse failed type=${error::class.simpleName}")
                    completedNormally.set(true)
                    close(ProviderResponseParseException("Chat Completions event could not be parsed", error))
                    return
                }
                events.forEach { event ->
                    event.reportedProviderError()?.let { failure ->
                        completedNormally.set(true)
                        close(failure)
                        return
                    }
                    val messageChunk = try {
                        val id = event["id"]?.jsonPrimitive?.contentOrNull ?: ""
                        val model = event["model"]?.jsonPrimitive?.contentOrNull ?: ""
                        val choices = event["choices"]?.jsonArray ?: JsonArray(emptyList())
                        val choiceList = buildList {
                            if (choices.isNotEmpty()) {
                                val choice = choices[0].jsonObject
                                val message = choice["delta"]?.jsonObject ?: choice["message"]?.jsonObject
                                if (message == null) {
                                    choice["finish_reason"]?.jsonPrimitive?.contentOrNull?.let { reason ->
                                        add(UIMessageChoice(index = 0, delta = null, message = null, finishReason = reason))
                                    }
                                } else {
                                    val finishReason =
                                        choice["finish_reason"]?.jsonPrimitive?.contentOrNull
                                            ?: "unknown"
                                    (message["tool_calls"] as? JsonArray)?.let { calls ->
                                        toolCalls.accept(calls, snapshot = choice["delta"] == null)
                                    }
                                    val parsedMessage = parseMessage(JsonObject(message - "tool_calls"))
                                    add(
                                        UIMessageChoice(
                                            index = 0,
                                            delta = parsedMessage,
                                            message = null,
                                            finishReason = finishReason,
                                        )
                                    )
                                }
                            }
                        }
                        val usage = parseTokenUsage(event["usage"] as? JsonObject, params)
                        MessageChunk(
                            id = id,
                            model = model,
                            choices = choiceList,
                            usage = usage
                        )
                        } catch (error: Exception) {
                            Log.w(TAG, "Chat Completions response event parse failed type=${error::class.simpleName}")
                            completedNormally.set(true)
                            close(ProviderResponseParseException("Chat Completions response event could not be parsed", error))
                            return
                    }
                    val textCharacters = messageChunk.choices.sumOf {
                        ((it.delta ?: it.message)?.textCharacterCount()) ?: 0
                    }
                    receivedCharacters += textCharacters
                    timing.firstText("sse_text_received", messageChunk.id, textCharacters)
                    // SSE callbacks run on OkHttp threads; wait for the collector instead of losing deltas.
                    trySendBlocking(messageChunk).getOrThrow()
                    if (messageChunk.choices.any { it.finishReason in listOf("tool_calls", "stop", "length", "content_filter") }) {
                        val finalTools = try {
                            finishToolCalls()
                        } catch (error: ProviderResponseParseException) {
                            completedNormally.set(true)
                            close(error)
                            return
                        }
                        finalTools?.let { trySendBlocking(it).getOrThrow() }
                    }
                }
            }

            override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                if (completedNormally.get()) {
                    close()
                    return
                }
                if (params.suppressContentLogs) {
                    val failure = privateRequestFailure(t, response?.code, response)
                    failure.recordProviderFailure("openai_chat_completions", params)
                    response?.close()
                    close(failure)
                    return
                }
                val failure = response?.streamProviderError(t)
                    ?: t
                    ?: IllegalStateException("Chat Completions stream failed without an explicit cause")
                response?.close()
                Log.w(TAG, "Chat Completions stream request failed: ${failure.safeFailureDiagnostic()}")
                failure.recordProviderFailure("openai_chat_completions", params)
                close(failure)
            }

            override fun onClosed(eventSource: EventSource) {
                if (completedNormally.get()) {
                    close()
                } else {
                    if (!params.suppressContentLogs) Log.w(TAG, "stream closed before [DONE]")
                    close(IOException("SSE stream closed before [DONE]"))
                }
            }
        }

        val eventSource = EventSources.createFactory(client).newEventSource(request, listener)

        awaitClose {
            eventSource.cancel()
        }
    }


    internal fun buildChatCompletionRequest(
        messages: List<UIMessage>,
        params: TextGenerationParams,
        providerSetting: ProviderSetting.OpenAI,
        stream: Boolean = false,
    ): JsonObject {
        val host = providerSetting.baseUrl.toHttpUrl().host
        val isGeminiEndpoint = isGeminiOpenAiEndpoint(providerSetting.baseUrl)
        val chatMessages = if (params.useGptChatPrefix) messages.splitGptChatPrompt().chatMessages() else messages
        return buildJsonObject {
            put("model", params.model.modelId)
            if (!params.moveMessagesAfterTools) put("messages", buildMessages(chatMessages))

            if (isModelAllowTemperature(params.model)) {
                if (params.temperature != null) put("temperature", params.temperature)
                if (params.topP != null) put("top_p", params.topP)
            }
            if (params.maxTokens != null) put("max_tokens", params.maxTokens)

            put("stream", stream)
            if (stream) {
                if (host != "api.mistral.ai") { // mistral 不支持 stream_options
                    put("stream_options", buildJsonObject {
                        put("include_usage", true)
                    })
                }
            }

            // open router适配
            if(host == "openrouter.ai") {
                if(params.model.outputModalities.contains(Modality.IMAGE)) {
                    put("modalities", buildJsonArray {
                        add("image")
                        add("text")
                    })
                }
            }

            if (params.model.supportsReasoning()) {
                val level = params.reasoningLevel
                when (host) {
                    "openrouter.ai" -> {
                        // https://openrouter.ai/docs/use-cases/reasoning-tokens
                        put("reasoning", buildJsonObject {
                            when (level) {
                                ReasoningLevel.OFF -> put("effort", "none")
                                ReasoningLevel.AUTO -> put("enabled", true)
                                else -> put("effort", level.effort)
                            }
                        })
                    }

                    "dashscope.aliyuncs.com" -> {
                        // 阿里云百炼
                        // https://bailian.console.aliyun.com/console?tab=doc#/doc/?type=model&url=https%3A%2F%2Fhelp.aliyun.com%2Fdocument_detail%2F2870973.html&renderType=iframe
                        put("enable_thinking", level.isEnabled)
                        if (level != ReasoningLevel.AUTO) put("thinking_budget", level.budgetTokens)
                    }

                    "ark.cn-beijing.volces.com" -> {
                        // 豆包 (火山)
                        put("thinking", buildJsonObject {
                            put("type", if (!level.isEnabled) "disabled" else "enabled")
                        })
                    }

                    "api.mistral.ai" -> {
                        // Mistral 不支持
                    }

                    "chat.intern-ai.org.cn" -> {
                        // 书生
                        // https://internlm.intern-ai.org.cn/api/document?lang=zh
                        put("thinking_mode", level.isEnabled)
                    }

                    "api.siliconflow.cn" -> {
                        // https://docs.siliconflow.cn/cn/userguide/capabilities/reasoning#3-1-api-%E5%8F%82%E6%95%B0
                        val modelId = params.model.modelId
                        val siliconflowThinkingModels = setOf(
                            "Pro/moonshotai/Kimi-K2.5",
                            "Pro/zai-org/GLM-5",
                            "Pro/zai-org/GLM-5.1",
                            "Pro/zai-org/GLM-4.7",
                            "deepseek-ai/DeepSeek-V3.2",
                            "Pro/deepseek-ai/DeepSeek-V3.2",
                            "Qwen/Qwen3.5-397B-A17B",
                            "Qwen/Qwen3.5-122B-A10B",
                            "Qwen/Qwen3.5-35B-A3B",
                            "Qwen/Qwen3.5-27B",
                            "Qwen/Qwen3.5-9B",
                            "Qwen/Qwen3.5-4B",
                            "zai-org/GLM-4.6",
                            "Qwen/Qwen3-8B",
                            "Qwen/Qwen3-14B",
                            "Qwen/Qwen3-32B",
                            "Qwen/Qwen3-30B-A3B",
                            "tencent/Hunyuan-A13B-Instruct",
                            "zai-org/GLM-4.5V",
                            "deepseek-ai/DeepSeek-V3.1-Terminus",
                            "Pro/deepseek-ai/DeepSeek-V3.1-Terminus",
                            "deepseek-ai/DeepSeek-V4-Flash",
                            "Pro/deepseek-ai/DeepSeek-V4-Flash",
                            "deepseek-ai/DeepSeek-V4-Pro",
                            "Pro/deepseek-ai/DeepSeek-V4-Pro",
                        )
                        if (modelId in siliconflowThinkingModels) {
                            put("enable_thinking", level.isEnabled)
                        }
                    }

                    "open.bigmodel.cn" -> {
                        put("thinking", buildJsonObject {
                            put("type", if (!level.isEnabled) "disabled" else "enabled")
                        })
                    }

                    "api.moonshot.cn" -> {
                        put("thinking", buildJsonObject {
                            put("type", if (!level.isEnabled) "disabled" else "enabled")
                        })
                    }

                    "api.deepseek.com" -> {
                        put("thinking", buildJsonObject {
                            put("type", if (!level.isEnabled) "disabled" else "enabled")
                        })
                        if (level.isEnabled && level != ReasoningLevel.AUTO) {
                            put("reasoning_effort", level.toDeepSeekReasoningEffort())
                        }
                    }

                    "integrate.api.nvidia.com" -> {
                        if ("deepseek-v4" in params.model.modelId.lowercase()) {
                            if (level != ReasoningLevel.AUTO) {
                                val effort = when (level) {
                                    ReasoningLevel.XHIGH -> "max"
                                    ReasoningLevel.OFF -> "none"
                                    else -> "high"
                                }
                                put("reasoning_effort", effort)
                            }
                        } else {
                            if (level != ReasoningLevel.AUTO) {
                                put("reasoning_effort", if (level.effort == "none") "low" else level.effort)
                            }
                        }
                    }

                    else -> {
                        // OpenAI 官方
                        // 文档中，completions API 只支持 "low", "medium", "high"
                        if (level != ReasoningLevel.AUTO) {
                            put("reasoning_effort", if (level.effort == "none") "low" else level.effort)
                        }
                    }
                }
            }

            if (params.tools.isNotEmpty()) {
                putJsonArray("tools") {
                    params.tools.forEach { tool ->
                        add(buildJsonObject {
                            put("type", "function")
                            put("function", buildJsonObject {
                                put("name", tool.name)
                                put("description", tool.description)
                                put(
                                    "parameters",
                                    json.encodeToJsonElement(tool.parameters()).let { schema ->
                                        if (isGeminiEndpoint) schema.toGeminiToolSchema() else schema
                                    }
                                )
                            })
                        })
                    }
                }
            }
            if (params.moveMessagesAfterTools) put("messages", buildMessages(chatMessages))
        }.mergeCustomBody(params.customBody).let(AssistantTurnProtocol.CHAT_COMPLETIONS::separate).also { body ->
            runCatching { params.onRequestPrepared?.invoke(body) }
        }
    }

    private fun isModelAllowTemperature(model: Model): Boolean {
        return !ModelRegistry.OPENAI_O_MODELS.match(model.modelId) && !ModelRegistry.GPT_5.match(model.modelId)
    }

    private fun buildMessages(messages: List<UIMessage>) = buildJsonArray {
        val filteredMessages = messages.filter { it.isValidToUpload() }

        filteredMessages.forEach { message ->
            if (message.role == MessageRole.ASSISTANT) {
                addAssistantMessages(
                    message,
                    includeReasoning = message.parts.any { it is UIMessagePart.Tool },
                )
            } else {
                addNonAssistantMessage(message)
            }
        }
    }

    private fun JsonArrayBuilder.addAssistantMessages(message: UIMessage, includeReasoning: Boolean) {
        val groups = groupPartsByToolBoundary(message.parts)
        val contentBuffer = mutableListOf<UIMessagePart>()
        var reasoningPart: UIMessagePart.Reasoning? = null

        for (group in groups) {
            when (group) {
                is PartGroup.Content -> {
                    // 从当前 group 中提取 reasoning（保持顺序）
                    if (includeReasoning) {
                        group.parts.filterIsInstance<UIMessagePart.Reasoning>().firstOrNull()?.let {
                            reasoningPart = it
                        }
                    }
                    group.parts
                        .filter { it is UIMessagePart.Text || it is UIMessagePart.Image || it is UIMessagePart.Audio }
                        .forEach { contentBuffer.add(it) }
                }

                is PartGroup.Tools -> {
                    // 输出 assistant 消息（包含累积的内容 + tool_calls）
                    buildAssistantMessageJson(
                        contentParts = contentBuffer,
                        tools = group.tools,
                        reasoningPart = reasoningPart
                    )?.let { assistantMessage ->
                        add(assistantMessage)
                    }
                    contentBuffer.clear()
                    reasoningPart = null // 清空，下一个 group 可能有新的 reasoning

                    // 紧跟 tool 结果消息
                    group.tools.forEach { tool ->
                        add(buildJsonObject {
                            put("role", "tool")
                            put("name", tool.toolName)
                            put("tool_call_id", tool.toolCallId)
                            put(
                                "content",
                                tool.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text })
                        })
                    }
                    // Preserve the adjacency of all parallel tool responses before attaching their images.
                    val images = group.tools.flatMap { tool ->
                        tool.output.filterIsInstance<UIMessagePart.Image>().mapNotNull { image ->
                            image.encodeBase64().getOrNull()?.let { encoded ->
                                buildJsonObject {
                                    put("type", "image_url")
                                    put("image_url", buildJsonObject { put("url", encoded.base64) })
                                }
                            }
                        }
                    }
                    if (images.isNotEmpty()) {
                        add(buildJsonObject {
                            put("role", "user")
                            put("content", JsonArray(images))
                        })
                        recordToolImages("openai_chat", images.size)
                    }
                }
            }
        }

        // 输出剩余内容
        if (contentBuffer.isNotEmpty() || reasoningPart != null) {
            buildAssistantMessageJson(
                contentParts = contentBuffer,
                tools = emptyList(),
                reasoningPart = reasoningPart
            )?.let { assistantMessage ->
                add(assistantMessage)
            }
        }
    }

    private fun buildAssistantMessageJson(
        contentParts: List<UIMessagePart>,
        tools: List<UIMessagePart.Tool>,
        reasoningPart: UIMessagePart.Reasoning?
    ): JsonObject? {
        val hasUsableContent = contentParts.any { part ->
            when (part) {
                is UIMessagePart.Text -> part.text.isNotBlank()
                is UIMessagePart.Image -> part.url.isNotBlank()
                is UIMessagePart.Audio -> part.url.isNotBlank()
                else -> false
            }
        }
        val hasReasoning = !reasoningPart?.reasoning.isNullOrBlank()
        if (!hasUsableContent && !hasReasoning && tools.isEmpty()) {
            return null
        }

        return buildJsonObject {
            put("role", "assistant")

            // reasoning_content
            if (hasReasoning) {
                put("reasoning_content", reasoningPart.reasoning)
            }

            // content
            if (contentParts.isEmpty()) {
                put("content", "")
            } else if (contentParts.size == 1 && contentParts[0] is UIMessagePart.Text) {
                put("content", (contentParts[0] as UIMessagePart.Text).text)
            } else {
                putJsonArray("content") {
                    contentParts.forEach { part ->
                        when (part) {
                            is UIMessagePart.Text -> {
                                add(buildJsonObject {
                                    put("type", "text")
                                    put("text", part.text)
                                })
                            }

                            is UIMessagePart.Image -> {
                                add(buildJsonObject {
                                    part.encodeBase64().onSuccess { encodedImage ->
                                        put("type", "image_url")
                                        put("image_url", buildJsonObject {
                                            put("url", encodedImage.base64)
                                        })
                                    }.onFailure {
                                        Log.w(TAG, "Chat Completions image encoding failed: ${it.safeFailureDiagnostic()}")
                                        it.recordProviderFailure("openai_chat_completions")
                                        put("type", "text")
                                        put("text", "")
                                    }
                                })
                            }

                            is UIMessagePart.Audio -> {
                                add(part.toOpenAiInputAudioJson())
                            }

                            is UIMessagePart.Video -> {
                                val encodedVideo = part.encodeMedia(withPrefix = true).getOrElse {
                                    throw IllegalStateException("Failed to encode video: ${it.message}", it)
                                }
                                add(buildJsonObject {
                                    put("type", "video_url")
                                    put("video_url", buildJsonObject {
                                        put("url", encodedVideo.base64)
                                    })
                                })
                            }

                            else -> {}
                        }
                    }
                }
            }

            // tool_calls
            if (tools.isNotEmpty()) {
                put("tool_calls", buildJsonArray {
                    tools.forEach { tool ->
                        add(tool.toChatToolCall())
                    }
                })
            }
        }
    }

    private fun JsonArrayBuilder.addNonAssistantMessage(message: UIMessage) {
        add(buildJsonObject {
            put("role", JsonPrimitive(message.role.name.lowercase()))

            if (message.parts.isOnlyTextPart()) {
                put("content", message.parts.filterIsInstance<UIMessagePart.Text>().first().text)
            } else {
                putJsonArray("content") {
                    message.parts.forEach { part ->
                        when (part) {
                            is UIMessagePart.Text -> {
                                add(buildJsonObject {
                                    put("type", "text")
                                    put("text", part.text)
                                })
                            }

                            is UIMessagePart.Image -> {
                                add(buildJsonObject {
                                    part.encodeBase64().onSuccess { encodedImage ->
                                        put("type", "image_url")
                                        put("image_url", buildJsonObject {
                                            put("url", encodedImage.base64)
                                        })
                                    }.onFailure {
                                        Log.w(TAG, "Chat Completions image encoding failed: ${it.safeFailureDiagnostic()}")
                                        it.recordProviderFailure("openai_chat_completions")
                                        put("type", "text")
                                        put("text", "")
                                    }
                                })
                            }

                            is UIMessagePart.Audio -> {
                                add(part.toOpenAiInputAudioJson())
                            }

                            is UIMessagePart.Video -> {
                                val encodedVideo = part.encodeMedia(withPrefix = true).getOrElse {
                                    throw IllegalStateException("Failed to encode video: ${it.message}", it)
                                }
                                add(buildJsonObject {
                                    put("type", "video_url")
                                    put("video_url", buildJsonObject {
                                        put("url", encodedVideo.base64)
                                    })
                                })
                            }

                            else -> {}
                        }
                    }
                }
            }
        })
    }

    private fun parseMessage(jsonObject: JsonObject): UIMessage {
        val role = MessageRole.valueOf(
            jsonObject["role"]?.jsonPrimitive?.contentOrNull?.uppercase() ?: "ASSISTANT"
        )

        // 也许支持其他模态的输出content?
        val content = jsonObject["content"]?.jsonPrimitiveOrNull?.contentOrNull ?: ""
        val reasoning = jsonObject["reasoning_content"]?.jsonPrimitiveOrNull?.contentOrNull
            ?: jsonObject["reasoning"]?.jsonPrimitiveOrNull?.contentOrNull
            ?: jsonObject["content"]?.takeIf { it is JsonArray }?.let { arr ->
                // Mistral接口
                // {"id":"","object":"chat.completion.chunk","created":1772351733,"model":"magistral-medium-2509","choices":[{"index":0,"delta":{"content":[{"type":"thinking","thinking":[{"type":"text","text":"好的"}]}]},"finish_reason":null}]}
                arr.jsonArrayOrNull?.getOrNull(0)?.jsonObject?.get("thinking")?.jsonArrayOrNull?.getOrNull(0)?.jsonObjectOrNull?.get(
                    "text"
                )?.jsonPrimitiveOrNull?.contentOrNull
            }
        val toolCalls = jsonObject["tool_calls"] as? JsonArray ?: JsonArray(emptyList())
        val images = jsonObject["images"] as? JsonArray ?: JsonArray(emptyList())

        return UIMessage(
            role = role,
            parts = buildList {
                if (!reasoning.isNullOrEmpty()) {
                    add(
                        UIMessagePart.Reasoning(
                            reasoning = reasoning,
                            createdAt = Clock.System.now(),
                            finishedAt = null
                        )
                    )
                }
                toolCalls.forEach { toolCalls ->
                    val type = toolCalls.jsonObject["type"]?.jsonPrimitive?.contentOrNull
                    if (!type.isNullOrEmpty() && type != "function") error("tool call type not supported: $type")
                    val toolCallId = toolCalls.jsonObject["id"]?.jsonPrimitive?.contentOrNull
                    val toolName =
                        toolCalls.jsonObject["function"]?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull
                    val arguments =
                        toolCalls.jsonObject["function"]?.jsonObject?.get("arguments")?.jsonPrimitive?.contentOrNull
                    add(
                        UIMessagePart.Tool(
                            toolCallId = toolCallId ?: "",
                            toolName = toolName ?: "",
                            input = arguments ?: "",
                            output = emptyList(),
                            metadata = toolCalls.jsonObject.chatToolMetadata(),
                        )
                    )
                }
                if (content.isNotEmpty()) add(UIMessagePart.Text(content))
                images.forEach { image ->
                    val imageObject = image.jsonObjectOrNull ?: return@forEach
                    val type = imageObject["type"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                    if (type != "image_url") return@forEach
                    val url = imageObject["image_url"]?.jsonObjectOrNull?.get("url")?.jsonPrimitive?.contentOrNull ?: return@forEach
                    require(url.startsWith("data:image")) { "Only data uri is supported" }
                    add(UIMessagePart.Image(url.substringAfter("data:image/png;base64,")))
                }
            },
            annotations = parseAnnotations(
                jsonArray = jsonObject["annotations"]?.jsonArrayOrNull ?: JsonArray(
                    emptyList()
                )
            ),
        )
    }

    private fun parseAnnotations(jsonArray: JsonArray): List<UIMessageAnnotation> {
        return jsonArray.map { element ->
            val type =
                element.jsonObject["type"]?.jsonPrimitive?.contentOrNull ?: error("type is null")
            when (type) {
                "url_citation" -> {
                    UIMessageAnnotation.UrlCitation(
                        title = element.jsonObject["url_citation"]?.jsonObject?.get("title")?.jsonPrimitive?.contentOrNull
                            ?: "",
                        url = element.jsonObject["url_citation"]?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
                            ?: "",
                    )
                }

                else -> error("unknown annotation type: $type")
            }
        }
    }

    private fun parseTokenUsage(jsonObject: JsonObject?, params: TextGenerationParams): TokenUsage? {
        if (jsonObject == null) return null
        runCatching { params.onTokenUsage?.invoke(jsonObject) }
        val cached = jsonObject["prompt_tokens_details"]?.jsonObjectOrNull?.get("cached_tokens")?.jsonPrimitive?.intOrNull
        Log.i("PromptCacheUsage", "promptTokens=${jsonObject["prompt_tokens"]?.jsonPrimitive?.intOrNull ?: 0} " +
            "cachedTokens=${cached ?: "missing"} cacheFieldPresent=${cached != null}")
        return TokenUsage(
            promptTokens = jsonObject["prompt_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
            promptTokensReported = jsonObject["prompt_tokens"]?.jsonPrimitive?.intOrNull != null,
            completionTokens = jsonObject["completion_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
            totalTokens = jsonObject["total_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
            cachedTokens = cached ?: 0,
            cachedTokensReported = cached != null,
        )
    }

    private fun UIMessagePart.Audio.toOpenAiInputAudioJson(): JsonObject = buildJsonObject {
        val encodedResult = encodeAudioBase64(withPrefix = false)
        encodedResult.onSuccess { encoded ->
            val (data, format) = if (encoded.format != "wav" && encoded.format != "mp3" && url.startsWith("file://")) {
                val file = url.toUri().path?.let(::File)
                val wavBytes = file?.let(::decodeAudioFileToWavBytes)
                if (wavBytes != null) {
                    Base64.encodeToString(wavBytes, Base64.NO_WRAP) to "wav"
                } else {
                    encoded.base64 to encoded.format
                }
            } else {
                encoded.base64 to encoded.format
            }
            put("type", "input_audio")
            put("input_audio", buildJsonObject {
                put("data", data)
                put("format", format)
            })
        }.onFailure {
            Log.w(TAG, "Chat Completions audio encoding failed: ${it.safeFailureDiagnostic()}")
            it.recordProviderFailure("openai_chat_completions")
            put("type", "text")
            put("text", "")
        }
    }

    private fun List<UIMessagePart>.isOnlyTextPart(): Boolean {
        val gonnaSend = filter {
            it is UIMessagePart.Text || it is UIMessagePart.Image || it is UIMessagePart.Audio || it is UIMessagePart.Video
        }.size
        val texts = filter { it is UIMessagePart.Text }.size
        return gonnaSend == texts && texts == 1
    }

    private fun ReasoningLevel.toDeepSeekReasoningEffort(): String {
        return when (this) {
            ReasoningLevel.LOW -> "low"
            ReasoningLevel.XHIGH -> "max"
            else -> "high"
        }
    }
}
