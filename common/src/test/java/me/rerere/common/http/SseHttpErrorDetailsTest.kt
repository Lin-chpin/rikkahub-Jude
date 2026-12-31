package me.rerere.common.http

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SseHttpErrorDetailsTest {
    @Test
    fun privateAudioErrorsKeepOnlyTheCategoryAndDistinguishFilesFromCapabilities() {
        for ((body, expected) in listOf(
            """{"error":{"message":"This model does not support audio input. secret"}}""" to AudioInputError.UNSUPPORTED,
            """{"error":{"message":"Model does not support audio."}}""" to AudioInputError.UNSUPPORTED,
            """{"error":{"message":"Model does not support input_audio."}}""" to AudioInputError.UNSUPPORTED,
            """{"detail":"Audio input is not supported by this model."}""" to AudioInputError.UNSUPPORTED,
            """{"error":{"code":"audio_input_not_supported"}}""" to AudioInputError.UNSUPPORTED,
            """{"error":{"code":"audio_input_not_supported","message":"This model does not support audio input. Only text and images are supported."}}""" to AudioInputError.UNSUPPORTED,
            """{"error":{"message":"This model does not support audio input. Only text is supported."}}""" to AudioInputError.UNSUPPORTED,
            """{"error":{"message":"当前模型不支持音频输入，仅支持文本和图片。"}}""" to AudioInputError.UNSUPPORTED,
            """{"error":{"code":"audio_too_large"}}""" to AudioInputError.TOO_LARGE,
            """{"error":{"message":"Unsupported audio format: secret"}}""" to AudioInputError.INVALID_FORMAT,
            """{"error":{"message":"Audio input not supported: invalid WAV file"}}""" to AudioInputError.INVALID_FORMAT,
            """{"error":{"message":"Audio input not supported. Corrupted audio file."}}""" to AudioInputError.INVALID_FORMAT,
            """{"error":{"message":"Audio input not supported: accepted types are restricted"}}""" to null,
            """{"error":{"message":"Audio input not supported. Only WAV or MP3 is accepted."}}""" to null,
            """{"error":{"message":"模型不支持音频输入，仅支持 WAV 格式。"}}""" to null,
            """{"error":{"message":"Invalid input_audio.data"}}""" to null,
            """{"error":{"message":"Audio input is not supported in assistant messages"}}""" to null,
            """{"error":{"message":"Audio input not supported: invalid role"}}""" to null,
            """{"error":{"message":"Audio input not supported: file too large"}}""" to null,
            """{"error":{"message":"Model does not support audio output."}}""" to null,
            """{"error":{"message":"Model does not support input_audio.format"}}""" to null,
            """{"error":{"type":"authentication_error","message":"Model does not support audio"}}""" to null,
            """{"error":{"message":"Tool schema invalid"}}""" to null,
        )) {
            val response = Response.Builder().request(Request.Builder().url("https://example.invalid").build())
                .protocol(Protocol.HTTP_1_1).code(400).message("Bad Request").body(body.toResponseBody()).build()
            response.use {
                val failure = privateRequestFailure(null, 400, it) as PrivateHttpFailure
                assertEquals(body, expected, failure.audioInputError)
                assertEquals(false, failure.message.orEmpty().contains("secret"))
                assertEquals(body, it.body.string())
            }
        }
    }

    @Test
    fun onlyRejectedAudioPartTypesImplyMissingAudioSupport() {
        val rejected = "Invalid value: 'input_audio'. Supported values are: 'text', 'image_url', or 'file'."
        val unknown = "unknown variant `input_audio`, expected `text`"
        val path = "Failed to deserialize the JSON body into the target type: messages[1].content[0]: "
        for ((body, expected) in listOf(
            """{"error":{"message":"$path$unknown at line 1 column 27"}}""" to AudioInputError.UNSUPPORTED,
            """{"detail":"$unknown"}""" to AudioInputError.UNSUPPORTED,
            """{"error":{"message":"$unknown or `image_url`"}}""" to AudioInputError.UNSUPPORTED,
            """{"message":"unknown variant `input_audio`, expected one of `text`, `image_url`"}""" to AudioInputError.UNSUPPORTED,
            """{"error":{"param":"messages[1].content[0].type","message":"$rejected"}}""" to AudioInputError.UNSUPPORTED,
            """{"error":{"param":"messages[1].role","message":"$rejected"}}""" to null,
            """{"error":{"param":"messages[0].content[0].input_audio.format","message":"$rejected"}}""" to null,
            """{"error":{"param":"model","message":"$rejected"}}""" to null,
            """{"error":{"param":"tools[0].type","message":"$rejected"}}""" to null,
            """{"error":{"code":"invalid_api_key","message":"$rejected"}}""" to null,
            """{"error":{"code":"invalid_request","type":"invalid_audio_format","message":"$rejected"}}""" to AudioInputError.INVALID_FORMAT,
            """{"error":{"message":"tools[0].type: $unknown"}}""" to null,
            """{"error":{"message":"unknown variant `wav`, expected `mp3`"}}""" to null,
            """{"error":{"message":"unknown variant `input_audio`, expected `user`"}}""" to null,
            """{"error":{"message":"Invalid value: 'input_audio'. Supported values are: 'text', 'input_audio'."}}""" to null,
            """{"error":{"message":"Invalid value: 'input_audio'."}}""" to null,
        )) {
            val error = Json.parseToJsonElement(body) as JsonObject
            assertEquals(body, expected, error.audioInputError())
        }
    }

    @Test
    fun mapsOnlyTrustedCodesAndKeepsProviderNamespacesSeparate() {
        assertEquals("2054", extractUpstreamCode("""{"base_resp":{"status_code":2054}}"""))
        assertEquals("invalidapikey", extractUpstreamCode("""{"code":"InvalidApiKey"}"""))
        assertNull(extractUpstreamCode("""{"status":1,"message":"secret"}"""))
        assertNull(safeUpstreamCode("sk-secret"))
        assertNull(safeUpstreamCode("123456789012"))
        assertEquals(true, upstreamErrorMessage("2054", miniMax = true)!!.contains("音色不存在"))
        assertEquals(false, upstreamErrorMessage("2054")!!.contains("音色不存在"))
        assertEquals(true, upstreamErrorMessage("2054", "permission_denied")!!.contains("权限"))
        assertEquals(true, upstreamErrorMessage("quota_exceeded")!!.contains("额度"))
    }


    @Test
    fun extractsAllowlistedProviderFieldsWithoutPreservingFreeText() {
        assertEquals(
            SseHttpErrorDetails("payment_issue", "authentication_error"),
            parseSseHttpErrorDetails(
                """{"error":{"code":"payment_issue","type":"authentication_error","message":"private body"}}""",
            ),
        )
        assertNull(parseSseHttpErrorDetails("""{"error":{"code":"token=secret"}}""").code)
        assertNull(parseSseHttpErrorDetails("not json").code)
    }
}
