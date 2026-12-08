package me.rerere.rikkahub.ui.components.message

import android.content.Context
import android.content.MutableContextWrapper
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import android.webkit.WebViewClient
import me.rerere.rikkahub.data.st.runtime.TavernRuntimeManager

/**
 * 方案二（设置开关控制，默认关闭）：纯净 WebView 预热温池。
 *
 * 设计要点：
 * 1. 仅存放**全新空载**的 `WebView(MutableContextWrapper(appContext))`，绝不回收带角色卡脏全局态的旧实例，
 *    彻底避免跨卡片 `window` 变量污染；
 * 2. 池内每一个空载实例在创建瞬间即绑定 `SafeWarmWebViewClient`（100% 覆写 `onRenderProcessGone` 返回 `true`）
 *    并降级为 `RENDERER_PRIORITY_WAIVED`，杜绝未覆写回调导致的宿主连坐闪退；
 * 3. 当用户关闭开关、`onTrimMemory` 触发或 Android 17 `AnonSwap` 审计降档时，立即 `drain()` 清空，保证零常驻底噪。
 */
internal object WarmWebViewPool {
    internal data class WarmEntry(
        val webView: WebView,
        val contextWrapper: MutableContextWrapper,
    )

    private val lock = Any()
    private val pool = ArrayDeque<WarmEntry>()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    var enabled: Boolean = false

    fun targetCapacity(totalMemBytes: Long): Int {
        if (!enabled || Android17MemoryGuard.isBudgetDowngraded) return 0
        return when {
            totalMemBytes >= ActivePanelWebViewPool.MEM_TIER_HIGH_THRESHOLD_BYTES -> 2
            totalMemBytes >= ActivePanelWebViewPool.MEM_TIER_MID_THRESHOLD_BYTES -> 1
            else -> 0
        }
    }

    fun size(): Int = synchronized(lock) { pool.size }

    /**
     * 尝试从温池借出一个纯净预热 WebView，并把其 `MutableContextWrapper.baseContext` 切换至当前宿主上下文。
     */
    fun acquireOrCreate(activityContext: Context): WarmEntry {
        val pooled = synchronized(lock) {
            if (pool.isNotEmpty()) pool.removeFirst() else null
        }
        if (pooled != null) {
            pooled.contextWrapper.baseContext = activityContext
            runCatching { pooled.webView.onResume() }
            return pooled
        }
        val wrapper = MutableContextWrapper(activityContext)
        val wv = createBaseWebView(wrapper)
        return WarmEntry(webView = wv, contextWrapper = wrapper)
    }

    /**
     * 在主线程空闲时按目标容量补足 1 个纯净空载实例（仅在开关开启且未触发低内存降档时生效）。
     */
    fun scheduleWarmUp(context: Context) {
        if (!enabled || Android17MemoryGuard.isBudgetDowngraded) return
        val appCtx = context.applicationContext
        val totalMem = ActivePanelWebViewPool.detectDeviceTotalMemBytes(appCtx)
        val cap = targetCapacity(totalMem)
        if (cap <= 0) return
        synchronized(lock) {
            if (pool.size >= cap) return
        }
        mainHandler.postDelayed({
            if (!enabled || Android17MemoryGuard.isBudgetDowngraded) return@postDelayed
            synchronized(lock) {
                if (pool.size >= cap) return@postDelayed
            }
            runCatching {
                val wrapper = MutableContextWrapper(appCtx)
                val wv = createBaseWebView(wrapper)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_WAIVED, true)
                }
                wv.onPause()
                val entry = WarmEntry(webView = wv, contextWrapper = wrapper)
                val accepted = synchronized(lock) {
                    if (enabled && !Android17MemoryGuard.isBudgetDowngraded && pool.size < cap) {
                        pool.addLast(entry)
                        true
                    } else {
                        false
                    }
                }
                if (!accepted) {
                    destroyEntryOnMain(entry)
                }
            }
        }, 350L)
    }

    fun drain() {
        val drained = synchronized(lock) {
            val all = pool.toList()
            pool.clear()
            all
        }
        if (drained.isEmpty()) return
        val releaseAll = {
            drained.forEach { destroyEntryOnMain(it) }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            releaseAll()
        } else {
            mainHandler.post(releaseAll)
        }
    }

    private fun createBaseWebView(wrapper: MutableContextWrapper): WebView {
        return WebView(wrapper).apply {
            setLayerType(View.LAYER_TYPE_NONE, null)
            webViewClient = object : WebViewClient() {
                override fun onRenderProcessGone(
                    view: WebView,
                    detail: RenderProcessGoneDetail?,
                ): Boolean {
                    removeEntryByWebView(view)
                    runCatching {
                        (view.parent as? ViewGroup)?.removeView(view)
                        view.destroy()
                    }
                    TavernRuntimeManager.appendLog(
                        "warn",
                        "[warm-pool] idle warm WebView renderer gone, safely destroyed",
                    )
                    return true
                }
            }
        }
    }

    private fun removeEntryByWebView(target: WebView) {
        synchronized(lock) {
            val it = pool.iterator()
            while (it.hasNext()) {
                if (it.next().webView === target) {
                    it.remove()
                    break
                }
            }
        }
    }

    private fun destroyEntryOnMain(entry: WarmEntry) {
        runCatching {
            entry.contextWrapper.baseContext = entry.contextWrapper.applicationContext
            (entry.webView.parent as? ViewGroup)?.removeView(entry.webView)
            entry.webView.stopLoading()
            entry.webView.loadUrl("about:blank")
            entry.webView.destroy()
        }
    }
}
