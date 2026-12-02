package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LocalTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import me.rerere.bettertext.latex.LatexBlock
import me.rerere.bettertext.latex.LatexInline
import me.rerere.bettertext.markdown.MarkdownComponents

/**
 * 基于 BetterText 的新一代富文本渲染入口。
 *
 * 由设置页「富文本引擎」开关（`DisplaySetting.enableRichTextEngine`，默认关闭）控制：
 * - 关闭（默认）时，聊天页完全保持 rikkaST 既有 Markdown/HTML/正则面板渲染路径，零行为变化；
 * - 开启时，走 BetterText Markdown + LaTeX（联动 `enableLatexRendering`）引擎渲染，提供更流畅的富文本排版体验。
 */
@Composable
fun BetterTextMarkdownBlock(
    content: String,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    enableLatexRendering: Boolean = false,
) {
    val context = LocalContext.current
    val resolvedStyle = LocalTextStyle.current.merge(style)
    val base = MaterialMarkdownDefaults.components
    val components = remember(enableLatexRendering, context) {
        MarkdownComponents(
            codeBlock = base.codeBlock,
            image = base.image,
            table = base.table,
            details = base.details,
            mathBlock = if (enableLatexRendering) {
                { formula -> LatexBlock(latex = formula, modifier = Modifier.fillMaxWidth()) }
            } else {
                null
            },
            inlineMath = if (enableLatexRendering) {
                { formula -> LatexInline.cached(formula, context) }
            } else {
                null
            },
        )
    }
    MaterialMarkdown(
        content = content,
        modifier = modifier,
        style = resolvedStyle,
        components = components,
    )
}
