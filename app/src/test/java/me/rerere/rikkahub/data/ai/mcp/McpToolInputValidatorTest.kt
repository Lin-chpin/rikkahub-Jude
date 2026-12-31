package me.rerere.rikkahub.data.ai.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.InputSchema
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.uuid.Uuid

class McpToolInputValidatorTest {
    @Test
    fun commandDistinguishesQuotedValuesAndRejectsUnsupportedOneOf() {
        val schema = Json.parseToJsonElement(
            """{"properties":{"value":{"oneOf":[{"type":"string"},{"type":"integer"},{"type":"boolean"},{"type":"null"}]}}}"""
        ).jsonObject
        for (value in listOf("\"001\"", "\"true\"", "\"null\"", "1", "true", "null")) {
            val args = Json.parseToJsonElement("{\"value\":" + value + "}").jsonObject
            assertNull(schema.validateMcpCommandInput(args))
        }
        val ambiguous = Json.parseToJsonElement("""{"oneOf":[{"pattern":"x"},{}]}""").jsonObject
        val empty = Json.parseToJsonElement("{}").jsonObject
        assertNotNull(ambiguous.validateMcpCommandInput(empty))
        assertNull(ambiguous.validateMcpToolInput(empty))
    }

    @Test
    fun `oneOf accepts arguments matching exactly one branch`() {
        val schema = Json.parseToJsonElement(
            """{"type":"object","oneOf":[
                {"type":"object","properties":{"email":{"type":"string"}},"required":["email"],"additionalProperties":false},
                {"type":"object","properties":{"userId":{"type":"integer"}},"required":["userId"],"additionalProperties":false}
            ]}""",
        ).jsonObject

        assertNull(schema.validateMcpToolInput(Json.parseToJsonElement("""{"email":"a@b.c"}""").jsonObject))
        assertNull(schema.validateMcpToolInput(Json.parseToJsonElement("""{"userId":42}""").jsonObject))
        assertNotNull(schema.validateMcpToolInput(Json.parseToJsonElement("""{"email":"a@b.c","userId":42}""").jsonObject))
        assertNotNull(schema.validateMcpToolInput(Json.parseToJsonElement("""{"other":true}""").jsonObject))
    }

    @Test
    fun `nested oneOf is validated before the MCP execution closure`() {
        val schema = Json.parseToJsonElement(
            """{"type":"object","properties":{"selection":{"oneOf":[
                {"type":"object","properties":{"query":{"type":"string"}},"required":["query"]},
                {"type":"object","properties":{"url":{"type":"string"}},"required":["url"]}
            ]}},"required":["selection"]}""",
        ).jsonObject

        assertNotNull(schema.validateMcpToolInput(
            Json.parseToJsonElement("""{"selection":{"query":"hello","url":"https://example.com"}}""").jsonObject,
        ))
    }

    @Test
    fun `oneOf pattern branches skip strict matching to avoid regex dialect differences`() {
        val schema = Json.parseToJsonElement(
            """{"type":"object","oneOf":[
                {"type":"object","properties":{"code":{"type":"string","pattern":"^A"}},"required":["code"]},
                {"type":"object","properties":{"code":{"type":"string","pattern":"Z$"}},"required":["code"]}
            ]}""",
        ).jsonObject

        assertNull(schema.validateMcpToolInput(Json.parseToJsonElement("""{"code":"ABC"}""").jsonObject))
        assertNull(schema.validateMcpToolInput(Json.parseToJsonElement("""{"code":"AZ"}""").jsonObject))
    }

    @Test
    fun `oneOf validation is skipped when a reference was truncated`() {
        val schema = Json.parseToJsonElement(
            """{"type":"object","oneOf":[
                {"type":"object","description":"[Schema ref: https://example.com/schema was not expanded]"},
                {"type":"object","properties":{"userId":{"type":"integer"}},"required":["userId"]}
            ]}""",
        ).jsonObject

        assertNull(schema.validateMcpToolInput(Json.parseToJsonElement("""{"userId":1.0}""").jsonObject))
    }

    @Test
    fun `integer branches accept integral decimal notation`() {
        val schema = Json.parseToJsonElement(
            """{"type":"object","oneOf":[
                {"type":"object","properties":{"id":{"type":"integer"}},"required":["id"]},
                {"type":"object","properties":{"name":{"type":"string"}},"required":["name"]}
            ]}""",
        ).jsonObject

        assertNull(schema.validateMcpToolInput(Json.parseToJsonElement("""{"id":1e3}""").jsonObject))
    }

    @Test
    fun `unsupported tuple items and boolean exclusive bounds skip strict matching`() {
        val schema = Json.parseToJsonElement(
            """{"type":"object","oneOf":[
                {"type":"object","properties":{"values":{"type":"array","items":[{"type":"string"},{"type":"integer"}]}}},
                {"type":"object","properties":{"values":{"type":"array","items":{"type":"string"}}}},
                {"type":"object","properties":{"count":{"type":"number","minimum":1,"exclusiveMinimum":true}}}
            ]}""",
        ).jsonObject

        assertNull(schema.validateMcpToolInput(Json.parseToJsonElement("""{"values":["x",1]}""").jsonObject))
    }

    @Test
    fun `oneOf Java-only pattern syntax skips strict matching`() {
        val schema = Json.parseToJsonElement(
            """{"type":"object","oneOf":[
                {"type":"object","properties":{"code":{"type":"string","pattern":"\\A[A-Z]+\\z"}},"required":["code"]},
                {"type":"object","properties":{"code":{"type":"string","pattern":"[A-Z]+"}},"required":["code"]}
            ]}""",
        ).jsonObject

        assertNull(schema.validateMcpToolInput(Json.parseToJsonElement("""{"code":"ABC"}""").jsonObject))
    }

    @Test
    fun `MCP tool execution is skipped when Gemini arguments match overlapping oneOf branches`() = runBlocking {
        val called = AtomicBoolean(false)
        val schema = Json.parseToJsonElement(
            """{"type":"object","oneOf":[
                {"type":"object","properties":{"email":{"type":"string"}},"required":["email"]},
                {"type":"object","properties":{"userId":{"type":"integer"}},"required":["userId"]}
            ]}""",
        ).jsonObject
        val tool = McpTool(
            name = "lookup",
            inputSchema = InputSchema.Obj(properties = Json.parseToJsonElement("""{"email":{"type":"string"}}""").jsonObject),
            validationSchema = schema,
        )
        val executable = buildMcpTools(listOf(Uuid.random() to tool)) { _, _, _ ->
            called.set(true)
            emptyList()
        }.single()

        val error = runCatching {
            executable.execute(Json.parseToJsonElement("""{"email":"a@b.c","userId":42}"""))
        }.exceptionOrNull()

        assertTrue(error is me.rerere.rikkahub.data.ai.ToolExecutionException)
        assertTrue(error?.cause?.message?.contains("matched 2") == true)
        assertFalse(called.get())
    }

    @Test
    fun `legacy stored schema still validates nested oneOf before remote execution`() = runBlocking {
        val called = AtomicBoolean(false)
        val legacyInputSchema = Json.parseToJsonElement(
            """{"selection":{"oneOf":[
                {"type":"object","properties":{"query":{"type":"string"}},"required":["query"]},
                {"type":"object","properties":{"url":{"type":"string"}},"required":["url"]}
            ]}}""",
        ).jsonObject
        val tool = McpTool(
            name = "legacy_lookup",
            inputSchema = InputSchema.Obj(properties = legacyInputSchema),
        )
        val executable = buildMcpTools(listOf(Uuid.random() to tool)) { _, _, _ ->
            called.set(true)
            emptyList()
        }.single()

        val error = runCatching {
            executable.execute(Json.parseToJsonElement("""{"selection":{"query":"hello","url":"https://example.com"}}"""))
        }.exceptionOrNull()

        assertTrue(error is me.rerere.rikkahub.data.ai.ToolExecutionException)
        assertTrue(error?.cause?.message?.contains("matched 2") == true)
        assertFalse(called.get())
    }
}
