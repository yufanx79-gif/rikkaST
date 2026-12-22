package me.rerere.rikkahub.data.st

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import android.content.ContextWrapper
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.transformers.EjsInputTransformer
import me.rerere.rikkahub.data.ai.transformers.TransformerContext
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.st.runtime.StChatCompletionSettings
import me.rerere.rikkahub.data.st.runtime.TavernRuntimeManager
import me.rerere.rikkahub.data.st.script.StSlashParser
import me.rerere.rikkahub.ui.components.message.HtmlPanelTierClassifier
import me.rerere.rikkahub.ui.components.message.PanelClass
import me.rerere.rikkahub.ui.components.message.PanelRenderTier
import me.rerere.rikkahub.ui.components.message.classifyPanelStatic
import me.rerere.rikkahub.ui.components.message.shouldInvokeWebViewMessageFormatter
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behavioral regression tests for M5 plugin compatibility fixes across
 * ST-Prompt-Template, LittleWhiteBox, JS-Slash-Runner, ST-iPhonie,
 * st-memory-enhancement, and Ny-Gemini-1.4.5 interactive HTML panels.
 */
class M5PluginCompatibilityTest {

    @After
    fun tearDown() {
        TavernRuntimeManager.stPromptTemplateLoaded = false
        TavernRuntimeManager.updateMessageFormatterHooksState(false)
        TavernRuntimeManager.customMessageFormatterEvaluator = null
    }

    @Test
    fun nyGeminiOptionPanelsClassifyAsFullAndSend() {
        val sendasPanel = """
            <!DOCTYPE html>
            <html><body>
            <button onclick="handleClick(this)"><span>1</span><span>走出去</span></button>
            <script>
            const runSTCommand = async (command) => {
                if (typeof STscript === 'function') { return await STscript(command); }
            };
            async function handleClick(btn) {
                await runSTCommand(`/sendas name=Ny规则定下的走向 compact=true 走出去`);
                setTimeout(async () => { await runSTCommand('/trigger'); }, 500);
            }
            </script>
            </body></html>
        """.trimIndent()

        val setinputPanel = """
            <!DOCTYPE html>
            <html><body>
            <button onclick="handleClick(this)"><span>1</span><span>询问细节</span></button>
            <script>
            const runSTCommand = async (command) => {
                if (typeof STscript === 'function') { return await STscript(command); }
            };
            async function handleClick(btn) {
                await runSTCommand(`/setinput 询问细节`);
            }
            </script>
            </body></html>
        """.trimIndent()

        assertEquals(PanelRenderTier.PANEL_FULL, HtmlPanelTierClassifier.classify(sendasPanel))
        assertEquals(PanelClass.SEND, classifyPanelStatic(sendasPanel))
        assertEquals(PanelRenderTier.PANEL_FULL, HtmlPanelTierClassifier.classify(setinputPanel))
        assertEquals(PanelClass.SEND, classifyPanelStatic(setinputPanel))

        val lwbExternal = """<div><script>loadExternalPage('demo.html'); updateTemplateVariables({a:1});</script></div>"""
        assertEquals(PanelRenderTier.PANEL_FULL, HtmlPanelTierClassifier.classify(lwbExternal))
    }

    @Test
    fun messageFormatterTriggerIncludesImgAndAmbienceTags() {
        TavernRuntimeManager.updateMessageFormatterHooksState(true)
        assertTrue(shouldInvokeWebViewMessageFormatter("场景描写 <img prompt=\"sunset\"> 结束"))
        assertTrue(shouldInvokeWebViewMessageFormatter("背景音 <ambience>rain</ambience>"))
        assertFalse(shouldInvokeWebViewMessageFormatter("普通纯文本对话，没有任何媒体标签。"))
        TavernRuntimeManager.updateMessageFormatterHooksState(false)
        assertFalse(shouldInvokeWebViewMessageFormatter("<img prompt=\"sunset\">"))
    }

    @Test
    fun stPromptTemplateGateAndEjsInputTransformerYield() = runBlocking {
        val enabledJson = """{"EjsTemplate":{"enabled":true,"generate_enabled":true}}"""
        val disabledJson = """{"EjsTemplate":{"enabled":false,"generate_enabled":true}}"""
        val genDisabledJson = """{"EjsTemplate":{"enabled":true,"generate_enabled":false}}"""

        TavernRuntimeManager.stPromptTemplateLoaded = false
        assertFalse(TavernRuntimeManager.isStPromptTemplateHandlingGenerate(enabledJson))

        TavernRuntimeManager.stPromptTemplateLoaded = true
        assertTrue(TavernRuntimeManager.isStPromptTemplateHandlingGenerate(enabledJson))
        assertFalse(TavernRuntimeManager.isStPromptTemplateHandlingGenerate(disabledJson))
        assertFalse(TavernRuntimeManager.isStPromptTemplateHandlingGenerate(genDisabledJson))

        val msg = UIMessage.user("hello <%= 1 + 1 %>")
        val ctx = TransformerContext(
            context = ContextWrapper(null),
            model = Model(modelId = "helium"),
            assistant = Assistant(),
            settings = Settings(tavernEjsRendering = true, tavernExtensionSettings = enabledJson),
        )
        val out = EjsInputTransformer.transform(ctx, listOf(msg))
        assertEquals("hello <%= 1 + 1 %>", (out.first().parts.first() as UIMessagePart.Text).text)
    }

    @Test
    fun slashParserPreservesEjsLogicalOrAndAssignment() {
        val script = "/ejs <% if (a || b) { x=1 } %> | /echo done"
        val parts = StSlashParser.parseParts(script)
        assertEquals(2, parts.size)
        assertEquals("ejs", parts[0].command)
        assertEquals("<% if (a || b) { x=1 } %>", parts[0].args)
        assertFalse(parts[0].noPipeInject)

        val (named, rest) = StSlashParser.extractNamedArgs(parts[0].args)
        assertTrue("Assignment inside EJS block must not be parsed as named arg", named.isEmpty())
        assertEquals("<% if (a || b) { x=1 } %>", rest)

        assertEquals("echo", parts[1].command)
        assertEquals("done", parts[1].args)
    }

    @Test
    fun slashParserHandlesQuotedAndClosureAlongsideEjs() {
        val script = "/ejs <% const s = 'a|b'; flag=2 %> || /echo ok=1"
        val parts = StSlashParser.parseParts(script)
        assertEquals(2, parts.size)
        assertEquals("ejs", parts[0].command)
        assertEquals("<% const s = 'a|b'; flag=2 %>", parts[0].args)
        assertTrue(parts[1].noPipeInject)
        assertEquals("echo", parts[1].command)
        val (named, _) = StSlashParser.extractNamedArgs(parts[1].args)
        assertEquals("1", named["ok"])
    }

    @Test
    fun stChatCompletionSettingsPreservesFullExtensionsObject() {
        val ext = buildJsonObject {
            put("SPreset", buildJsonObject { put("enabled", true) })
            put("regex_scripts", buildJsonArray {
                add(buildJsonObject { put("id", "rx-1"); put("scriptName", "demo") })
            })
            put("custom_plugin_flag", "keep-me")
        }
        val raw = StChatCompletionSettings.buildJson(
            settings = Settings(),
            presetName = "Ny-1.4.5",
            presetExtensions = ext,
        )
        val parsed = Json.parseToJsonElement(raw).jsonObject
        val outExt = parsed["extensions"]?.jsonObject
        assertNotNull(outExt)
        assertEquals("true", outExt!!["SPreset"]!!.jsonObject["enabled"]!!.jsonPrimitive.content)
        assertEquals("rx-1", outExt["regex_scripts"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals("keep-me", outExt["custom_plugin_flag"]!!.jsonPrimitive.content)
    }

    @Test
    fun partialAndDuplicateOriginIdxProtectRealUserMessage() {
        val imagePart = UIMessagePart.Image(url = "file://photo.png")
        val baseAssistant = UIMessage.assistant("hello")
        val baseUser = UIMessage(
            role = me.rerere.ai.core.MessageRole.USER,
            parts = listOf(UIMessagePart.Text("original"), imagePart),
        )
        val base = listOf(baseAssistant, baseUser)

        // Extension drops _rikkaOriginIdx on rewritten user message while keeping it on assistant
        val partialJson = """[
            {"role":"assistant","content":"hello","_rikkaOriginIdx":0},
            {"role":"user","content":"edited"}
        ]"""
        val partialRes = me.rerere.rikkahub.data.st.runtime.parseStGenerationHookResult(partialJson, base)
        assertNotNull(partialRes)
        assertEquals(2, partialRes!!.messages.size)
        assertEquals(baseUser.id, partialRes.messages[1].id)
        assertFalse(partialRes.messages[1].isSynthetic)
        assertTrue(partialRes.messages[1].parts.any { it is UIMessagePart.Image })

        // Duplicate _rikkaOriginIdx must only consume origin once
        val dupJson = """[
            {"role":"assistant","content":"hello","_rikkaOriginIdx":0},
            {"role":"user","content":"first","_rikkaOriginIdx":1},
            {"role":"user","content":"cloned","_rikkaOriginIdx":1}
        ]"""
        val dupRes = me.rerere.rikkahub.data.st.runtime.parseStGenerationHookResult(dupJson, base)
        assertNotNull(dupRes)
        assertEquals(baseUser.id, dupRes!!.messages[1].id)
        assertTrue(dupRes.messages[2].id != baseUser.id)
        assertTrue(dupRes.messages[2].isSynthetic)

        // Disappeared latest real USER message must be re-inserted by send-guard
        val pre = me.rerere.rikkahub.data.ai.snapshotRealUserTexts(listOf(baseUser))
        val restored = me.rerere.rikkahub.data.ai.protectRealUserMessagesAfterStage(
            stage = "test",
            preSnapshot = pre,
            postMessages = listOf(baseAssistant, UIMessage.system("tail").copy(isSynthetic = true)),
        )
        val recovered = restored.firstOrNull { it.id == baseUser.id }
        assertNotNull(recovered)
        assertEquals("original", recovered!!.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text })
    }

    @Test
    fun mergeConsecutivePreservesRealUserIdentity() {
        val synth = UIMessage.user("preset block").copy(isSynthetic = true)
        val real = UIMessage.user("real question")
        val merged = me.rerere.rikkahub.data.ai.applyPromptPostProcessing(listOf(synth, real), "merge", "\n\n")
        assertEquals(1, merged.size)
        assertEquals(real.id, merged[0].id)
        assertFalse(merged[0].isSynthetic)
        assertTrue(merged[0].toText().contains("real question"))
    }

    @Test
    fun slashParserHandlesQuotedAndComplexEjsEdges() {
        val quotedPipe = StSlashParser.parseParts("""/echo "a<%b" | /send hi""")
        assertEquals(2, quotedPipe.size)
        assertEquals("echo", quotedPipe[0].command)
        assertEquals("send", quotedPipe[1].command)

        val ejsStringPipe = StSlashParser.parseParts("""/ejs <% const s = "%>|"; %> | /send ok""")
        assertEquals(2, ejsStringPipe.size)
        assertEquals("""<% const s = "%>|"; %>""", ejsStringPipe[0].args)
        assertEquals("send", ejsStringPipe[1].command)

        val (named1, rest1) = StSlashParser.extractNamedArgs("""text=<% var x=1; return x; %> <% const s = "%>"; y=2 %>""")
        assertEquals("""<% var x=1; return x; %>""", named1["text"])
        assertFalse("x must not leak from EJS", named1.containsKey("x"))
        assertFalse("y must not leak after %> inside JS string", named1.containsKey("y"))
        assertEquals("""<% const s = "%>"; y=2 %>""", rest1)

        val (named2, _) = StSlashParser.extractNamedArgs("""msg="<% return "hi"; %>"""")
        assertEquals("""<% return "hi"; %>""", named2["msg"])

        val unclosed = StSlashParser.parseParts("""/echo a<%b | /send hi""")
        assertEquals(2, unclosed.size)
        assertEquals("send", unclosed[1].command)
    }

    @Test
    fun panelAndFormatterClassifiersAvoidFalsePositives() {
        assertEquals(PanelClass.STATIC, classifyPanelStatic("""<a href="https://example.com/trigger/123">link</a>""".replace("<a ", "<span>").replace("</a>", "</span>")))
        assertTrue(classifyPanelStatic("""<div>See https://example.com/trigger/123 and press/setinput</div>""") != PanelClass.SEND)
        assertEquals(PanelRenderTier.STATIC_NATIVE, HtmlPanelTierClassifier.classify("""<p>I use SillyTavern and STscript with mvu</p>"""))

        TavernRuntimeManager.updateMessageFormatterHooksState(true)
        assertFalse(shouldInvokeWebViewMessageFormatter("plain <imgfoo> tag"))
        assertFalse(shouldInvokeWebViewMessageFormatter("plain <ambiencex> tag"))
        assertTrue(shouldInvokeWebViewMessageFormatter("""<img prompt="cat">"""))
        assertTrue(shouldInvokeWebViewMessageFormatter("""<ambience>rain</ambience>"""))
    }

    @Test
    fun stPromptTemplateGateTreatsZeroAndCorruptJsonAsNotHandling() {
        TavernRuntimeManager.stPromptTemplateLoaded = true
        assertFalse(TavernRuntimeManager.isStPromptTemplateHandlingGenerate("""{"EjsTemplate":{"enabled":0,"generate_enabled":true}}"""))
        assertFalse(TavernRuntimeManager.isStPromptTemplateHandlingGenerate("""{"EjsTemplate":{"enabled":true,"generate_enabled":"0"}}"""))
        assertFalse(TavernRuntimeManager.isStPromptTemplateHandlingGenerate("{corrupt json"))
        assertTrue(TavernRuntimeManager.isStPromptTemplateHandlingGenerate("""{"EjsTemplate":{"enabled":true,"generate_enabled":true}}"""))
    }

    @Test
    fun mergeRegexScriptsTrimsPresetGroupForDedup() {
        val snap = me.rerere.rikkahub.data.st.regex.RegexScript(
            id = "rx-1",
            scriptName = "s1",
            findRegex = "a",
            replaceString = "b",
            trimStrings = emptyList(),
            placement = listOf(me.rerere.rikkahub.data.st.regex.RegexPlacement.AI_OUTPUT),
            disabled = false,
            markdownOnly = true,
            promptOnly = false,
            runOnEdit = false,
            substituteRegex = 0,
            minDepth = null,
            maxDepth = null,
            sourcePresetGroup = " Ny-1.4.5 ",
        )
        val raw = snap.copy(sourcePresetGroup = "Ny-1.4.5")
        val merged = me.rerere.rikkahub.data.st.regex.mergeRegexScripts(
            global = listOf(snap),
            card = null,
            preset = listOf(raw),
            activeGroups = setOf("Ny-1.4.5"),
        )
        assertEquals(1, merged.size)
    }
}
