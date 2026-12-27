package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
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
    fun voiceSchemaAndDirectorGuidanceAreAbsentUntilExplicitlyLoadedWithOrWithoutMcpTools() = runBlocking {
        for (mcpCount in listOf(0, 1, 41)) {
            val fixture = fixture(mcpCount = mcpCount)
            val initial = fixture.session.toolsForStep(emptyList())
            assertFalse(initial.any { it.name == CHAT_VOICE_REPLY_TOOL_NAME })
            assertFalse(initial.any { DIRECTOR_GUIDANCE in it.description })
            val index = fixture.session.dynamicPrompt(emptyList())
            assertTrue(CHAT_VOICE_REPLY_TOOL_NAME in index)
            assertFalse(DIRECTOR_GUIDANCE in index)
            val load = initial.single { it.name == "load_tools" }
            val receipt = load.execute(Json.parseToJsonElement("""{"names":["$CHAT_VOICE_REPLY_TOOL_NAME"]}"""))
                .single() as UIMessagePart.Text

            val loaded = fixture.session.toolsForStep(emptyList()).single { it.name == CHAT_VOICE_REPLY_TOOL_NAME }
            assertSame(fixture.voiceTool, loaded)
            assertTrue(DIRECTOR_GUIDANCE in loaded.description)
            assertTrue(DIRECTOR_GUIDANCE in loaded.parameters().toString())
            assertTrue(CHAT_VOICE_REPLY_TOOL_NAME in receipt.text)
            assertTrue("Call the loaded tool" in receipt.text)
            assertFalse(CHAT_VOICE_REPLY_TOOL_NAME in fixture.session.dynamicPrompt(emptyList()))
            assertEquals(listOf(CHAT_VOICE_REPLY_TOOL_NAME), fixture.session.activatedTools.map { it.name })
        }
    }

    @Test
    fun completedVoiceHistoryDoesNotRestoreItsSchemaInAFreshSession() {
        val fixture = fixture()
        val history = listOf(
            userMessage(),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(
                UIMessagePart.Tool("voice-1", CHAT_VOICE_REPLY_TOOL_NAME, "{}", listOf(UIMessagePart.Text("accepted"))),
            )),
            userMessage(),
        )
        assertFalse(fixture.session.toolsForStep(history).any { it.name == CHAT_VOICE_REPLY_TOOL_NAME })
        assertTrue(CHAT_VOICE_REPLY_TOOL_NAME in fixture.session.dynamicPrompt(history))
        assertFalse(DIRECTOR_GUIDANCE in fixture.session.dynamicPrompt(history))
    }

    @Test
    fun onlyPendingVoiceCallsInTheCurrentTurnRestoreTheSchema() {
        val fixture = fixture()
        val currentTurn = listOf(
            userMessage(),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(
                UIMessagePart.Tool("voice-1", CHAT_VOICE_REPLY_TOOL_NAME, "{}"),
            )),
        )
        assertTrue(fixture.session.toolsForStep(currentTurn).any { it.name == CHAT_VOICE_REPLY_TOOL_NAME })
        assertFalse(CHAT_VOICE_REPLY_TOOL_NAME in fixture.session.dynamicPrompt(currentTurn))
        assertFalse(fixture.session.toolsForStep(currentTurn + userMessage()).any { it.name == CHAT_VOICE_REPLY_TOOL_NAME })
    }

    @Suppress("DEPRECATION")
    @Test
    fun completedLegacyVoiceCallsDoNotRestoreTheSchemaEvenWithoutANewerUserMessage() {
        val fixture = fixture()
        val history = listOf(
            userMessage(),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(
                UIMessagePart.ToolCall("voice-1", CHAT_VOICE_REPLY_TOOL_NAME, "{}"),
            )),
            UIMessage(role = MessageRole.TOOL, parts = listOf(
                UIMessagePart.ToolResult("voice-1", CHAT_VOICE_REPLY_TOOL_NAME, JsonPrimitive("accepted"), buildJsonObject {}),
            )),
        )
        assertTrue(fixture.session.toolsForStep(history.take(2)).any { it.name == CHAT_VOICE_REPLY_TOOL_NAME })
        assertFalse(fixture.session.toolsForStep(history).any { it.name == CHAT_VOICE_REPLY_TOOL_NAME })
    }

    @Test
    fun fullAndAutomaticPoliciesRetainVoiceToolAtStepZero() {
        for (policy in listOf(McpToolLoadingPolicy.ALWAYS_FULL, McpToolLoadingPolicy.AUTO)) {
            for (mcpCount in listOf(0, 13, 41)) {
                val fixture = fixture(policy, mcpCount)
                assertSame(fixture.voiceTool, fixture.session.toolsForStep(emptyList()).single { it.name == CHAT_VOICE_REPLY_TOOL_NAME })
                assertTrue(fixture.plan.deferredBuiltInTools.isEmpty())
            }
        }
    }

    @Test
    fun disabledVoiceToolDoesNotCreateADynamicCatalogWithoutMcpTools() {
        val catalog = ToolCatalog()
        val plan = catalog.createPlan(Settings(mcpToolLoadingPolicy = McpToolLoadingPolicy.ALWAYS_ON_DEMAND), Assistant(), emptyList(), 0, emptyMap())
        assertFalse(plan.isDynamic)
        assertTrue(plan.deferredBuiltInTools.isEmpty())
    }

    private fun userMessage() = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("hello")))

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
            usageScores = emptyMap(),
        )
        return Fixture(voiceTool, plan, DynamicToolSession(catalog, plan) { _, _, _ -> emptyList() })
    }

    private data class Fixture(val voiceTool: Tool, val plan: ToolCatalogPlan, val session: DynamicToolSession)

    private companion object {
        const val DIRECTOR_GUIDANCE = "Private ElevenLabs voice worldbook performance rules"
    }
}
