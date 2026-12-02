package me.rerere.rikkahub.ui.components.message

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiPanelSharedHostTest {

    @Test
    fun coalesceMultiPanelPieces_singlePanel_keepsOriginalStructure() {
        val pieces = listOf(
            MixedContentPiece.MarkdownBody("开场白文字", 0),
            MixedContentPiece.HtmlPanel("<div class=\"card\">单面板</div>", "状态栏", 1),
        )
        val result = coalesceMultiPanelPieces(pieces)
        assertEquals(2, result.size)
        assertTrue(result[0] is MixedContentPiece.MarkdownBody)
        assertTrue(result[1] is MixedContentPiece.HtmlPanel)
    }

    @Test
    fun coalesceMultiPanelPieces_twentyDialoguePanels_collapsesIntoSingleSharedHostAndDeduplicatesCss() {
        val repeatedCss = "<style>.nvn-dialogue{padding:12px;border-radius:10px;}</style>"
        val pieces = (0 until 22).map { idx ->
            MixedContentPiece.HtmlPanel(
                html = "$repeatedCss<div class=\"nvn-dialogue\">第 ${idx + 1} 段剧情对话</div>",
                panelTitle = "对话卡片",
                subIndex = idx,
            )
        }

        val result = coalesceMultiPanelPieces(pieces)
        assertEquals("22 个面板应合并为 1 个共享宿主 WebView", 1, result.size)
        val merged = result.single() as MixedContentPiece.HtmlPanel
        assertTrue(merged.html.contains("data-panel-count=\"22\""))
        assertTrue(merged.html.contains("data-slot-index=\"0\""))
        assertTrue(merged.html.contains("data-slot-index=\"21\""))
        // 相同 <style> 应去重，只保留 1 份
        val cssOccurrences = Regex("\\.nvn-dialogue\\{padding:12px;border-radius:10px;\\}").findAll(merged.html).count()
        assertEquals("重复 CSS 应去重为 1 份", 1, cssOccurrences)
    }

    @Test
    fun coalesceMultiPanelPieces_mixedTextImageAndInteractivePanels_preservesOrderInSingleHost() {
        val pieces = listOf(
            MixedContentPiece.MarkdownBody("普通文字与图片：\n![封面](https://example.com/a.png)", 0),
            MixedContentPiece.HtmlPanel("<div class=\"banner\">美化横幅</div>", "横幅", 1),
            MixedContentPiece.MarkdownBody("**中间旁白**", 2),
            MixedContentPiece.HtmlPanel("<div class=\"form\"><input type=\"text\" /><button onclick=\"send()\">发送</button></div>", "交互表单", 3),
        )

        val result = coalesceMultiPanelPieces(pieces)
        assertEquals(1, result.size)
        val merged = result.single() as MixedContentPiece.HtmlPanel
        val html = merged.html
        val imgIdx = html.indexOf("<img src=\"https://example.com/a.png\"")
        val bannerIdx = html.indexOf("美化横幅")
        val mdIdx = html.indexOf("<strong>中间旁白</strong>")
        val inputIdx = html.indexOf("<input type=\"text\"")
        assertTrue("所有元素应存在", imgIdx > 0 && bannerIdx > 0 && mdIdx > 0 && inputIdx > 0)
        assertTrue("顺序应严格保持: 图文 -> 横幅 -> 旁白 -> 交互表单", imgIdx < bannerIdx && bannerIdx < mdIdx && mdIdx < inputIdx)
    }

    @Test
    fun computePanelHeightConstraint_defaultCapped_prevents11323dpGpuTextureOverflow() {
        val (displayDp, scrollable) = computePanelHeightConstraint(
            rawContentHeightDp = 11323,
            density = 3.0f,
        )
        assertTrue("单面板高度必须受 2048px 保护，当前=$displayDp", displayDp <= 728)
        assertTrue("超长面板必须启用内部滚动", scrollable)
    }

    @Test
    fun displaySetting_sharedMessageHostSwitch_defaultsEnabledAndDeserializesOldJson() {
        val def = me.rerere.rikkahub.data.datastore.DisplaySetting()
        assertTrue("webview面板呈现方案默认应开启", def.enableSharedMessageWebViewHost)
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val decoded = json.decodeFromString<me.rerere.rikkahub.data.datastore.DisplaySetting>("{}")
        assertTrue("旧配置缺少该字段时应回退默认开启", decoded.enableSharedMessageWebViewHost)
    }

    @Test
    fun coalesceMultiPanelPieces_darkPanelBodyCss_doesNotTurnMarkdownTextWhite() {
        val pieces = listOf(
            MixedContentPiece.MarkdownBody("浅色主题下的普通正文", 0),
            MixedContentPiece.HtmlPanel("<style>body { color: #ffffff; }</style><div class=\"card\">暗色面板1</div>", "面板1", 1),
            MixedContentPiece.HtmlPanel("<style>html, body { color: #f5f5f5; }</style><div class=\"card\">暗色面板2</div>", "面板2", 2),
        )
        val merged = (coalesceMultiPanelPieces(pieces).single() as MixedContentPiece.HtmlPanel).html
        assertTrue(merged.contains("color:var(--rikka-fg,#1c1b1f)!important;"))
        assertTrue("裸 body 选择器应限定到 .rikka-shared-slot", !merged.contains("<style>body {"))
        assertTrue(merged.contains(".rikka-shared-slot { color: #ffffff; }"))
    }
}
