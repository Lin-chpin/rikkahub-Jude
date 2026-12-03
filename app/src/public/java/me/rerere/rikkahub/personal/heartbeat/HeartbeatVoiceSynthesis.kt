package me.rerere.rikkahub.personal.heartbeat

import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.ui.UIMessage
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark

private val deliveryReserve = 2.seconds

internal suspend fun synthesizeHeartbeatVoiceReply(
    runDeadline: TimeMark,
    synthesize: suspend () -> UIMessage,
    discard: suspend (UIMessage) -> Unit,
): UIMessage? {
    // The transcript is already available. Leave time to save it if synthesis stalls.
    val synthesisBudget = -runDeadline.elapsedNow() - deliveryReserve
    var reply: UIMessage? = null
    var completed = false
    try {
        completed = withTimeoutOrNull(synthesisBudget) {
            reply = synthesize()
            true
        } == true
        return reply.takeIf { completed }
    } finally {
        if (!completed) reply?.let { discard(it) }
    }
}
