package me.rerere.rikkahub.data.ai.mcp

import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.InputSchema
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpSchemaReferencesTest {
    @Test
    fun `ToolSchema defs are expanded before conversion to persisted input schema`() {
        val toolSchema = ToolSchema(
            properties = Json.parseToJsonElement(
                """{"item":{"${'$'}ref":"#/${'$'}defs/Item"}}""",
            ).jsonObject,
            required = listOf("item"),
            defs = Json.parseToJsonElement(
                """{"Item":{"type":"object","properties":{"name":{"type":"string"}}}}""",
            ).jsonObject,
        )

        val stored = toolSchema.toSchemas().first as InputSchema.Obj
        val item = stored.properties.getValue("item").jsonObject

        assertEquals("object", item.getValue("type").jsonPrimitive.content)
        assertEquals("string", item.getValue("properties").jsonObject
            .getValue("name").jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals(listOf("item"), stored.required)
        assertNoReferences(stored.properties)
    }

    @Test
    fun `definitions and escaped JSON Pointer tokens are expanded`() {
        val schema = Json.parseToJsonElement(
            """{"definitions":{"a/b~c":{"type":"integer"}},"properties":{"legacy":{"${'$'}ref":"#/definitions/a~1b~0c"}}}""",
        ).jsonObject

        val expanded = schema.expandInternalSchemaReferences()

        assertEquals("integer", expanded.getValue("properties").jsonObject
            .getValue("legacy").jsonObject.getValue("type").jsonPrimitive.content)
        assertNoReferences(expanded)
    }

    @Test
    fun `property pointers expand and reference allOf siblings merge compatible constraints`() {
        val schema = Json.parseToJsonElement(
            """{
                "${'$'}defs":{"Base":{"allOf":[{"properties":{"base":{"type":"string"}}}],"pattern":"^base$"}},
                "properties":{
                    "source":{"type":"integer"},
                    "copy":{"${'$'}ref":"#/properties/source"},
                    "combined":{"${'$'}ref":"#/${'$'}defs/Base","allOf":[{"properties":{"extra":{"type":"boolean"}}}],"pattern":"^extra$"}
                }
            }""",
        ).jsonObject

        val expanded = schema.expandInternalSchemaReferences().getValue("properties").jsonObject
        val combined = expanded.getValue("combined").jsonObject

        assertEquals("integer", expanded.getValue("copy").jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals("^base$", combined.getValue("pattern").jsonPrimitive.content)
        assertFalse(combined.containsKey("allOf"))
        assertEquals(setOf("base", "extra"), combined.getValue("properties").jsonObject.keys)
        assertTrue(combined.getValue("description").jsonPrimitive.content.contains("Unmerged allOf branch"))
        assertNoReferences(schema.expandInternalSchemaReferences())
    }

    @Test
    fun `allOf merges properties required descriptions and numeric bounds`() {
        val schema = Json.parseToJsonElement(
            """{
                "properties":{
                    "object":{
                        "type":"object",
                        "allOf":[
                            {"properties":{"base":{"type":"string"}},"required":["base"],"description":"Base fields"},
                            {"properties":{"extra":{"type":"boolean"}},"required":["extra"],"description":"Extra fields"}
                        ]
                    },
                    "number":{"type":"integer","allOf":[{"minimum":2},{"minimum":4}]},
                    "integerIntersection":{"type":"number","allOf":[{"type":"integer"}]}
                }
            }""",
        ).jsonObject

        val expanded = schema.expandInternalSchemaReferences().getValue("properties").jsonObject
        val objectSchema = expanded.getValue("object").jsonObject

        assertFalse(objectSchema.containsKey("allOf"))
        assertEquals(setOf("base", "extra"), objectSchema.getValue("properties").jsonObject.keys)
        assertEquals(
            listOf("base", "extra"),
            objectSchema.getValue("required").jsonArray.map { it.jsonPrimitive.content },
        )
        assertTrue(objectSchema.getValue("description").jsonPrimitive.content.contains("Base fields"))
        assertTrue(objectSchema.getValue("description").jsonPrimitive.content.contains("Extra fields"))
        assertEquals("4", expanded.getValue("number").jsonObject.getValue("minimum").jsonPrimitive.content)
        assertFalse(expanded.getValue("number").jsonObject.containsKey("allOf"))
        assertEquals(
            "integer",
            expanded.getValue("integerIntersection").jsonObject.getValue("type").jsonPrimitive.content,
        )
        assertFalse(expanded.getValue("integerIntersection").jsonObject.containsKey("allOf"))
    }

    @Test
    fun `reference siblings extend base properties and required names`() {
        val schema = Json.parseToJsonElement(
            """{
                "${'$'}defs":{"Base":{"type":"object","properties":{"name":{"type":"string"},"score":{"type":"number","minimum":3,"enum":[1,2,3]}},"required":["name"]}},
                "properties":{"extended":{"${'$'}ref":"#/${'$'}defs/Base","properties":{"enabled":{"type":"boolean"},"score":{"minimum":1,"enum":[2,3,4]}},"required":["enabled"]}}
            }""",
        ).jsonObject

        val extended = schema.expandInternalSchemaReferences()
            .getValue("properties").jsonObject.getValue("extended").jsonObject

        assertEquals(
            setOf("name", "score", "enabled"),
            extended.getValue("properties").jsonObject.keys,
        )
        assertEquals(
            listOf("name", "enabled"),
            extended.getValue("required").jsonArray.map { it.jsonPrimitive.content },
        )
        val score = extended.getValue("properties").jsonObject.getValue("score").jsonObject
        assertEquals("3", score.getValue("minimum").jsonPrimitive.content)
        assertEquals(listOf("2", "3"), score.getValue("enum").jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `root refs expand twice before cycle cutoff and unresolved refs retain explanations`() {
        val schema = Json.parseToJsonElement(
            """{"${'$'}defs":{"Node":{"type":"object","properties":{"next":{"${'$'}ref":"#/${'$'}defs/Node"}}}},"properties":{"root":{"${'$'}ref":"#"},"external":{"${'$'}ref":"https://example.com/schema.json#/Thing","description":"kept"},"missing":{"${'$'}ref":"#/definitions/Unknown"},"recursive":{"${'$'}ref":"#/${'$'}defs/Node"}}}""",
        ).jsonObject

        val expanded = schema.expandInternalSchemaReferences()
        val properties = expanded.getValue("properties").jsonObject

        val rootRef = properties.getValue("root").jsonObject
        val rootProperties = rootRef.getValue("properties").jsonObject
        val rootCut = rootProperties.getValue("root").jsonObject.getValue("properties").jsonObject
            .getValue("root").jsonObject
        assertTrue(rootCut.getValue("description").jsonPrimitive.content.contains("Recursive schema truncated"))
        assertEquals("object", rootCut.getValue("type").jsonPrimitive.content)
        assertEquals("object", rootProperties.getValue("recursive").jsonObject
            .getValue("type").jsonPrimitive.content)
        val externalDescription = properties.getValue("external").jsonObject
            .getValue("description").jsonPrimitive.content
        assertTrue(externalDescription.startsWith("kept"))
        assertTrue(externalDescription.contains("was not expanded"))
        assertEquals("object", properties.getValue("external").jsonObject.getValue("type").jsonPrimitive.content)
        assertTrue(properties.getValue("missing").jsonObject.getValue("description").jsonPrimitive.content
            .contains("was not expanded"))
        assertEquals("object", properties.getValue("missing").jsonObject.getValue("type").jsonPrimitive.content)
        val recursiveCut = properties.getValue("recursive").jsonObject.getValue("properties").jsonObject
            .getValue("next").jsonObject.getValue("properties").jsonObject
            .getValue("next").jsonObject
        assertTrue(recursiveCut.getValue("description").jsonPrimitive.content.contains("Recursive schema truncated"))
        assertTrue(recursiveCut.getValue("description").jsonPrimitive.content.contains("Node"))
        assertNoReferences(expanded)
    }

    @Test
    fun `recursive array cutoff preserves the referenced target type`() {
        val schema = Json.parseToJsonElement(
            """{"${'$'}defs":{"Node":{"type":"array","items":{"${'$'}ref":"#/${'$'}defs/Node"}}},"properties":{"root":{"${'$'}ref":"#/${'$'}defs/Node"}}}""",
        ).jsonObject

        val root = schema.expandInternalSchemaReferences().getValue("properties").jsonObject
            .getValue("root").jsonObject
        val cut = root.getValue("items").jsonObject.getValue("items").jsonObject

        assertEquals("array", cut.getValue("type").jsonPrimitive.content)
        assertTrue(cut.getValue("description").jsonPrimitive.content.contains("Node"))
    }

    private fun assertNoReferences(element: JsonElement) {
        when (element) {
            is JsonObject -> {
                assertFalse(element.containsKey("\$ref"))
                element.values.forEach(::assertNoReferences)
            }

            is JsonArray -> element.forEach(::assertNoReferences)
            else -> Unit
        }
    }
}
