package me.rerere.rikkahub.data.ai.mcp

import io.modelcontextprotocol.kotlin.sdk.types.McpJson as SdkJson
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.mcp.transport.StreamableHttpError
import me.rerere.rikkahub.ui.pages.setting.mergeMcpServerEdit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketException

class McpServerRefreshTest {
    @Test fun refreshReplacesReadHintsAndNeverInfersSafetyFromNameAlone() = runBlocking {
        var server: McpServerConfig = McpServerConfig.StreamableHTTPServer()
        suspend fun sync(name: String, hints: String, meta: String = "{}"): Boolean {
            val tool = SdkJson.decodeFromString<Tool>(
                """{"name":"$name","inputSchema":{"type":"object","required":["path"],"properties":{"path":{"type":"string"}}},"annotations":$hints,"_meta":$meta}"""
            )
            syncMcpTools(server, listTools = { listOf(tool) }) { update -> server = update(server) }
            return server.commonOptions.tools.single().reusableRead
        }
        val hints = """{"readOnlyHint":true,"idempotentHint":true,"destructiveHint":false,"openWorldHint":false}"""
        assertTrue(sync("list_directory", hints))
        assertFalse(sync("list_directory", "{}"))
        assertFalse(sync("list_directory", hints, """{"rikka/stableRead":false}"""))
        assertFalse(sync("list_directory", hints, """{"pollTool":true}"""))
        assertFalse(sync("live_price", hints))
        assertTrue(sync("archive", hints, """{"rikka/stableRead":true}"""))
        assertFalse(sync("archive", "{}", """{"rikka/stableRead":true}"""))
    }

    private class Fixture(scope: CoroutineScope) {
        var server: McpServerConfig = McpServerConfig.StreamableHTTPServer()
        var catalog = listOf("first", "second")
        var opens = 0
        var closes = 0
        var lists = 0
        var connected = true
        var onList: suspend () -> Unit = {}
        var onWrite: () -> Unit = {}

        private suspend fun sync(config: McpServerConfig) {
            syncMcpTools(config, listTools = {
                lists++
                onList()
                catalog.map { name ->
                    SdkJson.decodeFromString<Tool>(
                        """{"name":"$name","description":"updated","inputSchema":{"type":"object"}}"""
                    )
                }
            }) { update ->
                onWrite()
                server = update(server)
            }
        }

        val connection = McpConnection<Any>(
            scope = scope,
            config = { server.takeIf { it.commonOptions.enable } },
            connected = { connected },
            keepAlive = { false },
            open = { config, _ ->
                opens++
                connected = true
                sync(config)
                Any()
            },
            close = { closes++ },
            emitStatus = {},
            event = { _, _, _ -> },
        )

        suspend fun refresh() = connection.refreshServer(readServer = { server }) { config, _ -> sync(config) }
    }

    @Test
    fun onlineRefreshReusesConnectionAndCountsChangesByName() = runBlocking {
        val f = Fixture(this)
        f.connection.reconcile()
        val original = f.connection.client
        val pinned = f.server.commonOptions.tools.first().copy(pinned = true, description = "old")
        f.server = f.server.clone(commonOptions = f.server.commonOptions.copy(
            tools = listOf(pinned, f.server.commonOptions.tools.last())
        ))
        f.catalog = listOf("first", "third", "third")
        assertEquals(McpRefreshResult.Success(2, 1, 1, false), f.refresh())
        assertSame(original, f.connection.client)
        assertEquals(1, f.opens)
        assertEquals(2, f.lists)
        val tools = f.server.commonOptions.tools
        assertEquals(listOf("first", "third"), tools.map { it.name })
        assertTrue(tools.first().pinned)
        assertEquals("updated", tools.first().description)
        assertNotNull(tools.first().validationSchema)
    }

    @Test
    fun missingAndStaleConnectionsOnlyListDuringOpen() = runBlocking {
        val f = Fixture(this)
        assertEquals(McpRefreshResult.Success(2, 2, 0, true), f.refresh())
        f.connected = false
        f.catalog = emptyList()
        assertEquals(McpRefreshResult.Success(0, 0, 2, true), f.refresh())
        assertEquals(2, f.opens)
        assertEquals(2, f.lists)
        assertEquals(1, f.closes)
    }

    @Test
    fun transportFailureReopensOnceAndDoesNotExposeRawErrors() = runBlocking {
        val f = Fixture(this)
        f.connection.reconcile()
        f.onList = { if (f.lists == 2) throw SocketException("sensitive") }
        assertEquals(McpRefreshResult.Success(2, 0, 0, true), f.refresh())
        assertEquals(2, f.opens)
        assertEquals(3, f.lists)
        f.onList = { throw StreamableHttpError(code = 401, cause = IOException("sensitive")) }
        val failure = f.refresh() as McpRefreshResult.Failure
        assertTrue(failure.message.contains("身份验证失败（HTTP 401）"))
        assertFalse(failure.message.contains("sensitive"))
        assertEquals(3, f.opens)
        assertEquals(5, f.lists)
    }

    @Test
    fun disabledAndChangedEndpointsRejectDiscovery() = runBlocking {
        val f = Fixture(this)
        val initial = f.server as McpServerConfig.StreamableHTTPServer
        f.server = initial.copy(commonOptions = initial.commonOptions.copy(enable = false))
        assertTrue(f.refresh() is McpRefreshResult.Failure)
        assertEquals(0, f.opens)
        f.server = initial
        f.connection.reconcile()
        val changed = initial.copy(url = "https://example.invalid/new")
        f.onList = { f.server = changed }
        assertTrue(f.refresh() is McpRefreshResult.Failure)
        assertEquals(changed, f.server)
    }

    @Test
    fun localWriteFailureAndCancellationDoNotRetryDiscovery() = runBlocking {
        val f = Fixture(this)
        f.connection.reconcile()
        f.onWrite = { throw IOException("sensitive") }
        assertTrue(f.refresh() is McpRefreshResult.Failure)
        f.onList = { throw CancellationException() }
        assertTrue(runCatching { f.refresh() }.exceptionOrNull() is CancellationException)
        assertEquals(1, f.opens)
        assertEquals(3, f.lists)
    }

    @Test
    fun simultaneousRefreshesCompareAgainstThePreviousCommittedCatalog() = runBlocking {
        val f = Fixture(this)
        f.connection.reconcile()
        val resume = CompletableDeferred<Unit>()
        f.onList = { resume.await() }
        f.catalog = listOf("second")
        val first = async(start = CoroutineStart.UNDISPATCHED) { f.refresh() }
        val second = async(start = CoroutineStart.UNDISPATCHED) { f.refresh() }
        assertEquals(2, f.lists)
        resume.complete(Unit)
        assertEquals(McpRefreshResult.Success(1, 0, 1, false), first.await())
        assertEquals(McpRefreshResult.Success(1, 0, 0, false), second.await())
    }

    @Test
    fun savingDraftPreservesFreshCatalogAndMergesOnlyChangedFlags() {
        val a = McpTool(name = "a")
        val b = McpTool(name = "b")
        val initial = McpServerConfig.StreamableHTTPServer(
            commonOptions = McpCommonOptions(tools = listOf(a, b, McpTool(name = "removed")))
        )
        val draft = initial.copy(commonOptions = initial.commonOptions.copy(
            name = "renamed",
            tools = listOf(a.copy(enable = false, pinned = true), b.copy(needsApproval = true)),
        ))
        val fresh = a.copy(description = "updated", pollTool = true, needsApproval = true)
        val added = McpTool(name = "added")
        val latest = initial.copy(commonOptions = initial.commonOptions.copy(
            tools = listOf(added, fresh, b.copy(pinned = true))
        ))
        val saved = mergeMcpServerEdit(initial, draft, latest).commonOptions
        assertEquals("renamed", saved.name)
        assertEquals(
            listOf(added, fresh.copy(enable = false, pinned = true), b.copy(pinned = true, needsApproval = true)),
            saved.tools,
        )
    }
}
