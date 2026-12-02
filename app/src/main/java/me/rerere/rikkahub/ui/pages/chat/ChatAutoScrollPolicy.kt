package me.rerere.rikkahub.ui.pages.chat

/**
 * 聊天列表自动滚动到底部策略（纯函数，供 ChatPage / ChatList 与 JVM 单测共用）。
 *
 * 语义契约：
 * - `enableAutoScroll == true`：用户在任意楼层（例如 1 楼）发送消息，直接定位到尾部哨兵（最底部），
 *   并在 AI 流式输出期间自动跟底；用户手动上滑打断后停止跟底，再次滑到底部后恢复。
 * - `enableAutoScroll == false`：用户在任意楼层发送消息，消息正常发送与接收，列表完全不自动滚动。
 */
internal object ChatAutoScrollPolicy {

    /** 发送消息落库后是否应自动滚动到底部。 */
    fun shouldAutoScrollOnSend(enableAutoScroll: Boolean): Boolean = enableAutoScroll

    /** AI 流式生成期间是否应继续自动跟底。 */
    fun shouldFollowStreaming(
        enableAutoScroll: Boolean,
        isLoading: Boolean,
        userDisengagedFollow: Boolean,
    ): Boolean = enableAutoScroll && isLoading && !userDisengagedFollow

    /**
     * 解析滚底目标索引：优先锚定 LazyColumn 尾部 5dp 哨兵（`totalItemsCount - 1`），
     * 避免对长消息调用 `scrollToItem(messageLastIndex)` 时将其顶部顶到视口最上方。
     */
    /**
     * 程序化瞬时跳底（scrollToItem）可能不会触发 isScrollInProgress 翻转，
     * 因此在流式跟底检查入口若确认列表已在底部（!canScrollForward || isCloseToBottom），自动重置脱离状态。
     */
    fun resolveDisengagedAfterStateCheck(
        wasDisengaged: Boolean,
        isScrollInProgress: Boolean,
        canScrollForward: Boolean,
        isCloseToBottom: Boolean,
    ): Boolean {
        if (isScrollInProgress) return wasDisengaged
        if (!canScrollForward || isCloseToBottom) return false
        return wasDisengaged
    }

    fun resolveBottomTargetIndex(totalItemsCount: Int, fallbackLastIndex: Int): Int {
        if (totalItemsCount > 0) return totalItemsCount - 1
        return fallbackLastIndex.coerceAtLeast(0)
    }
}
