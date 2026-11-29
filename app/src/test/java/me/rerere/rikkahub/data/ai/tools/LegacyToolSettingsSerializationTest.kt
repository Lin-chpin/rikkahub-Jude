package me.rerere.rikkahub.data.ai.tools

import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.datastore.McpToolLoadingPolicy
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class LegacyToolSettingsSerializationTest {
    @Test
    fun legacySettingsJsonDefaultsToFullLoading() {
        val settings = JsonInstant.decodeFromString<Settings>("{}")

        assertEquals(McpToolLoadingPolicy.ALWAYS_FULL, settings.mcpToolLoadingPolicy)
    }

    @Test
    fun legacyMcpServerAndToolJsonDefaultNewFields() {
        val legacyJson = """{
            "type":"streamable_http",
            "commonOptions":{
                "name":"legacy-server",
                "tools":[{"name":"lookup"}]
            },
            "url":"https://example.invalid/mcp"
        }"""

        val server = JsonInstant.decodeFromString<McpServerConfig>(legacyJson)

        assertEquals("", server.commonOptions.usageGuide)
        assertEquals(1, server.commonOptions.tools.size)
        assertFalse(server.commonOptions.tools.single().pinned)
    }
}
