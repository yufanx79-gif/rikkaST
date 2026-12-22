package me.rerere.rikkahub.data.ai

import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.transformers.InjectedPromptsTransformer
import me.rerere.rikkahub.data.ai.transformers.applyInjections
import me.rerere.rikkahub.data.ai.transformers.applyStRegexInput
import me.rerere.rikkahub.data.ai.transformers.computeRealChatDepthMap
import me.rerere.rikkahub.data.export.StActivePresetConfig
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.InjectionPosition
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.data.model.TavernCharacterData
import me.rerere.rikkahub.data.st.regex.RegexPlacement
import me.rerere.rikkahub.data.st.regex.RegexScript
import me.rerere.rikkahub.data.st.regex.mergeRegexScripts
import me.rerere.rikkahub.data.st.runtime.InjectedPromptStore
import me.rerere.rikkahub.data.st.runtime.buildStMessagesJson
import me.rerere.rikkahub.data.st.runtime.parseStGenerationHookResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M4 核心链路根治回归测试：
 * 覆盖跨预设正则隔离、isSynthetic 边界与 depth=0 保护、AFTER_DIALOG 锚点对齐、
 * disabled main 槽位不再复活、变量长度 hook 身份保留、发送完整性守卫、
 * 以及 InjectedPromptsTransformer 持久空条目与 before_prompt/in_prompt 语义。
 */
class UserMessageIntegrityAndPresetIsolationTest {

    private fun regex(
        id: String,
        find: String,
        replace: String,
        placement: List<Int> = listOf(RegexPlacement.USER_INPUT),
        promptOnly: Boolean = true,
        minDepth: Int? = null,
        maxDepth: Int? = null,
        group: String? = null,
    ) = RegexScript(
        id = id,
        scriptName = id,
        findRegex = find,
        replaceString = replace,
        trimStrings = emptyList(),
        placement = placement,
        disabled = false,
        markdownOnly = false,
        promptOnly = promptOnly,
        runOnEdit = false,
        substituteRegex = 0,
        minDepth = minDepth,
        maxDepth = maxDepth,
        sourcePresetGroup = group,
    )

    @Test
    fun mergeRegexScriptsIsolatesInactivePresetSnapshots() {
        val globalUser = regex("global-u", "foo", "bar", group = null)
        val activeNy = regex("ny-1", "abc", "xyz", group = "Ny-Gemini-1.4.5")
        val inactiveKemini = regex(
            "kemini-aether",
            "^([\\s\\S]*)$",
            "<interactive_input>\n$1\n</interactive_input>",
            maxDepth = 1,
            group = "Kemini_Dramatron_v3.1",
        )
        val merged = mergeRegexScripts(
            global = listOf(globalUser, activeNy, inactiveKemini),
            card = null,
            activeGroups = setOf("Ny-Gemini-1.4.5"),
        )
        assertEquals(listOf("global-u", "ny-1"), merged.map { it.id })
    }

    @Test
    fun syntheticJailbreakDoesNotStealDepthZeroOrEnterUserInputRegex() {
        val realOlder = UIMessage.user("第一轮真实消息")
        val realReply = UIMessage.assistant("AI 第一轮回复")
        val syntheticMid = UIMessage.user("repeat- 合成预设提示").copy(isSynthetic = true)
        val realLatest = UIMessage.user("最新真实用户消息")
        val syntheticJailbreak = UIMessage.user("【Reply directly】").copy(isSynthetic = true)

        val msgs = listOf(realOlder, realReply, syntheticMid, realLatest, syntheticJailbreak)
        val depthMap = computeRealChatDepthMap(msgs)

        assertEquals(0, depthMap[3])
        assertEquals(1, depthMap[1])
        assertEquals(2, depthMap[0])
        assertFalse(depthMap.containsKey(2))
        assertFalse(depthMap.containsKey(4))

        val wrapLatest = regex(
            "wrap-depth-0",
            "^([\\s\\S]*)$",
            "<interactive_input>\n$1\n</interactive_input>",
            maxDepth = 0,
        )
        val wiped = mutableListOf<String>()
        val wiper = regex(
            "wipe-older",
            "^[\\s\\S]*$",
            "",
            minDepth = 1,
        )
        val out = applyStRegexInput(
            messages = msgs,
            scripts = listOf(wrapLatest, wiper),
            onUserMessageWiped = { idx, depth, offender, _ ->
                wiped += "$idx:$depth:${offender?.id}"
            },
        )

        assertEquals("repeat- 合成预设提示", out[2].toText())
        assertEquals("【Reply directly】", out[4].toText())
        assertEquals("<interactive_input>\n最新真实用户消息\n</interactive_input>", out[3].toText())
        assertEquals("", out[0].toText())
        assertEquals(listOf("0:2:wipe-older"), wiped)
    }

    @Test
    fun afterDialogAnchorsAfterLatestUserMessageNotLastAssistant() {
        val messages = listOf(
            UIMessage.system("SYS"),
            UIMessage.assistant("开场白"),
            UIMessage.user("用户最新发言"),
        )
        val afterDialog = PromptInjection.ModeInjection(
            id = Uuid.random(),
            name = "close-history",
            content = "</history>",
            position = InjectionPosition.AFTER_DIALOG,
            enabled = true,
        )
        val out = applyInjections(
            messages = messages,
            byPosition = mapOf(InjectionPosition.AFTER_DIALOG to listOf(afterDialog)),
        )
        assertEquals(
            listOf("SYS", "开场白", "用户最新发言", "</history>"),
            out.map { it.toText() },
        )
    }

    @Test
    fun disabledMainMarkerIsNotResurrectedAtTail() {
        val assistant = Assistant(
            id = Uuid.random(),
            name = "Ny",
            tavernData = TavernCharacterData(description = "CHAR_DESC"),
        )
        val cfg = StActivePresetConfig(
            orderedMarkers = listOf("main", "charDescription", "chatHistory"),
            disabledMarkers = setOf("main"),
        )
        val out = assemblePromptBaseMessages(
            assistant = assistant,
            activePresetCfg = cfg,
            mainAndCard = listOf(UIMessage.system("MAIN_MUST_NOT_APPEAR")),
            exampleMessages = emptyList(),
            chatHistoryMessages = listOf(UIMessage.user("hello")),
        )
        assertFalse(out.any { it.toText().contains("MAIN_MUST_NOT_APPEAR") })
        assertTrue(out.any { it.toText() == "hello" })
    }

    @Test
    fun variableLengthHookWithOriginIdxPreservesNonTextPartsAndIdentity() {
        val assistantMsg = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning("思考链路"),
                UIMessagePart.Text("原始回复"),
                UIMessagePart.Tool(
                    toolCallId = "tc1",
                    toolName = "search",
                    input = """{"q":"a"}""",
                    output = listOf(UIMessagePart.Text("res")),
                ),
            ),
        )
        val userMsg = UIMessage.user("用户提问").copy(isSynthetic = false)
        val base = listOf(assistantMsg, userMsg)

        val outbound = buildStMessagesJson(base)
        assertTrue(outbound.contains("\"_rikkaOriginIdx\":0"))
        assertTrue(outbound.contains("\"_rikkaOriginIdx\":1"))

        val rewrittenWithInsertedTable = """[
            {"role":"assistant","content":"改写后回复","_rikkaOriginIdx":0},
            {"role":"system","content":"<memory_table>ok</memory_table>"},
            {"role":"user","content":"用户提问","_rikkaOriginIdx":1}
        ]"""
        val result = parseStGenerationHookResult(rewrittenWithInsertedTable, base)!!
        assertEquals(3, result.messages.size)
        assertEquals(assistantMsg.id, result.messages[0].id)
        assertTrue(result.messages[0].parts.any { it is UIMessagePart.Reasoning && it.reasoning == "思考链路" })
        assertTrue(result.messages[0].parts.any { it is UIMessagePart.Tool && it.toolCallId == "tc1" })
        assertTrue(result.messages[0].parts.any { it is UIMessagePart.Text && it.text == "改写后回复" })
        assertTrue(result.messages[1].isSynthetic)
        assertEquals(MessageRole.SYSTEM, result.messages[1].role)
        assertEquals(userMsg.id, result.messages[2].id)
        assertFalse(result.messages[2].isSynthetic)
    }

    @Test
    fun sendGuardRestoresWipedLatestRealUserMessageAndWarnsOnHistorical() {
        val olderUser = UIMessage.user("旧消息")
        val reply = UIMessage.assistant("回复")
        val latestUser = UIMessage.user("刚刚发出的关键消息")
        val pre = listOf(olderUser, reply, latestUser)
        val snapshot = snapshotRealUserTexts(pre)

        val wiped = listOf(
            olderUser.copy(parts = listOf(UIMessagePart.Text(""))),
            reply,
            latestUser.copy(parts = listOf(UIMessagePart.Text(""))),
        )
        val logs = mutableListOf<Pair<String, String>>()
        val guarded = protectRealUserMessagesAfterStage(
            stage = "test-stage",
            preSnapshot = snapshot,
            postMessages = wiped,
            onLog = { level, msg -> logs += level to msg },
        )

        assertEquals("刚刚发出的关键消息", guarded[2].toText())
        assertEquals("", guarded[0].toText())
        assertTrue(logs.any { it.first == "error" && it.second.contains("restoring original text") })
        assertTrue(logs.any { it.first == "warn" && it.second.contains("historical real USER message") })
    }

    @Test
    fun injectedPromptsKeepPersistentEmptyAndHonorBeforeAndInPrompt() {
        val convId = "test-m4-inject-${Uuid.random()}"
        try {
            InjectedPromptStore.inject(
                convId,
                listOf(
                    InjectedPromptStore.InjectedPrompt(
                        id = "persistent-empty",
                        position = "in_chat",
                        depth = 0,
                        role = "system",
                        content = "   ",
                        shouldScan = false,
                        once = false,
                    ),
                    InjectedPromptStore.InjectedPrompt(
                        id = "before",
                        position = "before_prompt",
                        depth = 0,
                        role = "system",
                        content = "BEFORE",
                        shouldScan = false,
                        once = false,
                    ),
                    InjectedPromptStore.InjectedPrompt(
                        id = "in",
                        position = "in_prompt",
                        depth = 0,
                        role = "system",
                        content = "IN",
                        shouldScan = false,
                        once = false,
                    ),
                ),
            )
            val base = listOf(UIMessage.system("SYS"), UIMessage.user("HI"))
            val out = InjectedPromptsTransformer.applyInjectedPrompts(convId, base)
            assertEquals(4, out.size)
            assertTrue(out[0].isSynthetic && out[0].toText().endsWith("BEFORE"))
            assertEquals("SYS", out[1].toText())
            assertTrue(out[2].isSynthetic && out[2].toText().endsWith("IN"))
            assertEquals("HI", out[3].toText())
            assertTrue(
                "once=false empty prompt must stay registered",
                InjectedPromptStore.rawSnapshot(convId).any { it.id == "persistent-empty" },
            )
        } finally {
            InjectedPromptStore.clear(convId)
        }
    }
}
