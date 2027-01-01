package me.rerere.ai.provider.providers

import android.util.Log
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.util.json
import me.rerere.common.android.DiagnosticEventKind
import me.rerere.common.android.DiagnosticField
import me.rerere.common.android.DiagnosticField.BEFORE_REQUEST_HEADERS_MS
import me.rerere.common.android.DiagnosticField.CLIENT_REQUEST_BODY_END_MS
import me.rerere.common.android.DiagnosticField.CONNECT_MS
import me.rerere.common.android.DiagnosticField.DISPATCH_QUEUE_MS
import me.rerere.common.android.DiagnosticField.DNS_MS
import me.rerere.common.android.DiagnosticField.EXCEPTION_TYPES
import me.rerere.common.android.DiagnosticField.MODEL_ID
import me.rerere.common.android.DiagnosticField.PROVIDER
import me.rerere.common.android.DiagnosticField.REQUEST_BODY_WRITE_MS
import me.rerere.common.android.DiagnosticField.REQUEST_START_MS
import me.rerere.common.android.DiagnosticField.RESPONSE_HEADERS_MS
import me.rerere.common.android.DiagnosticField.RESPONSE_HEADERS_WAIT_MS
import me.rerere.common.android.DiagnosticField.RESULT
import me.rerere.common.android.DiagnosticField.SIZE_BYTES
import me.rerere.common.android.DiagnosticField.SOURCE
import me.rerere.common.android.DiagnosticField.STATUS_CODE
import me.rerere.common.android.DiagnosticField.STEP_ID
import me.rerere.common.android.DiagnosticField.TLS_MS
import me.rerere.common.android.DiagnosticLogStore
import me.rerere.common.android.DiagnosticValue
import me.rerere.common.android.Logging
import me.rerere.common.http.withoutAutomaticReplay
import okhttp3.Call
import okhttp3.Connection
import okhttp3.Dispatcher
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit.NANOSECONDS

internal enum class SendProvider {
    OPENAI_RESPONSES, OPENAI_CHAT_COMPLETIONS, GOOGLE, CLAUDE, GEMINI_OAUTH,
}

internal fun OkHttpClient.withRequestSendTiming(): OkHttpClient {
    val original = eventListenerFactory
    val builder = newBuilder().eventListenerFactory { call ->
        val existing = original.create(call)
        call.request().tag(RequestSendTiming::class.java)?.let { existing + it } ?: existing
    }
    // A redirect or retry may emit several responseHeadersEnd callbacks. Only the
    // outer response is final, and waiting for callEnd would include the SSE stream.
    builder.interceptors().add(0, Interceptor { chain ->
        val request = chain.request()
        val response = chain.proceed(request)
        request.tag(RequestSendTiming::class.java)?.finish(statusCode = response.code)
        response
    })
    return builder.build()
}

internal inline fun prepareGenerationRequest(
    provider: SendProvider,
    params: TextGenerationParams,
    payload: () -> JsonObject,
    build: RequestSendTiming.(RequestBody) -> Request,
): Request {
    val timing = RequestSendTiming(provider, params)
    try {
        val content = timing.measure(DiagnosticField.PAYLOAD_BUILD_MS, payload)
        val body = timing.measure(DiagnosticField.SERIALIZE_MS) {
            json.encodeToString(content).toRequestBody("application/json".toMediaType()).withoutAutomaticReplay()
        }
        return timing.build(body).newBuilder().tag(RequestSendTiming::class.java, timing).build()
    } catch (failure: Exception) {
        timing.finish(failure = failure)
        throw failure
    }
}

internal class RequestSendTiming(
    private val provider: SendProvider,
    params: TextGenerationParams,
) : EventListener() {
    private val modelId = params.model.modelId
    private val context = params.diagnosticContext
    private val started = System.nanoTime()
    private val phases = mutableMapOf<DiagnosticField, DiagnosticValue.NumberValue>()
    private var recorded = false
    private var callStarted: Long? = null
    private var queuedAt: Long? = null
    private var dnsStarted: Long? = null
    private var connectStarted: Long? = null
    private var tlsStarted: Long? = null
    private var bodyStarted: Long? = null
    private var bodyEnded: Long? = null
    private var headersReceived: Long? = null

    inline fun <T> authenticate(operation: () -> T): T = measure(DiagnosticField.AUTH_MS, operation)

    inline fun <T> measure(field: DiagnosticField, operation: () -> T): T {
        val start = System.nanoTime()
        try {
            return operation()
        } finally {
            elapsed(field, start)
        }
    }

    override fun callStart(call: Call) {
        callStarted = System.nanoTime()
    }

    override fun dispatcherQueueStart(call: Call, dispatcher: Dispatcher) {
        queuedAt = System.nanoTime()
    }

    override fun dispatcherQueueEnd(call: Call, dispatcher: Dispatcher) {
        elapsed(DISPATCH_QUEUE_MS, queuedAt)
        queuedAt = null
    }

    override fun dnsStart(call: Call, domainName: String) {
        dnsStarted = System.nanoTime()
    }

    override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
        elapsed(DNS_MS, dnsStarted)
        dnsStarted = null
    }

    @Synchronized
    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
        // Route attempts can overlap. Measure wall time until a connection is acquired.
        if (connectStarted == null) connectStarted = System.nanoTime()
    }

    @Synchronized
    override fun connectionAcquired(call: Call, connection: Connection) {
        elapsed(CONNECT_MS, connectStarted)
        connectStarted = null
    }

    @Synchronized
    override fun secureConnectStart(call: Call) {
        tlsStarted = System.nanoTime()
    }

    @Synchronized
    override fun secureConnectEnd(call: Call, handshake: Handshake?) {
        elapsed(TLS_MS, tlsStarted)
        tlsStarted = null
    }

    @Synchronized
    override fun requestHeadersStart(call: Call) {
        elapsed(BEFORE_REQUEST_HEADERS_MS, callStarted)
        bodyStarted = null
        bodyEnded = null
        headersReceived = null
        phases.remove(REQUEST_BODY_WRITE_MS)
        phases.remove(CLIENT_REQUEST_BODY_END_MS)
        phases.remove(SIZE_BYTES)
    }

    override fun requestBodyStart(call: Call) {
        bodyStarted = System.nanoTime()
    }

    @Synchronized
    override fun requestBodyEnd(call: Call, byteCount: Long) {
        val end = System.nanoTime()
        bodyEnded = end
        elapsed(REQUEST_BODY_WRITE_MS, bodyStarted, end)
        elapsed(CLIENT_REQUEST_BODY_END_MS, started, end)
        phases[SIZE_BYTES] = DiagnosticValue.NumberValue(byteCount)
    }

    @Synchronized
    override fun requestFailed(call: Call, ioe: IOException) {
        // An interrupted write has a duration but no confirmed total byte count or end.
        if (bodyEnded == null) elapsed(REQUEST_BODY_WRITE_MS, bodyStarted)
    }

    @Synchronized
    override fun responseHeadersEnd(call: Call, response: Response) {
        if (response.code >= 200) headersReceived = System.nanoTime()
    }

    override fun callFailed(call: Call, ioe: IOException) {
        finish(failure = ioe, cancelled = call.isCanceled())
    }

    @Synchronized
    fun finish(
        statusCode: Int? = null,
        failure: Exception? = null,
        cancelled: Boolean = failure is CancellationException,
    ) {
        if (recorded) return
        recorded = true
        val end = System.nanoTime()
        context?.stepId?.let { phases[STEP_ID] = DiagnosticValue.NumberValue(it) }
        elapsed(REQUEST_START_MS, context?.startedAtNanos, started)
        if (statusCode != null) {
            headersReceived?.let {
                elapsed(RESPONSE_HEADERS_WAIT_MS, bodyEnded, it)
                elapsed(RESPONSE_HEADERS_MS, context?.startedAtNanos, it)
            }
        } else {
            elapsed(DISPATCH_QUEUE_MS, queuedAt, end)
            elapsed(DNS_MS, dnsStarted, end)
            elapsed(CONNECT_MS, connectStarted, end)
            elapsed(TLS_MS, tlsStarted, end)
        }
        val result = when {
            cancelled -> "cancelled"
            failure != null -> "failed"
            else -> "completed"
        }
        runCatching {
            DiagnosticLogStore.record(DiagnosticEventKind.REQUEST_SEND_TIMING, buildMap {
                putAll(phases)
                put(PROVIDER, DiagnosticValue.EnumValue(provider.name.lowercase()))
                context?.source?.let { put(SOURCE, DiagnosticValue.EnumValue(it)) }
                put(MODEL_ID, DiagnosticValue.ModelIdValue(modelId))
                put(RESULT, DiagnosticValue.EnumValue(result))
                statusCode?.let { put(STATUS_CODE, DiagnosticValue.NumberValue(it.toLong())) }
                failure?.let { put(EXCEPTION_TYPES, DiagnosticLogStore.exceptionTypes(it)) }
            })
        }
        val summary = buildString {
            append("provider=${provider.name.lowercase()} result=$result")
            statusCode?.let { append(" status_code=$it") }
            phases.forEach { (key, value) -> append(" ${key.name.lowercase()}=${value.value}") }
        }
        runCatching { Logging.log("RequestSendTiming", summary) }
        runCatching { Log.i("RequestSendTiming", summary) }
    }

    @Synchronized
    private fun elapsed(field: DiagnosticField, start: Long?, end: Long = System.nanoTime()) {
        if (start != null) phases[field] = DiagnosticValue.NumberValue(NANOSECONDS.toMillis(end - start))
    }
}
