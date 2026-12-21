package me.rerere.tts.provider.providers

import me.rerere.common.http.extractUpstreamCode
import me.rerere.common.http.safeUpstreamCode
import me.rerere.tts.provider.TTSProviderException
import me.rerere.tts.provider.TTSProviderKind
import me.rerere.tts.provider.TTSResponseParsingException
import me.rerere.tts.provider.createTTSProviderSseFailure
import okhttp3.Response

// Binary audio and SSE endpoints sometimes return JSON errors with HTTP 200.
internal fun Response.checkSpeechResponse(provider: TTSProviderKind) {
    val subtype = body.contentType()?.subtype ?: return
    if (subtype != "json" && !subtype.endsWith("+json")) return
    val code = extractUpstreamCode(peekBody(64 * 1024L).string())
    if (code != null) throw speechProviderFailure(provider, code)
    throw TTSResponseParsingException(provider)
}

internal fun speechProviderFailure(provider: TTSProviderKind, code: String?): Throwable {
    val safeCode = safeUpstreamCode(code) ?: return TTSProviderException(provider)
    return createTTSProviderSseFailure(provider, null, null, providerCode = safeCode)
}
