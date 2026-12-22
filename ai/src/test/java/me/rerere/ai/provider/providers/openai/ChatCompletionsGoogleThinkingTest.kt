package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.KeyRoulette
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatCompletionsGoogleThinkingTest {
    private val api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())

    private fun buildRequest(
        baseUrl: String,
        modelId: String,
        reasoningLevel: ReasoningLevel,
    ): JsonObject {
        val method = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "buildChatCompletionRequest",
            List::class.java,
            TextGenerationParams::class.java,
            ProviderSetting.OpenAI::class.java,
            Boolean::class.javaPrimitiveType,
        )
        method.isAccessible = true
        val params = TextGenerationParams(
            model = Model(modelId = modelId, abilities = listOf(ModelAbility.REASONING)),
            reasoningLevel = reasoningLevel,
        )
        return method.invoke(
            api,
            listOf(UIMessage.user("hi")),
            params,
            ProviderSetting.OpenAI(baseUrl = baseUrl),
            true,
        ) as JsonObject
    }

    @Test
    fun `google openai-compat maps gemini helium and gemini 4 reasoning_effort safely`() {
        val googleBase = "https://generativelanguage.googleapis.com/v1beta/openai"

        assertEquals("minimal", buildRequest(googleBase, "gemini-helium", ReasoningLevel.OFF)["reasoning_effort"]?.jsonPrimitive?.content)
        assertNull(buildRequest(googleBase, "gemini-helium", ReasoningLevel.AUTO)["reasoning_effort"])
        assertEquals("xhigh", buildRequest(googleBase, "gemini-helium", ReasoningLevel.XHIGH)["reasoning_effort"]?.jsonPrimitive?.content)
        assertEquals("xhigh", buildRequest(googleBase, "gemini-helium", ReasoningLevel.MAX)["reasoning_effort"]?.jsonPrimitive?.content)

        // Gemini 4 non-Helium rejects minimal/none -> must downgrade OFF to low
        assertEquals("low", buildRequest(googleBase, "gemini-4-neon", ReasoningLevel.OFF)["reasoning_effort"]?.jsonPrimitive?.content)
        assertEquals("xhigh", buildRequest(googleBase, "gemini-4-neon", ReasoningLevel.XHIGH)["reasoning_effort"]?.jsonPrimitive?.content)
        assertEquals("low", buildRequest(googleBase, "gemini-4-hydrogen", ReasoningLevel.OFF)["reasoning_effort"]?.jsonPrimitive?.content)
        assertEquals("xhigh", buildRequest(googleBase, "gemini-4-hydrogen", ReasoningLevel.MAX)["reasoning_effort"]?.jsonPrimitive?.content)
        assertEquals("low", buildRequest(googleBase, "gemini-4-carbon", ReasoningLevel.OFF)["reasoning_effort"]?.jsonPrimitive?.content)
        assertEquals("high", buildRequest(googleBase, "gemini-4-carbon", ReasoningLevel.XHIGH)["reasoning_effort"]?.jsonPrimitive?.content)
        assertEquals("low", buildRequest(googleBase, "gemini-4-argon", ReasoningLevel.OFF)["reasoning_effort"]?.jsonPrimitive?.content)
        assertEquals("high", buildRequest(googleBase, "gemini-4-argon", ReasoningLevel.MAX)["reasoning_effort"]?.jsonPrimitive?.content)

        // Gemini 2.5 still allows disabling with "none"
        assertEquals("none", buildRequest(googleBase, "gemini-2.5-flash", ReasoningLevel.OFF)["reasoning_effort"]?.jsonPrimitive?.content)
    }

    @Test
    fun `third-party openai-compatible relay keeps generic reasoning_effort`() {
        val relayBase = "https://relay.example.com/v1"
        assertEquals("none", buildRequest(relayBase, "pg-gemini-helium", ReasoningLevel.OFF)["reasoning_effort"]?.jsonPrimitive?.content)
        assertEquals("xhigh", buildRequest(relayBase, "pg-gemini-helium", ReasoningLevel.XHIGH)["reasoning_effort"]?.jsonPrimitive?.content)
        assertEquals("max", buildRequest(relayBase, "pg-gemini-4-neon", ReasoningLevel.MAX)["reasoning_effort"]?.jsonPrimitive?.content)
        assertNull(buildRequest(relayBase, "pg-gemini-4-neon", ReasoningLevel.AUTO)["reasoning_effort"])
    }
}
