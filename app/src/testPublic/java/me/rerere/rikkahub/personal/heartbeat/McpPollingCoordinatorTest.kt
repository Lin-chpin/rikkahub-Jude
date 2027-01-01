package me.rerere.rikkahub.personal.heartbeat

import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.*
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class McpPollingCoordinatorTest {
    private val queue = McpPollingCoordinator(0)
    private val text = UIMessagePart.Text("字幕")
    private val yes = buildJsonObject { put("open-watch-cinema/bridgeHasMaterial", true) }

    @Test fun emptyNewRoomGetsItsOwnIdleWindowAfterLongActiveSession() {
        fun tick(room: String, material: Boolean) = buildJsonObject {
            put("sessionId", room)
            put("hasMaterial", material)
        }
        val switched = 20 * 60_000L
        queue.accept(tick("a", true), listOf(text), 0)
        queue.accept(tick("b", false), emptyList(), switched)
        assertNull(queue.session)
        assertEquals(switched + WATCH_IDLE_MS, queue.deadline)
        queue.accept(tick("b", false), emptyList(), switched + 30_000)
        assertEquals(switched + WATCH_IDLE_MS, queue.deadline)
        queue.accept(tick("b", true), listOf(text), switched + 60_000)
        assertEquals(switched + 60_000 + MAX_POLLING_DURATION_MS, queue.deadline)
        queue.accept(tick("b", false), emptyList(), switched + 90_000)
        queue.accept(tick("b", true), listOf(text), switched + 120_000)
        assertEquals(switched + 90_000 + MAX_POLLING_DURATION_MS, queue.deadline)
    }

    @Test fun standbyDeadlineStartsAtActivationAndDoesNotSlideWithEmptyTicks() {
        val waiting = McpPollingCoordinator(100)
        val empty = buildJsonObject { put("hasMaterial", false) }
        assertEquals(100 + WATCH_IDLE_MS, waiting.deadline)
        waiting.accept(empty, emptyList(), WATCH_IDLE_MS)
        assertEquals(100 + WATCH_IDLE_MS, waiting.deadline)
        waiting.accept(yes, listOf(text), WATCH_IDLE_MS + 1)
        assertEquals(WATCH_IDLE_MS + 1 + MAX_POLLING_DURATION_MS, waiting.deadline)
        waiting.accept(empty, emptyList(), WATCH_IDLE_MS + 2)
        assertEquals(2 * WATCH_IDLE_MS + 2, waiting.deadline)
    }

    @Test
    fun invalidBindingCannotTransferBufferedPartsOrCardToNextSession() {
        fun tick(id: String) = buildJsonObject {
            put("sessionId", id)
            put("hasMaterial", true)
        }
        queue.accept(tick("first"), listOf(text), 0)
        val first = requireNotNull(queue.session)
        first.bind(Uuid.random())
        first.cardSaved = true
        assertTrue(runCatching { first.bind(Uuid.random()) }.isFailure)
        queue.stopUntilNextSession()
        assertFalse(queue.accept(tick("first"), listOf(text), 1))
        assertNull(queue.session)
        val next = UIMessagePart.Text("second")
        assertTrue(queue.accept(tick("next"), listOf(next), 2))
        val second = requireNotNull(queue.session)
        assertNotEquals(first.taskId, second.taskId)
        assertFalse(second.cardSaved)
        assertNull(second.boundConversationId)
        second.bind(Uuid.random())
        assertEquals(listOf(next), queue.take(2, true))
    }

    @Test
    fun noMaterialDoesNotScheduleInference() {
        assertFalse(queue.accept(null, listOf(text)))
        assertFalse(queue.accept(buildJsonObject { put("open-watch-cinema/bridgeHasMaterial", false) }, listOf(text)))
        assertNull(queue.take(0, true))
        assertEquals(10L, queue.pollSeconds)
        assertEquals(30L, queue.inferenceSeconds)
    }

    @Test
    fun emptyTicksClearFailuresButDoNotEstablishPlayback() {
        queue.failed()
        assertFalse(queue.accept(yes, emptyList()))
        assertFalse(queue.accept(yes, listOf(UIMessagePart.Text(" "))))
        assertEquals(0, queue.failures)
        assertEquals(0, queue.successfulTicks)
        repeat(20) { queue.failed() }
        val reason = requireNotNull(queue.stopReason(1))
        assertTrue(queue.silentPause(reason))
        assertFalse(queue.silentPause("expired_3h"))
    }

    @Test
    fun mergesInOrderAcrossBusyTicksAndRestoresFailedBatch() {
        queue.accept(yes, listOf(text))
        assertNull(queue.take(0, false))
        val first = requireNotNull(queue.take(0, true))
        val images = (1..6).map { UIMessagePart.Image("data:image/png;base64," + it) }
        queue.accept(yes, images + UIMessagePart.Text("后来"))
        queue.restore(first)
        assertTrue(queue.ready(1))
        queue.accept(null, emptyList())
        assertEquals(listOf(text) + images.takeLast(2) + UIMessagePart.Text("后来"), queue.take(30000, true))
        assertNull(queue.take(60000, true))
    }

    @Test
    fun cooldownBeginsWhenSuccessfulInferenceFinishesOnly() {
        for (outcome in PollResult.entries) {
            val q = McpPollingCoordinator(0)
            val meta = buildJsonObject { put("hasMaterial", true); put("minInferenceIntervalSec", 10) }
            q.accept(meta, listOf(text), 0)
            val first = requireNotNull(q.take(0, true))
            q.accept(meta, listOf(text), 24_000)
            q.finishInference(outcome, first, 25_000)
            assertEquals(0L, q.lastInference)
            if (outcome == PollResult.PASS || outcome == PollResult.REPLIED) {
                assertNull(q.take(34_999, true))
                assertNotNull(q.take(35_000, true))
            } else if (outcome == PollResult.BUSY) {
                assertNull(q.take(29_999, true))
                assertEquals(listOf(text), q.take(30_000, true))
            } else {
                assertNotNull(q.take(25_000, true))
            }
        }
    }

    @Test
    fun failedBatchRetainsOriginalAgeAndEvenTheLastFrameExpires() {
        val frames = (1..4).map { UIMessagePart.Image("frame$it") }
        queue.accept(yes, frames.take(2), 0)
        val failed = requireNotNull(queue.take(1, true))
        queue.accept(yes, listOf(frames[2]), 10_000)
        queue.finishInference(PollResult.FAILED, failed, 20_001)
        assertEquals(2, queue.images)
        assertEquals(listOf(frames[2]), queue.take(20_001, true))
        assertEquals(1, queue.staleImagesDropped)
        queue.accept(yes, frames, 30_000)
        assertNull(queue.take(45_001, true))
        assertEquals(2, queue.staleImagesDropped)
        queue.accept(yes, frames, 60_000)
        assertEquals(frames.takeLast(2), queue.take(75_000, true))
        assertEquals(0, queue.staleImagesDropped)
    }

    @Test
    fun textsRespectCountAgeAndCharacterLimitsWithoutEmptyInference() {
        val notes = (1..18).map { UIMessagePart.Text("note$it") }
        queue.accept(yes, notes, 0)
        assertEquals(notes.takeLast(16), queue.take(30_000, true))
        queue.accept(yes, listOf(text), 61_000)
        assertNull(queue.take(91_001, true))
        assertEquals(30_000L, queue.lastInference)
        queue.accept(yes, listOf(text, UIMessagePart.Text("x" + "y".repeat(8000))), 122_000)
        assertEquals(listOf(UIMessagePart.Text("y".repeat(8000))), queue.take(122_000, true))
    }

    @Test
    fun explicitEndWinsOverMaterialAndClearsOldSessionImmediately() {
        for (prefix in listOf("", "open-watch-cinema/")) {
            for (key in listOf("sessionEnded", "roomActive", "sessionActive")) {
                queue.accept(yes, listOf(text), 1)
                assertNotNull(queue.session)
                val end = buildJsonObject {
                    put(prefix + key, key == "sessionEnded")
                    put("hasMaterial", true)
                }
                assertFalse(queue.accept(end, listOf(text), 2))
                assertNull(queue.session)
                assertNull(queue.activeWatchStartedAt)
                assertEquals(0, queue.texts)
                assertFalse(queue.accept(end, listOf(text), 3))
                assertNull(queue.session)
            }
        }
    }

    @Test
    fun metadataOverridesAndClampsBothIntervals() {
        fun intervals(seconds: Int) = buildJsonObject {
            put("open-watch-cinema/pollIntervalSec", seconds)
            put("open-watch-cinema/minInferenceIntervalSec", seconds)
        }
        queue.accept(intervals(67), emptyList())
        assertEquals(67L, queue.pollSeconds)
        assertEquals(67L, queue.inferenceSeconds)
        queue.accept(intervals(-2), emptyList())
        assertEquals(2L, queue.pollSeconds)
        assertEquals(1L, queue.inferenceSeconds)
    }

    @Test
    fun genericFieldsTakePriorityAndFastTicksOnlyRunInAnActiveSession() {
        val now = System.currentTimeMillis()
        val meta = buildJsonObject {
            put("pollTool", true)
            put("hasMaterial", true)
            put("open-watch-cinema/bridgeHasMaterial", false)
            put("pollIntervalSec", 2)
            put("open-watch-cinema/pollIntervalSec", 90)
            put("minInferenceIntervalSec", 5)
            put("sessionId", "work")
            put("sessionTitle", "自动任务")
            put("open-watch-cinema/movieTitle", "旧标题")
        }
        assertTrue(isMcpPollTool("inspect", meta))
        assertTrue(isMcpPollTool("open_watch_cinema_tick", null))
        assertTrue(isMcpPollTool("other", buildJsonObject { put("open-watch-cinema/pollTool", true) }))
        assertFalse(isMcpPollTool("other", buildJsonObject {
            put("pollTool", false)
            put("open-watch-cinema/pollTool", true)
        }))
        assertTrue(queue.accept(meta, listOf(text), now))
        assertEquals("generic", queue.protocolFormat)
        assertEquals(2L, queue.backoffPollSec)
        assertEquals(5L, queue.inferenceSeconds)
        assertEquals("自动任务", queue.session?.title)
        val batch = requireNotNull(queue.take(now, true))
        queue.finishInference(PollResult.PASS, batch, now)
        queue.accept(meta, listOf(text), now + 2000)
        assertNull(queue.take(now + 4999, true))
        val second = requireNotNull(queue.take(now + 5000, true))
        queue.finishInference(PollResult.PASS, second, now + 6000)
        val urgent = UIMessagePart.Text("用户弹幕：现在呢")
        queue.accept(meta, listOf(urgent), now + 7000)
        assertNull(queue.take(now + 8999, true))
        assertEquals(listOf(urgent), queue.take(now + 9000, true))
        queue.accept(no, emptyList(), now + 11000)
        assertFalse(queue.resetIfIdle(now + 11000 + WATCH_IDLE_MS - 1))
        assertTrue(queue.resetIfIdle(now + 11000 + WATCH_IDLE_MS))
        assertNull(queue.taskId)
        assertEquals(30L, queue.backoffPollSec)
    }

    @Test
    fun switchingIdsDiscardsPreviousMaterialAndResetsInferenceGate() {
        val legacy = buildJsonObject {
            put("open-watch-cinema/bridgeHasMaterial", true)
            put("open-watch-cinema/sessionId", "one")
            put("open-watch-cinema/movieTitle", "第一场")
        }
        queue.accept(legacy, listOf(text), 0)
        val first = requireNotNull(queue.taskId)
        assertEquals("legacy_cinema", queue.protocolFormat)
        assertEquals("第一场", queue.session?.title)
        assertNotNull(queue.take(0, true))
        queue.accept(yes, listOf(text), 100)
        assertEquals(first, queue.taskId)
        val next = UIMessagePart.Text("next")
        queue.accept(buildJsonObject {
            put("hasMaterial", true)
            put("sessionId", "two")
        }, listOf(next), 200)
        assertNotEquals(first, requireNotNull(queue.taskId))
        assertNull(queue.session?.title)
        assertEquals(listOf(next), queue.take(200, true))
        queue.accept(buildJsonObject {
            put("hasMaterial", false)
            put("sessionId", "three")
        }, emptyList(), 300)
        assertNull(queue.taskId)
        assertNull(queue.activeWatchStartedAt)
    }

    @Test
    fun onlyANewSessionCanResumeExpiredPollingWithoutAnIdleBreak() {
        fun tick(id: String) = buildJsonObject {
            put("sessionId", id)
            put("hasMaterial", true)
            put("pollIntervalSec", 2)
        }
        queue.accept(tick("first"), listOf(text), 0)
        val id = queue.taskId
        assertTrue(queue.expired(MAX_POLLING_DURATION_MS))
        queue.discardExpiredBatch()
        assertEquals(0, queue.texts)
        assertFalse(queue.accept(tick("first"), listOf(text), MAX_POLLING_DURATION_MS + 1))
        assertNull(queue.taskId)
        assertEquals(30L, queue.backoffPollSec)
        val now = System.currentTimeMillis()
        assertTrue(queue.accept(tick("second"), listOf(text), now))
        assertNotEquals(id, queue.taskId)
        assertEquals(2L, queue.backoffPollSec)
        assertEquals(listOf(text), queue.take(now, true))
    }

    @Test
    fun expirationAndConsecutiveFailuresBlockFurtherInference() {
        repeat(19) { queue.failed() }
        assertNull(queue.stopReason(1))
        queue.accept(yes, listOf(text), 0)
        assertEquals(0, queue.failures)
        assertNull(queue.stopReason(10799999))
        assertEquals("expired_3h", queue.stopReason(10800000))
        assertNull(queue.take(10800000, true))
        repeat(20) { queue.failed() }
        assertEquals("consecutive_failures", queue.stopReason(1))
        assertEquals(1, queue.successfulTicks)
        val reason = requireNotNull(queue.stopReason(1))
        assertFalse(queue.silentPause(reason))
        assertNull(queue.take(1, true))
    }

    private val no = buildJsonObject { put("open-watch-cinema/bridgeHasMaterial", false) }

    @Test
    fun standbyAndShortIntermissionsSpendNoWatchTime() {
        val start = MAX_POLLING_DURATION_MS * 2
        queue.accept(no, emptyList(), 0)
        queue.accept(no, emptyList(), start)
        assertNull(queue.activeWatchStartedAt)
        assertNull(queue.stopReason(start))
        assertEquals(30L, queue.backoffPollSec)
        queue.accept(yes, listOf(text), start)
        assertEquals(start, queue.activeWatchStartedAt)
        queue.accept(no, emptyList(), start + 100)
        assertEquals(listOf(text), queue.take(start + 200, true))
        assertNull(queue.take(start + 201, true))
        queue.accept(yes, listOf(text), start + 300)
        val end = start + MAX_POLLING_DURATION_MS + 200
        assertNull(queue.stopReason(end - 1))
        assertEquals("expired_3h", queue.stopReason(end))
        assertFalse(queue.accept(yes, listOf(text), end + WATCH_IDLE_MS))
    }

    @Test
    fun continuousIdleResetsExpiredWatchAndDiscardsOldFrames() {
        queue.accept(yes, listOf(text), 0)
        val end = MAX_POLLING_DURATION_MS
        queue.accept(no, emptyList(), end)
        queue.failed("remote_tool", end + 10)
        val next = end + WATCH_IDLE_MS
        assertFalse(queue.resetIfIdle(next - 1))
        assertTrue(queue.resetIfIdle(next))
        assertFalse(queue.resetIfIdle(next + 1))
        assertNull(queue.activeWatchStartedAt)
        assertEquals(0, queue.texts)
        assertTrue(queue.accept(yes, listOf(text), next))
        assertEquals(next, queue.activeWatchStartedAt)
        assertNull(queue.stopReason(next + end - 1))
        assertEquals("expired_3h", queue.stopReason(next + end))
    }

    @Test
    fun requiresOneEligibleAssistantAndAnUnrestrictedTool() {
        val tick = McpTool(name = "open_watch_cinema_tick")
        val server = McpServerConfig.SseTransportServer(commonOptions = McpCommonOptions(tools = listOf(tick)))
        val first = Assistant(mcpServers = setOf(server.id))
        val second = first.copy(id = Uuid.random())
        val settings = Settings(assistantId = second.id, assistants = listOf(first, second), mcpServers = listOf(server))
        val selected = pollTargets(settings)
        assertEquals(listOf(PollTarget(server.id, tick.name)), selected)
        assertEquals(selected, pollTargets(settings.copy(assistantId = first.id)))
        assertEquals(selected, pollTargets(settings.copy(assistants = listOf(first))))
        assertTrue(pollTargets(settings.copy(assistants = listOf(first.copy(mcpServers = emptySet())))).isEmpty())
        for (blocked in listOf(tick.copy(enable = false), tick.copy(needsApproval = true))) {
            val disabled = server.copy(commonOptions = McpCommonOptions(tools = listOf(blocked)))
            assertTrue(pollTargets(settings.copy(mcpServers = listOf(disabled))).isEmpty())
        }
        assertTrue(pollTargets(settings.copy(mcpServers = emptyList())).isEmpty())
    }

    @Test
    fun remoteNotReadyBacksOffWithoutSpendingNetworkFailures() {
        repeat(19) { queue.failed() }
        repeat(25) { index ->
            queue.failed(pollingErrorCategory(me.rerere.rikkahub.data.ai.ToolExecutionException("remote_tool", "not ready")))
            assertEquals(30L, queue.backoffPollSec)
            assertEquals(0, queue.failures)
            assertNull(queue.stopReason(index.toLong()))
        }
        assertFalse(queue.accept(null, emptyList()))
        assertEquals(30L, queue.backoffPollSec)
        assertTrue(queue.accept(yes, listOf(text)))
        assertEquals(10L, queue.backoffPollSec)
        repeat(20) { queue.failed("timeout") }
        assertEquals("consecutive_failures", queue.stopReason(1000))
    }

    @Test
    fun busyRestoresOneShotCompletionUntilUserIsIdleWithoutAnotherMaterialTick() {
        val done = UIMessagePart.Text("bridge task completed")
        queue.accept(yes, listOf(done), 0)
        val batch = requireNotNull(queue.take(1, true))
        queue.accept(yes, listOf(done.copy()), 10)
        val result = PollResult.REPLIED.afterCommit(delivered = false)
        assertEquals("inference_skipped_busy", queue.finishInference(result, batch, 100))
        queue.accept(buildJsonObject { put("hasMaterial", false) }, emptyList(), 101)
        assertNull(queue.take(5099, true))
        assertNull(queue.take(20_000, false))
        val retry = requireNotNull(queue.take(21_000, true))
        assertEquals(listOf(done), retry)
        queue.finishInference(PollResult.REPLIED.afterCommit(true), retry, 22_000)
        assertFalse(queue.hasPendingWork)
        assertNull(queue.take(120_000, true))
    }

    @Test
    fun busyIsBoundedAndCannotReviveAnEndedSession() {
        queue.accept(yes, listOf(text, text), 0)
        repeat(4) { round ->
            val now = round * 6000L
            val batch = requireNotNull(queue.take(now, true))
            queue.finishInference(PollResult.BUSY, batch, now)
            queue.finishInference(PollResult.BUSY, batch, now)
            assertEquals(if (round == 3) 0 else 1, queue.texts)
        }
        queue.accept(yes, listOf(text), 30_000)
        val last = requireNotNull(queue.take(30_000, true))
        queue.stopUntilNextSession()
        queue.finishInference(PollResult.BUSY, last, 30_001)
        assertFalse(queue.hasPendingWork)
    }

    @Test
    fun busyNotificationSurvivesNewTicksWithinExistingBudget() {
        queue.accept(yes, listOf(text), 0)
        val batch = requireNotNull(queue.take(0, true))
        queue.accept(yes, List(25) { UIMessagePart.Text("update $it") }, 1)
        queue.finishInference(PollResult.BUSY, batch, 2)
        queue.accept(yes, listOf(text, UIMessagePart.Text("last")), 3)
        val next = requireNotNull(queue.take(6000, true))
        assertEquals(16, next.size)
        assertEquals(1, next.count { it == text })
        assertEquals(text, next.first())
    }

    @Test
    fun busyPrefersNewFrameAndFailureWaitsForNextTick() {
        val stale = UIMessagePart.Image("old")
        val fresh = UIMessagePart.Image("new")
        queue.accept(yes, listOf(stale))
        val old = requireNotNull(queue.take(0, true))
        queue.accept(yes, listOf(fresh))
        assertEquals("inference_skipped_busy", queue.finishInference(PollResult.BUSY, old, 1))
        val next = requireNotNull(queue.take(30000, true))
        assertEquals(listOf(fresh), next)
        assertEquals("inference_failed", queue.finishInference(PollResult.FAILED, next, 30_001))
        assertNull(queue.take(60_000, true))
        queue.failed("timeout")
        assertNull(queue.take(60_001, true))
        queue.accept(yes, emptyList(), 60_002)
        assertEquals(next, queue.take(60_002, true))
    }

    @Test
    fun failedBatchUsesNewTicksImmediatelyAndNeverFollowsASessionSwitch() {
        queue.accept(yes, listOf(text), 0)
        val first = requireNotNull(queue.take(0, true))
        val next = UIMessagePart.Text("new")
        queue.accept(yes, listOf(next), 1)
        queue.finishInference(PollResult.FAILED, first, 2)
        val merged = requireNotNull(queue.take(2, true))
        assertEquals(listOf(text, next), merged)
        queue.finishInference(PollResult.FAILED, merged, 3)
        assertFalse(queue.ready(4))
        queue.accept(buildJsonObject { put("sessionId", "new"); put("hasMaterial", true) }, listOf(next), 5)
        assertEquals(listOf(next), queue.take(5, true))
    }

    @Test
    fun emptyTicksDoNotStrandPendingDanmakuOrOrdinaryMaterial() {
        val danmaku = UIMessagePart.Text("用户弹幕：这段好燃")
        val meta = buildJsonObject {
            put("hasMaterial", true)
            put("minInferenceIntervalSec", 30)
        }
        queue.accept(meta, listOf(text), 0)
        val first = requireNotNull(queue.take(0, true))
        queue.finishInference(PollResult.PASS, first, 1_000)

        // During cooldown receive a user danmaku, then repeated empty polls.
        assertTrue(queue.accept(meta, listOf(danmaku), 2_000))
        assertEquals(1, queue.urgentCount)
        assertFalse(queue.accept(no, emptyList(), 3_000))
        assertFalse(queue.accept(no, emptyList(), 5_000))

        // Urgent danmaku uses 3s debounce (not 30s) and is not blocked by empty ticks.
        assertTrue(queue.ready(4_000))
        val batch = requireNotNull(queue.takeBatch(4_000, true))
        assertTrue(batch.hasUrgent)
        assertEquals(listOf(danmaku), batch.urgentParts)
        assertTrue(batch.normalParts.isEmpty())
    }

    @Test
    fun urgentUserMessagesSurviveOver60sAndOrdinaryFloods() {
        val danmaku = UIMessagePart.Text("用户弹幕：帮我记一下这个伏笔")
        val flood = (1..25).map { UIMessagePart.Text("字幕$it") }
        val frames = (1..4).map { UIMessagePart.Image("frame$it") }
        queue.accept(yes, listOf(danmaku), 0)
        queue.accept(yes, flood + frames, 10_000)
        assertEquals(1, queue.urgentCount)
        assertEquals(16, queue.texts)
        assertEquals(2, queue.images)

        // Even the last frame must expire while user input remains available.
        val batch = requireNotNull(queue.takeBatch(90_000, true))
        assertTrue(batch.hasUrgent)
        assertEquals(listOf(danmaku), batch.urgentParts)
        assertTrue(batch.normalParts.isEmpty())
    }

    @Test
    fun urgentBusyBackoffRestoresUrgentOnlyAndAcceptsMetaVariants() {
        val metaUser = buildJsonObject {
            put("hasMaterial", false)
            put("hasUserMessage", true)
            put("userMessages", buildJsonArray { add("你觉得这集怎么样") })
        }
        assertTrue(queue.accept(metaUser, emptyList(), 0))
        assertEquals(1, queue.urgentCount)

        val legacyDanmaku = buildJsonObject {
            put("open-watch-cinema/bridgeHasMaterial", false)
            put("open-watch-cinema/hasUserDanmaku", true)
        }
        assertTrue(queue.accept(legacyDanmaku, listOf(UIMessagePart.Text("好帅"), UIMessagePart.Image("frame")), 100))
        assertEquals(2, queue.urgentCount)
        assertEquals(1, queue.images)

        val batch = requireNotNull(queue.takeBatch(200, true))
        assertTrue(batch.hasUrgent)
        assertEquals("inference_skipped_busy", queue.finishInference(PollResult.BUSY, batch.parts, 200))
        // Keep the accompanying frame when no newer one is available.
        assertEquals(2, queue.urgentCount)
        assertEquals(1, queue.images)
        assertFalse(queue.ready(5_199))
        assertTrue(queue.ready(5_200))
        val retried = requireNotNull(queue.takeBatch(5_200, true))
        assertEquals(batch.urgentParts, retried.urgentParts)
        assertEquals(batch.normalParts, retried.normalParts)
    }

    @Test
    fun failedOverflowCannotSpinWithoutANewTick() {
        for (comments in listOf(
            List(35) { UIMessagePart.Text("用户弹幕：$it") },
            List(2) { UIMessagePart.Text("用户弹幕：$it" + "长".repeat(5000)) },
        )) {
            val q = McpPollingCoordinator(0)
            q.accept(yes, comments, 0)
            val first = requireNotNull(q.take(0, true))
            assertTrue(first.size < comments.size)
            q.finishInference(PollResult.FAILED, first, 1)
            assertNull(q.take(2, true))
            assertEquals(comments.size, q.urgentCount)
            q.accept(yes, emptyList(), 5000)
            assertEquals(first, q.take(5000, true))
        }
    }

    @Test
    fun overflowAndRepeatedBusyDelaysDoNotDiscardUnansweredMessages() {
        val comments = List(35) { UIMessagePart.Text("用户弹幕：$it") }
        queue.accept(yes, comments, 0)
        repeat(5) {
            val now = it * 6000L
            val batch = requireNotNull(queue.takeBatch(now, true))
            assertEquals(comments.take(32), batch.urgentParts)
            queue.finishInference(PollResult.BUSY, batch.parts, now)
        }
        val batch = requireNotNull(queue.takeBatch(30_000, true))
        queue.finishInference(PollResult.PASS, batch.parts, 30_001)
        assertEquals(comments.drop(32), queue.take(33_001, true))
    }

    @Test
    fun dispatchedBatchIsNeverReplayedOnLateFailureButFreshUserInputSurvives() {
        for (result in listOf(PollResult.BUSY, PollResult.FAILED)) {
            val q = McpPollingCoordinator(0)
            q.accept(yes, listOf(text), 0)
            val batch = requireNotNull(q.take(0, true))
            val user = UIMessagePart.Text("用户发言：请继续")
            q.accept(yes, listOf(user), 100)
            q.finishInference(result, batch, 200, sent = true)
            assertEquals(listOf(user), q.take(5_200, true))
        }
    }

    @Test
    fun backgroundGenerationGateExcludesAnotherJobUntilReleased() {
        val id = Uuid.random()
        assertTrue(BackgroundGenerationGate.tryEnter(id))
        assertFalse(BackgroundGenerationGate.tryEnter(id))
        BackgroundGenerationGate.leave(id)
        assertTrue(BackgroundGenerationGate.tryEnter(id))
        BackgroundGenerationGate.leave(id)
    }
}
