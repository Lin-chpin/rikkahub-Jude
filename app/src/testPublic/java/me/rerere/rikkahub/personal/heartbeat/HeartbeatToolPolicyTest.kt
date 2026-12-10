package me.rerere.rikkahub.personal.heartbeat

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.put
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.tools.LOCAL_WEATHER_TOOL_NAME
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
    fun liveHeartbeatOffersEnabledWeatherWithLegacySavedToolLists() {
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

        val heartbeatWeather = HeartbeatToolPolicy(savedConfig).filter(listOf(weather)).single()

        assertSame(weather, heartbeatWeather)
        assertTrue(weather.needsApproval)
        assertEquals(weather.description, heartbeatWeather.description)
        assertSame(weather.execute, heartbeatWeather.execute)
    }

    @Test
    fun readOnlyDiagnosticsOfferWeatherOnlyWhenTheAssistantRegistersIt() {
        val policy = HeartbeatToolPolicy(HeartbeatConfig(readOnlyToolNames = emptySet()))
        val tools = policy.filter(listOf(weather), HeartbeatExecutionMode.READ_ONLY_TEST)

        assertEquals(LOCAL_WEATHER_TOOL_NAME, tools.single().name)
        assertFalse(tools.single().needsApproval)
        assertTrue(policy.filter(emptyList(), HeartbeatExecutionMode.READ_ONLY_TEST).isEmpty())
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
            assertSame(tools, policy.filter(tools))
            assertTrue(policy.filter(listOf(memory, emergent), HeartbeatExecutionMode.READ_ONLY_TEST).isEmpty())
        }
    }
}
