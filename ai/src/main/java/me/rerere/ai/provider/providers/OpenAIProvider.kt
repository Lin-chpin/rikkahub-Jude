package me.rerere.ai.provider.providers

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.provider.EmbeddingGenerationParams
import me.rerere.ai.provider.EmbeddingGenerationResult
import me.rerere.ai.provider.ImageEditParams
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.ImageReferenceUnsupportedException
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.OpenAIAuthType
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.provider.providers.openai.OpenAICodexTokenProvider
import me.rerere.ai.provider.providers.openai.OpenAIRequestAuthenticator
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.provider.providers.openai.openAIModelsUrl
import me.rerere.ai.provider.providers.openai.parseOpenAIModels
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.ImageGenerationResult
import me.rerere.ai.ui.MessageChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.json
import me.rerere.ai.util.mergeCustomBody
import me.rerere.ai.util.toHttpException
import me.rerere.ai.util.toHeaders
import me.rerere.common.http.await
import me.rerere.common.http.getByKey
import me.rerere.common.http.privateRequestFailure
import me.rerere.common.http.suppressContentLogs
import me.rerere.common.http.withoutAutomaticReplay
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.uuid.Uuid

class OpenAIProvider(
    private val client: OkHttpClient,
    context: Context? = null,
    codexTokenProvider: OpenAICodexTokenProvider? = null,
) : Provider<ProviderSetting.OpenAI> {
    private val keyRoulette = if (context != null) KeyRoulette.lru(context) else KeyRoulette.default()
    private val authenticator = OpenAIRequestAuthenticator(keyRoulette, codexTokenProvider)

    private val chatCompletionsAPI = ChatCompletionsAPI(
        client = client,
        keyRoulette = keyRoulette,
        codexTokenProvider = codexTokenProvider,
    )
    private val responseAPI = ResponseAPI(
        client = client,
        keyRoulette = keyRoulette,
        codexTokenProvider = codexTokenProvider,
    )


    override suspend fun listModels(providerSetting: ProviderSetting.OpenAI): List<Model> =
        withContext(Dispatchers.IO) {
            val requestBuilder = Request.Builder()
                .url(openAIModelsUrl(providerSetting))
                .get()
            val request = authenticator.authenticate(requestBuilder, providerSetting).build()

            val response = client.newCall(request).await()
            if (!response.isSuccessful) {
                throw response.toHttpException()
            }

            parseOpenAIModels(response.body?.string() ?: "", providerSetting.authType)
        }

    override suspend fun getBalance(providerSetting: ProviderSetting.OpenAI): String = withContext(Dispatchers.IO) {
        val url = if (providerSetting.balanceOption.apiPath.startsWith("http")) {
            providerSetting.balanceOption.apiPath
        } else {
            "${providerSetting.baseUrl}${providerSetting.balanceOption.apiPath}"
        }
        val requestBuilder = Request.Builder()
            .url(url)
            .get()
        val request = authenticator.authenticate(requestBuilder, providerSetting).build()
        val response = client.newCall(request).await()
        if (!response.isSuccessful) {
            throw response.toHttpException()
        }

        val bodyStr = response.body.string()
        val bodyJson = json.parseToJsonElement(bodyStr).jsonObject
        val value = bodyJson.getByKey(providerSetting.balanceOption.resultPath)
        val digitalValue = value.toFloatOrNull()
        if(digitalValue != null) {
            "%.2f".format(digitalValue)
        } else {
            value
        }
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams
    ): Flow<MessageChunk> = if (providerSetting.useResponseApi) {
        responseAPI.streamText(
            providerSetting = providerSetting,
            messages = messages,
            params = params
        )
    } else {
        chatCompletionsAPI.streamText(
            providerSetting = providerSetting,
            messages = messages,
            params = params
        )
    }

    override suspend fun generateText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams
    ): MessageChunk = if (providerSetting.useResponseApi) {
        responseAPI.generateText(
            providerSetting = providerSetting,
            messages = messages,
            params = params
        )
    } else {
        chatCompletionsAPI.generateText(
            providerSetting = providerSetting,
            messages = messages,
            params = params
        )
    }

    override suspend fun generateEmbedding(
        providerSetting: ProviderSetting.OpenAI,
        params: EmbeddingGenerationParams
    ): EmbeddingGenerationResult = withContext(Dispatchers.IO) {
        require(params.input.isNotEmpty()) { "Embedding input cannot be empty" }

        val requestBody = json.encodeToString(
            buildJsonObject {
                put("model", params.model.modelId)
                if (params.input.size == 1) {
                    put("input", params.input.first())
                } else {
                    putJsonArray("input") {
                        params.input.forEach { add(JsonPrimitive(it)) }
                    }
                }
                params.dimensions?.let { put("dimensions", it) }
            }.mergeCustomBody(params.customBody)
        )

        val requestBuilder = Request.Builder()
            .url("${providerSetting.baseUrl.trimEnd('/')}/embeddings")
            .suppressContentLogs(params.suppressContentLogs)
            .headers(params.customHeaders.toHeaders())
            .addHeader("Content-Type", "application/json")
            .post(requestBody.toRequestBody("application/json".toMediaType()))
        val request = authenticator.authenticate(requestBuilder, providerSetting).build()

        val bodyStr = client.newCall(request).await().use { response ->
            if (!response.isSuccessful) {
                if (params.suppressContentLogs) {
                    throw privateRequestFailure(null, response.code, response)
                }
                throw response.toHttpException()
            }
            response.body?.string().orEmpty()
        }
        val bodyJson = json.parseToJsonElement(bodyStr).jsonObject
        val data = bodyJson["data"]?.jsonArray ?: error("No data in response")
        val model = bodyJson["model"]?.jsonPrimitive?.contentOrNull ?: params.model.modelId

        val rows = data.map { it.jsonObject }
        val indices = rows.map { it["index"]?.jsonPrimitive?.intOrNull }
        require(rows.size == params.input.size) { "Embedding response count does not match input" }
        val orderedRows = if (indices.all { it == null }) {
            rows
        } else {
            require(indices.toSet() == rows.indices.toSet()) { "Invalid embedding response indices" }
            rows.sortedBy { it.getValue("index").jsonPrimitive.intOrNull }
        }
        val embeddings = orderedRows.map { row ->
            val embeddingArray = row["embedding"]?.jsonArray
                ?: error("No embedding in response")
            embeddingArray.map { it.jsonPrimitive.content.toFloat() }
        }

        EmbeddingGenerationResult(
            model = model,
            embeddings = embeddings
        )
    }

    override suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams
    ): ImageGenerationResult = withContext(Dispatchers.IO) {
        require(providerSetting is ProviderSetting.OpenAI) {
            "Expected OpenAI provider setting"
        }

        if (params.referenceImages.isNotEmpty()) {
            return@withContext editImage(
                providerSetting,
                ImageEditParams(
                    model = params.model,
                    prompt = params.prompt,
                    images = params.referenceImages,
                    numOfImages = params.numOfImages,
                    aspectRatio = params.aspectRatio,
                    customHeaders = params.customHeaders,
                    customBody = params.customBody,
                ),
                identityReferences = true,
            )
        }
        val requestBody = json.encodeToString(
            buildJsonObject {
                put("model", params.model.modelId)
                put("prompt", params.prompt)
                put("n", params.numOfImages)
                put(
                    "size", params.aspectRatio.openAIImageSize(params.model.modelId)
                )
            }.mergeCustomBody(params.customBody)
        )

        val requestBuilder = Request.Builder()
            .url("${providerSetting.baseUrl.trimEnd('/')}/images/generations")
            .headers(params.customHeaders.toHeaders())
            .addHeader("Content-Type", "application/json")
            .post(requestBody.toRequestBody("application/json".toMediaType()))
        if (providerSetting.authType == OpenAIAuthType.CHATGPT_SUBSCRIPTION) {
            requestBuilder.header("x-codex-image-turn-id", Uuid.random().toString())
        }
        val request = authenticator.authenticate(requestBuilder, providerSetting).build()

        val response = client.newCall(request).await()
        if (!response.isSuccessful) {
            throw response.toHttpException()
        }

        val bodyStr = response.body?.string() ?: ""
        val bodyJson = json.parseToJsonElement(bodyStr).jsonObject
        val data = bodyJson["data"]?.jsonArray ?: error("No data in response")

        val items = parseImageGenerationItems(data)

        ImageGenerationResult(items = items)
    }

    override suspend fun editImage(
        providerSetting: ProviderSetting,
        params: ImageEditParams
    ): ImageGenerationResult = editImage(providerSetting, params, identityReferences = false)

    private suspend fun editImage(
        providerSetting: ProviderSetting,
        params: ImageEditParams,
        identityReferences: Boolean,
    ): ImageGenerationResult = withContext(Dispatchers.IO) {
        require(providerSetting is ProviderSetting.OpenAI) {
            "Expected OpenAI provider setting"
        }
        require(params.images.isNotEmpty()) {
            "At least one image is required"
        }

        val codex = providerSetting.authType == OpenAIAuthType.CHATGPT_SUBSCRIPTION
        val bailianLimit = providerSetting.bailianReferenceLimit(params.model.modelId)
        val body = params.toOpenAIEditBody(codex, identityReferences, bailianLimit)
        val endpoint = if (bailianLimit != null) "images/generations" else "images/edits"
        val requestBuilder = Request.Builder()
            .url("${providerSetting.baseUrl.trimEnd('/')}/$endpoint")
            .headers(params.customHeaders.toHeaders())
            .post(body.withoutAutomaticReplay())
            .suppressContentLogs(true)
        if (codex) requestBuilder.header("x-codex-image-turn-id", Uuid.random().toString())
        val request = authenticator.authenticate(requestBuilder, providerSetting).build()

        val response = try {
            client.newCall(request).await()
        } catch (error: IOException) {
            throw privateRequestFailure(error, null)
        }
        val data = response.use {
            if (!response.isSuccessful) {
                val failure = privateRequestFailure(null, response.code, response)
                if (identityReferences && bailianLimit == null && (
                        response.code in UNSUPPORTED_IMAGE_EDIT_STATUSES ||
                            response.toHttpException(readFromPeekBody = true).providerCode in UNSUPPORTED_IMAGE_EDIT_CODES
                        )
                ) {
                    throw ImageReferenceUnsupportedException(failure)
                }
                throw failure
            }

            val bodyJson = json.parseToJsonElement(response.body.string()).jsonObject
            bodyJson["data"]?.jsonArray ?: error("No data in response")
        }
        val items = parseImageGenerationItems(data)

        ImageGenerationResult(items = items)
    }

    private suspend fun parseImageGenerationItems(data: JsonArray): List<ImageGenerationItem> {
        return data.map { imageJson ->
            val imageObj = imageJson.jsonObject
            val b64Json = imageObj["b64_json"]?.jsonPrimitive?.contentOrNull

            if (b64Json != null) {
                ImageGenerationItem(
                    data = b64Json,
                    mimeType = "image/png"
                )
            } else {
                val url = imageObj["url"]?.jsonPrimitive?.contentOrNull
                    ?: error("No b64_json or url in response")
                downloadImageAsBase64(url)
            }
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun downloadImageAsBase64(url: String): ImageGenerationItem {
        val request = Request.Builder()
            .url(url)
            .get()
            .build()

        val response = client.newCall(request).await()
        if (!response.isSuccessful) {
            throw response.toHttpException()
        }

        val body = response.body
        val mimeType = body.contentType()?.toString() ?: "image/png"
        val base64 = Base64.encode(body.bytes())

        return ImageGenerationItem(
            data = base64,
            mimeType = mimeType
        )
    }

    companion object {
        private val UNSUPPORTED_IMAGE_EDIT_STATUSES = setOf(404, 405, 415, 501)
        private val UNSUPPORTED_IMAGE_EDIT_CODES = setOf("model_not_supported", "model_not_found", "unsupported_model")
    }
}
