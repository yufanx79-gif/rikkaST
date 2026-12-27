package me.rerere.rikkahub.data.st.preview

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.InjectionPosition
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.data.st.runtime.reconcileModeInjectionsFromPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class PromptParityRegressionTest {

    @Test
    fun `computeSyncPlan assigns explicitOrder without bogus depth=4 on relative mode entries and reorders same-depth AT_DEPTH descending`() {
        val m1 = Uuid.random()
        val m2 = Uuid.random()
        val d1 = Uuid.random()
        val d2 = Uuid.random()
        val deepUntouched = Uuid.random()

        val draftBlocks = listOf(
            PromptPreviewBlock(
                key = "m1",
                origin = PromptSlotOrigin.ModeInjectionItem(m1, "TestPreset", "p1"),
                categoryLabel = "预设",
                title = "P1",
                role = MessageRole.SYSTEM,
                plainBodyPreview = "one",
                position = InjectionPosition.AFTER_SYSTEM_PROMPT,
                injectDepth = null,
                priority = 10,
                draggable = true,
            ),
            PromptPreviewBlock(
                key = "m2",
                origin = PromptSlotOrigin.ModeInjectionItem(m2, "TestPreset", "p2"),
                categoryLabel = "预设",
                title = "P2",
                role = MessageRole.SYSTEM,
                plainBodyPreview = "two",
                position = InjectionPosition.BEFORE_CHARACTER,
                injectDepth = null,
                priority = 20,
                draggable = true,
            ),
            PromptPreviewBlock(
                key = "chat_header",
                origin = PromptSlotOrigin.ChatRegionHeader(50, 1, expanded = true),
                categoryLabel = "聊天记录",
                title = "聊天记录区",
                role = MessageRole.USER,
                plainBodyPreview = "",
                position = null,
                injectDepth = null,
                priority = null,
                draggable = false,
            ),
            PromptPreviewBlock(
                key = "deep",
                origin = PromptSlotOrigin.ModeInjectionItem(deepUntouched, "TestPreset", "deep"),
                categoryLabel = "预设",
                title = "Deep",
                role = MessageRole.SYSTEM,
                plainBodyPreview = "deep",
                position = InjectionPosition.AT_DEPTH,
                injectDepth = 50,
                priority = 10,
                draggable = true,
                isInsideChatHistory = true,
            ),
            PromptPreviewBlock(
                key = "d2",
                origin = PromptSlotOrigin.ModeInjectionItem(d2, "TestPreset", "d2"),
                categoryLabel = "预设",
                title = "D2",
                role = MessageRole.SYSTEM,
                plainBodyPreview = "d2",
                position = InjectionPosition.AT_DEPTH,
                injectDepth = 0,
                priority = 20,
                draggable = true,
                isInsideChatHistory = true,
            ),
            PromptPreviewBlock(
                key = "d1",
                origin = PromptSlotOrigin.ModeInjectionItem(d1, "TestPreset", "d1"),
                categoryLabel = "预设",
                title = "D1",
                role = MessageRole.SYSTEM,
                plainBodyPreview = "d1",
                position = InjectionPosition.AT_DEPTH,
                injectDepth = 0,
                priority = 10,
                draggable = true,
                isInsideChatHistory = true,
            ),
            PromptPreviewBlock(
                key = "chat_footer",
                origin = PromptSlotOrigin.ChatRegionFooter,
                categoryLabel = "聊天记录",
                title = "结束",
                role = MessageRole.USER,
                plainBodyPreview = "",
                position = null,
                injectDepth = null,
                priority = null,
                draggable = false,
            ),
        )

        val plan = PromptOrderSyncWriter.computeSyncPlan(
            draftBlocks = draftBlocks,
            dirtyKeys = setOf("m1", "d2"),
            activePresetGroup = "TestPreset",
        )

        val pM1 = plan.modeUpdates[m1]
        assertNotNull(pM1)
        assertNull("Relative mode item must not receive bogus injectDepth=4", pM1!!.depth)
        assertEquals(0, pM1.explicitOrder)

        val pM2 = plan.modeUpdates[m2]
        assertNotNull(pM2)
        assertEquals(10, pM2!!.explicitOrder)

        assertFalse("Untouched depth=50 entry must stay untouched", deepUntouched in plan.modeUpdates)

        val pD2 = plan.modeUpdates[d2]
        val pD1 = plan.modeUpdates[d1]
        assertNotNull(pD2)
        assertNotNull(pD1)
        // AT_DEPTH sorts descending by injectionOrder: earlier visual sibling (d2) must have higher injectionOrder than d1
        assertTrue(
            "Expected d2.injectionOrder (${pD2!!.injectionOrder}) > d1.injectionOrder (${pD1!!.injectionOrder})",
            (pD2.injectionOrder ?: 0) > (pD1.injectionOrder ?: 0),
        )
    }

    @Test
    fun `reconcileModeInjectionsFromPreset reverse-syncs position, depth, injectionOrder and priority`() {
        val idA = PromptOrderSyncWriter.deterministicPresetEntryId("TestPreset", "id_a")
        val idB = PromptOrderSyncWriter.deterministicPresetEntryId("TestPreset", "id_b")
        val prevPreset = buildJsonObject {
            put("prompts", buildJsonArray {
                add(buildJsonObject {
                    put("identifier", "id_a")
                    put("name", "A")
                    put("content", "a")
                    put("injection_position", 0)
                })
                add(buildJsonObject {
                    put("identifier", "id_b")
                    put("name", "B")
                    put("content", "b")
                    put("injection_position", 1)
                    put("injection_depth", 4)
                    put("injection_order", 100)
                })
            })
            put("prompt_order", buildJsonArray {
                add(buildJsonObject {
                    put("character_id", 100001)
                    put("order", buildJsonArray {
                        add(buildJsonObject { put("identifier", "id_a"); put("enabled", true) })
                        add(buildJsonObject { put("identifier", "id_b"); put("enabled", true) })
                    })
                })
            })
        }
        val nextPreset = buildJsonObject {
            put("prompts", buildJsonArray {
                add(buildJsonObject {
                    put("identifier", "id_a")
                    put("name", "A")
                    put("content", "a")
                    put("injection_position", 1)
                    put("injection_depth", 2)
                    put("injection_order", 75)
                })
                add(buildJsonObject {
                    put("identifier", "id_b")
                    put("name", "B")
                    put("content", "b")
                    put("injection_position", 0)
                    put("injection_order", 50)
                })
            })
            put("prompt_order", buildJsonArray {
                add(buildJsonObject {
                    put("character_id", 100001)
                    put("order", buildJsonArray {
                        add(buildJsonObject { put("identifier", "id_b"); put("enabled", true) })
                        add(buildJsonObject { put("identifier", "id_a"); put("enabled", false) })
                    })
                })
            })
        }
        val settings = Settings(
            tavernPresets = buildJsonObject {
                put("TestPreset", JsonPrimitive(prevPreset.toString()))
            }.toString(),
            modeInjections = listOf(
                PromptInjection.ModeInjection(
                    id = idA,
                    name = "A",
                    content = "a",
                    presetGroup = "TestPreset",
                    position = InjectionPosition.AFTER_SYSTEM_PROMPT,
                    injectDepth = 4,
                    injectionOrder = 100,
                    priority = 0,
                    enabled = true,
                ),
                PromptInjection.ModeInjection(
                    id = idB,
                    name = "B",
                    content = "b",
                    presetGroup = "TestPreset",
                    position = InjectionPosition.AT_DEPTH,
                    injectDepth = 4,
                    injectionOrder = 100,
                    priority = 10,
                    enabled = true,
                ),
            ),
        )

        val updated = reconcileModeInjectionsFromPreset(
            current = settings,
            group = "TestPreset",
            rawPresetJson = nextPreset.toString(),
            previousPresetObj = prevPreset,
        )
        val afterA = updated.modeInjections.first { it.id == idA }
        val afterB = updated.modeInjections.first { it.id == idB }

        assertEquals(false, afterA.enabled)
        assertEquals(InjectionPosition.AT_DEPTH, afterA.position)
        assertEquals(2, afterA.injectDepth)
        assertEquals(75, afterA.injectionOrder)
        assertEquals(10, afterA.priority)

        assertEquals(true, afterB.enabled)
        assertEquals(InjectionPosition.AFTER_SYSTEM_PROMPT, afterB.position)
        assertEquals(50, afterB.injectionOrder)
        assertEquals(0, afterB.priority)
    }
}
