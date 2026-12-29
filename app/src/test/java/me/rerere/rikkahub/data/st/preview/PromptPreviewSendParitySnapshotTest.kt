package me.rerere.rikkahub.data.st.preview

import kotlinx.coroutines.test.runTest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.transformers.transformMessages
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.InjectionPosition
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.PromptInjection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Golden parity snapshot tests between Message Structure Preview ([PromptPreviewAssembler])
 * and actual outgoing prompt assembly ([transformMessages] in PromptInjectionTransformer).
 *
 * Prevents preview-vs-send drift whenever sorting, tie-breaking, or drag-and-drop sync changes.
 */
class PromptPreviewSendParitySnapshotTest {

    private fun extractTexts(messages: List<UIMessage>): List<String> =
        messages.map { m -> m.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text } }

    private fun buildConversation(assistantId: Uuid, chat: List<UIMessage>): Conversation = Conversation(
        assistantId = assistantId,
        messageNodes = chat.map { MessageNode(messages = listOf(it), selectIndex = 0) },
    )

    private fun previewEmbeddedDepthKeys(snapshot: PromptPreviewSnapshot): List<String> =
        snapshot.blocks
            .filter { it.isInsideChatHistory && it.origin !is PromptSlotOrigin.ChatMessageAnchor }
            .map { it.plainBodyPreview }

    @Test
    fun `AT_DEPTH ModeInjection priority tie-break matches between preview and outgoing send (DESC)`() = runTest {
        val mLow = PromptInjection.ModeInjection(
            id = Uuid.random(),
            name = "LowMode",
            content = "MODE_LOW",
            enabled = true,
            position = InjectionPosition.AT_DEPTH,
            injectDepth = 1,
            injectionOrder = 100,
            priority = 10,
            role = MessageRole.SYSTEM,
        )
        val mHigh = PromptInjection.ModeInjection(
            id = Uuid.random(),
            name = "HighMode",
            content = "MODE_HIGH",
            enabled = true,
            position = InjectionPosition.AT_DEPTH,
            injectDepth = 1,
            injectionOrder = 100,
            priority = 50,
            role = MessageRole.SYSTEM,
        )
        val assistant = Assistant(
            name = "Char",
            systemPrompt = "SYS",
            modeInjectionIds = setOf(mLow.id, mHigh.id),
        )
        val settings = Settings(modeInjections = listOf(mLow, mHigh))
        val chat = listOf(UIMessage.user("U1"), UIMessage.assistant("A1"), UIMessage.user("U2"))

        val snapshot = PromptPreviewAssembler(context = null).buildSnapshot(
            settings = settings,
            assistant = assistant,
            conversation = buildConversation(assistant.id, chat.dropLast(1)),
            draftUserText = "U2",
        )
        val previewOrder = previewEmbeddedDepthKeys(snapshot)

        val outgoing = transformMessages(
            messages = listOf(UIMessage.system("SYS")) + chat,
            assistant = assistant,
            modeInjections = listOf(mLow, mHigh),
            lorebooks = emptyList(),
        )
        val mergedAtDepth = extractTexts(outgoing).first { it.contains("MODE_HIGH") && it.contains("MODE_LOW") }
        val outgoingLines = mergedAtDepth.lines().filter { it.startsWith("MODE_") }

        assertEquals(listOf("MODE_HIGH", "MODE_LOW"), outgoingLines)
        assertEquals(outgoingLines, previewOrder)
    }

    @Test
    fun `AT_DEPTH LorebookEntry priority tie-break matches ST world-info ASC between preview and send`() = runTest {
        val bookId = Uuid.random()
        val e50 = PromptInjection.RegexInjection(
            id = Uuid.random(),
            name = "Lore50",
            content = "LORE_50",
            enabled = true,
            position = InjectionPosition.AT_DEPTH,
            injectDepth = 1,
            priority = 50,
            role = MessageRole.SYSTEM,
            constantActive = true,
            ignoreBudget = true,
        )
        val e10 = PromptInjection.RegexInjection(
            id = Uuid.random(),
            name = "Lore10",
            content = "LORE_10",
            enabled = true,
            position = InjectionPosition.AT_DEPTH,
            injectDepth = 1,
            priority = 10,
            role = MessageRole.SYSTEM,
            constantActive = true,
            ignoreBudget = true,
        )
        val book = Lorebook(id = bookId, name = "TestBook", enabled = true, entries = listOf(e50, e10))
        val assistant = Assistant(name = "Char", systemPrompt = "SYS", lorebookIds = setOf(bookId))
        val settings = Settings(lorebooks = listOf(book))
        val chat = listOf(UIMessage.user("U1"), UIMessage.assistant("A1"), UIMessage.user("U2"))

        val snapshot = PromptPreviewAssembler(context = null).buildSnapshot(
            settings = settings,
            assistant = assistant,
            conversation = buildConversation(assistant.id, chat.dropLast(1)),
            draftUserText = "U2",
        )
        val previewOrder = previewEmbeddedDepthKeys(snapshot)

        val outgoing = transformMessages(
            messages = listOf(UIMessage.system("SYS")) + chat,
            assistant = assistant,
            modeInjections = emptyList(),
            lorebooks = listOf(book),
        )
        val mergedAtDepth = extractTexts(outgoing).first { it.contains("LORE_10") && it.contains("LORE_50") }
        val outgoingLines = mergedAtDepth.lines().filter { it.startsWith("LORE_") }

        // ST 1.19.0 world-info.js:88,5238: DESC sort + unshift => ASC final order
        assertEquals(listOf("LORE_10", "LORE_50"), outgoingLines)
        assertEquals(outgoingLines, previewOrder)
    }

    @Test
    fun `mixed AT_DEPTH depths, injectionOrders, roles, and drag-reorder sync match 1-to-1`() = runTest {
        val mEarly = PromptInjection.ModeInjection(
            id = Uuid.random(),
            name = "Early",
            content = "M_EARLY",
            enabled = true,
            position = InjectionPosition.AT_DEPTH,
            injectDepth = 1,
            injectionOrder = 200,
            priority = 10,
            role = MessageRole.USER,
        )
        val mLate = PromptInjection.ModeInjection(
            id = Uuid.random(),
            name = "Late",
            content = "M_LATE",
            enabled = true,
            position = InjectionPosition.AT_DEPTH,
            injectDepth = 1,
            injectionOrder = 50,
            priority = 10,
            role = MessageRole.SYSTEM,
        )
        val mDeep = PromptInjection.ModeInjection(
            id = Uuid.random(),
            name = "Deep2",
            content = "M_DEEP2",
            enabled = true,
            position = InjectionPosition.AT_DEPTH,
            injectDepth = 2,
            injectionOrder = 100,
            priority = 10,
            role = MessageRole.SYSTEM,
        )
        val assistant = Assistant(
            name = "Char",
            systemPrompt = "SYS",
            modeInjectionIds = setOf(mEarly.id, mLate.id, mDeep.id),
        )
        val initialSettings = Settings(modeInjections = listOf(mEarly, mLate, mDeep))
        val chat = listOf(UIMessage.user("U1"), UIMessage.assistant("A1"), UIMessage.user("U2"))

        // Before drag: depth=2 comes before depth=1; within depth=1, injectionOrder=200 (USER) before 50 (SYSTEM)
        val beforeSnap = PromptPreviewAssembler(context = null).buildSnapshot(
            settings = initialSettings,
            assistant = assistant,
            conversation = buildConversation(assistant.id, chat.dropLast(1)),
            draftUserText = "U2",
        )
        assertEquals(listOf("M_DEEP2", "M_EARLY", "M_LATE"), previewEmbeddedDepthKeys(beforeSnap))

        val beforeOut = extractTexts(
            transformMessages(
                messages = listOf(UIMessage.system("SYS")) + chat,
                assistant = assistant,
                modeInjections = initialSettings.modeInjections,
                lorebooks = emptyList(),
            )
        ).filter { it.startsWith("M_") }
        assertEquals(listOf("M_DEEP2", "M_EARLY", "M_LATE"), beforeOut)

        // Simulate user dragging M_LATE above M_EARLY inside the chat region (collapsed mode)
        val reordered = beforeSnap.blocks.toMutableList()
        val idxEarly = reordered.indexOfFirst { it.plainBodyPreview == "M_EARLY" }
        val idxLate = reordered.indexOfFirst { it.plainBodyPreview == "M_LATE" }
        assertTrue(idxEarly >= 0 && idxLate > idxEarly)
        val movedLate = reordered.removeAt(idxLate)
        reordered.add(idxEarly, movedLate)

        val plan = PromptOrderSyncWriter.computeSyncPlan(
            draftBlocks = reordered,
            dirtyKeys = setOf(movedLate.key),
            activePresetGroup = null,
        )
        val updatedModes = initialSettings.modeInjections.map { item ->
            val p = plan.modeUpdates[item.id] ?: return@map item
            item.copy(
                position = p.position,
                injectDepth = p.depth ?: item.injectDepth,
                priority = p.priority,
                injectionOrder = p.injectionOrder ?: item.injectionOrder,
                explicitOrder = p.explicitOrder ?: item.explicitOrder,
            )
        }
        val afterSnap = PromptPreviewAssembler(context = null).buildSnapshot(
            settings = initialSettings.copy(modeInjections = updatedModes),
            assistant = assistant,
            conversation = buildConversation(assistant.id, chat.dropLast(1)),
            draftUserText = "U2",
        )
        val afterOut = extractTexts(
            transformMessages(
                messages = listOf(UIMessage.system("SYS")) + chat,
                assistant = assistant,
                modeInjections = updatedModes,
                lorebooks = emptyList(),
            )
        ).filter { it.startsWith("M_") }

        assertEquals(listOf("M_DEEP2", "M_LATE", "M_EARLY"), previewEmbeddedDepthKeys(afterSnap))
        assertEquals(listOf("M_DEEP2", "M_LATE", "M_EARLY"), afterOut)
    }

    @Test
    fun `relative positions BEFORE_SYSTEM_PROMPT, AFTER_SYSTEM_PROMPT, and AFTER_DIALOG match between preview and send`() = runTest {
        val mBefore = PromptInjection.ModeInjection(
            id = Uuid.random(),
            name = "BeforeSys",
            content = "REL_BEFORE",
            enabled = true,
            position = InjectionPosition.BEFORE_SYSTEM_PROMPT,
            priority = 1,
            explicitOrder = 10,
        )
        val mAfter = PromptInjection.ModeInjection(
            id = Uuid.random(),
            name = "AfterSys",
            content = "REL_AFTER",
            enabled = true,
            position = InjectionPosition.AFTER_SYSTEM_PROMPT,
            priority = 1,
            explicitOrder = 20,
        )
        val mAfterDialog = PromptInjection.ModeInjection(
            id = Uuid.random(),
            name = "AfterDialog",
            content = "REL_TAIL",
            enabled = true,
            position = InjectionPosition.AFTER_DIALOG,
            priority = 1,
            explicitOrder = 30,
        )
        val assistant = Assistant(
            name = "Char",
            systemPrompt = "SYS_MAIN",
            modeInjectionIds = setOf(mBefore.id, mAfter.id, mAfterDialog.id),
        )
        val settings = Settings(modeInjections = listOf(mAfterDialog, mAfter, mBefore))
        val chat = listOf(UIMessage.user("U1"), UIMessage.assistant("A1"))

        val snap = PromptPreviewAssembler(context = null).buildSnapshot(
            settings = settings,
            assistant = assistant,
            conversation = buildConversation(assistant.id, chat),
        )
        val previewRel = snap.blocks.map { it.plainBodyPreview }
        val iBefore = previewRel.indexOf("REL_BEFORE")
        val iMain = snap.blocks.indexOfFirst { it.key == "marker_main" }
        val iAfter = previewRel.indexOf("REL_AFTER")
        val iChatFooter = snap.blocks.indexOfFirst { it.origin is PromptSlotOrigin.ChatRegionFooter }
        val iTail = previewRel.indexOf("REL_TAIL")
        assertTrue("Expected BEFORE < main < AFTER < footer < TAIL, got $iBefore, $iMain, $iAfter, $iChatFooter, $iTail",
            iBefore in 0 until iMain && iMain < iAfter && iAfter < iChatFooter && iChatFooter < iTail)

        val outgoingTexts = extractTexts(
            transformMessages(
                messages = listOf(UIMessage.system("SYS_MAIN")) + chat,
                assistant = assistant,
                modeInjections = settings.modeInjections,
                lorebooks = emptyList(),
            )
        )
        val sysText = outgoingTexts.first()
        assertTrue(sysText.indexOf("REL_BEFORE") in 0 until sysText.indexOf("SYS_MAIN"))
        assertTrue(sysText.indexOf("SYS_MAIN") < sysText.indexOf("REL_AFTER"))
        assertEquals("REL_TAIL", outgoingTexts.last())
    }

    @Test
    fun `BEFORE_CHARACTER and AFTER_CHARACTER interleave ModeInjection and LorebookEntry identically between preview and send`() = runTest {
        val mExplicit = PromptInjection.ModeInjection(
            id = Uuid.random(),
            name = "DraggedMode",
            content = "T_EXPLICIT",
            enabled = true,
            position = InjectionPosition.BEFORE_CHARACTER,
            priority = 999,
            explicitOrder = 1,
        )
        val mPreset10 = PromptInjection.ModeInjection(
            id = Uuid.random(),
            name = "Preset10",
            content = "T_PRESET_10",
            enabled = true,
            position = InjectionPosition.BEFORE_CHARACTER,
            priority = 10,
            presetGroup = "TestPreset",
        )
        val mPreset80 = PromptInjection.ModeInjection(
            id = Uuid.random(),
            name = "Preset80",
            content = "T_PRESET_80",
            enabled = true,
            position = InjectionPosition.BEFORE_CHARACTER,
            priority = 80,
            presetGroup = "TestPreset",
        )
        val mStandalone = PromptInjection.ModeInjection(
            id = Uuid.random(),
            name = "Standalone",
            content = "T_STANDALONE",
            enabled = true,
            position = InjectionPosition.BEFORE_CHARACTER,
            priority = 1,
            presetGroup = null,
        )
        val bookId = Uuid.random()
        val lore50 = PromptInjection.RegexInjection(
            id = Uuid.random(),
            name = "Lore50",
            content = "T_LORE_50",
            enabled = true,
            position = InjectionPosition.BEFORE_CHARACTER,
            priority = 50,
            constantActive = true,
            ignoreBudget = true,
        )
        val loreAfterSys = PromptInjection.RegexInjection(
            id = Uuid.random(),
            name = "AfterSysLore",
            content = "T_AFTER_SYS_LORE",
            enabled = true,
            position = InjectionPosition.AFTER_SYSTEM_PROMPT,
            priority = 5,
            constantActive = true,
            ignoreBudget = true,
        )
        val book = Lorebook(id = bookId, name = "ParityBook", enabled = true, entries = listOf(lore50, loreAfterSys))
        val modes = listOf(mStandalone, mPreset80, mExplicit, mPreset10)
        val assistant = Assistant(
            name = "Char",
            systemPrompt = "SYS_MAIN",
            modeInjectionIds = modes.map { it.id }.toSet(),
            lorebookIds = setOf(bookId),
        )
        val settings = Settings(modeInjections = modes, lorebooks = listOf(book))
        val chat = listOf(UIMessage.user("U1"))

        val snap = PromptPreviewAssembler(context = null).buildSnapshot(
            settings = settings,
            assistant = assistant,
            conversation = buildConversation(assistant.id, chat),
        )
        val previewBefore = snap.blocks
            .map { it.plainBodyPreview }
            .filter { it in setOf("T_EXPLICIT", "T_PRESET_10", "T_LORE_50", "T_PRESET_80", "T_STANDALONE") }

        val idxMain = snap.blocks.indexOfFirst { it.key == "marker_main" }
        val idxAfterSysLore = snap.blocks.indexOfFirst { it.plainBodyPreview == "T_AFTER_SYS_LORE" }
        val idxWib = snap.blocks.indexOfFirst { it.key == "marker_worldInfoBefore" }
        assertTrue(
            "AFTER_SYSTEM_PROMPT lore must appear after main and before worldInfoBefore, got main=$idxMain lore=$idxAfterSysLore wib=$idxWib",
            idxMain in 0 until idxAfterSysLore && idxAfterSysLore < idxWib,
        )

        val outgoingTexts = extractTexts(
            transformMessages(
                messages = listOf(UIMessage.system("SYS_MAIN")) + chat,
                assistant = assistant,
                modeInjections = modes,
                lorebooks = listOf(book),
            )
        )
        val sendBefore = outgoingTexts
            .flatMap { it.lines() }
            .filter { it in setOf("T_EXPLICIT", "T_PRESET_10", "T_LORE_50", "T_PRESET_80", "T_STANDALONE") }
        val expected = listOf("T_EXPLICIT", "T_PRESET_10", "T_LORE_50", "T_PRESET_80", "T_STANDALONE")

        assertEquals(expected, sendBefore)
        assertEquals(sendBefore, previewBefore)
        assertTrue(outgoingTexts.first().contains("T_AFTER_SYS_LORE"))
    }
}
