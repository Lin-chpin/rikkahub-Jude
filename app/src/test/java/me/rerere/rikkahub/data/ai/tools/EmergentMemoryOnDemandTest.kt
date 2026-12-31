package me.rerere.rikkahub.data.ai.tools

import me.rerere.rikkahub.data.ai.tools.runtime.ToolRuntimeOptions
import me.rerere.rikkahub.data.ai.tools.runtime.ToolRuntimeSession
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.mcp.McpCommonOptions
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.McpTool
import me.rerere.rikkahub.data.ai.mcp.buildMcpTools
import me.rerere.rikkahub.data.datastore.McpToolLoadingPolicy
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.voice.CHAT_VOICE_REPLY_TOOL_NAME
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class EmergentMemoryOnDemandTest {
    @Test
    fun onDemandKeepsVoiceAndBothMemoryToolsResident() {
        val fixture = fixture()
        val tools = fixture.session.exposedTools()
        assertSame(fixture.memoryTool, tools.single { it.name == EMERGENT_MEMORY_TOOL_NAME })
        assertTrue(tools.any { it.name == CHAT_VOICE_REPLY_TOOL_NAME })
        assertTrue(tools.any { it.name == "memory_tool" })
        val index = fixture.session.systemPrompt()
        assertFalse(EMERGENT_MEMORY_TOOL_NAME in index)
        assertFalse(CHAT_VOICE_REPLY_TOOL_NAME in index)
        assertFalse("FULL_WRITE_INSTRUCTIONS" in index)
    }

    @Test
    fun everyPolicyKeepsEventMemoryResidentWithNoMcpAndAcrossCatalogSizes() {
        for (policy in McpToolLoadingPolicy.entries) {
            for (mcpCount in listOf(0, 13, 41)) {
                val fixture = fixture(policy, mcpCount)
                assertSame(fixture.memoryTool, fixture.session.exposedTools().single { it.name == EMERGENT_MEMORY_TOOL_NAME })
                assertTrue(fixture.plan.baseTools.any { it === fixture.memoryTool })
                assertFalse(EMERGENT_MEMORY_TOOL_NAME in fixture.session.systemPrompt())
            }
        }
    }

    @Test
    fun residentToolReturnsAfterToolsAreTemporarilyDisabled() {
        val session = fixture(mcpCount = 41).session
        val initial = session.exposedTools()
        session.prepare(false)
        assertTrue(session.exposedTools().isEmpty())
        session.prepare(true)
        assertEquals(initial, session.exposedTools())
    }

    @Test
    fun eventMemoryAloneDoesNotRequireADynamicLoaderWithoutMcp() {
        val fixture = fixture(includeVoice = false)
        assertEquals(ToolCatalogTier.FULL_SCHEMA, fixture.plan.tier)
        assertFalse(fixture.session.exposedTools().any { it.name == "load_tools" })
        assertSame(fixture.memoryTool, fixture.session.exposedTools().single { it.name == EMERGENT_MEMORY_TOOL_NAME })
    }

    private fun fixture(
        policy: McpToolLoadingPolicy = McpToolLoadingPolicy.ALWAYS_ON_DEMAND,
        mcpCount: Int = 0,
        includeVoice: Boolean = true,
    ): Fixture {
        val memory = Tool(EMERGENT_MEMORY_TOOL_NAME, "FULL_WRITE_INSTRUCTIONS", execute = { emptyList() })
        val voice = Tool(CHAT_VOICE_REPLY_TOOL_NAME, "FULL_VOICE_INSTRUCTIONS", execute = { emptyList() })
        val permanent = Tool("memory_tool", "permanent memory", execute = { emptyList() })
        val server = McpServerConfig.StreamableHTTPServer(commonOptions = McpCommonOptions(
            name = "test-server", tools = (1..mcpCount).map { McpTool(name = "tool$it", description = "Tool $it") },
        ))
        val runtime = buildMcpTools(server.commonOptions.tools.map { server.id to it }) { _, _, _ -> emptyList() }
        val allTools = listOf(memory, permanent) + (if (includeVoice) listOf(voice) else emptyList()) + runtime
        val catalog = ToolCatalog()
        val plan = catalog.createPlan(
            Settings(mcpServers = listOf(server), mcpToolLoadingPolicy = policy),
            Assistant(mcpServers = setOf(server.id)), allTools, allTools.size,
        )
        return Fixture(memory, plan, ToolRuntimeSession(plan, ToolRuntimeOptions()))
    }

    private data class Fixture(val memoryTool: Tool, val plan: ToolCatalogPlan, val session: ToolRuntimeSession)
}
