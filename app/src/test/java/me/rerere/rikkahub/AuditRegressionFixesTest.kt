package me.rerere.rikkahub

import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.GroupChat
import me.rerere.rikkahub.data.model.GroupGenerationMode
import me.rerere.rikkahub.data.st.regex.RegexPlacement
import me.rerere.rikkahub.data.st.regex.RegexScript
import me.rerere.rikkahub.data.model.TavernCharacterData
import me.rerere.rikkahub.data.st.regex.RegexScriptEngine
import me.rerere.rikkahub.data.st.runtime.TavernVariableStore
import me.rerere.rikkahub.data.st.runtime.WorldInfoTimedEffectsStore
import me.rerere.rikkahub.data.st.runtime.isPlausibleStModulePathPure
import me.rerere.rikkahub.data.sync.TavernBackupSupport
import me.rerere.rikkahub.ui.components.message.HtmlPanelTierClassifier
import me.rerere.rikkahub.ui.components.message.PanelRenderTier
import me.rerere.rikkahub.ui.pages.chat.buildGenerationSpeaker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.uuid.Uuid

class AuditRegressionFixesTest {

    @Test
    fun `non-ephemeral regex does not double-run during markdown or prompt passes`() {
        val script = RegexScript(
            id = "wrap-once",
            scriptName = "wrap-once",
            findRegex = "hello",
            replaceString = "[hello]",
            placement = listOf(RegexPlacement.AI_OUTPUT),
            markdownOnly = false,
            promptOnly = false,
        )
        // Normal persisted pass (isMarkdown=false, isPrompt=false) MUST apply
        assertEquals("[hello]", RegexScriptEngine.getRegexedString("hello", listOf(script), RegexPlacement.AI_OUTPUT, isMarkdown = false, isPrompt = false))
        // Ephemeral markdown render pass MUST NOT re-apply non-ephemeral script
        assertEquals("hello", RegexScriptEngine.getRegexedString("hello", listOf(script), RegexPlacement.AI_OUTPUT, isMarkdown = true, isPrompt = false))
        // Ephemeral prompt pass MUST NOT re-apply non-ephemeral script
        assertEquals("hello", RegexScriptEngine.getRegexedString("hello", listOf(script), RegexPlacement.AI_OUTPUT, isMarkdown = false, isPrompt = true))
    }

    @Test
    fun `webview snapshot file is excluded from TAVERN_DATA_FOLDERS backup traversal`() {
        assertTrue(TavernBackupSupport.shouldExcludeFromBackup("st_runtime/webview_storage_snapshot.json"))
        assertTrue(TavernBackupSupport.shouldExcludeFromBackup("st_runtime/webview_storage_snapshot.json.tmp.123"))
        assertFalse(TavernBackupSupport.shouldExcludeFromBackup("st_runtime/vars.json"))
    }

    @Test
    fun `isPlausibleStModulePathPure allows both js and mjs modules`() {
        assertTrue(isPlausibleStModulePathPure("lib/pdf.min.mjs"))
        assertTrue(isPlausibleStModulePathPure("scripts/events.js"))
        assertFalse(isPlausibleStModulePathPure("../etc/passwd.js"))
    }

    @Test
    fun `HtmlPanelTierClassifier routes DOMContentLoaded, ST events, embedded assets and external scripts to PANEL_FULL`() {
        assertEquals(
            PanelRenderTier.PANEL_FULL,
            HtmlPanelTierClassifier.classify("<div id='x'></div><script>document.addEventListener('DOMContentLoaded', () => {})</script>"),
        )
        assertEquals(
            PanelRenderTier.PANEL_FULL,
            HtmlPanelTierClassifier.classify("<div><script>eventSource.on('x', () => {})</script></div>"),
        )
        assertEquals(
            PanelRenderTier.PANEL_FULL,
            HtmlPanelTierClassifier.classify("<img src='embeded://hero.png'/>"),
        )
        assertEquals(
            PanelRenderTier.PANEL_FULL,
            HtmlPanelTierClassifier.classify("<div><script src='/lib/foo.js'></script></div>"),
        )
    }

    @Test
    fun `TavernVariableStore and WorldInfoTimedEffectsStore clone state on conversation fork`() {
        TavernVariableStore.clearForTest()
        val srcId = "conv-src-audit"
        val dstId = "conv-dst-audit"
        TavernVariableStore.mutateChat(srcId) { it["hp"] = JsonPrimitive(99) }
        TavernVariableStore.cloneChat(srcId, dstId)
        assertEquals("99", TavernVariableStore.macroGet(dstId, "hp"))

        val tmpDir = Files.createTempDirectory("wi-fork-test").toFile()
        try {
            val store = WorldInfoTimedEffectsStore(tmpDir)
            val entryId = Uuid.random()
            store.save("a:src", mapOf(entryId to 3), mapOf(entryId to 1), emptyMap())
            store.cloneScope("a:src", "a:dst")
            val (s, c, _) = store.load("a:dst")
            assertEquals(3, s[entryId])
            assertEquals(1, c[entryId])
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `group chat buildGenerationSpeaker aggregates member lorebookIds in APPEND mode`() {
        val lb1 = Uuid.random()
        val lb2 = Uuid.random()
        val m1 = Assistant(
            id = Uuid.random(),
            name = "Alice",
            lorebookIds = setOf(lb1),
            tavernData = TavernCharacterData(description = "{{char}} is Alice"),
        )
        val m2 = Assistant(
            id = Uuid.random(),
            name = "Bob",
            lorebookIds = setOf(lb2),
            tavernData = TavernCharacterData(description = "{{char}} is Bob"),
        )
        val gc = GroupChat(
            id = Uuid.random(),
            name = "Party",
            memberIds = listOf(m1.id, m2.id),
            generationMode = GroupGenerationMode.APPEND,
        )
        val merged = buildGenerationSpeaker(gc, listOf(m1, m2), m1)
        assertEquals(setOf(lb1, lb2), merged.lorebookIds)
    }
}
