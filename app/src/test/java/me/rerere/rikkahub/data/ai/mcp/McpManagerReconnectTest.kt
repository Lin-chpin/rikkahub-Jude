package me.rerere.rikkahub.data.ai.mcp

import io.ktor.utils.io.ByteReadChannel
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.McpJson as SdkJson
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.ToolExecutionException
import me.rerere.rikkahub.data.ai.mcp.transport.readInlineMcpEvents
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import java.io.IOException
import java.net.SocketTimeoutException
import kotlin.uuid.Uuid

class McpManagerReconnectTest {
    private class Fixture(scope: CoroutineScope) {
        var enabled = true
        var active = true
        var transportAvailable = true
        var fail = false
        var cancelled: CancellationException? = null
        val server = McpServerConfig.StreamableHTTPServer()
        val delays = Channel<Long>(Channel.UNLIMITED)
        val advance = Channel<Unit>(Channel.UNLIMITED)
        val opened = mutableListOf<Any>()
        var status: McpStatus = McpStatus.Idle
        lateinit var lost: (Any) -> Unit
        val events = mutableListOf<Pair<String, Int>>()
        val activity = McpActivity()

        private fun updateStatus(value: McpStatus) {
            status = value
            activity.statusChanged(server.id, value) { connection.connectionToken }
        }

        val connection = McpConnection<Any>(
            scope = scope,
            config = { server.takeIf { enabled } },
            keepAlive = { active },
            connected = { transportAvailable },
            open = { _, callback ->
                lost = callback
                yield()
                cancelled?.let { throw it }
                if (fail) throw IOException("offline")
                transportAvailable = true
                Any().also { opened += it }
            },
            close = { lost(it) },
            emitStatus = ::updateStatus,
            event = { stage, number, _ -> events += stage to number },
            waitBeforeRetry = {
                delays.send(it)
                advance.receive()
            },
        )
    }

    @Test
    fun cancelledOpenDoesNotQueueAnAutomaticRetryOrReportFailure() = runBlocking {
        val f = Fixture(this)
        val cancellation = CancellationException("cancel")
        f.cancelled = cancellation
        val failure = runCatching { f.connection.requireClient() }.exceptionOrNull()
        yield()
        assertSame(cancellation, failure)
        assertTrue(f.delays.tryReceive().isFailure)
        assertFalse(f.events.any { it.first == "reconnect_failed" })
        assertEquals(McpStatus.Idle, f.status)
        f.cancelled = null
        f.connection.reconcile()
        assertEquals(1, f.opened.size)
    }

    @Test
    fun inlineEventsFlushAtEofAndDoNotReplayDelimitedMessages() = runBlocking {
        for (suffix in listOf("", "\n", "\n\n")) {
            val body = "data: one\n\nid: 2\nevent: message\ndata: two\ndata: three$suffix"
            val events = mutableListOf<Triple<String?, String?, String>>()
            readInlineMcpEvents(ByteReadChannel(body.encodeToByteArray())) { id, type, data ->
                events.add(Triple(id, type, data))
            }
            assertEquals(listOf(Triple(null, null, "one"), Triple("2", "message", "two\nthree")), events)
        }
    }

    @Test
    fun genericPollingFlagsOverrideLegacyValues() {
        val fields = McpPollingMeta(Json.parseToJsonElement("""{
            "sessionEnded":false,"open-watch-cinema/sessionEnded":true,
            "urgent":false,"open-watch-cinema/urgent":true,
            "hasUserMessage":false,"open-watch-cinema/hasUserDanmaku":true
        }""").jsonObject)
        assertFalse(fields.sessionEnded)
        assertFalse(fields.hasUrgentMessage)
    }

    @Test
    fun longStreamsHaveNoIdleDeadlineButConnectAndWriteStayBounded() {
        val client = buildMcpHttpClient()
        assertEquals(0, client.readTimeoutMillis)
        assertEquals(20_000, client.connectTimeoutMillis)
        assertEquals(120_000, client.writeTimeoutMillis)
    }

    @Test
    fun onlySuccessfulConversationCallsAdvanceActivity() = runBlocking {
        val f = Fixture(this)
        val id = f.server.id
        val activity = f.activity.manualToolActivity
        val window = Uuid.random()
        suspend fun call(polling: Boolean, failed: Boolean = false, conversation: Uuid? = window) {
            val result = f.connection.call({ true }) {
                SdkJson.decodeFromString<CallToolResult>("""{"content":[],"isError":$failed}""")
            }
            f.activity.finishCall(id, result, false, polling, conversation) { error("unexpected image") }
        }
        call(polling = true)
        call(polling = false, conversation = null)
        assertTrue(activity.value.isEmpty())
        call(polling = false)
        val first = activity.value.getValue(id)
        assertEquals(window, first.conversationId)
        call(polling = true)
        call(polling = false, conversation = null)
        assertTrue(runCatching { call(false, failed = true) }.exceptionOrNull() is ToolExecutionException)
        assertEquals(mapOf(id to first), activity.value)
        call(polling = false)
        val renewed = activity.value.getValue(id)
        assertEquals(window, renewed.conversationId)
        assertTrue(renewed.sequence > first.sequence)
        f.activity.clearManualActivation(id, first.sequence)
        assertEquals(renewed, activity.value[id])
    }

    @Test
    fun retiringLoopCannotClearNewWindowOrAnotherServer() = runBlocking {
        val activity = McpActivity()
        val first = Uuid.random()
        val second = Uuid.random()
        val a = Uuid.random()
        val b = Uuid.random()
        val result = SdkJson.decodeFromString<CallToolResult>("""{"content":[]}""")
        suspend fun activate(id: Uuid, window: Uuid): McpWindowActivation {
            activity.finishCall(id, result, false, false, window) { error("unexpected image") }
            return activity.manualToolActivity.value.getValue(id)
        }
        val old = activate(first, a)
        val other = activate(second, a)
        val replacement = activate(first, b)
        assertEquals(b, replacement.conversationId)
        activity.clearManualActivation(first, old.sequence)
        assertEquals(mapOf(first to replacement, second to other), activity.manualToolActivity.value)
        activity.clearManualActivation(first, replacement.sequence)
        assertEquals(mapOf(second to other), activity.manualToolActivity.value)
        val fresh = activate(first, a)
        assertTrue(fresh.sequence > replacement.sequence)
        activity.clearManualActivation(first, replacement.sequence)
        assertEquals(fresh, activity.manualToolActivity.value[first])
    }

    @Test
    fun connectionTokensTrackReplacementsEvenWhenFinalStatusIsUnchanged() = runBlocking {
        val f = Fixture(this)
        val tokens = f.activity.connectionTokens
        f.connection.reconcile()
        val first = tokens.value.getValue(f.server.id)
        f.connection.reconcile()
        assertSame(first, tokens.value[f.server.id])
        f.connection.reconcile(force = true)
        assertSame(f.connection.connectionToken, tokens.value[f.server.id])
        assertTrue(first !== tokens.value[f.server.id])
        f.connection.disconnect()
        assertTrue(tokens.value.isEmpty())
    }

    @Test
    fun requestDeadlineInvalidatesConnectionButCallerCancellationDoesNot() = runBlocking {
        val f = Fixture(this)
        f.connection.reconcile()
        val client = f.connection.client
        assertNull(withTimeoutOrNull(25L) {
            f.connection.call({ true }) { mcpRequest<Unit> { awaitCancellation() } }
        })
        assertSame(client, f.connection.client)
        val failure = runCatching {
            f.connection.call({ true }) { mcpRequest<Unit>(25L) { awaitCancellation() } }
        }
        assertTrue(failure.exceptionOrNull() is SocketTimeoutException)
        assertNull(f.connection.client)
        assertTrue(f.status is McpStatus.Reconnecting)
        f.connection.disconnect()
        assertTrue(f.events.isEmpty())
    }

    @Test
    fun failedPostWithoutTransportCallbackDoesNotReplayAndNextCallReconnects() = runBlocking {
        val f = Fixture(this)
        f.connection.reconcile()
        val old = f.connection.client
        var sent = 0
        val failure = runCatching {
            f.connection.call<Unit>({ true }) {
                sent++
                throw IOException("disconnected")
            }
        }
        assertTrue(failure.exceptionOrNull() is IOException)
        assertEquals(1, sent)
        assertNull(f.connection.client)
        f.connection.call({ true }) { assertTrue(it !== old) }
        assertEquals(2, f.opened.size)
    }

    @Test
    fun approvalOrRemovalDuringReconnectBlocksTheActualSend() = runBlocking {
        val f = Fixture(this)
        val tool = McpTool(name = "get_frame")
        val server = f.server.copy(commonOptions = McpCommonOptions(tools = listOf(tool)))
        val owner = Assistant(mcpServers = setOf(server.id))
        val initial = Settings(assistants = listOf(owner), mcpServers = listOf(server))
        assertTrue(initial.permitsBackgroundTool(owner.id, server.id, tool.name, false))
        assertFalse(initial.permitsBackgroundTool(owner.id, server.id, tool.name, true))
        for (revoked in listOf(
            initial.copy(assistants = listOf(owner.copy(mcpServers = emptySet()))),
            initial.copy(mcpServers = listOf(server.copy(commonOptions =
                McpCommonOptions(tools = listOf(tool.copy(needsApproval = true)))))),
            initial.copy(mcpServers = emptyList()),
        )) {
            f.transportAvailable = false
            var latest = initial
            var sent = false
            val result = async {
                runCatching {
                    f.connection.call({ latest.permitsBackgroundTool(owner.id, server.id, tool.name, false) }) { sent = true }
                }
            }
            yield()
            assertTrue(f.status is McpStatus.Connecting)
            latest = revoked
            assertTrue(result.await().exceptionOrNull() is ToolExecutionException)
            assertFalse(sent)
        }
    }

    @Test
    fun pollingRetriesPastFiveAndBackoffStopsGrowing() = runBlocking {
        withTimeout(5_000) {
            val f = Fixture(this)
            f.connection.reconcile()
            f.fail = true
            f.lost(f.opened.single())
            for (delay in listOf(1000L, 2000L, 4000L, 8000L, 16000L, 30000L)) {
                assertEquals(delay, f.delays.receive())
                f.advance.send(Unit)
            }
            assertEquals(30000L, f.delays.receive())
            f.fail = false
            f.advance.send(Unit)
            while (f.connection.client == null) yield()
            assertEquals("reconnect_ok" to 7, f.events.last())
            assertEquals(McpStatus.Connected, f.status)
        }
    }

    @Test
    fun stoppingPollingRestoresLimitAndCallRecoversFromError() = runBlocking {
        withTimeout(5_000) {
            val f = Fixture(this)
            f.connection.reconcile()
            f.fail = true
            f.lost(f.opened.single())
            repeat(5) {
                f.delays.receive()
                f.advance.send(Unit)
            }
            f.delays.receive()
            f.active = false
            f.connection.reconcile()
            assertTrue(f.status is McpStatus.Error)
            f.fail = false
            assertSame(f.connection.requireClient(), f.connection.client)
            assertEquals(McpStatus.Connected, f.status)
        }
    }

    @Test
    fun callersShareOneReconnectAndLateCloseDoesNotReplaceNewClient() = runBlocking {
        withTimeout(5_000) {
            val f = Fixture(this)
            f.connection.reconcile()
            val old = f.opened.single()
            f.transportAvailable = false
            val clients = List(10) { async { f.connection.requireClient() } }.awaitAll()
            f.lost(old)
            yield()
            assertTrue(clients.all { it === f.connection.client })
            assertEquals(2, f.opened.size)
            assertTrue(f.delays.tryReceive().isFailure)
            f.lost(f.opened.last())
            f.delays.receive()
            f.enabled = false
            f.connection.reconcile()
            assertNull(f.connection.client)
            assertTrue(runCatching { f.connection.requireClient() }.exceptionOrNull() is ToolExecutionException)
            assertEquals(2, f.opened.size)
        }
    }

    @Test
    fun sdkMetadataAndPollingImagesSurviveWithoutWritingFiles() = runBlocking {
        val raw = """{"content":[{"type":"text","text":"scene"},{"type":"image","mimeType":"image/png","data":"YQ=="}],
            "_meta":{"open-watch-cinema/bridgeHasMaterial":true,"another":42}}"""
        val result = SdkJson.decodeFromString<CallToolResult>(raw)
        val temporary = result.toMcpToolCallResult(temporaryImages = true) { error("unexpected disk write") }
        assertEquals(Json.parseToJsonElement(raw).jsonObject["_meta"], temporary.meta)
        assertEquals("scene", (temporary.parts.first() as UIMessagePart.Text).text)
        assertEquals("data:image/png;base64,YQ==", (temporary.parts.last() as UIMessagePart.Image).url)
        val normal = result.toMcpToolCallResult(temporaryImages = false) { UIMessagePart.Image("file:///image.png") }
        assertEquals("file:///image.png", (normal.parts.last() as UIMessagePart.Image).url)
    }

    @Test
    fun onlyExplicitPollingDeclarationsAndBuiltInNameQualify() {
        val raw = """{"result":{"tools":[{"name":"tick","inputSchema":{"type":"object"},
            "annotations":{"pollTool":true},"_meta":{"other":42}}]}}"""
        val toolJson = Json.parseToJsonElement(normalizeMcpJsonRpcPayload(raw))
            .jsonObject.getValue("result").jsonObject.getValue("tools").jsonArray.single()
        val tool = SdkJson.decodeFromString<Tool>(toolJson.toString())
        assertEquals(JsonPrimitive(42), tool.meta?.get("other"))
        assertTrue(isMcpPollTool(tool.name, tool.meta))
        assertTrue(isMcpPollTool("open_watch_cinema_tick", null))
        assertTrue(McpTool(name = "open_watch_cinema_tick").pollTool)
        assertFalse(isMcpPollTool("tick", null))
        assertFalse(isMcpPollTool("tick", Json.parseToJsonElement("""{"pollTool":"true"}""").jsonObject))
    }
}
