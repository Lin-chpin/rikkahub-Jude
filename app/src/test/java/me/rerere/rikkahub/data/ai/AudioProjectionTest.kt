package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.OpenAIAuthType
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile

class AudioProjectionTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun subscriptionKeepsAstraRecordingWithoutRequestingTranscription() = runBlocking {
        val subscription = ProviderSetting.OpenAI().switchAuthType(OpenAIAuthType.CHATGPT_SUBSCRIPTION)
        assertTrue(subscription.useResponseApi)
        val astra = Model(modelId = "gpt-6.3-astra")
        val input = listOf(user(UIMessagePart.Text("listen"), recording(16)))
        assertTrue(astra.canSendAudioTo(subscription))
        assertSame(input, projectAudioParts(input, astra.canSendAudioTo(subscription)) { _, _ ->
            error("unexpected transcription")
        })
        assertEquals(false, Model(modelId = "gpt-6.2-astra").canSendAudioTo(subscription))
        assertEquals(false, astra.copy(audioFromApi = false).canSendAudioTo(subscription))
    }

    private fun recording(bytes: Long): UIMessagePart.Audio {
        val file = folder.newFile("sample voice.wav")
        RandomAccessFile(file, "rw").use { it.setLength(bytes) }
        return UIMessagePart.Audio(file.toPath().toUri().toASCIIString())
    }

    private fun user(vararg parts: UIMessagePart) = UIMessage(role = MessageRole.USER, parts = parts.toList())

    @Test
    fun addingTurnsPreservesUncompressedAudioAtTheExactByteLimit() = runBlocking {
        val prefix = listOf(user(recording(15L * 1024 * 1024 - 1)), user(UIMessagePart.Audio("data:audio/wav;base64,AA==")))
        val messages = prefix + List(4) { UIMessage.user("next") }
        assertSame(messages, projectAudioParts(messages, true) { _, _ -> error("unexpected ASR") })
    }

    @Test
    fun evictsOnlyOldestPartsAndUsesCachedTranscriptOrPlaceholderWithoutMutatingHistory() = runBlocking {
        val first = UIMessagePart.Audio("data:audio/wav;base64,AA==")
        val second = UIMessagePart.Audio("data:audio/wav;base64,AQ==")
        val latest = recording(15L * 1024 * 1024 - 1)
        val original = listOf(user(first, second), user(latest))
        val result = projectAudioParts(original, true) { url, needsTranscript ->
            assertEquals(first.url, url)
            assertEquals(false, needsTranscript)
            "你好"
        }
        assertEquals("[语音消息] 你好", (result.first().parts.first() as UIMessagePart.Text).text)
        assertSame(second, result.first().parts.last())
        assertSame(original.last(), result.last())
        assertSame(first, original.first().parts.first())
        val missing = projectAudioParts(original, true) { _, _ -> null }
        assertTrue((missing.first().parts.first() as UIMessagePart.Text).text.contains("大小上限"))
    }

    @Test
    fun unavailableHistoryUsesOnlyCachedTextAndNeverBlocksANewMessage() = runBlocking {
        val missing = UIMessagePart.Audio(folder.root.resolve("gone.m4a").toURI().toASCIIString())
        val old = user(missing)
        val current = UIMessage.user("next")
        val input = listOf(old, current)
        for (cached in listOf("旧转写", null)) {
            val result = projectAudioParts(input, true) { url, needsTranscript ->
                assertEquals(missing.url, url)
                assertEquals(false, needsTranscript)
                cached
            }
            val text = (result.first().parts.single() as UIMessagePart.Text).text
            assertTrue(text.contains(cached ?: "历史录音已不可用"))
            assertSame(current, result.last())
            assertSame(missing, old.parts.single())
        }
        val failure = runCatching {
            projectAudioParts(listOf(current, old), true) { _, _ -> error("unexpected ASR") }
        }.exceptionOrNull()
        assertTrue(failure is VoiceCallAudioInputException && "无法读取" in failure.chatErrorExplanation())
    }

    @Test
    fun singleSlashFileUriUsesTheSameBudgetAndAcceptsEncodedSpaces() = runBlocking {
        val file = folder.newFile("local voice.wav")
        val part = UIMessagePart.Audio(file.toURI().toASCIIString())
        val input = listOf(user(part))
        RandomAccessFile(file, "rw").use { it.setLength(15L * 1024 * 1024) }
        assertSame(input, projectAudioParts(input, true) { _, _ -> error("unexpected ASR") })
        RandomAccessFile(file, "rw").use { it.setLength(15L * 1024 * 1024 + 1) }
        val failure = runCatching {
            projectAudioParts(input, true) { _, _ -> error("unexpected ASR") }
        }.exceptionOrNull()
        assertTrue(failure is VoiceCallAudioInputException && "15 MiB" in failure.chatErrorExplanation())
    }

    @Test
    fun oversizedLatestRecordingReportsLimitWithoutStartingAsr() = runBlocking {
        val input = listOf(user(recording(15L * 1024 * 1024 + 1)))
        val failure = runCatching {
            projectAudioParts(input, true) { _, _ -> error("must not silently transcribe") }
        }.exceptionOrNull()
        assertTrue(failure is VoiceCallAudioInputException)
        assertTrue(failure!!.chatErrorExplanation().contains("15 MiB"))
    }

    @Test
    fun textOnlyModelProjectsAllAudioButOnlyRequestsAsrForTheLastTurn() = runBlocking {
        val part = UIMessagePart.Audio("data:audio/wav;base64,AA==")
        val result = projectAudioParts(listOf(user(part), user(part)), false) { _, latest ->
            if (latest) "新" else "旧"
        }
        assertEquals(listOf("[语音消息] 旧", "[语音消息] 新"), result.map { (it.parts.single() as UIMessagePart.Text).text })
    }
}
