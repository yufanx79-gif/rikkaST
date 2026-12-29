package me.rerere.rikkahub.ui.components.message

import android.content.Context
import android.content.MutableContextWrapper
import android.os.Handler
import android.os.Looper
import java.util.Locale
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.annotation.Keep
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.st.runtime.TavernRuntimeManager
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * 面板触摸桥。
 *
 * ## 血泪教训（真机多次验证）
 * 之前几版都试图在 dispatchTouchEvent 里"判定方向 + 抢/放事件"：
 * 结果一律导致 WebView 收不到 ACTION_DOWN，
 *  -> 面板内部纵向滚动失效
 *  -> 横向标签栏完全不动
 *  -> 按钮点不动
 *  -> 松手没有惯性
 *
 * ## 现在：纯旁观者
 * 只把触摸起止登记下来（用于暂停高度上报），**绝不拦截、绝不 requestDisallow**，
 * 事件一律原样交给 WebView，由 WebView 自己处理滚动/惯性/点击。
 *
 * 外层 LazyColumn 与 WebView 的冲突交给 WebView 自己按需处理：
 * WebView 在内容可滚动时会自己调用 requestDisallowInterceptTouchEvent(true)，
 * 这是 Chromium 内建行为，比外层猜测可靠得多。
 */
/**
 * 面板触摸桥：把「面板内部可滚动时的手势」保留给 WebView，只在到达边界时交给外层列表。
 *
 * ## 关键时序（真机调出来的）
 * - ACTION_DOWN：**必须立刻 requestDisallowIntercept(true)**。
 *   WebView 才能收到完整事件流；否则内层滚动与 DOM 点击都不会发生。
 * - ACTION_MOVE（首次超过 slop）：判定轴向一次：
 *   * 纵向且面板还能往该方向滚  -> 整轮锁给面板（保持 disallow=true）
 *   * 纵向但已到边界            -> 放行外层（disallow=false），自然衔接列表滚动
 *   * 横向                      -> 锁给面板（横向容器/标签栏需要连续事件流）
 * - 判定后不再反复切换，避免抖动吃惯性。
 */
internal class PanelScrollBridge(context: Context) : FrameLayout(context) {
    /** 面板此刻能否上下滚动。 */
    var verticalScrollProbe: (() -> Boolean)? = null

    /** 面板是否已到达纵向边界。dir=1 手指下滑查顶部，dir=-1 手指上滑查底部。 */
    var verticalEdgeProbe: ((Int) -> Boolean)? = null

    /** 落点判定：返回 null = 触点不在内层滚动区；true/false = 该滑动方向内层还能不能继续滚。 */
    var verticalZoneProbe: ((x: Float, y: Float, fingerDown: Boolean) -> Boolean?)? = null

    /** 这个容器里的 WebView 真正归属的 PanelMountState（onRelease 使用）。 */
    var ownerState: PanelMountState? = null

    var onTouchActiveChanged: ((Boolean) -> Unit)? = null

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var decided = false
    private var moveCount = 0
    private var lockedToPanel = false

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                decided = false
                lockedToPanel = false
                moveCount = 0
                onTouchActiveChanged?.invoke(true)
                // 先扣住：保证 WebView 收到完整事件流（内层滚动 + DOM 点击的前提）。
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                moveCount++
                if (!decided) {
                    val dx = kotlin.math.abs(ev.x - downX)
                    val dy = kotlin.math.abs(ev.y - downY)
                    if (dx > touchSlop || dy > touchSlop) {
                        decided = true
                        lockedToPanel = if (dx > dy) {
                            // 横向：交给面板里的横向容器
                            true
                        } else {
                            // 纵向：先看按下的位置是不是在内层滚动区里
                            val fingerDown = ev.y > downY
                            val zoneVerdict = verticalZoneProbe?.invoke(downX, downY, fingerDown)
                            if (zoneVerdict != null) {
                                // 在内层滚动区：还能朝这个方向滚就留给面板；已到顶/底就交还外层列表
                                zoneVerdict
                            } else {
                                // 不在内层滚动区：沿用原逻辑（整页能不能滚 + 是否到边界）
                                val canScroll = verticalScrollProbe?.invoke() == true
                                val atEdge = verticalEdgeProbe?.invoke(if (fingerDown) 1 else -1) == true
                                canScroll && !atEdge
                            }
                        }
                        parent?.requestDisallowInterceptTouchEvent(lockedToPanel)
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                // 诊断：确认 WebView 到底收到多少个 MOVE 事件
                runCatching {
                    TavernRuntimeManager.appendLog(
                        "debug",
                        "[gesture-probe] action=" + ev.actionMasked + " moveCount=" + moveCount +
                            " lockedToPanel=" + lockedToPanel,
                    )
                }
                decided = false
                lockedToPanel = false
                onTouchActiveChanged?.invoke(false)
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
        // 已判定交给面板：外层不许抢
        if (decided && lockedToPanel && disallowIntercept) {
            super.requestDisallowInterceptTouchEvent(true)
            return
        }
        // 已判定交给外层：不再被锁回去
        if (decided && !lockedToPanel) {
            super.requestDisallowInterceptTouchEvent(false)
            return
        }
        super.requestDisallowInterceptTouchEvent(disallowIntercept)
    }
}

internal enum class PanelUpdateAction {
    NO_OP,
    RELOAD_DOCUMENT,
    REMOUNT_IN_PLACE,
}

/** 面板挂载状态（WebView 页面就绪后注入 HTML；`mountedHtml` 使用 Compose `mutableStateOf` 响应式状态）。 */
internal class PanelMountState {
    @Volatile var entryFile: String = "panel.html"
    @Volatile var contextWrapper: MutableContextWrapper? = null
    // ── 宿主回调：由"当前存活的组合"通过 DisposableEffect 注册 ──
    @Volatile var heightSink: ((Int) -> Unit)? = null
    @Volatile var heightGetter: (() -> Int)? = null
    @Volatile var panelTouching: Boolean = false
    @Volatile var deferredTouchHeightDp: Int = -1
    /** JS 最近一次上报的高度(dp)。缓存命中时用来恢复高度，不依赖 PanelHeightCache 是否命中。 */
    @Volatile var lastReportedHeightDp: Int = 0

    // ── 内层纵向滚动区（JS 上报，Native 手势判定时同步读取）──
    @Volatile var innerZones: InnerScrollZones = InnerScrollZones.EMPTY
        private set

    fun updateInnerZones(json: String) {
        if (isDisposed) return
        runCatching {
            val o = JSONObject(json)
            val arr = o.getJSONArray("z")
            val data = FloatArray(arr.length() * 6)
            for (i in 0 until arr.length()) {
                val a = arr.getJSONArray(i)
                for (k in 0 until 6) data[i * 6 + k] = a.getDouble(k).toFloat()
            }
            innerZones = InnerScrollZones(o.optDouble("vw", 0.0).toFloat(), data)
        }
    }

    var webView: WebView? = null
        private set
    private var pageReady = false
    @Volatile
    var isDisposed: Boolean = false
        private set

    internal companion object {
        const val MAX_PAGE_LOAD_RETRIES = 3
        const val STREAMING_REMOUNT_COALESCE_MS = 48L
        val SCRIPT_TAG_RE = Regex("<script[\\s>]", RegexOption.IGNORE_CASE)
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    internal var clockMsProvider: () -> Long = {
        runCatching { android.os.SystemClock.uptimeMillis() }.getOrDefault(0L)
    }
    private var lastRemountTimestampMs: Long = -STREAMING_REMOUNT_COALESCE_MS
    private var coalescedRemountScheduled: Boolean = false
    private var pendingReadyProbeRunnable: Runnable? = null
    private val coalescedRemountRunnable = Runnable {
        coalescedRemountScheduled = false
        if (!isDisposed) {
            lastRemountTimestampMs = clockMsProvider()
            tryMount()
        }
    }

    fun scheduleReadyProbe(delayMs: Long = 220L, probe: () -> Unit) {
        cancelReadyProbe()
        if (isDisposed || pageReady || mounted) return
        val r = Runnable {
            pendingReadyProbeRunnable = null
            if (!isDisposed && !pageReady && !mounted) {
                probe()
            }
        }
        pendingReadyProbeRunnable = r
        runCatching { mainHandler.postDelayed(r, delayMs) }
    }

    fun cancelReadyProbe() {
        pendingReadyProbeRunnable?.let { r ->
            pendingReadyProbeRunnable = null
            runCatching { mainHandler.removeCallbacks(r) }
        }
    }

    fun flushPendingRemount() {
        if (coalescedRemountScheduled) {
            coalescedRemountScheduled = false
            runCatching { mainHandler.removeCallbacks(coalescedRemountRunnable) }
        }
        if (!isDisposed && pageReady && pendingHtml != null && pendingHtml != mountedHtml) {
            lastRemountTimestampMs = clockMsProvider()
            tryMount()
        }
    }

    private var everMounted = false
    private var lastReloadGen = 0
    private var pageLoadRetries = 0
    var reloadCount: Int = 0
        private set
    var inPlaceRemountCount: Int = 0
        private set
    var mountedHtml by mutableStateOf<String?>(null)
        private set
    var lastError by mutableStateOf<String?>(null)
    var resourcesSettled by mutableStateOf(false)
        private set
    var resourcesTimedOut by mutableStateOf(false)
        private set
    var renderReady by mutableStateOf(false)
        private set
    var renderReadyHeightPx: Int = 0
        private set
    @Volatile
    private var onRenderReadyListener: ((Int) -> Unit)? = null

    fun setOnRenderReadyListener(listener: ((Int) -> Unit)?) {
        onRenderReadyListener = listener
        if (listener != null && renderReady && !isDisposed) {
            listener(renderReadyHeightPx)
        }
    }

    fun markRenderReady(scrollHeightPx: Int) {
        if (isDisposed || !mounted) return
        renderReadyHeightPx = scrollHeightPx
        renderReady = true
        onRenderReadyListener?.invoke(scrollHeightPx)
    }

    fun markResourcesSettled(timedOut: Boolean) {
        if (isDisposed || !mounted) return
        resourcesTimedOut = timedOut
        resourcesSettled = true
    }

    private fun resetResourceSettleState() {
        resourcesSettled = false
        resourcesTimedOut = false
        renderReady = false
        renderReadyHeightPx = 0
    }

    fun reloadNow() {
        if (isDisposed) return
        cancelReadyProbe()
        if (coalescedRemountScheduled) {
            coalescedRemountScheduled = false
            runCatching { mainHandler.removeCallbacks(coalescedRemountRunnable) }
        }
        val wv = webView ?: return
        lastError = null
        resetResourceSettleState()
        pageLoadRetries = 0
        pageReady = false
        everMounted = false
        mountedHtml = null
        appliedForeground = null
        appliedKey = null
        appliedViewportPx = 0
        runCatching {
            wv.loadUrl(TavernRuntimeManager.BASE_URL + entryFile)
        }
    }

    fun decideUpdateAction(html: String, reloadGen: Int = lastReloadGen): PanelUpdateAction {
        val prev = mountedHtml
        if (!everMounted || prev == null || reloadGen != lastReloadGen) {
            everMounted = true
            lastReloadGen = reloadGen
            mountedHtml = html
            reloadCount++
            return PanelUpdateAction.RELOAD_DOCUMENT
        }
        if (html == prev) {
            return PanelUpdateAction.NO_OP
        }
        val hasScript = SCRIPT_TAG_RE.containsMatchIn(html) || SCRIPT_TAG_RE.containsMatchIn(prev)
        return if (hasScript) {
            mountedHtml = html
            reloadCount++
            PanelUpdateAction.RELOAD_DOCUMENT
        } else {
            mountedHtml = html
            inPlaceRemountCount++
            PanelUpdateAction.REMOUNT_IN_PLACE
        }
    }
    private var desiredInternalScroll: Boolean = false
    @Volatile
    private var pendingHtml: String? = null
    @Volatile
    private var pendingHtmlHash: Int = 0
    private var pendingForeground: String? = null
    private var appliedForeground: String? = null
    @Volatile
    private var pendingKey: String? = null
    private var appliedKey: String? = null
    private var appliedViewportPx: Int = 0
    private var pendingViewportPx: Int = 0

    fun currentPendingHtml(): String = pendingHtml ?: ""
    fun currentPendingHtmlHash(): Int = pendingHtmlHash
    fun currentPendingKey(): String = pendingKey ?: ""

    fun attach(wv: WebView) {
        isDisposed = false
        if (webView !== wv) {
            webView = wv
            pageReady = false
            everMounted = false
            mountedHtml = null
            resetResourceSettleState()
            appliedForeground = null
            appliedKey = null
            appliedViewportPx = 0
        }
    }

    fun onPageReady() {
        if (isDisposed) return
        cancelReadyProbe()
        pageReady = true
        tryMount()
    }

    fun tryMountIfNeeded() {
        if (!isDisposed && pageReady && !mounted) {
            tryMount()
        }
    }

    fun onHostRendererRestarted() {
        if (isDisposed) return
        val wv = webView ?: return
        if (mounted && pageReady) {
            runCatching {
                wv.evaluateJavascript(
                    "try{if(window.__rikkaSyncAfterHostRestart)window.__rikkaSyncAfterHostRestart();}catch(e){}",
                    null,
                )
            }
        } else {
            tryMountIfNeeded()
        }
    }

    fun setInternalScrollEnabled(scrollable: Boolean) {
        desiredInternalScroll = scrollable
        if (isDisposed) return
        val wv = webView ?: return
        wv.isVerticalScrollBarEnabled = scrollable
        if (!pageReady) return
        val overflowVal = if (scrollable) "auto" else "visible"
        runCatching {
            wv.evaluateJavascript(
                "try{" +
                    "document.documentElement.style.overflowY='$overflowVal';" +
                    "document.body.style.overflowY='$overflowVal';" +
                    "}catch(e){}",
                null,
            )
        }
    }

    val mounted: Boolean get() = mountedHtml != null

    fun onRuntimeMissing(): Boolean {
        if (isDisposed || pageReady || mounted) return false
        val wv = webView ?: return false
        if (pageLoadRetries >= MAX_PAGE_LOAD_RETRIES) {
            TavernRuntimeManager.appendLog(
                "error",
                "[panel] runtime still missing after $MAX_PAGE_LOAD_RETRIES retries key=$pendingKey; giving up",
            )
            return false
        }
        pageLoadRetries++
        pageReady = false
        everMounted = false
        mountedHtml = null
        resetResourceSettleState()
        appliedForeground = null
        appliedKey = null
        appliedViewportPx = 0
        return try {
            wv.loadUrl(TavernRuntimeManager.BASE_URL + entryFile)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun onWatchdogTimeout(): Boolean {
        if (isDisposed) return false
        val wv = webView ?: return false
        if (pageLoadRetries >= MAX_PAGE_LOAD_RETRIES) return false
        pageLoadRetries++
        resetResourceSettleState()
        if (pageReady && pendingHtml != null) {
            everMounted = false
            mountedHtml = null
            tryMount()
            return true
        }
        pageReady = false
        everMounted = false
        mountedHtml = null
        appliedForeground = null
        appliedKey = null
        appliedViewportPx = 0
        return try {
            wv.loadUrl(TavernRuntimeManager.BASE_URL + entryFile)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 冻结唤醒用：把「脚本执行后的真实 DOM 快照 HTML」作为挂载内容。
     * 与 [submit] 的区别是会强制重新挂载（即使 html 相同），因为旧 DOM 已被丢弃。
     */
    fun submitFrozen(exportedHtml: String, foregroundHex: String?, messageKey: String? = null, viewportPx: Int = 0) {
        if (isDisposed) return
        frozenMountHtml = exportedHtml
        pendingHtml = exportedHtml
        pendingHtmlHash = exportedHtml.hashCode()
        pendingForeground = foregroundHex
        pendingKey = messageKey
        if (viewportPx > 0) pendingViewportPx = viewportPx
        resetResourceSettleState()
        everMounted = false
        mountedHtml = null
        appliedForeground = null
        appliedKey = null
        appliedViewportPx = 0
        tryMount()
    }

    /** 清除冻结挂载内容，回到常规 html 挂载路径（回退用）。 */
    fun clearFrozenMount() {
        frozenMountHtml = null
    }

    @Volatile
    private var frozenMountHtml: String? = null

    fun submit(html: String, foregroundHex: String?, messageKey: String? = null, viewportPx: Int = 0) {
        if (isDisposed) return
        val isIdentical = html == pendingHtml && foregroundHex == pendingForeground && messageKey == pendingKey
        pendingHtml = html
        pendingHtmlHash = html.hashCode()
        pendingForeground = foregroundHex
        pendingKey = messageKey
        if (viewportPx > 0) pendingViewportPx = viewportPx
        if (isIdentical && mounted) return
        resetResourceSettleState()
        if (everMounted && pageReady) {
            val now = clockMsProvider()
            val elapsed = now - lastRemountTimestampMs
            if (elapsed in 0 until STREAMING_REMOUNT_COALESCE_MS) {
                if (!coalescedRemountScheduled) {
                    coalescedRemountScheduled = true
                    runCatching { mainHandler.postDelayed(coalescedRemountRunnable, STREAMING_REMOUNT_COALESCE_MS - elapsed) }
                }
                return
            }
            lastRemountTimestampMs = now
        }
        if (coalescedRemountScheduled) {
            coalescedRemountScheduled = false
            runCatching { mainHandler.removeCallbacks(coalescedRemountRunnable) }
        }
        tryMount()
    }

    fun onRendererGone() {
        cancelReadyProbe()
        if (coalescedRemountScheduled) {
            coalescedRemountScheduled = false
            runCatching { mainHandler.removeCallbacks(coalescedRemountRunnable) }
        }
        webView = null
        pageReady = false
        everMounted = false
        mountedHtml = null
        resetResourceSettleState()
        appliedForeground = null
        appliedKey = null
        appliedViewportPx = 0
    }

    private fun destroyWebViewOnMain(wv: WebView) {
        val doDestroy = {
            TavernRuntimeManager.unregisterAuxWebView(wv)
            try {
                wv.stopLoading()
                wv.loadUrl("about:blank")
                wv.destroy()
            } catch (_: Throwable) {
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            doDestroy()
        } else {
            mainHandler.post(doDestroy)
        }
    }

    fun release() {
        isDisposed = true
        cancelReadyProbe()
        coalescedRemountScheduled = false
        runCatching { mainHandler.removeCallbacks(coalescedRemountRunnable) }
        webView?.let { wv ->
            webView = null
            pageReady = false
            everMounted = false
            mountedHtml = null
            resetResourceSettleState()
            destroyWebViewOnMain(wv)
        }
    }

    /**
     * Dim 8：先异步执行 __rikkaDehydratePanel 并等待结果（或 250ms 主线程超时兜底），再在主线程安全销毁 WebView。
     */
    fun releaseAfterDehydrate(
        appContext: Context?,
        snapshotKey: String?,
        timeoutMs: Long = DehydrateThenReleaseCoordinator.DEFAULT_TIMEOUT_MS,
    ) {
        val wasMounted = everMounted
        isDisposed = true
        cancelReadyProbe()
        coalescedRemountScheduled = false
        runCatching { mainHandler.removeCallbacks(coalescedRemountRunnable) }
        val wv = webView ?: return
        webView = null
        pageReady = false
        everMounted = false
        mountedHtml = null
        resetResourceSettleState()

        if (!wasMounted || appContext == null || snapshotKey.isNullOrBlank()) {
            destroyWebViewOnMain(wv)
            return
        }

        DehydrateThenReleaseCoordinator.execute(
            timeoutMs = timeoutMs,
            evaluateDehydrate = { onResult ->
                val runEval = {
                    runCatching {
                        wv.evaluateJavascript(
                            "window.__rikkaDehydratePanel?window.__rikkaDehydratePanel():''",
                        ) { raw -> onResult(raw) }
                    }.onFailure { onResult(null) }
                }
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    runEval()
                } else {
                    mainHandler.post { runEval() }
                }
            },
            scheduleTimeout = { delayMs, onTimeout ->
                val r = Runnable { onTimeout() }
                mainHandler.postDelayed(r, delayMs)
                ({ mainHandler.removeCallbacks(r) })
            },
            runOnMain = { block ->
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    block()
                } else {
                    mainHandler.post(block)
                }
            },
            onDehydratePayload = { raw ->
                panelDehydrateScope.launch {
                    PanelFrozenStateStore.parseDehydratePayload(raw)?.let { (stateJson, exportedHtml) ->
                        PanelFrozenStateStore.save(appContext, snapshotKey, stateJson, exportedHtml)
                    }
                }
            },
            onFinalizeDestroy = {
                destroyWebViewOnMain(wv)
            },
        )
    }

    internal fun simulateMountForTest(html: String) {
        pageReady = true
        everMounted = true
        mountedHtml = html
        if (desiredInternalScroll) {
            setInternalScrollEnabled(true)
        }
    }

    private fun tryMount() {
        if (isDisposed) return
        val wv = webView ?: return
        val html = pendingHtml ?: return
        if (!pageReady) return
        val fg = pendingForeground
        if (fg != null && fg != appliedForeground) {
            appliedForeground = fg
            wv.evaluateJavascript(
                "document.documentElement.style.setProperty('--rikka-fg',${JSONObject.quote(fg)});",
                null,
            )
        }
        val key = pendingKey
        if (key != appliedKey) {
            appliedKey = key
            wv.evaluateJavascript(
                "window.__rikkaPanelMessageKey=" + JSONObject.quote(key ?: "") + ";",
                null,
            )
        }
        val viewportPx = pendingViewportPx
        if (viewportPx > 0 && viewportPx != appliedViewportPx) {
            appliedViewportPx = viewportPx
            wv.evaluateJavascript(
                "window.__rikkaViewportHeightPx=$viewportPx;" +
                    "try{document.documentElement.style.setProperty('--rikka-panel-vh','${viewportPx}px');}catch(e){}",
                null,
            )
        }

        if (html == mountedHtml) return
        if (everMounted) {
            val prevHtml = mountedHtml.orEmpty()
            val hasScript = Regex("<script[\\s>]", RegexOption.IGNORE_CASE).containsMatchIn(html) ||
                Regex("<script[\\s>]", RegexOption.IGNORE_CASE).containsMatchIn(prevHtml)
            if (hasScript) {
                reloadCount++
                everMounted = false
                mountedHtml = null
                appliedForeground = null
                appliedKey = null
                appliedViewportPx = 0
                pageReady = false
                try {
                    wv.loadUrl(TavernRuntimeManager.BASE_URL + entryFile)
                } catch (_: Throwable) {
                }
                return
            } else {
                inPlaceRemountCount++
                mountedHtml = html
                resetResourceSettleState()
                if (desiredInternalScroll) {
                    setInternalScrollEnabled(true)
                }
                val keyQuotedRemount = JSONObject.quote(key ?: "")
                val fgRemountStmt = pendingForeground?.let {
                    "document.documentElement.style.setProperty('--rikka-fg',${JSONObject.quote(it)});"
                }.orEmpty()
                wv.evaluateJavascript(
                    "try{" +
                        fgRemountStmt +
                        "window.__rikkaPanelMessageKey=$keyQuotedRemount;" +
                        "var __h=(window.RikkaPanel&&window.RikkaPanel.getPendingHtml)?String(window.RikkaPanel.getPendingHtml()||''):'';" +
                        "if(__h&&window.__rikkaPanelMount){window.__rikkaPanelMount(__h,'remount');}" +
                        "}catch(e){console.error('[panel] remount err',e);}",
                    null,
                )
                return
            }
        }
        everMounted = true
        mountedHtml = html
        resetResourceSettleState()
        if (desiredInternalScroll) {
            setInternalScrollEnabled(true)
        }
        TavernRuntimeManager.appendLog(
            "debug",
            "[panel] mount key=$key len=${html.length} retries=$pageLoadRetries",
        )
        val keyQuoted = JSONObject.quote(key ?: "")
        val fgMountStmt = pendingForeground?.let {
            "document.documentElement.style.setProperty('--rikka-fg',${JSONObject.quote(it)});"
        }.orEmpty()
        wv.evaluateJavascript(
            "try{" +
                fgMountStmt +
                "window.__rikkaPanelMessageKey=$keyQuoted;" +
                "var __h=(window.RikkaPanel&&window.RikkaPanel.getPendingHtml)?String(window.RikkaPanel.getPendingHtml()||''):'';" +
                "if(__h){window.__rikkaPanelMount?window.__rikkaPanelMount(__h):(window.__rikkaPanelPendingHtml=__h);}" +
                "}catch(e){console.error('[panel] mount err',e);}",
            null,
        )
    }
}

/** JS 上报的内层纵向滚动区。每个区域 6 个值：left, top, right, bottom, canUp, canDown（CSS px，视口坐标）。 */
internal class InnerScrollZones(
    val viewportCssWidth: Float,
    private val data: FloatArray,
) {
    /**
     * 返回 null = 落点不在任何内层滚动区；
     * true/false = 该滑动方向上内层还能不能继续滚（会沿着包含落点的祖先滚动区一路向外找，找到任何一个能滚的就返回 true）。
     * fingerDown=true 表示手指向下滑（内容回滚，看 canUp）；false 表示手指向上滑（看 canDown）。
     */
    fun canScrollAt(xCss: Float, yCss: Float, fingerDown: Boolean): Boolean? {
        var hit = false
        var i = data.size / 6 - 1 // JS 按文档顺序上报，后者更深，从最内层开始找
        while (i >= 0) {
            val b = i * 6
            if (xCss >= data[b] && xCss <= data[b + 2] && yCss >= data[b + 1] && yCss <= data[b + 3]) {
                hit = true
                val can = if (fingerDown) data[b + 4] else data[b + 5]
                if (can > 0f) return true
            }
            i--
        }
        return if (hit) false else null
    }

    companion object {
        val EMPTY = InnerScrollZones(0f, FloatArray(0))
    }
}

@Keep
internal class PanelBridge(
    private val handler: Handler,
    private val mountState: PanelMountState,
    private val onHeight: (Int) -> Unit,
) {
    private var firstMountLogged = false
    private var firstZonesLogged = false

    @JavascriptInterface
    fun onPanelRuntimeReady() {
        if (mountState.isDisposed) return
        handler.post {
            if (mountState.isDisposed) return@post
            TavernRuntimeManager.recordWebViewBootStage(
                hostType = "panel",
                hostId = mountState.currentPendingKey().ifEmpty { "anon" },
                stage = "runtime_ready",
                detail = "source=onPanelRuntimeReady",
            )
            mountState.onPageReady()
            mountState.tryMountIfNeeded()
        }
    }

    @JavascriptInterface
    fun onRenderReady(panelId: String, scrollHeight: Int) {
        if (mountState.isDisposed) return
        handler.post {
            if (mountState.isDisposed) return@post
            TavernRuntimeManager.appendLog(
                "debug",
                "[panel] onRenderReady panelId=$panelId scrollHeight=$scrollHeight",
            )
            mountState.markRenderReady(scrollHeight.coerceAtLeast(0))
        }
    }

    @JavascriptInterface
    fun onPanelClassProbed(contentHash: Int, className: String) {
        if (mountState.isDisposed) return
        val parsed = runCatching { PanelClass.valueOf(className.uppercase(Locale.US)) }.getOrNull() ?: return
        PanelClassificationCache.recordRuntimeClass(contentHash, parsed)
        TavernRuntimeManager.appendLog(
            "debug",
            "[panel-class] runtime probe hash=$contentHash class=$parsed",
        )
    }

    @JavascriptInterface
    fun onPanelResourcesSettled(timedOut: Boolean) {
        if (mountState.isDisposed) return
        handler.post {
            if (mountState.isDisposed) return@post
            TavernRuntimeManager.recordWebViewBootStage(
                hostType = "panel",
                hostId = mountState.currentPendingKey().ifEmpty { "anon" },
                stage = "resources_settled",
                detail = if (timedOut) "timed_out=true (仍有图片/字体/脚本在加载)" else "complete",
            )
            mountState.markResourcesSettled(timedOut)
        }
    }

    @JavascriptInterface
    fun panelResize(height: Int) {
        if (mountState.isDisposed) return
        handler.post {
            if (mountState.isDisposed) return@post
            if (height > 0 && !firstMountLogged) {
                firstMountLogged = true
                TavernRuntimeManager.recordWebViewBootStage(
                    hostType = "panel",
                    hostId = mountState.currentPendingKey().ifEmpty { "anon" },
                    stage = "first_panel_mount",
                    detail = "height=${height}dp",
                )
            }
            TavernRuntimeManager.appendLog("debug", "[panel] resize h=$height")
            val clampedHeight = height.coerceIn(0, 2_000_000)
            onHeight(clampedHeight)
            mountState.lastReportedHeightDp = clampedHeight
        }
    }

    @JavascriptInterface
    fun onInnerVScrollZones(json: String) {
        if (mountState.isDisposed) return
        mountState.updateInnerZones(json)
        if (!firstZonesLogged) {
            firstZonesLogged = true
            TavernRuntimeManager.appendLog(
                "debug",
                "[panel] inner-zones key=" + mountState.currentPendingKey() + " json=" + json.take(260),
            )
        }
    }

    @JavascriptInterface
    fun getPendingHtml(): String = if (mountState.isDisposed) "" else mountState.currentPendingHtml()

    @JavascriptInterface
    fun getPendingKey(): String = if (mountState.isDisposed) "" else mountState.currentPendingKey()

    @JavascriptInterface
    fun log(level: String, message: String) {
        if (mountState.isDisposed) return
        TavernRuntimeManager.appendLog(level, "[panel] $message")
    }

    @JavascriptInterface
    fun onPanelError(message: String) {
        if (mountState.isDisposed) return
        handler.post {
            if (!mountState.isDisposed) {
                mountState.lastError = message
            }
        }
        TavernRuntimeManager.appendLog("error", "[panel] $message")
    }
}
