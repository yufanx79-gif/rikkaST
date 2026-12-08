package me.rerere.rikkahub.ui.components.message

import kotlin.math.abs

/**
 * Unit 3 流畅度优化纯逻辑策略（严守 WebView 全保活前提，只消除主线程阻塞与无效重组）。
 */
internal object ChatPerfPolicies {
    const val SYNC_MARKDOWN_CHAR_LIMIT = 2048
    const val SYNC_REGEX_CHAR_LIMIT = 4000
    const val PANEL_HEIGHT_DEADZONE_DP = 2
    const val STREAMING_REGEX_THROTTLE_MS = 250L
    const val STREAMING_MARKDOWN_THROTTLE_MS = 160L

    fun shouldParseMarkdownSync(contentLength: Int, isCached: Boolean): Boolean =
        isCached || contentLength <= SYNC_MARKDOWN_CHAR_LIMIT

    fun shouldRunRegexSync(
        textLength: Int,
        needsWebViewFormatter: Boolean,
        loading: Boolean = false,
    ): Boolean = !loading && !needsWebViewFormatter && textLength <= SYNC_REGEX_CHAR_LIMIT

    /** 快速通道 2：仅当确实需要 WebView Formatter 钩子且文本 <= 4KB 时才同步预跑纯 Kotlin 正则。 */
    fun shouldRunFormatterPreviewSync(textLength: Int, needsWebViewFormatter: Boolean): Boolean =
        needsWebViewFormatter && textLength <= SYNC_REGEX_CHAR_LIMIT

    /**
     * 仅当按 min/max clamp 后的渲染高度变化超过 2dp（或首次从 <=0 变为 >0）时才回写 Compose 状态，
     * 防止超限大面板在 1200dp/1260dp 间抖动或子像素波动触发全量重组与 Effect 重启。
     */
    fun shouldAcceptPanelHeightChange(
        currentHeightDp: Int,
        incomingHeightDp: Int,
        minHeightDp: Int,
        maxHeightDp: Int,
    ): Boolean {
        if (incomingHeightDp <= 0) return false
        if (currentHeightDp <= 0) return true
        val prevBounded = currentHeightDp.coerceIn(minHeightDp, maxHeightDp)
        val nextBounded = incomingHeightDp.coerceIn(minHeightDp, maxHeightDp)
        return abs(nextBounded - prevBounded) > PANEL_HEIGHT_DEADZONE_DP
    }

    /**
     * 仅当消息文本或启用正则脚本中包含 `{{` 宏引用时才把全局 `varVersion` 纳入正则缓存键，
     * 避免状态栏变量每次跳动导致全会话所有楼层正则缓存集体雪崩失效。
     */
    fun needsVarVersionInRegexCache(
        text: String,
        scriptRegexesAndReplaces: List<Pair<String, String>>,
    ): Boolean {
        if (text.contains("{{")) return true
        return scriptRegexesAndReplaces.any { (find, replace) ->
            find.contains("{{") || replace.contains("{{")
        }
    }
}
