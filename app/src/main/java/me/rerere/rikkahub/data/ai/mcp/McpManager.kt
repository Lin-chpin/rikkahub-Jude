package me.rerere.rikkahub.data.ai.mcp

import android.util.Log
import androidx.core.net.toUri
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.sse.SSE
import io.ktor.serialization.kotlinx.json.json
import io.ktor.util.StringValues
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.shared.AbstractTransport
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.SerializationException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.ClassDiscriminatorMode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.ToolExecutionException
import me.rerere.rikkahub.data.ai.mcp.transport.StreamableHttpError
import me.rerere.rikkahub.data.ai.mcp.transport.SseClientTransport
import me.rerere.rikkahub.data.ai.mcp.transport.StreamableHttpClientTransport
import me.rerere.rikkahub.data.ai.tools.ToolSearchIndex
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.saveUploadFromBytes
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.checkDifferent
import me.rerere.ai.util.safeFailureDiagnostic
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.io.encoding.Base64
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

private const val TAG = "McpManager"
private const val MAX_RECONNECT_ATTEMPTS = 5
private const val BASE_RECONNECT_DELAY_MS = 1000L
private const val MAX_RECONNECT_DELAY_MS = 30000L

internal fun Throwable.mcpConnectionMessage(): String {
    val causes = generateSequence(this as Throwable?) { it.cause }.take(8).toList()
    val transportError = causes.filterIsInstance<StreamableHttpError>().firstOrNull()
    if (transportError?.responseFormatInvalid == true || causes.any { it is SerializationException }) {
        return "MCP 服务响应解析失败。"
    }
    transportError?.code?.takeIf { it > 0 }?.let { status ->
        return when (status) {
            400 -> "MCP 服务拒绝了请求（HTTP 400）。"
            401 -> "MCP 服务身份验证失败（HTTP 401）。"
            402 -> "MCP 服务要求检查账户付款状态或额度（HTTP 402）。"
            403 -> "MCP 服务拒绝访问（HTTP 403）。"
            404 -> "MCP 服务地址或请求资源未找到（HTTP 404）。"
            408 -> "MCP 服务报告请求超时（HTTP 408）。"
            413 -> "MCP 请求过大（HTTP 413）。"
            429 -> "MCP 服务限制了请求频率（HTTP 429）。"
            in 500..599 -> "MCP 服务返回 HTTP $status 错误。"
            else -> "MCP 服务返回 HTTP $status，具体原因无法确认。"
        }
    }
    if (transportError != null) return "MCP 服务报告连接或请求失败，具体原因无法确认。"
    if (causes.any { it is SocketTimeoutException }) return "连接 MCP 服务超时。"
    if (causes.any { it is UnknownHostException }) return "无法解析 MCP 服务域名，请检查地址和网络。"
    if (causes.any { it is SSLException }) return "无法建立 MCP 服务安全连接。"
    if (causes.any { it is ConnectException || it is NoRouteToHostException }) {
        return "无法连接 MCP 服务，请检查地址和网络。"
    }
    if (causes.any { it is SocketException }) return "MCP 服务连接中断，具体阶段无法确认。"
    if (causes.any { it is IOException }) return "MCP 连接传输失败，具体原因无法确认。"
    return "MCP 连接或初始化失败，具体原因无法确认。"
}

private fun Throwable.mcpConnectionDiagnostic(): String {
    val causes = generateSequence(this as Throwable?) { it.cause }.take(8).toList()
    val status = causes.filterIsInstance<StreamableHttpError>().firstNotNullOfOrNull { it.code }
    return safeFailureDiagnostic() + status?.let { " http_status=$it" }.orEmpty()
}

class McpManager(
    private val settingsStore: SettingsStore,
    private val appScope: AppScope,
    private val filesManager: FilesManager,
    private val toolSearchIndex: ToolSearchIndex,
) {
    private val httpClientProvider = McpHttpClientProvider {
        val okHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.MINUTES)
            .writeTimeout(120, TimeUnit.SECONDS)
            .followSslRedirects(true)
            .followRedirects(true)
            .build()

        HttpClient(OkHttp) {
            engine {
                preconfigured = okHttpClient
            }
            install(ContentNegotiation) {
                json(Json {
                    prettyPrint = true
                    isLenient = true
                })
            }
            install(SSE)
        }
    }

    private val clients: MutableMap<McpServerConfig, Client> = mutableMapOf()
    private val reconnectJobs: MutableMap<Uuid, Job> = mutableMapOf()
    private val reconnectAttempts: MutableMap<Uuid, Int> = mutableMapOf()
    val syncingStatus = MutableStateFlow<Map<Uuid, McpStatus>>(mapOf())

    init {
        appScope.launch {
            settingsStore.settingsFlow
                .map { settings -> settings.mcpServers }
                .distinctUntilChanged()
                .collect { mcpServerConfigs ->
                    runCatching { toolSearchIndex.rebuild { settingsStore.settingsFlow.value.mcpServers } }
                        .onFailure { Log.w(TAG, "tool index rebuild failed", it) }
                    runCatching {
                        val newConfigs = mcpServerConfigs.filter { it.commonOptions.enable }
                        val currentConfigs = clients.keys.toList()
                        val (toAdd, toRemove) = currentConfigs.checkDifferent(
                            other = newConfigs,
                            eq = { a, b -> a.id == b.id }
                        )
                        Log.i(TAG, "update configs: add=${toAdd.size} remove=${toRemove.size}")
                        toAdd.forEach { cfg ->
                            appScope.launch {
                                runCatching { addClient(cfg) }
                                    .onFailure { Log.w(TAG, "addClient failed serverId=${cfg.id} ${it.mcpConnectionDiagnostic()}") }
                            }
                        }
                        toRemove.forEach { cfg ->
                            appScope.launch { removeClient(cfg) }
                        }
                    }.onFailure {
                        Log.w(TAG, "update configs failed ${it.mcpConnectionDiagnostic()}")
                    }
                }
        }
    }

    fun getClient(config: McpServerConfig): Client? {
        return clients.entries.find { it.key.id == config.id }?.value
    }

    fun getAllAvailableTools(settings: Settings, assistant: Assistant): List<Pair<Uuid, McpTool>> =
        availableMcpTools(settings, assistant)

    suspend fun callTool(
        serverId: Uuid,
        toolName: String,
        args: JsonObject,
        suppressContentLogs: Boolean = false,
    ): List<UIMessagePart> {
        val entry = clients.entries.find { it.key.id == serverId }
        val client = entry?.value
            ?: throw ToolExecutionException("connection", "mcp_client_unavailable")
        val config = entry.key
        if (!suppressContentLogs) Log.i(TAG, "callTool: $toolName (server: ${config.commonOptions.name})")

        if (client.transport == null) client.connect(getTransport(config))
        val result = client.callTool(
            request = CallToolRequest(
                params = CallToolRequestParams(
                    name = toolName,
                    arguments = args,
                ),
            ),
            options = RequestOptions(timeout = 120.seconds),
        )
        if (result.isError == true) {
            val contentTypes = result.content
                .groupingBy { it::class.simpleName ?: "Unknown" }
                .eachCount()
                .toSortedMap()
                .entries
                .joinToString(",") { (type, count) -> "$type:$count" }
            Log.w(
                TAG,
                "MCP tool reported failure serverId=$serverId tool=$toolName " +
                    "contentBlockCount=${result.content.size} contentBlockTypes=$contentTypes",
            )
            throw ToolExecutionException("remote_tool", "mcp_tool_reported_failure")
        }
        return result.content.map {
            when(it) {
                is TextContent -> UIMessagePart.Text(it.text)
                is ImageContent -> convertImageContentToFilePart(it)
                else -> UIMessagePart.Text(JsonInstant.encodeToString(it))
            }
        }
    }

    private suspend fun convertImageContentToFilePart(image: ImageContent): UIMessagePart.Image {
        val bytes = Base64.decode(image.data)
        val ext = android.webkit.MimeTypeMap.getSingleton()
            .getExtensionFromMimeType(image.mimeType) ?: "bin"
        val entity = filesManager.saveUploadFromBytes(
            bytes = bytes,
            displayName = "mcp_image.$ext",
            mimeType = image.mimeType,
        )
        val uri = filesManager.getFile(entity).toUri()
        Log.i(TAG, "convertImageContentToFilePart: saved mcp image to $uri")
        return UIMessagePart.Image(url = uri.toString())
    }

    private suspend fun getTransport(config: McpServerConfig): AbstractTransport =
        httpClientProvider.withClient { httpClient ->
            when (config) {
                is McpServerConfig.SseTransportServer -> {
                    SseClientTransport(
                        urlString = config.url,
                        client = httpClient,
                        requestBuilder = {
                            headers.appendAll(StringValues.build {
                                config.commonOptions.headers.forEach {
                                    append(it.first, it.second)
                                }
                            })
                        },
                    )
                }

                is McpServerConfig.StreamableHTTPServer -> {
                    StreamableHttpClientTransport(
                        url = config.url,
                        client = httpClient,
                        requestBuilder = {
                            headers.appendAll(StringValues.build {
                                config.commonOptions.headers.forEach {
                                    append(it.first, it.second)
                                }
                            })
                        }
                    )
                }
            }
        }

    suspend fun addClient(config: McpServerConfig) = withContext(Dispatchers.IO) {
        removeClient(config) // Remove first
        cancelReconnect(config.id)
        reconnectAttempts[config.id] = 0

        val transport = getTransport(config)
        val client = Client(
            clientInfo = Implementation(
                name = config.commonOptions.name,
                version = "1.0",
            )
        )

        // 注册 transport 回调以支持自动重连
        transport.onClose {
            Log.i(TAG, "Transport closed for ${config.commonOptions.name}")
            val currentStatus = syncingStatus.value[config.id]
            // 只有在已连接状态下才触发重连，避免正常关闭时重连
            if (currentStatus == McpStatus.Connected) {
                scheduleReconnect(config)
            }
        }

        transport.onError { error ->
            Log.e(TAG, "Transport error for ${config.id}: ${error.javaClass.simpleName}")
            val currentStatus = syncingStatus.value[config.id]
            // 只有在已连接状态下才触发重连
            if (currentStatus == McpStatus.Connected) {
                scheduleReconnect(config)
            }
        }

        clients[config] = client
        runCatching {
            setStatus(config = config, status = McpStatus.Connecting)
            client.connect(transport)
            sync(config)
            setStatus(config = config, status = McpStatus.Connected)
            reconnectAttempts[config.id] = 0 // 重置重连计数
            Log.i(TAG, "addClient: connected ${config.commonOptions.name}")
        }.onFailure {
            Log.w(TAG, "addClient failed serverId=${config.id} ${it.mcpConnectionDiagnostic()}")
            setStatus(config = config, status = McpStatus.Error(it.mcpConnectionMessage()))
        }
    }

    private suspend fun sync(config: McpServerConfig) {
        val client = clients[config] ?: return

        setStatus(config = config, status = McpStatus.Connecting)

        // Update tools
        if (client.transport == null) {
            client.connect(getTransport(config))
        }
        val serverTools = client.listTools()?.tools ?: emptyList()
        Log.i(TAG, "sync: ${serverTools.size} tools")
        settingsStore.update { old ->
            old.copy(
                mcpServers = old.mcpServers.map { serverConfig ->
                    if (serverConfig.id != config.id) return@map serverConfig
                    val common = serverConfig.commonOptions
                    val tools = common.tools.toMutableList()

                    // 基于server对比
                    serverTools.forEach { serverTool ->
                        val tool = tools.find { it.name == serverTool.name }
                        if (tool == null) {
                            val (inputSchema, validationSchema) = serverTool.inputSchema.toSchemas()
                            tools.add(
                                McpTool(
                                    name = serverTool.name,
                                    description = serverTool.description,
                                    enable = true,
                                    inputSchema = inputSchema,
                                    validationSchema = validationSchema,
                                )
                            )
                        } else {
                            val index = tools.indexOf(tool)
                            val (inputSchema, validationSchema) = serverTool.inputSchema.toSchemas()
                            tools[index] = tool.copy(
                                description = serverTool.description,
                                inputSchema = inputSchema,
                                validationSchema = validationSchema,
                            )
                        }
                    }

                    // 删除不在server内的
                    tools.removeIf { tool -> serverTools.none { it.name == tool.name } }

                    // 更新clients
                    clients.remove(config)
                    clients.put(
                        config.clone(
                            commonOptions = common.copy(
                                tools = tools
                            )
                        ), client
                    )

                    // 返回新的serverConfig，更新到settings store
                    serverConfig.clone(
                        commonOptions = common.copy(
                            tools = tools
                        )
                    )
                }
            )
        }

        toolSearchIndex.rebuild { settingsStore.settingsFlow.value.mcpServers }
        setStatus(config = config, status = McpStatus.Connected)
    }

    suspend fun syncAll() = withContext(Dispatchers.IO) {
        clients.keys.toList().forEach { config ->
            runCatching {
                sync(config)
            }.onFailure {
                Log.w(TAG, "sync failed serverId=${config.id} ${it.mcpConnectionDiagnostic()}")
                setStatus(config, McpStatus.Error(it.mcpConnectionMessage()))
            }
        }
    }

    suspend fun removeClient(config: McpServerConfig) = withContext(Dispatchers.IO) {
        cancelReconnect(config.id)
        val toRemove = clients.entries.filter { it.key.id == config.id }
        toRemove.forEach { entry ->
            runCatching {
                entry.value.close()
            }.onFailure {
                Log.w(TAG, "close client failed serverId=${entry.key.id} ${it.mcpConnectionDiagnostic()}")
            }
            clients.remove(entry.key)
            syncingStatus.emit(syncingStatus.value.toMutableMap().apply { remove(entry.key.id) })
            Log.i(TAG, "removeClient: ${entry.key.id}")
        }
        reconnectAttempts.remove(config.id)
    }

    private fun scheduleReconnect(config: McpServerConfig) {
        val configId = config.id
        val currentAttempt = (reconnectAttempts[configId] ?: 0) + 1

        if (currentAttempt > MAX_RECONNECT_ATTEMPTS) {
            Log.w(TAG, "Max reconnect attempts reached for ${config.commonOptions.name}")
            appScope.launch {
                setStatus(config, McpStatus.Error("连接断开，已达最大重连次数"))
            }
            return
        }

        reconnectAttempts[configId] = currentAttempt

        // 取消之前的重连任务
        reconnectJobs[configId]?.cancel()

        // 计算指数退避延迟
        val delayMs = calculateBackoffDelay(currentAttempt)
        Log.i(TAG, "Scheduling reconnect for ${config.commonOptions.name}, attempt $currentAttempt/$MAX_RECONNECT_ATTEMPTS, delay ${delayMs}ms")

        reconnectJobs[configId] = appScope.launch {
            try {
                setStatus(config, McpStatus.Reconnecting(currentAttempt, MAX_RECONNECT_ATTEMPTS))
                delay(delayMs)

                // 检查配置是否仍然启用
                val currentConfig = settingsStore.settingsFlow.value.mcpServers
                    .find { it.id == configId && it.commonOptions.enable }

                if (currentConfig == null) {
                    Log.i(TAG, "Config disabled or removed, cancelling reconnect for ${config.commonOptions.name}")
                    return@launch
                }

                Log.i(TAG, "Attempting reconnect for ${config.commonOptions.name}")
                reconnectClient(currentConfig)
            } catch (e: CancellationException) {
                Log.i(TAG, "Reconnect cancelled for ${config.commonOptions.name}")
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Reconnect failed for ${config.commonOptions.name}", e)
                // 继续尝试重连
                scheduleReconnect(config)
            }
        }
    }

    private fun cancelReconnect(configId: Uuid) {
        reconnectJobs[configId]?.cancel()
        reconnectJobs.remove(configId)
    }

    private fun calculateBackoffDelay(attempt: Int): Long {
        // 指数退避: baseDelay * 2^(attempt-1)，最大不超过 maxDelay
        val exponentialDelay = BASE_RECONNECT_DELAY_MS * (1L shl (attempt - 1).coerceAtMost(10))
        return exponentialDelay.coerceAtMost(MAX_RECONNECT_DELAY_MS)
    }

    private suspend fun reconnectClient(config: McpServerConfig) = withContext(Dispatchers.IO) {
        // 先关闭旧客户端
        val oldEntry = clients.entries.find { it.key.id == config.id }
        if (oldEntry != null) {
            runCatching { oldEntry.value.close() }.onFailure {
                Log.w(TAG, "close client before reconnect failed serverId=${oldEntry.key.id} ${it.mcpConnectionDiagnostic()}")
            }
            clients.remove(oldEntry.key)
        }

        val transport = getTransport(config)
        val client = Client(
            clientInfo = Implementation(
                name = config.commonOptions.name,
                version = "1.0",
            )
        )

        // 注册回调
        transport.onClose {
            Log.i(TAG, "Transport closed for ${config.commonOptions.name}")
            val currentStatus = syncingStatus.value[config.id]
            if (currentStatus == McpStatus.Connected) {
                scheduleReconnect(config)
            }
        }

        transport.onError { error ->
            Log.e(TAG, "Transport error for ${config.id}: ${error.javaClass.simpleName}")
            val currentStatus = syncingStatus.value[config.id]
            if (currentStatus == McpStatus.Connected) {
                scheduleReconnect(config)
            }
        }

        clients[config] = client
        setStatus(config, McpStatus.Connecting)
        client.connect(transport)
        sync(config)
        setStatus(config, McpStatus.Connected)
        reconnectAttempts[config.id] = 0 // 重置重连计数
        Log.i(TAG, "Reconnected successfully: ${config.commonOptions.name}")
    }

    private suspend fun setStatus(config: McpServerConfig, status: McpStatus) {
        syncingStatus.emit(syncingStatus.value.toMutableMap().apply {
            put(config.id, status)
        })
    }

    fun getStatus(config: McpServerConfig): Flow<McpStatus> {
        return syncingStatus.map { it[config.id] ?: McpStatus.Idle }
    }
}

internal val McpJson: Json by lazy {
    Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = true
        classDiscriminatorMode = ClassDiscriminatorMode.NONE
        explicitNulls = false
    }
}

internal fun ToolSchema.toSchemas(): Pair<InputSchema, JsonObject> {
    val rootSchema = buildJsonObject {
        put("type", JsonPrimitive("object"))
        put("properties", properties ?: JsonObject(emptyMap()))
        required?.let { values -> put("required", JsonArray(values.map { JsonPrimitive(it) })) }
        defs?.let { put("\$defs", it) }
    }
    val validationSchema = rootSchema.expandInternalSchemaReferences(mergeAllOf = false)
    val expandedSchema = rootSchema.expandInternalSchemaReferences()
    val inputSchema = InputSchema.Obj(
        properties = expandedSchema["properties"] as? JsonObject ?: JsonObject(emptyMap()),
        required = (expandedSchema["required"] as? JsonArray)?.mapNotNull {
            (it as? JsonPrimitive)?.contentOrNull
        },
    )
    return inputSchema to validationSchema
}
