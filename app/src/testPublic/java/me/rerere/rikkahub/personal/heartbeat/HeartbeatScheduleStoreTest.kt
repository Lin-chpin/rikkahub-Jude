package me.rerere.rikkahub.personal.heartbeat

import android.content.SharedPreferences
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

class HeartbeatScheduleStoreTest {
    private val values = mutableMapOf<String, String>()
    private val preferences = proxy<SharedPreferences> { method, args ->
        when (method) {
            "getString" -> values[args[0] as String] ?: args[1]
            "edit" -> editor()
            "getAll" -> values.toMap()
            else -> error(method)
        }
    }
    private val store = HeartbeatScheduleStore(preferences, "a")

    @Test
    fun migratesBothLegacyKeysOnceAndKeepsOwnersIsolated() {
        values["plan"] = """{"assistantId":"a","wakeAtMillis":[101]}"""
        values["plan_b"] = """{"assistantId":"b","wakeAtMillis":[300],"repeatIntervalMinutes":5}"""
        val b = HeartbeatScheduleStore(preferences, "b")
        assertEquals(5L, b.list().single().repeatIntervalMinutes)
        assertEquals(300L, b.nextWakeAtMillis())
        val migrated = store.list().single()
        assertTrue(migrated.enabled)
        assertTrue(migrated.id.isNotBlank())
        assertEquals(migrated, HeartbeatScheduleStore(preferences, "a").list().single())
        assertFalse(values.containsKey("plan"))
        assertTrue(values.getValue("plan_a").startsWith("["))
        assertTrue(store.delete(migrated.id))
        assertTrue(store.list().isEmpty())
        assertEquals(300L, b.nextWakeAtMillis())
    }

    @Test
    fun boundPlanSurvivesReloadAndConsumptionButRebindingInvalidatesAnOldAlarm() {
        val chat = kotlin.uuid.Uuid.random()
        val initial = HeartbeatSchedulePlanner().create(
            HeartbeatScheduleRequest("interval", intervalMinutes = 1, count = 2),
            "a", nowMillis = 1L, conversationId = chat,
        )
        store.save(initial)
        val reopened = HeartbeatScheduleStore(preferences, "a")
        assertEquals(chat, reopened.readForAssistant("a")?.boundConversationId())
        assertTrue(reopened.consumeDue("a", 60_001L, initial))
        val remaining = requireNotNull(store.readForAssistant("a"))
        assertEquals(chat, remaining.boundConversationId())
        store.save(remaining.withTarget(null, "latest_chat"), remaining.id)
        assertFalse(reopened.consumeDue("a", 120_001L, remaining))
        assertNull(reopened.list().single().targetConversationId)
    }

    @Test
    fun disabledOrReplacedPlanCannotConsumeASibling() {
        val a = store.save(plan(101L))
        val b = store.save(plan(101L))
        assertNotEquals(a.id, b.id)
        assertEquals(a, store.readForAssistant("a"))
        assertTrue(store.setEnabled(a.id, false))
        assertFalse(store.consumeDue("a", 101L, a))
        assertEquals(b, store.readForAssistant("a"))
        val updated = store.save(plan(303L), b.id)
        assertFalse(store.consumeDue("a", 400L, b))
        assertEquals(303L, store.nextWakeAtMillis())
        assertThrows(IllegalArgumentException::class.java) { store.cancel(null, false) }
        assertTrue(store.cancel(updated.id, false))
        assertNull(store.nextWakeAtMillis())
        assertTrue(store.setEnabled(a.id, true, now = 100L))
        assertEquals(101L, store.nextWakeAtMillis())
        assertTrue(store.cancel(null, true))
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun simultaneousPlansAdvanceIndependentlyAndOnlyOnce() {
        val a = store.save(plan(101L).copy(repeatIntervalMinutes = 1L))
        val b = store.save(plan(101L).copy(wakeAtMillis = listOf(202L, 101L)))
        assertTrue(store.consumeDue("a", 101L, a))
        assertFalse(store.consumeDue("a", 101L, a))
        assertEquals(b, store.readForAssistant("a"))
        assertTrue(store.consumeDue("a", 101L, b))
        assertEquals(202L, store.nextWakeAtMillis())
        assertTrue(store.consumeDue("a", 202L))
        assertEquals(60101L, store.nextWakeAtMillis())
        assertEquals(a.id, store.list().single().id)
    }

    @Test
    fun editorKeepsExactWakeTimesWhenOnlyTheTitleChangesAndCanSwitchRules() {
        val old = plan(101L).copy(wakeAtMillis = listOf(101L, 202L))
        val renamed = old.edited("新标题", ScheduleRule.ONCE, old.valueFor(ScheduleRule.ONCE))
        assertEquals(old.copy(label = "新标题"), renamed)
        val recurring = old.edited("提醒", ScheduleRule.WEEKDAYS, "09:10")
        assertEquals("weekdays", recurring.recurrence)
        assertEquals(550, recurring.recurrenceTimeMinutes)
        assertEquals(1, recurring.wakeAtMillis.size)
        val interval = recurring.edited("喝水", ScheduleRule.INTERVAL, "35")
        assertEquals(35L, interval.repeatIntervalMinutes)
        assertNull(interval.recurrence)
        assertThrows(IllegalArgumentException::class.java) { old.edited("提醒", ScheduleRule.DAILY, "25:10") }
    }

    @Test
    fun staleEditDoesNotReinstateConsumedWake() {
        val old = store.save(plan(101L).copy(wakeAtMillis = listOf(101L, 202L)))
        val renamed = store.save(old.copy(label = "新标题"), old.id, old)
        assertEquals(old.wakeAtMillis, renamed.wakeAtMillis)
        assertTrue(store.consumeDue("a", 101L, renamed))
        assertThrows(IllegalArgumentException::class.java) {
            store.save(renamed.copy(label = "迟到的编辑"), renamed.id, renamed)
        }
        assertEquals(listOf(202L), store.list().single().wakeAtMillis)
    }

    @Test
    fun enablingDoesNotReplayMissedOccurrences() {
        val once = store.save(plan(101L).copy(enabled = false))
        val multiple = store.save(plan(101L).copy(enabled = false, wakeAtMillis = listOf(101L, 303L)))
        val recurring = store.save(plan(101L).copy(enabled = false, repeatIntervalMinutes = 1L))
        assertFalse(store.setEnabled(once.id, true, 202L))
        assertTrue(store.setEnabled(multiple.id, true, 202L))
        assertTrue(store.setEnabled(recurring.id, true, 202L))
        assertEquals(listOf(303L, 60202L), store.list().filter { it.enabled }.flatMap { it.wakeAtMillis })
    }

    @Test
    fun parallelAddsFromIndependentInstancesPreserveBothPlans() {
        val start = CountDownLatch(1)
        val jobs = listOf(101L, 102L).map { time ->
            thread {
                start.await()
                HeartbeatScheduleStore(preferences, "a").save(plan(time))
            }
        }
        start.countDown()
        jobs.forEach { it.join() }
        assertEquals(listOf(101L, 102L), store.list().flatMap { it.wakeAtMillis }.sorted())
    }

    private fun plan(time: Long) = HeartbeatSchedulePlan(assistantId = "a", wakeAtMillis = listOf(time))

    private fun editor(): SharedPreferences.Editor {
        val edits = mutableMapOf<String, String?>()
        lateinit var editor: SharedPreferences.Editor
        editor = proxy { method, args ->
            when (method) {
                "putString" -> editor.also { edits[args[0] as String] = args[1] as String? }
                "remove" -> editor.also { edits[args[0] as String] = null }
                "apply" -> edits.forEach { (key, value) ->
                    if (value == null) values.remove(key) else values[key] = value
                }
                else -> error(method)
            }
        }
        return editor
    }

    private inline fun <reified T> proxy(crossinline call: (String, Array<out Any?>) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
            call(method.name, args.orEmpty())
        } as T
}
