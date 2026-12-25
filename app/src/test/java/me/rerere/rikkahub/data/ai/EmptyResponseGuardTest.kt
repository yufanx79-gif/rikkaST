package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Clock

class EmptyResponseGuardTest {

    @Test
    fun allowsNormalTextToolCallsAndImages() {
        val textMsg = listOf(UIMessage.user("hi"), UIMessage.assistant("hello"))
        assertNull(EmptyResponseGuard.diagnoseMessage(textMsg, finishReason = "STOP", rawChunks = 5))

        val toolMsg = listOf(
            UIMessage.user("draw"),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Tool(toolCallId = "t1", toolName = "gen", input = "{}")),
            ),
        )
        assertNull(EmptyResponseGuard.diagnoseMessage(toolMsg, finishReason = "tool_calls", rawChunks = 2))

        val serverToolMsg = listOf(
            UIMessage.user("search"),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.ServerTool(
                        toolCallId = "s1",
                        toolName = "web_search",
                        input = JsonPrimitive("q"),
                        status = ServerToolStatus.COMPLETED,
                    ),
                ),
            ),
        )
        assertNull(EmptyResponseGuard.diagnoseMessage(serverToolMsg, finishReason = "STOP", rawChunks = 2))

        val imageMsg = listOf(
            UIMessage.user("img"),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Image(url = "data:image/png;base64,AAAA")),
            ),
        )
        assertNull(EmptyResponseGuard.diagnoseMessage(imageMsg, finishReason = "STOP", rawChunks = 1))
    }

    @Test
    fun catchesSafetyBlockAndMaxTokensWithReasoningOnly() {
        val reasoningOnly = listOf(
            UIMessage.user("write"),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Reasoning("thinking...", createdAt = Clock.System.now(), finishedAt = Clock.System.now()),
                    UIMessagePart.Text("   "),
                ),
            ),
        )
        val safety = EmptyResponseGuard.diagnoseMessage(reasoningOnly, finishReason = "SAFETY", rawChunks = 4)
        assertNotNull(safety)
        assertTrue(safety!!.contains("SAFETY"))
        assertTrue(safety.contains("拦截") || safety.contains("拒绝"))

        val maxTokens = EmptyResponseGuard.diagnoseMessage(reasoningOnly, finishReason = "MAX_TOKENS", rawChunks = 12)
        assertNotNull(maxTokens)
        assertTrue(maxTokens!!.contains("MAX_TOKENS"))
        assertTrue(maxTokens.contains("上限"))

        val stopReasoningOnly = EmptyResponseGuard.diagnoseMessage(reasoningOnly, finishReason = "STOP", rawChunks = 8)
        assertNotNull(stopReasoningOnly)
        assertTrue(stopReasoningOnly!!.contains("仅返回思考内容"))
    }

    @Test
    fun catchesZeroChunkEmptyEvenWhenHistoryHasEarlierAssistantMessage() {
        val historyOnly = listOf(UIMessage.assistant("previous turn"), UIMessage.user("next turn"))
        val reason = EmptyResponseGuard.diagnoseMessage(
            messages = historyOnly,
            finishReason = null,
            rawChunks = 0,
            hasNewAssistantMessage = false,
        )
        assertNotNull(reason)
        assertTrue(reason!!.contains("rawChunks=0"))
    }
}
