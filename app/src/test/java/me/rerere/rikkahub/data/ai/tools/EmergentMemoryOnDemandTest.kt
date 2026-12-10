package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.McpToolLoadingPolicy
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.voice.CHAT_VOICE_REPLY_TOOL_NAME
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class EmergentMemoryOnDemandTest {
    @Test
    fun indexDistinguishesEventMemoryFromVoiceAndPermanentMemoryWithoutFullInstructions() = runBlocking {
        val fixture = fixture()
        val tools = fixture.session.toolsForStep(emptyList())
        assertFalse(tools.any { it.name == EMERGENT_MEMORY_TOOL_NAME })
        assertFalse(tools.any { it.name == CHAT_VOICE_REPLY_TOOL_NAME })
        assertTrue(tools.any { it.name == "memory_tool" })
        val index = fixture.session.dynamicPrompt(emptyList())
        assertTrue(index.lines().single { EMERGENT_MEMORY_TOOL_NAME in it }.contains("keyword-triggered"))
        assertTrue(index.lines().single { EMERGENT_MEMORY_TOOL_NAME in it }.contains("memory_tool"))
        assertTrue(index.lines().single { CHAT_VOICE_REPLY_TOOL_NAME in it }.contains("spoken voice"))
        assertFalse("FULL_WRITE_INSTRUCTIONS" in index)
        val loader = tools.single { it.name == "load_tools" }
        loader.execute(Json.parseToJsonElement("""{"names":["$EMERGENT_MEMORY_TOOL_NAME"]}"""))
        assertSame(fixture.memoryTool, fixture.session.toolsForStep(emptyList()).single { it.name == EMERGENT_MEMORY_TOOL_NAME })
        assertFalse(fixture.session.toolsForStep(emptyList()).any { it.name == CHAT_VOICE_REPLY_TOOL_NAME })
    }

    @Test
    fun fullAndAutomaticPoliciesKeepEventMemoryDirectlyAvailable() {
        for (policy in listOf(McpToolLoadingPolicy.ALWAYS_FULL, McpToolLoadingPolicy.AUTO)) {
            val fixture = fixture(policy)
            assertSame(fixture.memoryTool, fixture.session.toolsForStep(emptyList()).single { it.name == EMERGENT_MEMORY_TOOL_NAME })
        }
    }

    @Test
    fun completedHistoryDoesNotMakeEmergentMemoryResidentButPendingCurrentCallsRemainUsable() {
        val fixture = fixture()
        val user = UIMessage.user("hello")
        val pending = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Tool("memory-1", EMERGENT_MEMORY_TOOL_NAME, "{}")))
        assertTrue(fixture.session.toolsForStep(listOf(user, pending)).any { it.name == EMERGENT_MEMORY_TOOL_NAME })
        val complete = pending.copy(parts = listOf(UIMessagePart.Tool("memory-1", EMERGENT_MEMORY_TOOL_NAME, "{}", listOf(UIMessagePart.Text("saved")))))
        assertFalse(fixture.session.toolsForStep(listOf(user, complete, user)).any { it.name == EMERGENT_MEMORY_TOOL_NAME })
    }

    private fun fixture(policy: McpToolLoadingPolicy = McpToolLoadingPolicy.ALWAYS_ON_DEMAND): Fixture {
        val memory = Tool(EMERGENT_MEMORY_TOOL_NAME, "FULL_WRITE_INSTRUCTIONS", execute = { emptyList() })
        val voice = Tool(CHAT_VOICE_REPLY_TOOL_NAME, "FULL_VOICE_INSTRUCTIONS", execute = { emptyList() })
        val permanent = Tool("memory_tool", "permanent memory", execute = { emptyList() })
        val allTools = listOf(memory, voice, permanent)
        val catalog = ToolCatalog()
        val plan = catalog.createPlan(Settings(mcpToolLoadingPolicy = policy), Assistant(), allTools, allTools.size, emptyMap())
        return Fixture(memory, DynamicToolSession(catalog, plan) { _, _, _ -> emptyList() })
    }

    private data class Fixture(val memoryTool: Tool, val session: DynamicToolSession)
}
