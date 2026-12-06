package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.contextMessagesForGeneration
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
    fun historicalToolReturnsToDeferredPoolWhenItSlidesOutOfContextWindow() {
        val fixture = fixture()
        val toolName = fixture.toolNames.first()
        val messages = listOf(
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("Earlier request"))),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Tool(
                        toolCallId = "call-1",
                        toolName = toolName,
                        input = "{}",
                        output = listOf(UIMessagePart.Text("tool result")),
                    ),
                ),
            ),
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("Current request"))),
        )
        val assistant = Assistant(contextMessageLimitEnabled = true, contextMessageSize = 2)

        val initialContext = contextMessagesForGeneration(assistant, messages.take(2))
        assertTrue(initialContext.any { toolName in DynamicToolSession.historicalToolNames(listOf(it)) })
        assertTrue(toolName in fixture.session.toolsForStep(initialContext).map { it.name })

        val finalContext = contextMessagesForGeneration(assistant, messages)

        assertFalse(
            "Unexpected context: ${finalContext.map { it.role to it.parts }}",
            finalContext.any { toolName in DynamicToolSession.historicalToolNames(listOf(it)) },
        )
        assertFalse(toolName in fixture.session.toolsForStep(finalContext).map { it.name })
        assertTrue("${fixture.server.id}/tool1" in fixture.session.dynamicPrompt(finalContext))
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
        val assistant = Assistant(contextMessageSize = 2)

        val beforeCompression = contextMessagesForGeneration(
            assistant,
            conversation.copy(compressedMessageNodeIds = emptySet()).messagesForGeneration(),
        )
        assertTrue(toolName in fixture.session.toolsForStep(beforeCompression).map { it.name })

        val compressedContext = contextMessagesForGeneration(assistant, conversation.messagesForGeneration())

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
