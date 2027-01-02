package me.rerere.ai.util

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class JsonRequestBodyTest {
    @Test
    fun `toJsonRequestBody streams valid utf8 json with json media type`() {
        val payload = buildJsonObject {
            put("model", "test-model")
            put("text", "魔法少女 ☆ ${"x".repeat(64_000)}")
        }
        val body = payload.toJsonRequestBody()
        assertEquals("application/json", body.contentType()?.toString())

        val out = Buffer()
        body.writeTo(out)
        val decoded = out.readUtf8()
        assertTrue(decoded.contains("魔法少女 ☆ "))
        assertEquals(payload, json.parseToJsonElement(decoded))
    }
}
