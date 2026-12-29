package me.rerere.ai.provider.providers

import android.content.Context
import android.util.Log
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
import me.rerere.ai.provider.ClaudePromptCacheTtl
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.ImageGenerationResult
import me.rerere.ai.ui.MessageChunk
import me.rerere.ai.ui.SYSTEM_PROMPT_SECTION_METADATA_KEY
import me.rerere.ai.ui.SYSTEM_PROMPT_STABLE_SECTION
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageChoice
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.ProviderResponseParseException
import me.rerere.ai.util.toHttpException
import me.rerere.ai.util.safeFailureDiagnostic
import me.rerere.ai.util.recordProviderFailure
import me.rerere.ai.util.configureReferHeaders
import me.rerere.ai.util.encodeBase64
import me.rerere.common.android.recordToolImages
import me.rerere.ai.util.json
import me.rerere.ai.util.mergeCustomBody
import me.rerere.ai.util.reportedProviderError
import me.rerere.ai.util.streamProviderError
import me.rerere.ai.util.parseErrorDetail
import me.rerere.ai.util.toHeaders
import me.rerere.common.http.await
import me.rerere.common.http.withoutAutomaticReplay
import me.rerere.common.http.jsonPrimitiveOrNull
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

private const val TAG = "ClaudeProvider"
private const val ANTHROPIC_VERSION = "2023-06-01"

class ClaudeProvider(private val client: OkHttpClient, context: Context? = null) : Provider<ProviderSetting.Claude> {
    private val keyRoulette = if (context != null) KeyRoulette.lru(context) else KeyRoulette.default()

    override suspend fun listModels(providerSetting: ProviderSetting.Claude): List<Model> =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url("${providerSetting.baseUrl}/models")
                .addHeader("x-api-key", keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString()))
                .addHeader("anthropic-version", ANTHROPIC_VERSION)
                .get()
                .build()

            val response = client.newCall(request).execute()
            if (!response.isSuccessful) {
                throw response.toHttpException()
            }

            val bodyStr = response.body?.string() ?: ""
            val bodyJson = json.parseToJsonElement(bodyStr).jsonObject
            val data = bodyJson["data"]?.jsonArray ?: return@withContext emptyList()

            data.mapNotNull { modelJson ->
                val modelObj = modelJson.jsonObject
                val id = modelObj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val displayName = modelObj["display_name"]?.jsonPrimitive?.contentOrNull ?: id

                val limit = modelObj.positiveTokenLimit(
                    "context_length", "max_context_length", "context_window", "max_input_tokens", "input_token_limit"
                )
                Model(
                    modelId = id,
                    contextLength = limit,
                    contextLengthFromApi = limit != null,
                    displayName = displayName,
                )
            }
        }

    override suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams
    ): ImageGenerationResult {
        error("Claude provider does not support image generation")
    }

    override suspend fun generateText(
        providerSetting: ProviderSetting.Claude,
        messages: List<UIMessage>,
        params: TextGenerationParams
    ): MessageChunk = withContext(Dispatchers.IO) {
        val requestBody = buildMessageRequest(providerSetting, messages, params)
        runCatching { params.onRequestPrepared?.invoke(requestBody) }
        val request = Request.Builder()
            .url("${providerSetting.baseUrl}/messages")
            .headers(params.customHeaders.toHeaders())
            .suppressContentLogs(params.suppressContentLogs)
            .post(json.encodeToString(requestBody).toRequestBody("application/json".toMediaType()).withoutAutomaticReplay())
            .addHeader("x-api-key", keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString()))
            .addHeader("anthropic-version", ANTHROPIC_VERSION)
            .configureReferHeaders(providerSetting.baseUrl)
            .build()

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
            val content = bodyJson["content"]?.jsonArray ?: JsonArray(emptyList())
            val stopReason = bodyJson["stop_reason"]?.jsonPrimitive?.contentOrNull ?: "unknown"
            val usage = parseTokenUsage(bodyJson)

            MessageChunk(
                id = id,
                model = model,
                choices = listOf(
                    UIMessageChoice(
                        index = 0,
                        delta = null,
                        message = parseMessage(content, params.suppressContentLogs),
                        finishReason = stopReason
                    )
                ),
                usage = usage
            )
        }
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.Claude,
        messages: List<UIMessage>,
        params: TextGenerationParams
    ): Flow<MessageChunk> = callbackFlow {
        val requestBody = buildMessageRequest(providerSetting, messages, params, stream = true)
        runCatching { params.onRequestPrepared?.invoke(requestBody) }
        val request = Request.Builder()
            .url("${providerSetting.baseUrl}/messages")
            .headers(params.customHeaders.toHeaders())
            .suppressContentLogs(params.suppressContentLogs)
            .post(json.encodeToString(requestBody).toRequestBody("application/json".toMediaType()).withoutAutomaticReplay())
            .addHeader("x-api-key", keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString()))
            .addHeader("anthropic-version", ANTHROPIC_VERSION)
            .addHeader("Content-Type", "application/json")
            .configureReferHeaders(providerSetting.baseUrl)
            .build()

        val streamBlocks = ClaudeStreamBlocks()
        val listener = object : EventSourceListener() {
            override fun onEvent(
                eventSource: EventSource,
                id: String?,
                type: String?,
                data: String
            ) {
                if (!params.suppressContentLogs) Log.d(TAG, "Claude stream event received (${data.length} chars)")
                if (data == "[DONE]") {
                    return
                }
                if (type == "error") {
                    val failure = try {
                        json.parseToJsonElement(data).parseErrorDetail()
                    } catch (error: Exception) {
                        ProviderResponseParseException("Claude error event could not be parsed", error)
                    }
                    close(failure)
                    return
                }

                val dataJson: JsonObject
                val messageChunk: MessageChunk
                try {
                    dataJson = json.parseToJsonElement(data).jsonObject
                    dataJson.reportedProviderError()?.let { failure ->
                        close(failure)
                        return
                    }
                    val deltaMessage = parseMessage(streamBlocks.accept(dataJson), params.suppressContentLogs)
                    val tokenUsage = parseTokenUsage(dataJson)
                    messageChunk = MessageChunk(
                        id = id ?: "",
                        model = "",
                        choices = listOf(
                            UIMessageChoice(
                                index = 0,
                                delta = deltaMessage,
                                message = null,
                                finishReason = (dataJson["delta"] as? JsonObject)?.get("stop_reason")?.jsonPrimitive?.contentOrNull
                            )
                        ),
                        usage = tokenUsage
                    )
                } catch (error: Exception) {
                    Log.w(TAG, "Claude stream response parse failed type=${error::class.simpleName}")
                    close(ProviderResponseParseException("Claude response event could not be parsed", error))
                    return
                }

                trySendBlocking(messageChunk).getOrThrow()
                when (type) {
                    "message_stop" -> {
                        if (!params.suppressContentLogs) Log.d(TAG, "Stream ended")
                        close()
                    }
                }

            }

            override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                if (params.suppressContentLogs) {
                    val failure = privateRequestFailure(t, response?.code, response)
                    failure.recordProviderFailure("claude", params)
                    response?.close()
                    close(failure)
                    return
                }
                val failure = response?.streamProviderError(t)
                    ?: t
                    ?: IllegalStateException("Claude SSE request failed without an explicit cause")
                response?.close()
                Log.w(TAG, "Claude stream request failed: ${failure.safeFailureDiagnostic()}")
                failure.recordProviderFailure("claude", params)
                close(failure)
            }

            override fun onClosed(eventSource: EventSource) {
                close()
            }
        }

        val eventSource = EventSources.createFactory(client)
            .newEventSource(request, listener)

        awaitClose {
            if (!params.suppressContentLogs) Log.d(TAG, "Closing eventSource")
            eventSource.cancel()
        }
    }

    internal fun buildMessageRequest(
        providerSetting: ProviderSetting.Claude,
        messages: List<UIMessage>,
        params: TextGenerationParams,
        stream: Boolean = false
    ): JsonObject {
        return buildJsonObject {
            put("model", params.model.modelId)
            put("messages", buildMessages(messages))
            put("max_tokens", params.maxTokens ?: 64_000)

            if (params.temperature != null && !params.reasoningLevel.isEnabled) put(
                "temperature",
                params.temperature
            )
            if (params.topP != null) put("top_p", params.topP)

            put("stream", stream)

            // system prompt
            val systemTextParts = messages
                .asSequence()
                .filter { it.role == MessageRole.SYSTEM }
                .flatMap { it.parts.asSequence() }
                .filterIsInstance<UIMessagePart.Text>()
                .filter { it.text.isNotBlank() }
                .toList()
            if (systemTextParts.isNotEmpty()) {
                val lastStableIndex = systemTextParts.indexOfLast {
                    it.metadata
                        ?.get(SYSTEM_PROMPT_SECTION_METADATA_KEY)
                        ?.jsonPrimitiveOrNull
                        ?.contentOrNull == SYSTEM_PROMPT_STABLE_SECTION
                }
                val cacheControlIndex = if (lastStableIndex >= 0) {
                    lastStableIndex
                } else {
                    systemTextParts.lastIndex
                }
                put("system", buildJsonArray {
                    systemTextParts.forEachIndexed { index, part ->
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", part.text)
                            if (providerSetting.promptCaching && index == cacheControlIndex) {
                                put("cache_control", cacheControlEphemeral(providerSetting.promptCacheTtl))
                            }
                        })
                    }
                })
            }

            // 处理 thinking
            // Anthropic 新 API: adaptive 模式 + output_config.effort 控制强度
            // 旧的 type=enabled + budget_tokens 在 Opus 4.7+ 上已不支持
            if (params.model.abilities.contains(ModelAbility.REASONING)) {
                when (params.reasoningLevel) {
                    ReasoningLevel.OFF -> {
                        put("thinking", buildJsonObject { put("type", "disabled") })
                    }

                    ReasoningLevel.AUTO -> {
                        put("thinking", buildJsonObject {
                            put("type", "adaptive")
                            put("display", "summarized")
                        })
                    }

                    else -> {
                        put("thinking", buildJsonObject {
                            put("type", "adaptive")
                            put("display", "summarized")
                        })
                        put("output_config", buildJsonObject {
                            put("effort", params.reasoningLevel.effort)
                        })
                    }
                }
            }

            // 处理工具
            if (params.tools.isNotEmpty()) {
                putJsonArray("tools") {
                    params.tools.forEachIndexed { index, tool ->
                        add(buildJsonObject {
                            put("name", tool.name)
                            put("description", tool.description)
                            put("input_schema", json.encodeToJsonElement(tool.parameters()))
                            if (providerSetting.promptCaching && index == params.tools.lastIndex) {
                                put("cache_control", cacheControlEphemeral(providerSetting.promptCacheTtl))
                            }
                        })
                    }
                }
            }
        }.mergeCustomBody(params.customBody).let(AssistantTurnProtocol.CLAUDE::separate).let { request ->
            if (!providerSetting.promptCaching || params.customBody.any { it.key == "messages" }) return@let request
            val history = request.getValue("messages").jsonArray
            val cached = insertMessagesCacheControl(history, providerSetting.promptCacheTtl)
            if (cached === history) request else JsonObject(request + ("messages" to cached))
        }
    }

    private fun cacheControlEphemeral(promptCacheTtl: ClaudePromptCacheTtl) = buildJsonObject {
        put("type", "ephemeral")
        promptCacheTtl.apiValue?.let { put("ttl", it) }
    }

    private fun buildMessages(messages: List<UIMessage>) = buildJsonArray {
        messages
            .filter { it.isValidToUpload() && it.role != MessageRole.SYSTEM }
            .forEach { message ->
                if (message.role == MessageRole.ASSISTANT) {
                    addAssistantMessage(message)
                } else {
                    addUserMessage(message)
                }
            }
    }.let { mergeAdjacentUserEntries(it, "content") }

    /**
     * 在倒数第二条非纯 tool_result 的 user message 的最后一个 content block 上插入 cache_control
     */
    private fun insertMessagesCacheControl(
        messages: JsonArray,
        promptCacheTtl: ClaudePromptCacheTtl
    ): JsonArray {
        // 找出所有非纯 tool_result 的 user message 的索引
        val realUserIndices = messages.mapIndexedNotNull { index, msg ->
            if (AssistantTurnProtocol.CLAUDE.isBoundary(msg)) return@mapIndexedNotNull null
            val obj = msg.jsonObject
            if (obj["role"]?.jsonPrimitive?.contentOrNull == "user") {
                val content = obj["content"]?.jsonArray
                val isToolResultOnly = content?.all {
                    it.jsonObject["type"]?.jsonPrimitive?.contentOrNull == "tool_result"
                } == true
                if (!isToolResultOnly) index else null
            } else null
        }

        // 取倒数第二条
        val targetIndex = if (realUserIndices.size >= 2) {
            realUserIndices[realUserIndices.size - 2]
        } else return messages

        // 在目标 message 的最后一个 content block 上添加 cache_control
        return JsonArray(messages.mapIndexed { index, msg ->
            if (index == targetIndex) {
                val obj = msg.jsonObject
                val content = obj["content"]?.jsonArray ?: return@mapIndexed msg
                val newContent = JsonArray(content.mapIndexed { contentIndex, block ->
                    if (contentIndex == content.lastIndex) {
                        JsonObject(
                            block.jsonObject + mapOf("cache_control" to cacheControlEphemeral(promptCacheTtl))
                        )
                    } else block
                })
                JsonObject(obj + mapOf("content" to newContent))
            } else msg
        })
    }

    private fun JsonArrayBuilder.addAssistantMessage(message: UIMessage) {
        val groups = groupPartsByToolBoundary(message.parts)
        val contentBuffer = mutableListOf<JsonObject>()

        for (group in groups) {
            when (group) {
                is PartGroup.Content -> {
                    group.parts.mapNotNull { it.toContentBlock() }.forEach { contentBuffer.add(it) }
                }

                is PartGroup.Tools -> {
                    // 添加 tool_use 到内容缓冲
                    group.tools.forEach { contentBuffer.add(it.toToolUseBlock()) }

                    // 输出 assistant 消息
                    add(buildJsonObject {
                        put("role", "assistant")
                        putJsonArray("content") { contentBuffer.forEach { add(it) } }
                    })
                    contentBuffer.clear()

                    // 紧跟 tool_result
                    add(buildJsonObject {
                        put("role", "user")
                        putJsonArray("content") {
                            group.tools.forEach { add(it.toToolResultBlock()) }
                        }
                    })
                }
            }
        }

        // 输出剩余内容
        if (contentBuffer.isNotEmpty()) {
            add(buildJsonObject {
                put("role", "assistant")
                putJsonArray("content") { contentBuffer.forEach { add(it) } }
            })
        }
    }

    private fun JsonArrayBuilder.addUserMessage(message: UIMessage) {
        add(buildJsonObject {
            put("role", message.role.name.lowercase())
            putJsonArray("content") {
                message.parts.mapNotNull { it.toContentBlock() }.forEach { add(it) }
            }
        })
    }

    private fun UIMessagePart.toContentBlock(): JsonObject? = when (this) {
        is UIMessagePart.Text -> buildJsonObject {
            put("type", "text")
            put("text", text)
        }

        is UIMessagePart.Image -> buildJsonObject {
            encodeBase64(withPrefix = false).onSuccess { encoded ->
                put("type", "image")
                put("source", buildJsonObject {
                    put("type", "base64")
                    put("media_type", encoded.mimeType)
                    put("data", encoded.base64)
                })
            }.onFailure {
                Log.w(TAG, "Claude image encoding failed: ${it.safeFailureDiagnostic()}")
                it.recordProviderFailure("claude")
                put("type", "text")
                put("text", "")
            }
        }

        is UIMessagePart.Reasoning -> buildJsonObject {
            val redacted = metadata?.get("claude_redacted_thinking")
            if (redacted != null) {
                put("type", "redacted_thinking")
                put("data", redacted)
            } else {
                put("type", "thinking")
                put("thinking", reasoning)
                metadata?.get("signature")?.let { put("signature", it) }
            }
        }

        is UIMessagePart.Video -> throw IllegalStateException("当前模型接口（Claude）不支持视频输入，请切换支持视频的全模态模型")

        else -> null
    }

    private fun UIMessagePart.Tool.toToolUseBlock() = buildJsonObject {
        put("type", "tool_use")
        put("id", toolCallId)
        put("name", toolName)
        put("input", inputAsJson())
    }

    private fun UIMessagePart.Tool.toToolResultBlock() = buildJsonObject {
        put("type", "tool_result")
        put("tool_use_id", toolCallId)
        putJsonArray("content") {
            val blocks = output.mapNotNull { it.toContentBlock() }
            blocks.forEach { add(it) }
            val imageCount = blocks.count { it["type"] == JsonPrimitive("image") }
            if (imageCount > 0) recordToolImages("claude", imageCount)
        }
    }

    private fun parseMessage(content: JsonArray, suppressContentLogs: Boolean = false): UIMessage {
        val parts = mutableListOf<UIMessagePart>()

        content.forEach { contentBlock ->
            val block = contentBlock.jsonObject
            val type = block["type"]?.jsonPrimitive?.contentOrNull

            when (type) {
                "text", "text_delta" -> {
                    val text = block["text"]?.jsonPrimitive?.contentOrNull ?: ""
                    if (text.isNotEmpty()) {
                        parts.add(UIMessagePart.Text(text))
                    }
                }

                "thinking", "thinking_delta", "signature_delta" -> {
                    val thinking = block["thinking"]?.jsonPrimitive?.contentOrNull ?: ""
                    val signature = block["signature"]?.jsonPrimitive?.contentOrNull
                    if (thinking.isNotEmpty() || signature != null) {
                        val reasoning = UIMessagePart.Reasoning(
                            reasoning = thinking,
                            createdAt = Clock.System.now(),
                            finishedAt = null
                        )
                        if (signature != null || block["reasoning_id"] != null) {
                            reasoning.metadata = buildJsonObject {
                                if (signature != null) put("signature", signature)
                                block["reasoning_id"]?.let { put("reasoning_id", it) }
                            }
                        }
                        parts.add(reasoning)
                    }
                }

                "redacted_thinking" -> {
                    val data = block["data"]?.jsonPrimitiveOrNull?.contentOrNull
                    if (data != null) parts.add(UIMessagePart.Reasoning(
                        reasoning = "",
                        createdAt = Clock.System.now(),
                        finishedAt = null,
                        metadata = buildJsonObject {
                            put("claude_redacted_thinking", data)
                            block["reasoning_id"]?.let { put("reasoning_id", it) }
                        },
                    ))
                }

                "tool_use" -> {
                    val id = block["id"]?.jsonPrimitive?.contentOrNull ?: ""
                    val name = block["name"]?.jsonPrimitive?.contentOrNull ?: ""
                    val input = block["input"]?.jsonObject ?: JsonObject(emptyMap())
                    parts.add(
                        UIMessagePart.Tool(
                            toolCallId = id,
                            toolName = name,
                            input = if (input.isEmpty()) "" else json.encodeToString(input),
                            output = emptyList()
                        )
                    )
                }

                "input_json_delta" -> {
                    val input = block["partial_json"]?.jsonPrimitive?.contentOrNull
                    parts.add(
                        UIMessagePart.Tool(
                            toolCallId = block["id"]?.jsonPrimitiveOrNull?.contentOrNull.orEmpty(),
                            toolName = "",
                            input = input ?: "",
                            output = emptyList()
                        )
                    )
                }
            }
        }

        return UIMessage(
            role = MessageRole.ASSISTANT,
            parts = parts
        )
    }

    private fun parseTokenUsage(bodyJson: JsonObject?): TokenUsage? {
        if (bodyJson == null) return null

        // 回退到标准 usage 字段
        val usageJson = bodyJson["usage"]?.jsonObject
            ?: bodyJson["message"]?.jsonObject?.get("usage")?.jsonObject
            ?: return null
        val inputTokens = usageJson["input_tokens"]?.jsonPrimitiveOrNull?.intOrNull
        val cachedInputTokens = usageJson["cache_read_input_tokens"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        val cachedCreationTokens = usageJson["cache_creation_input_tokens"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        val completionTokens = usageJson["output_tokens"]?.jsonPrimitive?.intOrNull ?: 0
        val promptTokens = (inputTokens ?: 0) + cachedInputTokens + cachedCreationTokens
        return TokenUsage(
            promptTokens = promptTokens,
            promptTokensReported = inputTokens != null,
            completionTokens = completionTokens,
            totalTokens = promptTokens + completionTokens,
            cachedTokens = cachedInputTokens,
            cachedTokensReported = usageJson["cache_read_input_tokens"]?.jsonPrimitiveOrNull?.intOrNull != null,
        )
    }
}
