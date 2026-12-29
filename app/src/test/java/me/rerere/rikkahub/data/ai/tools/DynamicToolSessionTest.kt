package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.McpCommonOptions
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.McpTool
import me.rerere.rikkahub.data.ai.mcp.buildMcpTools
import me.rerere.rikkahub.data.datastore.McpToolLoadingPolicy
import me.rerere.rikkahub.data.datastore.McpToolSemanticConfig
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.messagesForGeneration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class DynamicToolSessionTest {
    private fun user(text: String) = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(text)))

    @Test
    fun firstRequestUsesOnlyCurrentTextAndAllowedDeferredTools() = runBlocking {
        val fixture = fixture(pinnedFirst = true)
        val session = fixture.session
        val messages = List(100) { user("old request tool9") } + UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Tool("call", fixture.toolNames[1], "{}")),
        ) + user("use tool3 now")
        session.preloadForFirstRequest(messages) { query, documents, limit ->
            assertEquals("use tool3 now", query)
            assertEquals((3..13).map { "tool$it" }, documents.map { it.toolName })
            assertEquals(2, limit)
            val foreign = documents.first().copy(serverId = "other")
            (listOf(foreign, documents.first()) + documents).mapIndexed { rank, doc ->
                ToolSearchMatch(doc, rank, false)
            }
        }
        val first = session.toolsForStep(messages).map { it.name }
        assertEquals(fixture.toolNames.subList(2, 4), session.activatedTools.map { it.name })
        assertEquals(fixture.toolNames.take(4).toSet(), first.filter { it in fixture.toolNames }.toSet())
        val prompt = session.dynamicPrompt(messages)
        assertFalse("/tool3 |" in prompt)
        assertTrue("/tool5 |" in prompt)
        session.toolsForStep(messages).single { it.name == "load_tools" }
            .execute(Json.parseToJsonElement("""{"names":["tool5"]}"""))
        assertTrue(session.toolsForStep(messages).any { it.name == fixture.toolNames[4] })
    }

    @Test
    fun exactNamesBypassLookupAndNonUserTurnsAndFullModeNeverPreload() = runBlocking {
        val fixture = fixture()
        val session = fixture.session
        val noSearch: suspend (String, List<ToolSearchDocument>, Int) -> List<ToolSearchMatch> =
            { _, _, _ -> throw AssertionError("unexpected lookup") }
        session.preloadForFirstRequest(listOf(user("tool2"), user(" ")), noSearch)
        session.preloadForFirstRequest(listOf(user("tool2"), user("next").copy(role = MessageRole.ASSISTANT)), noSearch)
        assertTrue(session.activatedTools.isEmpty())
        session.preloadForFirstRequest(listOf(user("tool3")), noSearch)
        assertEquals(listOf(fixture.toolNames[2]), session.activatedTools.map { it.name })
        val full = fixture(policy = McpToolLoadingPolicy.ALWAYS_FULL).session
        full.preloadForFirstRequest(listOf(user("find tool2")), noSearch)
        assertTrue(full.activatedTools.isEmpty())
    }

    @Test
    fun speculativeLoadRespectsBudgetEvenForBestMatchAndModelCanStillSearch() = runBlocking {
        val schema = InputSchema.Obj(properties = buildJsonObject { put("x", "大".repeat(3000)) })
        val fixture = fixture(toolCount = 41, firstToolSchema = schema)
        val session = fixture.session
        val messages = listOf(user("tool1"))
        session.preloadForFirstRequest(messages) { _, _, _ -> throw AssertionError() }
        assertTrue(session.activatedTools.isEmpty())
        session.toolsForStep(messages).single { it.name == "search_tools" }
            .execute(Json.parseToJsonElement("""{"query":"tool1"}"""))
        assertEquals(listOf(fixture.toolNames.first()), session.activatedTools.map { it.name })
    }

    @Test
    fun missFailureAndTimeoutKeepModelSearchAvailableAndCancellationPropagates() = runBlocking {
        var modelSearches = 0
        val fixture = fixture(semanticSearchEnabled = true) { _, _, _ -> modelSearches++; emptyList() }
        val session = fixture.session
        val messages = listOf(user("please check my calendar"))
        session.preloadForFirstRequest(messages) { _, _, _ -> emptyList() }
        session.preloadForFirstRequest(messages) { _, _, _ -> error("index unavailable") }
        session.preloadForFirstRequest(messages) { _, _, _ -> awaitCancellation() }
        try {
            session.preloadForFirstRequest(messages) { _, _, _ -> throw CancellationException("cancel") }
            throw AssertionError("cancellation was swallowed")
        } catch (expected: CancellationException) {
            assertEquals("cancel", expected.message)
        }
        assertTrue(session.activatedTools.isEmpty())
        assertEquals(0, modelSearches)
        assertTrue("13 tools" in session.dynamicPrompt(messages))
        session.toolsForStep(messages).single { it.name == "search_tools" }
            .execute(Json.parseToJsonElement("""{"query":"calendar"}"""))
        assertEquals(1, modelSearches)
    }

    @Test
    fun activationOnlyGrowsAndKeepsItsInsertionOrder() = runBlocking {
        val fixture = fixture()
        val loadTools = fixture.session.toolsForStep(emptyList()).single { it.name == "load_tools" }

        loadTools.execute(Json.parseToJsonElement(
            """{"names":["${fixture.server.id}/tool1"]}"""
        ))
        loadTools.execute(Json.parseToJsonElement(
            """{"names":["${fixture.server.id}/tool2"]}"""
        ))

        assertEquals(fixture.toolNames.take(2), fixture.session.activatedTools.map { it.name })
        val exposed = fixture.session.toolsForStep(emptyList()).map { it.name }
        assertTrue(fixture.toolNames.take(2).all { it in exposed })
    }

    @Suppress("DEPRECATION")
    @Test
    fun historicalToolAndLegacyToolCallPartsStayInTheToolset() {
        val fixture = fixture()
        val priorNames = fixture.toolNames.take(2)
        val history = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.ToolCall("call-1", priorNames[0], "{}"),
                UIMessagePart.Tool("call-2", priorNames[1], "{}"),
            ),
        )

        val exposed = fixture.session.toolsForStep(listOf(history)).map { it.name }

        assertTrue(priorNames.all { it in exposed })
        assertTrue(fixture.session.activatedTools.isEmpty())
    }

    @Test
    fun historicalToolReturnsToDeferredPoolWhenItsMessageNodeIsCompressed() {
        val fixture = fixture()
        val toolName = fixture.toolNames.first()
        val compressedNode = MessageNode(
            messages = listOf(
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(UIMessagePart.ToolCall("call-1", toolName, "{}")),
                ),
            ),
        )
        val currentNode = MessageNode(
            messages = listOf(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("Current request")))),
        )
        val conversation = Conversation(
            assistantId = Uuid.random(),
            messageNodes = listOf(compressedNode, currentNode),
            compressedMessageNodeIds = setOf(compressedNode.id),
        )

        val beforeCompression = conversation.copy(compressedMessageNodeIds = emptySet()).messagesForGeneration()
        assertTrue(toolName in fixture.session.toolsForStep(beforeCompression).map { it.name })

        val compressedContext = conversation.messagesForGeneration()

        assertFalse(compressedContext.any { toolName in DynamicToolSession.historicalToolNames(listOf(it)) })
        assertFalse(toolName in fixture.session.toolsForStep(compressedContext).map { it.name })
        assertTrue("${fixture.server.id}/tool1" in fixture.session.dynamicPrompt(compressedContext))
    }

    @Test
    fun searchForUnknownServerDoesNotSearchOrActivateToolsFromOtherServers() = runBlocking {
        var searchInvoked = false
        val fixture = fixture(toolCount = 41) { _, _, _ ->
            searchInvoked = true
            emptyList()
        }
        val searchTools = fixture.session.toolsForStep(emptyList()).single { it.name == "search_tools" }

        searchTools.execute(Json.parseToJsonElement("""{"query":"weather","server":"missing-server"}"""))

        assertFalse(searchInvoked)
        assertTrue(fixture.session.activatedTools.isEmpty())
    }

    @Test
    fun thirtyOnDemandToolsUseServerSearchWithoutSendingTheirDirectory() = runBlocking {
        var allowedCount = 0
        val fixture = fixture(
            toolCount = 30,
            policy = McpToolLoadingPolicy.ALWAYS_ON_DEMAND,
            semanticSearchEnabled = true,
        ) { query, allowedIds, _ ->
            assertEquals("find a tool", query)
            allowedCount = allowedIds.size
            val document = ToolSearchDocument(
                serverId = "11111111-1111-4111-8111-111111111111",
                serverName = "test-server", toolName = "tool30", description = "Tool 30",
                nameTokens = "tool30", serverNameTokens = "test server", paramKeyTokens = "",
            )
            assertTrue(document.documentId in allowedIds)
            listOf(ToolSearchMatch(document, rank = 0, usedFallback = false))
        }
        val session = fixture.session
        val prompt = session.dynamicPrompt(emptyList())
        assertTrue("test-server" in prompt)
        assertTrue("30 tools" in prompt)
        assertFalse("tool30" in prompt)
        assertFalse(fixture.toolNames.any { name -> session.toolsForStep(emptyList()).any { it.name == name } })

        session.toolsForStep(emptyList()).single { it.name == "search_tools" }
            .execute(Json.parseToJsonElement("""{"query":"find a tool"}"""))

        assertEquals(30, allowedCount)
        assertEquals(listOf(fixture.toolNames.last()), session.activatedTools.map { it.name })
        assertTrue(session.toolsForStep(emptyList()).any { it.name == fixture.toolNames.last() })
    }

    @Test
    fun exactToolNamesBypassSearchAndReturnOnlyTheRuntimeName() = runBlocking {
        val fixture = fixture(toolCount = 41) { _, _, _ -> error("Exact names should skip search") }
        val search = fixture.session.toolsForStep(emptyList()).single { it.name == "search_tools" }
        search.execute(Json.parseToJsonElement("""{"query":" "}"""))
        assertTrue(fixture.session.activatedTools.isEmpty())

        val receipt = search.execute(Json.parseToJsonElement(
            """{"query":"test-server/tool3","server":"test-server"}"""
        )).single() as UIMessagePart.Text

        assertEquals("Available in the next model step: ${fixture.toolNames[2]}", receipt.text)
        assertEquals(listOf(fixture.toolNames[2]), fixture.session.activatedTools.map { it.name })
        assertTrue(fixture.session.toolsForStep(emptyList()).any { it.name == fixture.toolNames[2] })
    }

    @Test
    fun searchKeepsAnOversizedBestMatchAndLeavesFurtherToolsAvailableByExactLoad() = runBlocking {
        val largeSchema = InputSchema.Obj(
            properties = buildJsonObject {
                put("query", buildJsonObject { put("description", "x".repeat(9_000)) })
            },
        )
        val fixture = fixture(toolCount = 41, firstToolSchema = largeSchema) { _, _, _ ->
            (1..3).map { number ->
                ToolSearchMatch(
                    document = ToolSearchDocument(
                        serverId = "11111111-1111-4111-8111-111111111111",
                        serverName = "test-server",
                        toolName = "tool$number",
                        description = "",
                        nameTokens = "tool$number",
                        serverNameTokens = "test server",
                        paramKeyTokens = "",
                    ),
                    rank = number - 1,
                    usedFallback = false,
                )
            }
        }
        val session = fixture.session
        val search = session.toolsForStep(emptyList()).single { it.name == "search_tools" }
        val receipt = search.execute(Json.parseToJsonElement("""{"query":"find an integration"}"""))
            .single() as UIMessagePart.Text

        assertEquals(fixture.toolNames.take(1), session.activatedTools.map { it.name })
        assertTrue(receipt.text.contains("Some matches were left unloaded"))
        assertFalse(receipt.text.contains(fixture.toolNames[1]))
        assertFalse(receipt.text.contains("Parameters:"))

        val load = session.toolsForStep(emptyList()).single { it.name == "load_tools" }
        load.execute(Json.parseToJsonElement("""{"names":["${fixture.server.id}/tool2"]}"""))
        assertEquals(fixture.toolNames.take(2), session.activatedTools.map { it.name })
    }

    private fun fixture(
        toolCount: Int = 13,
        policy: McpToolLoadingPolicy = McpToolLoadingPolicy.AUTO,
        semanticSearchEnabled: Boolean = false,
        firstToolSchema: InputSchema? = null,
        pinnedFirst: Boolean = false,
        searchTools: suspend (String, Set<String>, Int) -> List<ToolSearchMatch> = { _, _, _ -> emptyList() },
    ): Fixture {
        val server = McpServerConfig.StreamableHTTPServer(
            id = Uuid.parse("11111111-1111-4111-8111-111111111111"),
            commonOptions = McpCommonOptions(
                name = "test-server",
                tools = (1..toolCount).map {
                    McpTool(
                        name = "tool$it",
                        description = "Tool $it",
                        pinned = pinnedFirst && it == 1,
                        inputSchema = firstToolSchema.takeIf { _ -> it == 1 },
                    )
                },
            ),
        )
        val assistant = Assistant(mcpServers = setOf(server.id))
        val settings = Settings(
            mcpServers = listOf(server),
            mcpToolLoadingPolicy = policy,
            mcpToolSemanticConfig = McpToolSemanticConfig(enabled = semanticSearchEnabled),
        )
        val runtime = buildMcpTools(
            availableTools = server.commonOptions.tools.map { server.id to it },
            execute = { _, _, _ -> emptyList() },
        )
        val catalog = ToolCatalog()
        val plan = catalog.createPlan(
            settings = settings,
            assistant = assistant,
            allTools = runtime,
            totalToolCount = runtime.size,
            usageScores = emptyMap(),
        )
        val session = DynamicToolSession(
            catalog = catalog,
            plan = plan,
            searchTools = searchTools,
        )
        return Fixture(server, runtime.map { it.name }, session)
    }

    private data class Fixture(
        val server: McpServerConfig.StreamableHTTPServer,
        val toolNames: List<String>,
        val session: DynamicToolSession,
    )
}
