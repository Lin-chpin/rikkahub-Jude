package me.rerere.rikkahub.personal.heartbeat

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.put
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.tools.LOCAL_WEATHER_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.runtime.ExecutionScope
import me.rerere.rikkahub.data.ai.tools.runtime.ToolPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class HeartbeatToolPolicyTest {
    private val weather = Tool(
        name = LOCAL_WEATHER_TOOL_NAME,
        description = "The tool requires user approval before each execution.",
        needsApproval = true,
        execute = { emptyList() },
    )

    @Test
    fun readOnlyScopeHonorsConfiguredReadersButNeverPromotesWritesOrMcp() {
        val reader = weather.copy(name = "custom_reader", needsApproval = false)
        val writer = reader.copy(name = "custom_writer")
        val autonomous = reader.copy(name = "custom_autonomous")
        val mcp = reader.copy(name = "mcp__reader")
        val sentinel = reader.copy(name = SentinelRun.NAME)
        val policy = HeartbeatToolPolicy(HeartbeatConfig(
            readOnlyToolNames = setOf(reader.name, autonomous.name, mcp.name, sentinel.name),
            lowRiskWriteToolNames = setOf(writer.name),
            autonomousToolNames = setOf(autonomous.name),
        ))
        val options = policy.options(HeartbeatExecutionMode.READ_ONLY_TEST)
        assertEquals(ExecutionScope.HEARTBEAT_READ_ONLY_TEST, options.scope)
        assertEquals(ExecutionScope.HEARTBEAT_LIVE, policy.options(HeartbeatExecutionMode.LIVE).scope)
        assertEquals(HeartbeatToolRisk.LOW_RISK_WRITE, ToolPolicy.risk(writer, options))
        val candidates = listOf(reader, writer, autonomous, mcp, sentinel)
        assertEquals(listOf(reader), candidates.filter { ToolPolicy.allowed(it, options) })
    }

    @Test
    fun legacyToolListsCannotOverrideApproval() {
        val savedConfig = Json.decodeFromString<HeartbeatConfig>(
            """
            {
              "enabled": true,
              "allowLowRiskWrites": false,
              "readOnlyToolNames": ["get_time_info"],
              "lowRiskWriteToolNames": ["clipboard_tool"],
              "autonomousToolNames": ["ask_user", "request_voice_call"]
            }
            """.trimIndent(),
        ).normalized()

        val policy = HeartbeatToolPolicy(savedConfig)
        val invitation = weather.copy(name = "request_voice_call")
        val tools = listOf(weather, invitation, weather.copy(name = "ask_user"), weather.copy(name = "mcp__server"))
        assertEquals(listOf(invitation), policy.filter(tools))
        assertTrue(policy.filter(tools, HeartbeatExecutionMode.READ_ONLY_TEST).isEmpty())
        assertTrue(invitation.needsApproval)
        val allowed = weather.copy(needsApproval = false)
        assertSame(allowed, policy.filter(listOf(allowed), HeartbeatExecutionMode.READ_ONLY_TEST).single())
    }

    @Test
    fun liveHeartbeatPreservesMomentImageFieldsAndExecution() = runBlocking {
        var executed = false
        val postMoment = Tool(
            name = "post_moment",
            description = "Post a Moment.",
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("content", buildJsonObject { put("type", "string") })
                        put("image_prompt", buildJsonObject { put("type", "string") })
                        put("reference_subjects", buildJsonObject { put("type", "array") })
                    },
                    required = listOf("content"),
                )
            },
            execute = {
                executed = true
                emptyList()
            },
        )
        val policy = HeartbeatToolPolicy(
            HeartbeatConfig(
                allowLowRiskWrites = true,
                lowRiskWriteToolNames = setOf("post_moment"),
            )
        )

        val filtered = policy.filter(listOf(postMoment)).single()
        val schema = filtered.parameters() as InputSchema.Obj
        assertTrue("image_prompt" in schema.properties)
        assertTrue("reference_subjects" in schema.properties)
        assertSame(postMoment, filtered)

        filtered.execute(buildJsonObject {
            put("content", "A quiet afternoon")
            put("image_prompt", "draw the assistant")
            put("reference_subjects", kotlinx.serialization.json.buildJsonArray { add("assistant") })
        })

        assertTrue(executed)
    }

    @Test
    fun liveToolsDoNotDependOnHeartbeatSwitchButReadOnlyFiltersMemoryWrites() {
        val memory = Tool(name = "memory_tool", description = "Long-term memory", execute = { emptyList() })
        val emergent = Tool(name = "emergent_memory", description = "Event memory", execute = { emptyList() })
        val unknown = Tool(name = "new_chat_tool", description = "Other enabled tool", needsApproval = true, execute = { emptyList() })
        val tools = listOf(memory, emergent, unknown)
        for (enabled in listOf(false, true)) {
            val policy = HeartbeatToolPolicy(HeartbeatConfig(enabled = enabled, readOnlyToolNames = tools.map { it.name }.toSet()))
            assertEquals(listOf(memory, emergent), policy.filter(tools))
            assertTrue(policy.filter(listOf(memory, emergent), HeartbeatExecutionMode.READ_ONLY_TEST).isEmpty())
        }
    }
}
