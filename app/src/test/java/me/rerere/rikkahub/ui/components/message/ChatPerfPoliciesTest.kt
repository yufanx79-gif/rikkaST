package me.rerere.rikkahub.ui.components.message

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatPerfPoliciesTest {

    @Test
    fun webViewKeepAlivePoolLimitsArePreserved() {
        // 严守用户红线：绝不以削减 WebView 活跃池上限为代价换流畅度
        assertEquals(16, ActivePanelWebViewPool.MEM_TIER_HIGH_LIMIT)
        assertEquals(8, ActivePanelWebViewPool.MEM_TIER_MID_LIMIT)
    }

    @Test
    fun markdownSyncParseDefersLongUncachedContent() {
        assertTrue(ChatPerfPolicies.shouldParseMarkdownSync(500, isCached = false))
        assertTrue(ChatPerfPolicies.shouldParseMarkdownSync(2048, isCached = false))
        assertFalse(ChatPerfPolicies.shouldParseMarkdownSync(2049, isCached = false))
        assertTrue(ChatPerfPolicies.shouldParseMarkdownSync(20_000, isCached = true))
    }

    @Test
    fun regexSyncThresholdProtectsLongMessages() {
        assertTrue(ChatPerfPolicies.shouldRunRegexSync(4000, needsWebViewFormatter = false))
        assertFalse(ChatPerfPolicies.shouldRunRegexSync(4001, needsWebViewFormatter = false))
        assertFalse(ChatPerfPolicies.shouldRunRegexSync(500, needsWebViewFormatter = true))
    }

    @Test
    fun panelHeightDeadzoneSuppressesSub2dpAndOverCapJitter() {
        // 首次从 0 变为 300 必须放行
        assertTrue(ChatPerfPolicies.shouldAcceptPanelHeightChange(0, 300, 48, 682))
        // 2dp 以内微小抖动被吸收
        assertFalse(ChatPerfPolicies.shouldAcceptPanelHeightChange(300, 302, 48, 682))
        assertTrue(ChatPerfPolicies.shouldAcceptPanelHeightChange(300, 303, 48, 682))
        // 超过纹理上限 682dp 后的 1200 -> 1260 波动，bounded 均为 682，不应触发重组
        assertFalse(ChatPerfPolicies.shouldAcceptPanelHeightChange(1200, 1260, 48, 682))
    }

    @Test
    fun regexCacheVarVersionOnlyIncludedWhenMacrosPresent() {
        assertFalse(
            ChatPerfPolicies.needsVarVersionInRegexCache(
                text = "普通纯文本消息，没有宏",
                scriptRegexesAndReplaces = listOf("<think>.*?</think>" to ""),
            )
        )
        assertTrue(
            ChatPerfPolicies.needsVarVersionInRegexCache(
                text = "好感度：{{getvar::affection}}",
                scriptRegexesAndReplaces = emptyList(),
            )
        )
        assertTrue(
            ChatPerfPolicies.needsVarVersionInRegexCache(
                text = "普通文本",
                scriptRegexesAndReplaces = listOf("{{user}}" to "主角"),
            )
        )
    }

    @Test
    fun regexCacheVarVersionDetectsMacrosInAssistantScopedRegexes() {
        // 回归测试（Round 3 Critical 2）：正文和全局 scripts 均无 {{，但角色卡局部正则含 {{getvar::hp}}
        val globalScripts = listOf("<think>.*?</think>" to "")
        val assistantScopedScripts = listOf("HP:" to "HP:{{getvar::hp}}")
        assertTrue(
            "角色卡局部正则含变量宏时必须纳入 varVersion 避免缓存永久卡死",
            ChatPerfPolicies.needsVarVersionInRegexCache(
                text = "HP: 100",
                scriptRegexesAndReplaces = globalScripts + assistantScopedScripts,
            ),
        )
    }

    @Test
    fun formatterPreviewSyncNeverRunsForLongMessagesAbove4KB() {
        // 回归测试（Round 3 Required 3）：>4000 字长消息绝不进入同步正则预计算分支
        assertFalse(ChatPerfPolicies.shouldRunFormatterPreviewSync(4001, needsWebViewFormatter = false))
        assertFalse(ChatPerfPolicies.shouldRunFormatterPreviewSync(12_000, needsWebViewFormatter = true))
        assertFalse(ChatPerfPolicies.shouldRunFormatterPreviewSync(1000, needsWebViewFormatter = false))
        assertTrue(ChatPerfPolicies.shouldRunFormatterPreviewSync(1000, needsWebViewFormatter = true))
    }

    @Test
    fun unboundedPanelHeightExpandsWithoutCappingOrInternalScroll() {
        val (h1, scroll1) = computePanelHeightConstraint(1383, density = 2.8125f, unboundedHeight = true)
        assertEquals(1383, h1)
        assertFalse("无上限模式下 1383dp 面板不应启用内部滚动", scroll1)

        val (h2, scroll2) = computePanelHeightConstraint(3200, density = 2.8125f, unboundedHeight = true)
        assertEquals(3200, h2)
        assertFalse("点击展开到 3200dp 后仍应自然加长而非内部滚动", scroll2)

        // 有上限模式保持向后兼容
        val (cappedH, cappedScroll) = computePanelHeightConstraint(1383, density = 2.8125f, unboundedHeight = false)
        assertEquals(1280, cappedH)
        assertTrue(cappedScroll)
    }

    @Test
    fun unboundedHeightAcceptsFirstFrameAndDynamicExpansion() {
        // 首次从 0 -> 1120 必须放行（防止 heightDp 锁死在 0 导致面板消失）
        assertTrue(
            ChatPerfPolicies.shouldAcceptPanelHeightChange(
                currentHeightDp = 0,
                incomingHeightDp = 1120,
                minHeightDp = 48,
                maxHeightDp = UNBOUNDED_PANEL_MAX_HEIGHT_DP,
            )
        )
        // 点击展开后从 1120 -> 1383 -> 2400 必须全部放行
        assertTrue(
            ChatPerfPolicies.shouldAcceptPanelHeightChange(
                currentHeightDp = 1120,
                incomingHeightDp = 1383,
                minHeightDp = 48,
                maxHeightDp = UNBOUNDED_PANEL_MAX_HEIGHT_DP,
            )
        )
        assertTrue(
            ChatPerfPolicies.shouldAcceptPanelHeightChange(
                currentHeightDp = 1383,
                incomingHeightDp = 2400,
                minHeightDp = 48,
                maxHeightDp = UNBOUNDED_PANEL_MAX_HEIGHT_DP,
            )
        )
    }
}
