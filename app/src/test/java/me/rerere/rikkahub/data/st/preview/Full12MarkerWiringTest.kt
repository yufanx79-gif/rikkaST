package me.rerere.rikkahub.data.st.preview

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.core.MessageRole
import me.rerere.rikkahub.data.ai.transformers.MARKER_SENTINEL_WI_AFTER
import me.rerere.rikkahub.data.ai.transformers.MARKER_SENTINEL_WI_BEFORE
import me.rerere.rikkahub.data.ai.transformers.transformMessages
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.export.parseActiveStPresetConfig
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.InjectionPosition
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.PromptInjection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class Full12MarkerWiringTest {

    @Test
    fun all12StandardMarkersAreUnlockedAndDraggable() {
        assertTrue("ST_ANCHORED_MARKERS 必须清空", ST_ANCHORED_MARKERS.isEmpty())
        assertTrue("ST_RELATIVE_ANCHORED_MARKERS 必须清空", ST_RELATIVE_ANCHORED_MARKERS.isEmpty())
        for (m in listOf("main", "worldInfoBefore", "personaDescription", "charDescription", "charPersonality", "scenario", "enhanceDefinitions", "nsfw", "worldInfoAfter", "dialogueExamples", "chatHistory", "jailbreak")) {
            assertNull("marker=$m 不应再有不可拖动文案", anchoredMarkerReason(m))
        }
    }

    @Test
    fun exportSerializerParsesNsfwAndEnhanceDefinitionsIndependently() {
        val rawPreset = """
            {
              "prompts": [
                {"identifier":"main","content":"MAIN_BODY"},
                {"identifier":"nsfw","content":"NSFW_AUX_BODY"},
                {"identifier":"enhanceDefinitions","content":"ENHANCE_DEF_BODY"},
                {"identifier":"jailbreak","content":"JB_BODY"}
              ],
              "prompt_order": [{
                "character_id": 100001,
                "order": [
                  {"identifier":"main","enabled":true},
                  {"identifier":"nsfw","enabled":true},
                  {"identifier":"enhanceDefinitions","enabled":true},
                  {"identifier":"jailbreak","enabled":true}
                ]
              }]
            }
        """.trimIndent()
        val presetsJson = JsonObject(mapOf("P1" to JsonPrimitive(rawPreset))).toString()
        val cfg = parseActiveStPresetConfig(presetsJson, setOf("P1"))
        assertEquals("MAIN_BODY", cfg.mainPromptContent)
        assertEquals("NSFW_AUX_BODY", cfg.nsfwPromptContent)
        assertEquals("ENHANCE_DEF_BODY", cfg.enhanceDefinitionsContent)
        assertEquals("JB_BODY", cfg.jailbreakPromptContent)
    }

    @Test
    fun unifiedPromptOrderEngineOrdersAll12MarkersInCustomPermutation() {
        val customOrder = listOf(
            "nsfw",
            "worldInfoAfter",
            "main",
            "enhanceDefinitions",
            "charDescription",
            "charPersonality",
            "scenario",
            "personaDescription",
            "dialogueExamples",
            "chatHistory",
            "worldInfoBefore",
            "jailbreak",
        )
        val slotMap = customOrder.associateWith { id -> listOf(UIMessage.system("SLOT_$id")) }
        val assembled = UnifiedPromptOrderEngine.assembleSlotsInOrder(
            orderedIdentifiers = customOrder,
            disabledIdentifiers = emptySet(),
            slotMessages = slotMap,
        )
        assertEquals(customOrder.map { "SLOT_$it" }, assembled.map { it.toText() })
    }

    @Test
    fun worldInfoSentinelsSpliceAtExactCustomOrderAndNeverLeak() {
        val loreId = Uuid.random()
        val book = Lorebook(
            id = loreId,
            name = "TestBook",
            enabled = true,
            entries = listOf(
                PromptInjection.RegexInjection(
                    id = Uuid.random(),
                    name = "WI_BEFORE_ITEM",
                    keywords = listOf("dragon"),
                    content = "BEFORE_LORE_CONTENT",
                    position = InjectionPosition.BEFORE_CHARACTER,
                    enabled = true,
                ),
                PromptInjection.RegexInjection(
                    id = Uuid.random(),
                    name = "WI_AFTER_ITEM",
                    keywords = listOf("dragon"),
                    content = "AFTER_LORE_CONTENT",
                    position = InjectionPosition.AFTER_CHARACTER,
                    enabled = true,
                ),
            ),
        )
        val assistant = Assistant(id = Uuid.random(), name = "Hero", lorebookIds = setOf(loreId))

        // 模拟把 worldInfoBefore 拖到了 chatHistory 之后，worldInfoAfter 拖到了最前面
        val inputMessages = listOf(
            UIMessage.system(MARKER_SENTINEL_WI_AFTER),
            UIMessage.system("MAIN_PROMPT"),
            UIMessage.user("I see a dragon!"),
            UIMessage.system(MARKER_SENTINEL_WI_BEFORE),
        )
        val out = transformMessages(
            messages = inputMessages,
            assistant = assistant,
            modeInjections = emptyList(),
            lorebooks = listOf(book),
        )
        val texts = out.map { it.toText() }
        assertFalse("哨兵绝不可泄露到最终消息", texts.any { it.contains("__RIKKA_MARKER_SLOT_") })
        val afterIdx = texts.indexOfFirst { it.contains("AFTER_LORE_CONTENT") }
        val mainIdx = texts.indexOfFirst { it == "MAIN_PROMPT" }
        val userIdx = texts.indexOfFirst { it.contains("dragon") }
        val beforeIdx = texts.indexOfFirst { it.contains("BEFORE_LORE_CONTENT") }
        assertTrue("AFTER_LORE 必须插在 MAIN 之前 (after=$afterIdx, main=$mainIdx)", afterIdx in 0 until mainIdx)
        assertTrue("BEFORE_LORE 必须插在 USER 之后 (user=$userIdx, before=$beforeIdx)", beforeIdx > userIdx)
    }

    @Test
    fun promptOrderSyncWriterPersistsDraggedWorldInfoNsfwAndEnhanceDefinitions() {
        val group = "Full12Preset"
        val rawPreset = """
            {
              "prompts": [
                {"identifier":"main","content":"MAIN"},
                {"identifier":"nsfw","content":"NSFW"},
                {"identifier":"enhanceDefinitions","content":"ENH"},
                {"identifier":"jailbreak","content":"JB"}
              ],
              "prompt_order": [{
                "character_id": 100001,
                "order": [
                  {"identifier":"main","enabled":true},
                  {"identifier":"worldInfoBefore","enabled":true},
                  {"identifier":"enhanceDefinitions","enabled":true},
                  {"identifier":"nsfw","enabled":true},
                  {"identifier":"worldInfoAfter","enabled":true},
                  {"identifier":"chatHistory","enabled":true},
                  {"identifier":"jailbreak","enabled":true}
                ]
              }]
            }
        """.trimIndent()
        val settings = Settings(tavernPresets = JsonObject(mapOf(group to JsonPrimitive(rawPreset))).toString())
        fun mkBlock(id: String) = PromptPreviewBlock(
            key = "marker_$id",
            origin = PromptSlotOrigin.PresetMarker(group, id),
            categoryLabel = "预设",
            title = id,
            role = MessageRole.SYSTEM,
            plainBodyPreview = id,
            position = null,
            injectDepth = null,
            priority = null,
            draggable = true,
        )
        val draggedBlocks = listOf(
            mkBlock("nsfw"),
            mkBlock("enhanceDefinitions"),
            mkBlock("worldInfoAfter"),
            mkBlock("main"),
            PromptPreviewBlock(
                key = "chat_header",
                origin = PromptSlotOrigin.ChatRegionHeader(0, 0, false),
                categoryLabel = "聊天记录",
                title = "聊天记录开始",
                role = MessageRole.SYSTEM,
                plainBodyPreview = "",
                position = null,
                injectDepth = null,
                priority = null,
                draggable = false,
            ),
            PromptPreviewBlock(
                key = "chat_footer",
                origin = PromptSlotOrigin.ChatRegionFooter,
                categoryLabel = "聊天记录",
                title = "聊天记录结束",
                role = MessageRole.SYSTEM,
                plainBodyPreview = "",
                position = null,
                injectDepth = null,
                priority = null,
                draggable = false,
            ),
            mkBlock("worldInfoBefore"),
            mkBlock("jailbreak"),
        )
        val plan = PromptOrderSyncWriter.computeSyncPlan(
            draftBlocks = draggedBlocks,
            activePresetGroup = group,
            dirtyKeys = setOf("marker_nsfw", "marker_enhanceDefinitions", "marker_worldInfoAfter", "marker_worldInfoBefore"),
        )
        val syncedJson = PromptOrderSyncWriter.syncTavernPresetJson(
            rawPresetsJson = settings.tavernPresets,
            group = group,
            orderedIdentifiers = plan.presetIdentifierOrder,
            promptPatches = plan.presetPromptJsonPatches,
        )
        val root = Json.parseToJsonElement(syncedJson).jsonObject
        val presetObj = Json.parseToJsonElement(root[group]!!.jsonPrimitive.content).jsonObject
        val orderIds = presetObj["prompt_order"]!!.jsonArray[0].jsonObject["order"]!!.jsonArray
            .map { it.jsonObject["identifier"]!!.jsonPrimitive.content }
        assertEquals(
            listOf("nsfw", "enhanceDefinitions", "worldInfoAfter", "main", "chatHistory", "worldInfoBefore", "jailbreak"),
            orderIds,
        )
    }

    @Test
    fun noActiveInjectionsStillStripsWorldInfoSentinelsCompletely() {
        val assistant = Assistant(id = Uuid.random(), name = "Hero")
        val inputMessages = listOf(
            UIMessage.system("MAIN_PROMPT"),
            UIMessage.system(MARKER_SENTINEL_WI_BEFORE),
            UIMessage.user("Hello with no matching lorebook"),
            UIMessage.system(MARKER_SENTINEL_WI_AFTER),
        )
        val out = transformMessages(
            messages = inputMessages,
            assistant = assistant,
            modeInjections = emptyList(),
            lorebooks = emptyList(),
        )
        val texts = out.map { it.toText() }
        assertFalse("无注入路径也绝不可泄漏 WI_BEFORE 哨兵", texts.any { it.contains(MARKER_SENTINEL_WI_BEFORE) })
        assertFalse("无注入路径也绝不可泄漏 WI_AFTER 哨兵", texts.any { it.contains(MARKER_SENTINEL_WI_AFTER) })
        assertEquals(listOf("MAIN_PROMPT", "Hello with no matching lorebook"), texts)
    }

    @Test
    fun emptyPresetJailbreakStillFallsBackToCardPostHistoryInstructions() {
        val resolved = me.rerere.rikkahub.data.ai.resolveJailbreakSlotContent(
            presetJb = "",
            cardPhi = "CARD_PHI_INSTRUCTIONS",
            forbidOverrides = false,
            disabled = false,
        )
        assertEquals("CARD_PHI_INSTRUCTIONS", resolved)

        val forbidden = me.rerere.rikkahub.data.ai.resolveJailbreakSlotContent(
            presetJb = "",
            cardPhi = "CARD_PHI_INSTRUCTIONS",
            forbidOverrides = true,
            disabled = false,
        )
        assertNull("forbidOverrides=true 且预设为空时不应被角色卡覆写", forbidden)

        val withOriginal = me.rerere.rikkahub.data.ai.resolveJailbreakSlotContent(
            presetJb = "",
            cardPhi = "Prefix {{original}} Suffix",
            forbidOverrides = false,
            disabled = false,
        )
        assertEquals("Prefix  Suffix", withOriginal)
    }

    @Test
    fun custom12MarkerWithCardPhiNeverDuplicatesPhi() {
        // 回归测试（Round 3 Critical 1）：自定义 12-Marker 下 slotMap 已注入覆写后的 CARD_PHI，
        // PromptInjectionTransformer 遇到预设 jbId 时不得再把 CARD_PHI 重复注入第二遍。
        val group = "TestPreset"
        val jbId = PromptOrderSyncWriter.deterministicPresetEntryId(group, "jailbreak")
        val assistant = Assistant(
            id = Uuid.random(),
            name = "Hero",
            modeInjectionIds = setOf(jbId),
            tavernData = me.rerere.rikkahub.data.model.TavernCharacterData(
                postHistoryInstructions = "CARD_PHI_UNIQUE_BODY",
            ),
        )
        val jbMode = PromptInjection.ModeInjection(
            id = jbId,
            name = "jailbreak",
            content = "PRESET_JB_ORIGINAL",
            position = InjectionPosition.AFTER_DIALOG,
            enabled = true,
            presetGroup = group,
        )
        val inputMessages = listOf(
            UIMessage.system("MAIN_PROMPT"),
            UIMessage.user("Hello"),
            UIMessage.system("CARD_PHI_UNIQUE_BODY"),
        )
        val out = transformMessages(
            messages = inputMessages,
            assistant = assistant,
            modeInjections = listOf(jbMode),
            lorebooks = emptyList(),
        )
        val phiCount = out.count { it.toText().contains("CARD_PHI_UNIQUE_BODY") }
        assertEquals("CARD_PHI 必须严格只出现 1 次，绝不可重复注入", 1, phiCount)
    }

    @Test
    fun ordinaryNonTavernAssistantAssemblesCleanlyWithZeroSentinels() {
        val assistant = Assistant(id = Uuid.random(), name = "PlainAssistant", tavernData = null)
        val out = me.rerere.rikkahub.data.ai.assemblePromptBaseMessages(
            assistant = assistant,
            activePresetCfg = me.rerere.rikkahub.data.export.StActivePresetConfig(),
            mainAndCard = listOf(UIMessage.system("PLAIN_SYSTEM")),
            exampleMessages = emptyList(),
            chatHistoryMessages = listOf(UIMessage.user("Hi")),
            hasActiveLorebooks = false,
        )
        val texts = out.map { it.toText() }
        assertFalse("普通非酒馆助手绝不可注入世界书哨兵", texts.any { it.contains("__RIKKA_MARKER_SLOT_") })
        assertEquals(listOf("PLAIN_SYSTEM", "Hi"), texts)
    }

    @Test
    fun defaultOrderPresetWithEmptyJailbreakInjectsCardPhiOnceViaUnifiedSlotMap() {
        val assistant = Assistant(
            id = Uuid.random(),
            name = "Hero",
            tavernData = me.rerere.rikkahub.data.model.TavernCharacterData(
                description = "DESC",
                postHistoryInstructions = "CARD_PHI_DEFAULT_ORDER",
            ),
        )
        // 默认 12-Marker 顺序（hasCustomMarkerOrder == false），预设 jailbreak 为空
        val cfg = me.rerere.rikkahub.data.export.StActivePresetConfig(
            orderedMarkers = ST_BUILTIN_MARKERS,
            jailbreakPromptContent = "",
            forbidOverridesJailbreak = false,
        )
        assertFalse(UnifiedPromptOrderEngine.hasCustomMarkerOrder(cfg.orderedMarkers))
        val assembled = me.rerere.rikkahub.data.ai.assemblePromptBaseMessages(
            assistant = assistant,
            activePresetCfg = cfg,
            mainAndCard = listOf(UIMessage.system("MAIN")),
            exampleMessages = emptyList(),
            chatHistoryMessages = listOf(UIMessage.user("Hello")),
        )
        val jbMsgs = assembled.filter { m ->
            m.annotations.any { it is me.rerere.ai.ui.UIMessageAnnotation.PresetSlot && it.identifier == "jailbreak" }
        }
        assertEquals("默认顺序下空 preset jailbreak 也必须通过统一 slotMap 注入 1 次角色卡 PHI", 1, jbMsgs.size)
        assertEquals("CARD_PHI_DEFAULT_ORDER", jbMsgs.first().toText())
    }

    @Test
    fun macroExpandedJailbreakSlotWithPresetSlotAnnotationNeverDuplicatesInTransformer() {
        val group = "TestPreset"
        val jbId = PromptOrderSyncWriter.deterministicPresetEntryId(group, "jailbreak")
        val assistant = Assistant(
            id = Uuid.random(),
            name = "Alice",
            modeInjectionIds = setOf(jbId),
            tavernData = me.rerere.rikkahub.data.model.TavernCharacterData(
                postHistoryInstructions = "Stay in character as {{char}}.",
            ),
        )
        val jbMode = PromptInjection.ModeInjection(
            id = jbId,
            name = "jailbreak",
            content = "PRESET_JB",
            position = InjectionPosition.AFTER_DIALOG,
            enabled = true,
            presetGroup = group,
        )
        // 模拟 slotMap 已注入且上游宏展开已把 {{char}} 替换成 Alice，文本不再与未展开的 cardPhi 全等
        val expandedSlotMsg = UIMessage.system("Stay in character as Alice.").copy(
            annotations = listOf(me.rerere.ai.ui.UIMessageAnnotation.PresetSlot("jailbreak")),
        )
        val out = transformMessages(
            messages = listOf(UIMessage.system("MAIN"), UIMessage.user("Hi"), expandedSlotMsg),
            assistant = assistant,
            modeInjections = listOf(jbMode),
            lorebooks = emptyList(),
        )
        val phiMatches = out.filter { it.toText().contains("Stay in character as") }
        assertEquals("宏展开后的 jailbreak 槽位凭 PresetSlot 注解去重，绝不重复注入未展开 PHI", 1, phiMatches.size)
        assertEquals("Stay in character as Alice.", phiMatches.first().toText())
    }

    @Test
    fun embeddedPhiInCharacterLorebookPreventsDuplicateJailbreakSlot() {
        val loreId = Uuid.random()
        val charBook = Lorebook(
            id = loreId,
            name = "CharBook",
            enabled = true,
            isCharacterBook = true,
            entries = listOf(
                PromptInjection.RegexInjection(
                    id = Uuid.random(),
                    name = "历史后续指令",
                    content = "EMBEDDED_PHI_BODY",
                    position = InjectionPosition.AFTER_DIALOG,
                    constantActive = true,
                    enabled = true,
                )
            ),
        )
        val assistant = Assistant(
            id = Uuid.random(),
            name = "Hero",
            lorebookIds = setOf(loreId),
            tavernData = me.rerere.rikkahub.data.model.TavernCharacterData(
                postHistoryInstructions = "EMBEDDED_PHI_BODY",
            ),
        )
        val hasEmbedded = me.rerere.rikkahub.data.ai.transformers.hasEmbeddedPhiInLorebooks(
            lorebooks = listOf(charBook),
            effectiveLorebookIds = setOf(loreId),
        )
        assertTrue(hasEmbedded)
        val assembled = me.rerere.rikkahub.data.ai.assemblePromptBaseMessages(
            assistant = assistant,
            activePresetCfg = me.rerere.rikkahub.data.export.StActivePresetConfig(orderedMarkers = ST_BUILTIN_MARKERS),
            mainAndCard = listOf(UIMessage.system("MAIN")),
            exampleMessages = emptyList(),
            chatHistoryMessages = listOf(UIMessage.user("Hello")),
            hasEmbeddedPhiInLorebook = hasEmbedded,
            hasActiveLorebooks = true,
        )
        val out = transformMessages(
            messages = assembled,
            assistant = assistant,
            modeInjections = emptyList(),
            lorebooks = listOf(charBook),
        )
        val phiCount = out.count { it.toText().contains("EMBEDDED_PHI_BODY") }
        assertEquals("角色书内嵌历史后续指令生效时，总输出中 PHI 必须严格只出现 1 次", 1, phiCount)
    }

    @Test
    fun inPromptPersonaInjectsExactlyOnceForBothDefaultAndCustomOrder() {
        val persona = me.rerere.rikkahub.data.model.Persona(
            id = Uuid.random(),
            name = "Traveler",
            description = "PERSONA_UNIQUE_DESC",
            enabled = true,
            position = me.rerere.rikkahub.data.model.PersonaInjectionPosition.IN_PROMPT,
        )
        val assistant = Assistant(id = Uuid.random(), name = "Plain", tavernData = null)
        val defaultOut = me.rerere.rikkahub.data.ai.assemblePromptBaseMessages(
            assistant = assistant,
            activePresetCfg = me.rerere.rikkahub.data.export.StActivePresetConfig(orderedMarkers = ST_BUILTIN_MARKERS),
            mainAndCard = listOf(UIMessage.system("MAIN")),
            exampleMessages = emptyList(),
            chatHistoryMessages = listOf(UIMessage.user("Hi")),
            activePersona = persona,
        )
        assertEquals(1, defaultOut.count { it.toText().contains("PERSONA_UNIQUE_DESC") })

        val customOrder = listOf("chatHistory", "personaDescription", "main")
        val customOut = me.rerere.rikkahub.data.ai.assemblePromptBaseMessages(
            assistant = assistant,
            activePresetCfg = me.rerere.rikkahub.data.export.StActivePresetConfig(orderedMarkers = customOrder),
            mainAndCard = listOf(UIMessage.system("MAIN")),
            exampleMessages = emptyList(),
            chatHistoryMessages = listOf(UIMessage.user("Hi")),
            activePersona = persona,
        )
        assertEquals(1, customOut.count { it.toText().contains("PERSONA_UNIQUE_DESC") })
        val hiIdx = customOut.indexOfFirst { it.toText() == "Hi" }
        val pIdx = customOut.indexOfFirst { it.toText().contains("PERSONA_UNIQUE_DESC") }
        val mainIdx = customOut.indexOfFirst { it.toText() == "MAIN" }
        assertTrue("自定义顺序下 persona 必须位于 chatHistory 与 main 之间", hiIdx in 0 until pIdx && pIdx < mainIdx)
    }

    @Test
    fun atDepthJailbreakWithUserRoleIsNotSwallowedByRelativeSlotMapAndInjectsAtDepth() {
        val group = "DepthPreset"
        val jbId = PromptOrderSyncWriter.deterministicPresetEntryId(group, "jailbreak")
        val rawPreset = """
            {
              "prompts": [
                {"identifier":"main","content":"MAIN_BODY"},
                {"identifier":"jailbreak","content":"DEPTH_JB_BODY","role":"user","injection_position":1,"injection_depth":1}
              ],
              "prompt_order": [{
                "character_id": 100001,
                "order": [
                  {"identifier":"main","enabled":true},
                  {"identifier":"chatHistory","enabled":true},
                  {"identifier":"jailbreak","enabled":true}
                ]
              }]
            }
        """.trimIndent()
        val presetsJson = JsonObject(mapOf(group to JsonPrimitive(rawPreset))).toString()
        val cfg = parseActiveStPresetConfig(presetsJson, setOf(group))
        assertTrue("injection_position=1 必须解析为 jailbreakIsAtDepth=true", cfg.jailbreakIsAtDepth)
        assertEquals(MessageRole.USER, cfg.jailbreakPromptRole)

        val assistant = Assistant(id = Uuid.random(), name = "Hero", modeInjectionIds = setOf(jbId))
        val jbMode = PromptInjection.ModeInjection(
            id = jbId,
            name = "jailbreak",
            content = "DEPTH_JB_BODY",
            position = InjectionPosition.AT_DEPTH,
            injectDepth = 1,
            role = MessageRole.USER,
            enabled = true,
            presetGroup = group,
        )
        val assembled = me.rerere.rikkahub.data.ai.assemblePromptBaseMessages(
            assistant = assistant,
            activePresetCfg = cfg,
            mainAndCard = listOf(UIMessage.system("MAIN_BODY")),
            exampleMessages = emptyList(),
            chatHistoryMessages = listOf(UIMessage.user("U1"), UIMessage.assistant("A1"), UIMessage.user("U2")),
        )
        assertFalse("AT_DEPTH jailbreak 绝不可被塞进相对 slotMap", assembled.any { it.toText().contains("DEPTH_JB_BODY") })

        val out = transformMessages(
            messages = assembled,
            assistant = assistant,
            modeInjections = listOf(jbMode),
            lorebooks = emptyList(),
        )
        val jbMatches = out.filter { it.toText() == "DEPTH_JB_BODY" }
        assertEquals("AT_DEPTH jailbreak 必须严格注入 1 次", 1, jbMatches.size)
        assertEquals("AT_DEPTH jailbreak 必须保留 USER 角色", MessageRole.USER, jbMatches.first().role)
        val jbIdx = out.indexOfFirst { it.toText() == "DEPTH_JB_BODY" }
        val u2Idx = out.indexOfFirst { it.toText() == "U2" }
        assertTrue("depth=1 必须插在最后一条用户消息 U2 之前 (jbIdx=$jbIdx, u2Idx=$u2Idx)", jbIdx in 0 until u2Idx)
    }

    @Test
    fun relativeJailbreakWithUserRoleEmitsAsUserMessageInSlotMap() {
        val group = "RolePreset"
        val rawPreset = """
            {
              "prompts": [
                {"identifier":"main","content":"MAIN"},
                {"identifier":"jailbreak","content":"USER_ROLE_JB","role":"user","injection_position":0}
              ],
              "prompt_order": [{
                "character_id": 100001,
                "order": [
                  {"identifier":"main","enabled":true},
                  {"identifier":"chatHistory","enabled":true},
                  {"identifier":"jailbreak","enabled":true}
                ]
              }]
            }
        """.trimIndent()
        val presetsJson = JsonObject(mapOf(group to JsonPrimitive(rawPreset))).toString()
        val cfg = parseActiveStPresetConfig(presetsJson, setOf(group))
        assertFalse(cfg.jailbreakIsAtDepth)
        assertEquals(MessageRole.USER, cfg.jailbreakPromptRole)

        val assembled = me.rerere.rikkahub.data.ai.assemblePromptBaseMessages(
            assistant = Assistant(id = Uuid.random(), name = "Hero"),
            activePresetCfg = cfg,
            mainAndCard = listOf(UIMessage.system("MAIN")),
            exampleMessages = emptyList(),
            chatHistoryMessages = listOf(UIMessage.user("Hi")),
        )
        val jbMsg = assembled.firstOrNull { it.toText() == "USER_ROLE_JB" }
        assertTrue("相对位置 jailbreak 必须入槽", jbMsg != null)
        assertEquals("相对位置 jailbreak 必须保留 USER 角色", MessageRole.USER, jbMsg!!.role)
    }

    @Test
    fun promptPreviewAssemblerShowsCardPhiWhenPresetJailbreakEmptyAndSkipsWhenEmbeddedInLorebook() = kotlinx.coroutines.runBlocking {
        val group = "EmptyJbPreset"
        val jbId = PromptOrderSyncWriter.deterministicPresetEntryId(group, "jailbreak")
        val rawPreset = """
            {
              "prompts": [
                {"identifier":"main","content":"MAIN"},
                {"identifier":"jailbreak","content":""}
              ],
              "prompt_order": [{
                "character_id": 100001,
                "order": [
                  {"identifier":"main","enabled":true},
                  {"identifier":"chatHistory","enabled":true},
                  {"identifier":"jailbreak","enabled":true}
                ]
              }]
            }
        """.trimIndent()
        val presetsJson = JsonObject(mapOf(group to JsonPrimitive(rawPreset))).toString()
        val modeDummy = PromptInjection.ModeInjection(
            id = jbId,
            name = "jailbreak",
            content = "",
            position = InjectionPosition.AFTER_DIALOG,
            enabled = true,
            presetGroup = group,
        )
        val assistant = Assistant(
            id = Uuid.random(),
            name = "Hero",
            modeInjectionIds = setOf(jbId),
            tavernData = me.rerere.rikkahub.data.model.TavernCharacterData(
                postHistoryInstructions = "PREVIEW_CARD_PHI_TEXT",
            ),
        )
        val conv = me.rerere.rikkahub.data.model.Conversation.ofId(Uuid.random(), assistant.id)
        val assembler = PromptPreviewAssembler(context = null)

        val snap1 = assembler.buildSnapshot(
            settings = Settings(tavernPresets = presetsJson, modeInjections = listOf(modeDummy)),
            assistant = assistant,
            conversation = conv,
        )
        val jbBlock1 = snap1.blocks.firstOrNull { it.key == "marker_jailbreak" }
        assertTrue("空 preset jailbreak + 角色卡 PHI 时预览必须展示 marker_jailbreak", jbBlock1 != null)
        assertTrue("预览正文必须包含角色卡 PHI", jbBlock1!!.plainBodyPreview.contains("PREVIEW_CARD_PHI_TEXT"))

        val loreId = Uuid.random()
        val charBook = Lorebook(
            id = loreId,
            name = "CharBook",
            enabled = true,
            isCharacterBook = true,
            entries = listOf(
                PromptInjection.RegexInjection(
                    id = Uuid.random(),
                    name = "历史后续指令",
                    content = "PREVIEW_CARD_PHI_TEXT",
                    position = InjectionPosition.AFTER_DIALOG,
                    constantActive = true,
                    enabled = true,
                )
            ),
        )
        val snap2 = assembler.buildSnapshot(
            settings = Settings(tavernPresets = presetsJson, modeInjections = listOf(modeDummy), lorebooks = listOf(charBook)),
            assistant = assistant.copy(lorebookIds = setOf(loreId)),
            conversation = conv,
        )
        assertNull("角色书已含历史后续指令时预览不得重复展示 marker_jailbreak", snap2.blocks.firstOrNull { it.key == "marker_jailbreak" })
    }
}
