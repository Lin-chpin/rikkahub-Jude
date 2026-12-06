package me.rerere.rikkahub.data.ai.tools

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.mcp.McpCommonOptions
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.McpTool
import me.rerere.rikkahub.data.db.AppDatabaseFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class ToolSearchIndexSqliteTest {
    @Test
    fun skipsEquivalentCatalogsAndRefreshesSearchAfterChanges() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val databaseName = "tool-index-${Uuid.random()}"
        val database = AppDatabaseFactory.create(context, databaseName)
        try {
            val index = ToolSearchIndex(database)
            val weather = McpTool(name = "weather", description = "weather forecast")
            val hidden = McpTool(name = "evening_weather", description = "weather weather")
            val server = McpServerConfig.StreamableHTTPServer(
                commonOptions = McpCommonOptions(name = "Utilities", tools = listOf(weather, hidden)),
            )
            val catalog = listOf(server)
            val rebuilds = List(2) { async { index.rebuild { catalog } } }.awaitAll()
            assertEquals(1, rebuilds.count { it })

            val pinnedAndReordered = listOf(server.copy(
                commonOptions = server.commonOptions.copy(tools = listOf(hidden, weather.copy(pinned = true))),
            ))
            assertFalse(index.rebuild { pinnedAndReordered })
            val weatherId = ToolSearchIndex.documentsFor(catalog).first().documentId
            val visible = index.search("weather", setOf(weatherId), limit = 1)
            assertEquals(listOf("weather"), visible.map { it.document.toolName })
            assertFalse(visible.single().usedFallback)

            val changed = server.copy(
                commonOptions = server.commonOptions.copy(tools = listOf(
                    weather.copy(description = "temperature alert"),
                )),
            )
            assertTrue(index.rebuild { listOf(changed) })
            val updated = index.search("temperature", limit = 1)
            assertEquals(listOf("weather"), updated.map { it.document.toolName })
            assertFalse(updated.single().usedFallback)
            assertTrue(index.search("evening").isEmpty())

            // A new index instance must clear any persisted rows when its first catalog is empty.
            val restarted = ToolSearchIndex(database)
            assertTrue(restarted.rebuild { emptyList() })
            assertFalse(restarted.rebuild { emptyList() })
            val sqlite = database.openHelper.writableDatabase
            sqlite.query("SELECT COUNT(*) FROM mcp_tool_fts").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(0, cursor.getInt(0))
            }
        } finally {
            database.close()
            context.deleteDatabase(databaseName)
        }
    }
}
