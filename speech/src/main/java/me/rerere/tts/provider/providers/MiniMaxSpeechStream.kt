package me.rerere.tts.provider.providers

import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.flow.emitAll
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import me.rerere.tts.provider.TTSProviderErrorCode
import me.rerere.tts.provider.TTSProviderException
import me.rerere.tts.provider.TTSProviderKind
import me.rerere.tts.provider.TTSResponseParsingException
import me.rerere.tts.provider.parseTTSProviderErrorDetails
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources

internal data class MiniMaxAudioChunk(val audioBytes: ByteArray, val status: Int, val ced: String)

private data class SpeechPacket(val httpStatus: Int?, val format: String, val body: String?)

// OkHttp routes even a successful JSON response through onFailure when SSE was requested.
// Consume the body before the callback returns. Only the MiniMax decoder sees its contents.
private fun OkHttpClient.speechPackets(request: Request): Flow<SpeechPacket> = callbackFlow {
    val listener = object : EventSourceListener() {
        override fun onOpen(eventSource: EventSource, response: Response) {
            trySendBlocking(SpeechPacket(response.code, "sse", null))
        }

        override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
            // Dropping a packet while the player drains its pipe corrupts the saved MP3.
            trySendBlocking(SpeechPacket(null, "sse", data))
        }

        override fun onClosed(eventSource: EventSource) {
            channel.close()
        }

        override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
            val subtype = response?.body?.contentType()?.subtype
            if (response == null || (response.isSuccessful && (subtype == "event-stream" || t !is IllegalStateException))) {
                channel.close(t ?: IOException("MiniMax stream interrupted"))
                return
            }
            val json = subtype == "json" || subtype?.endsWith("+json") == true
            val body = try {
                if (!response.isSuccessful) response.peekBody(65536).string()
                else if (json) response.body.string() else ""
            } catch (failure: IOException) {
                if (response.isSuccessful) {
                    channel.close(failure)
                    return
                }
                ""
            }
            trySendBlocking(SpeechPacket(response.code, if (json) "json" else "other", body))
            channel.close()
        }
    }
    val source = EventSources.createFactory(this@speechPackets).newEventSource(request, listener)
    awaitClose { source.cancel() }
}

internal class MiniMaxSpeechStream {
    var outcome = "success"
        private set
    var format = "unknown"
        private set
    var httpStatus: Int? = null
        private set
    var providerCode: Int? = null
        private set
    var packetStatus: Int? = null
        private set
    var chunks = 0
        private set
    var bytes = 0L
        private set
    private val emitted = MessageDigest.getInstance("SHA-256")

    fun decodeSingleResponse(client: OkHttpClient, request: Request): MiniMaxAudioChunk {
        try {
            client.newCall(request).execute().use { response ->
                httpStatus = response.code
                val subtype = response.body.contentType()?.subtype
                format = if (subtype == "json" || subtype?.endsWith("+json") == true) "json" else "other"
                val body = if (!response.isSuccessful) response.peekBody(65536).string() else response.body.string()
                val chunk = decode(body)
                if (chunks == 0) invalid("empty_audio")
                return chunk
            }
        } catch (cancelled: CancellationException) {
            outcome = "cancelled"
            throw cancelled
        } catch (failure: IOException) {
            if (failure !is TTSProviderException && failure !is TTSResponseParsingException) outcome = "transport_error"
            throw failure
        }
    }

    fun audio(client: OkHttpClient, request: Request): Flow<MiniMaxAudioChunk> = flow {
        try {
            var done = false
            emitAll(client.speechPackets(request).transformWhile { packet ->
                httpStatus = packet.httpStatus ?: httpStatus
                format = packet.format
                val body = packet.body ?: return@transformWhile true
                if (format == "sse" && body.trim() == "[DONE]") {
                    done = true
                    return@transformWhile false
                }
                val chunk = decode(body)
                if (chunk.audioBytes.isNotEmpty()) emit(chunk)
                chunk.status != 2
            })
            if (chunks == 0) invalid("empty_audio")
            // EOF after an intermediate packet must not commit a partial recording to the cache.
            if (!done && packetStatus != 2) invalid("invalid_status")
        } catch (cancelled: CancellationException) {
            outcome = "cancelled"
            throw cancelled
        } catch (failure: IOException) {
            if (failure !is TTSProviderException && failure !is TTSResponseParsingException) outcome = "transport_error"
            throw failure
        }
    }

    private fun invalid(reason: String): Nothing {
        outcome = reason
        throw TTSResponseParsingException(TTSProviderKind.MINIMAX)
    }

    internal fun decode(body: String): MiniMaxAudioChunk {
        val root = try {
            Json.parseToJsonElement(body) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        }
        val base = root?.get("base_resp")
        val code = ((base as? JsonObject)?.get("status_code") as? JsonPrimitive)?.intOrNull
        if (code != null) providerCode = code
        val httpError = httpStatus?.takeUnless { it in 200..299 }
        if (httpError != null || (code != null && code != 0) || root?.get("error")?.let { it != JsonNull } == true) {
            outcome = "provider_error"
            val details = parseTTSProviderErrorDetails(body)
            val reason = when (code) {
                1002, 1039 -> TTSProviderErrorCode.RATE_LIMITED
                1004, 2049 -> TTSProviderErrorCode.AUTHENTICATION_ERROR
                1008 -> TTSProviderErrorCode.INSUFFICIENT_QUOTA
                2054 -> TTSProviderErrorCode.VOICE_NOT_FOUND
                2042 -> TTSProviderErrorCode.PERMISSION_DENIED
                2022, 2069 -> TTSProviderErrorCode.MODEL_UNAVAILABLE
                1042, 2013, 2043 -> TTSProviderErrorCode.INVALID_PARAMETER
                else -> details.code
            }
            throw TTSProviderException(
                TTSProviderKind.MINIMAX, httpError, reason, details.type,
                upstreamCode = code?.takeIf { it != 0 }?.toString() ?: details.upstreamCode,
            )
        }
        if (base != null && code == null) invalid("invalid_response")
        val data = root?.get("data") as? JsonObject ?: invalid("invalid_response")
        packetStatus = (data["status"] as? JsonPrimitive)?.intOrNull
        val status = packetStatus?.takeIf { it == 1 || it == 2 } ?: invalid("invalid_status")
        if (format == "json" && status != 2) invalid("invalid_status")
        val audio = data["audio"]
        val hex = when {
            audio == null || audio == JsonNull -> ""
            audio is JsonPrimitive && audio.isString -> audio.content.filterNot { it.isWhitespace() }
            else -> invalid("invalid_hex")
        }
        if (hex.length % 2 != 0) invalid("invalid_hex")
        fun digit(index: Int) = hex[index].digitToIntOrNull(16) ?: invalid("invalid_hex")
        var payload = ByteArray(hex.length / 2) { ((digit(it * 2) shl 4) or digit(it * 2 + 1)).toByte() }
        // A status-1 event may carry progress without audio, even between valid chunks.
        if (payload.isEmpty() && status == 2) {
            if (chunks == 0) invalid("empty_audio")
            outcome = "empty_terminal"
        } else if (status == 2 && bytes > 0 && payload.size >= bytes) {
            // Some gateways ignore exclude_aggregated_audio. Strip only a verified full prefix.
            val prefix = MessageDigest.getInstance("SHA-256")
            prefix.update(payload, 0, bytes.toInt())
            if (prefix.digest().contentEquals(emitted.digest())) {
                payload = payload.copyOfRange(bytes.toInt(), payload.size)
                outcome = "aggregate_skipped"
            }
        }
        if (payload.isNotEmpty()) {
            emitted.update(payload)
            chunks++
            bytes += payload.size
        }
        return MiniMaxAudioChunk(payload, status, (data["ced"] as? JsonPrimitive)?.content.orEmpty())
    }
}
