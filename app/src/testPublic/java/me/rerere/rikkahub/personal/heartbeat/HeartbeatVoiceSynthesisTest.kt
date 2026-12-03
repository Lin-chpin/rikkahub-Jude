package me.rerere.rikkahub.personal.heartbeat

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.ui.UIMessage
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class HeartbeatVoiceSynthesisTest {
    @Test
    fun usesTranscriptWithoutStartingSynthesisWhenDeliveryTimeIsNeeded() = runBlocking {
        val result = synthesizeHeartbeatVoiceReply(
            runDeadline = TestTimeSource().markNow() + 1.seconds,
            synthesize = { error("Synthesis must not start") },
            discard = { error("No synthesized audio to discard") },
        )
        assertNull(result)
    }

    @Test
    fun returnsToDeliveryAfterItsOwnSynthesisTimeout() = runBlocking {
        val transcript = UIMessage.assistant("晚安。")
        val delivered = withTimeout(1_000) {
            synthesizeHeartbeatVoiceReply(
                runDeadline = TestTimeSource().markNow() + 2_050.milliseconds,
                synthesize = { awaitCancellation() },
                discard = { error("No synthesized audio to discard") },
            ) ?: transcript
        }
        assertTrue(delivered === transcript)
    }

    @Test
    fun doesNotTurnAnOwningTimeoutIntoSuccessfulDelivery() = runBlocking {
        val failure = runCatching {
            withTimeout(50) {
                synthesizeHeartbeatVoiceReply(
                    runDeadline = TestTimeSource().markNow() + 5.seconds,
                    synthesize = { awaitCancellation() },
                    discard = { error("No synthesized audio to discard") },
                )
            }
        }.exceptionOrNull()
        assertTrue(failure is TimeoutCancellationException)
    }
}
