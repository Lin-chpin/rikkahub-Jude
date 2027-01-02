package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.OpenAIAuthType
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.cache.CacheEntry
import me.rerere.rikkahub.data.ai.transformers.PlaceholderTransformer
import me.rerere.rikkahub.data.voice.AudioTranscriptCache
import me.rerere.rikkahub.data.voice.AudioTranscriptRecord
import me.rerere.rikkahub.data.voice.AudioTranscriptState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile
import java.security.MessageDigest

class AudioProjectionTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun subscriptionKeepsAstraRecordingWithoutRequestingTranscription() = runBlocking {
        val subscription = ProviderSetting.OpenAI().switchAuthType(OpenAIAuthType.CHATGPT_SUBSCRIPTION)
        assertTrue(subscription.useResponseApi)
        val astra = Model(modelId = "gpt-6.3-astra")
        val input = listOf(user(UIMessagePart.Text("listen"), recording(16)))
        assertTrue(astra.canSendAudioTo(subscription))
        assertSame(input, projectAudioParts(input, astra.canSendAudioTo(subscription), input.last().id) { _, _ ->
            error("unexpected transcription")
        }.messages)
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
    fun onlyCurrentRecordingsShareTheExactByteLimit() = runBlocking {
        val old = UIMessagePart.Audio("data:audio/wav;base64,AQ==")
        val first = recording(15L * 1024 * 1024 - 1)
        val current = user(first, UIMessagePart.Audio("data:audio/wav;base64,AA=="))
        val input = listOf(user(old), current)
        val result = projectAudioParts(input, true, current.id) { url, latest ->
            assertEquals(old.url, url)
            assertFalse(latest)
            "旧转写"
        }
        assertSame(current, result.messages.last())
        assertEquals(1, result.historyHits)
        assertEquals(2, result.directCount)
        assertEquals(first.url, result.directUrl)
    }

    @Test
    fun historyUsesOnlyTextAndSchedulesEachMissingRecordingOnceWithoutMutatingMessages() = runBlocking {
        val first = UIMessagePart.Audio("data:audio/wav;base64,AA==")
        val second = UIMessagePart.Audio("data:audio/wav;base64,AQ==")
        val latest = recording(15L * 1024 * 1024 - 1)
        val original = listOf(user(first, second, second), user(latest))
        val scheduled = mutableListOf<String>()
        val result = projectAudioParts(original, true, original.last().id, { scheduled += it }) { url, needsTranscript ->
            assertFalse(needsTranscript)
            if (url == first.url) "你好" else " "
        }
        val parts = result.messages.first().parts
        assertEquals("[语音消息] 你好", (parts.first() as UIMessagePart.Text).text)
        assertTrue(parts.drop(1).all { it is UIMessagePart.Text && "暂无转写" in it.text })
        assertEquals(listOf(second.url), scheduled)
        assertEquals(1, result.historyHits)
        assertEquals(2, result.historyMisses)
        assertSame(original.last(), result.messages.last())
        assertSame(first, original.first().parts.first())
        assertSame(second, original.first().parts.last())
    }

    @Test
    fun unavailableHistoryUsesOnlyCachedTextAndNeverBlocksANewMessage() = runBlocking {
        val missing = UIMessagePart.Audio(folder.root.resolve("gone.m4a").toURI().toASCIIString())
        val old = user(missing)
        val current = UIMessage.user("next")
        val input = listOf(old, current)
        for (cached in listOf("旧转写", null)) {
            val result = projectAudioParts(input, true, null) { url, needsTranscript ->
                assertEquals(missing.url, url)
                assertEquals(false, needsTranscript)
                cached
            }
            val text = (result.messages.first().parts.single() as UIMessagePart.Text).text
            assertTrue(text.contains(cached ?: "暂无转写文本"))
            assertSame(current, result.messages.last())
            assertSame(missing, old.parts.single())
        }
        val failure = runCatching {
            projectAudioParts(listOf(current, old), true, old.id) { _, _ -> error("unexpected ASR") }
        }.exceptionOrNull()
        assertTrue(failure is VoiceCallAudioInputException && "无法读取" in failure.chatErrorExplanation())
    }

    @Test
    fun singleSlashFileUriUsesTheSameBudgetAndAcceptsEncodedSpaces() = runBlocking {
        val file = folder.newFile("local voice.wav")
        val part = UIMessagePart.Audio(file.toURI().toASCIIString())
        val input = listOf(user(part))
        RandomAccessFile(file, "rw").use { it.setLength(15L * 1024 * 1024) }
        assertSame(input, projectAudioParts(input, true, input.last().id) { _, _ -> error("unexpected ASR") }.messages)
        RandomAccessFile(file, "rw").use { it.setLength(15L * 1024 * 1024 + 1) }
        val failure = runCatching {
            projectAudioParts(input, true, input.last().id) { _, _ -> error("unexpected ASR") }
        }.exceptionOrNull()
        assertTrue(failure is VoiceCallAudioInputException && "15 MiB" in failure.chatErrorExplanation())
    }

    @Test
    fun oversizedLatestRecordingReportsLimitWithoutStartingAsr() = runBlocking {
        val input = listOf(user(recording(15L * 1024 * 1024 + 1)))
        val failure = runCatching {
            projectAudioParts(input, true, input.last().id) { _, _ -> error("must not silently transcribe") }
        }.exceptionOrNull()
        assertTrue(failure is VoiceCallAudioInputException)
        assertTrue(failure!!.chatErrorExplanation().contains("15 MiB"))
    }

    @Test
    fun textOnlyModelProjectsAllAudioButOnlyRequestsAsrForTheLastTurn() = runBlocking {
        val part = UIMessagePart.Audio("data:audio/wav;base64,AA==")
        val current = user(part)
        val result = projectAudioParts(listOf(user(part), current), false, current.id) { _, latest ->
            if (latest) "新" else "旧"
        }
        assertEquals(listOf("[语音消息] 旧", "[语音消息] 新"), result.messages.map { (it.parts.single() as UIMessagePart.Text).text })
    }

    @Test
    fun transcriptCannotExpandCurrentUserOrDevicePlaceholders() = runBlocking {
        val old = user(UIMessagePart.Audio("file:///old.wav"))
        val input = listOf(old, UIMessage.user("latest private text"))
        val result = projectAudioParts(input, true, null) { _, _ ->
            "{{lastUserMessage}} {battery_level} {{assistant_system_prompt}}"
        }
        val expanded = PlaceholderTransformer.expandMessages(result.messages, "private prompt") { _, _ ->
            error("unexpected placeholder expansion")
        }
        val projected = (expanded.first().parts.single() as UIMessagePart.Text).text
        assertEquals(
            "[语音消息] &#123;&#123;lastUserMessage&#125;&#125; &#123;battery_level&#125; " +
                "&#123;&#123;assistant_system_prompt&#125;&#125;",
            projected,
        )
    }

    @Test
    fun toolStepsKeepOriginalRecordingsForChatAndCallsUntilTranscribed() = runBlocking {
        val part = UIMessagePart.Audio("data:audio/wav;base64,AQ==")
        val input = listOf(user(part))
        for (source in listOf("Normal", "VoiceCall", "Heartbeat", "Other")) {
            val tool = UIMessagePart.Tool("id", "name", "{}", output = listOf(UIMessagePart.Text("ok")))
            val continuation = input + UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool))
            val current = currentAudioMessage(input, source)
            for (messages in listOf(input, continuation)) {
                val direct = source in listOf("Normal", "VoiceCall")
                val result = projectAudioParts(messages, true, current?.id) { _, latest ->
                    assertFalse(latest)
                    null
                }
                assertEquals(if (direct) part.url else null, result.directUrl)
                assertEquals(direct, result.messages.first().parts.single() is UIMessagePart.Audio)
                assertEquals(direct, audioInputPrompt(source, result.directCount > 0) != null)
            }
            val cached = projectAudioParts(continuation, true, current?.id) { _, _ -> "已转写" }
            assertNull(cached.directUrl)
            assertTrue((cached.messages.first().parts.single() as UIMessagePart.Text).text.contains("已转写"))
            assertSame(continuation.last(), cached.messages.last())
        }
    }

    @Test
    fun toolContinuationKeepsPairAndDoesNotUploadToolAudio() = runBlocking {
        val old = user(UIMessagePart.Audio("file:///old.m4a"))
        val tool = UIMessagePart.Tool("id", "name", "{}", output = listOf(UIMessagePart.Audio("file:///tool.m4a")))
        val reply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool))
        val input = listOf(old, reply)
        assertNull(currentAudioMessage(input, "VoiceCall"))
        val enqueued = mutableListOf<String>()
        val result = projectAudioParts(input, true, null, { enqueued += it }) { _, _ -> null }
        assertNull(result.directUrl)
        assertEquals(listOf("file:///old.m4a"), enqueued)
        val projected = result.messages.last().parts.single() as UIMessagePart.Tool
        assertEquals(tool.copy(output = projected.output), projected)
        assertTrue(projected.output.single() is UIMessagePart.Text)
        assertTrue(tool.output.single() is UIMessagePart.Audio)
    }

    @Test
    fun coldFileCacheLoadsByContentAndReusesTranscriptAcrossUris() = runBlocking {
        val upload = folder.newFolder("upload")
        val original = upload.resolve("my recording.m4a").apply { writeText(folder.root.name) }
        val hash = MessageDigest.getInstance("SHA-256").digest(original.readBytes()).joinToString("") { "%02x".format(it) }
        val value = AudioTranscriptRecord("听感：自然\n原话：你好", "inline_model")
        AudioTranscriptCache.transcriptStore(folder.root).saveEntry(hash, CacheEntry(value))
        val disk = AudioTranscriptCache.transcriptStore(folder.root)
        val url = original.toURI().toASCIIString()
        assertTrue(AudioTranscriptCache.isUploadedRecording(folder.root, url))
        val copy = original.copyTo(folder.root.resolve("outside.m4a")).toPath().toUri().toASCIIString()
        assertFalse(AudioTranscriptCache.isUploadedRecording(folder.root, copy))
        val input = listOf(user(UIMessagePart.Audio(url)), UIMessage.user("继续"))
        val result = projectAudioParts(input, true, null, { error("unexpected backfill") }) { key, _ ->
            AudioTranscriptCache.readTranscript(key) { disk.loadEntry(it)?.value }
        }
        assertEquals(1, result.historyHits)
        assertEquals("[语音消息] ${value.text}", (result.messages.first().parts.single() as UIMessagePart.Text).text)
        assertEquals(value.text, AudioTranscriptCache.getTranscriptSync(null, copy))
    }

    @Test
    fun slowBackfillNeverBlocksProjectionOrStartsTwiceAndFailureRequiresExplicitRetry() = runBlocking {
        val url = recording(3).url
        val alias = folder.root.resolve("sample voice.wav").copyTo(folder.root.resolve("copy.wav")).toURI().toASCIIString()
        assertNull(AudioTranscriptCache.getTranscriptSync(null, url))
        assertNull(AudioTranscriptCache.getTranscriptSync(null, alias))
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var job: Job? = null
        val result = withTimeout(5_000L) {
            projectAudioParts(listOf(user(UIMessagePart.Audio(url))), true, null, { key ->
                job = AudioTranscriptCache.scheduleTranscript(key, this@runBlocking, history = true) {
                    started.complete(Unit)
                    finish.await()
                    null
                }
            }) { _, _ -> null }.also { started.await() }
        }
        assertEquals(1, result.historyMisses)
        assertNull(AudioTranscriptCache.scheduleTranscript(url, this, history = true) { error("duplicate") })
        assertNull(AudioTranscriptCache.scheduleTranscript(alias, this, history = true) { error("duplicate content") })
        finish.complete(Unit)
        requireNotNull(job).join()
        assertTrue(AudioTranscriptCache.getState(url) is AudioTranscriptState.Failed)
        assertNull(AudioTranscriptCache.scheduleTranscript(url, this, history = true) { error("automatic retry") })
        requireNotNull(AudioTranscriptCache.scheduleTranscript(url, this, history = false) {
            AudioTranscriptRecord("补转写", "asr")
        }).join()
        assertEquals(AudioTranscriptState.Ready("补转写", "asr"), AudioTranscriptCache.getState(url))
    }

    @Test
    fun cancelledBackfillReleasesReservationEvenWhenCancelledBeforeStart() = runBlocking {
        val url = recording(4).url
        AudioTranscriptCache.markWaitingForAi(url)
        assertNull(AudioTranscriptCache.scheduleTranscript(url, this, history = true) { error("inline owner") })
        AudioTranscriptCache.clearWaitingForAi(url)
        val stopped = CoroutineScope(Job().apply { cancel() })
        requireNotNull(AudioTranscriptCache.scheduleTranscript(url, stopped, history = true) { error("cancelled") }).join()
        assertSame(AudioTranscriptState.Idle, AudioTranscriptCache.getState(url))
        val running = CompletableDeferred<Unit>()
        val job = AudioTranscriptCache.scheduleTranscript(url, this, history = true) {
            running.complete(Unit)
            awaitCancellation()
        }
        withTimeout(5_000L) { running.await() }
        requireNotNull(job).cancelAndJoin()
        assertSame(AudioTranscriptState.Idle, AudioTranscriptCache.getState(url))
        requireNotNull(AudioTranscriptCache.scheduleTranscript(url, this, history = true) { null }).join()
    }

    @Test
    fun cancelledLookupDoesNotScheduleEarlierMisses() = runBlocking {
        val input = listOf(user(UIMessagePart.Audio("a"), UIMessagePart.Audio("b")))
        val stop = CancellationException("stop")
        val failure = runCatching {
            projectAudioParts(input, true, null, { error("cancelled request") }) { url, _ ->
                if (url == "b") throw stop
                null
            }
        }.exceptionOrNull()
        assertSame(stop, failure)
    }
}
