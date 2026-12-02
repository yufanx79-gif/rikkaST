package me.rerere.rikkahub.data.st.regex

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.ui.components.message.StRegexTextCache
import me.rerere.rikkahub.data.ai.transformers.RegexOutputTransformer
import me.rerere.rikkahub.data.ai.transformers.normalizeLegacyAngleMacrosForSt
import me.rerere.rikkahub.data.ai.transformers.onGenerationFinish
import me.rerere.rikkahub.data.st.macro.MacroDefinitions
import me.rerere.rikkahub.data.st.macro.MacroEngine
import me.rerere.rikkahub.data.st.macro.MacroEnv
import me.rerere.rikkahub.ui.components.message.computePureKotlinRegexedText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Dim 2 正则脚本引擎逐行自审 TDD 回归测试套件：
 * 覆盖 RegexScriptSources、RegexScriptEngine、StRegexedText、以及持久化/编辑通道核心边界。
 */
class Dim2RegexParityAuditTest {

    // -----------------------------------------------------------------------
    // D2-1: RegexScriptSources.kt:257 `stringOf` 传参错位导致缺省名恒为 "name"
    // -----------------------------------------------------------------------

    @Test
    fun `parseCardRegexScripts resolves name alias and defaults unnamed script to empty string`() {
        val ext = Json.parseToJsonElement(
            """
            {
              "regex_scripts": [
                {
                  "id": "alias-name",
                  "name": "Custom Alias Name",
                  "findRegex": "/foo/g",
                  "replaceString": "bar",
                  "placement": [2]
                },
                {
                  "id": "no-name",
                  "findRegex": "/baz/g",
                  "replaceString": "qux",
                  "placement": [2]
                }
              ]
            }
            """.trimIndent()
        ) as JsonObject

        val parsed = parseCardRegexScripts(ext)
        assertEquals(2, parsed.size)
        assertEquals("Custom Alias Name", parsed[0].scriptName)
        assertEquals("", parsed[1].scriptName)
    }

    // -----------------------------------------------------------------------
    // D2-2: SLASH_FORM 校验合法 flag 字符集（对齐 ST utils.js:1393）+ ReDoS 预检联动
    // -----------------------------------------------------------------------

    @Test
    fun `slash-like literal path with invalid flags compiles as literal regex instead of stripping suffix`() {
        val pathScript = RegexScript(
            id = "path-literal",
            scriptName = "path-literal",
            findRegex = "/foo/bar",
            replaceString = "/baz/qux",
            placement = listOf(RegexPlacement.AI_OUTPUT),
        )
        // Must match "/foo/bar", NOT bare "foo"
        assertEquals("visit /baz/qux now", RegexScriptEngine.runRegexScript(pathScript, "visit /foo/bar now"))
        assertEquals("bare foo stays untouched", RegexScriptEngine.runRegexScript(pathScript, "bare foo stays untouched"))
    }

    @Test
    fun `duplicate flags in slash form fall back to literal regex matching ST utils_js`() {
        val dupFlagScript = RegexScript(
            id = "dup-flag",
            scriptName = "dup-flag",
            findRegex = "/abc/gg",
            replaceString = "X",
            placement = listOf(RegexPlacement.AI_OUTPUT),
        )
        assertEquals("X", RegexScriptEngine.runRegexScript(dupFlagScript, "/abc/gg"))
        assertEquals("abc", RegexScriptEngine.runRegexScript(dupFlagScript, "abc"))
    }

    @Test
    fun `invalid slash-form fallback still passes through ReDoS catastrophic precheck`() {
        // "/(a+)+/bar" has invalid flags "bar", so it falls back to plain regex "/(a+)+/bar"
        // which MUST still be flagged by isPotentiallyCatastrophicRegex
        assertTrue(RegexScriptEngine.isCatastrophicRegexPattern("/(a+)+/bar"))
    }

    // -----------------------------------------------------------------------
    // D2-3: SubstituteRegex.ESCAPED 支持嵌套宏与遗留宏 <USER>/<BOT>/<CHAR>
    // -----------------------------------------------------------------------

    @Test
    fun `substituteRegex ESCAPED handles nested macros and legacy angle-bracket macros`() {
        val sub: (String) -> String = { s ->
            when {
                s.equals("{{getvar::{{char}}_tag}}", ignoreCase = true) -> "[HP+10](max)"
                s.equals("<USER>", ignoreCase = true) -> "Alice (A+B)"
                s.equals("<CHAR>", ignoreCase = true) -> "Dr. Bob"
                else -> s
            }
        }

        val nestedScript = RegexScript(
            id = "nested-escaped",
            scriptName = "nested-escaped",
            findRegex = "/{{getvar::{{char}}_tag}}/g",
            replaceString = "TAG_OK",
            placement = listOf(RegexPlacement.AI_OUTPUT),
            substituteRegex = SubstituteRegex.ESCAPED,
        )
        assertEquals(
            "Status: TAG_OK",
            RegexScriptEngine.runRegexScript(nestedScript, "Status: [HP+10](max)", sub),
        )

        val legacyScript = RegexScript(
            id = "legacy-escaped",
            scriptName = "legacy-escaped",
            findRegex = "/<USER> met <CHAR>/g",
            replaceString = "MEETING",
            placement = listOf(RegexPlacement.AI_OUTPUT),
            substituteRegex = SubstituteRegex.ESCAPED,
        )
        assertEquals(
            "MEETING today",
            RegexScriptEngine.runRegexScript(legacyScript, "Alice (A+B) met Dr. Bob today", sub),
        )
        // Must NOT match if '.' in "Dr. Bob" was unescaped
        assertEquals(
            "Alice (A+B) met DrX Bob today",
            RegexScriptEngine.runRegexScript(legacyScript, "Alice (A+B) met DrX Bob today", sub),
        )
    }

    // -----------------------------------------------------------------------
    // D2-4: <think> 块保护不误伤 multi-placement REASONING 与专门美化 <think> 的显示正则
    // -----------------------------------------------------------------------

    @Test
    fun `multi-placement script running on REASONING is not blocked by think shield`() {
        val cleanupScript = RegexScript(
            id = "multi-placement-cleanup",
            scriptName = "cleanup",
            findRegex = "/SECRET/g",
            replaceString = "REDACTED",
            placement = listOf(RegexPlacement.AI_OUTPUT, RegexPlacement.REASONING),
            markdownOnly = true,
        )
        val reasoningInput = "<think>Contains SECRET note</think>"
        val out = RegexScriptEngine.getRegexedString(
            rawString = reasoningInput,
            scripts = listOf(cleanupScript),
            placement = RegexPlacement.REASONING,
            isMarkdown = true,
            isPrompt = false,
        )
        assertEquals("<think>Contains REDACTED note</think>", out)
    }

    @Test
    fun `StRegexedText preserves think block when active markdownOnly script targets think`() {
        val thinkStyleScript = RegexScript(
            id = "style-think",
            scriptName = "style-think",
            findRegex = "/<think>([\\s\\S]*?)<\\/think>/gi",
            replaceString = "<details><summary>CoT</summary>$1</details>",
            placement = listOf(RegexPlacement.AI_OUTPUT),
            markdownOnly = true,
        )
        val raw = "<think>deep thought</think>\nFinal answer."
        val rendered = computePureKotlinRegexedText(
            rawInputText = raw,
            scripts = listOf(thinkStyleScript),
            assistant = null,
            scope = AssistantAffectScope.ASSISTANT,
            placement = RegexPlacement.AI_OUTPUT,
        )
        assertTrue("Expected custom think display regex to transform <think>, got: $rendered", rendered.contains("<details><summary>CoT</summary>deep thought</details>"))
        assertTrue(rendered.contains("Final answer."))
    }

    @Test
    fun `StRegexedText still strips residual think when only disabled or promptOnly script mentions think`() {
        val disabledThinkScript = RegexScript(
            id = "disabled-think",
            scriptName = "disabled-think",
            findRegex = "/<think>[\\s\\S]*?<\\/think>/gi",
            replaceString = "",
            placement = listOf(RegexPlacement.AI_OUTPUT),
            disabled = true,
            markdownOnly = true,
        )
        val promptOnlyThinkScript = RegexScript(
            id = "prompt-think",
            scriptName = "prompt-think",
            findRegex = "/<think>[\\s\\S]*?<\\/think>/gi",
            replaceString = "",
            placement = listOf(RegexPlacement.AI_OUTPUT),
            disabled = false,
            markdownOnly = false,
            promptOnly = true,
        )
        val raw = "<think>internal leak</think>\nVisible reply."
        val rendered = computePureKotlinRegexedText(
            rawInputText = raw,
            scripts = listOf(disabledThinkScript, promptOnlyThinkScript),
            assistant = null,
            scope = AssistantAffectScope.ASSISTANT,
            placement = RegexPlacement.AI_OUTPUT,
        )
        assertEquals("Visible reply.", rendered)
    }

    @Test
    fun `StRegexedText does not strip think tags in REASONING placement`() {
        val raw = "<think>step 1</think> -> step 2"
        val rendered = computePureKotlinRegexedText(
            rawInputText = raw,
            scripts = emptyList(),
            assistant = null,
            scope = AssistantAffectScope.ASSISTANT,
            placement = RegexPlacement.REASONING,
        )
        assertEquals(raw, rendered)
    }

    // -----------------------------------------------------------------------
    // D2-5: StRegexTextCache.scriptsUseDepthFilter 边界（maxDepth=-1 与非 markdownOnly）
    // -----------------------------------------------------------------------

    @Test
    fun `scriptsUseDepthFilter ignores negative maxDepth and non-markdownOnly scripts`() {
        val unlimitedMaxDepth = RegexScript(
            id = "unlimited-max",
            findRegex = "/a/g",
            replaceString = "b",
            placement = listOf(RegexPlacement.AI_OUTPUT),
            markdownOnly = true,
            minDepth = 0,
            maxDepth = -1,
        )
        val promptOnlyWithDepth = RegexScript(
            id = "prompt-depth",
            findRegex = "/a/g",
            replaceString = "b",
            placement = listOf(RegexPlacement.AI_OUTPUT),
            markdownOnly = false,
            promptOnly = true,
            minDepth = 2,
            maxDepth = 5,
        )
        val realDisplayDepth = RegexScript(
            id = "display-depth",
            findRegex = "/a/g",
            replaceString = "b",
            placement = listOf(RegexPlacement.AI_OUTPUT),
            markdownOnly = true,
            minDepth = 1,
            maxDepth = null,
        )
        assertFalse(StRegexTextCache.scriptsUseDepthFilter(listOf(unlimitedMaxDepth), RegexPlacement.AI_OUTPUT))
        assertFalse(StRegexTextCache.scriptsUseDepthFilter(listOf(promptOnlyWithDepth), RegexPlacement.AI_OUTPUT))
        assertTrue(StRegexTextCache.scriptsUseDepthFilter(listOf(realDisplayDepth), RegexPlacement.AI_OUTPUT))
    }

    // -----------------------------------------------------------------------
    // D2-6: mergeRegexScripts 单源 global 去重
    // -----------------------------------------------------------------------

    @Test
    fun `mergeRegexScripts deduplicates duplicate global scripts even when preset and card are empty`() {
        val s1 = RegexScript(id = "dup-1", findRegex = "/x/g", replaceString = "y", placement = listOf(RegexPlacement.AI_OUTPUT))
        val s2 = RegexScript(id = "dup-1", findRegex = "/x/g", replaceString = "y", placement = listOf(RegexPlacement.AI_OUTPUT))
        val merged = mergeRegexScripts(global = listOf(s1, s2), card = null)
        assertEquals(1, merged.size)
    }

    // -----------------------------------------------------------------------
    // D2-7: String.getStRegexed 支持 isEdit 与 substitute
    // -----------------------------------------------------------------------

    @Test
    fun `getStRegexed forwards isEdit and substitute`() {
        val editOnlyScript = RegexScript(
            id = "edit-sub",
            findRegex = "/hi/g",
            replaceString = "hi {{user}}",
            placement = listOf(RegexPlacement.USER_INPUT),
            runOnEdit = true,
        )
        val noEditScript = RegexScript(
            id = "no-edit",
            findRegex = "/hi/g",
            replaceString = "BLOCKED",
            placement = listOf(RegexPlacement.USER_INPUT),
            runOnEdit = false,
        )
        val out = "hi".getStRegexed(
            scripts = listOf(noEditScript, editOnlyScript),
            placement = RegexPlacement.USER_INPUT,
            isEdit = true,
            substitute = { it.replace("{{user}}", "Alice") },
        )
        assertEquals("hi Alice", out)
    }

    // -----------------------------------------------------------------------
    // X-1 / X-2: 持久化消息正则辅助（AI_OUTPUT / REASONING 落盘 & editMessage 角色分流 + isEdit）
    // -----------------------------------------------------------------------

    @Test
    fun `applyPersistedRegexToParts routes USER, ASSISTANT, SYSTEM and REASONING with isEdit`() {
        val userEditScript = RegexScript(
            id = "u-edit",
            findRegex = "/u/g",
            replaceString = "U_EDITED",
            placement = listOf(RegexPlacement.USER_INPUT),
            runOnEdit = true,
        )
        val aiEditScript = RegexScript(
            id = "ai-edit",
            findRegex = "/a/g",
            replaceString = "A_EDITED",
            placement = listOf(RegexPlacement.AI_OUTPUT),
            runOnEdit = true,
        )
        val aiNoEditScript = RegexScript(
            id = "ai-no-edit",
            findRegex = "/A_EDITED/g",
            replaceString = "SHOULD_NOT_RUN",
            placement = listOf(RegexPlacement.AI_OUTPUT),
            runOnEdit = false,
        )
        val reasoningEditScript = RegexScript(
            id = "r-edit",
            findRegex = "/r/g",
            replaceString = "R_EDITED",
            placement = listOf(RegexPlacement.REASONING),
            runOnEdit = true,
        )
        val scripts = listOf(userEditScript, aiEditScript, aiNoEditScript, reasoningEditScript)

        // Editing an ASSISTANT message must run AI_OUTPUT (not USER_INPUT) and REASONING with isEdit=true
        val editedAi = applyPersistedStRegexToParts(
            parts = listOf(UIMessagePart.Text("a u"), UIMessagePart.Reasoning("r")),
            role = MessageRole.ASSISTANT,
            scripts = scripts,
            isEdit = true,
        )
        assertEquals("A_EDITED u", (editedAi[0] as UIMessagePart.Text).text)
        assertEquals("R_EDITED", (editedAi[1] as UIMessagePart.Reasoning).reasoning)

        // Non-edit ASSISTANT save (isEdit=false) runs both aiEditScript and aiNoEditScript
        val savedAi = applyPersistedStRegexToParts(
            parts = listOf(UIMessagePart.Text("a")),
            role = MessageRole.ASSISTANT,
            scripts = scripts,
            isEdit = false,
        )
        assertEquals("SHOULD_NOT_RUN", (savedAi[0] as UIMessagePart.Text).text)
    }

    @Test
    fun `StRegexedText strips residual think when think display script is out of depth range`() {
        val depthRestrictedThinkScript = RegexScript(
            id = "depth-think",
            scriptName = "depth-think",
            findRegex = "/<think>([\\s\\S]*?)<\\/think>/gi",
            replaceString = "<details>$1</details>",
            placement = listOf(RegexPlacement.AI_OUTPUT),
            markdownOnly = true,
            minDepth = 2,
            maxDepth = 5,
        )
        val raw = "<think>secret</think>\nAnswer."
        // At depth 0 (outside [2, 5]), script won't apply, so residual <think> MUST still be stripped
        val atDepth0 = computePureKotlinRegexedText(
            rawInputText = raw,
            scripts = listOf(depthRestrictedThinkScript),
            assistant = null,
            scope = AssistantAffectScope.ASSISTANT,
            placement = RegexPlacement.AI_OUTPUT,
            depth = 0,
        )
        assertEquals("Answer.", atDepth0)

        // At depth 3 (inside [2, 5]), script applies, so <think> is preserved and styled
        val atDepth3 = computePureKotlinRegexedText(
            rawInputText = raw,
            scripts = listOf(depthRestrictedThinkScript),
            assistant = null,
            scope = AssistantAffectScope.ASSISTANT,
            placement = RegexPlacement.AI_OUTPUT,
            depth = 3,
        )
        assertTrue(atDepth3.contains("<details>secret</details>"))
    }

    @Test
    fun `applyPersistedStRegexToParts routes USER and SYSTEM roles and skips ephemeral scripts`() {
        val userScript = RegexScript(
            id = "u-persist",
            findRegex = "/hi/g",
            replaceString = "HELLO",
            placement = listOf(RegexPlacement.USER_INPUT),
        )
        val slashScript = RegexScript(
            id = "sys-persist",
            findRegex = "/narration/g",
            replaceString = "NARRATED",
            placement = listOf(RegexPlacement.SLASH_COMMAND),
        )
        val markdownOnlyScript = RegexScript(
            id = "md-only",
            findRegex = "/HELLO/g",
            replaceString = "SHOULD_NOT_PERSIST",
            placement = listOf(RegexPlacement.USER_INPUT),
            markdownOnly = true,
        )
        val scripts = listOf(userScript, slashScript, markdownOnlyScript)

        val userParts = applyPersistedStRegexToParts(
            parts = listOf(UIMessagePart.Text("hi there")),
            role = MessageRole.USER,
            scripts = scripts,
            isEdit = false,
        )
        assertEquals("HELLO there", (userParts[0] as UIMessagePart.Text).text)

        val sysParts = applyPersistedStRegexToParts(
            parts = listOf(UIMessagePart.Text("narration block")),
            role = MessageRole.SYSTEM,
            scripts = scripts,
            isEdit = false,
        )
        assertEquals("NARRATED block", (sysParts[0] as UIMessagePart.Text).text)
    }

    // -----------------------------------------------------------------------
    // REDTEAM12-1: RegexOutputTransformer 落盘不传 depth (depth=null)，对齐 ST script.js:5503,6481
    // -----------------------------------------------------------------------

    @Test
    fun `RegexOutputTransformer persisted pass applies minDepth non-ephemeral scripts and ignores history`() {
        val aiMinDepthScript = RegexScript(
            id = "ai-mindepth-1",
            findRegex = "/alpha/g",
            replaceString = "ALPHA",
            placement = listOf(RegexPlacement.AI_OUTPUT),
            minDepth = 1,
            markdownOnly = false,
            promptOnly = false,
        )
        val reasoningMinDepthScript = RegexScript(
            id = "reasoning-mindepth-1",
            findRegex = "/plan/g",
            replaceString = "PLAN",
            placement = listOf(RegexPlacement.REASONING),
            minDepth = 1,
            markdownOnly = false,
            promptOnly = false,
        )
        val ephemeralScript = RegexScript(
            id = "ephemeral-md",
            findRegex = "/ALPHA/g",
            replaceString = "SHOULD_NOT_PERSIST",
            placement = listOf(RegexPlacement.AI_OUTPUT),
            markdownOnly = true,
        )
        val historyAssistant = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("alpha old")),
        )
        val latestAssistant = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Reasoning("my plan"), UIMessagePart.Text("alpha new")),
        )

        val result = RegexOutputTransformer.applyGenerationFinishStRegex(
            messages = listOf(historyAssistant, latestAssistant),
            scripts = listOf(aiMinDepthScript, reasoningMinDepthScript, ephemeralScript),
        )

        // Earlier historical ASSISTANT message must remain untouched
        assertEquals("alpha old", (result[0].parts[0] as UIMessagePart.Text).text)
        // Latest ASSISTANT message MUST apply both AI_OUTPUT and REASONING scripts despite minDepth=1
        assertEquals("my PLAN", (result[1].parts[0] as UIMessagePart.Reasoning).reasoning)
        assertEquals("ALPHA new", (result[1].parts[1] as UIMessagePart.Text).text)
    }

    // -----------------------------------------------------------------------
    // REDTEAM12-2: 持久化正则宏替换支持完整变量/内置宏 ({{getvar}}/{{setvar}}) 及遗留尖括号宏归一化
    // -----------------------------------------------------------------------

    @Test
    fun `persisted USER_INPUT and edit regex evaluates getvar and setvar macros via MacroEngine`() {
        MacroDefinitions.registerAll()
        val env = MacroEnv(
            names = MacroEnv.Names(user = "Alice", char = "Bob"),
        )
        env.variables.local.set("keyword", "A+B")
        val macroSub: (String) -> String = { raw ->
            val normalized = normalizeLegacyAngleMacrosForSt(raw)
            if (normalized.contains("{{")) MacroEngine.evaluate(normalized, env) else raw
        }

        val script = RegexScript(
            id = "var-macro-regex",
            findRegex = "/({{getvar::keyword}})/g",
            replaceString = "{{setvar::last_action::$1}}[$1 by <USER>]",
            placement = listOf(RegexPlacement.USER_INPUT),
            runOnEdit = true,
            substituteRegex = SubstituteRegex.ESCAPED,
        )

        val editedParts = applyPersistedStRegexToParts(
            parts = listOf(UIMessagePart.Text("run A+B now")),
            role = MessageRole.USER,
            scripts = listOf(script),
            isEdit = true,
            depth = null,
            substitute = macroSub,
        )

        assertEquals("run [A+B by Alice] now", (editedParts[0] as UIMessagePart.Text).text)
        assertEquals("A+B", env.variables.local.get("last_action"))
    }

    @Test
    fun `normalizeLegacyAngleMacrosForSt rewrites legacy angle macros without altering plain text`() {
        assertEquals("plain text", normalizeLegacyAngleMacrosForSt("plain text"))
        assertEquals(
            "{{user}} met {{char}} and {{char}}",
            normalizeLegacyAngleMacrosForSt("<USER> met <char> and <Bot>"),
        )
    }

    @Test
    fun `substituteAndEscapeRegexMacros preserves escaped literal braces adjacent to macros`() {
        val script = RegexScript(
            id = "escaped-brace-macro",
            findRegex = "/\\{{{user}}\\}/g",
            replaceString = "BRACE_OK",
            placement = listOf(RegexPlacement.AI_OUTPUT),
            substituteRegex = SubstituteRegex.ESCAPED,
        )
        val sub: (String) -> String = { if (it == "{{user}}") "A+B" else it }
        assertEquals("hit BRACE_OK!", RegexScriptEngine.runRegexScript(script, "hit {A+B}!", sub))
        assertEquals("hit {AAB}!", RegexScriptEngine.runRegexScript(script, "hit {AAB}!", sub))
    }

    @Test
    fun `onGenerationFinish forwards conversationModeInjectionIds to RegexOutputTransformer`() = kotlinx.coroutines.runBlocking {
        val modeId = kotlin.uuid.Uuid.random()
        val presetJson = """
            {
              "ConvPreset": {
                "extensions": {
                  "regex_scripts": [
                    {
                      "id": "conv-mode-ai-out",
                      "scriptName": "ConvModePersisted",
                      "findRegex": "/SECRET_TOKEN/g",
                      "replaceString": "[REDACTED]",
                      "placement": [2],
                      "disabled": false,
                      "markdownOnly": false,
                      "promptOnly": false
                    }
                  ]
                }
              }
            }
        """.trimIndent()
        val settings = me.rerere.rikkahub.data.datastore.Settings(
            modeInjections = listOf(
                me.rerere.rikkahub.data.model.PromptInjection.ModeInjection(
                    id = modeId,
                    name = "ConvScopedPreset",
                    presetGroup = "ConvPreset",
                )
            ),
            tavernPresets = presetJson,
        )
        val assistant = Assistant(name = "Bot")
        val model = me.rerere.ai.provider.Model()
        val unsafeField = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = unsafeField.get(null) as sun.misc.Unsafe
        val stubAndroidContext = unsafe.allocateInstance(android.content.ContextWrapper::class.java) as android.content.Context

        val msgs = listOf(
            UIMessage.user("hello"),
            UIMessage.assistant("reply SECRET_TOKEN done"),
        )
        // 未传 conversationModeInjectionIds 时，会话级预设正则不生效
        val withoutConvMode = msgs.onGenerationFinish(
            transformers = listOf(RegexOutputTransformer),
            context = stubAndroidContext,
            model = model,
            assistant = assistant,
            settings = settings,
        )
        assertEquals(
            "reply SECRET_TOKEN done",
            (withoutConvMode.last().parts.first() as UIMessagePart.Text).text,
        )

        // 传入 conversationModeInjectionIds 时，生产入口 List<UIMessage>.onGenerationFinish 必须透传并触发 RegexOutputTransformer
        val withConvMode = msgs.onGenerationFinish(
            transformers = listOf(RegexOutputTransformer),
            context = stubAndroidContext,
            model = model,
            assistant = assistant,
            settings = settings,
            conversationModeInjectionIds = setOf(modeId),
        )
        assertEquals(
            "reply [REDACTED] done",
            (withConvMode.last().parts.first() as UIMessagePart.Text).text,
        )
    }
}
