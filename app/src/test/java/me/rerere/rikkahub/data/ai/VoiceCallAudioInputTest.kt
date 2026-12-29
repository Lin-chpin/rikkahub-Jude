package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.HttpException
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
    fun historyOnlyAudioRejectionDisablesAudioWithoutStartingAnInlineTranscript() = runBlocking {
        val input = listOf(
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Audio("file:///old.wav"))),
            UIMessage.user("next"),
        )
        val fallback = AudioInputFallback("Normal") { error("no automatic retry") }
        val rejected = HttpException("unsupported audio", 422)
        var disabled = false
        val failure = runCatching {
            fallback.generate({
                val messages = projectAudioParts(input, true, false) { _, _ -> error("unexpected ASR") }
                notifyDirectAudioRequest(messages, null) { url ->
                    assertNull(url)
                    fallback.beginDirectRequest()
                }
                throw rejected
            }) { disabled = true }
        }.exceptionOrNull()
        assertSame(rejected, failure?.cause)
        assertTrue(disabled)
        val text = projectAudioParts(input, false, false) { _, _ -> "old" }
        notifyDirectAudioRequest(text, null) { error("text-only request") }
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
    fun rejectedCallRetriesOnceWithTranscribedAudioAndKeepsToolContinuationTextOnly() = runBlocking {
        for (status in listOf(400, 415, 422)) {
            val events = mutableListOf<String>()
            val fallback = AudioInputFallback("VoiceCall") {
                assertTrue(it is VoiceCallAudioInputException)
                assertTrue("HTTP $status" in it.message.orEmpty())
                events += "warn"
            }
            val audio = UIMessagePart.Audio("file:///sample.wav")
            val input = listOf(UIMessage(role = MessageRole.USER, parts = listOf(audio)))
            val stopped = fallback.generate({ asText ->
                val messages = projectAudioParts(input, !asText, asText) { url, needsTranscript ->
                    assertEquals(audio.url, url)
                    assertTrue(needsTranscript)
                    events += "asr"
                    "你好"
                }
                val part = messages.single().parts.single()
                if (part is UIMessagePart.Audio) {
                    events += "audio"
                    fallback.beginDirectRequest()
                    throw IllegalStateException("request", HttpException("unsupported input_audio", status))
                }
                assertEquals("[语音消息] 你好", (part as UIMessagePart.Text).text)
                events += "text"
                false
            }) { events += "disable" }
            assertFalse(stopped)
            assertEquals(listOf("audio", "disable", "warn", "asr", "text"), events)
            assertSame(audio, input.single().parts.single())
            fallback.generate({ assertTrue(it); false }) { error("disabled twice") }
        }
    }

    @Test
    fun missingTranscriptAndFailedRetryNeverSendPlaceholderOrRetryAgain() = runBlocking {
        val input = listOf(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Audio("file:///a.wav"))))
        for (transcript in listOf(null, " ", "你好")) {
            var attempts = 0
            val fallback = AudioInputFallback("VoiceCall") {}
            val failure = runCatching {
                fallback.generate({ asText ->
                    if (!asText) {
                        fallback.beginDirectRequest()
                        attempts++
                        throw HttpException("HTTP 422", 422)
                    }
                    projectAudioParts(input, false, true) { _, _ -> transcript }
                    attempts++
                    throw HttpException("text failed", 422)
                }) {}
            }.exceptionOrNull()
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
    fun cancelledUnrelatedAndAlreadyStreamingRequestsNeverDowngrade() = runBlocking {
        val fallback = AudioInputFallback("VoiceCall") { error("unexpected warning") }
        val rejected = HttpException("unsupported audio", 422)
        for (error in listOf(CancellationException(), HttpException("unsupported audio", 401),
            HttpException("invalid tool schema", 422),
            HttpException("Provider reported an error", 400, providerCode = "context_length_exceeded"), rejected)) {
            val result = runCatching {
                fallback.generate({
                    fallback.beginDirectRequest()
                    if (error === rejected) fallback.responseStarted()
                    throw error
                }) { error("must not disable audio") }
            }
            assertSame(error, result.exceptionOrNull())
        }
        val chat = AudioInputFallback("Normal") { error("no automatic chat retry") }
        val failure = runCatching {
            chat.generate({ chat.beginDirectRequest(); throw rejected }) {}
        }.exceptionOrNull()
        assertSame(rejected, failure?.cause)
    }
}
