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
        val wasGoodNightActive = store.isGoodNightActive()
        store.setLastUserMessageAt(messageAt)
        store.recordDesireState(store.readDesireState().afterUserMessage(nowMillis))
        when {
            text.contains(GOOD_NIGHT_MARKER) -> {
                store.setGoodNightActive(true)
                store.setGoodNightNoUsageRuns(0)
                Logging.log("Heartbeat", "goodnight=activated:user-message")
            }

            wasGoodNightActive -> {
                store.setGoodNightActive(false)
                store.setGoodNightNoUsageRuns(0)
                Logging.log("Heartbeat", "goodnight=deactivated:user-message")
            }
        }
        val config = store.read()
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
        if (message.role != MessageRole.ASSISTANT || message.toText().isBlank()) return

        val store = HeartbeatConfigStore(context, assistantId)
        store.setLastAssistantMessageAt(message.createdAt.toMessageAtMillis())
        val config = store.read()
        store.close()

        if (reschedule && config.enabled) {
            HeartbeatScheduler.scheduleNext(context, config)
        }
    }

    private fun kotlinx.datetime.LocalDateTime.toMessageAtMillis(): Long =
        toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds()

    private const val GOOD_NIGHT_MARKER = "晚安"
}

internal interface HeartbeatUserActivityStore {
    fun isGoodNightActive(): Boolean
    fun setLastUserMessageAt(timestampMillis: Long)
    fun readDesireState(): HeartbeatDesireState
    fun recordDesireState(state: HeartbeatDesireState)
    fun setGoodNightActive(active: Boolean)
    fun setGoodNightNoUsageRuns(runs: Int)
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
    override fun read() = store.read()
    override fun clearPendingRetry() = store.clearPendingRetry()
    override fun close() = store.close()
}
