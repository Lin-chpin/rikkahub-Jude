package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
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
        assertSame(messages, projectAudioParts(messages, true, false) { _, _ -> error("unexpected ASR") })
    }

    @Test
    fun evictsOnlyOldestPartsAndUsesCachedTranscriptOrPlaceholderWithoutMutatingHistory() = runBlocking {
        val first = UIMessagePart.Audio("data:audio/wav;base64,AA==")
        val second = UIMessagePart.Audio("data:audio/wav;base64,AQ==")
        val latest = recording(15L * 1024 * 1024 - 1)
        val original = listOf(user(first, second), user(latest))
        val result = projectAudioParts(original, true, false) { url, needsTranscript ->
            assertEquals(first.url, url)
            assertEquals(false, needsTranscript)
            "你好"
        }
        assertEquals("[语音消息] 你好", (result.first().parts.first() as UIMessagePart.Text).text)
        assertSame(second, result.first().parts.last())
        assertSame(original.last(), result.last())
        assertSame(first, original.first().parts.first())
        val missing = projectAudioParts(original, true, false) { _, _ -> null }
        assertTrue((missing.first().parts.first() as UIMessagePart.Text).text.contains("大小上限"))
    }

    @Test
    fun oversizedLatestRecordingRequiresATranscriptForCalls() = runBlocking {
        val input = listOf(user(recording(15L * 1024 * 1024 + 1)))
        val failure = runCatching {
            projectAudioParts(input, true, true) { _, needsTranscript ->
                assertTrue(needsTranscript)
                null
            }
        }.exceptionOrNull()
        assertTrue(failure is VoiceCallAudioInputException)
    }

    @Test
    fun textOnlyModelProjectsAllAudioButOnlyRequestsAsrForTheLastTurn() = runBlocking {
        val part = UIMessagePart.Audio("data:audio/wav;base64,AA==")
        val result = projectAudioParts(listOf(user(part), user(part)), false, false) { _, latest ->
            if (latest) "新" else "旧"
        }
        assertEquals(listOf("[语音消息] 旧", "[语音消息] 新"), result.map { (it.parts.single() as UIMessagePart.Text).text })
    }
}
