package me.rerere.ai.provider.providers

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
import me.rerere.common.android.DiagnosticField.RESPONSE_HEADERS_WAIT_MS
import me.rerere.common.android.DiagnosticField.RESULT
import me.rerere.common.android.DiagnosticField.SIZE_BYTES
import me.rerere.common.android.DiagnosticField.SOURCE
import me.rerere.common.android.DiagnosticField.STATUS_CODE
import me.rerere.common.android.DiagnosticField.TLS_MS
import me.rerere.common.android.DiagnosticLogStore
import me.rerere.common.android.DiagnosticValue
import okhttp3.Call
import okhttp3.Connection
import okhttp3.Dispatcher
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit.NANOSECONDS

internal class GeminiRequestSendTiming(
    private val modelId: String,
    private val source: String?,
) : EventListener() {
    private val started = System.nanoTime()
    private val phases = mutableMapOf<DiagnosticField, DiagnosticValue>()
    private var recorded = false
    private var callStarted: Long? = null
    private var queuedAt: Long? = null
    private var dnsStarted: Long? = null
    private var connectStarted: Long? = null
    private var tlsStarted: Long? = null
    private var bodyStarted: Long? = null
    private var bodyEnded: Long? = null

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

    override fun responseHeadersEnd(call: Call, response: Response) {
        if (response.code >= 200) finish(statusCode = response.code)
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
        if (statusCode != null) {
            elapsed(RESPONSE_HEADERS_WAIT_MS, bodyEnded, end)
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
            DiagnosticLogStore.record(DiagnosticEventKind.REQUEST_SEND_TIMING, phases + buildMap {
                put(PROVIDER, DiagnosticValue.EnumValue("gemini_oauth"))
                source?.let { put(SOURCE, DiagnosticValue.EnumValue(it)) }
                put(MODEL_ID, DiagnosticValue.ModelIdValue(modelId))
                put(RESULT, DiagnosticValue.EnumValue(result))
                statusCode?.let { put(STATUS_CODE, DiagnosticValue.NumberValue(it.toLong())) }
                failure?.let { put(EXCEPTION_TYPES, DiagnosticLogStore.exceptionTypes(it)) }
            })
        }
    }

    @Synchronized
    private fun elapsed(field: DiagnosticField, start: Long?, end: Long = System.nanoTime()) {
        if (start != null) phases[field] = DiagnosticValue.NumberValue(NANOSECONDS.toMillis(end - start))
    }
}
