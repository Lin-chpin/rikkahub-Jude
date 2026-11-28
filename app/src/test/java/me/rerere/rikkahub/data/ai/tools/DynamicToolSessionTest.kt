package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.McpCommonOptions
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.McpTool
import me.rerere.rikkahub.data.ai.mcp.buildMcpTools
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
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
        assertTrue(priorNames.all { it in fixture.session.activatedTools.map { it.name } })
    }

    private fun fixture(): Fixture {
        val server = McpServerConfig.StreamableHTTPServer(
            id = Uuid.parse("11111111-1111-4111-8111-111111111111"),
            commonOptions = McpCommonOptions(
                name = "test-server",
                tools = (1..13).map { McpTool(name = "tool$it", description = "Tool $it") },
            ),
        )
        val assistant = Assistant(mcpServers = setOf(server.id))
        val settings = Settings(mcpServers = listOf(server))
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
            searchTools = { _, _, _ -> emptyList() },
        )
        return Fixture(server, runtime.map { it.name }, session)
    }

    private data class Fixture(
        val server: McpServerConfig.StreamableHTTPServer,
        val toolNames: List<String>,
        val session: DynamicToolSession,
    )
}
