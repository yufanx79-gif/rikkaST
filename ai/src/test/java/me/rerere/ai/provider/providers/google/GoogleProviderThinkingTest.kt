package me.rerere.ai.provider.providers.google

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class GoogleProviderThinkingTest {
    private val provider = GoogleProvider(OkHttpClient())

    private fun buildThinkingConfig(modelId: String, level: ReasoningLevel): JsonObject {
        val method = GoogleProvider::class.java.getDeclaredMethod(
            "buildCompletionRequestBody",
            List::class.java,
            TextGenerationParams::class.java,
        )
        method.isAccessible = true
        val params = TextGenerationParams(
            model = Model(modelId = modelId, abilities = listOf(ModelAbility.REASONING)),
            reasoningLevel = level,
        )
        val body = method.invoke(provider, listOf(UIMessage.user("hi")), params) as JsonObject
        return body["generationConfig"]!!.jsonObject["thinkingConfig"]!!.jsonObject
    }

    @Test
    fun `gemini helium uses thinkingLevel across all seven reasoning levels and never sends thinkingBudget`() {
        val expected = mapOf(
            ReasoningLevel.OFF to "minimal",
            ReasoningLevel.AUTO to null,
            ReasoningLevel.LOW to "low",
            ReasoningLevel.MEDIUM to "medium",
            ReasoningLevel.HIGH to "high",
            ReasoningLevel.XHIGH to "xhigh",
            ReasoningLevel.MAX to "xhigh",
        )
        for (modelId in listOf("gemini-helium", "pg-gemini-helium", "google/gemini-helium")) {
            for ((level, want) in expected) {
                val cfg = buildThinkingConfig(modelId, level)
                assertFalse("must not send thinkingBudget for $modelId/$level", cfg.containsKey("thinkingBudget"))
                assertEquals("$modelId/$level", want, cfg["thinkingLevel"]?.jsonPrimitive?.content)
            }
        }
    }

    @Test
    fun `gemini 4 family avoids rejected minimal and clamps xhigh on carbon and argon`() {
        for (xhighModel in listOf("gemini-4-neon", "pg-gemini-4-neon", "gemini-4-hydrogen")) {
            val offCfg = buildThinkingConfig(xhighModel, ReasoningLevel.OFF)
            assertFalse(offCfg.containsKey("thinkingBudget"))
            assertEquals("low", offCfg["thinkingLevel"]!!.jsonPrimitive.content)

            assertEquals("xhigh", buildThinkingConfig(xhighModel, ReasoningLevel.XHIGH)["thinkingLevel"]!!.jsonPrimitive.content)
            assertEquals("xhigh", buildThinkingConfig(xhighModel, ReasoningLevel.MAX)["thinkingLevel"]!!.jsonPrimitive.content)
        }
        for (cappedModel in listOf("gemini-4-carbon", "gemini-4-argon")) {
            val offCfg = buildThinkingConfig(cappedModel, ReasoningLevel.OFF)
            assertFalse(offCfg.containsKey("thinkingBudget"))
            assertEquals("low", offCfg["thinkingLevel"]!!.jsonPrimitive.content)

            assertEquals("high", buildThinkingConfig(cappedModel, ReasoningLevel.XHIGH)["thinkingLevel"]!!.jsonPrimitive.content)
            assertEquals("high", buildThinkingConfig(cappedModel, ReasoningLevel.MAX)["thinkingLevel"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `legacy gemini 2_5 and 3 models preserve existing behavior`() {
        val flash25Off = buildThinkingConfig("gemini-2.5-flash", ReasoningLevel.OFF)
        assertEquals(0, flash25Off["thinkingBudget"]!!.jsonPrimitive.int)
        assertEquals(false, flash25Off["includeThoughts"]!!.jsonPrimitive.boolean)
        assertNull(flash25Off["thinkingLevel"])

        val pro25High = buildThinkingConfig("gemini-2.5-pro", ReasoningLevel.HIGH)
        assertEquals(ReasoningLevel.HIGH.budgetTokens, pro25High["thinkingBudget"]!!.jsonPrimitive.int)
        assertNull(pro25High["thinkingLevel"])

        val flash3Off = buildThinkingConfig("gemini-3-flash-preview", ReasoningLevel.OFF)
        assertEquals("minimal", flash3Off["thinkingLevel"]!!.jsonPrimitive.content)
        assertFalse(flash3Off.containsKey("thinkingBudget"))
    }

    private fun buildFullBody(messages: List<UIMessage>, params: TextGenerationParams): JsonObject {
        val method = GoogleProvider::class.java.getDeclaredMethod(
            "buildCompletionRequestBody",
            List::class.java,
            TextGenerationParams::class.java,
        )
        method.isAccessible = true
        return method.invoke(provider, messages, params) as JsonObject
    }

    @Test
    fun `preset parity aggregates leading systems, respects useSystemInstruction, maps sampling keys, and forces tool`() {
        val msgs = listOf(
            UIMessage.system("sys1"),
            UIMessage.system("sys2"),
            UIMessage.user("hello"),
            UIMessage.system("mid-sys"),
            UIMessage.user("world"),
        )
        val forcedTool = me.rerere.ai.core.Tool(
            name = "soliumbra_reply",
            description = "reply tool",
            parameters = { me.rerere.ai.core.InputSchema.Obj(kotlinx.serialization.json.JsonObject(emptyMap())) },
            execute = { listOf(me.rerere.ai.ui.UIMessagePart.Text("ok")) },
        )
        val body = buildFullBody(
            msgs,
            TextGenerationParams(
                model = Model(
                    modelId = "gemini-2.5-flash",
                    abilities = listOf(ModelAbility.REASONING, ModelAbility.TOOL),
                ),
                reasoningLevel = ReasoningLevel.HIGH,
                includeThoughtsOverride = false,
                useSystemInstruction = true,
                tools = listOf(forcedTool),
                toolChoice = me.rerere.ai.provider.ToolChoice.REQUIRED,
                forcedToolName = "soliumbra_reply",
                customBody = listOf(
                    me.rerere.ai.provider.CustomBody(key = "top_k", value = kotlinx.serialization.json.JsonPrimitive(40)),
                    me.rerere.ai.provider.CustomBody(key = "top_a", value = kotlinx.serialization.json.JsonPrimitive(0.2)),
                    me.rerere.ai.provider.CustomBody(key = "min_p", value = kotlinx.serialization.json.JsonPrimitive(0.05)),
                    me.rerere.ai.provider.CustomBody(key = "repetition_penalty", value = kotlinx.serialization.json.JsonPrimitive(1.1)),
                ),
            ),
        )
        val sysText = body["systemInstruction"]!!.jsonObject["parts"]!!
            .let { (it as kotlinx.serialization.json.JsonArray)[0].jsonObject["text"]!!.jsonPrimitive.content }
        assertEquals("sys1\n\nsys2", sysText)

        val genCfg = body["generationConfig"]!!.jsonObject
        assertEquals(40, genCfg["topK"]!!.jsonPrimitive.int)
        assertEquals(false, genCfg["thinkingConfig"]!!.jsonObject["includeThoughts"]!!.jsonPrimitive.boolean)
        assertFalse(body.containsKey("top_k"))
        assertFalse(body.containsKey("top_a"))
        assertFalse(body.containsKey("min_p"))
        assertFalse(body.containsKey("repetition_penalty"))

        val allowed = body["toolConfig"]!!.jsonObject["functionCallingConfig"]!!.jsonObject["allowedFunctionNames"]!!
            .let { (it as kotlinx.serialization.json.JsonArray)[0].jsonPrimitive.content }
        assertEquals("soliumbra_reply", allowed)

        val noSysBody = buildFullBody(
            listOf(UIMessage.system("sys1"), UIMessage.user("u1")),
            TextGenerationParams(
                model = Model(modelId = "gemini-2.5-flash"),
                useSystemInstruction = false,
            ),
        )
        assertFalse(noSysBody.containsKey("systemInstruction"))
        val mergedUserText = (noSysBody["contents"] as kotlinx.serialization.json.JsonArray)[0]
            .jsonObject["parts"]!!.let { it as kotlinx.serialization.json.JsonArray }[0]
            .jsonObject["text"]!!.jsonPrimitive.content
        assertEquals("sys1\n\nu1", mergedUserText)
    }
}
