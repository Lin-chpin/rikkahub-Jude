package me.rerere.rikkahub.data.ai.tools

import me.rerere.rikkahub.data.ai.tools.runtime.ToolRuntimeOptions
import me.rerere.rikkahub.data.ai.tools.runtime.ToolRuntimeSession
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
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

class VoiceToolOnDemandTest {
    @Test
    fun voiceToolAcceptsAnOptionalPacePerSegment() {
        val tool = ttsTool(null)
        val schema = tool.parameters() as InputSchema.Obj
        val item = schema.properties.getValue("segments").jsonObject.getValue("items").jsonObject
        assertEquals(listOf(JsonPrimitive("type"), JsonPrimitive("text")), item.getValue("required").jsonArray)
        val pace = item.getValue("properties").jsonObject.getValue("pace").jsonObject
        val types = pace.getValue("anyOf").jsonArray.map { it.jsonObject.getValue("type") }
        assertEquals(listOf(JsonPrimitive("string"), JsonPrimitive("number")), types)
        assertTrue("Only for type=voice" in tool.description)
    }

    @Test
    fun voiceSchemaAndDirectorGuidanceAreResidentWithOrWithoutMcpTools() {
        for (mcpCount in listOf(0, 1, 41)) {
            val fixture = fixture(mcpCount = mcpCount)
            val initial = fixture.session.exposedTools()
            val voice = initial.single { it.name == CHAT_VOICE_REPLY_TOOL_NAME }
            assertSame(fixture.voiceTool, voice)
            assertTrue(DIRECTOR_GUIDANCE in voice.description)
            assertTrue(DIRECTOR_GUIDANCE in voice.parameters().toString())
            assertEquals(mcpCount > 0, initial.any { it.name == "mcp_call" })
            assertFalse(initial.any { it.name == "load_tools" || it.name.startsWith("mcp__") })
            val index = fixture.session.systemPrompt()
            assertFalse(CHAT_VOICE_REPLY_TOOL_NAME in index)
            assertFalse(DIRECTOR_GUIDANCE in index)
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
    fun fullAndAutomaticPoliciesRetainVoiceToolAtStepZero() {
        for (policy in listOf(McpToolLoadingPolicy.ALWAYS_FULL, McpToolLoadingPolicy.AUTO)) {
            for (mcpCount in listOf(0, 13, 41)) {
                val fixture = fixture(policy, mcpCount)
                assertSame(fixture.voiceTool, fixture.session.exposedTools().single { it.name == CHAT_VOICE_REPLY_TOOL_NAME })
            }
        }
    }

    @Test
    fun disabledVoiceToolDoesNotCreateADynamicCatalogWithoutMcpTools() {
        val catalog = ToolCatalog()
        val plan = catalog.createPlan(Settings(mcpToolLoadingPolicy = McpToolLoadingPolicy.ALWAYS_ON_DEMAND), Assistant(), emptyList(), 0)
        assertEquals(ToolCatalogTier.FULL_SCHEMA, plan.tier)
    }


    private fun fixture(policy: McpToolLoadingPolicy = McpToolLoadingPolicy.ALWAYS_ON_DEMAND, mcpCount: Int = 0): Fixture {
        val server = McpServerConfig.StreamableHTTPServer(commonOptions = McpCommonOptions(
            name = "test-server",
            tools = (1..mcpCount).map { McpTool(name = "tool$it", description = "Tool $it") },
        ))
        val voiceTool = Tool(
            name = CHAT_VOICE_REPLY_TOOL_NAME,
            description = "Spoken reply. $DIRECTOR_GUIDANCE",
            parameters = { InputSchema.Obj(buildJsonObject { put("description", DIRECTOR_GUIDANCE) }) },
            execute = { listOf(UIMessagePart.Text("accepted")) },
        )
        val runtime = buildMcpTools(server.commonOptions.tools.map { server.id to it }) { _, _, _ -> emptyList() }
        val allTools = listOf(voiceTool) + runtime
        val catalog = ToolCatalog()
        val plan = catalog.createPlan(
            settings = Settings(mcpServers = listOf(server), mcpToolLoadingPolicy = policy),
            assistant = Assistant(mcpServers = setOf(server.id)),
            allTools = allTools,
            totalToolCount = allTools.size,
        )
        return Fixture(voiceTool, plan, ToolRuntimeSession(plan, ToolRuntimeOptions()))
    }

    private data class Fixture(val voiceTool: Tool, val plan: ToolCatalogPlan, val session: ToolRuntimeSession)

    private companion object {
        const val DIRECTOR_GUIDANCE = "Private ElevenLabs voice worldbook performance rules"
    }
}
