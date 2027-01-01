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
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.ClassDiscriminatorMode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.android.DiagnosticEventKind
import me.rerere.common.android.DiagnosticField
import me.rerere.common.android.DiagnosticLogStore
import me.rerere.common.android.DiagnosticValue
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.ToolExecutionException
import me.rerere.rikkahub.data.ai.mcp.transport.StreamableHttpError
import me.rerere.rikkahub.data.ai.mcp.transport.SseClientTransport
import me.rerere.rikkahub.data.ai.mcp.transport.StreamableHttpClientTransport
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.saveUploadFromBytes
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.ai.util.safeFailureDiagnostic
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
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

data class McpToolCallResult(val parts: List<UIMessagePart>, val meta: JsonObject?)

// Only successful tool responses reach the inference worker. Never infer an acknowledgement from text.
internal fun McpToolCallResult.endsCinemaTurn(toolName: String): Boolean =
    toolName == "cinema_post_message" &&
        (meta?.get("open-watch-cinema/endTurn") as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true

sealed interface McpRefreshResult {
    data class Success(
        val totalTools: Int,
        val addedCount: Int,
        val removedCount: Int,
        val reconnected: Boolean,
    ) : McpRefreshResult

    data class Failure(val message: String) : McpRefreshResult
}

private fun Throwable.isMcpTransportFailure(): Boolean =
    generateSequence(this) { it.cause }.take(8).any { it is IOException || it is StreamableHttpError }

// Only a failed tools/list request warrants reconnecting. A local settings write can also throw IOException.
private class McpToolListTransportFailure(cause: Throwable) : Exception(cause)

internal suspend fun syncMcpTools(
    config: McpServerConfig,
    listTools: suspend () -> List<Tool>,
    persist: suspend ((McpServerConfig) -> McpServerConfig) -> Unit,
) {
    val serverTools = try {
        mcpRequest(block = listTools)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        if (error.isMcpTransportFailure()) throw McpToolListTransportFailure(error)
        throw error
    }
    persist { server ->
        if (!server.sameEndpoint(config)) return@persist server
        val previous = server.commonOptions.tools.associateBy { it.name }
        val tools = serverTools.distinctBy { it.name }.map { tool ->
            val (schema, validation) = tool.inputSchema.toSchemas()
            (previous[tool.name] ?: McpTool(name = tool.name)).copy(
                description = tool.description,
                inputSchema = schema,
                validationSchema = validation,
                pollTool = isMcpPollTool(tool.name, tool.meta),
                reusableRead = tool.supportsReadReuse(),
            )
        }
        server.clone(commonOptions = server.commonOptions.copy(tools = tools))
    }
}

internal fun Settings.permitsBackgroundTool(owner: Uuid, server: Uuid, name: String, polling: Boolean): Boolean {
    val assistant = assistants.find { it.id == owner } ?: return false
    return availableMcpTools(this, assistant).any { (id, tool) ->
        id == server && tool.name == name && !tool.needsApproval && (!polling || tool.pollTool)
    }
}

// An explicit generic false must win even if a bridge still sends the old true flag.
internal class McpPollingMeta(private val meta: JsonObject?) {
    private fun value(key: String, legacy: String = key) =
        (meta?.get(key) ?: meta?.get("open-watch-cinema/$legacy")) as? JsonPrimitive
    private fun JsonPrimitive?.label() = this?.contentOrNull?.trim()?.ifEmpty { null }

    val pollTool get() = value("pollTool")?.takeUnless { it.isString }?.booleanOrNull
    val hasMaterial get() = value("hasMaterial", "bridgeHasMaterial")?.booleanOrNull
    val pollIntervalSec get() = value("pollIntervalSec")?.longOrNull
    val minInferenceIntervalSec get() = value("minInferenceIntervalSec")?.longOrNull
    val sessionEnded get() = listOf("", "open-watch-cinema/").any { prefix ->
        fun flag(key: String) = (meta?.get(prefix + key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
        flag("sessionEnded") == true || flag("roomActive") == false || flag("sessionActive") == false
    }
    val hasUrgentMessage get() = listOf("", "open-watch-cinema/").any { prefix ->
        fun flag(key: String) = (meta?.get(prefix + key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
        val priority = (meta?.get(prefix + "priority") as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
        flag("hasUserMessage") == true || flag("urgent") == true ||
            (prefix.isNotEmpty() && flag("hasUserDanmaku") == true) ||
            priority.equals("high", ignoreCase = true)
    }
    val urgentTexts: List<String> get() {
        val array = listOf(
            "userMessages",
            "urgentTexts",
            "open-watch-cinema/userDanmaku",
            "open-watch-cinema/userMessages",
        ).firstNotNullOfOrNull { key -> meta?.get(key) as? JsonArray } ?: return emptyList()
        return array.mapNotNull { element ->
            (element as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
        }
    }
    val sessionId get() = value("sessionId").label()
    val sessionTitle get() = value("sessionTitle").label()
        ?: (meta?.get("open-watch-cinema/movieTitle") as? JsonPrimitive).label()
    val format get() = when {
        meta == null -> null
        meta.keys.any { it in genericKeys } -> "generic"
        meta.keys.any { it.startsWith("open-watch-cinema/") } -> "legacy_cinema"
        else -> null
    }

    private companion object {
        val genericKeys = setOf("pollTool", "hasMaterial", "pollIntervalSec",
            "minInferenceIntervalSec", "sessionId", "sessionTitle", "sessionEnded", "roomActive", "sessionActive",
            "hasUserMessage", "urgent", "priority", "userMessages", "urgentTexts")
    }
}

// readOnlyHint alone also covers live feeds. Only reuse closed, repeatable snapshots.
internal fun Tool.supportsReadReuse(): Boolean {
    val hints = annotations ?: return false
    if (hints.readOnlyHint != true || hints.idempotentHint != true ||
        hints.openWorldHint != false || hints.destructiveHint == true || isMcpPollTool(name, meta)) return false
    val stable = meta?.get("rikka/stableRead")
    if (stable != null) return stable == JsonPrimitive(true)
    val pathKey = when (name) {
        "read_file", "read_text_file", "list_directory", "list_directory_with_sizes",
        "directory_tree", "get_file_info", "search_files" -> "path"
        "read_multiple_files" -> "paths"
        else -> return false
    }
    return pathKey in inputSchema.required.orEmpty() && inputSchema.properties?.containsKey(pathKey) == true
}

internal fun isMcpPollTool(name: String, meta: JsonObject?): Boolean =
    McpPollingMeta(meta).pollTool ?: (name == "open_watch_cinema_tick")

internal suspend fun CallToolResult.toMcpToolCallResult(
    temporaryImages: Boolean,
    polling: Boolean = false,
    saveImage: suspend (ImageContent) -> UIMessagePart.Image,
): McpToolCallResult {
    if (polling && McpPollingMeta(meta).run { sessionEnded || (hasMaterial == false && !hasUrgentMessage && urgentTexts.isEmpty()) }) {
        return McpToolCallResult(emptyList(), meta)
    }
    if (isError == true) throw ToolExecutionException("remote_tool", "mcp_tool_reported_failure")
    val parts = content.map {
        when (it) {
            is TextContent -> UIMessagePart.Text(it.text)
            is ImageContent -> if (temporaryImages) {
                UIMessagePart.Image(url = "data:${it.mimeType};base64,${it.data}")
            } else saveImage(it)
            else -> UIMessagePart.Text(JsonInstant.encodeToString(it))
        }
    }
    return McpToolCallResult(parts, meta)
}

// Changes to the synchronized tool list should never restart its own transport.
private fun McpServerConfig.sameEndpoint(other: McpServerConfig): Boolean =
    id == other.id && commonOptions.enable == other.commonOptions.enable &&
        commonOptions.headers == other.commonOptions.headers && clone(commonOptions = other.commonOptions) == other

/**
 * One lock per server coordinates transport callbacks, settings changes and calls.
 * Connection setup and tool discovery are serialized. A tool call is never replayed after a failure.
 */
internal class McpConnection<C : Any>(
    private val scope: CoroutineScope,
    private val config: () -> McpServerConfig?,
    private val keepAlive: () -> Boolean,
    private val connected: (C) -> Boolean,
    private val open: suspend (McpServerConfig, (C) -> Unit) -> C,
    private val close: suspend (C) -> Unit,
    private val emitStatus: (McpStatus) -> Unit,
    private val event: (String, Int, Throwable?) -> Unit,
    private val waitBeforeRetry: suspend (Long) -> Unit = { delay(it) },
) {
    private val mutex = Mutex()
    private var endpoint: McpServerConfig? = null
    private var retry: Job? = null
    private var failures = 0
    @Volatile
    var client: C? = null
        private set

    // Pollers can distinguish a new connection without retaining the old client.
    @Volatile
    var connectionToken = Any()
        private set

    suspend fun reconcile(force: Boolean = false) = mutex.withLock {
        val current = config()
        if (current == null) {
            clear()
        } else if (force || endpoint?.sameEndpoint(current) != true) {
            clear()
            attempt(current, 0)
        } else if (keepAlive() && client == null && retry == null) {
            schedule()
        } else if (!keepAlive() && failures >= MAX_RECONNECT_ATTEMPTS && retry != null) {
            retry?.cancel()
            retry = null
            emitStatus(McpStatus.Error("连接断开，已达最大重连次数"))
        }
        Unit
    }

    suspend fun refresh(sync: suspend (McpServerConfig, C) -> Unit) = mutex.withLock {
        val current = config() ?: return@withLock clear()
        val live = client
        if (live == null || endpoint?.sameEndpoint(current) != true || !connected(live)) {
            clear()
            attempt(current, 0)
        } else {
            try {
                sync(current, live)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                clear()
                endpoint = current
                if (keepAlive()) schedule() else emitStatus(McpStatus.Error(error.mcpConnectionMessage()))
            }
        }
        Unit
    }

    suspend fun disconnect() = mutex.withLock { clear() }

    suspend fun refreshServer(
        readServer: suspend () -> McpServerConfig?,
        sync: suspend (McpServerConfig, C) -> Unit,
    ): McpRefreshResult = mutex.withLock {
        val changed = McpRefreshResult.Failure("服务器配置已更改，请重新刷新。")
        try {
            val current = readServer()?.takeIf { it.commonOptions.enable }
                ?: return@withLock McpRefreshResult.Failure("服务器未启用或已移除。")
            val live = client
            val reconnect = if (live == null || endpoint?.sameEndpoint(current) != true || !connected(live)) {
                true
            } else {
                try {
                    sync(current, live)
                    false
                } catch (_: McpToolListTransportFailure) {
                    true
                }
            }
            if (reconnect) {
                clear()
                // Closing the previous transport can suspend while the endpoint is changed or disabled.
                if (readServer()?.sameEndpoint(current) != true) return@withLock changed
                currentCoroutineContext().ensureActive()
                if (attempt(current, 0, propagateFailure = true) == null) return@withLock changed
            }
            val updated = readServer()?.takeIf { it.sameEndpoint(current) } ?: return@withLock changed
            val before = current.commonOptions.tools.mapTo(mutableSetOf()) { it.name }
            val after = updated.commonOptions.tools.mapTo(mutableSetOf()) { it.name }
            McpRefreshResult.Success(after.size, (after - before).size, (before - after).size, reconnect)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            McpRefreshResult.Failure(error.mcpConnectionMessage())
        }
    }

    private suspend fun clear() {
        retry?.cancel()
        retry = null
        failures = 0
        endpoint = null
        val previous = client
        client = null
        emitStatus(McpStatus.Idle)
        previous?.let { close(it) }
    }

    suspend fun requireClient(): C = mutex.withLock {
        val current = config() ?: throw ToolExecutionException("connection", "mcp_client_unavailable")
        if (endpoint?.sameEndpoint(current) == true) {
            client?.takeIf(connected)?.let { return@withLock it }
        }
        val number = failures + 1
        retry?.cancel()
        retry = null
        val previous = client
        client = null
        previous?.let { close(it) }
        attempt(current, number) ?: throw ToolExecutionException("connection", "mcp_client_unavailable")
    }

    suspend fun <T> call(
        authorized: suspend () -> Boolean,
        send: suspend (C) -> T,
    ): T {
        val active = requireClient()
        // A reconnect can suspend while the user revokes a tool or changes its server.
        if (!authorized() || active !== client || !connected(active) ||
            config()?.let { endpoint?.sameEndpoint(it) } != true
        ) throw ToolExecutionException("resolution", "mcp_tool_unavailable")
        currentCoroutineContext().ensureActive()
        return try {
            send(active)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // JSON-only transports can fail a POST without notifying their listener.
            // Invalidate this instance synchronously. Never replay a possibly committed tool call.
            if (error.isMcpTransportFailure()) {
                invalidate(active)
            }
            throw error
        }
    }

    private fun lost(source: C) {
        scope.launch { invalidate(source) }
    }

    private suspend fun invalidate(source: C) = mutex.withLock {
        // Closing an old transport can notify us after its replacement has connected.
        if (source !== client) return@withLock
        client = null
        if (config() != null) schedule() else emitStatus(McpStatus.Idle)
        close(source)
    }

    private suspend fun attempt(current: McpServerConfig, number: Int, propagateFailure: Boolean = false): C? {
        endpoint = current
        emitStatus(McpStatus.Connecting)
        if (number > 0) event("reconnect_attempt", number, null)
        return try {
            val fresh = open(current, ::lost)
            if (config()?.sameEndpoint(current) != true) {
                close(fresh)
                endpoint = null
                emitStatus(McpStatus.Idle)
                return null
            }
            connectionToken = Any()
            client = fresh
            failures = 0
            emitStatus(McpStatus.Connected)
            if (number > 0) event("reconnect_ok", number, null)
            fresh
        } catch (error: Exception) {
            failures = number
            if (number > 0) event("reconnect_failed", number, error)
            if (config()?.sameEndpoint(current) == true && (keepAlive() || number > 0)) {
                schedule()
            } else {
                emitStatus(McpStatus.Error(error.mcpConnectionMessage()))
            }
            if (error is CancellationException || propagateFailure) throw error
            null
        }
    }

    private fun schedule() {
        val number = failures + 1
        if (number > MAX_RECONNECT_ATTEMPTS && !keepAlive()) {
            emitStatus(McpStatus.Error("连接断开，已达最大重连次数"))
            return
        }
        val limit = if (keepAlive()) Int.MAX_VALUE else MAX_RECONNECT_ATTEMPTS
        emitStatus(McpStatus.Reconnecting(number, limit))
        retry = scope.launch {
            val backoff = BASE_RECONNECT_DELAY_MS * (1L shl (number - 1).coerceAtMost(10))
            waitBeforeRetry(backoff.coerceAtMost(MAX_RECONNECT_DELAY_MS))
            mutex.withLock {
                if (retry !== coroutineContext[Job]) return@withLock
                retry = null
                val current = config()
                if (current == null || endpoint?.sameEndpoint(current) != true) {
                    clear()
                } else if (number > MAX_RECONNECT_ATTEMPTS && !keepAlive()) {
                    emitStatus(McpStatus.Error("连接断开，已达最大重连次数"))
                } else {
                    attempt(current, number)
                }
            }
        }
    }
}

internal fun buildMcpHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(20, TimeUnit.SECONDS)
    // SSE streams may have no events for hours. Bound individual requests separately.
    .readTimeout(0, TimeUnit.MILLISECONDS)
    .writeTimeout(120, TimeUnit.SECONDS)
    .followSslRedirects(true)
    .followRedirects(true)
    .build()

// The transport can suspend before the SDK starts waiting for a response.
// Only our own deadline becomes an I/O failure. Caller cancellation must propagate.
internal suspend fun <T : Any> mcpRequest(timeoutMillis: Long = 300_000L, block: suspend () -> T): T =
    withTimeoutOrNull(timeoutMillis) { block() } ?: throw SocketTimeoutException("MCP request timed out")

data class McpWindowActivation(val conversationId: Uuid, val sequence: Long)

internal class McpActivity {
    private val tokens = MutableStateFlow<Map<Uuid, Any>>(emptyMap())
    private val sequence = AtomicLong()
    private val manual = MutableStateFlow<Map<Uuid, McpWindowActivation>>(emptyMap())
    val connectionTokens = tokens.asStateFlow()
    val manualToolActivity = manual.asStateFlow()

    // A fast reconnect can leave status collectors seeing Connected twice as one value.
    fun statusChanged(id: Uuid, status: McpStatus, token: () -> Any) {
        tokens.update { if (status == McpStatus.Connected) it + (id to token()) else it - id }
    }

    fun clearManualActivation(serverId: Uuid, expectedSequence: Long) {
        manual.update { current ->
            if (current[serverId]?.sequence == expectedSequence) current - serverId else current
        }
    }

    suspend fun finishCall(
        id: Uuid,
        result: CallToolResult,
        temporaryImages: Boolean,
        polling: Boolean,
        activationConversationId: Uuid? = null,
        saveImage: suspend (ImageContent) -> UIMessagePart.Image,
    ): McpToolCallResult {
        val converted = result.toMcpToolCallResult(temporaryImages, polling, saveImage)
        if (!polling && activationConversationId != null) {
            currentCoroutineContext().ensureActive()
            manual.update { previous ->
                // Never reuse a sequence after unbinding: an old loop can still be closing its card.
                previous + (id to McpWindowActivation(activationConversationId, sequence.incrementAndGet()))
            }
        }
        return converted
    }
}

class McpManager(
    private val settingsStore: SettingsStore,
    private val appScope: AppScope,
    private val filesManager: FilesManager,
) {
    private val httpClientProvider = McpHttpClientProvider {
        HttpClient(OkHttp) {
            engine {
                preconfigured = buildMcpHttpClient()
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

    private val connections = ConcurrentHashMap<Uuid, McpConnection<Client>>()
    @Volatile private var keepAliveServers = emptySet<Uuid>()
    val syncingStatus = MutableStateFlow<Map<Uuid, McpStatus>>(emptyMap())
    private val activity = McpActivity()
    val connectionTokens: StateFlow<Map<Uuid, Any>> = activity.connectionTokens
    val manualToolActivity: StateFlow<Map<Uuid, McpWindowActivation>> = activity.manualToolActivity

    fun clearManualActivation(serverId: Uuid, expectedSequence: Long) =
        activity.clearManualActivation(serverId, expectedSequence)

    private fun enabled(id: Uuid): McpServerConfig? =
        settingsStore.settingsFlow.value.mcpServers.find { it.id == id && it.commonOptions.enable }

    private fun connection(id: Uuid): McpConnection<Client> = connections.getOrPut(id) {
        McpConnection(
            scope = appScope,
            config = { enabled(id) },
            keepAlive = { id in keepAliveServers },
            connected = { it.transport != null && syncingStatus.value[id] == McpStatus.Connected },
            open = ::open,
            close = ::close,
            emitStatus = { status ->
                syncingStatus.update { if (status == McpStatus.Idle) it - id else it + (id to status) }
                activity.statusChanged(id, status) { connectionToken(id) }
            },
            event = ::recordMcpReconnect,
        )
    }

    internal fun connectionToken(id: Uuid): Any = connection(id).connectionToken

    fun setKeepAliveServers(serverIds: Set<Uuid>) {
        val changed = (serverIds - keepAliveServers) + (keepAliveServers - serverIds)
        keepAliveServers = serverIds.toSet()
        changed.forEach { id -> appScope.launch { connection(id).reconcile() } }
    }

    init {
        appScope.launch {
            settingsStore.settingsFlow
                .map { it.mcpServers }
                .distinctUntilChanged()
                .collect { configs ->
                    val enabledIds = configs.filter { it.commonOptions.enable }.map { it.id }
                    (connections.keys.toSet() + enabledIds).forEach { id ->
                        appScope.launch { connection(id).reconcile() }
                    }
                }
        }
    }

    fun getClient(config: McpServerConfig): Client? = connections[config.id]?.client

    fun getAllAvailableTools(settings: Settings, assistant: Assistant): List<Pair<Uuid, McpTool>> =
        availableMcpTools(settings, assistant)

    suspend fun callTool(
        serverId: Uuid,
        toolName: String,
        args: JsonObject,
        suppressContentLogs: Boolean = false,
        activationConversationId: Uuid? = null,
    ): List<UIMessagePart> = callToolWithMeta(
        serverId, toolName, args, suppressContentLogs, activationConversationId = activationConversationId,
    ).parts

    suspend fun callToolWithMeta(
        serverId: Uuid,
        toolName: String,
        args: JsonObject,
        suppressContentLogs: Boolean = false,
        temporaryImages: Boolean = false,
        polling: Boolean = false,
        backgroundAssistantId: Uuid? = null,
        activationConversationId: Uuid? = null,
        beforeSend: () -> Unit = {},
        sessionActive: (Settings) -> Boolean = { true },
    ): McpToolCallResult {
        val result = connection(serverId).call(authorized = {
            if (backgroundAssistantId == null) !polling else {
                val latest = settingsStore.cleanupSnapshot()
                sessionActive(latest) && latest.permitsBackgroundTool(backgroundAssistantId, serverId, toolName, polling)
            }
        }) { client ->
            if (!suppressContentLogs) Log.i(TAG, "callTool: $toolName")
            mcpRequest {
                beforeSend()
                client.callTool(
                    request = CallToolRequest(params = CallToolRequestParams(name = toolName, arguments = args)),
                    options = RequestOptions(timeout = 300.seconds),
                )
            }
        }
        return activity.finishCall(
            serverId, result, temporaryImages, polling,
            activationConversationId = if (backgroundAssistantId == null) activationConversationId else null,
            saveImage = ::convertImageContentToFilePart,
        )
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

    private suspend fun close(client: Client) = withContext(NonCancellable + Dispatchers.IO) {
        runCatching { withTimeoutOrNull(3_000L) { client.close() } }
            .onFailure { Log.w(TAG, "close client failed ${it.mcpConnectionDiagnostic()}") }
        Unit
    }

    private suspend fun open(config: McpServerConfig, lost: (Client) -> Unit): Client {
        val client = Client(clientInfo = Implementation(name = config.commonOptions.name, version = "1.0"))
        try {
            withContext(Dispatchers.IO) {
                val transport = getTransport(config)
                transport.onClose { lost(client) }
                transport.onError { lost(client) }
                mcpRequest { client.connect(transport) }
                sync(config, client)
            }
            return client
        } catch (e: Exception) {
            close(client)
            throw e
        }
    }

    private suspend fun sync(config: McpServerConfig, client: Client) {
        syncMcpTools(config, listTools = { client.listTools()?.tools.orEmpty() }) { update ->
            settingsStore.update { old -> old.copy(mcpServers = old.mcpServers.map(update)) }
        }
    }

    suspend fun syncAll() = withContext(Dispatchers.IO) {
        settingsStore.settingsFlow.value.mcpServers.filter { it.commonOptions.enable }
            .forEach { connection(it.id).refresh(::sync) }
    }

    /** Refreshes one enabled server, reconnecting at most once for discovery. Caller cancellation propagates. */
    suspend fun refreshServer(serverId: Uuid): McpRefreshResult = withContext(Dispatchers.IO) {
        val result = connection(serverId).refreshServer(
            // The observable settings flow may still contain the previous catalog immediately after a write.
            readServer = { settingsStore.withCurrentSettings { it.mcpServers }.find { it.id == serverId } },
            sync = ::sync,
        )
        DiagnosticLogStore.record(DiagnosticEventKind.MCP_RECONNECT, buildMap {
            put(DiagnosticField.STAGE, DiagnosticValue.EnumValue("manual_refresh"))
            if (result is McpRefreshResult.Success) {
                put(DiagnosticField.RESULT, DiagnosticValue.EnumValue("success"))
                put(DiagnosticField.MCP_TOOL_COUNT, DiagnosticValue.NumberValue(result.totalTools.toLong()))
            } else {
                put(DiagnosticField.RESULT, DiagnosticValue.EnumValue("failure"))
            }
        })
        result
    }

    suspend fun addClient(config: McpServerConfig) = connection(config.id).reconcile(force = true)

    suspend fun removeClient(config: McpServerConfig) = connection(config.id).disconnect()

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
