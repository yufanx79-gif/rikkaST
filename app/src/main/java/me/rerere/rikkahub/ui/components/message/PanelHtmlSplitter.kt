package me.rerere.rikkahub.ui.components.message


/**
 * 混排消息分片：将小说 Markdown 正文与内嵌 HTML 交互面板解耦，
 * 使纯文本正文通过原生 `MarkdownBlock` 0 延迟秒出，仅在面板局部挂载 WebView。
 */
sealed interface MixedContentPiece {
    data class MarkdownBody(val text: String, val subIndex: Int) : MixedContentPiece
    data class HtmlPanel(
        val html: String,
        val panelTitle: String,
        val subIndex: Int,
    ) : MixedContentPiece
}

/**
 * 提取内嵌 HTML 面板的可读名称（用于在分步加载占位卡片中展示“正在加载「xxx」”）。
 */
fun extractPanelDisplayName(html: String, index: Int): String {
    Regex("""<!--\s*(?:panel|title|name)\s*[:：]\s*([^->]+?)\s*-->""", RegexOption.IGNORE_CASE)
        .find(html)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
        ?.let { return it.take(24) }

    Regex("""<(?:title|summary|h[1-4])[^>]*>([^<]{1,30})</(?:title|summary|h[1-4])>""", RegexOption.IGNORE_CASE)
        .find(html)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
        ?.let { return it.replace(Regex("\\s+"), " ").take(24) }

    return when {
        html.contains("状态栏") || html.contains("stat_data") || html.contains("Mvu.getMvuData") -> "角色状态栏"
        html.contains("世界风云") || html.contains("新闻") || html.contains("world", ignoreCase = true) -> "世界状态面板"
        html.contains("好感度") || html.contains("羁绊") || html.contains("affection", ignoreCase = true) -> "好感与关系面板"
        Regex("<(form|input|select|textarea)\\b", RegexOption.IGNORE_CASE).containsMatchIn(html) -> "交互设定面板"
        Regex("<button\\b", RegexOption.IGNORE_CASE).containsMatchIn(html) -> "交互操作面板"
        else -> "预设渲染面板 #${index + 1}"
    }
}

internal val FENCED_HTML_BLOCK_RE = Regex("""```(?:html|htm)?\s*\n([\s\S]*?)```""", RegexOption.IGNORE_CASE)
private val TOP_HTML_CLUSTER_RE = Regex(
    """(?:<!--[\s\S]*?-->\s*)*(?:<(?:style|script)\b[^>]*>[\s\S]*?</(?:style|script)>\s*)+|(?:<(?:div|section|main|article|details|form)\b[^>]*>[\s\S]*?</(?:div|section|main|article|details|form)>\s*)+""",
    RegexOption.IGNORE_CASE,
)
private val FIRST_HTML_START_RE = Regex(
    """<(?:!doctype\s+html|html|style|script|div|section|main|article|details|form)\b""",
    RegexOption.IGNORE_CASE,
)

/**
 * 查找从 [startPos] 开始的同标签配对闭合区间（支持嵌套同名标签，如 `<div>...<div>...</div>...</div>`）。
 */
private fun findBalancedTagEnd(text: String, tagStart: Int, tagName: String): Int {
    val openRe = Regex("""<$tagName(?:\s[^>]*)?>""", RegexOption.IGNORE_CASE)
    val closeRe = Regex("""</$tagName\s*>""", RegexOption.IGNORE_CASE)
    var depth = 0
    var cursor = tagStart
    while (cursor < text.length) {
        val nextOpen = openRe.find(text, cursor)
        val nextClose = closeRe.find(text, cursor) ?: return -1
        if (nextOpen != null && nextOpen.range.first < nextClose.range.first) {
            // 自闭合标签不增加深度
            if (!nextOpen.value.endsWith("/>")) {
                depth++
            }
            cursor = nextOpen.range.last + 1
        } else {
            depth--
            cursor = nextClose.range.last + 1
            if (depth <= 0) return cursor
        }
    }
    return -1
}

/**
 * 扫描文本中的所有顶层 HTML 节点区间 `IntRange`（自动跳过非 HTML 代码围栏如 ```xml ... ```）。
 */
internal fun findTopLevelHtmlNodes(content: String): List<IntRange> {
    if (content.length < 16 || !content.contains('<')) return emptyList()
    val excludedFences = NON_HTML_CODE_FENCE_RE.findAll(content).map { it.range }.toList()
    fun isExcluded(pos: Int): Boolean = excludedFences.any { pos in it }

    val nodes = mutableListOf<IntRange>()
    for (m in FENCED_HTML_BLOCK_RE.findAll(content)) {
        if (isExcluded(m.range.first)) continue
        val inner = m.groupValues[1]
        if (shouldRenderAsHtmlPanel(inner)) {
            nodes += m.range
        }
    }

    val tagStartRe = Regex(
        """<!--[\s\S]*?-->|<(style|script|div|section|main|article|details|form|table|aside|header|footer|svg|canvas|iframe)\b[^>]*>""",
        RegexOption.IGNORE_CASE,
    )
    var idx = 0
    while (idx < content.length) {
        if (isExcluded(idx)) {
            idx = excludedFences.first { idx in it }.last + 1
            continue
        }
        if (nodes.any { idx in it }) {
            idx = nodes.first { idx in it }.last + 1
            continue
        }
        val m = tagStartRe.find(content, idx) ?: break
        if (isExcluded(m.range.first) || nodes.any { m.range.first in it }) {
            idx = m.range.last + 1
            continue
        }
        val blockStart = m.range.first
        val blockEnd = if (m.value.startsWith("<!--")) {
            m.range.last + 1
        } else {
            val tag = m.groupValues[1].lowercase()
            val end = findBalancedTagEnd(content, m.range.first, tag)
            if (end > m.range.first) end else (m.range.last + 1)
        }
        if (blockEnd > blockStart) {
            nodes += blockStart until blockEnd
            idx = blockEnd
        } else {
            idx = m.range.last + 1
        }
    }
    return nodes.sortedBy { it.first }
}

private fun isStyleNode(content: String, range: IntRange): Boolean =
    content.substring(range).trimStart().startsWith("<style", ignoreCase = true)

private fun isScriptNode(content: String, range: IntRange): Boolean =
    content.substring(range).trimStart().startsWith("<script", ignoreCase = true)

private fun isCommentNode(content: String, range: IntRange): Boolean =
    content.substring(range).trimStart().startsWith("<!--")

private fun isContainerNode(content: String, range: IntRange): Boolean {
    val s = content.substring(range).trimStart()
    if (s.startsWith("```")) return true
    return !isStyleNode(content, range) && !isScriptNode(content, range) && !isCommentNode(content, range)
}

private fun hasLaterContainerInContinuousCluster(
    content: String,
    nodes: List<IntRange>,
    startIndex: Int,
): Boolean {
    for (i in startIndex until nodes.size) {
        val prevEnd = nodes[i - 1].last + 1
        val curStart = nodes[i].first
        if (curStart > prevEnd && content.substring(prevEnd, curStart).isNotBlank()) {
            return false
        }
        if (isContainerNode(content, nodes[i])) {
            return true
        }
    }
    return false
}

/**
 * 将顶层 HTML 节点按语义聚合为独立面板区间：
 * 1. 若两个节点之间存在非空白 Markdown 文本，断开为不同组；
 * 2. 若当前组已包含容器节点（`seenContainer == true`），且遇到新的 `<style>` 节点，同时后方紧跟另一个容器节点
 *    （如 `36cf5ad94fc2908e.png` 中的 `<style>...post-card...</style><div class="post-card">...</div>`），
 *    在 `<style>` 之前切分，防止 `<style>` 被前一个面板吞噬；
 * 3. 若当前组已包含容器节点且下一个节点也是独立容器节点（中间无 `<style>`），同样切分，保证多张独立卡片各自拥有独立面板。
 */
internal fun groupTopLevelHtmlNodes(
    content: String,
    nodes: List<IntRange>,
): List<IntRange> {
    if (nodes.isEmpty()) return emptyList()
    val groups = mutableListOf<IntRange>()
    var start = -1
    var end = -1
    var seenContainer = false

    fun flush() {
        if (start >= 0 && end > start) {
            groups += start until end
        }
        start = -1
        end = -1
        seenContainer = false
    }

    nodes.forEachIndexed { index, node ->
        if (end >= 0 && node.first > end && content.substring(end, node.first).isNotBlank()) {
            flush()
        }
        val isStyle = isStyleNode(content, node)
        val isContainer = isContainerNode(content, node)
        val hasLaterContainer = hasLaterContainerInContinuousCluster(content, nodes, index + 1)

        if (start < 0) {
            start = node.first
            end = node.last + 1
            seenContainer = isContainer
        } else if (isStyle && seenContainer && hasLaterContainer) {
            flush()
            start = node.first
            end = node.last + 1
            seenContainer = false
        } else if (isContainer && seenContainer) {
            flush()
            start = node.first
            end = node.last + 1
            seenContainer = true
        } else {
            end = node.last + 1
            if (isContainer) seenContainer = true
        }
    }
    flush()
    return groups
}

/**
 * 扫描文本中的所有顶层 HTML 复合块区间 `[start, endExclusive)`（合并相邻的 `<!-- -->`/`<style>`/`<script>`/`<div>` 等标签）。
 */
private fun findInteractiveHtmlSpans(content: String): List<Pair<Int, Int>> {
    val nodes = findTopLevelHtmlNodes(content)
    val groups = groupTopLevelHtmlNodes(content, nodes)
    return groups.mapNotNull { range ->
        val candidate = content.substring(range).trim()
        val unwrapped = FENCED_HTML_BLOCK_RE.matchEntire(candidate)?.groupValues?.getOrNull(1)?.trim() ?: candidate
        if (shouldRenderAsHtmlPanel(unwrapped)) {
            range.first to (range.last + 1)
        } else {
            null
        }
    }
}

/**
 * 将单条消息拆分为「Markdown 正文分片 + 局部 HTML 面板分片」。
 */
fun splitMixedMessagePieces(content: String): List<MixedContentPiece> {
    val trimmed = content.trim()
    if (!shouldRenderAsHtmlPanel(trimmed)) {
        return listOf(MixedContentPiece.MarkdownBody(content, 0))
    }
    if (
        trimmed.startsWith("<!doctype html", ignoreCase = true) ||
        trimmed.startsWith("<html", ignoreCase = true)
    ) {
        return listOf(
            MixedContentPiece.HtmlPanel(
                html = content,
                panelTitle = extractPanelDisplayName(content, 0),
                subIndex = 0,
            )
        )
    }

    val spans = findInteractiveHtmlSpans(content)
    if (spans.isNotEmpty()) {
        val pieces = mutableListOf<MixedContentPiece>()
        var cursor = 0
        var panelIdx = 0
        for ((start, end) in spans) {
            if (start > cursor) {
                val md = content.substring(cursor, start).trim()
                if (md.isNotEmpty()) {
                    pieces += MixedContentPiece.MarkdownBody(md, pieces.size)
                }
            }
            val rawSlice = content.substring(start, end).trim()
            val unwrappedHtml = FENCED_HTML_BLOCK_RE.matchEntire(rawSlice)?.groupValues?.getOrNull(1)?.trim() ?: rawSlice
            pieces += MixedContentPiece.HtmlPanel(
                html = unwrappedHtml,
                panelTitle = extractPanelDisplayName(unwrappedHtml, panelIdx++),
                subIndex = pieces.size,
            )
            cursor = end
        }
        if (cursor < content.length) {
            val tailMd = content.substring(cursor).trim()
            if (tailMd.isNotEmpty()) {
                pieces += MixedContentPiece.MarkdownBody(tailMd, pieces.size)
            }
        }
        if (pieces.isNotEmpty()) return pieces
    }

    // 兜底：若首个 HTML 标签前有 >40 字符的纯文本导语，拆为前导 MarkdownBody + 后续 HtmlPanel
    val firstTag = FIRST_HTML_START_RE.find(content)
    if (firstTag != null && firstTag.range.first > 40) {
        val leadingMd = content.substring(0, firstTag.range.first).trim()
        val trailingHtml = content.substring(firstTag.range.first).trim()
        if (leadingMd.isNotEmpty() && shouldRenderAsHtmlPanel(trailingHtml)) {
            return listOf(
                MixedContentPiece.MarkdownBody(leadingMd, 0),
                MixedContentPiece.HtmlPanel(
                    html = trailingHtml,
                    panelTitle = extractPanelDisplayName(trailingHtml, 0),
                    subIndex = 1,
                ),
            )
        }
    }

    return listOf(
        MixedContentPiece.HtmlPanel(
            html = content,
            panelTitle = extractPanelDisplayName(content, 0),
            subIndex = 0,
        )
    )
}

