package me.rerere.ai.provider.providers.google

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Whitelist of JSON Schema keywords supported by Gemini API and Vertex AI Schema.
 * Ported from rikkahub 559c1daf: prevents HTTP 400 on arbitrary MCP keywords (e.g. `deprecated`)
 * while preserving literal parameter names inside `properties` and literal values in `default`.
 *
 * https://ai.google.dev/api/caching#Schema
 */
private val SUPPORTED_KEYWORDS = setOf(
    "type", "title", "description", "nullable", "default", "example",
    "properties", "required", "propertyOrdering", "minProperties", "maxProperties",
    "items", "minItems", "maxItems",
    "minLength", "maxLength", "pattern",
    "minimum", "maximum",
    "anyOf",
)

internal fun JsonElement.toGoogleToolSchema(): JsonElement {
    if (this !is JsonObject) return this
    return JsonObject(filterKeys { it in SUPPORTED_KEYWORDS }.mapValues { (key, value) ->
        when {
            key == "properties" && value is JsonObject ->
                JsonObject(value.mapValues { it.value.toGoogleToolSchema() })

            key == "anyOf" && value is JsonArray -> JsonArray(value.map { it.toGoogleToolSchema() })
            key == "items" -> value.toGoogleToolSchema()
            else -> value
        }
    })
}
