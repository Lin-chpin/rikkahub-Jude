package me.rerere.rikkahub.personal.heartbeat

import android.content.Context
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

/** Shared tool for managing wake plans; the master switch controls execution, not tool availability. */
class HeartbeatScheduleTool(
    private val context: Context,
    private val assistantId: Uuid?,
    private val conversationId: Uuid? = null,
) {
    val tool: Tool = Tool(
        name = NAME,
        description = """
            Control when the private heartbeat wakes up. The same scheduling tool is available in chat and live heartbeat requests.
            Proactive trigger rule: whenever the user mentions a future todo at a specific time, a periodic/recurring reminder
            (such as changing pillowcases, taking medicine, interviews, or bedtime reminders), or an agreed-upon time to check in
            or reach back out, PROACTIVELY call this tool to set a one-time or recurring alarm without waiting for an explicit command.
            Use add or set without id to create an independent plan. Include a short label describing the reminder.
            Use list or status to inspect plans. Use set with an existing id to edit that plan only.
            Use cancel with id to delete one plan. Set all=true only if the user wants to cancel every plan.
            Set trigger_type=once for a one-time plan. For mode=at provide an ISO timestamp in at. For
            mode=interval provide interval_minutes; count creates that many one-time future wakes. For
            trigger_type=recurring and mode=interval, the heartbeat repeats at that interval. For
            trigger_type=recurring and mode=calendar, use recurrence=daily or recurrence=weekdays and a local
            time such as 21:00. This supports schedules such as every night or every workday.
            For mode=random_window provide window_start, window_end, and count; the app chooses that many random
            future wake times inside the window. Existing callers may use repeat=true for interval repetition.
            Scope is optional. Use current_chat to keep a reminder in this chat, or latest_chat to follow this
            assistant's most recently active chat. By default, a one-time plan stays in this chat if available
            and its first wake is within two hours. Later and recurring plans default to latest_chat.
            The schedule is autonomous and is not limited by the normal heartbeat min/max interval settings.
            A relative or one-time wake preserves the regular heartbeat schedule. A recurring calendar wake
            such as daily at 04:00 remains anchored to that clock time and fires even when the app is already open.
            The heartbeat master switch still controls whether background execution is enabled.
        """.trimIndent().replace("\n", " "),
        needsApproval = false,
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("action", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray {
                            add("add")
                            add("set")
                            add("list")
                            add("status")
                            add("cancel")
                        })
                    })
                    put("id", buildJsonObject {
                        put("type", "string")
                        put("description", "Existing plan id from list, for set or cancel")
                    })
                    put("label", buildJsonObject {
                        put("type", "string")
                        put("description", "Short reminder title in the user's language")
                    })
                    put("all", buildJsonObject {
                        put("type", "boolean")
                        put("description", "Cancel all plans for this assistant")
                    })
                    put("mode", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray {
                            add(HeartbeatSchedulePlanner.MODE_AT)
                            add(HeartbeatSchedulePlanner.MODE_INTERVAL)
                            add(HeartbeatSchedulePlanner.MODE_RANDOM_WINDOW)
                            add(HeartbeatSchedulePlanner.MODE_CALENDAR)
                        })
                    })
                    put("trigger_type", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray {
                            add(HeartbeatSchedulePlanner.TRIGGER_ONCE)
                            add(HeartbeatSchedulePlanner.TRIGGER_RECURRING)
                        })
                        put("description", "Whether this is a one-time or recurring schedule")
                    })
                    put("scope", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray {
                            add(HeartbeatSchedulePlanner.SCOPE_CURRENT_CHAT)
                            add(HeartbeatSchedulePlanner.SCOPE_LATEST_CHAT)
                        })
                        put("description", "Keep the reminder in this chat or follow this assistant's latest active chat")
                    })
                    put("at", buildJsonObject {
                        put("type", "string")
                        put("description", "Future ISO-8601 timestamp for mode=at")
                    })
                    put("window_start", buildJsonObject {
                        put("type", "string")
                        put("description", "ISO-8601 start timestamp for mode=random_window")
                    })
                    put("window_end", buildJsonObject {
                        put("type", "string")
                        put("description", "ISO-8601 end timestamp for mode=random_window")
                    })
                    put("interval_minutes", buildJsonObject {
                        put("type", "integer")
                        put("description", "Positive interval in minutes for mode=interval")
                    })
                    put("count", buildJsonObject {
                        put("type", "integer")
                        put("description", "Number of future wakes (1 to ${HeartbeatSchedulePlanner.MAX_WAKE_COUNT}); required for random_window")
                    })
                    put("repeat", buildJsonObject {
                        put("type", "boolean")
                        put("description", "Legacy alias for trigger_type=recurring with mode=interval")
                    })
                    put("recurrence", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray {
                            add(HeartbeatSchedulePlanner.RECURRENCE_DAILY)
                            add(HeartbeatSchedulePlanner.RECURRENCE_WEEKDAYS)
                        })
                        put("description", "Calendar recurrence for mode=calendar")
                    })
                    put("time", buildJsonObject {
                        put("type", "string")
                        put("description", "Local time in HH:mm format for mode=calendar")
                    })
                },
                required = listOf("action"),
            )
        },
        execute = { arguments -> execute(arguments.jsonObject) },
    )

    private fun execute(arguments: kotlinx.serialization.json.JsonObject): List<UIMessagePart> {
        requireNotNull(assistantId) { "No assistant selected" }
        val id = arguments["id"]?.jsonPrimitive?.contentOrNull
        val action = arguments["action"]?.jsonPrimitive?.contentOrNull?.lowercase()
        return when (action) {
            "set", "add" -> {
                require(action == "set" || id == null) { "Use set to edit by id" }
                setPlan(arguments, id)
            }
            "list", "status" -> listOf(resultPayload(statusPayload()))
            "cancel" -> {
                val store = HeartbeatScheduleStore(context, assistantId.toString())
                val cancelled = store.cancel(id, arguments["all"]?.jsonPrimitive?.booleanOrNull == true)
                if (cancelled) HeartbeatScheduler.planChanged(context, assistantId.toString())
                listOf(resultPayload(buildJsonObject {
                    put("success", cancelled)
                    put("cancelled", cancelled)
                }))
            }
            else -> error("action must be add, set, list, status, or cancel")
        }
    }

    private fun setPlan(arguments: kotlinx.serialization.json.JsonObject, id: String?): List<UIMessagePart> {
        val legacyRepeat = arguments["repeat"]?.jsonPrimitive?.booleanOrNull == true
        val request = HeartbeatScheduleRequest(
            mode = arguments["mode"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            at = arguments["at"]?.jsonPrimitive?.contentOrNull,
            windowStart = arguments["window_start"]?.jsonPrimitive?.contentOrNull,
            windowEnd = arguments["window_end"]?.jsonPrimitive?.contentOrNull,
            intervalMinutes = arguments["interval_minutes"]?.jsonPrimitive?.longOrNull,
            count = arguments["count"]?.let { it.jsonPrimitive.intOrNull ?: error("Invalid count") },
            repeat = legacyRepeat,
            triggerType = arguments["trigger_type"]?.jsonPrimitive?.contentOrNull
                ?: if (legacyRepeat) HeartbeatSchedulePlanner.TRIGGER_RECURRING
                else HeartbeatSchedulePlanner.TRIGGER_ONCE,
            recurrence = arguments["recurrence"]?.jsonPrimitive?.contentOrNull,
            time = arguments["time"]?.jsonPrimitive?.contentOrNull,
            scope = arguments["scope"]?.let { requireNotNull(it.jsonPrimitive.contentOrNull) { "Invalid scope" } },
        )
        val store = HeartbeatScheduleStore(context, assistantId?.toString())
        val candidate = HeartbeatSchedulePlanner().create(request, assistantId?.toString(), conversationId = conversationId)
        val label = arguments["label"]?.jsonPrimitive?.contentOrNull?.trim()?.take(120)?.ifBlank { null }
            ?: id?.let { store.list().find { plan -> plan.id == it }?.label }
            ?: candidate.label
        val plan = store.save(candidate.copy(label = label), id)
        HeartbeatScheduler.planChanged(context, assistantId?.toString())
        return listOf(resultPayload(buildJsonObject {
            statusPayload(plan).forEach { (key, value) -> put(key, value) }
            put("success", true)
            put("replaced", id != null)
        }))
    }

    private fun statusPayload(selected: HeartbeatSchedulePlan? = null) = buildJsonObject {
        val plans = HeartbeatScheduleStore(context, assistantId?.toString()).list()
        val configStore = HeartbeatConfigStore(context)
        val enabled = try {
            assistantId?.let { configStore.readForAssistant(it.toString()).enabled } == true
        } finally {
            configStore.close()
        }
        put("heartbeat_enabled", enabled)
        put("scheduled", plans.any { it.enabled })
        put("plans", buildJsonArray { plans.forEach { add(it.scheduleToolPayload()) } })
        val highlighted = selected ?: plans.filter { it.enabled }.minByOrNull { it.wakeAtMillis.minOrNull() ?: Long.MAX_VALUE }
        highlighted?.let {
            it.scheduleToolPayload().forEach { (key, value) -> put(key, value) }
        }
    }

    private fun resultPayload(payload: kotlinx.serialization.json.JsonObject): UIMessagePart.Text =
        UIMessagePart.Text(payload.toString())

    companion object {
        const val NAME = "heartbeat_schedule"
    }
}

internal fun HeartbeatSchedulePlan.scheduleToolPayload() = buildJsonObject {
    put("id", id)
    put("label", label)
    put("enabled", enabled)
    put("trigger_type", if (repeatIntervalMinutes != null || recurrence != null) {
        HeartbeatSchedulePlanner.TRIGGER_RECURRING
    } else {
        HeartbeatSchedulePlanner.TRIGGER_ONCE
    })
    put("assistant_id", assistantId)
    put("scope", if (boundConversationId() != null) {
        HeartbeatSchedulePlanner.SCOPE_CURRENT_CHAT
    } else {
        HeartbeatSchedulePlanner.SCOPE_LATEST_CHAT
    })
    put("next_wake_at_ms", wakeAtMillis.minOrNull() ?: 0L)
    put("wake_times_ms", buildJsonArray { wakeAtMillis.forEach(::add) })
    repeatIntervalMinutes?.let { put("repeat_interval_minutes", it) }
    recurrence?.let { put("recurrence", it) }
    recurrenceTimeMinutes?.let { put("time_minutes", it) }
}
