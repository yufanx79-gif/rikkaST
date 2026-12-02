package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.AdvancedSamplers
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.KeyRoulette
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdvancedSamplersBoundaryTest {

    @Test
    fun `non-finite float values are ignored and never crash serialization`() {
        val corrupted = AdvancedSamplers(
            dryMultiplier = Float.NaN,
            dryBase = Float.POSITIVE_INFINITY,
            xtcProbability = Float.POSITIVE_INFINITY,
            xtcThreshold = Float.NEGATIVE_INFINITY,
            mirostatMode = 0,
            dynatemp = false,
            smoothingFactor = Float.NaN,
            smoothingCurve = Float.POSITIVE_INFINITY,
        )
        assertFalse("Non-finite values must not mark samplers active", corrupted.hasAnyActive())
        val body = buildJsonObject {
            applyAdvancedSamplersToRequestBody(this, corrupted)
        }
        assertTrue("Corrupted non-finite samplers must emit empty body", body.isEmpty())
    }

    @Test
    fun `dry_penalty_last_n allows -1 for full context and omits 0`() {
        val fullCtx = AdvancedSamplers(
            dryMultiplier = 0.8f,
            dryPenaltyLastN = -1,
            dryAllowedLength = -5,
        )
        val bodyFull = buildJsonObject { applyAdvancedSamplersToRequestBody(this, fullCtx) }
        assertEquals(-1, bodyFull["dry_penalty_last_n"]?.jsonPrimitive?.content?.toInt())
        assertEquals(0, bodyFull["dry_allowed_length"]?.jsonPrimitive?.content?.toInt())

        val zeroCtx = AdvancedSamplers(dryMultiplier = 0.8f, dryPenaltyLastN = 0)
        val bodyZero = buildJsonObject { applyAdvancedSamplersToRequestBody(this, zeroCtx) }
        assertFalse("dry_penalty_last_n == 0 should be omitted", bodyZero.containsKey("dry_penalty_last_n"))

        val explicitCtx = AdvancedSamplers(dryMultiplier = 0.8f, dryPenaltyLastN = 1024)
        val bodyExplicit = buildJsonObject { applyAdvancedSamplersToRequestBody(this, explicitCtx) }
        assertEquals(1024, bodyExplicit["dry_penalty_last_n"]?.jsonPrimitive?.content?.toInt())
    }

    @Test
    fun `mirostat_mode only accepts 1 or 2 and rejects 0 or 3`() {
        val invalidMode = AdvancedSamplers(mirostatMode = 3, mirostatTau = 4.0f, mirostatEta = 0.1f)
        assertFalse("mirostatMode=3 is out of range (only 1 or 2 valid)", invalidMode.hasAnyActive())
        val invalidBody = buildJsonObject { applyAdvancedSamplersToRequestBody(this, invalidMode) }
        assertFalse(invalidBody.containsKey("mirostat_mode"))

        val validMode2 = AdvancedSamplers(mirostatMode = 2, mirostatTau = -1.0f, mirostatEta = Float.NaN)
        assertTrue(validMode2.hasAnyActive())
        val validBody = buildJsonObject { applyAdvancedSamplersToRequestBody(this, validMode2) }
        assertEquals(2, validBody["mirostat_mode"]?.jsonPrimitive?.content?.toInt())
        assertEquals(0.0f, validBody["mirostat_tau"]!!.jsonPrimitive.content.toFloat(), 0.001f)
        assertEquals(0.1f, validBody["mirostat_eta"]!!.jsonPrimitive.content.toFloat(), 0.001f)
    }

    @Test
    fun `dynatemp normalizes inverted minTemp and maxTemp and clamps xtc and smoothing`() {
        val inverted = AdvancedSamplers(
            dynatemp = true,
            minTemp = 2.4f,
            maxTemp = 0.3f,
            dynatempExponent = -2.0f,
            xtcProbability = 1.8f,
            xtcThreshold = -0.2f,
            smoothingFactor = 0.4f,
            smoothingCurve = -1.0f,
        )
        val body = buildJsonObject { applyAdvancedSamplersToRequestBody(this, inverted) }
        assertEquals(true, body["dynatemp"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(0.3f, body["min_temp"]!!.jsonPrimitive.content.toFloat(), 0.001f)
        assertEquals(2.4f, body["max_temp"]!!.jsonPrimitive.content.toFloat(), 0.001f)
        assertTrue(body["dynatemp_exponent"]!!.jsonPrimitive.content.toFloat() > 0f)
        assertEquals(1.0f, body["xtc_probability"]!!.jsonPrimitive.content.toFloat(), 0.001f)
        assertEquals(0.0f, body["xtc_threshold"]!!.jsonPrimitive.content.toFloat(), 0.001f)
        assertEquals(0.4f, body["smoothing_factor"]!!.jsonPrimitive.content.toFloat(), 0.001f)
        assertTrue(body["smoothing_curve"]!!.jsonPrimitive.content.toFloat() > 0f)
    }

    @Test
    fun `restricted reasoning models like o3 and gpt-5 never emit advancedSamplers fields`() {
        val api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
        val method = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "buildChatCompletionRequest",
            List::class.java,
            TextGenerationParams::class.java,
            ProviderSetting.OpenAI::class.java,
            Boolean::class.javaPrimitiveType,
        )
        method.isAccessible = true

        val samplers = AdvancedSamplers(
            dryMultiplier = 0.8f,
            xtcProbability = 0.5f,
            mirostatMode = 2,
            dynatemp = true,
            smoothingFactor = 0.3f,
        )
        val providerSetting = ProviderSetting.OpenAI(
            name = "OpenAI",
            apiKey = "sk-test",
            baseUrl = "https://api.openai.com/v1",
        )

        val o3Params = TextGenerationParams(
            model = Model(modelId = "o3-mini", displayName = "o3-mini"),
            temperature = 0.7f,
            advancedSamplers = samplers,
        )
        val o3Body = method.invoke(api, listOf(UIMessage.user("hi")), o3Params, providerSetting, false) as JsonObject
        assertFalse("o3-mini must not emit dry_multiplier", o3Body.containsKey("dry_multiplier"))
        assertFalse("o3-mini must not emit xtc_probability", o3Body.containsKey("xtc_probability"))
        assertFalse("o3-mini must not emit mirostat_mode", o3Body.containsKey("mirostat_mode"))
        assertFalse("o3-mini must not emit dynatemp", o3Body.containsKey("dynatemp"))
        assertFalse("o3-mini must not emit smoothing_factor", o3Body.containsKey("smoothing_factor"))

        val gpt5Params = TextGenerationParams(
            model = Model(modelId = "gpt-5", displayName = "gpt-5"),
            temperature = 0.7f,
            advancedSamplers = samplers,
        )
        val gpt5Body = method.invoke(api, listOf(UIMessage.user("hi")), gpt5Params, providerSetting, false) as JsonObject
        assertFalse("gpt-5 must not emit dry_multiplier", gpt5Body.containsKey("dry_multiplier"))
        assertFalse("gpt-5 must not emit dynatemp", gpt5Body.containsKey("dynatemp"))

        val gpt4oParams = TextGenerationParams(
            model = Model(modelId = "gpt-4o", displayName = "gpt-4o"),
            temperature = 0.7f,
            advancedSamplers = samplers,
        )
        val gpt4oBody = method.invoke(api, listOf(UIMessage.user("hi")), gpt4oParams, providerSetting, false) as JsonObject
        assertTrue("gpt-4o should emit dry_multiplier", gpt4oBody.containsKey("dry_multiplier"))
        assertTrue("gpt-4o should emit dynatemp", gpt4oBody.containsKey("dynatemp"))
    }
}
