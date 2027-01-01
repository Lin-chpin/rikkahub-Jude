package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.OpenAIAuthType
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.supportsAudioInput
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.parseErrorDetail
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCallAudioInputTest {
    @Test
    fun normalChatStripsSplitBlocksAndUpdatesOnlyForNewTranscripts() {
        val saved = mutableListOf<String>()
        val stream = InlineAudioTranscript("Normal") { saved += it }
        val other = UIMessagePart.Audio("file:///keep.wav")
        val user = UIMessage.user("<voice_transcript>用户内容</voice_transcript>")
        fun update(suffix: String, cache: InlineAudioTranscript?) {
            val reply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(
                UIMessagePart.Text("你好<3<voi"),
                other,
                UIMessagePart.Text("ce_transcript>一</voice_transcript>中<voice_transcript>$suffix"),
            ))
            val result = stripAudioTranscript(listOf(user, reply), cache)
            assertSame(user, result.first())
            val parts = result.last().parts
            assertEquals("你好<3", (parts.first() as UIMessagePart.Text).text)
            assertSame(other, parts[1])
            assertEquals("中", (parts.last() as UIMessagePart.Text).text)
        }
        update("二</voice_transcript>", null)
        assertTrue(saved.isEmpty())
        update("二", stream)
        repeat(2) { update("二</voice_transcript>", stream) }
        assertEquals(listOf("一", "一\n二"), saved)
    }

    @Test
    fun historyOnlyChatCannotDisableAudioOrStartInlineTranscript() = runBlocking {
        val input = listOf(
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Audio("data:audio/wav;base64,AA=="))),
            UIMessage.user("next"),
        )
        var disabled = false
        val fallback = AudioInputFallback("Normal") { disabled = true; true }
        val rejection = rejected(422)
        val error = runCatching {
            fallback.generate { asText ->
                assertFalse(asText)
                val current = currentAudioMessage(input, "Normal", 0)
                val projected = projectAudioParts(input, true, current?.id) { _, _ -> "旧转写" }
                notifyDirectAudioRequest(projected.messages, projected.directUrl) { fallback.beginDirectRequest() }
                throw rejection
            }
        }.exceptionOrNull()
        assertFalse(disabled)
        assertSame(rejection, error)
    }

    @Test
    fun confirmedAudioAttemptsOriginalOnlyOnceAndDisablesOnlyRejectedModel() = runBlocking {
        val model = Model(
            modelId = "deepseek-chat",
            inputModalities = listOf(Modality.TEXT, Modality.AUDIO),
            audioFromApi = true,
        )
        val other = Model(modelId = "gpt-6.3-astra")
        val provider = ProviderSetting.OpenAI(models = listOf(model, other))
        val second = ProviderSetting.OpenAI(models = listOf(Model(modelId = model.modelId, audioFromApi = true)))
        var providers: List<ProviderSetting> = listOf(provider, second)
        val voice = UIMessagePart.Audio("data:audio/wav;base64,AQ==")
        val input = listOf(UIMessage(role = MessageRole.USER, parts = listOf(voice)))
        val events = mutableListOf<String>()
        val fallback = AudioInputFallback("Normal") {
            events += "disable"
            providers = checkNotNull(providers.disableRejectedAudio(model, provider))
            true
        }
        val failure = runCatching {
            fallback.generate { asText ->
                assertFalse(asText)
                val messages = projectAudioParts(input, model.canSendAudioTo(provider), input.last().id) { _, _ ->
                    error("unexpected ASR")
                }.messages
                assertSame(voice, messages.single().parts.single())
                notifyDirectAudioRequest(messages, voice.url) { fallback.beginDirectRequest() }
                events += "audio"
                throw Json.parseToJsonElement(
                    """{"error":{"message":"messages[1].content: unknown variant `input_audio`, expected `text`"}}"""
                ).parseErrorDetail(422)
            }
        }.exceptionOrNull()
        assertEquals(listOf("audio", "disable"), events)
        assertTrue(failure is VoiceCallAudioInputException && failure.cause is HttpException)
        assertTrue(failure!!.chatErrorExplanation().contains("已关闭"))
        val disabled = providers.first().models.first()
        assertFalse(disabled.supportsAudioInput())
        assertEquals(false, disabled.audioFromApi)
        assertEquals(listOf(Modality.TEXT), disabled.inputModalities)
        assertSame(other, providers.first().models.last())
        assertSame(second, providers.last())
        assertSame(voice, input.single().parts.single())
    }

    @Test
    fun staleOrFailedWritesDoNotClaimAudioWasDisabled() = runBlocking {
        val sent = Model(modelId = "deepseek-chat", audioFromApi = true)
        val route = ProviderSetting.OpenAI(models = listOf(sent))
        for (changed in listOf(
            route.copy(baseUrl = "https://other.invalid"),
            route.copy(useResponseApi = true),
            route.copy(models = listOf(sent.copy(modelId = "gpt-6.3-astra"))),
            route.copy(models = listOf(sent.copy(audioFromApi = false))),
        )) {
            assertNull(listOf(changed).disableRejectedAudio(sent, route))
        }
        for (saveThrows in listOf(true, false)) {
            val fallback = AudioInputFallback("Normal") { if (saveThrows) error("secret") else false }
            val failure = runCatching {
                fallback.generate { fallback.beginDirectRequest(); throw rejected(null) }
            }.exceptionOrNull()!!
            val hint = failure.chatErrorExplanation()
            assertTrue(if (saveThrows) "未能保存" in hint else "未修改" in hint)
            assertFalse("已关闭" in hint || "secret" in hint)
        }
    }

    @Test
    fun successfulChatAndUnrelatedFailuresDoNotWriteSettings() = runBlocking {
        val fallback = AudioInputFallback("Normal") { error("must not modify settings") }
        assertFalse(fallback.generate { fallback.beginDirectRequest(); fallback.responseStarted(); false })
        val failure = HttpException("Bad Request", 400)
        val result = runCatching { fallback.generate { fallback.beginDirectRequest(); throw failure } }
        assertSame(failure, result.exceptionOrNull())
    }

    @Test
    fun directCallAndChatShareTranscriptInstructionOnlyOnAudioRequests() {
        val prompt = requireNotNull(audioInputPrompt("VoiceCall", true))
        assertEquals(audioInputPrompt("Normal", true), prompt)
        listOf("<voice_transcript>", "听感：", "原话：", "</voice_transcript>").forEach {
            assertTrue(it in prompt)
        }
        assertNull(audioInputPrompt("VoiceCall", false))
        assertFalse("voice_transcript" in audioInputPrompt("Heartbeat", true).orEmpty())
    }

    @Test
    fun splitTranscriptIsHiddenBeforeSpeechAndSavedOnlyOnceWhenComplete() {
        val saved = mutableListOf<String>()
        val stream = InlineAudioTranscript("VoiceCall") { saved += it }
        val transcript = "听感：声音轻快\n原话：你好"
        val tag = "<voice_transcript>\n$transcript\n</voice_transcript>"
        fun visible(vararg parts: String): String {
            val message = UIMessage(role = MessageRole.ASSISTANT, parts = parts.map { UIMessagePart.Text(it) })
            return stream.strip(listOf(message)).single().parts.filterIsInstance<UIMessagePart.Text>()
                .joinToString("") { it.text }
        }
        for (length in 1 until tag.length) assertEquals("", visible(tag.take(length)))
        assertTrue(saved.isEmpty())
        assertEquals("", visible(tag.take(7), tag.drop(7)))
        assertEquals("[pace:fast]你好呀", visible(tag.take(7), tag.drop(7) + "\n[pace:fast]你好呀"))
        assertEquals(listOf(transcript), saved)
    }

    @Test
    fun emotionAndAudioCuesBeforeSplitTranscriptRemainAvailableForSpeech() {
        val transcript = "听感：轻松\n原话：你好"
        val tag = "<voice_transcript>$transcript</voice_transcript>"
        for (prefix in listOf("[laughs]", "__VOICE_CALL_EMOTION__:<happy>\n[pace:fast]")) {
            val cached = mutableListOf<String>()
            val stream = InlineAudioTranscript("VoiceCall") { cached += it }
            fun strip(raw: String): String {
                val parts = listOf(prefix, raw.take(5), raw.drop(5)).map { UIMessagePart.Text(it) }
                val message = UIMessage(role = MessageRole.ASSISTANT, parts = parts)
                return stream.strip(listOf(message)).single().parts.filterIsInstance<UIMessagePart.Text>()
                    .joinToString("") { it.text }
            }
            for (size in 1 until tag.length) assertEquals(prefix, strip(tag.take(size)))
            assertTrue(cached.isEmpty())
            assertEquals(prefix + "好的", strip(tag + "好的"))
            assertEquals(listOf(transcript), cached)
            assertEquals(prefix + "<other>", strip("<other>"))
        }
    }

    @Test
    fun malformedTagDoesNotPreventBackgroundTranscription() {
        val stream = InlineAudioTranscript("VoiceCall") { error("Malformed transcript was cached") }
        val part = UIMessagePart.Text("[pace:slow]<voice_transcript>没有原话</voice_transcript>好的")
        val result = stream.strip(listOf(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(part))))
        assertEquals("[pace:slow]好的", (result.single().parts.single() as UIMessagePart.Text).text)
    }

    @Test
    fun subscribedAstraUsesTheSameDirectAudioGateAsOtherMultimodalModels() {
        val astra = Model(modelId = "gpt-6.3-astra")
        val subscription = ProviderSetting.OpenAI(subscriptionModels = listOf(astra))
            .switchAuthType(OpenAIAuthType.CHATGPT_SUBSCRIPTION)
        assertTrue(subscription.useResponseApi)
        assertTrue(astra.canSendAudioTo(subscription))
        assertTrue(Model(modelId = "gemini-2.5-pro").canSendAudioTo(ProviderSetting.Google()))
        assertTrue(Model(modelId = "qwen-omni").canSendAudioTo(ProviderSetting.OpenAI()))
        assertFalse(astra.canSendAudioTo(null))
        assertFalse(astra.canSendAudioTo(ProviderSetting.Claude()))
        assertFalse(astra.copy(audioFromApi = false).canSendAudioTo(subscription))
        val rejected = listOf(subscription).disableRejectedAudio(astra, subscription)!!.single()
        assertFalse(rejected.models.single().canSendAudioTo(rejected))
    }

    @Test
    fun rejectedCallRetriesOnceAndKeepsToolContinuationsTextOnly() = runBlocking {
        for (status in listOf(400, 415, 422, null)) {
            val events = mutableListOf<String>()
            val fallback = AudioInputFallback("VoiceCall", { warning ->
                assertTrue(warning is VoiceCallAudioInputException)
                assertTrue("已关闭" in warning.message.orEmpty() && "补发一次" in warning.message.orEmpty())
                events += "warn"
            }) {
                events += "disable"
                true
            }
            val audio = UIMessagePart.Audio("data:audio/wav;base64,AQ==")
            val input = listOf(UIMessage(role = MessageRole.USER, parts = listOf(audio)))
            val stopped = fallback.generate { asText ->
                val projection = projectAudioParts(input, !asText, input.last().id) { url, needsTranscript ->
                    assertEquals(audio.url, url)
                    assertTrue(needsTranscript)
                    events += "asr"
                    "你好"
                }
                val part = projection.messages.single().parts.single()
                if (part is UIMessagePart.Audio) {
                    events += "audio"
                    fallback.beginDirectRequest()
                    throw IllegalStateException("request", rejected(status))
                }
                assertEquals("[语音消息] 你好", (part as UIMessagePart.Text).text)
                events += "text"
                false
            }
            assertFalse(stopped)
            assertEquals(listOf("audio", "disable", "warn", "asr", "text"), events)
            assertSame(audio, input.single().parts.single())
            fallback.generate { assertTrue(it); false }
            AudioInputFallback("VoiceCall") { error("unexpected settings write") }.generate { assertFalse(it); false }
        }
    }

    @Test
    fun missingTranscriptAndFailedRetryNeverSendPlaceholderOrRetryAgain() = runBlocking {
        val input = listOf(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Audio("file:///a.wav"))))
        for (transcript in listOf(null, " ", "你好")) {
            var attempts = 0
            var disabled = 0
            var notices = 0
            val fallback = AudioInputFallback("VoiceCall", { notices++ }) { disabled++; true }
            val failure = runCatching {
                fallback.generate { asText ->
                    if (!asText) {
                        fallback.beginDirectRequest()
                        attempts++
                        throw rejected(422)
                    }
                    projectAudioParts(input, false, input.last().id) { _, _ -> transcript }
                    attempts++
                    throw HttpException("text failed", 422)
                }
            }.exceptionOrNull()
            assertEquals(1, disabled)
            assertEquals(1, notices)
            if (transcript.isNullOrBlank()) {
                assertTrue(failure is VoiceCallAudioInputException)
                assertEquals(1, attempts)
            } else {
                assertEquals("text failed", failure?.message)
                assertEquals(2, attempts)
            }
        }
    }

    @Test
    fun cancelledCallDoesNotRetryAndFailedWriteDoesNotClaimSuccess() = runBlocking {
        var attempts = 0
        val cancelled = CancellationException("stop")
        val interrupted = AudioInputFallback("VoiceCall", { error("unexpected warning") }) { throw cancelled }
        val failure = runCatching {
            interrupted.generate { attempts++; interrupted.beginDirectRequest(); throw rejected(400) }
        }.exceptionOrNull()
        assertSame(cancelled, failure)
        assertEquals(1, attempts)

        var warning = ""
        val failedSave = AudioInputFallback("VoiceCall", { warning = it.message.orEmpty() }) { error("private") }
        failedSave.generate { textOnly ->
            if (!textOnly) {
                failedSave.beginDirectRequest()
                throw rejected(400)
            }
            false
        }
        assertTrue("未能保存" in warning && "已关闭" !in warning && "private" !in warning)
    }

    @Test
    fun cancelledUnrelatedAndAlreadyStreamingRequestsNeverDowngrade() = runBlocking {
        val fallback = AudioInputFallback("Normal") { error("unexpected settings write") }
        val streaming = rejected(422)
        for (error in listOf(
            CancellationException(), rejected(401), rejected(429), rejected(500),
            HttpException("invalid tool schema", 422), HttpException("HTTP 400", 400),
            HttpException("Provider reported an error", 400, providerCode = "context_length_exceeded"),
            Json.parseToJsonElement("""{"error":{"code":"audio_too_large"}}""").parseErrorDetail(400),
            Json.parseToJsonElement("""{"error":{"message":"Unsupported audio format"}}""").parseErrorDetail(415),
            Json.parseToJsonElement("""{"error":{"message":"Audio input not supported: invalid WAV file"}}""").parseErrorDetail(400),
            Json.parseToJsonElement("""{"error":{"message":"Audio input not supported. Only MP3 is accepted."}}""").parseErrorDetail(422),
            IllegalStateException("wrapped", CancellationException()), streaming,
        )) {
            val result = runCatching {
                fallback.generate { asText ->
                    assertFalse(asText)
                    fallback.beginDirectRequest()
                    if (error === streaming) fallback.responseStarted()
                    throw error
                }
            }
            assertSame(error, result.exceptionOrNull())
        }
        val textOnly = rejected(400)
        val failure = runCatching { fallback.generate { throw textOnly } }
        assertSame(textOnly, failure.exceptionOrNull())
    }

    private fun rejected(status: Int?) = Json.parseToJsonElement(
        """{"error":{"message":"Audio input is not supported by this model. Only text and images are supported."}}"""
    ).parseErrorDetail(status)
}
