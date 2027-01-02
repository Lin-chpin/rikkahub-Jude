package me.rerere.rikkahub.data.ai.mcp.transport

import android.util.Log
import io.ktor.client.HttpClient
import io.ktor.client.plugins.sse.ClientSSESession
import io.ktor.client.plugins.sse.SSEClientException
import io.ktor.client.plugins.sse.sseSession
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.accept
import io.ktor.client.request.delete
import io.ktor.client.request.headers
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readUTF8Line
import io.modelcontextprotocol.kotlin.sdk.shared.AbstractTransport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCNotification
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCRequest
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCResponse
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.RequestId
import me.rerere.rikkahub.data.ai.mcp.normalizeMcpJsonRpcPayload
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

private const val TAG = "StreamableHttpClientTransport"

private const val MCP_SESSION_ID_HEADER = "mcp-session-id"
private const val MCP_PROTOCOL_VERSION_HEADER = "mcp-protocol-version"
private const val MCP_RESUMPTION_TOKEN_HEADER = "Last-Event-ID"

/**
 * Error class for Streamable HTTP transport errors.
 */
public class StreamableHttpError(
    public val code: Int? = null,
    public val responseFormatInvalid: Boolean = false,
    cause: Throwable? = null,
) : Exception("MCP transport failure", cause)

/**
 * Client transport for Streamable HTTP: this implements the MCP Streamable HTTP transport specification.
 * It will connect to a server using HTTP POST for sending messages and HTTP GET with Server-Sent Events
 * for receiving messages.
 */
@OptIn(ExperimentalAtomicApi::class)
public class StreamableHttpClientTransport(
    private val client: HttpClient,
    private val url: String,
    private val reconnectionTime: Duration? = null,
    private val requestBuilder: HttpRequestBuilder.() -> Unit = {},
) : AbstractTransport() {
    public var sessionId: String? = null
        private set
    public var protocolVersion: String? = null

    private val initialized: AtomicBoolean = AtomicBoolean(false)

    @Volatile private var sseSession: ClientSSESession? = null
    private var sseJob: Job? = null

    private val scope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Default) }

    private var lastEventId: String? = null

    override suspend fun start() {
        if (!initialized.compareAndSet(expectedValue = false, newValue = true)) {
            error("StreamableHttpClientTransport already started!")
        }
        Log.d(TAG, "Client transport starting...")
    }

    /**
     * Sends a single message with optional resumption support
     */
    override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) {
        send(message, options?.resumptionToken, options?.onResumptionToken)
    }

    /**
     * Sends one or more messages with optional resumption support.
     * This is the main send method that matches the TypeScript implementation.
     */
    public suspend fun send(
        message: JSONRPCMessage,
        resumptionToken: String?,
        onResumptionToken: ((String) -> Unit)? = null,
    ) {
        check(initialized.load()) { "Transport is not started" }
        Log.d(TAG, "Client sending message via POST")

        // If we have a resumption token, reconnect the SSE stream with it
        resumptionToken?.let { token ->
            startSseSession(
                resumptionToken = token,
                onResumptionToken = onResumptionToken,
                replayMessageId = if (message is JSONRPCRequest) message.id else null,
            )
            return
        }

        val jsonBody = McpJson.encodeToString(message)
        val response = client.post(url) {
            applyCommonHeaders(this)
            headers.append(HttpHeaders.Accept, "${ContentType.Application.Json}, ${ContentType.Text.EventStream}")
            contentType(ContentType.Application.Json)
            setBody(jsonBody)
            requestBuilder()
        }

        response.headers[MCP_SESSION_ID_HEADER]?.let { sessionId = it }

        if (response.status == HttpStatusCode.Accepted) {
            if (message is JSONRPCNotification && message.method == "notifications/initialized") {
                // 异步启动 SSE 会话，不阻塞 send() 方法
                // 这与 TypeScript 实现一致，避免超时阻塞整个连接流程
                scope.launch {
                    try {
                        startSseSession(onResumptionToken = onResumptionToken)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to start SSE session: ${e.javaClass.simpleName}")
                        _onError(e)
                    }
                }
            }
            return
        }

        if (!response.status.isSuccess()) {
            response.bodyAsText()
            val error = StreamableHttpError(response.status.value)
            _onError(error)
            throw error
        }

        when (response.contentType()?.withoutParameters()) {
            ContentType.Application.Json -> response.bodyAsText().takeIf { it.isNotEmpty() }?.let { json ->
                runCatching { McpJson.decodeFromString<JSONRPCMessage>(normalizeMcpJsonRpcPayload(json)) }
                    .onSuccess { _onMessage(it) }
                    .onFailure {
                        _onError(it)
                        throw it
                    }
            }

            ContentType.Text.EventStream -> handleInlineSse(
                response,
                onResumptionToken = onResumptionToken,
                replayMessageId = if (message is JSONRPCRequest) message.id else null,
            )

            else -> {
                val body = response.bodyAsText()
                if (response.contentType() == null && body.isBlank()) return

                val error = StreamableHttpError(responseFormatInvalid = true)
                _onError(error)
                throw error
            }
        }
    }

    override suspend fun close() {
        if (!initialized.compareAndSet(expectedValue = true, newValue = false)) return
        try {
            terminateSession()
        } finally {
            // DELETE can fail or hit the shutdown deadline. No suspending joins in a cancelled caller.
            try {
                sseSession?.cancel()
            } finally {
                scope.cancel()
                _onClose()
            }
        }
    }

    /**
     * Terminates the current session by sending a DELETE request to the server.
     */
    public suspend fun terminateSession() {
        if (sessionId == null) return
        Log.d(TAG, "Terminating session")
        val response = client.delete(url) {
            applyCommonHeaders(this)
            requestBuilder()
        }

        // 405 means server doesn't support explicit session termination
        if (!response.status.isSuccess() && response.status != HttpStatusCode.MethodNotAllowed) {
            val error = StreamableHttpError(
                response.status.value,
            )
            Log.e(TAG, "Failed to terminate session http_status=${response.status.value}")
            _onError(error)
            throw error
        }

        sessionId = null
        lastEventId = null
        Log.d(TAG, "Session terminated successfully")
    }

    private suspend fun startSseSession(
        resumptionToken: String? = null,
        replayMessageId: RequestId? = null,
        onResumptionToken: ((String) -> Unit)? = null,
    ) {
        sseSession?.cancel()
        sseJob?.cancelAndJoin()

        Log.d(TAG, "Client attempting to start SSE session")
        try {
            sseSession = client.sseSession(
                urlString = url,
                reconnectionTime = reconnectionTime,
            ) {
                method = HttpMethod.Get
                applyCommonHeaders(this)
                // sseSession will add ContentType.Text.EventStream automatically
                accept(ContentType.Application.Json)
                (resumptionToken ?: lastEventId)?.let { headers.append(MCP_RESUMPTION_TOKEN_HEADER, it) }
                requestBuilder()
            }
            if (!initialized.load()) {
                sseSession?.cancel()
                return
            }
            Log.d(TAG, "Client SSE session started successfully.")
        } catch (e: SSEClientException) {
            val responseStatus = e.response?.status
            val responseContentType = e.response?.contentType()

            // 405 means server doesn't support SSE at GET endpoint - this is expected and valid
            if (responseStatus == HttpStatusCode.MethodNotAllowed) {
                Log.i(TAG, "Server returned 405 for GET/SSE, stream disabled.")
                return
            }

            // If server returns application/json, it means it doesn't support SSE for this session
            // This is valid per spec - server can choose to only use JSON responses
            if (responseStatus?.isSuccess() == true && responseContentType?.match(ContentType.Application.Json) == true) {
                Log.i(TAG, "Server returned application/json for GET/SSE, using JSON-only mode.")
                return
            }

            val failure = responseStatus?.let {
                if (it.isSuccess()) {
                    StreamableHttpError(responseFormatInvalid = true, cause = e)
                } else {
                    StreamableHttpError(code = it.value, cause = e)
                }
            } ?: e
            _onError(failure)
            throw failure
        }

        sseJob = scope.launch(CoroutineName("StreamableHttpTransport.collect#${hashCode()}")) {
            sseSession?.let { collectSse(it, replayMessageId, onResumptionToken) }
        }
    }

    private fun applyCommonHeaders(builder: HttpRequestBuilder) {
        builder.headers {
            sessionId?.let { append(MCP_SESSION_ID_HEADER, it) }
            protocolVersion?.let { append(MCP_PROTOCOL_VERSION_HEADER, it) }
        }
    }

    private suspend fun collectSse(
        session: ClientSSESession,
        replayMessageId: RequestId?,
        onResumptionToken: ((String) -> Unit)?,
    ) {
        try {
            session.incoming.collect { event ->
                event.id?.let {
                    lastEventId = it
                    onResumptionToken?.invoke(it)
                }
                Log.d(TAG, "Client received SSE event")
                when (event.event) {
                    null, "message" ->
                        event.data?.takeIf { it.isNotEmpty() }?.let { json ->
                            runCatching { McpJson.decodeFromString<JSONRPCMessage>(normalizeMcpJsonRpcPayload(json)) }
                                .onSuccess { msg ->
                                    if (replayMessageId != null && msg is JSONRPCResponse) {
                                        _onMessage(msg.copy(id = replayMessageId))
                                    } else {
                                        _onMessage(msg)
                                    }
                                }
                                .onFailure(_onError)
                        }

                    "error" -> _onError(StreamableHttpError())
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            _onError(t)
        }
    }

    private suspend fun handleInlineSse(
        response: HttpResponse,
        replayMessageId: RequestId?,
        onResumptionToken: ((String) -> Unit)?,
    ) {
        Log.d(TAG, "Handling inline SSE from POST response")
        readInlineMcpEvents(response.bodyAsChannel()) { id, eventName, data ->
            id?.let {
                lastEventId = it
                onResumptionToken?.invoke(it)
            }
            if (data.isBlank()) return@readInlineMcpEvents
            if (eventName == null || eventName == "message") {
                runCatching { McpJson.decodeFromString<JSONRPCMessage>(normalizeMcpJsonRpcPayload(data)) }
                    .onSuccess { msg ->
                        if (replayMessageId != null && msg is JSONRPCResponse) {
                            _onMessage(msg.copy(id = replayMessageId))
                        } else {
                            _onMessage(msg)
                        }
                    }
                    .onFailure {
                        _onError(it)
                        throw it
                    }
            }
        }
    }
}

internal suspend fun readInlineMcpEvents(
    channel: ByteReadChannel,
    dispatch: suspend (String?, String?, String) -> Unit,
) {
    val sb = StringBuilder()
    var id: String? = null
    var eventName: String? = null
    while (true) {
        val line = channel.readUTF8Line() ?: break
        if (line.isEmpty()) {
            dispatch(id, eventName, sb.toString())
            // reset
            id = null
            eventName = null
            sb.clear()
            continue
        }
        when {
            line.startsWith("id:") -> id = line.substringAfter("id:").trim()
            line.startsWith("event:") -> eventName = line.substringAfter("event:").trim()
            line.startsWith("data:") -> {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(line.substringAfter("data:").removePrefix(" "))
            }
        }
    }
    // Some servers close the POST body directly after the final data field.
    if (id != null || sb.isNotEmpty()) dispatch(id, eventName, sb.toString())
}
