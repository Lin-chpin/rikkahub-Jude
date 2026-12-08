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

        assertFalse(heartbeatWeather.needsApproval)
        assertTrue(weather.needsApproval)
        assertTrue(heartbeatWeather.description.contains("Android location permission"))
        assertFalse(heartbeatWeather.description.contains("user approval"))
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
    fun heartbeatRemovesMomentImageFieldsAndRejectsForcedImageRequests() = runBlocking {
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
        assertFalse("image_prompt" in schema.properties)
        assertFalse("reference_subjects" in schema.properties)

        val result = filtered.execute(buildJsonObject {
            put("content", "A quiet afternoon")
            put("image_prompt", "draw the assistant")
            put("reference_subjects", kotlinx.serialization.json.buildJsonArray { add("assistant") })
        }).single()

        assertFalse(executed)
        assertTrue((result as me.rerere.ai.ui.UIMessagePart.Text).text.contains("\"published\":false"))
    }
}
