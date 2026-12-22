package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.ui.components.message.ChatPerfPolicies
import me.rerere.rikkahub.ui.components.message.StRegexTextCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingMemoryGuardTest {

    @Test
    fun streamChunkHandler_handlesManyDeltasAccuratelyWithStringBuilder() {
        val handler = StreamChunkHandler()
        var messages = listOf(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("hi"))))
        messages = handler.handle(messages, StreamChunk.TextStart("t1"))
        val expected = StringBuilder()
        for (i in 0 until 1500) {
            val piece = "chunk-$i-"
            expected.append(piece)
            messages = handler.handle(messages, StreamChunk.TextDelta("t1", piece))
        }
        messages = handler.handle(messages, StreamChunk.TextEnd("t1"))

        val text = (messages.last().parts.single() as UIMessagePart.Text).text
        assertEquals(expected.toString(), text)
    }

    @Test
    fun streamDeltaBatcher_coalescesConsecutiveTextAndReasoningDeltasInOrder() {
        val batcher = StreamDeltaBatcher(flushIntervalMs = 50L)
        val emitted = mutableListOf<StreamChunk>()
        var now = 1000L

        batcher.offer(StreamChunk.TextStart("t1"), now) { emitted.add(it) }
        batcher.offer(StreamChunk.TextDelta("t1", "Hello "), now + 5) { emitted.add(it) }
        batcher.offer(StreamChunk.TextDelta("t1", "world"), now + 10) { emitted.add(it) }
        batcher.offer(StreamChunk.TextDelta("t1", "!"), now + 20) { emitted.add(it) }
        // Within 50ms window, deltas stay buffered
        assertEquals(1, emitted.size)
        assertTrue(emitted[0] is StreamChunk.TextStart)

        // Past 50ms window -> flushes as a single coalesced TextDelta
        batcher.offer(StreamChunk.TextDelta("t1", " Next"), now + 60) { emitted.add(it) }
        assertEquals(2, emitted.size)
        assertEquals("Hello world! Next", (emitted[1] as StreamChunk.TextDelta).text)

        // Non-delta chunk flushes any pending delta first to preserve strict ordering
        batcher.offer(StreamChunk.TextDelta("t1", " tail"), now + 65) { emitted.add(it) }
        batcher.offer(StreamChunk.TextEnd("t1"), now + 70) { emitted.add(it) }
        assertEquals(4, emitted.size)
        assertEquals(" tail", (emitted[2] as StreamChunk.TextDelta).text)
        assertTrue(emitted[3] is StreamChunk.TextEnd)
    }

    @Test
    fun stRegexTextCache_enforcesTotalCharBudgetToPreventStreamingOom() {
        StRegexTextCache.clear()
        val bigRaw = "A".repeat(250_000)
        val bigRendered = "B".repeat(250_000)
        // Inserting 12 x 500K chars = 6M chars (~12MB UTF-16) must stay bounded under budget
        for (i in 0 until 12) {
            val raw = "$i:$bigRaw"
            val rendered = "$i:$bigRendered"
            val key = StRegexTextCache.keyOf(
                text = raw,
                scripts = emptyList(),
                assistant = null,
                scope = AssistantAffectScope.ASSISTANT,
                placement = 2,
            )
            StRegexTextCache.put(key, raw, rendered)
        }
        assertTrue(
            "StRegexTextCache total chars must stay within budget, got=${StRegexTextCache.currentTotalChars()}",
            StRegexTextCache.currentTotalChars() <= StRegexTextCache.MAX_TOTAL_CHARS,
        )
        StRegexTextCache.clear()
    }

    @Test
    fun chatPerfPolicies_disablesSyncRegexWhileStreaming() {
        assertFalse(ChatPerfPolicies.shouldRunRegexSync(textLength = 500, needsWebViewFormatter = false, loading = true))
        assertTrue(ChatPerfPolicies.shouldRunRegexSync(textLength = 500, needsWebViewFormatter = false, loading = false))
    }

    @Test
    fun chatMessage_buffersAssistantStreamingAndCapsPreviewLength() {
        assertFalse(me.rerere.rikkahub.ui.components.message.shouldTreatMessageAsLoading(MessageRole.USER, loading = true))
        assertFalse(me.rerere.rikkahub.ui.components.message.shouldTreatMessageAsLoading(MessageRole.USER, loading = false))
        assertTrue(me.rerere.rikkahub.ui.components.message.shouldTreatMessageAsLoading(MessageRole.ASSISTANT, loading = true))
        assertFalse(me.rerere.rikkahub.ui.components.message.shouldTreatMessageAsLoading(MessageRole.ASSISTANT, loading = false))
        assertTrue(me.rerere.rikkahub.ui.components.message.shouldBufferAssistantStreaming(MessageRole.ASSISTANT, loading = true))
        assertFalse(me.rerere.rikkahub.ui.components.message.shouldBufferAssistantStreaming(MessageRole.ASSISTANT, loading = false))
        assertFalse(me.rerere.rikkahub.ui.components.message.shouldBufferAssistantStreaming(MessageRole.USER, loading = true))

        val huge = "X".repeat(10_000) + "TAIL_END"
        val preview = me.rerere.rikkahub.ui.components.message.formatStreamingBufferPreview(huge, maxPreviewChars = 4000)
        assertTrue(preview.endsWith("TAIL_END"))
        assertTrue(preview.length < 4100)
    }

    @Test
    fun messageHtmlBlock_defaultsToGpuSafeHeightCapToPreventFlicker() {
        val (displayDp, cappedScrollable) = me.rerere.rikkahub.ui.components.message.computePanelHeightConstraint(
            rawContentHeightDp = 4200,
            density = 3.0f,
        )
        assertTrue("单个超长面板应受 GPU 安全高度保护防屏闪，got=$displayDp", displayDp <= 1600)
        assertTrue(cappedScrollable)
    }
}
