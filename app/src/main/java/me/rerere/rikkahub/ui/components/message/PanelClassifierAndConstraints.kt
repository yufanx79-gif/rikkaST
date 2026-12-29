package me.rerere.rikkahub.ui.components.message

import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 检测消息文本是否需要「内嵌 HTML/JS 渲染」（v182 C4，v183 放宽）。
 */
internal val NON_HTML_CODE_FENCE_RE = Regex(
    """```(?!html\b|htm\b|\s*\r?\n)[a-zA-Z0-9_+-]+[^\n]*\n[\s\S]*?```""",
    RegexOption.IGNORE_CASE,
)

fun looksLikeInteractiveHtml(text: String): Boolean {
    if (text.length < 32) return false
    val cleaned = if (text.contains("```")) NON_HTML_CODE_FENCE_RE.replace(text, "") else text
    if (cleaned.length < 24) return false
    if (Regex("<script[\\s>]", RegexOption.IGNORE_CASE).containsMatchIn(cleaned)) return true
    if (Regex("\\son[a-z]{3,}\\s*=", RegexOption.IGNORE_CASE).containsMatchIn(cleaned)) return true
    if (Regex("<(!doctype\\s+html|html[\\s>])", RegexOption.IGNORE_CASE).containsMatchIn(cleaned)) return true
    if (Regex("<(iframe|canvas|svg|audio|video)[\\s>]", RegexOption.IGNORE_CASE).containsMatchIn(cleaned)) return true
    if (cleaned.contains("data-sttts-", ignoreCase = true) || cleaned.contains("sttts-", ignoreCase = true)) return true
    val hasContainer = Regex("<(div|span|section|details|main|article|table|aside|header|footer)[\\s>]", RegexOption.IGNORE_CASE).containsMatchIn(cleaned)
    if (
        hasContainer &&
        Regex("<(style|link\\s+[^>]*rel\\s*=\\s*['\"]?stylesheet)[\\s>]", RegexOption.IGNORE_CASE).containsMatchIn(cleaned)
    ) {
        return true
    }
    if (
        hasContainer &&
        Regex("(background(?:-image)?\\s*:\\s*[^;\"']*url\\s*\\(|display\\s*:\\s*(?:inline-)?(?:flex|grid)\\b)", RegexOption.IGNORE_CASE).containsMatchIn(cleaned)
    ) {
        return true
    }
    val hasWidget = Regex("<(button|input|select|textarea|form)[\\s>]", RegexOption.IGNORE_CASE).containsMatchIn(cleaned)
    val hasStruct = Regex("<(div|section|form|details|table)[\\s>]", RegexOption.IGNORE_CASE).containsMatchIn(cleaned) &&
        Regex("</(div|section|form|details|table)>", RegexOption.IGNORE_CASE).containsMatchIn(cleaned)
    return hasWidget && hasStruct
}

/**
 * 识别静态结构化 HTML 卡片片段（如 `<div class="post-card">...</div>`，即使不含 `<script>` 且 `<style>` 位于相邻块或内联属性中）。
 * 先剥离非 HTML 代码围栏（如 ```xml ... ```），防止 XML/代码片段误判为 HTML 面板。
 */
fun looksLikeHtmlFragment(text: String): Boolean {
    if (text.length < 24) return false
    val cleaned = if (text.contains("```")) NON_HTML_CODE_FENCE_RE.replace(text, "") else text
    val unwrapped = FENCED_HTML_BLOCK_RE.matchEntire(cleaned.trim())?.groupValues?.getOrNull(1)?.trim() ?: cleaned.trim()
    if (unwrapped.length < 24) return false
    val hasOpen = Regex("<(div|section|article|main|aside|header|footer|table|details|form|svg)\\b[^>]*>", RegexOption.IGNORE_CASE).containsMatchIn(unwrapped)
    val hasClose = Regex("</(div|section|article|main|aside|header|footer|table|details|form|svg)>", RegexOption.IGNORE_CASE).containsMatchIn(unwrapped)
    if (!hasOpen || !hasClose) return false
    val hasClassOrStyle = Regex("\\b(?:class|style|id)\\s*=\\s*['\"][^'\"]+['\"]", RegexOption.IGNORE_CASE).containsMatchIn(unwrapped)
    if (hasClassOrStyle) return true
    val closeCount = Regex("</[a-zA-Z][a-zA-Z0-9_-]*>").findAll(unwrapped).count()
    return closeCount >= 2
}

fun shouldRenderAsHtmlPanel(text: String): Boolean =
    looksLikeInteractiveHtml(text) || looksLikeHtmlFragment(text)

/**
 * 阶段 3：HTML 面板五类内容分级。
 * - [STATIC] 静态美化：渲染一次 -> 快照 -> 永久释放 WebView
 * - [ANIMATED] 动态展示：有动画/粒子但无交互；仅最新楼或可见焦点挂 WebView，历史楼显示快照
 * - [LIGHT] 轻交互：展开收起、details、纯显示切换；旧楼冻结，点击唤醒
 * - [SEND] 发送类：调用宿主桥发消息；仅最新楼存活，旧楼冻结
 * - [BIG] 角色卡大面板：内部滚动容器/手势/复杂内部状态；仅最新楼存活，旧楼冻结，点击唤醒
 */
enum class PanelClass {
    STATIC,
    ANIMATED,
    LIGHT,
    SEND,
    BIG,
}

private val PANEL_SEND_RE = Regex(
    """(?:triggerSlash|\bSTscript\s*\(|RikkaBridge\s*\.\s*(?:send|trigger|emit)|sendMessage|sendTextMessage|createChatMessages|TavernHelper\s*\.\s*trigger|data-st-send|(?:^|[\s"'`>])/(?:send(?=\s|$)|setinput\b|sendas\b|trigger\b))""",
    RegexOption.IGNORE_CASE,
)
private val PANEL_BIG_SCROLL_RE = Regex(
    """(?:overflow(?:-[xy])?\s*:\s*(?:auto|scroll)|touchstart|touchmove|pointermove|scrollLeft|scrollTop|scrollIntoView|swiper|carousel)""",
    RegexOption.IGNORE_CASE,
)
private val PANEL_LIGHT_INTERACT_RE = Regex(
    """(?:<(?:details|button|input|select|textarea|form)\b|\son[a-z]{3,}\s*=|addEventListener\s*\(|:target\b|:checked\b|<a\s+[^>]*href\s*=)""",
    RegexOption.IGNORE_CASE,
)
private val PANEL_ANIMATED_RE = Regex(
    """(?:@keyframes\b|animation(?:-name)?\s*:|requestAnimationFrame\s*\(|setInterval\s*\(|<(?:canvas|video)\b|\.gif\b|particles|lottie)""",
    RegexOption.IGNORE_CASE,
)
private val PANEL_BUTTON_TAG_RE = Regex("""<button\b""", RegexOption.IGNORE_CASE)
private val PANEL_SCRIPT_TAG_RE = Regex("""<script[\s>]""", RegexOption.IGNORE_CASE)
private val PANEL_STYLE_BLOCK_RE = Regex("""<style\b[^>]*>[\s\S]*?</style>""", RegexOption.IGNORE_CASE)
private val PANEL_SCRIPT_BLOCK_RE = Regex("""<script\b[^>]*>[\s\S]*?</script>""", RegexOption.IGNORE_CASE)
private val PANEL_HTML_TAG_RE = Regex("""<[^>]+>""")

fun classifyPanelStatic(html: String): PanelClass {
    val cleaned = if (html.contains("```")) NON_HTML_CODE_FENCE_RE.replace(html, "") else html
    if (PANEL_SEND_RE.containsMatchIn(cleaned)) return PanelClass.SEND
    val hasScript = PANEL_SCRIPT_TAG_RE.containsMatchIn(cleaned)
    val buttonCount = PANEL_BUTTON_TAG_RE.findAll(cleaned).count()
    if (PANEL_BIG_SCROLL_RE.containsMatchIn(cleaned) || (hasScript && buttonCount >= 5)) {
        return PanelClass.BIG
    }
    if (PANEL_LIGHT_INTERACT_RE.containsMatchIn(cleaned)) return PanelClass.LIGHT
    if (PANEL_ANIMATED_RE.containsMatchIn(cleaned) || hasScript) return PanelClass.ANIMATED
    return PanelClass.STATIC
}

fun extractStaticPanelPlainText(html: String): String {
    val withoutBlocks = PANEL_SCRIPT_BLOCK_RE.replace(PANEL_STYLE_BLOCK_RE.replace(html, " "), " ")
    val stripped = PANEL_HTML_TAG_RE.replace(withoutBlocks, " ")
    return stripped
        .replace("&nbsp;", " ")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace(Regex("\\s+"), " ")
        .trim()
}

internal object PanelClassificationCache {
    private const val MAX_ENTRIES = 256
    private val map = java.util.LinkedHashMap<Int, PanelClass>(64, 0.75f, true)

    fun getOrClassify(html: String): PanelClass {
        val hash = html.hashCode()
        synchronized(map) {
            map[hash]?.let { return it }
        }
        val classified = classifyPanelStatic(html)
        synchronized(map) {
            map[hash] = classified
            while (map.size > MAX_ENTRIES) {
                val it = map.keys.iterator()
                if (!it.hasNext()) break
                it.next()
                it.remove()
            }
        }
        return classified
    }

    fun recordRuntimeClass(contentHash: Int, probed: PanelClass) {
        synchronized(map) {
            val existing = map[contentHash]
            // 运行时探测只向更重类别升级，或修正静态漏判（例如动态脚本绑定了点击/滚动/发送）
            val merged = when {
                existing == null -> probed
                probed.ordinal > existing.ordinal -> probed
                else -> existing
            }
            map[contentHash] = merged
        }
    }

    fun getCached(contentHash: Int): PanelClass? = synchronized(map) { map[contentHash] }

    internal fun resetForTest() {
        synchronized(map) { map.clear() }
    }
}


/**
 * 单个 HTML 面板 WebView 纹理层的像素预算（高度方向）。
 *
 * [v251 根因修复] 原实现直接用 GPU 硬上限 4096px 当预算 —— 这是「频闪」的真因：
 *
 *  - Android 单层硬件加速纹理的硬上限确实是 4096px，但**贴着上限分配 = 零余量**。
 *    Chromium 的合成器还需要额外的 tile 来支持滚动/重绘，一旦总量超预算就打印
 *    `tile_manager.cc: tile memory limits exceeded, some content may not draw`
 *    并**随机丢弃部分 tile** —— 用户看到的就是「一半闪一半不闪」。
 *  - 真机日志实证（2026-11-24 21:39~21:43）：该警告出现 **164 次**，
 *    且每次都紧跟面板高度上报（1365dp × 3 = 4095px，正好贴死 4096）。
 *  - 4 个面板同时存活时：4 × 1080 × 4095px ≈ 71MB 纯纹理，远超合成器预算。
 *
 * 取 2048px 的理由：
 *  - 留出 2× 余量给合成器 tile（这是「不闪」的充要条件）；
 *  - 2048 / 3(dpi) ≈ 682dp，仍覆盖手机视口高度的 85%，视觉上几乎无感；
 *  - 超过此高度的面板本来就已经启用内部滚动（`isCappedScrollable = true`），
 *    多给的那部分高度用户根本看不到，纯属浪费。
 */
internal const val MAX_PANEL_TEXTURE_PX = 3600

/** 无上限模式下的防整数溢出护栏（dp）：允许超长面板完整展开且点击后自由加长，不截断内部滚动。 */
internal const val UNBOUNDED_PANEL_MAX_HEIGHT_DP = 100_000

/** 面板高度的 dp 上限（由 [MAX_PANEL_TEXTURE_PX] 与当前 density 共同决定）。 */
internal fun panelMaxHeightDp(density: Float): Int =
    minOf(1600, (MAX_PANEL_TEXTURE_PX / density.coerceAtLeast(1f)).toInt()).coerceAtLeast(480)

/**
 * 计算 HTML 面板在 GPU 硬件加速纹理限制下的安全显示高度（dp）与是否启用内部滚动。
 */

/**
 * Dim 8：稳定面板实例键（与 contentHash 解耦）。
 * 当 messageKey 非空时不包含 contentHash，流式结束或内容微变时由 PanelMountState.submit 原地更新，
 * 彻底根治重挂载闪烁与旧 hash 离屏池占坑泄漏；仅匿名预览（messageKey 为空）回退包含 contentHash。
 */
internal fun resolvePanelInstanceKey(
    messageKey: String?,
    contentHash: Int,
    localCrashCount: Int,
    entryFile: String,
): String = if (!messageKey.isNullOrBlank()) {
    "$messageKey#$localCrashCount#$entryFile"
} else {
    "anon#$contentHash#$localCrashCount#$entryFile"
}

/**
 * Dim 8（10 号补充）：多 HTML 块消息的子面板稳定键。
 * 同一消息包含 ≥2 个 HTML 面板时，有稳定 messageKey 则按 subIndex 寻址（不含 htmlHash），
 * 防止流式结束或二次正则刷新触发多面板全部重建闪烁。
 */
internal fun resolveMixedPanelSubKey(
    messageKey: String?,
    subIndex: Int,
    pieceCount: Int,
    htmlHash: Int,
): String? = when {
    subIndex == 0 && pieceCount == 1 -> messageKey
    !messageKey.isNullOrBlank() -> "$messageKey#p$subIndex"
    else -> "msg#p$subIndex#$htmlHash"
}

/**
 * Dim 8：16-slot 驱逐时的「先异步脱水，再主线程销毁」无竞态协调器（纯逻辑，可 JVM 单测）。
 * 通过 AtomicBoolean 保证脱水回调与超时兜底绝对互斥，且 finalizeDestroy 必定经由 runOnMain 在主线程仅执行一次。
 */
internal object DehydrateThenReleaseCoordinator {
    const val DEFAULT_TIMEOUT_MS = 250L

    fun execute(
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        evaluateDehydrate: (onResult: (String?) -> Unit) -> Unit,
        scheduleTimeout: (delayMs: Long, onTimeout: () -> Unit) -> () -> Unit,
        runOnMain: (() -> Unit) -> Unit,
        onDehydratePayload: (String) -> Unit,
        onFinalizeDestroy: () -> Unit,
    ) {
        val finalized = AtomicBoolean(false)
        var cancelTimeout: (() -> Unit)? = null

        fun finishOnce() {
            if (finalized.compareAndSet(false, true)) {
                runCatching { cancelTimeout?.invoke() }
                runOnMain(onFinalizeDestroy)
            }
        }

        cancelTimeout = scheduleTimeout(timeoutMs) {
            finishOnce()
        }

        val started = runCatching {
            evaluateDehydrate { raw ->
                if (!raw.isNullOrBlank() && raw != "null" && raw != "\"\"") {
                    runCatching { onDehydratePayload(raw) }
                }
                finishOnce()
            }
        }.isSuccess

        if (!started) {
            finishOnce()
        }
    }
}

internal fun computePanelHeightConstraint(
    rawContentHeightDp: Int,
    density: Float,
    maxTexturePx: Int = MAX_PANEL_TEXTURE_PX,
    unboundedHeight: Boolean = false,
): Pair<Int, Boolean> {
    if (unboundedHeight) {
        val displayHeightDp = rawContentHeightDp.coerceIn(48, UNBOUNDED_PANEL_MAX_HEIGHT_DP)
        return displayHeightDp to false
    }
    val safeDensity = density.coerceAtLeast(1f)
    val gpuSafeMaxDp = minOf(1600, (maxTexturePx / safeDensity).toInt()).coerceAtLeast(480)
    val isCappedScrollable = rawContentHeightDp > gpuSafeMaxDp
    val displayHeightDp = rawContentHeightDp.coerceIn(48, gpuSafeMaxDp)
    return displayHeightDp to isCappedScrollable
}
