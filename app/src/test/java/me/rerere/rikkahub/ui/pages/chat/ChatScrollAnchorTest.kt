package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.datastore.ChatScrollMode
import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatScrollAnchorTest {
    @Test
    fun `default chatScrollMode is FOLLOW_REPLY and preserves enableAutoScroll`() {
        val setting = DisplaySetting()
        assertEquals(ChatScrollMode.FOLLOW_REPLY, setting.chatScrollMode)
        assertTrue(setting.enableAutoScroll)

        val encoded = JsonInstant.encodeToString(setting.copy(chatScrollMode = ChatScrollMode.PIN_MESSAGE))
        assertTrue(encoded.contains("\"pin_message\""))
        val decoded = JsonInstant.decodeFromString<DisplaySetting>(encoded)
        assertEquals(ChatScrollMode.PIN_MESSAGE, decoded.chatScrollMode)
    }

    @Test
    fun `followReply anchor is completely inert`() {
        val anchor = ChatScrollAnchorState(followReply = true)
        val user1 = UIMessage.user("u1").toMessageNode()
        val user2 = UIMessage.user("u2").toMessageNode()

        anchor.anchorNextUserMessage(listOf(user1))
        anchor.onMessagesChanged(listOf(user1, user2))
        anchor.anchorTurnOf(listOf(user1, user2), user2.currentMessage.id)

        assertNull(anchor.nodeId)
        assertEquals(0, anchor.scrollRequest)
        assertTrue(anchor.allowsImeScroll(delta = -100))
        assertTrue(anchor.allowsImeScroll(delta = 100))
    }

    @Test
    fun `pin mode anchors new user message, ignores checkpoints, and resolves turn on regenerate`() {
        val anchor = ChatScrollAnchorState(followReply = false)
        val user1 = UIMessage.user("u1").toMessageNode()
        val assistant1 = UIMessage.assistant("a1").toMessageNode()
        val checkpoint = UIMessage.user("summary").copy(isContextCheckpoint = true).toMessageNode()

        anchor.anchorNextUserMessage(listOf(user1, assistant1))
        anchor.onMessagesChanged(listOf(user1, assistant1, checkpoint))
        assertNull(anchor.nodeId)

        val user2 = UIMessage.user("u2").toMessageNode()
        anchor.onMessagesChanged(listOf(user1, assistant1, checkpoint, user2))
        assertEquals(user2.id, anchor.nodeId)
        assertEquals(1, anchor.scrollRequest)
        assertFalse(anchor.allowsImeScroll(delta = 20))

        anchor.scrollPending = false
        anchor.pinned = true
        assertFalse(anchor.allowsImeScroll(delta = -20))
        assertTrue(anchor.allowsImeScroll(delta = 20))

        anchor.anchorTurnOf(listOf(user1, assistant1, user2), assistant1.currentMessage.id)
        assertEquals(user1.id, anchor.nodeId)
        assertEquals(2, anchor.scrollRequest)
        assertEquals(0, anchor.anchorMessageHeight)
    }

    @Test
    fun `cancelPendingAnchor prevents pinning a later message after send failure`() {
        val anchor = ChatScrollAnchorState(followReply = false)
        val user1 = UIMessage.user("u1").toMessageNode()
        val user2 = UIMessage.user("u2").toMessageNode()

        anchor.anchorNextUserMessage(listOf(user1))
        anchor.cancelPendingAnchor()
        anchor.onMessagesChanged(listOf(user1, user2))

        assertNull(anchor.nodeId)
        assertEquals(0, anchor.scrollRequest)
    }

    @Test
    fun `computeAnchorOffset peeks only bottom portion for tall messages`() {
        assertEquals(0, computeAnchorOffset(messageHeight = 80, peekHeight = 120))
        assertEquals(0, computeAnchorOffset(messageHeight = 120, peekHeight = 120))
        assertEquals(180, computeAnchorOffset(messageHeight = 300, peekHeight = 120))
    }

    @Test
    fun `computeLastNodeMinHeight handles short, overflowing, offscreen, and unknown layouts`() {
        // viewport usable = 1000 - 100 - 100 = 800, anchorOffset = 50 => needed = 850
        // anchor at 0, last item starts at 120 size 200, bottom spacer ends at 340
        // otherHeight = 340 - 0 - 200 = 140 => minHeight = 710
        assertEquals(
            710,
            computeLastNodeMinHeight(
                viewportHeight = 1000,
                beforeContentPadding = 100,
                afterContentPadding = 100,
                anchorIndex = 2,
                lastVisibleIndex = 4,
                anchorItemOffset = 0,
                lastItemOffset = 120,
                lastItemSize = 200,
                bottomItemEnd = 340,
                anchorOffset = 50,
            ),
        )
        // anchor below viewport -> reserve full needed height
        assertEquals(
            850,
            computeLastNodeMinHeight(
                viewportHeight = 1000,
                beforeContentPadding = 100,
                afterContentPadding = 100,
                anchorIndex = 5,
                lastVisibleIndex = 3,
                anchorItemOffset = null,
                lastItemOffset = null,
                lastItemSize = null,
                bottomItemEnd = null,
                anchorOffset = 50,
            ),
        )
        // anchor scrolled above viewport -> keep existing height (null)
        assertNull(
            computeLastNodeMinHeight(
                viewportHeight = 1000,
                beforeContentPadding = 100,
                afterContentPadding = 100,
                anchorIndex = 1,
                lastVisibleIndex = 3,
                anchorItemOffset = null,
                lastItemOffset = 100,
                lastItemSize = 100,
                bottomItemEnd = 210,
                anchorOffset = 50,
            ),
        )
        // content exceeds viewport -> 0
        assertEquals(
            0,
            computeLastNodeMinHeight(
                viewportHeight = 1000,
                beforeContentPadding = 100,
                afterContentPadding = 100,
                anchorIndex = 1,
                lastVisibleIndex = 2,
                anchorItemOffset = 0,
                lastItemOffset = 900,
                lastItemSize = 400,
                bottomItemEnd = 1320,
                anchorOffset = 0,
            ),
        )
    }
}
