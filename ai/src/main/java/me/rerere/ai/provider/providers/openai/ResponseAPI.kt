package me.rerere.ai.provider.providers.openai

import android.util.Log
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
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
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.supportsReasoning
import me.rerere.ai.provider.OpenAIAuthType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.AssistantTurnProtocol
import me.rerere.ai.provider.providers.PartGroup
import me.rerere.ai.provider.providers.SendProvider
import me.rerere.ai.provider.providers.prepareGenerationRequest
import me.rerere.ai.provider.providers.withRequestSendTiming
import me.rerere.ai.provider.providers.groupPartsByToolBoundary
import me.rerere.ai.provider.providers.isGeminiOpenAiEndpoint
import me.rerere.ai.provider.providers.toGeminiToolSchema
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.ui.MessageChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageChoice
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.handleMessageChunk
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.ProviderResponseParseException
import me.rerere.ai.util.toHttpException
import me.rerere.ai.util.safeFailureDiagnostic
import me.rerere.ai.util.recordProviderFailure
import me.rerere.ai.util.SSEEventSource
import me.rerere.ai.util.configureReferHeaders
import me.rerere.ai.util.encodeBase64
import me.rerere.ai.util.encodeResponsesAudioUrl
import me.rerere.common.android.recordToolImages
import me.rerere.ai.util.encodeMedia
import me.rerere.ai.util.json
import me.rerere.ai.util.mergeCustomBody
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import me.rerere.ai.util.reportedProviderError
import me.rerere.ai.util.streamProviderError
import me.rerere.ai.util.parseErrorDetail
import me.rerere.ai.util.toHeaders
import me.rerere.common.http.await
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.jsonPrimitiveOrNull
import okhttp3.ConnectionPool
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import me.rerere.common.http.suppressContentLogs
import me.rerere.common.http.privateRequestFailure
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import java.util.concurrent.TimeUnit
import kotlin.time.Clock

private const val TAG = "ResponseAPI"
private const val EVENT_STREAM_MEDIA_TYPE = "text/event-stream"

private fun ProviderSetting.OpenAI.responsesBaseUrl(): String {
    val baseUrl = baseUrl.trimEnd('/')
    return if (baseUrl.toHttpUrl().host == "api.deepseek.com") {
        baseUrl.removeSuffix("/v1")
    } else {
        baseUrl
    }
}

internal fun okhttp3.Request.Builder.acceptEventStream(): okhttp3.Request.Builder =
    header("Accept", EVENT_STREAM_MEDIA_TYPE)

class ResponseAPI(
    client: OkHttpClient,
    keyRoulette: KeyRoulette = KeyRoulette.default(),
    codexTokenProvider: OpenAICodexTokenProvider? = null,
) : OpenAIImpl {
    private val client = client.withRequestSendTiming()
    // The shared pool evicts idle connections after 60 s. Keep Codex warm between
    // turns without changing the injected pool policy for API-key endpoints.
    private val codexClient = this.client.newBuilder()
        .connectionPool(ConnectionPool(5, 30, TimeUnit.MINUTES))
        .build()
    private val authenticator = OpenAIRequestAuthenticator(keyRoulette, codexTokenProvider)

    private suspend fun prepareRequest(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
        stream: Boolean,
    ) = prepareGenerationRequest(SendProvider.OPENAI_RESPONSES, params, payload = {
        buildRequestBody(providerSetting, messages, params, stream)
    }) { body ->
        val baseUrl = providerSetting.responsesBaseUrl()
        val builder = Request.Builder()
            .url("$baseUrl${providerSetting.responsesPath}")
            .headers(params.customHeaders.toHeaders())
            .suppressContentLogs(params.suppressContentLogs)
            .post(body)
            .apply {
                if (stream) acceptEventStream() else addHeader("Content-Type", "application/json")
            }
            .configureReferHeaders(baseUrl)
        authenticate { authenticator.authenticate(builder, providerSetting).build() }
    }

    override suspend fun generateText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams
    ): MessageChunk {
        if (providerSetting.authType == OpenAIAuthType.CHATGPT_SUBSCRIPTION) {
            return collectStreamingTextGeneration(
                model = params.model,
                stream = streamText(providerSetting, messages, params),
            )
        }

        val request = prepareRequest(providerSetting, messages, params, stream = false)

        return client.newCall(request).await { response ->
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
            (bodyJson["usage"] as? JsonObject)?.let { usage ->
                runCatching { params.onTokenUsage?.invoke(usage) }
            }
            val output = parseResponseOutput(bodyJson)

            output
        }
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams
    ): Flow<MessageChunk> = callbackFlow {
        val request = prepareRequest(providerSetting, messages, params, stream = true)

        val completedNormally = AtomicBoolean(false)
        val toolCalls = ResponseToolCallEvents()
        val listener = object : EventSourceListener() {
            override fun onEvent(
                eventSource: EventSource,
                id: String?,
                type: String?,
                data: String
            ) {
                if (completedNormally.get()) return
                if (data == "[DONE]") {
                    val finalTools = try {
                        toolCalls.finish()
                    } catch (error: Exception) {
                        completedNormally.set(true)
                        close(ProviderResponseParseException("Responses API tool calls could not be parsed", error))
                        return
                    }
                    finalTools?.let { trySendBlocking(it).getOrThrow() }
                    completedNormally.set(true)
                    close()
                    return
                }
                if (!params.suppressContentLogs) Log.d(TAG, "Responses API event received (${data.length} chars)")
                val parsedEvent = try {
                    val json = json.parseToJsonElement(data).jsonObject
                    val response = json["response"] as? JsonObject
                    val eventType = json["type"]?.jsonPrimitive?.contentOrNull
                    val failure = response?.reportedProviderError() ?: json.reportedProviderError()
                        ?: if (eventType == "response.failed") json.parseErrorDetail() else null
                    if (failure != null) {
                        completedNormally.set(true)
                        close(failure)
                        return
                    }
                    response?.get("usage")?.let { it as? JsonObject }?.let { usage ->
                        runCatching { params.onTokenUsage?.invoke(usage) }
                    }
                    toolCalls.accept(json)
                    json to parseResponseDelta(json)
                } catch (error: Exception) {
                    Log.w(TAG, "Responses stream response parse failed type=${error::class.simpleName}")
                    close(ProviderResponseParseException("Responses API event could not be parsed", error))
                    return
                }
                val (json, chunk) = parsedEvent
                if (chunk != null) {
                    trySendBlocking(chunk).getOrThrow()
                }
                if (json["type"]?.jsonPrimitive?.contentOrNull == "response.incomplete") {
                    completedNormally.set(true)
                    close()
                } else if (json["type"]?.jsonPrimitive?.contentOrNull == "response.completed") {
                    val finalTools = try {
                        toolCalls.finish()
                    } catch (error: Exception) {
                        close(ProviderResponseParseException("Responses API tool calls could not be parsed", error))
                        return
                    }
                    finalTools?.let { trySendBlocking(it).getOrThrow() }
                    completedNormally.set(true)
                    close()
                }
            }

            override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                if (completedNormally.get()) {
                    close()
                    return
                }
                if (params.suppressContentLogs) {
                    val failure = privateRequestFailure(t, response?.code, response)
                    failure.recordProviderFailure("openai_responses", params)
                    response?.close()
                    close(failure)
                    return
                }
                val failure = response?.streamProviderError(t)
                    ?: t
                    ?: IllegalStateException("Responses API stream failed without an explicit cause")
                response?.close()
                Log.w(TAG, "Responses API stream request failed: ${failure.safeFailureDiagnostic()}")
                failure.recordProviderFailure("openai_responses", params)
                close(failure)
            }

            override fun onClosed(eventSource: EventSource) {
                if (completedNormally.get()) {
                    close()
                } else {
                    close(IOException("SSE stream closed before response.completed"))
                }
            }
        }

        val isSubscription = providerSetting.authType == OpenAIAuthType.CHATGPT_SUBSCRIPTION
        val eventSource = SSEEventSource.factory(
            callFactory = if (isSubscription) codexClient else client,
            allowMissingContentType = isSubscription,
        )
            .newEventSource(request, listener)

        awaitClose {
            eventSource.cancel()
        }
    }

    internal fun buildRequestBody(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
        stream: Boolean
    ): JsonObject {
        val host = providerSetting.baseUrl.toHttpUrl().host
        val isGeminiEndpoint = isGeminiOpenAiEndpoint(providerSetting.baseUrl)
        val isDeepSeek = host == "api.deepseek.com"
        val isCodexSubscription = providerSetting.authType == OpenAIAuthType.CHATGPT_SUBSCRIPTION &&
            host == "chatgpt.com"
        val capabilities = resolveResponseProviderCapabilities(host)
        val defaults = buildJsonObject {
            put("model", params.model.modelId)
            put("stream", stream)
            if (!params.model.tools.contains(BuiltInTools.ImageGeneration)) {
                put("store", false)
            }

            if (isModelAllowTemperature(params.model)) {
                if (params.temperature != null) put("temperature", params.temperature)
                if (params.topP != null) put("top_p", params.topP)
            }
            if (params.maxTokens != null) put("max_output_tokens", params.maxTokens)

            val gptPrompt = if (params.useGptChatPrefix) messages.splitGptChatPrompt() else null
            val items = buildMessages(
                gptPrompt?.history ?: messages,
                includeReasoning = isDeepSeek || providerSetting.authType == OpenAIAuthType.CHATGPT_SUBSCRIPTION,
                useReasoningText = isDeepSeek,
                keepSystemPositions = gptPrompt != null,
            )
            val prompt = if (gptPrompt != null) {
                ResponsePromptPayload(gptPrompt.instructions, items)
            } else {
                val systemParts = messages.filter { it.role == MessageRole.SYSTEM }
                    .flatMap { it.parts.filterIsInstance<UIMessagePart.Text>() }
                buildResponsePrompt(systemParts, items)
            }
            prompt.instructions?.let { put("instructions", it) }
            put("input", prompt.input)
            if (isCodexSubscription) {
                val sessionId = params.customHeaders
                    .firstOrNull { it.name.equals("session-id", ignoreCase = true) }
                    ?.value
                    ?.takeIf { it.isNotBlank() }
                put(
                    "prompt_cache_key",
                    (sessionId ?: "codex-${providerSetting.id}-${params.model.modelId}").take(64),
                )
                logInfo(
                    TAG,
                    "cache request: mode=implicit-default, key=stable, inputItems=${prompt.input.size}"
                )
            }

            // reasoning
            if (params.model.supportsReasoning()) {
                val level = params.reasoningLevel
                put("reasoning", buildJsonObject {
                    if (capabilities.supportsReasoningSummary) {
                        put("summary", "auto")
                    }
                    if (level != ReasoningLevel.AUTO) {
                        put("effort", level.effort)
                    }
                })
                if (capabilities.supportEncryptedContent) {
                    put("include", buildJsonArray {
                        add("reasoning.encrypted_content")
                    })
                }
            }

            // tools
            if (params.tools.isNotEmpty() || params.model.tools.isNotEmpty()) {
                putJsonArray("tools") {
                    params.tools.forEach { tool ->
                        add(buildJsonObject {
                            put("type", "function")
                            put("name", tool.name)
                            put("description", tool.description)
                            put(
                                "parameters",
                                json.encodeToJsonElement(tool.parameters()).let { schema ->
                                    if (isGeminiEndpoint) schema.toGeminiToolSchema() else schema
                                }
                            )
                        })
                    }
                    // built-in tools
                    params.model.tools.forEach { builtInTool ->
                        when (builtInTool) {
                            BuiltInTools.Search -> {
                                add(buildJsonObject {
                                    put("type", "web_search")
                                })
                            }

                            BuiltInTools.UrlContext -> {} // not supported

                            BuiltInTools.ImageGeneration -> {
                                add(buildJsonObject {
                                    put("type", "image_generation")
                                    put("model", GPT_IMAGE_2_MODEL_ID)
                                })
                            }
                        }
                    }
                }
            }
            if (BuiltInTools.ImageGeneration in params.model.tools) {
                put("tool_choice", buildJsonObject {
                    put("type", "image_generation")
                })
            }
        }
        val body = defaults.mergeCustomBody(params.customBody).let(AssistantTurnProtocol.RESPONSES::separate)

        return (if (providerSetting.authType == OpenAIAuthType.CHATGPT_SUBSCRIPTION) {
            JsonObject(body.toMutableMap().apply {
                put("stream", JsonPrimitive(true))
                if (isCodexSubscription) {
                    put("store", JsonPrimitive(false))
                    val instructions = (get("instructions") as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                    if (instructions.isNullOrBlank()) {
                        put("instructions", defaults["instructions"] ?: JsonPrimitive("You are a helpful assistant."))
                    }
                }
            })
        } else {
            body
        }).also { request -> runCatching { params.onRequestPrepared?.invoke(request) } }
    }

    internal fun buildMessages(
        messages: List<UIMessage>,
        includeReasoning: Boolean = false,
        useReasoningText: Boolean = false,
        keepSystemPositions: Boolean = false,
    ) = buildJsonArray {
        messages.filter { it.isValidToUpload() }.forEach { message ->
            when (message.role) {
                MessageRole.SYSTEM -> if (keepSystemPositions) {
                    val text = message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
                    if (text.isNotBlank()) addDeveloperInstruction(text)
                }
                MessageRole.ASSISTANT -> addAssistantItems(message, includeReasoning, useReasoningText)
                else -> addUserItems(message)
            }
        }
    }

    private fun JsonArrayBuilder.addAssistantItems(
        message: UIMessage,
        includeReasoning: Boolean,
        useReasoningText: Boolean,
    ) {
        var lastReasoning: UIMessagePart.Reasoning? = null
        var toolEmittedSinceReasoning = false
        val groups = groupPartsByToolBoundary(
            if (includeReasoning) message.parts else message.parts.filterNot { it is UIMessagePart.Reasoning }
        )
        val contentBuffer = mutableListOf<UIMessagePart>()

        for (group in groups) {
            when (group) {
                is PartGroup.Content -> {
                    group.parts.forEach { part ->
                        when (part) {
                            is UIMessagePart.Reasoning -> {
                                // 先输出累积的文本/图片内容
                                if (contentBuffer.isNotEmpty()) {
                                    addContentItem(MessageRole.ASSISTANT, contentBuffer)
                                    contentBuffer.clear()
                                }
                                // 输出 reasoning item
                                addReasoningItem(part, useReasoningText)
                                lastReasoning = part
                                toolEmittedSinceReasoning = false
                            }

                            is UIMessagePart.Image -> {
                                val callId = part.openAIImageCallId
                                if (callId != null) {
                                    if (contentBuffer.isNotEmpty()) {
                                        addContentItem(MessageRole.ASSISTANT, contentBuffer)
                                        contentBuffer.clear()
                                    }
                                    add(buildJsonObject {
                                        put("type", "image_generation_call")
                                        put("id", callId)
                                    })
                                } else {
                                    contentBuffer.add(part)
                                }
                            }

                            is UIMessagePart.Text -> {
                                contentBuffer.add(part)
                            }

                            else -> {}
                        }
                    }
                }

                is PartGroup.Tools -> {
                    // 先输出累积的内容
                    if (contentBuffer.isNotEmpty()) {
                        addContentItem(MessageRole.ASSISTANT, contentBuffer)
                        contentBuffer.clear()
                    }

                    // 输出 function_call + function_call_output
                    group.tools.forEach { tool ->
                        if (useReasoningText && toolEmittedSinceReasoning) {
                            lastReasoning?.let { addReasoningItem(it, useReasoningText = true) }
                            toolEmittedSinceReasoning = false
                        }
                        add(tool.toResponseFunctionCall())
                        add(buildJsonObject {
                            put("type", "function_call_output")
                            put("call_id", tool.toolCallId)
                            put("output", tool.responseOutput())
                        })
                        toolEmittedSinceReasoning = true
                    }
                }
            }
        }

        // 输出剩余内容
        if (contentBuffer.isNotEmpty()) {
            addContentItem(MessageRole.ASSISTANT, contentBuffer)
        }
    }

    private fun JsonArrayBuilder.addReasoningItem(
        part: UIMessagePart.Reasoning,
        useReasoningText: Boolean,
    ) {
        val encrypted = part.metadata?.get("encrypted_content")?.jsonPrimitiveOrNull?.contentOrNull
        if (!useReasoningText && (encrypted.isNullOrBlank() || encrypted == "null")) return
        add(buildJsonObject {
            put("type", "reasoning")
            part.metadata?.get("reasoning_id")?.jsonPrimitiveOrNull?.contentOrNull?.let {
                put("id", it)
            }
            if (useReasoningText) {
                putJsonArray("content") {
                    add(buildJsonObject {
                        put("type", "reasoning_text")
                        put("text", part.reasoning)
                    })
                }
            } else {
                put("summary", buildJsonArray {
                    add(buildJsonObject {
                        put("type", "summary_text")
                        put("text", part.reasoning)
                    })
                })
                put("encrypted_content", encrypted)
            }
        })
    }

    private fun UIMessagePart.Tool.responseOutput(): JsonElement {
        fun textOnly() = JsonPrimitive(output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text })
        if (output.none { it is UIMessagePart.Image }) return textOnly()

        val blocks = output.mapNotNull { part ->
            when (part) {
                is UIMessagePart.Text -> buildJsonObject {
                    put("type", "input_text")
                    put("text", part.text)
                }
                is UIMessagePart.Image -> part.encodeBase64().getOrNull()?.let { image ->
                    buildJsonObject {
                        put("type", "input_image")
                        put("image_url", image.base64)
                    }
                }
                else -> null
            }
        }
        val imageCount = blocks.count { it["type"] == JsonPrimitive("input_image") }
        if (imageCount == 0) return textOnly()
        recordToolImages("openai_responses", imageCount)
        return JsonArray(blocks)
    }

    private fun JsonArrayBuilder.addUserItems(message: UIMessage) {
        val contentParts = message.parts.filter {
            it is UIMessagePart.Text || it is UIMessagePart.Image || it is UIMessagePart.Video ||
                (message.role == MessageRole.USER && it is UIMessagePart.Audio)
        }
        if (contentParts.isNotEmpty()) {
            addContentItem(message.role, contentParts)
        }
    }

    private fun JsonArrayBuilder.addContentItem(role: MessageRole, parts: List<UIMessagePart>) {
        if (parts.isEmpty()) return

        val item = buildJsonObject {
            put("role", JsonPrimitive(role.name.lowercase()))

            val singleText = parts.singleOrNull() as? UIMessagePart.Text
            if (singleText != null) {
                put("content", singleText.text)
            } else {
                putJsonArray("content") {
                    parts.forEach { part ->
                        when (part) {
                            is UIMessagePart.Text -> {
                                add(buildJsonObject {
                                    put("type", if (role == MessageRole.USER) "input_text" else "output_text")
                                    put("text", part.text)
                                })
                            }

                            is UIMessagePart.Image -> {
                                val encoded = part.encodeBase64().onFailure {
                                    it.recordProviderFailure("openai_responses")
                                }.getOrNull()
                                if (encoded != null) {
                                    add(buildJsonObject {
                                        put("type", if (role == MessageRole.USER) "input_image" else "output_image")
                                        put("image_url", encoded.base64)
                                    })
                                } else if (role == MessageRole.USER) {
                                    add(buildJsonObject {
                                        put("type", "input_text")
                                        put("text", "Error: Failed to encode image to base64")
                                    })
                                }
                            }

                            is UIMessagePart.Audio -> {
                                add(buildJsonObject {
                                    put("type", "input_audio")
                                    put("audio_url", part.encodeResponsesAudioUrl())
                                })
                            }

                            is UIMessagePart.Video -> {
                                val encodedVideo = part.encodeMedia(withPrefix = true).getOrElse {
                                    throw IllegalStateException("Failed to encode video: ${it.message}", it)
                                }
                                add(buildJsonObject {
                                    put("type", "input_video")
                                    put("video_url", encodedVideo.base64)
                                })
                            }

                            else -> {}
                        }
                    }
                }
            }
        }
        if ((item["content"] as? JsonArray)?.isEmpty() != true) add(item)
    }

    private fun parseResponseDelta(jsonObject: JsonObject): MessageChunk? {
        val chunkType = jsonObject["type"]?.jsonPrimitive?.content ?: error("chunk type not found")
        parseResponseReasoningEvent(jsonObject)?.let { return it }

        when (chunkType) {
            "response.output_text.delta" -> {
                return MessageChunk(
                    id = jsonObject["item_id"]?.jsonPrimitive?.contentOrNull ?: "",
                    model = "",
                    choices = listOf(
                        UIMessageChoice(
                            index = 0,
                            delta = UIMessage.assistant(
                                jsonObject["delta"]?.jsonPrimitive?.contentOrNull ?: ""
                            ),
                            message = null,
                            finishReason = null
                        )
                    )
                )
            }

            "response.output_item.added" -> {
                val item = jsonObject["item"]?.jsonObject ?: error("chunk item not found")
                val type = item["type"]?.jsonPrimitive?.content ?: error("chunk type not found")
                val id = item["id"]?.jsonPrimitive?.content ?: error("chunk id not found")
                if (type == "reasoning") {
                    val encryptedContent = item["encrypted_content"]?.jsonPrimitiveOrNull?.contentOrNull
                    return MessageChunk(
                        id = id,
                        model = "",
                        choices = listOf(
                            UIMessageChoice(
                                index = 0,
                                message = null,
                                delta = UIMessage(
                                    role = MessageRole.ASSISTANT,
                                    parts = listOf(
                                        UIMessagePart.Reasoning(
                                            reasoning = "",
                                            createdAt = Clock.System.now(),
                                            finishedAt = null,
                                            metadata = buildJsonObject {
                                                encryptedContent?.let { put("encrypted_content", it) }
                                                put("reasoning_id", id)
                                            }
                                        )
                                    )
                                ),
                                finishReason = null,
                            )
                        )
                    )
                } else if (type == "image_generation_call") {
                    val callId = item["id"]?.jsonPrimitive?.content ?: error("call_id not found")
                    return MessageChunk(
                        id = callId,
                        model = "",
                        choices = listOf(
                            UIMessageChoice(
                                index = 0,
                                delta = UIMessage(
                                    role = MessageRole.ASSISTANT,
                                    parts = listOf(
                                        UIMessagePart.Image(
                                            url = "",
                                            metadata = buildJsonObject {
                                                put("openai_image_call_id", callId)
                                            }
                                        )
                                    )
                                ),
                                message = null,
                                finishReason = null
                            )
                        )
                    )
                }
            }

            "response.output_item.done" -> {
                val item = jsonObject["item"]?.jsonObject ?: error("chunk item not found")
                val type = item["type"]?.jsonPrimitive?.content ?: error("chunk type not found")
                val id = item["id"]?.jsonPrimitive?.content ?: error("chunk id not found")
                if (type == "reasoning") {
                    val encryptedContent = item["encrypted_content"]?.jsonPrimitiveOrNull?.contentOrNull
                    return MessageChunk(
                        id = id,
                        model = "",
                        choices = listOf(
                            UIMessageChoice(
                                index = 0,
                                message = null,
                                delta = UIMessage(
                                    role = MessageRole.ASSISTANT,
                                    parts = listOf(
                                        UIMessagePart.Reasoning(
                                            reasoning = "",
                                            createdAt = Clock.System.now(),
                                            finishedAt = null,
                                            metadata = buildJsonObject {
                                                encryptedContent?.let { put("encrypted_content", it) }
                                                put("reasoning_id", id)
                                            }
                                        )
                                    )
                                ),
                                finishReason = null,
                            )
                        )
                    )
                } else if (type == "image_generation_call") {
                    val result = item["result"]?.jsonPrimitive?.content ?: error("result not found")
                    return MessageChunk(
                        id = item["id"]?.jsonPrimitive?.content ?: error("item_id not found"),
                        model = "",
                        choices = listOf(
                            UIMessageChoice(
                                index = 0,
                                delta = UIMessage(
                                    role = MessageRole.ASSISTANT,
                                    parts = listOf(
                                        UIMessagePart.Image(
                                            url = result,
                                            metadata = buildJsonObject {
                                                put("openai_image_call_id", item["id"]?.jsonPrimitive?.content ?: "")
                                            }
                                        )
                                    )
                                ),
                                message = null,
                                finishReason = null
                            )
                        )
                    )
                }
            }

            "response.incomplete" -> {
                val response = jsonObject["response"] as? JsonObject
                return MessageChunk(
                    id = response?.get("id")?.jsonPrimitive?.contentOrNull.orEmpty(),
                    model = "",
                    choices = listOf(UIMessageChoice(0, null, null, incompleteReason(response))),
                    usage = parseTokenUsage(response?.get("usage") as? JsonObject),
                )
            }
            "response.completed" -> {
                val response = jsonObject["response"]?.jsonObject
                response?.get("prompt_cache_diagnostics")?.let {
                    logInfo(TAG, "cache diagnostics: $it")
                }
                return MessageChunk(
                    id = jsonObject["item_id"]?.jsonPrimitive?.contentOrNull ?: "",
                    model = "",
                    choices = emptyList(),
                    usage = parseTokenUsage(response?.get("usage")?.jsonObject)
                )
            }
        }

        return null
    }

    private fun incompleteReason(response: JsonObject?): String =
        (response?.get("incomplete_details") as? JsonObject)?.get("reason")?.jsonPrimitive?.contentOrNull ?: "OTHER"

    private fun parseResponseOutput(jsonObject: JsonObject): MessageChunk {
        val outputs = jsonObject["output"]?.jsonArray ?: error("output not found")
        val parts = arrayListOf<UIMessagePart>()

        outputs.forEach { outputItem ->
            val output = outputItem.jsonObject
            val type = output["type"]?.jsonPrimitive?.content ?: error("output type not found")
            when (type) {
                "reasoning" -> {
                    val content = output["content"]?.jsonArray
                    if (content != null) {
                        content.map { it.jsonObject }.forEach { part ->
                            if (part["type"]?.jsonPrimitive?.content == "reasoning_text") {
                                val text = part["text"]?.jsonPrimitive?.content ?: error("text not found")
                                parts.add(
                                    UIMessagePart.Reasoning(
                                        reasoning = text,
                                        createdAt = Clock.System.now(),
                                        finishedAt = Clock.System.now()
                                    )
                                )
                            }
                        }
                    } else {
                        output["summary"]?.jsonArray?.map { it.jsonObject }?.forEach { part ->
                            if (part["type"]?.jsonPrimitive?.content == "summary_text") {
                                val text = part["text"]?.jsonPrimitive?.content ?: error("text not found")
                                parts.add(
                                    UIMessagePart.Reasoning(
                                        reasoning = text,
                                        createdAt = Clock.System.now(),
                                        finishedAt = Clock.System.now()
                                    )
                                )
                            }
                        }
                    }
                }

                "function_call" -> {
                    val callId = output["call_id"]?.jsonPrimitive?.content ?: error("call_id not found")
                    val name = output["name"]?.jsonPrimitive?.content ?: error("name not found")
                    val arguments =
                        output["arguments"]?.jsonPrimitive?.content ?: error("arguments not found")
                    parts.add(
                        UIMessagePart.Tool(
                            toolCallId = callId,
                            toolName = name,
                            input = arguments,
                            output = emptyList(),
                            metadata = output.responseToolCallMetadata(),
                        )
                    )
                }

                "message" -> {
                    val content = output["content"]?.jsonArray ?: error("content not found")
                    content.map { it.jsonObject }.forEach { part ->
                        val partType = part["type"]?.jsonPrimitive?.content ?: error("part type not found")
                        when (partType) {
                            "output_text" -> {
                                val text = part["text"]?.jsonPrimitive?.content ?: error("text not found")
                                parts.add(
                                    UIMessagePart.Text(
                                        text = text
                                    )
                                )
                            }

                            else -> error("unknown part type $partType")
                        }
                    }
                }
            }
        }

        return MessageChunk(
            id = jsonObject["id"]?.jsonPrimitive?.contentOrNull ?: "",
            model = jsonObject["model"]?.jsonPrimitive?.contentOrNull ?: "",
            choices = listOf(
                UIMessageChoice(
                    index = 0,
                    message = UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = parts,
                    ),
                    finishReason = if (jsonObject["status"]?.jsonPrimitive?.contentOrNull == "incomplete")
                        incompleteReason(jsonObject) else null,
                    delta = null
                )
            ),
            usage = parseTokenUsage(jsonObject["usage"]?.jsonObject)
        )
    }

    private fun parseTokenUsage(jsonObject: JsonObject?): TokenUsage? {
        if (jsonObject == null) return null
        val details = jsonObject["input_tokens_details"]?.jsonObjectOrNull
        val cachedTokens = details?.get("cached_tokens")?.jsonPrimitive?.intOrNull
        val cacheWriteTokens = details?.get("cache_write_tokens")?.jsonPrimitive?.intOrNull
        val usage = TokenUsage(
            promptTokens = jsonObject["input_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
            promptTokensReported = jsonObject["input_tokens"]?.jsonPrimitive?.intOrNull != null,
            completionTokens = jsonObject["output_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
            totalTokens = jsonObject["total_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
            cachedTokens = cachedTokens ?: 0,
            cachedTokensReported = cachedTokens != null,
        )
        logInfo(
            TAG,
            "usage: input=${usage.promptTokens}, cached=${usage.cachedTokens}, " +
                "cacheWrite=${cacheWriteTokens ?: "missing"}, " +
                "cacheFields=${if (details == null) "missing" else "present"}, " +
                "output=${usage.completionTokens}, total=${usage.totalTokens}"
        )
        return usage
    }
}

private fun logInfo(tag: String, message: String) {
    runCatching { Log.i(tag, message) }
}

internal suspend fun collectStreamingTextGeneration(
    model: Model,
    stream: Flow<MessageChunk>,
): MessageChunk {
    var messages = listOf(UIMessage(role = MessageRole.USER, parts = emptyList()))
    var responseId = ""
    var responseModel = model.modelId
    var finishReason: String? = null
    var usage: TokenUsage? = null

    stream.collect { chunk ->
        messages = messages.handleMessageChunk(chunk, model)
        if (chunk.id.isNotBlank()) responseId = chunk.id
        if (chunk.model.isNotBlank()) responseModel = chunk.model
        chunk.choices.firstOrNull()?.finishReason?.let { finishReason = it }
        chunk.usage?.let { usage = it }
    }

    val assistant = messages.lastOrNull { it.role == MessageRole.ASSISTANT }
        ?: error("Streaming response completed without an assistant message")
    return MessageChunk(
        id = responseId,
        model = responseModel,
        choices = listOf(
            UIMessageChoice(
                index = 0,
                delta = null,
                message = assistant,
                finishReason = finishReason,
            )
        ),
        usage = usage,
    )
}

private fun isModelAllowTemperature(model: Model): Boolean {
    return !ModelRegistry.OPENAI_O_MODELS.match(model.modelId) && !ModelRegistry.GPT_5.match(model.modelId)
}

internal data class ResponseProviderCapabilities(
    val supportsReasoningSummary: Boolean = true,
    val supportEncryptedContent: Boolean = true,
)

internal fun resolveResponseProviderCapabilities(host: String): ResponseProviderCapabilities {
    return when (host) {
        "ark.cn-beijing.volces.com" -> ResponseProviderCapabilities(
            supportsReasoningSummary = false,
            supportEncryptedContent = false,
        )

        else -> ResponseProviderCapabilities()
    }
}

