package me.rerere.ai.provider.providers.google

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GoogleToolSchemaTest {
    @Test
    fun `strips unsupported root keywords while preserving literal property names and nested structures`() {
        val schema = buildJsonObject {
            put("type", "object")
            put("additionalProperties", false)
            put("deprecated", true)
            put("\$schema", "https://json-schema.org/draft/2020-12/schema")
            put(
                "properties",
                buildJsonObject {
                    put(
                        "deprecated",
                        buildJsonObject {
                            put("type", "boolean")
                            put("default", false)
                            put("const", false)
                        },
                    )
                    put(
                        "tags",
                        buildJsonObject {
                            put("type", "array")
                            put("items", buildJsonObject { put("type", "string"); put("format", "uuid") })
                        },
                    )
                    put(
                        "choice",
                        buildJsonObject {
                            put(
                                "anyOf",
                                buildJsonArray {
                                    add(buildJsonObject { put("type", "string"); put("deprecated", true) })
                                    add(buildJsonObject { put("type", "integer") })
                                },
                            )
                        },
                    )
                },
            )
            put("required", buildJsonArray { add(JsonPrimitive("tags")) })
        }

        val cleaned = schema.toGoogleToolSchema().jsonObject
        assertFalse(cleaned.containsKey("additionalProperties"))
        assertFalse(cleaned.containsKey("deprecated"))
        assertFalse(cleaned.containsKey("\$schema"))
        assertTrue(cleaned.containsKey("required"))

        val props = cleaned.getValue("properties").jsonObject
        assertTrue("literal parameter named deprecated must survive", props.containsKey("deprecated"))
        val depProp = props.getValue("deprecated").jsonObject
        assertTrue(depProp.containsKey("default"))
        assertFalse(depProp.containsKey("const"))

        val items = props.getValue("tags").jsonObject.getValue("items").jsonObject
        assertEquals(JsonPrimitive("string"), items["type"])
        assertFalse(items.containsKey("format"))

        val anyOf = props.getValue("choice").jsonObject.getValue("anyOf").jsonArray
        assertFalse(anyOf[0].jsonObject.containsKey("deprecated"))
        assertEquals(JsonPrimitive("integer"), anyOf[1].jsonObject["type"])
    }
}
