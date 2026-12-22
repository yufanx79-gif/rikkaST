package me.rerere.rikkahub.ui.components.message

/**
 * Unit 6：消息内嵌 HTML 面板保守三级分流分类器（非 HTML 套壳架构核心）。
 *
 * - [PanelRenderTier.STATIC_NATIVE]：严格保守白名单纯静态排版 HTML（无脚本、无事件、无交互控件、无复杂样式/媒体/变量引用），
 *   直接由 Compose 原生渲染（0 WebView、0 GPU 纹理、完美参与 Unit 2 动态双源模糊）。
 * - [PanelRenderTier.PANEL_LITE]：中轻量交互面板（未引用 Vue/VueRouter/jQuery/lodash/toastr/KaTeX/ESM `/scripts/`），
 *   路由至 `panel-lite.html`，省去 ~650KB 重型 vendor 框架冷启动。
 * - [PanelRenderTier.PANEL_FULL]：重型面板，加载完整 `panel.html`，并由 `rikka-quiescent` 静默保活机制控制离屏零 CPU/GPU 负载。
 */
enum class PanelRenderTier {
    STATIC_NATIVE,
    PANEL_LITE,
    PANEL_FULL,
}

object HtmlPanelTierClassifier {
    private const val STATIC_MAX_LENGTH = 4096

    private val INTERACTIVE_OR_RICH_TAG_RE = Regex(
        """<\s*(script|style|button|input|select|textarea|form|details|summary|canvas|iframe|svg|audio|video|img|table|object|embed|link|meta|a|hr|pre|code|font|mark|span)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val EVENT_ATTR_RE = Regex("""\bon[a-z]{2,}\s*=""", RegexOption.IGNORE_CASE)
    private val COMPLEX_INLINE_STYLE_RE = Regex(
        """(@keyframes|animation\s*:|position\s*:\s*(fixed|absolute)|display\s*:\s*(grid|flex)|backdrop-filter|transform\s*:|background|gradient|border-radius|box-shadow|border\s*:|padding\s*:|margin\s*:|\b(style|class|id)\s*=)""",
        RegexOption.IGNORE_CASE,
    )
    private val RUNTIME_API_RE = Regex(
        """\b(Mvu|getMvuData|getVariables|replaceVariables|stat_data|mag_variable|TavernHelper|SillyTavern|eventOn|eventOnce|eventEmit|eventSource|triggerSlash|STscript|callGenerate|loadExternalPage|updateTemplateVariables|getChatMessages|createChatMessages|getWorldbook|substituteParams|send_but|send_textarea|RikkaBridge|RikkaPanel)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val SCRIPT_OR_EVENT_RE = Regex(
        """(<\s*script\b|\bon[a-z]{2,}\s*=|data-st-|javascript:)""",
        RegexOption.IGNORE_CASE,
    )
    private val HEAVY_VENDOR_RE = Regex(
        """(\bVue\b|\bVueRouter\b|\bcreateApp\b|\bpinia\b|\bjQuery\b|\$\s*\(|\$\.|window\.\$|\blodash\b|\b_\.\w+|\btoastr\b|\bkatex\b|\brenderMathInElement\b|\bv-(?:if|for|model|show|bind|on)\b|document\.write|\becharts\b|\bmarked\b|markdown-it|DOMContentLoaded|embeded://|embedded://|ccdefault:|<\s*script\b[^>]*\bsrc\s*=|import\s+[^;]*['"]/scripts/|import\s*\(\s*['"]/scripts/)""",
        RegexOption.IGNORE_CASE,
    )

    fun classify(html: String): PanelRenderTier {
        val trimmed = html.trim()
        if (trimmed.isEmpty()) return PanelRenderTier.STATIC_NATIVE

        if (HEAVY_VENDOR_RE.containsMatchIn(trimmed) ||
            (SCRIPT_OR_EVENT_RE.containsMatchIn(trimmed) && RUNTIME_API_RE.containsMatchIn(trimmed))
        ) {
            return PanelRenderTier.PANEL_FULL
        }

        val isStaticSafe = trimmed.length <= STATIC_MAX_LENGTH &&
            !INTERACTIVE_OR_RICH_TAG_RE.containsMatchIn(trimmed) &&
            !EVENT_ATTR_RE.containsMatchIn(trimmed) &&
            !COMPLEX_INLINE_STYLE_RE.containsMatchIn(trimmed)

        return if (isStaticSafe) PanelRenderTier.STATIC_NATIVE else PanelRenderTier.PANEL_LITE
    }

    fun resolveEntryFile(tier: PanelRenderTier): String = when (tier) {
        PanelRenderTier.PANEL_LITE -> "panel-lite.html"
        PanelRenderTier.PANEL_FULL, PanelRenderTier.STATIC_NATIVE -> "panel.html"
    }

    /**
     * 将 Tier 0 纯静态 HTML 安全提取为整洁可读文本，保留段落与列表换行。
     */
    fun extractPlainTextForNativeRender(html: String): String {
        return html
            .replace(Regex("""<\s*br\s*/?\s*>""", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("""</\s*(p|div|h[1-6]|li|blockquote|section|article|header|footer)\s*>""", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("""<\s*li\b[^>]*>""", RegexOption.IGNORE_CASE), "• ")
            .replace(Regex("""<[^>]+>"""), "")
            .replace("&nbsp;", " ")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&amp;", "&")
            .replace(Regex("""\n{3,}"""), "\n\n")
            .trim()
    }
}
