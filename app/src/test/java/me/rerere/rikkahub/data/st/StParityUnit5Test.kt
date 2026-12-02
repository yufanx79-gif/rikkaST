package me.rerere.rikkahub.data.st

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.applyPromptPostProcessing
import me.rerere.rikkahub.data.ai.transformers.computeRealChatDepthMap
import me.rerere.rikkahub.data.st.macro.MacroDefinitions
import me.rerere.rikkahub.data.st.macro.MacroEngine
import me.rerere.rikkahub.data.st.macro.MacroEnv
import me.rerere.rikkahub.data.st.macro.MacroVarKeyOps
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StParityUnit5Test {

    @Test
    fun postProcessingSingleMergesAllMessagesIntoOneUserMessage() {
        val msgs = listOf(
            UIMessage.system("SYS"),
            UIMessage.user("Hello"),
            UIMessage.assistant("Hi there"),
        )
        val out = applyPromptPostProcessing(msgs, mode = "single")
        assertEquals(1, out.size)
        assertEquals(MessageRole.USER, out.single().role)
        val text = out.single().toText()
        assertTrue(text.contains("SYS"))
        assertTrue(text.contains("Hello"))
        assertTrue(text.contains("Hi there"))
    }

    @Test
    fun postProcessingStrictInsertsPlaceholderUserBeforeLeadingAssistant() {
        val msgs = listOf(
            UIMessage.system("SYS"),
            UIMessage.assistant("Greeting from char"),
        )
        val out = applyPromptPostProcessing(msgs, mode = "strict")
        assertEquals(3, out.size)
        assertEquals(MessageRole.SYSTEM, out[0].role)
        assertEquals(MessageRole.USER, out[1].role)
        assertEquals(MessageRole.ASSISTANT, out[2].role)
    }

    @Test
    fun postProcessingSemiRunsSecondMergePassAfterSystemToUserConversion() {
        val msgs = listOf(
            UIMessage.system("SYS_FIRST"),
            UIMessage.user("U1"),
            UIMessage.system("SYS_INJECT"),
            UIMessage.user("U2"),
        )
        val out = applyPromptPostProcessing(msgs, mode = "semi")
        assertEquals(2, out.size)
        assertEquals(MessageRole.SYSTEM, out[0].role)
        assertEquals(MessageRole.USER, out[1].role)
        val mergedUser = out[1].toText()
        assertTrue(mergedUser.contains("U1"))
        assertTrue(mergedUser.contains("SYS_INJECT"))
        assertTrue(mergedUser.contains("U2"))
    }

    @Test
    fun postProcessingInlinesMessageNamesAndMergesAdjacentSameRole() {
        val msgs = listOf(
            UIMessage.user("First").copy(name = "Alice"),
            UIMessage.user("Second").copy(name = "Bob"),
        )
        val out = applyPromptPostProcessing(msgs, mode = "merge")
        assertEquals(1, out.size)
        assertEquals(MessageRole.USER, out.single().role)
        assertTrue(out.single().toText().contains("Alice: First"))
        assertTrue(out.single().toText().contains("Bob: Second"))
    }

    @Test
    fun realChatDepthMapIgnoresTrailingInjectedAndSystemMessages() {
        val msgs = listOf(
            UIMessage.system("MAIN"),
            UIMessage.user("Older user msg"),
            UIMessage.assistant("Latest assistant msg"),
            UIMessage.system("Jailbreak at bottom"),
        )
        val depthMap = computeRealChatDepthMap(msgs)
        assertEquals("最新真实消息 depth 必须为 0，不受尾部系统注入偏移", 0, depthMap[2])
        assertEquals("上一条真实消息 depth 必须为 1", 1, depthMap[1])
        assertEquals(null, depthMap[0])
        assertEquals(null, depthMap[3])
    }

    @Test
    fun macroVarKeyOpsAutoExpandsArrayWhenIndexExceedsSize() {
        val out = MacroVarKeyOps.setAtKey("""["a"]""", "3", "d")
        assertEquals("""["a",null,null,"d"]""", out)
    }

    @Test
    fun macroEngineHandlesEscapedBackslashBeforeMacro() {
        MacroDefinitions.registerAll()
        val env = MacroEnv(names = MacroEnv.Names(user = "Alice", char = "Bob"))
        val res = MacroEngine.evaluate("""path\\{{user}}""", env)
        assertEquals("""path\\Alice""", res)
    }
}
