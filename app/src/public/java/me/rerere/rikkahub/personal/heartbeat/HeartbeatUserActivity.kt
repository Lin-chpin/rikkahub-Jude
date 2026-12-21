package me.rerere.rikkahub.personal.heartbeat

import android.content.Context
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.common.android.Logging

/** Records user activity before the next heartbeat is calculated. */
object HeartbeatUserActivity {
    fun record(context: Context, message: UIMessage, assistantId: String?) {
        if (message.role != MessageRole.USER) return

        val store = HeartbeatConfigStore(context, assistantId)
        recordUserMessage(
            message = message,
            nowMillis = System.currentTimeMillis(),
            store = HeartbeatConfigStoreUserActivityAdapter(store),
            scheduleNext = { config, messageAt ->
                HeartbeatScheduler.scheduleNext(
                    context = context,
                    rawConfig = config,
                    intervalAnchorAtMillis = messageAt,
                )
            },
        )
    }

    internal fun recordUserMessage(
        message: UIMessage,
        nowMillis: Long,
        store: HeartbeatUserActivityStore,
        scheduleNext: (HeartbeatConfig, Long) -> Unit,
    ) {
        if (message.role != MessageRole.USER) return

        val messageAt = message.createdAt.toMessageAtMillis()
        val text = message.toText().trim()
        val config = store.read()
        val wasGoodNightActive = store.isGoodNightActive()
        store.setLastUserMessageAt(messageAt)
        store.recordDesireState(store.readDesireState().afterUserMessage(nowMillis))
        when {
            config.enabled && isGoodNightGreeting(text) && goodNightWindowActive(messageAt, nowMillis) -> {
                store.setGoodNightCheckedAt(messageAt)
                store.setGoodNightActive(true)
                store.setGoodNightNoUsageRuns(0)
                Logging.log("Heartbeat", "goodnight=activated:user-message")
            }

            else -> {
                store.setGoodNightActive(false)
                store.setGoodNightNoUsageRuns(0)
                if (wasGoodNightActive) Logging.log("Heartbeat", "goodnight=deactivated:user-message")
            }
        }
        store.clearPendingRetry()
        store.close()

        if (config.enabled) {
            // User activity must move an already-armed alarm as well as update the guard state.
            scheduleNext(config, messageAt)
        }
    }

    fun recordAssistantMessage(
        context: Context,
        message: UIMessage,
        assistantId: String?,
        reschedule: Boolean = true,
    ) {
        val messageAt = heartbeatAssistantMessageAt(message) ?: return

        val store = HeartbeatConfigStore(context, assistantId)
        store.setLastAssistantMessageAt(messageAt)
        val config = store.read()
        store.close()

        if (reschedule && config.enabled) {
            HeartbeatScheduler.scheduleNext(context, config)
        }
    }

    internal fun repairAssistantTimestamp(context: Context, message: UIMessage, assistantId: String) {
        val messageAt = heartbeatAssistantMessageAt(message) ?: return
        val store = HeartbeatConfigStore(context, assistantId)
        try {
            if (store.lastAssistantMessageAt() < messageAt) store.setLastAssistantMessageAt(messageAt)
        } finally {
            store.close()
        }
    }

}

internal fun heartbeatAssistantMessageAt(message: UIMessage): Long? =
    if (message.role == MessageRole.ASSISTANT && message.parts.isNotEmpty()) {
        message.createdAt.toMessageAtMillis()
    } else {
        null
    }

private fun kotlinx.datetime.LocalDateTime.toMessageAtMillis(): Long =
    toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds()

internal interface HeartbeatUserActivityStore {
    fun isGoodNightActive(): Boolean
    fun setLastUserMessageAt(timestampMillis: Long)
    fun readDesireState(): HeartbeatDesireState
    fun recordDesireState(state: HeartbeatDesireState)
    fun setGoodNightActive(active: Boolean)
    fun setGoodNightNoUsageRuns(runs: Int)
    fun setGoodNightCheckedAt(timestampMillis: Long)
    fun read(): HeartbeatConfig
    fun clearPendingRetry()
    fun close()
}

private class HeartbeatConfigStoreUserActivityAdapter(
    private val store: HeartbeatConfigStore,
) : HeartbeatUserActivityStore {
    override fun isGoodNightActive() = store.isGoodNightActive()
    override fun setLastUserMessageAt(timestampMillis: Long) = store.setLastUserMessageAt(timestampMillis)
    override fun readDesireState() = store.readDesireState()
    override fun recordDesireState(state: HeartbeatDesireState) = store.recordDesireState(state)
    override fun setGoodNightActive(active: Boolean) = store.setGoodNightActive(active)
    override fun setGoodNightNoUsageRuns(runs: Int) = store.setGoodNightNoUsageRuns(runs)
    override fun setGoodNightCheckedAt(timestampMillis: Long) = store.setGoodNightCheckedAt(timestampMillis)
    override fun read() = store.read()
    override fun clearPendingRetry() = store.clearPendingRetry()
    override fun close() = store.close()
}
