package me.rerere.ai.provider.providers

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.OpenAIAuthType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.json
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiToolSchemaTest {
    @Test
    fun `nullable unions and type arrays become nullable schemas`() {
        val input = Json.parseToJsonElement(
            """{
                "type":"object",
                "properties":{
                    "anyOfUnion":{"anyOf":[{"type":"integer"},{"type":"null"}]},
                    "union":{"oneOf":[{"type":"string","description":"label"},{"type":"null"}],"enum":["a","b"]},
                    "typeArray":{"type":["integer","string","null"]},
                    "multiUnion":{"anyOf":[{"type":"integer"},{"type":"string"},{"type":"null"}]},
                    "multiOneOf":{"oneOf":[{"type":"integer"},{"type":"string"},{"type":"null"}]},
                    "multiType":{"type":["number","string"]},
                    "oneOfOnly":{"oneOf":[{"type":"string"},{"type":"integer"}]}
                },
                "required":["anyOfUnion","union","missing"]
            }""",
        )

        val result = input.toGeminiToolSchema().jsonObject
        val properties = result.getValue("properties").jsonObject
        val anyOfUnion = properties.getValue("anyOfUnion").jsonObject
        val union = properties.getValue("union").jsonObject
        val typeArray = properties.getValue("typeArray").jsonObject
        val multiUnion = properties.getValue("multiUnion").jsonObject
        val multiOneOf = properties.getValue("multiOneOf").jsonObject
        val multiType = properties.getValue("multiType").jsonObject
        val oneOfOnly = properties.getValue("oneOfOnly").jsonObject

        assertEquals("integer", anyOfUnion.getValue("type").jsonPrimitive.content)
        assertEquals("true", anyOfUnion.getValue("nullable").jsonPrimitive.content)
        assertEquals("string", union.getValue("type").jsonPrimitive.content)
        assertEquals("true", union.getValue("nullable").jsonPrimitive.content)
        assertEquals("label", union.getValue("description").jsonPrimitive.content)
        assertEquals(listOf("a", "b"), union.getValue("enum").jsonArray.map { it.jsonPrimitive.content })
        assertFalse(union.containsKey("oneOf"))
        assertEquals("true", typeArray.getValue("nullable").jsonPrimitive.content)
        assertEquals(
            listOf("integer", "string"),
            typeArray.getValue("anyOf").jsonArray.map { it.jsonObject.getValue("type").jsonPrimitive.content },
        )
        assertEquals("true", multiUnion.getValue("nullable").jsonPrimitive.content)
        assertEquals(
            listOf("integer", "string"),
            multiUnion.getValue("anyOf").jsonArray.map { it.jsonObject.getValue("type").jsonPrimitive.content },
        )
        assertEquals("true", multiOneOf.getValue("nullable").jsonPrimitive.content)
        assertFalse(multiOneOf.containsKey("oneOf"))
        assertEquals(
            listOf("integer", "string"),
            multiOneOf.getValue("anyOf").jsonArray.map { it.jsonObject.getValue("type").jsonPrimitive.content },
        )
        assertEquals(
            listOf("number", "string"),
            multiType.getValue("anyOf").jsonArray.map { it.jsonObject.getValue("type").jsonPrimitive.content },
        )
        assertFalse(multiType.containsKey("nullable"))
        assertFalse(oneOfOnly.containsKey("oneOf"))
        assertEquals(
            "[Provide arguments matching exactly one option]",
            oneOfOnly.getValue("description").jsonPrimitive.content,
        )
        assertEquals(
            listOf("string", "integer"),
            oneOfOnly.getValue("anyOf").jsonArray.map { it.jsonObject.getValue("type").jsonPrimitive.content },
        )
        assertEquals(listOf("anyOfUnion", "union"), result.getValue("required").jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `Gemini schema filtering removes unsupported keywords recursively and keeps enum`() {
        val input = Json.parseToJsonElement(
            """{
                "${'$'}schema":"https://json-schema.org/draft/2020-12/schema",
                "${'$'}defs":{"unused":{"type":"string"}},
                "definitions":{"legacy":{"type":"string"}},
                "type":"object",
                "title":"Root title",
                "default":{},
                "additionalProperties":false,
                "allOf":[{"minLength":1}],
                "properties":{
                    "mode":{
                        "${'$'}ref":"#/${'$'}defs/unused",
                        "const":"fixed",
                        "title":"Mode title",
                        "default":"fixed",
                        "type":"string",
                        "format":"uuid",
                        "description":"A mode",
                        "enum":["fixed","other"],
                        "items":{"type":"string","additionalProperties":false}
                },
                "dateTime":{"type":"string","format":"date-time"},
                "constantOnly":{"type":"string","const":"preset"},
                "enumOnly":{"type":"string","enum":["red","blue"]}
                },
                "required":["mode","absent"]
            }""",
        )

        val result = input.toGeminiToolSchema().jsonObject
        val mode = result.getValue("properties").jsonObject.getValue("mode").jsonObject

        listOf("${'$'}schema", "${'$'}defs", "definitions", "title", "default", "additionalProperties", "allOf")
            .forEach { assertFalse(result.containsKey(it)) }
        listOf("${'$'}ref", "const", "title", "default").forEach { assertFalse(mode.containsKey(it)) }
        assertEquals(listOf("fixed"), mode.getValue("enum").jsonArray.map { it.jsonPrimitive.content })
        assertFalse(mode.containsKey("format"))
        assertTrue(mode.getValue("description").jsonPrimitive.content.contains("A mode"))
        assertTrue(mode.getValue("description").jsonPrimitive.content.contains("uuid"))
        assertFalse(mode.getValue("items").jsonObject.containsKey("additionalProperties"))
        val properties = result.getValue("properties").jsonObject
        assertEquals(
            "date-time",
            properties.getValue("dateTime").jsonObject.getValue("format").jsonPrimitive.content,
        )
        assertEquals(
            listOf("preset"),
            properties.getValue("constantOnly").jsonObject.getValue("enum").jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(
            listOf("red", "blue"),
            properties.getValue("enumOnly").jsonObject.getValue("enum").jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(listOf("mode"), result.getValue("required").jsonArray.map { it.jsonPrimitive.content })
        assertNoUnsupportedKeys(result)
    }

    @Test
    fun `Gemini required-only oneOf keeps the parent object without duplicating properties`() {
        val input = Json.parseToJsonElement(
            """{
                "type":"object",
                "properties":{
                    "type":{"type":["string","null"],"enum":["page","database","comment"]},
                    "page":{"type":"object","properties":{"id":{"type":"string"}}},
                    "database":{"type":"object","properties":{"id":{"type":"string"}}},
                    "comment":{"type":"object","properties":{"id":{"type":"string"}}}
                },
                "required":["type"],
                "oneOf":[
                    {"required":["page"]},
                    {"required":["database"]},
                    {"required":["comment"]},
                    {"required":["page","database"]}
                ]
            }""",
        )

        val result = input.toGeminiToolSchema().jsonObject
        val properties = result.getValue("properties").jsonObject
        val nullableType = properties.getValue("type").jsonObject
        val description = result.getValue("description").jsonPrimitive.content

        assertEquals("object", result.getValue("type").jsonPrimitive.content)
        assertEquals(setOf("type", "page", "database", "comment"), properties.keys)
        assertEquals(listOf("type"), result.getValue("required").jsonArray.map { it.jsonPrimitive.content })
        assertFalse(result.containsKey("oneOf"))
        assertFalse(result.containsKey("anyOf"))
        assertEquals("string", nullableType.getValue("type").jsonPrimitive.content)
        assertEquals("true", nullableType.getValue("nullable").jsonPrimitive.content)
        assertTrue(description.contains("exactly one option"))
        assertTrue(description.contains("page + database"))
        assertNoUnsupportedKeys(result)
    }

    @Test
    fun `Gemini normalizes general union branches after merging parent required fields`() {
        val input = Json.parseToJsonElement(
            """{
                "oneOf":[
                    {"type":"object","properties":{"page":{"type":"string"}},"required":["page","missing"]},
                    {"type":"object","properties":{"page":{"type":"string"}},"required":["page","missing"]},
                    {"type":"object","properties":{"database":{"type":"string"}},"required":["database"]}
                ]
            }""",
        )

        val result = input.toGeminiToolSchema().jsonObject.getValue("anyOf").jsonArray

        assertEquals(2, result.size)
        val pageBranch = result.first().jsonObject
        assertEquals(
            listOf("page"),
            pageBranch.getValue("required").jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(setOf("page"), pageBranch.getValue("properties").jsonObject.keys)
        assertNoUnsupportedKeys(JsonObject(mapOf("anyOf" to result)))
    }

    @Test
    fun `Gemini schema converts unsupported enum tuple null and empty required shapes`() {
        val input = Json.parseToJsonElement(
            """{
                "type":"object",
                "properties":{
                    "stringEnum":{"enum":["first","second"]},
                    "numericEnum":{"type":"integer","enum":[1,2]},
                    "numericConst":{"type":"integer","const":3},
                    "tuple":{"type":"array","items":[{"type":"string"},{"type":"integer"},{"type":"string"}]},
                    "nullOnly":{"type":"null"},
                    "emptyRequired":{"type":"object","properties":{},"required":["missing"]}
                }
            }""",
        )

        val result = input.toGeminiToolSchema().jsonObject
        val properties = result.getValue("properties").jsonObject
        val stringEnum = properties.getValue("stringEnum").jsonObject
        val numericEnum = properties.getValue("numericEnum").jsonObject
        val numericConst = properties.getValue("numericConst").jsonObject
        val tupleItems = properties.getValue("tuple").jsonObject.getValue("items").jsonObject
        val nullOnly = properties.getValue("nullOnly").jsonObject
        val emptyRequired = properties.getValue("emptyRequired").jsonObject

        assertEquals("string", stringEnum.getValue("type").jsonPrimitive.content)
        assertEquals(
            listOf("first", "second"),
            stringEnum.getValue("enum").jsonArray.map { it.jsonPrimitive.content },
        )
        assertFalse(numericEnum.containsKey("enum"))
        assertTrue(numericEnum.getValue("description").jsonPrimitive.content.contains("Non-string enum"))
        assertFalse(numericConst.containsKey("enum"))
        assertTrue(numericConst.getValue("description").jsonPrimitive.content.contains("Non-string const"))
        assertEquals(2, tupleItems.getValue("anyOf").jsonArray.size)
        assertTrue(tupleItems.getValue("description").jsonPrimitive.content.contains("Tuple item schemas"))
        assertFalse(nullOnly.containsKey("type"))
        assertEquals("true", nullOnly.getValue("nullable").jsonPrimitive.content)
        assertFalse(emptyRequired.containsKey("required"))
        assertNoUnsupportedKeys(result)
    }

    @Test
    fun `Google function declaration omits null parameters`() {
        val tool = Tool(name = "no_parameters", description = "", execute = { emptyList() })
        val body = GoogleProvider(OkHttpClient()).buildCompletionRequestBody(
            emptyList(),
            TextGenerationParams(model = Model(modelId = "tool-model"), tools = listOf(tool)),
        )
        val declaration = body.getValue("tools").jsonArray.first().jsonObject
            .getValue("functionDeclarations").jsonArray.first().jsonObject

        assertFalse(declaration.containsKey("parameters"))
    }

    @Test
    fun `Gemini allOf fallback merges compatible properties bounds and required names`() {
        val input = Json.parseToJsonElement(
            """{
                "type":"object",
                "properties":{
                    "age":{"type":"integer","minimum":1},
                    "integerIntersection":{"type":"number","allOf":[{"type":"integer"}]},
                    "typeConflict":{"type":"object","description":"Outer schema","allOf":[{"type":"string","description":"Legacy branch"}]}
                },
                "allOf":[
                    {
                        "type":"object",
                        "properties":{
                            "age":{"minimum":3,"maximum":12},
                            "name":{"type":"string","minLength":2}
                        },
                        "required":["age","missing"]
                    },
                    {
                        "properties":{
                            "age":{"minimum":2},
                            "name":{"maxLength":8}
                        },
                        "required":["name","age"]
                    }
                ],
                "required":["name"]
            }""",
        )

        val result = input.toGeminiToolSchema().jsonObject
        val properties = result.getValue("properties").jsonObject
        val age = properties.getValue("age").jsonObject
        val name = properties.getValue("name").jsonObject

        assertFalse(result.containsKey("allOf"))
        assertEquals("object", result.getValue("type").jsonPrimitive.content)
        assertEquals(listOf("name", "age"), result.getValue("required").jsonArray.map { it.jsonPrimitive.content })
        assertEquals("3", age.getValue("minimum").jsonPrimitive.content)
        assertEquals("12", age.getValue("maximum").jsonPrimitive.content)
        assertEquals("2", name.getValue("minLength").jsonPrimitive.content)
        assertEquals("8", name.getValue("maxLength").jsonPrimitive.content)
        assertEquals("integer", properties.getValue("integerIntersection").jsonObject
            .getValue("type").jsonPrimitive.content)
        assertTrue(properties.getValue("typeConflict").jsonObject.getValue("description").jsonPrimitive.content
            .contains("Unmerged allOf constraints: type"))
        assertNoUnsupportedKeys(result)
    }

    @Test
    fun `Gemini cleaning is routed only to Google native and exact Gemini OpenAI host`() {
        val tool = schemaTool()
        val params = TextGenerationParams(model = Model(modelId = "tool-model"), tools = listOf(tool))
        val rawSchema = json.encodeToJsonElement(tool.parameters())
        val googleProvider = GoogleProvider(OkHttpClient())

        val geminiChat = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
            .buildChatCompletionRequest(
                messages = emptyList(),
                params = params,
                providerSetting = ProviderSetting.OpenAI(baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai"),
            )
        val otherChat = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
            .buildChatCompletionRequest(
                messages = emptyList(),
                params = params,
                providerSetting = ProviderSetting.OpenAI(baseUrl = "https://api.openai.com/v1"),
            )
        val deepSeekChat = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
            .buildChatCompletionRequest(
                messages = emptyList(),
                params = params,
                providerSetting = ProviderSetting.OpenAI(baseUrl = "https://api.deepseek.com/v1"),
            )
        val lookalikeChat = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
            .buildChatCompletionRequest(
                messages = emptyList(),
                params = params,
                providerSetting = ProviderSetting.OpenAI(baseUrl = "https://generativelanguage.googleapis.com.evil.test/v1"),
            )
        val geminiResponse = ResponseAPI(OkHttpClient()).buildRequestBody(
            ProviderSetting.OpenAI(baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai"),
            emptyList(),
            params,
            stream = false,
        )
        val otherResponse = ResponseAPI(OkHttpClient()).buildRequestBody(
            ProviderSetting.OpenAI(baseUrl = "https://api.openai.com/v1"),
            emptyList(),
            params,
            stream = false,
        )
        val deepSeekResponse = ResponseAPI(OkHttpClient()).buildRequestBody(
            ProviderSetting.OpenAI(baseUrl = "https://api.deepseek.com/v1", useResponseApi = true),
            emptyList(),
            params,
            stream = false,
        )
        val codexResponse = ResponseAPI(OkHttpClient()).buildRequestBody(
            ProviderSetting.OpenAI(
                baseUrl = "https://chatgpt.com/backend-api/codex",
                authType = OpenAIAuthType.CHATGPT_SUBSCRIPTION,
            ),
            emptyList(),
            params,
            stream = false,
        )
        val lookalikeResponse = ResponseAPI(OkHttpClient()).buildRequestBody(
            ProviderSetting.OpenAI(baseUrl = "https://generativelanguage.googleapis.com.evil.test/v1"),
            emptyList(),
            params,
            stream = false,
        )
        val google = GoogleProvider(OkHttpClient()).buildCompletionRequestBody(emptyList(), params)
        val oauth = GeminiOAuthProvider(
            client = OkHttpClient(),
            tokenProvider = object : GeminiOAuthTokenProvider {
                override suspend fun getCredentials() = error("Credentials are not needed to build a request")
                override suspend fun markUnauthorized(accessToken: String) = Unit
            },
            googleWire = googleProvider,
        ).buildRequestContents(emptyList(), params, projectId = "test-project")
        val claude = ClaudeProvider(OkHttpClient(), null).buildMessageRequest(
            providerSetting = ProviderSetting.Claude(apiKey = "test"),
            messages = emptyList(),
            params = params,
        )

        assertEquals("string", chatToolSchema(geminiChat).getValue("properties").jsonObject
            .getValue("choice").jsonObject.getValue("type").jsonPrimitive.content)
        assertTrue(chatToolSchema(geminiChat).getValue("properties").jsonObject
            .getValue("choice").jsonObject.containsKey("nullable"))
        assertEquals(rawSchema, chatToolSchema(otherChat))
        assertEquals(rawSchema, chatToolSchema(deepSeekChat))
        assertEquals(rawSchema, chatToolSchema(lookalikeChat))
        assertEquals(rawSchema, responseToolSchema(otherResponse))
        assertEquals(rawSchema, responseToolSchema(deepSeekResponse))
        assertEquals(rawSchema, responseToolSchema(codexResponse))
        assertEquals(rawSchema, responseToolSchema(lookalikeResponse))
        assertEquals(listOf("choice"), chatToolSchema(geminiChat)
            .getValue("required").jsonArray.map { it.jsonPrimitive.content })
        assertTrue(responseToolSchema(geminiResponse).getValue("properties").jsonObject
            .getValue("choice").jsonObject.containsKey("nullable"))
        assertTrue(google.getValue("tools").jsonArray.first().jsonObject
            .getValue("functionDeclarations").jsonArray.first().jsonObject
            .getValue("parameters").jsonObject.getValue("properties").jsonObject
            .getValue("choice").jsonObject.containsKey("nullable"))
        val oauthSchema = googleToolSchema(oauth)
        assertNotEquals(rawSchema, oauthSchema)
        val oauthChoice = oauthSchema.getValue("properties").jsonObject.getValue("choice").jsonObject
        assertEquals("string", oauthChoice.getValue("type").jsonPrimitive.content)
        assertEquals("true", oauthChoice.getValue("nullable").jsonPrimitive.content)
        assertEquals(listOf("red"), oauthChoice.getValue("enum").jsonArray
            .map { it.jsonPrimitive.content })
        assertEquals(listOf("choice"), oauthSchema.getValue("required").jsonArray
            .map { it.jsonPrimitive.content })
        assertEquals(rawSchema, claude.getValue("tools").jsonArray.first().jsonObject
            .getValue("input_schema"))
        assertFalse(isGeminiOpenAiEndpoint("https://generativelanguage.googleapis.com.evil.test/v1"))
        assertFalse(isGeminiOpenAiEndpoint("https://api.openai.com/v1"))
        assertTrue(isGeminiOpenAiEndpoint("https://generativelanguage.googleapis.com:443/v1beta/openai"))
    }

    private fun schemaTool() = Tool(
        name = "lookup",
        description = "",
        parameters = {
            InputSchema.Obj(
                properties = Json.parseToJsonElement(
                    """{"choice":{"type":["string","null"],"enum":["red","blue"],"title":"remove","const":"red","additionalProperties":false}}""",
                ).jsonObject,
                required = listOf("choice", "missing"),
            )
        },
        execute = { emptyList() },
    )

    private fun chatToolSchema(body: JsonObject) = body.getValue("tools").jsonArray.first().jsonObject
        .getValue("function").jsonObject.getValue("parameters").jsonObject

    private fun responseToolSchema(body: JsonObject) = body.getValue("tools").jsonArray.first().jsonObject
        .getValue("parameters").jsonObject

    private fun googleToolSchema(body: JsonObject) = body.getValue("tools").jsonArray.first().jsonObject
        .getValue("functionDeclarations").jsonArray.first().jsonObject.getValue("parameters").jsonObject

    private fun assertNoUnsupportedKeys(element: JsonElement) {
        val unsupported = setOf(
            "${'$'}schema", "${'$'}defs", "definitions", "${'$'}ref", "const", "allOf", "oneOf",
            "additionalProperties", "default", "title", "minProperties", "maxProperties", "pattern",
            "example", "propertyOrdering",
        )
        when (element) {
            is JsonObject -> {
                unsupported.forEach { assertFalse(element.containsKey(it)) }
                element.values.forEach(::assertNoUnsupportedKeys)
            }

            is JsonArray -> element.forEach(::assertNoUnsupportedKeys)
            else -> Unit
        }
    }
}
