package me.rerere.rikkahub.data.ai.tools

import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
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
    fun onDemandIndexOnlyDefersVoiceWhileEventAndPermanentMemoryRemainResident() {
        val fixture = fixture()
        val tools = fixture.session.toolsForStep(emptyList())
        assertSame(fixture.memoryTool, tools.single { it.name == EMERGENT_MEMORY_TOOL_NAME })
        assertFalse(tools.any { it.name == CHAT_VOICE_REPLY_TOOL_NAME })
        assertTrue(tools.any { it.name == "memory_tool" })
        val index = fixture.session.dynamicPrompt(emptyList())
        assertFalse(EMERGENT_MEMORY_TOOL_NAME in index)
        assertTrue(index.lines().single { CHAT_VOICE_REPLY_TOOL_NAME in it }.contains("spoken voice"))
        assertFalse("FULL_WRITE_INSTRUCTIONS" in index)
        assertEquals(listOf(CHAT_VOICE_REPLY_TOOL_NAME), fixture.plan.deferredBuiltInTools.map { it.name })
    }

    @Test
    fun everyPolicyKeepsEventMemoryResidentWithNoMcpAndAcrossDynamicCatalogTiers() {
        for (policy in McpToolLoadingPolicy.entries) {
            for (mcpCount in listOf(0, 13, 41)) {
                val fixture = fixture(policy, mcpCount)
                assertSame(fixture.memoryTool, fixture.session.toolsForStep(emptyList()).single { it.name == EMERGENT_MEMORY_TOOL_NAME })
                assertTrue(fixture.plan.baseTools.any { it === fixture.memoryTool })
                assertFalse(fixture.plan.deferredBuiltInTools.any { it === fixture.memoryTool })
                assertFalse(EMERGENT_MEMORY_TOOL_NAME in fixture.session.dynamicPrompt(emptyList()))
            }
        }
    }

    @Test
    fun completedHistoryAndSlidingContextDoNotRemoveResidentEventMemory() {
        val fixture = fixture()
        val user = UIMessage.user("hello")
        val pending = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Tool("memory-1", EMERGENT_MEMORY_TOOL_NAME, "{}")))
        assertTrue(fixture.session.toolsForStep(listOf(user, pending)).any { it.name == EMERGENT_MEMORY_TOOL_NAME })
        val complete = pending.copy(parts = listOf(UIMessagePart.Tool("memory-1", EMERGENT_MEMORY_TOOL_NAME, "{}", listOf(UIMessagePart.Text("saved")))))
        assertSame(fixture.memoryTool, fixture.session.toolsForStep(listOf(user, complete, user)).single { it.name == EMERGENT_MEMORY_TOOL_NAME })
        assertSame(fixture.memoryTool, fixture.session.toolsForStep(listOf(user)).single { it.name == EMERGENT_MEMORY_TOOL_NAME })
    }

    @Test
    fun eventMemoryAloneDoesNotRequireADynamicLoaderWithoutMcp() {
        val fixture = fixture(includeVoice = false)
        assertEquals(ToolCatalogTier.FULL_SCHEMA, fixture.plan.tier)
        assertTrue(fixture.plan.deferredBuiltInTools.isEmpty())
        assertFalse(fixture.session.toolsForStep(emptyList()).any { it.name == "load_tools" })
        assertSame(fixture.memoryTool, fixture.session.toolsForStep(emptyList()).single { it.name == EMERGENT_MEMORY_TOOL_NAME })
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
            Assistant(mcpServers = setOf(server.id)), allTools, allTools.size, emptyMap(),
        )
        return Fixture(memory, plan, DynamicToolSession(catalog, plan) { _, _, _ -> emptyList() })
    }

    private data class Fixture(val memoryTool: Tool, val plan: ToolCatalogPlan, val session: DynamicToolSession)
}
