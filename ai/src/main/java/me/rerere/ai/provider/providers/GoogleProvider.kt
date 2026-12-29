package me.rerere.ai.provider.providers

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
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
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.GoogleAuthType
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.ImageReferenceUnsupportedException
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.supportsReasoning
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.vertex.ServiceAccountTokenProvider
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.ImageGenerationResult
import me.rerere.ai.ui.MessageChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessageChoice
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.ProviderResponseParseException
import me.rerere.ai.util.toHttpException
import me.rerere.ai.util.safeProviderIdentifier
import me.rerere.ai.util.safeFailureDiagnostic
import me.rerere.ai.util.recordProviderFailure
import me.rerere.ai.util.configureReferHeaders
import me.rerere.ai.util.EncodedImage
import me.rerere.ai.util.encodeAudioBase64
import me.rerere.ai.util.encodeBase64
import me.rerere.common.android.recordToolImages
import me.rerere.ai.util.encodeMedia
import me.rerere.ai.util.json
import me.rerere.ai.util.mergeCustomBody
import me.rerere.ai.util.reportedProviderError
import me.rerere.ai.util.streamProviderError
import me.rerere.ai.util.stringSafe
import me.rerere.ai.util.toHeaders
import me.rerere.common.http.await
import me.rerere.common.http.privateRequestFailure
import me.rerere.common.http.withoutAutomaticReplay
import me.rerere.common.http.jsonPrimitiveOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import me.rerere.common.http.suppressContentLogs
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import org.apache.commons.text.StringEscapeUtils
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlin.uuid.Uuid

private const val TAG = "GoogleProvider"
private val GOOGLE_SAFETY_CATEGORIES = listOf(
    "HARM_CATEGORY_HARASSMENT",
    "HARM_CATEGORY_HATE_SPEECH",
    "HARM_CATEGORY_SEXUALLY_EXPLICIT",
    "HARM_CATEGORY_DANGEROUS_CONTENT",
    "HARM_CATEGORY_CIVIC_INTEGRITY",
)
internal val CODE_ASSIST_SAFETY_CATEGORIES =
    GOOGLE_SAFETY_CATEGORIES - "HARM_CATEGORY_CIVIC_INTEGRITY"

internal fun buildGoogleSystemInstructionText(messages: List<UIMessage>): String? =
    messages.asSequence()
        .filter { it.role == MessageRole.SYSTEM }
        .map { message ->
            message.parts.filterIsInstance<UIMessagePart.Text>()
                .joinToString { it.text }
        }
        .filter(String::isNotBlank)
        .joinToString("\n\n")
        .takeIf(String::isNotBlank)

internal fun parseGoogleModelList(body: JsonObject): List<Model> {
    val models = body["models"] as? JsonArray ?: return emptyList()
    return models.mapNotNull { element ->
        val modelObject = element as? JsonObject ?: return@mapNotNull null
        val modelId = modelObject["name"]?.jsonPrimitiveOrNull?.contentOrNull
            ?.substringAfter('/') ?: return@mapNotNull null
        val methods = (modelObject["supportedGenerationMethods"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        val type = when {
            ModelRegistry.isGoogleImageGenerationModel(modelId) -> ModelType.IMAGE
            "generateContent" in methods.orEmpty() -> ModelType.CHAT
            "embedContent" in methods.orEmpty() -> ModelType.EMBEDDING
            methods != null -> return@mapNotNull null
            // ponytail: relay omits capabilities; use Gemini IDs as fallback, switch to documented metadata if available.
            modelId.contains("gemini", ignoreCase = true) && !modelId.contains("embedding", ignoreCase = true) -> ModelType.CHAT
            else -> return@mapNotNull null
        }
        val contextLength = modelObject.positiveTokenLimit(
            "inputTokenLimit", "context_length", "context_window", "max_context_length"
        )
        Model(
            modelId = modelId,
            displayName = modelObject["displayName"]?.jsonPrimitiveOrNull?.contentOrNull ?: modelId,
            contextLength = contextLength,
            contextLengthFromApi = contextLength != null,
            type = type,
            outputModalities = if (type == ModelType.IMAGE) listOf(Modality.IMAGE) else listOf(Modality.TEXT),
        )
    }
}

class GoogleProvider(
    private val client: OkHttpClient,
    context: Context? = null,
    geminiOAuthTokenProvider: GeminiOAuthTokenProvider? = null,
) : Provider<ProviderSetting.Google> {
    private val keyRoulette = if (context != null) KeyRoulette.lru(context) else KeyRoulette.default()
    private val geminiOAuthProvider = geminiOAuthTokenProvider?.let {
        GeminiOAuthProvider(client, it, this)
    }
    private val serviceAccountTokenProvider by lazy {
        ServiceAccountTokenProvider(client)
    }

    private fun buildUrl(providerSetting: ProviderSetting.Google, path: String): HttpUrl {
        return if (!providerSetting.vertexAI) {
            "${providerSetting.baseUrl}/$path".toHttpUrl()
        } else if (providerSetting.useServiceAccount) {
            "https://aiplatform.googleapis.com/v1/projects/${providerSetting.projectId}/locations/${providerSetting.location}/$path".toHttpUrl()
        } else {
            "https://aiplatform.googleapis.com/v1/$path".toHttpUrl()
        }
    }

    private suspend fun transformRequest(
        providerSetting: ProviderSetting.Google,
        request: Request
    ): Request {
        return if (providerSetting.vertexAI && providerSetting.useServiceAccount) {
            val accessToken = serviceAccountTokenProvider.fetchAccessToken(
                serviceAccountEmail = providerSetting.serviceAccountEmail.trim(),
                privateKeyPem = StringEscapeUtils.unescapeJson(providerSetting.privateKey.trim()),
            )
            request.newBuilder()
                .addHeader("Authorization", "Bearer $accessToken")
                .build()
        } else {
            val key = keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString())
            if (providerSetting.vertexAI) {
                request.newBuilder()
                    .url(request.url.newBuilder().addQueryParameter("key", key).build())
                    .build()
            } else {
                request.newBuilder()
                    .addHeader("x-goog-api-key", key)
                    .build()
            }
        }
    }

    override suspend fun listModels(providerSetting: ProviderSetting.Google): List<Model> {
        if (providerSetting.authType == GoogleAuthType.GEMINI_SUBSCRIPTION) {
            return subscriptionProvider().listModels()
        }
        return withContext(Dispatchers.IO) {
            val url = buildUrl(providerSetting = providerSetting, path = "models?pageSize=100")
            val request = transformRequest(
                providerSetting = providerSetting,
                request = Request.Builder()
                    .url(url)
                    .get()
                    .build()
            )
            val response = client.newCall(request).await()
            if (response.isSuccessful) {
                val body = response.body?.string() ?: error("empty body")
                val bodyObject = json.parseToJsonElement(body).jsonObject
                parseGoogleModelList(bodyObject)
            } else {
                throw response.toHttpException()
            }
        }
    }

    override suspend fun generateText(
        providerSetting: ProviderSetting.Google,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): MessageChunk {
        if (providerSetting.authType == GoogleAuthType.GEMINI_SUBSCRIPTION) {
            return subscriptionProvider().generateText(messages, params)
        }
        return withContext(Dispatchers.IO) {
            val requestBody = buildCompletionRequestBody(
                messages,
                params,
                officialGoogleEndpoint = providerSetting.isOfficialGoogleEndpoint(),
            )
            runCatching { params.onRequestPrepared?.invoke(requestBody) }

            val url = buildUrl(
                providerSetting = providerSetting,
                path = if (providerSetting.vertexAI) {
                    "publishers/google/models/${params.model.modelId}:generateContent"
                } else {
                    "models/${params.model.modelId}:generateContent"
                }
            )

            val request = transformRequest(
                providerSetting = providerSetting,
                request = Request.Builder()
                    .url(url)
                    .headers(params.customHeaders.toHeaders())
                    .suppressContentLogs(params.suppressContentLogs)
                    .post(
                        json.encodeToString(requestBody)
                            .toRequestBody("application/json".toMediaType())
                            .withoutAutomaticReplay()
                    )
                    .configureReferHeaders(providerSetting.baseUrl)
                    .build()
            )

            client.newCall(request).await { response ->
                if (!response.isSuccessful) {
                    val failure = response.toHttpException(readFromPeekBody = params.suppressContentLogs)
                    failure.recordProviderFailure("google", params)
                    if (params.suppressContentLogs) {
                        val privateFailure = privateRequestFailure(null, response.code, response)
                        response.close()
                        throw privateFailure
                    }
                    response.close()
                    throw failure
                }

                val bodyStr = response.body?.string() ?: ""
                params.responseDiagnostics?.failureStage = "wire_json"
                val bodyJson = json.parseToJsonElement(bodyStr).jsonObject
                bodyJson.reportedProviderError()?.let { throw it }
                params.responseDiagnostics?.frame(bodyJson)
                params.responseDiagnostics?.failureStage = "wire_parse"
                val candidates = bodyJson["candidates"]!!.jsonArray
                val usage = parseUsageMeta(bodyJson["usageMetadata"] as? JsonObject)

                val messageChunk = MessageChunk(
                    id = Uuid.random().toString(),
                    model = params.model.modelId,
                    choices = candidates.map { candidate ->
                        UIMessageChoice(
                            message = parseMessage(candidate.jsonObject),
                            index = 0,
                            finishReason = candidate.jsonObject["finishReason"]?.jsonPrimitive?.contentOrNull,
                            delta = null
                        )
                    },
                    usage = usage
                )
                params.responseDiagnostics?.failureStage = null
                messageChunk
            }
        }
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.Google,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<MessageChunk> = if (providerSetting.authType == GoogleAuthType.GEMINI_SUBSCRIPTION) {
        subscriptionProvider().streamText(messages, params)
    } else callbackFlow {
        val requestBody = buildCompletionRequestBody(
            messages,
            params,
            officialGoogleEndpoint = providerSetting.isOfficialGoogleEndpoint(),
        )
        runCatching { params.onRequestPrepared?.invoke(requestBody) }

        val url = buildUrl(
            providerSetting = providerSetting,
            path = if (providerSetting.vertexAI) {
                "publishers/google/models/${params.model.modelId}:streamGenerateContent"
            } else {
                "models/${params.model.modelId}:streamGenerateContent"
            }
        ).newBuilder().addQueryParameter("alt", "sse").build()

        val request = transformRequest(
            providerSetting = providerSetting,
            request = Request.Builder()
                .url(url)
                .headers(params.customHeaders.toHeaders())
                .suppressContentLogs(params.suppressContentLogs)
                .post(
                    json.encodeToString(requestBody).toRequestBody("application/json".toMediaType()).withoutAutomaticReplay()
                )
                .configureReferHeaders(providerSetting.baseUrl)
                .build()
        )

        val terminal = AtomicBoolean(false)
        val diagnostics = params.responseDiagnostics
        fun closeWithFailure(failure: Throwable, diagnosticFailure: Throwable = failure, stage: String = "transport") {
            if (!terminal.compareAndSet(false, true)) return
            diagnostics?.end(false)
            diagnostics?.failureStage = stage
            diagnosticFailure.recordProviderFailure("google", params)
            close(failure)
        }

        val listener = object : EventSourceListener() {
            override fun onEvent(
                eventSource: EventSource,
                id: String?,
                type: String?,
                data: String
            ) {
                if (!params.suppressContentLogs) Log.d(TAG, "Google stream event received (${data.length} chars)")

                diagnostics?.wireEvent()
                var stage = "wire_json"
                val result = try {
                    val jsonData = json.parseToJsonElement(data).jsonObject
                    stage = "wire_parse"
                    diagnostics?.frame(jsonData)
                    jsonData.reportedProviderError()?.let { error ->
                        closeWithFailure(error, stage = "provider_error")
                        eventSource.cancel()
                        return
                    }
                    val reason =
                        jsonData["promptFeedback"]?.jsonObject?.get("blockReason")?.jsonPrimitiveOrNull?.contentOrNull
                    if (reason != null) {
                        closeWithFailure(HttpException("Google prompt was blocked", providerCode = reason.safeProviderIdentifier()), stage = "prompt_blocked")
                        eventSource.cancel()
                        return
                    }
                    val usage = parseUsageMeta(jsonData["usageMetadata"] as? JsonObject)
                    val candidates = (jsonData["candidates"] as? JsonArray).orEmpty()
                    if (candidates.isEmpty() && usage == null) {
                        diagnostics?.ignored()
                        return
                    }
                    val messageChunk = MessageChunk(
                        id = Uuid.random().toString(),
                        model = params.model.modelId,
                        choices = candidates.mapIndexed { index, candidate ->
                            val candidateObj = candidate.jsonObject
                            val content = candidateObj["content"]?.jsonObject
                            val groundingMetadata = candidateObj["groundingMetadata"]?.jsonObject
                            val finishReason =
                                candidateObj["finishReason"]?.jsonPrimitive?.contentOrNull

                            val message = content?.let {
                                parseMessage(buildJsonObject {
                                    put("role", JsonPrimitive("model"))
                                    put("content", it)
                                    groundingMetadata?.let { groundingMetadata ->
                                        put("groundingMetadata", groundingMetadata)
                                    }
                                })
                            }

                            UIMessageChoice(
                                index = index,
                                delta = message,
                                message = null,
                                finishReason = finishReason
                            )
                        },
                        usage = usage
                    )

                    messageChunk
                } catch (error: Exception) {
                    Log.w(TAG, "Google stream response parse failed type=${error::class.simpleName}")
                    closeWithFailure(ProviderResponseParseException("Google response event could not be parsed", error), stage = stage)
                    eventSource.cancel()
                    return
                }
                trySendBlocking(result).getOrThrow()
            }

            override fun onFailure(
                eventSource: EventSource,
                t: Throwable?,
                response: Response?
            ) {
                val diagnosticFailure = if (params.suppressContentLogs) {
                    response?.takeIf { !it.isSuccessful }?.toHttpException(t, readFromPeekBody = true)
                } else response?.streamProviderError(t)
                val failure = if (params.suppressContentLogs && response != null) {
                    privateRequestFailure(t, response.code, response)
                } else {
                    diagnosticFailure ?: t
                        ?: IllegalStateException("Google SSE request failed without an explicit cause")
                }
                response?.close()
                Log.w(TAG, "Google stream request failed: ${(diagnosticFailure ?: failure).safeFailureDiagnostic()}")
                closeWithFailure(failure, diagnosticFailure ?: failure)
            }

            override fun onClosed(eventSource: EventSource) {
                if (!params.suppressContentLogs) println("[onClosed] 连接已关闭")
                if (terminal.compareAndSet(false, true)) {
                    diagnostics?.end(true)
                    close()
                }
            }
        }

        val eventSource = EventSources.createFactory(client)
                .newEventSource(request, listener)

        awaitClose {
            if (!params.suppressContentLogs) println("[awaitClose] 关闭eventSource")
            eventSource.cancel()
        }
    }

    private fun subscriptionProvider(): GeminiOAuthProvider = geminiOAuthProvider
        ?: error("Google subscription sign-in is not available in this context")

    internal fun parseCodeAssistResponse(
        response: JsonObject,
        model: Model,
        streaming: Boolean,
    ): MessageChunk? {
        val candidates = response["candidates"] as? JsonArray
        val usage = parseUsageMeta(response["usageMetadata"] as? JsonObject)
        if (candidates.isNullOrEmpty()) {
            return usage?.let {
                MessageChunk(
                    id = Uuid.random().toString(),
                    model = model.modelId,
                    choices = emptyList(),
                    usage = it,
                )
            }
        }

        return MessageChunk(
            id = Uuid.random().toString(),
            model = model.modelId,
            choices = candidates.mapIndexed { index, candidate ->
                val candidateObject = candidate.jsonObject
                if (!streaming) {
                    UIMessageChoice(
                        index = index,
                        delta = null,
                        message = parseMessage(candidateObject),
                        finishReason = candidateObject["finishReason"]?.jsonPrimitive?.contentOrNull,
                    )
                } else {
                    val content = candidateObject["content"]?.jsonObject
                    val grounding = candidateObject["groundingMetadata"]?.jsonObject
                    val delta = content?.let {
                        parseMessage(buildJsonObject {
                            put("role", JsonPrimitive("model"))
                            put("content", it)
                            grounding?.let { metadata -> put("groundingMetadata", metadata) }
                        })
                    }
                    UIMessageChoice(
                        index = index,
                        delta = delta,
                        message = null,
                        finishReason = candidateObject["finishReason"]?.jsonPrimitive?.contentOrNull,
                    )
                }
            },
            usage = usage,
        )
    }

    internal fun buildCompletionRequestBody(
        messages: List<UIMessage>,
        params: TextGenerationParams,
        safetyCategories: List<String> = GOOGLE_SAFETY_CATEGORIES,
        sanitizeGeminiToolSchemas: Boolean = true,
        officialGoogleEndpoint: Boolean = true,
    ): JsonObject = buildJsonObject {
        val systemInstructionText = buildGoogleSystemInstructionText(messages)
        if (systemInstructionText != null && !params.model.outputModalities.contains(Modality.IMAGE)) {
            put("systemInstruction", buildJsonObject {
                putJsonArray("parts") {
                    add(buildJsonObject {
                        put("text", systemInstructionText)
                    })
                }
            })
        }

        // Keep static tool definitions and request configuration before growing chat history for prompt caching.
        // Tools
        if (params.tools.isNotEmpty()) {
            put("tools", buildJsonArray {
                add(buildJsonObject {
                    put("functionDeclarations", buildJsonArray {
                        params.tools.forEach { tool ->
                            add(buildJsonObject {
                                put("name", JsonPrimitive(tool.name))
                                put("description", JsonPrimitive(tool.description))
                                tool.parameters()?.let { parameters ->
                                    val schema = json.encodeToJsonElement(parameters)
                                    put(
                                        key = "parameters",
                                        element = if (sanitizeGeminiToolSchemas) {
                                            schema.toGeminiToolSchema()
                                        } else {
                                            schema
                                        },
                                    )
                                }
                            })
                        }
                    })
                })
            })
        }
        // Model BuiltIn Tools
        // 目前不能和工具调用兼容
        if (params.model.tools.isNotEmpty()) {
            put("tools", buildJsonArray {
                params.model.tools.forEach { builtInTool ->
                    when (builtInTool) {
                        BuiltInTools.Search -> {
                            add(buildJsonObject {
                                put("googleSearch", buildJsonObject {})
                            })
                        }

                        BuiltInTools.UrlContext -> {
                            add(buildJsonObject {
                                put("urlContext", buildJsonObject {})
                            })
                        }

                        else -> {}
                    }
                }
            })
        }

        // Generation config
        put("generationConfig", buildJsonObject {
            if (params.temperature != null) put("temperature", params.temperature)
            if (params.topP != null) put("topP", params.topP)
            if (params.maxTokens != null) put("maxOutputTokens", params.maxTokens)
            if (params.model.outputModalities.contains(Modality.IMAGE)) {
                put("responseModalities", buildJsonArray {
                    add(JsonPrimitive("TEXT"))
                    add(JsonPrimitive("IMAGE"))
                })
            }
            if (params.model.supportsReasoning()) {
                put("thinkingConfig", buildJsonObject {
                    put("includeThoughts", true)

                    val reasoningLevel = if (officialGoogleEndpoint) {
                        normalizeOfficialGoogleReasoningLevel(params.model.modelId, params.reasoningLevel)
                    } else {
                        params.reasoningLevel
                    }
                    val isGeminiPro =
                        params.model.modelId.contains(Regex("2\\.5.*pro", RegexOption.IGNORE_CASE))
                    val isOfficialGemini4 =
                        officialGoogleEndpoint && ModelRegistry.GEMINI_4.match(params.model.modelId)
                    val isOfficialGemini3Image = officialGoogleEndpoint && (
                        ModelRegistry.GEMINI_3_PRO_IMAGE.match(params.model.modelId) ||
                            ModelRegistry.GEMINI_3_1_FLASH_IMAGE.match(params.model.modelId)
                        )

                    when (reasoningLevel) {
                        ReasoningLevel.AUTO -> {} // 自动模式，不设置参数

                        ReasoningLevel.OFF -> {
                            if (isOfficialGemini4) {
                                // Gemini 4 has no OFF level; map legacy saved OFF to its lowest supported level.
                                put("thinkingLevel", "low")
                            } else if (ModelRegistry.GEMINI_3_SERIES.match(modelId = params.model.modelId)) {
                                // Gemini 3.8 Flash rejects minimal; low is its lowest supported level.
                                put("thinkingLevel", if (ModelRegistry.GEMINI_3_8_FLASH.match(params.model.modelId)) "low" else "minimal")
                            } else if (!isGeminiPro) {
                                put("thinkingBudget", 0)
                                put("includeThoughts", false)
                            }
                        }

                        else -> {
                            if (isOfficialGemini4) {
                                put(
                                    "thinkingLevel",
                                    when (reasoningLevel) {
                                        ReasoningLevel.LOW -> "low"
                                        ReasoningLevel.MEDIUM -> "medium"
                                        ReasoningLevel.HIGH -> "high"
                                        ReasoningLevel.XHIGH -> if (
                                            ModelRegistry.GEMINI_4_XHIGH.match(params.model.modelId)
                                        ) "xhigh" else "high"
                                        else -> error("Handled separately above")
                                    },
                                )
                            } else if (
                                ModelRegistry.GEMINI_3_SERIES.match(modelId = params.model.modelId) ||
                                isOfficialGemini3Image
                            ) {
                                when (reasoningLevel) {
                                    ReasoningLevel.LOW -> put("thinkingLevel", "low")
                                    ReasoningLevel.MEDIUM -> put("thinkingLevel", "medium")
                                    else -> put("thinkingLevel", "high") // HIGH, XHIGH
                                }
                            } else {
                                put("thinkingBudget", reasoningLevel.budgetTokens)
                            }
                        }
                    }
                })
            }
        })

        // Safety Settings
        putJsonArray("safetySettings") {
            safetyCategories.forEach { category ->
                add(buildJsonObject {
                    put("category", category)
                    put("threshold", "OFF")
                })
            }
        }

        // Contents (user messages)
        put(
            "contents",
            buildContents(messages, params.model.modelId)
        )
    }.mergeCustomBody(params.customBody).let { request ->
        val contents = request["contents"] as? JsonArray ?: return@let request
        // A custom body can replace contents. Normalize before adding time markers so a
        // marker between two leading model turns cannot become the first user prompt.
        val aligned = alignGoogleHistory(contents)
        val separated = AssistantTurnProtocol.GOOGLE.separate(JsonObject(request + ("contents" to aligned)))
        val normalized = mergeConsecutiveTurns(separated.getValue("contents").jsonArray)
        validateFunctionPairs(normalized)
        JsonObject(separated + ("contents" to normalized))
    }

    // Custom contents can bypass addModelMessage, which normally emits calls and responses together.
    private fun validateFunctionPairs(contents: JsonArray) {
        var pending = emptyList<Pair<String, String?>>()
        for ((index, entry) in contents.withIndex()) {
            val turn = entry.jsonObject
            val parts = turn["parts"] as? JsonArray ?: error("Missing contents.parts")
            fun functions(key: String) = parts.mapNotNull { part ->
                val function = part.jsonObject[key]?.jsonObject ?: return@mapNotNull null
                val name = requireNotNull(function["name"]?.jsonPrimitive?.contentOrNull) { "Missing $key.name" }
                name to function["id"]?.jsonPrimitive?.contentOrNull
            }
            val responses = functions("functionResponse")
            require(responses == pending && (responses.isEmpty() || turn["role"] == JsonPrimitive("user"))) {
                "Unmatched functionResponse at contents[$index]"
            }
            pending = functions("functionCall")
            require(pending.isEmpty() || (turn["role"] == JsonPrimitive("model") &&
                contents.getOrNull(index - 1)?.jsonObject?.get("role") == JsonPrimitive("user"))) {
                "Missing user turn before functionCall at contents[$index]"
            }
        }
        require(pending.isEmpty()) { "Missing functionResponse after functionCall" }
    }

    private fun alignGoogleHistory(contents: JsonArray): JsonArray {
        val firstUser = contents.indexOfFirst { entry ->
            val turn = entry as? JsonObject ?: return@indexOfFirst false
            val parts = turn["parts"] as? JsonArray ?: return@indexOfFirst false
            // Tool images share the response turn. They must not turn an orphan pair into a user prompt.
            val hasResponse = parts.any { it is JsonObject && "functionResponse" in it }
            turn["role"] == JsonPrimitive("user") && parts.any { part ->
                part is JsonObject && "functionResponse" !in part && (!hasResponse || "inlineData" !in part)
            }
        }
        return buildJsonArray {
            if (firstUser < 0) {
                // Preserve assistant-only continuations, including signed call/result pairs.
                addUserMessage(UIMessage.user(NO_USER_REPLY_BOUNDARY))
                contents.dropWhile { (it as? JsonObject)?.get("role") != JsonPrimitive("model") }.forEach { add(it) }
            } else {
                val user = contents[firstUser].jsonObject
                val parts = user.getValue("parts").jsonArray.filterNot { it is JsonObject && "functionResponse" in it }
                add(JsonObject(user + ("parts" to JsonArray(parts))))
                for (index in firstUser + 1 until contents.size) add(contents[index])
            }
        }
    }

    // Keep the existing time-passed markers between separate assistant replies. A model
    // prologue immediately before a functionCall belongs to that call's model turn.
    private fun mergeConsecutiveTurns(contents: JsonArray): JsonArray = buildJsonArray {
        var index = 0
        while (index < contents.size) {
            val entry = contents[index++]
            val first = entry as? JsonObject
            val role = first?.get("role")
            val firstParts = first?.get("parts") as? JsonArray
            if (first == null || firstParts == null || role == null ||
                (contents.getOrNull(index) as? JsonObject)?.get("role") != role
            ) {
                add(entry)
                continue
            }
            val parts = buildJsonArray {
                firstParts.forEach { add(it) }
                while (index < contents.size) {
                    val next = contents[index] as? JsonObject ?: break
                    if (next["role"] != role) break
                    val more = next["parts"] as? JsonArray ?: break
                    more.forEach { add(it) }
                    index++
                }
            }
            add(JsonObject(first + ("parts" to parts)))
        }
    }

    private fun commonRoleToGoogleRole(role: MessageRole): String {
        return when (role) {
            MessageRole.USER -> "user"
            MessageRole.SYSTEM -> "system"
            MessageRole.ASSISTANT -> "model"
            MessageRole.TOOL -> "user" // google api中, tool结果是用户role发送的
        }
    }

    private fun googleRoleToCommonRole(role: String): MessageRole {
        return when (role) {
            "user" -> MessageRole.USER
            "system" -> MessageRole.SYSTEM
            "model" -> MessageRole.ASSISTANT
            else -> error("Unknown role $role")
        }
    }

    private fun parseMessage(message: JsonObject): UIMessage {
        val role = googleRoleToCommonRole(
            message["role"]?.jsonPrimitive?.contentOrNull ?: "model"
        )
        val content = message["content"] as? JsonObject
        if (content == null) {
            if (me.rerere.ai.ui.abnormalFinishReason(message["finishReason"]?.jsonPrimitive?.contentOrNull) != null) {
                return UIMessage(role = role, parts = emptyList())
            }
            error("No content")
        }
        val parts = content["parts"]?.jsonArray?.map { part ->
            parseMessagePart(part.jsonObject)
        } ?: emptyList()

        val groundingMetadata = message["groundingMetadata"]?.jsonObject
        val annotations = parseSearchGroundingMetadata(groundingMetadata)

        return UIMessage(
            role = role,
            parts = parts,
            annotations = annotations
        )
    }

    private fun parseSearchGroundingMetadata(jsonObject: JsonObject?): List<UIMessageAnnotation> {
        if (jsonObject == null) return emptyList()
        val groundingChunks = jsonObject["groundingChunks"]?.jsonArray ?: emptyList()
        val chunks = groundingChunks.mapNotNull { chunk ->
            val web = chunk.jsonObject["web"]?.jsonObject ?: return@mapNotNull null
            val uri = web["uri"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val title = web["title"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            UIMessageAnnotation.UrlCitation(
                title = title,
                url = uri
            )
        }
        return chunks
    }

    private fun parseMessagePart(jsonObject: JsonObject): UIMessagePart {
        val signatureMetadata = jsonObject["thoughtSignature"]?.takeUnless { it is kotlinx.serialization.json.JsonNull }
            ?.let { signature -> buildJsonObject { put("thoughtSignature", signature) } }
        return when {
            jsonObject.containsKey("text") -> {
                val thought = jsonObject["thought"]?.jsonPrimitive?.booleanOrNull ?: false
                val text = jsonObject["text"]?.jsonPrimitive?.content ?: ""
                if (thought) UIMessagePart.Reasoning(
                    reasoning = text,
                    createdAt = Clock.System.now(),
                    finishedAt = null,
                    metadata = signatureMetadata,
                ) else UIMessagePart.Text(text, metadata = signatureMetadata)
            }

            jsonObject.containsKey("functionCall") -> {
                UIMessagePart.Tool(
                    toolCallId = jsonObject["functionCall"]!!.jsonObject["id"]?.jsonPrimitive?.contentOrNull
                        ?: Uuid.random().toString(),
                    toolName = jsonObject["functionCall"]!!.jsonObject["name"]!!.jsonPrimitive.content,
                    input = json.encodeToString(jsonObject["functionCall"]!!.jsonObject["args"]),
                    output = emptyList(),
                    metadata = buildJsonObject {
                        signatureMetadata?.forEach { (key, value) -> put(key, value) }
                        jsonObject["functionCall"]!!.jsonObject["id"]?.let { put("google_function_call_id", it) }
                    }
                )
            }

            jsonObject.containsKey("inlineData") -> {
                val inlineData = jsonObject["inlineData"]!!.jsonObject
                val mime = inlineData["mimeType"]?.jsonPrimitive?.content ?: "image/png"
                val data = inlineData["data"]?.jsonPrimitive?.content ?: ""
                val thought = jsonObject["thought"]?.jsonPrimitive?.booleanOrNull ?: false
                val thoughtSignature = jsonObject["thoughtSignature"]?.jsonPrimitive?.contentOrNull
                require(mime.startsWith("image/")) {
                    "Only image mime type is supported"
                }
                // 如果是思考过程中的草稿图，直接忽略
                if (thought) {
                    return UIMessagePart.Reasoning(
                        reasoning = "[Draft Image]\n",
                        createdAt = Clock.System.now(),
                        finishedAt = null
                    )
                }
                UIMessagePart.Image(
                    url = data,
                    metadata = buildJsonObject {
                        put("thoughtSignature", thoughtSignature)
                    }
                )
            }

            else -> error("unknown message part type: $jsonObject")
        }
    }

    private fun buildContents(messages: List<UIMessage>, modelId: String = ""): JsonArray {
        val requiresThoughtSignature = ModelRegistry.GEMINI_3_SERIES.match(modelId) ||
            ModelRegistry.GEMINI_4.match(modelId)
        return buildJsonArray {
            for (message in messages) {
                if (message.role == MessageRole.SYSTEM || !message.isValidToUpload()) continue
                if (message.role == MessageRole.ASSISTANT) {
                    addModelMessage(message, requiresThoughtSignature)
                } else {
                    addUserMessage(message)
                }
            }
        }
    }

    private fun JsonArrayBuilder.addModelMessage(
        message: UIMessage,
        requiresThoughtSignature: Boolean,
    ) {
        val groups = groupPartsByToolBoundary(message.parts)
        val partsBuffer = mutableListOf<JsonObject>()

        for (group in groups) {
            when (group) {
                is PartGroup.Content -> {
                    group.parts.mapNotNull { it.toGooglePart() }.forEach { partsBuffer.add(it) }
                }

                is PartGroup.Tools -> {
                    val hasGroupSignature = group.tools.any { it.hasThoughtSignature() }
                    val toolImages = group.tools.flatMap { tool ->
                        tool.output.filterIsInstance<UIMessagePart.Image>().mapNotNull { it.toGooglePart() }
                    }
                    if (requiresThoughtSignature && !hasGroupSignature) {
                        // Gemini 3/4 rejects historical functionCall turns that lost their thoughtSignature;
                        // degrade orphaned unsigned steps cleanly to text without forging a signature.
                        group.tools.forEach { tool ->
                            partsBuffer.add(buildJsonObject {
                                put("text", tool.toUnsignedHistoryText())
                            })
                        }
                        if (toolImages.isNotEmpty()) {
                            add(buildJsonObject {
                                put("role", "model")
                                put("parts", JsonArray(partsBuffer.toList()))
                            })
                            partsBuffer.clear()
                            add(buildJsonObject {
                                put("role", "user")
                                put("parts", JsonArray(toolImages))
                            })
                            recordToolImages("google", toolImages.size)
                        }
                        continue
                    }

                    // 添加 functionCall 到 parts 缓冲
                    group.tools.forEach { partsBuffer.add(it.toFunctionCallPart()) }

                    // 输出 model 消息
                    add(buildJsonObject {
                        put("role", "model")
                        putJsonArray("parts") { partsBuffer.forEach { add(it) } }
                    })
                    partsBuffer.clear()

                    // 紧跟 functionResponse
                    add(buildJsonObject {
                        put("role", "user")
                        putJsonArray("parts") {
                            group.tools.forEach { add(it.toFunctionResponsePart()) }
                            toolImages.forEach { add(it) }
                            if (toolImages.isNotEmpty()) recordToolImages("google", toolImages.size)
                        }
                    })
                }
            }
        }

        // 输出剩余内容
        if (partsBuffer.isNotEmpty()) {
            add(buildJsonObject {
                put("role", "model")
                putJsonArray("parts") { partsBuffer.forEach { add(it) } }
            })
        }
    }

    private fun JsonArrayBuilder.addUserMessage(message: UIMessage) {
        val parts = message.parts.mapNotNull { it.toGooglePart() }
        if (parts.isEmpty()) return
        add(buildJsonObject {
            put("role", commonRoleToGoogleRole(message.role))
            put("parts", JsonArray(parts))
        })
    }

    private fun UIMessagePart.toGooglePart(): JsonObject? = when (this) {
        is UIMessagePart.Text -> buildJsonObject {
            put("text", text)
            metadata?.get("thoughtSignature")?.let { put("thoughtSignature", it) }
        }

        is UIMessagePart.Reasoning -> metadata?.get("thoughtSignature")?.let { signature ->
            buildJsonObject {
                put("text", reasoning)
                put("thought", true)
                put("thoughtSignature", signature)
            }
        }

        is UIMessagePart.Image -> {
            val encoded = geminiThumbnailBase64?.let { EncodedImage(it, "image/jpeg") }
                ?: encodeBase64(false).getOrNull()
            encoded?.let {
                buildJsonObject {
                    put("inlineData", buildJsonObject {
                        put("mimeType", encoded.mimeType)
                        put("data", encoded.base64)
                    })
                    metadata?.get("thoughtSignature")?.jsonPrimitive?.contentOrNull?.let {
                        put("thoughtSignature", it)
                    }
                }
            }
        }

        is UIMessagePart.Video -> {
            val encodedVideo = encodeMedia(withPrefix = false).getOrElse {
                throw IllegalStateException("Failed to encode video: ${it.message}", it)
            }
            buildJsonObject {
                put("inlineData", buildJsonObject {
                    put("mimeType", encodedVideo.mimeType)
                    put("data", encodedVideo.base64)
                })
            }
        }

        is UIMessagePart.Audio -> {
            encodeAudioBase64(withPrefix = false).getOrNull()?.let { encoded ->
                buildJsonObject {
                    put("inlineData", buildJsonObject {
                        put("mimeType", encoded.mimeType)
                        put("data", encoded.base64)
                    })
                }
            }
        }

        else -> null
    }

    private fun UIMessagePart.Tool.hasThoughtSignature(): Boolean =
        metadata?.get("thoughtSignature")
            ?.takeUnless { it is kotlinx.serialization.json.JsonNull }
            ?.jsonPrimitiveOrNull
            ?.contentOrNull
            ?.isNotBlank() == true

    private fun UIMessagePart.Tool.toUnsignedHistoryText(): String = buildString {
        append("[Historical tool call: $toolName; id=$toolCallId]\nArguments: ")
        append(input.ifBlank { "{}" })
        val resultText = output.filterIsInstance<UIMessagePart.Text>()
            .joinToString("\n") { it.text }
        if (resultText.isBlank()) {
            append("\nResult: no result was stored")
        } else {
            append("\nResult:\n")
            append(resultText)
        }
    }

    private fun UIMessagePart.Tool.toFunctionCallPart() = buildJsonObject {
        put("functionCall", buildJsonObject {
            put("name", toolName)
            put("args", inputAsJson())
            metadata?.get("google_function_call_id")?.let { put("id", it) }
        })
        metadata?.get("thoughtSignature")?.let {
            put("thoughtSignature", it)
        }
    }

    private fun UIMessagePart.Tool.toFunctionResponsePart() = buildJsonObject {
        put("functionResponse", buildJsonObject {
            put("name", toolName)
            metadata?.get("google_function_call_id")?.let { put("id", it) }
            put("response", buildJsonObject {
                put(
                    "result",
                    output.filterIsInstance<UIMessagePart.Text>()
                        .joinToString("\n") { it.text }
                )
            })
        })
    }

    private fun parseUsageMeta(jsonObject: JsonObject?): TokenUsage? {
        if (jsonObject == null) {
            return null
        }
        val promptTokens = jsonObject["promptTokenCount"]?.jsonPrimitiveOrNull?.intOrNull
        val thoughtTokens = jsonObject["thoughtsTokenCount"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        val cachedTokenCount = jsonObject["cachedContentTokenCount"]?.jsonPrimitiveOrNull?.intOrNull
        val candidatesTokens = jsonObject["candidatesTokenCount"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        val totalTokens = jsonObject["totalTokenCount"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        return TokenUsage(
            promptTokens = promptTokens ?: 0,
            promptTokensReported = promptTokens != null,
            completionTokens = candidatesTokens + thoughtTokens,
            totalTokens = totalTokens,
            cachedTokens = cachedTokenCount ?: 0,
            cachedTokensReported = cachedTokenCount != null,
        )
    }

    override suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams
    ): ImageGenerationResult = withContext(Dispatchers.IO) {
        require(providerSetting is ProviderSetting.Google) {
            "Expected Google provider setting"
        }
        if (providerSetting.authType == GoogleAuthType.GEMINI_SUBSCRIPTION) {
            return@withContext subscriptionProvider().generateImage(params)
        }
        if (params.model.type == ModelType.IMAGE && params.model.modelId.startsWith("gemini-", ignoreCase = true)) {
            val requestBody = params.toGeminiImageRequest()
            val items = buildList {
                repeat(params.numOfImages) {
                    addAll(parseGeminiGeneratedImages(requestImage(providerSetting, params, "generateContent", requestBody)))
                }
            }
            check(items.isNotEmpty()) { "Gemini 未返回可用图片。" }
            return@withContext ImageGenerationResult(items)
        }
        if (params.referenceImages.isNotEmpty()) throw ImageReferenceUnsupportedException()

        val requestBody = buildJsonObject {
            putJsonArray("instances") {
                add(buildJsonObject {
                    put("prompt", params.prompt)
                })
            }
            putJsonObject("parameters") {
                put("sampleCount", params.numOfImages)
                put("aspectRatio", params.aspectRatio.geminiRatio)
            }
        }.mergeCustomBody(params.customBody)

        val bodyJson = requestImage(providerSetting, params, "predict", requestBody)
        val predictions = bodyJson["predictions"]?.jsonArray ?: error("No predictions in response")

        val items = predictions.mapNotNull { prediction ->
            val predictionObj = prediction.jsonObject
            val bytesBase64Encoded = predictionObj["bytesBase64Encoded"]?.jsonPrimitive?.contentOrNull

            if (bytesBase64Encoded != null) {
                ImageGenerationItem(
                    data = bytesBase64Encoded,
                    mimeType = "image/png"
                )
            } else null
        }

        ImageGenerationResult(items = items)
    }

    private suspend fun requestImage(
        providerSetting: ProviderSetting.Google,
        params: ImageGenerationParams,
        method: String,
        requestBody: JsonObject,
    ): JsonObject {
        val url = buildUrl(
            providerSetting = providerSetting,
            path = if (providerSetting.vertexAI) {
                "publishers/google/models/${params.model.modelId}:$method"
            } else {
                "models/${params.model.modelId}:$method"
            }
        )
        val privateRequest = params.referenceImages.isNotEmpty()
        val body = json.encodeToString(requestBody).toRequestBody("application/json".toMediaType())
        val request = transformRequest(
            providerSetting = providerSetting,
            request = Request.Builder()
                .url(url)
                .headers(params.customHeaders.toHeaders())
                .post(if (privateRequest) body.withoutAutomaticReplay() else body)
                .configureReferHeaders(providerSetting.baseUrl)
                .suppressContentLogs(privateRequest)
                .build()
        )

        return client.newCall(request).await().use { response ->
            if (!response.isSuccessful) {
                if (privateRequest) throw privateRequestFailure(null, response.code, response)
                throw response.toHttpException()
            }
            json.parseToJsonElement(response.body.string()).jsonObject
        }
    }
}
