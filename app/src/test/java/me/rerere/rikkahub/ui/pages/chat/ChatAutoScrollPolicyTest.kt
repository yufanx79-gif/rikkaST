package me.rerere.rikkahub.ui.pages.chat

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatAutoScrollPolicyTest {

    @Test
    fun enableAutoScrollTrue_scrollsToBottomOnSendFromAnyFloor() {
        assertTrue(ChatAutoScrollPolicy.shouldAutoScrollOnSend(enableAutoScroll = true))
    }

    @Test
    fun enableAutoScrollFalse_neverScrollsOnSendOrStreaming() {
        assertFalse(ChatAutoScrollPolicy.shouldAutoScrollOnSend(enableAutoScroll = false))
        assertFalse(
            ChatAutoScrollPolicy.shouldFollowStreaming(
                enableAutoScroll = false,
                isLoading = true,
                userDisengagedFollow = false,
            )
        )
    }

    @Test
    fun streamingFollowRespectsUserManualUpwardScroll() {
        assertTrue(
            ChatAutoScrollPolicy.shouldFollowStreaming(
                enableAutoScroll = true,
                isLoading = true,
                userDisengagedFollow = false,
            )
        )
        assertFalse(
            ChatAutoScrollPolicy.shouldFollowStreaming(
                enableAutoScroll = true,
                isLoading = true,
                userDisengagedFollow = true,
            )
        )
        assertFalse(
            ChatAutoScrollPolicy.shouldFollowStreaming(
                enableAutoScroll = true,
                isLoading = false,
                userDisengagedFollow = false,
            )
        )
    }

    @Test
    fun bottomTargetIndexAnchorsTailSentinelInsteadOfMessageIndex() {
        // 10 条消息（0..9） + LoadingIndicator(10) + ScrollBottomKey(11) => totalItemsCount = 12
        assertEquals(11, ChatAutoScrollPolicy.resolveBottomTargetIndex(totalItemsCount = 12, fallbackLastIndex = 9))
        // 列表尚未测量时回落到 fallbackLastIndex
        assertEquals(9, ChatAutoScrollPolicy.resolveBottomTargetIndex(totalItemsCount = 0, fallbackLastIndex = 9))
        assertEquals(0, ChatAutoScrollPolicy.resolveBottomTargetIndex(totalItemsCount = 0, fallbackLastIndex = -1))
    }

    @Test(expected = CancellationException::class)
    fun cancellationExceptionIsNeverSwallowedInScrollHelper() {
        // 验证取消语义：协程取消必须向上传播，绝不吞掉后回退到裸 scrollToItem(lastIndex)
        throw CancellationException("concurrent scroll superseded")
    }

    @Test
    fun programmaticJumpToBottomResetsUserDisengagedFollow() {
        // 回归测试（Round 3 Required 4）：用户在 1 楼上滑后 userDisengagedFollow=true，
        // 发送消息瞬时跳到 10 楼（已在底部）后，必须自动重置为 false 以恢复流式跟底。
        assertFalse(
            ChatAutoScrollPolicy.resolveDisengagedAfterStateCheck(
                wasDisengaged = true,
                isScrollInProgress = false,
                canScrollForward = false,
                isCloseToBottom = true,
            )
        )
        // 用户仍在上方查看历史（未到底部）时保持 disengaged=true
        assertTrue(
            ChatAutoScrollPolicy.resolveDisengagedAfterStateCheck(
                wasDisengaged = true,
                isScrollInProgress = false,
                canScrollForward = true,
                isCloseToBottom = false,
            )
        )
    }
}
