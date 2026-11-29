package me.rerere.rikkahub.data.ai.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpJsonRpcPayloadNormalizerTest {
    @Test
    fun `moves result definitions into tool schemas and rewrites recursive schema refs`() {
        val payload = """{
            "jsonrpc":"2.0","id":7,"result":{
                "tools":[{"name":"lookup","inputSchema":{
                    "type":"object",
                    "${'$'}defs":{"shared":{"type":"boolean"},"existing":{"type":"integer"}},
                    "definitions":{"shared":{"type":"string"},"legacy":{"type":"number"}},
                    "properties":{
                        "remote":{"${'$'}ref":"#/definitions/remote"},
                        "nested":{"type":"array","items":{"${'$'}ref":"#/definitions/legacy"}},
                        "shared":{"${'$'}ref":"#/definitions/shared"},
                        "literal":{"type":"string","description":"keep #/definitions/shared as prose"}
                    }
                }}],
                "definitions":{
                    "remote":{"type":"object","properties":{"leaf":{"${'$'}ref":"#/definitions/leaf"}}},
                    "leaf":{"type":"string"},
                    "shared":{"type":"number"}
                }
            }
        }"""

        val normalized = Json.parseToJsonElement(normalizeMcpJsonRpcPayload(payload)).jsonObject
        val result = normalized.getValue("result").jsonObject
        val schema = result.getValue("tools").jsonArray.single().jsonObject
            .getValue("inputSchema").jsonObject
        val defs = schema.getValue("${'$'}defs").jsonObject

        assertFalse(result.containsKey("definitions"))
        assertEquals("object", defs.getValue("remote").jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals("#/${'$'}defs/leaf", defs.getValue("remote").jsonObject.getValue("properties").jsonObject
            .getValue("leaf").jsonObject.getValue("${'$'}ref").jsonPrimitive.content)
        assertEquals("string", defs.getValue("leaf").jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals("boolean", defs.getValue("shared").jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals("integer", defs.getValue("existing").jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals("number", defs.getValue("legacy").jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals("#/${'$'}defs/remote", schema.getValue("properties").jsonObject
            .getValue("remote").jsonObject.getValue("${'$'}ref").jsonPrimitive.content)
        assertEquals("#/${'$'}defs/legacy", schema.getValue("properties").jsonObject
            .getValue("nested").jsonObject.getValue("items").jsonObject.getValue("${'$'}ref").jsonPrimitive.content)
        assertEquals("#/${'$'}defs/shared", schema.getValue("properties").jsonObject
            .getValue("shared").jsonObject.getValue("${'$'}ref").jsonPrimitive.content)
        assertEquals("keep #/definitions/shared as prose", schema.getValue("properties").jsonObject
            .getValue("literal").jsonObject.getValue("description").jsonPrimitive.content)
    }

    @Test
    fun `does not apply unrelated definitions to tool schemas`() {
        val payload = """{"jsonrpc":"2.0","id":1,"result":{"tools":[{"inputSchema":{"properties":{"value":{"${'$'}ref":"#/definitions/A"}}}}],"metadata":{"definitions":{"A":{"type":"string"}}}}}"""

        assertEquals(payload, normalizeMcpJsonRpcPayload(payload))
        assertEquals("not json", normalizeMcpJsonRpcPayload("not json"))
    }

    @Test
    fun `inherits payload definitions into nested JSON RPC result tools`() {
        val payload = """{"jsonrpc":"2.0","id":2,"definitions":{"A":{"type":"string"}},"result":{"tools":[{"inputSchema":{"properties":{"value":{"${'$'}ref":"#/definitions/A"}}}}]}}"""

        val normalized = Json.parseToJsonElement(normalizeMcpJsonRpcPayload(payload)).jsonObject
        val result = normalized.getValue("result").jsonObject
        val schema = result.getValue("tools").jsonArray.single().jsonObject.getValue("inputSchema").jsonObject

        assertFalse(normalized.containsKey("definitions"))
        assertEquals("string", schema.getValue("${'$'}defs").jsonObject.getValue("A")
            .jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals("#/${'$'}defs/A", schema.getValue("properties").jsonObject.getValue("value")
            .jsonObject.getValue("${'$'}ref").jsonPrimitive.content)
    }
}
