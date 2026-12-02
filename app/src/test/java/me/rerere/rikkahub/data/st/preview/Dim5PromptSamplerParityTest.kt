package me.rerere.rikkahub.data.st.preview

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.rikkahub.data.ai.transformers.applyInjections
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.export.parseActiveStPresetConfig
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AuthorNotePosition
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.InjectionPosition
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.data.model.TavernCharacterData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class Dim5PromptSamplerParityTest {

    @Test
    fun disabledMainDoesNotOverwriteCharacterCardOrPresetSlotSystemMessages() {
        val cardMsg = UIMessage.system("CHAR_DESC_INTACT").copy(
            annotations = listOf(UIMessageAnnotation.CharacterCardData),
        )
        val nsfwMsg = UIMessage.system("NSFW_SLOT_INTACT").copy(
            isSynthetic = true,
            annotations = listOf(UIMessageAnnotation.PresetSlot("nsfw")),
        )
        val userMsg = UIMessage.user("Hello")

        val beforeInj = PromptInjection.ModeInjection(
            id = Uuid.random(),
            name = "BeforeSys",
            content = "BEFORE_SYS_BODY",
            position = InjectionPosition.BEFORE_SYSTEM_PROMPT,
            enabled = true,
        )
        val afterInj = PromptInjection.ModeInjection(
            id = Uuid.random(),
            name = "AfterSys",
            content = "AFTER_SYS_BODY",
            position = InjectionPosition.AFTER_SYSTEM_PROMPT,
            enabled = true,
        )

        val out = applyInjections(
            messages = listOf(cardMsg, nsfwMsg, userMsg),
            byPosition = mapOf(
                InjectionPosition.BEFORE_SYSTEM_PROMPT to listOf(beforeInj),
                InjectionPosition.AFTER_SYSTEM_PROMPT to listOf(afterInj),
            ),
            authorNotePosition = AuthorNotePosition.IN_PROMPT,
            authorNote = "AUTHOR_NOTE_BODY",
        )

        // CharacterCardData message MUST remain untouched with its annotation intact
        val cardOut = out.firstOrNull { it.annotations.any { a -> a is UIMessageAnnotation.CharacterCardData } }
        assertTrue("CharacterCardData 消息必须保留完整且不被覆写", cardOut != null)
        assertEquals("CHAR_DESC_INTACT", cardOut!!.toText())
        assertFalse("CharacterCardData 不得被篡改为 isSynthetic", cardOut.isSynthetic)

        // NSFW PresetSlot message MUST remain untouched
        val nsfwOut = out.firstOrNull { it.annotations.any { a -> a is UIMessageAnnotation.PresetSlot && a.identifier == "nsfw" } }
        assertTrue("PresetSlot(nsfw) 必须保留完整", nsfwOut != null)
        assertEquals("NSFW_SLOT_INTACT", nsfwOut!!.toText())

        // BEFORE/AFTER_SYSTEM_PROMPT must be emitted in a dedicated synthetic system message
        val combinedSys = out.firstOrNull { it.toText().contains("BEFORE_SYS_BODY") && it.toText().contains("AFTER_SYS_BODY") }
        assertTrue("main 禁用时应新建独立 synthetic system 消息承载 BEFORE/AFTER_SYSTEM_PROMPT", combinedSys != null)
        assertFalse("新建消息不得污染 CHAR_DESC_INTACT", combinedSys!!.toText().contains("CHAR_DESC_INTACT"))
    }

    @Test
    fun multiPresetStackingDeduplicatesSecondaryPresetMarkersInPreview() = runBlocking {
        val p1 = "PresetA"
        val p2 = "PresetB"
        val p1MainId = PromptOrderSyncWriter.deterministicPresetEntryId(p1, "main")
        val p2MainId = PromptOrderSyncWriter.deterministicPresetEntryId(p2, "main")
        val p2JbId = PromptOrderSyncWriter.deterministicPresetEntryId(p2, "jailbreak")
        val p2ExtraId = PromptOrderSyncWriter.deterministicPresetEntryId(p2, "custom_rule")

        val rawP1 = """
            {
              "prompts": [
                {"identifier":"main","content":"P1_MAIN"},
                {"identifier":"jailbreak","content":"P1_JB"}
              ],
              "prompt_order": [{"character_id":100001,"order":[
                {"identifier":"main","enabled":true},
                {"identifier":"chatHistory","enabled":true},
                {"identifier":"jailbreak","enabled":true}
              ]}]
            }
        """.trimIndent()
        val rawP2 = """
            {
              "prompts": [
                {"identifier":"main","content":"P2_MAIN"},
                {"identifier":"jailbreak","content":"P2_JB"},
                {"identifier":"custom_rule","content":"P2_EXTRA"}
              ],
              "prompt_order": [{"character_id":100001,"order":[
                {"identifier":"main","enabled":true},
                {"identifier":"custom_rule","enabled":true},
                {"identifier":"chatHistory","enabled":true},
                {"identifier":"jailbreak","enabled":true}
              ]}]
            }
        """.trimIndent()
        val presetsJson = JsonObject(mapOf(p1 to JsonPrimitive(rawP1), p2 to JsonPrimitive(rawP2))).toString()
        val modes = listOf(
            PromptInjection.ModeInjection(id = p1MainId, name = "main", content = "P1_MAIN", position = InjectionPosition.AFTER_SYSTEM_PROMPT, enabled = true, presetGroup = p1),
            PromptInjection.ModeInjection(id = p2MainId, name = "main", content = "P2_MAIN", position = InjectionPosition.AFTER_SYSTEM_PROMPT, enabled = true, presetGroup = p2),
            PromptInjection.ModeInjection(id = p2JbId, name = "jailbreak", content = "P2_JB", position = InjectionPosition.AFTER_DIALOG, enabled = true, presetGroup = p2),
            PromptInjection.ModeInjection(id = p2ExtraId, name = "custom_rule", content = "P2_EXTRA", position = InjectionPosition.AFTER_SYSTEM_PROMPT, enabled = true, presetGroup = p2),
        )
        val assistant = Assistant(id = Uuid.random(), name = "Hero", modeInjectionIds = setOf(p1MainId, p2MainId, p2JbId, p2ExtraId))
        val conv = Conversation.ofId(Uuid.random(), assistant.id)

        val snap = PromptPreviewAssembler(context = null).buildSnapshot(
            settings = Settings(tavernPresets = presetsJson, modeInjections = modes),
            assistant = assistant,
            conversation = conv,
        )
        assertFalse("副预设 main 不得重复展示为普通 ModeInjection 块", snap.blocks.any { it.key == "mode_$p2MainId" })
        assertFalse("副预设 jailbreak 不得重复展示为普通 ModeInjection 块", snap.blocks.any { it.key == "mode_$p2JbId" })
        assertTrue("副预设非 marker 自定义条目应正常保留", snap.blocks.any { it.key == "mode_$p2ExtraId" })
    }

    @Test
    fun previewRespectsInjectionTriggerMainForbidOverridesCustomMainRoleAndDisabledMainAfterPrompts() = runBlocking {
        val group = "ParityPreset"
        val contOnlyId = PromptOrderSyncWriter.deterministicPresetEntryId(group, "cont_only")
        val afterSysId = PromptOrderSyncWriter.deterministicPresetEntryId(group, "after_sys")
        val rawPreset = """
            {
              "prompts": [
                {"identifier":"main","content":"PRESET_MAIN_TEXT","role":"user","forbid_overrides":false},
                {"identifier":"cont_only","content":"CONTINUE_TRIGGER_ONLY","injection_trigger":["continue"]},
                {"identifier":"after_sys","content":"AFTER_SYS_VISIBLE"}
              ],
              "prompt_order": [{"character_id":100001,"order":[
                {"identifier":"main","enabled":true},
                {"identifier":"after_sys","enabled":true},
                {"identifier":"cont_only","enabled":true},
                {"identifier":"chatHistory","enabled":true}
              ]}]
            }
        """.trimIndent()
        val presetsJson = JsonObject(mapOf(group to JsonPrimitive(rawPreset))).toString()
        val cfg = parseActiveStPresetConfig(presetsJson, setOf(group))
        assertEquals("main 自定义 role 必须正确解析为 USER", MessageRole.USER, cfg.mainPromptRole)

        val assistant = Assistant(
            id = Uuid.random(),
            name = "Hero",
            modeInjectionIds = setOf(contOnlyId, afterSysId),
            tavernData = TavernCharacterData(systemPrompt = "CARD_MAIN {{original}}"),
        )
        val modes = listOf(
            PromptInjection.ModeInjection(
                id = contOnlyId,
                name = "cont_only",
                content = "CONTINUE_TRIGGER_ONLY",
                position = InjectionPosition.AFTER_SYSTEM_PROMPT,
                enabled = true,
                presetGroup = group,
                triggers = listOf("continue"),
            ),
            PromptInjection.ModeInjection(
                id = afterSysId,
                name = "after_sys",
                content = "AFTER_SYS_VISIBLE",
                position = InjectionPosition.AFTER_SYSTEM_PROMPT,
                enabled = true,
                presetGroup = group,
            ),
        )
        val conv = Conversation.ofId(Uuid.random(), assistant.id)
        val snap = PromptPreviewAssembler(context = null).buildSnapshot(
            settings = Settings(tavernPresets = presetsJson, modeInjections = modes),
            assistant = assistant,
            conversation = conv,
        )
        val mainBlock = snap.blocks.firstOrNull { it.key == "marker_main" }
        assertTrue(mainBlock != null)
        assertEquals("PREVIEW main 块必须尊重自定义 role", MessageRole.USER, mainBlock!!.role)
        assertTrue("PREVIEW main 必须展开角色卡 system_prompt 与 {{original}}", mainBlock.plainBodyPreview.contains("CARD_MAIN PRESET_MAIN_TEXT"))
        assertFalse("injection_trigger=['continue'] 在 normal 预览下不得激活", snap.blocks.any { it.key == "mode_$contOnlyId" })
        assertTrue("无触发限制的 after_sys 必须展示", snap.blocks.any { it.key == "mode_$afterSysId" })

        // 当 main 被禁用时，AFTER_SYSTEM_PROMPT 与 Author's Note (IN_PROMPT) 仍必须在预览中出现
        val disabledMainPreset = rawPreset.replace("""{"identifier":"main","enabled":true}""", """{"identifier":"main","enabled":false}""")
        val disabledJson = JsonObject(mapOf(group to JsonPrimitive(disabledMainPreset))).toString()
        val snapDisabled = PromptPreviewAssembler(context = null).buildSnapshot(
            settings = Settings(
                tavernPresets = disabledJson,
                modeInjections = modes,
                authorNoteEnabled = true,
                authorNote = "IN_PROMPT_AN",
                authorNotePosition = AuthorNotePosition.IN_PROMPT,
            ),
            assistant = assistant,
            conversation = conv,
        )
        assertFalse("main 禁用时不应展示 marker_main", snapDisabled.blocks.any { it.key == "marker_main" })
        assertTrue("main 禁用时 Author's Note (IN_PROMPT) 不得丢失", snapDisabled.blocks.any { it.key == "authors_note" })
        val afterIdx = snapDisabled.blocks.indexOfFirst { it.key == "mode_$afterSysId" }
        val chatIdx = snapDisabled.blocks.indexOfFirst { it.key == "chat_region_header" }
        assertTrue("main 禁用时 AFTER_SYSTEM_PROMPT 仍应位于 chatHistory 之前", afterIdx in 0 until chatIdx)
    }

    @Test
    fun customUserRoleMainWithPresetSlotNeverDuplicatesAndReceivesSystemRelativeInjections() {
        val group = "UserRoleMainPreset"
        val mainId = PromptOrderSyncWriter.deterministicPresetEntryId(group, "main")
        val afterId = Uuid.random()
        val assistant = Assistant(
            id = Uuid.random(),
            name = "Hero",
            modeInjectionIds = setOf(mainId, afterId),
        )
        val mainMode = PromptInjection.ModeInjection(
            id = mainId,
            name = "main",
            content = "MAIN_AS_USER_BODY",
            position = InjectionPosition.AFTER_SYSTEM_PROMPT,
            role = MessageRole.USER,
            enabled = true,
            presetGroup = group,
        )
        val afterMode = PromptInjection.ModeInjection(
            id = afterId,
            name = "after_sys",
            content = "AFTER_MAIN_CONTENT",
            position = InjectionPosition.AFTER_SYSTEM_PROMPT,
            enabled = true,
        )
        val mainMsg = UIMessage.user("MAIN_AS_USER_BODY").copy(
            annotations = listOf(UIMessageAnnotation.PresetSlot("main")),
        )
        val out = me.rerere.rikkahub.data.ai.transformers.transformMessages(
            messages = listOf(mainMsg, UIMessage.user("Hello")),
            assistant = assistant,
            modeInjections = listOf(mainMode, afterMode),
            lorebooks = emptyList(),
        )
        assertEquals("自定义 USER 角色 main 凭 PresetSlot('main') 去重，绝不重复注入", 1, out.count { it.toText().contains("MAIN_AS_USER_BODY") })
        val mergedMain = out.first { it.toText().contains("MAIN_AS_USER_BODY") }
        assertEquals("main 自定义 USER 角色必须保留", MessageRole.USER, mergedMain.role)
        assertTrue("AFTER_SYSTEM_PROMPT 应准确附着到自定义角色 main 上", mergedMain.toText().contains("AFTER_MAIN_CONTENT"))
    }
}
