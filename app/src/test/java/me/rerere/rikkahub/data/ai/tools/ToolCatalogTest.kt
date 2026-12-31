package me.rerere.rikkahub.data.ai.tools

import me.rerere.rikkahub.data.datastore.McpToolLoadingPolicy
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Test

class ToolCatalogTest {
    @Test
    fun voiceToolAloneDoesNotRequireAnOnDemandCatalog() {
        val tools = listOf(ttsTool(null))
        val plan = ToolCatalog().createPlan(
            Settings(mcpToolLoadingPolicy = McpToolLoadingPolicy.ALWAYS_ON_DEMAND),
            Assistant(), tools, tools.size,
        )
        assertEquals(ToolCatalogTier.FULL_SCHEMA, plan.tier)
        assertEquals(tools, plan.baseTools)
    }

    @Test
    fun automaticTierBoundariesUseTheSelectedThresholds() {
        assertEquals(ToolCatalogTier.FULL_SCHEMA, ToolCatalog.tierFor(12, 11, McpToolLoadingPolicy.AUTO))
        assertEquals(ToolCatalogTier.COMPACT_PROXY, ToolCatalog.tierFor(13, 11, McpToolLoadingPolicy.AUTO))
        assertEquals(ToolCatalogTier.COMPACT_PROXY, ToolCatalog.tierFor(40, 11, McpToolLoadingPolicy.AUTO))
        assertEquals(ToolCatalogTier.COMPACT_PROXY, ToolCatalog.tierFor(41, 11, McpToolLoadingPolicy.AUTO))
    }

    @Test
    fun tenOrFewerMcpToolsRemainFullSchemaInAutomaticMode() {
        assertEquals(ToolCatalogTier.FULL_SCHEMA, ToolCatalog.tierFor(50, 10, McpToolLoadingPolicy.AUTO))
    }

    @Test
    fun explicitPoliciesOverrideAutomaticTiering() {
        assertEquals(ToolCatalogTier.FULL_SCHEMA, ToolCatalog.tierFor(100, 80, McpToolLoadingPolicy.ALWAYS_FULL))
        for (count in listOf(1, 11, 100)) {
            assertEquals(ToolCatalogTier.COMPACT_PROXY, ToolCatalog.tierFor(
                count + 1, count, McpToolLoadingPolicy.ALWAYS_ON_DEMAND,
            ))
        }
    }
}
