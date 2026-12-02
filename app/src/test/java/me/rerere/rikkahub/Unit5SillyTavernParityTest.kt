package me.rerere.rikkahub

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.AdvancedSamplers
import me.rerere.ai.provider.providers.openai.applyAdvancedSamplersToRequestBody
import me.rerere.rikkahub.data.ai.transformers.PromptInjectionTransformer
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.export.parseActiveStPresetConfig
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.data.st.preview.PromptPreviewAssembler
import me.rerere.rikkahub.data.st.runtime.TavernWorldInfoEvents
import me.rerere.rikkahub.data.st.runtime.WorldInfoTimedEffectsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import kotlin.uuid.Uuid

class Unit5SillyTavernParityTest {

    @Test
    fun worldInfoTimedEffectsPersistAcrossMemoryResetAndPopulateEventPayload() {
        val tmpDir = Files.createTempDirectory("rikka-wi-timed-").toFile()
        try {
            val store = WorldInfoTimedEffectsStore(tmpDir)
            PromptInjectionTransformer.attachTimedEffectsStore(store)
            PromptInjectionTransformer.resetTimedEffectsMemoryForTest()

            val scope = "asst1:conv1"
            val e1 = Uuid.random()
            val e2 = Uuid.random()
            val e3 = Uuid.random()

            PromptInjectionTransformer.setTimedEffect(scope, e1, "sticky", 3)
            PromptInjectionTransformer.setTimedEffect(scope, e2, "cooldown", 2)
            PromptInjectionTransformer.setTimedEffect(scope, e3, "delay", 4)

            // Simulate app restart by wiping in-memory maps
            PromptInjectionTransformer.resetTimedEffectsMemoryForTest()

            assertEquals(3, PromptInjectionTransformer.getTimedEffect(scope, e1, "sticky"))
            assertEquals(2, PromptInjectionTransformer.getTimedEffect(scope, e2, "cooldown"))
            assertEquals(4, PromptInjectionTransformer.getTimedEffect(scope, e3, "delay"))

            val payload = TavernWorldInfoEvents.parse(
                TavernWorldInfoEvents.scanDonePayload(
                    loopCount = 1,
                    currentState = 0,
                    nextState = -1,
                    newAll = emptyList(),
                    newSuccessful = emptyList(),
                    activatedEntries = emptyList(),
                    activatedText = "",
                    sortedEntriesJson = JsonArray(emptyList()),
                    recursionLevel = 0,
                    availableLevels = emptyList(),
                    budget = 1000,
                    overflowed = false,
                    stickyEffects = mapOf(e1 to 3),
                    cooldownEffects = mapOf(e2 to 2),
                    delayEffects = mapOf(e3 to 4),
                )
            )
            val timed = payload["timedEffects"]!!.jsonObject
            assertEquals(3, timed["sticky"]!!.jsonObject[e1.toString()]!!.jsonPrimitive.content.toInt())
            assertEquals(2, timed["cooldown"]!!.jsonObject[e2.toString()]!!.jsonPrimitive.content.toInt())
            assertEquals(4, timed["delay"]!!.jsonObject[e3.toString()]!!.jsonPrimitive.content.toInt())
        } finally {
            PromptInjectionTransformer.attachTimedEffectsStore(null)
            PromptInjectionTransformer.resetTimedEffectsMemoryForTest()
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun promptPreviewAssemblerRespectsCustomRoleAndSkipsAtDepthForNsfwAndEnhanceDefinitions() = runBlocking {
        val assembler = PromptPreviewAssembler(context = null)
        val presetJsonRelative = """
            {
              "prompts": [
                {"identifier": "nsfw", "name": "Aux", "role": "user", "content": "Aux Content", "injection_position": 0, "enabled": true},
                {"identifier": "enhanceDefinitions", "name": "Enhance", "role": "assistant", "content": "Enhance Content", "injection_position": 0, "enabled": true}
              ],
              "prompt_order": [
                {
                  "character_id": 100001,
                  "order": [
                    {"identifier": "nsfw", "enabled": true},
                    {"identifier": "enhanceDefinitions", "enabled": true}
                  ]
                }
              ]
            }
        """.trimIndent()

        val relGroup = "PresetRel"
        val relInjection = PromptInjection.ModeInjection(
            name = "PresetRelMarker",
            content = "",
            enabled = true,
            presetGroup = relGroup,
        )
        val relBucket = buildJsonObject { put(relGroup, JsonPrimitive(presetJsonRelative)) }.toString()
        val snapRel = assembler.buildSnapshot(
            settings = Settings(modeInjections = listOf(relInjection), tavernPresets = relBucket),
            assistant = Assistant(name = "Hero"),
            conversation = Conversation.ofId(Uuid.random()).copy(modeInjectionIds = setOf(relInjection.id)),
        )
        val nsfwBlock = snapRel.blocks.firstOrNull { it.key == "marker_nsfw" }
        val enhBlock = snapRel.blocks.firstOrNull { it.key == "marker_enhanceDefinitions" }
        assertNotNull(nsfwBlock)
        assertNotNull(enhBlock)
        assertEquals(MessageRole.USER, nsfwBlock!!.role)
        assertEquals(MessageRole.ASSISTANT, enhBlock!!.role)

        val presetJsonAtDepth = """
            {
              "prompts": [
                {"identifier": "nsfw", "name": "Aux", "role": "user", "content": "Aux Depth", "injection_position": 1, "injection_depth": 2, "enabled": true},
                {"identifier": "enhanceDefinitions", "name": "Enhance", "role": "assistant", "content": "Enhance Depth", "injection_position": 1, "injection_depth": 3, "enabled": true}
              ],
              "prompt_order": [
                {
                  "character_id": 100001,
                  "order": [
                    {"identifier": "nsfw", "enabled": true},
                    {"identifier": "enhanceDefinitions", "enabled": true}
                  ]
                }
              ]
            }
        """.trimIndent()
        val depthGroup = "PresetDepth"
        val depthInjection = PromptInjection.ModeInjection(
            name = "PresetDepthMarker",
            content = "",
            enabled = true,
            presetGroup = depthGroup,
        )
        val depthBucket = buildJsonObject { put(depthGroup, JsonPrimitive(presetJsonAtDepth)) }.toString()
        val snapDepth = assembler.buildSnapshot(
            settings = Settings(modeInjections = listOf(depthInjection), tavernPresets = depthBucket),
            assistant = Assistant(name = "Hero"),
            conversation = Conversation.ofId(Uuid.random()).copy(modeInjectionIds = setOf(depthInjection.id)),
        )
        assertTrue(snapDepth.blocks.none { it.key == "marker_nsfw" })
        assertTrue(snapDepth.blocks.none { it.key == "marker_enhanceDefinitions" })
    }

    @Test
    fun advancedSamplersParseFromStPresetAndSerializeOnlyWhenEnabled() {
        val activePresetJson = """
            {
              "dry_multiplier": 0.8,
              "dry_base": 1.75,
              "dry_allowed_length": 3,
              "dry_penalty_last_n": 1024,
              "dry_sequence_breakers": ["\n", ":"],
              "xtc_threshold": 0.15,
              "xtc_probability": 0.5,
              "mirostat_mode": 2,
              "mirostat_tau": 4.5,
              "mirostat_eta": 0.12,
              "dynatemp": true,
              "min_temp": 0.4,
              "max_temp": 1.6,
              "dynatemp_exponent": 1.2,
              "smoothing_factor": 0.3,
              "smoothing_curve": 1.5
            }
        """.trimIndent()
        val bucket = buildJsonObject { put("MyPreset", JsonPrimitive(activePresetJson)) }.toString()
        val cfg = parseActiveStPresetConfig(
            tavernPresetsJson = bucket,
            enabledGroups = setOf("MyPreset"),
        )
        val samplers = cfg.advancedSamplers
        assertNotNull(samplers)
        assertEquals(0.8f, samplers!!.dryMultiplier, 0.001f)
        assertEquals(0.5f, samplers.xtcProbability, 0.001f)
        assertEquals(2, samplers.mirostatMode)
        assertTrue(samplers.dynatemp)
        assertEquals(0.3f, samplers.smoothingFactor, 0.001f)

        val activeBody = buildJsonObject {
            put("model", JsonPrimitive("test"))
            applyAdvancedSamplersToRequestBody(this, samplers)
        }
        assertEquals(0.8f, activeBody["dry_multiplier"]!!.jsonPrimitive.content.toFloat(), 0.001f)
        assertEquals(2, activeBody["dry_sequence_breakers"]!!.jsonArray.size)
        assertEquals(0.5f, activeBody["xtc_probability"]!!.jsonPrimitive.content.toFloat(), 0.001f)
        assertEquals(2, activeBody["mirostat_mode"]!!.jsonPrimitive.content.toInt())
        assertEquals(true, activeBody["dynatemp"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(0.3f, activeBody["smoothing_factor"]!!.jsonPrimitive.content.toFloat(), 0.001f)

        // Default/disabled preset produces null samplers and zero extra keys in request body
        val plainBucket = buildJsonObject { put("PlainPreset", JsonPrimitive("""{"temperature": 1.0}""")) }.toString()
        val defaultCfg = parseActiveStPresetConfig(
            tavernPresetsJson = plainBucket,
            enabledGroups = setOf("PlainPreset"),
        )
        assertNull(defaultCfg.advancedSamplers)
        val cleanBody = buildJsonObject {
            put("model", JsonPrimitive("test"))
            applyAdvancedSamplersToRequestBody(this, AdvancedSamplers())
        }
        assertFalse(cleanBody.containsKey("dry_multiplier"))
        assertFalse(cleanBody.containsKey("xtc_probability"))
        assertFalse(cleanBody.containsKey("mirostat_mode"))
        assertFalse(cleanBody.containsKey("dynatemp"))
        assertFalse(cleanBody.containsKey("smoothing_factor"))
    }
}
