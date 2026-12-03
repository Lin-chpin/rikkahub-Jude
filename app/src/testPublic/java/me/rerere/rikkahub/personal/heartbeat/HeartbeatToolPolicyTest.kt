package me.rerere.rikkahub.personal.heartbeat

import kotlinx.serialization.json.Json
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
}
