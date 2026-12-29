package me.rerere.rikkahub.ui.components.message

import android.app.ActivityManager
import android.content.Context
import android.content.MutableContextWrapper
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.rerere.rikkahub.data.datastore.WebViewPerfMode
import me.rerere.rikkahub.data.st.runtime.TavernRuntimeManager

/**
 * 全局活跃面板 WebView 实例池（LRU 上限控制）：
 * - Android 所有 WebView 共享单渲染进程 `CrRendererMain`，当会话中同时挂载过多重度 HTML/Canvas/iframe 面板时，
 *   极易耗尽 Native/GPU 内存引发 `RenderProcessGone` 或整进程 `SIGABRT` 闪退。
 * - 本池将同时存活的面板 WebView 严格限制在 [MAX_ACTIVE_PANEL_WEBVIEWS]（默认 3 个）以内；
 * - 当第 4 个新面板挂载时，自动淘汰最早挂载的历史面板 WebView。
 */
/**
 * 面板活跃池淘汰优先级（数值越大越不容易被淘汰）：
 * 1. [INTERACTING] 正在被触摸/操作：不淘汰
 * 2. [LATEST_FLOOR] 最新一楼：不淘汰
 * 3. [VISIBLE] 屏幕内可见：不淘汰
 * 4. [ADJACENT_OFFSCREEN] 屏幕外相邻
 * 5. [BACKGROUND] 其余历史楼层
 */
internal enum class PanelPoolPriority(val rank: Int) {
    BACKGROUND(0),
    ADJACENT_OFFSCREEN(1),
    VISIBLE(2),
    LATEST_FLOOR(3),
    INTERACTING(4),
}

internal object ActivePanelWebViewPool {
    // 保留原有公开预算常量（既有回归测试依赖它们）；实际运行使用内存分级或手动覆盖预算。
    const val MAX_ACTIVE_PANEL_WEBVIEWS = 3
    const val LIVE_QUIESCENT_MAX_ACTIVE_WEBVIEWS = 4
    const val DEFAULT_SAFE_MAX_ACTIVE_WEBVIEWS = 6

    const val RUNTIME_SAFE_MAX_ACTIVE_WEBVIEWS = 3
    const val RUNTIME_HIBERNATE_MAX_ACTIVE_WEBVIEWS = 2
    const val RUNTIME_LIVE_MAX_ACTIVE_WEBVIEWS = 3

    // 阶段 1 新增常量：硬上限 16，按设备总内存分级（初值，待真机实测微调）
    const val HARD_MAX_ACTIVE_WEBVIEWS = 16
    const val DEFAULT_TARGET_ACTIVE_WEBVIEWS = 8
    const val MEM_TIER_HIGH_LIMIT = 16
    const val MEM_TIER_MID_LIMIT = 8
    const val MEM_TIER_LOW_LIMIT = 4
    const val MEM_TIER_HIGH_THRESHOLD_BYTES = 10_500_000_000L
    const val MEM_TIER_MID_THRESHOLD_BYTES = 6_800_000_000L

    @Volatile
    private var cachedTotalMemBytes: Long = -1L

    fun detectDeviceTotalMemBytes(context: Context): Long {
        val cached = cachedTotalMemBytes
        if (cached > 0L) return cached
        val detected = runCatching {
            val am = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val info = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(info)
            info.totalMem
        }.getOrDefault(0L)
        if (detected > 0L) {
            cachedTotalMemBytes = detected
        }
        return detected
    }

    fun resolveMemoryTierMaxActive(totalMemBytes: Long, userOverride: Int = 0): Int {
        if (userOverride > 0) {
            return userOverride.coerceIn(1, HARD_MAX_ACTIVE_WEBVIEWS)
        }
        return when {
            totalMemBytes >= MEM_TIER_HIGH_THRESHOLD_BYTES -> MEM_TIER_HIGH_LIMIT
            totalMemBytes >= MEM_TIER_MID_THRESHOLD_BYTES -> MEM_TIER_MID_LIMIT
            else -> MEM_TIER_LOW_LIMIT
        }
    }

    fun resolveEffectiveMaxActive(
        totalMemBytes: Long,
        perfEnabled: Boolean,
        perfMode: WebViewPerfMode,
        userOverride: Int = 0,
    ): Int {
        if (userOverride > 0) {
            return userOverride.coerceIn(1, HARD_MAX_ACTIVE_WEBVIEWS)
        }
        val tierLimit = resolveMemoryTierMaxActive(totalMemBytes, 0)
        // 方案一（HIBERNATE_POOL，默认模式）此前被 RUNTIME_HIBERNATE_MAX_ACTIVE_WEBVIEWS(=2) 硬压，
        // 导致内存分级对它完全无效 —— 12GB 机器也只有 2 个活跃面板，达不到计划第 4 节「默认 6~8 个」。
        // 现改为：方案一同样接受内存分级上限；仅在低内存档（4 个）时再收紧到 2，保住小内存机的安全边际。
        return when {
            perfEnabled && perfMode == WebViewPerfMode.HIBERNATE_POOL ->
                if (tierLimit <= MEM_TIER_LOW_LIMIT) {
                    minOf(tierLimit, RUNTIME_HIBERNATE_MAX_ACTIVE_WEBVIEWS)
                } else {
                    tierLimit
                }
            else -> tierLimit
        }
    }
    data class PoolStats(
        val activeCount: Int,
        val peakActiveCount: Int,
        val evictionCount: Long,
        val renderProcessGoneCount: Long,
        val lastLimit: Int,
    )

    private val lock = Any()
    private val lruKeys = java.util.LinkedHashSet<String>()
    private val priorities = HashMap<String, PanelPoolPriority>()
    private val staticYieldFlags = HashMap<String, Boolean>()
    private val pinnedLiveKeys = HashSet<String>()
    private val renderProcessEpochDedup = RenderProcessEpochDeduplicator()
    private val _activeKeysFlow = MutableStateFlow<Set<String>>(emptySet())
    val activeKeysFlow: StateFlow<Set<String>> = _activeKeysFlow.asStateFlow()
    private var peakActiveCount: Int = 0
    private var evictionCount: Long = 0L
    private var renderProcessGoneCount: Long = 0L
    private var lastLimit: Int = RUNTIME_SAFE_MAX_ACTIVE_WEBVIEWS

    fun stats(): PoolStats = synchronized(lock) {
        PoolStats(
            activeCount = lruKeys.size,
            peakActiveCount = peakActiveCount,
            evictionCount = evictionCount,
            renderProcessGoneCount = renderProcessGoneCount,
            lastLimit = lastLimit,
        )
    }

    /** 路线 ②：标记正在输入（IME 聚焦）或播放音视频的面板，单活淘汰时优先保护不销毁。 */
    fun setPinnedLive(key: String, pinned: Boolean) {
        synchronized(lock) {
            if (pinned) pinnedLiveKeys.add(key) else pinnedLiveKeys.remove(key)
        }
    }

    fun recordRenderProcessGone(key: String?, didCrash: Boolean, priority: Int) {
        val isNewEpoch = renderProcessEpochDedup.tryBeginEpoch()
        if (isNewEpoch && !didCrash) {
            Android17MemoryGuard.markTransientLowMemoryDowngrade()
        }
        val snapshot = synchronized(lock) {
            renderProcessGoneCount++
            PoolStats(lruKeys.size, peakActiveCount, evictionCount, renderProcessGoneCount, lastLimit)
        }
        runCatching {
            TavernRuntimeManager.appendLog(
                "error",
                "[panel-pool] renderProcessGone key=$key didCrash=$didCrash priority=$priority " +
                    "active=${snapshot.activeCount}/${snapshot.lastLimit} peak=${snapshot.peakActiveCount} " +
                    "evictions=${snapshot.evictionCount} goneCount=${snapshot.renderProcessGoneCount}",
            )
        }
    }

    fun acquire(
        key: String,
        maxActive: Int = MAX_ACTIVE_PANEL_WEBVIEWS,
        priority: PanelPoolPriority = PanelPoolPriority.BACKGROUND,
        staticYield: Boolean = false,
        forceSingleActiveEvict: Boolean = false,
    ) {
        val limit = maxActive.coerceIn(1, HARD_MAX_ACTIVE_WEBVIEWS)
        synchronized(lock) {
            lastLimit = limit
            lruKeys.remove(key)
            lruKeys.add(key)
            priorities[key] = priority
            staticYieldFlags[key] = staticYield
            while (lruKeys.size > limit) {
                val hardExceeded = lruKeys.size > HARD_MAX_ACTIVE_WEBVIEWS
                val singleActiveEvict = forceSingleActiveEvict && limit == 1
                var victim: String? = null
                var victimRank = Int.MAX_VALUE
                var victimStaticYield = false
                for (candidate in lruKeys) {
                    if (candidate == key) continue
                    val p = priorities[candidate] ?: PanelPoolPriority.BACKGROUND
                    val isStatic = staticYieldFlags[candidate] == true
                    val isPinned = candidate in pinnedLiveKeys
                    if (singleActiveEvict) {
                        if (isPinned && !hardExceeded) continue
                    } else {
                        // 正常超限时跳过正在交互/最新楼/屏幕内可见的非静态受保护面板；静态无脚本块在饱和时允许优先让位
                        if (!hardExceeded && p.rank >= PanelPoolPriority.VISIBLE.rank && !isStatic) continue
                        if (hardExceeded && p == PanelPoolPriority.INTERACTING) continue
                    }
                    val betterVictim = when {
                        victim == null -> true
                        p.rank < victimRank -> true
                        p.rank == victimRank && isStatic && !victimStaticYield -> true
                        else -> false
                    }
                    if (betterVictim) {
                        victimRank = p.rank
                        victimStaticYield = isStatic
                        victim = candidate
                        if (victimRank == PanelPoolPriority.BACKGROUND.rank && victimStaticYield) break
                    }
                }
                if (victim == null) break
                lruKeys.remove(victim)
                val evictedPriority = priorities.remove(victim) ?: PanelPoolPriority.BACKGROUND
                staticYieldFlags.remove(victim)
                pinnedLiveKeys.remove(victim)
                evictionCount++
                DetachedPanelWebViewCache.evictAndDestroy(victim)
                runCatching {
                    TavernRuntimeManager.appendLog(
                        "info",
                        "[panel-pool] evicted panel WebView key=$victim priority=$evictedPriority " +
                            "(active=${lruKeys.size}/$limit singleActive=$singleActiveEvict peak=$peakActiveCount evictions=$evictionCount gone=$renderProcessGoneCount)",
                    )
                }
            }
            if (lruKeys.size > peakActiveCount) {
                peakActiveCount = lruKeys.size
            }
            _activeKeysFlow.value = lruKeys.toSet()
            runCatching {
                TavernRuntimeManager.appendLog(
                    "debug",
                    "[panel-pool] acquire key=$key priority=$priority active=${lruKeys.size}/$limit " +
                        "peak=$peakActiveCount evictions=$evictionCount gone=$renderProcessGoneCount",
                )
            }
        }
    }

    fun updatePriority(key: String, priority: PanelPoolPriority) {
        synchronized(lock) {
            if (key in lruKeys) {
                priorities[key] = priority
            }
        }
    }

    fun priorityOf(key: String): PanelPoolPriority = synchronized(lock) {
        priorities[key] ?: PanelPoolPriority.BACKGROUND
    }

    fun touch(key: String) {
        synchronized(lock) {
            if (key in lruKeys) {
                lruKeys.remove(key)
                lruKeys.add(key)
                _activeKeysFlow.value = lruKeys.toSet()
            }
        }
    }

    fun release(key: String) {
        synchronized(lock) {
            priorities.remove(key)
            staticYieldFlags.remove(key)
            pinnedLiveKeys.remove(key)
            if (lruKeys.remove(key)) {
                _activeKeysFlow.value = lruKeys.toSet()
            }
        }
    }

    fun activeCount(): Int = synchronized(lock) { lruKeys.size }

    fun clearAll() {
        synchronized(lock) {
            lruKeys.clear()
            priorities.clear()
            staticYieldFlags.clear()
            pinnedLiveKeys.clear()
            renderProcessEpochDedup.reset()
            _activeKeysFlow.value = emptySet()
        }
        DetachedPanelWebViewCache.clearAll()
    }

    internal fun resetForTest() {
        synchronized(lock) {
            peakActiveCount = 0
            evictionCount = 0L
            renderProcessGoneCount = 0L
            lastLimit = RUNTIME_SAFE_MAX_ACTIVE_WEBVIEWS
        }
        clearAll()
    }
}

/**
 * 离屏面板 WebView 保活复用池（解决「从聊天页进入偏好设置再返回，或在方案一/二/三之间切换时，面板每次都重新渲染」的问题）：
 * - 当 `MessageHtmlBlock` 因页面导航（ChatPage -> Settings -> ChatPage）、LazyColumn 短暂滑出屏幕、或从方案三切回方案一/二而执行 `onRelease` 时，
 *   不再立即销毁 `WebView`，而是将其从父容器解绑并存入本 LRU 缓存（最多保留 4 个最近渲染完成的面板实例）；
 * - 当再次回到该楼层或切回方案一/二时，`AndroidView(factory)` 直接取回已挂载完成的 `PanelScrollBridge` 与 `PanelMountState`，
 *   0ms 原地恢复显示，彻底杜绝无谓的二次重渲染！
 */
internal object DetachedPanelWebViewCache {
    // 离屏保活上限。原值 2 太小：滚动时滑出屏幕的面板会立刻被挤出，
    // 回到屏幕就退化成"已自动休眠"卡片（真机已复现）。
    // 现按内存分级动态设定（见 detachedCapFor）。
    private const val MAX_DETACHED_WEBVIEWS = 2

    /** 动态上限：高内存设备可保活更多离屏面板。 */
    @Volatile
    var dynamicMaxDetached: Int = 2

    internal fun effectiveMaxDetached(): Int =
        dynamicMaxDetached.coerceIn(1, ActivePanelWebViewPool.MEM_TIER_HIGH_LIMIT)

    @Volatile
    var offscreenPauseEnabled: Boolean = true

    internal class CachedPanelEntry(
        val key: String,
        val container: FrameLayout,
        val mountState: PanelMountState,
        val snapshotKey: String? = null,
        val appContext: Context? = null,
        val contextWrapper: MutableContextWrapper? = null,
    )

    private val lock = Any()
    private val map = java.util.LinkedHashMap<String, CachedPanelEntry>(8, 0.75f, true)

    fun has(key: String): Boolean = synchronized(lock) {
        val entry = map[key] ?: return false
        !entry.mountState.isDisposed && entry.mountState.webView != null
    }

    fun getMountState(key: String): PanelMountState? = synchronized(lock) {
        val entry = map[key] ?: return null
        if (entry.mountState.isDisposed || entry.mountState.webView == null) {
            map.remove(key)
            null
        } else {
            entry.mountState
        }
    }

    fun takeContainer(key: String, activityContext: Context? = null): CachedPanelEntry? = synchronized(lock) {
        // 取走即移出离屏池：容器从此归调用方的组合所有，不再参与离屏 LRU 淘汰。
        // 原先用 map[key] 取出后条目仍留在池里，别的面板 park 触发淘汰时，
        // 可能把"屏幕上正在显示"的 WebView release() 掉，UI 就会永远转圈。
        val entry = map.remove(key) ?: return null
        if (entry.mountState.isDisposed || entry.mountState.webView == null) {
            return null
        }
        runCatching {
            (entry.container.parent as? ViewGroup)?.removeView(entry.container)
        }
        if (activityContext != null) {
            runCatching { entry.contextWrapper?.baseContext = activityContext }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                entry.mountState.webView?.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_BOUND, true)
            }
        }
        // 与 parkContainer 的 onPause() 配对恢复该面板自身的渲染与动画/rAF，并触发重排重绘防空白帧。
        runCatching {
            entry.mountState.webView?.onResume()
            entry.mountState.webView?.invalidate()
            entry.container.requestLayout()
        }
        runCatching {
            entry.mountState.webView?.evaluateJavascript(
                "try{if(window.__rikkaResumeOffscreen)window.__rikkaResumeOffscreen();if(window.__rikkaPanelAwaitSettled)window.__rikkaPanelAwaitSettled();}catch(e){}",
                null,
            )
        }
        entry
    }

    fun parkContainer(
        key: String,
        container: FrameLayout,
        mountState: PanelMountState,
        snapshotKey: String? = null,
        appContext: Context? = null,
        contextWrapper: MutableContextWrapper? = null,
    ) {
        if (mountState.isDisposed || mountState.webView == null) return
        val evictedList = mutableListOf<CachedPanelEntry>()
        synchronized(lock) {
            runCatching {
                (container.parent as? ViewGroup)?.removeView(container)
            }
            // 离屏复归 applicationContext，彻底杜绝全局缓存持有 Activity 引用泄漏
            runCatching {
                val safeAppCtx = appContext?.applicationContext ?: contextWrapper?.applicationContext
                if (safeAppCtx != null) {
                    contextWrapper?.baseContext = safeAppCtx
                }
            }
            val previous = map.put(
                key,
                CachedPanelEntry(
                    key = key,
                    container = container,
                    mountState = mountState,
                    snapshotKey = snapshotKey,
                    appContext = appContext,
                    contextWrapper = contextWrapper,
                ),
            )
            if (previous != null && previous.container !== container) {
                // 同 key 之前还停着另一个容器（重叠组合的遗留）。直接覆盖会让它的 WebView 泄漏，
                // 交给下面统一的 evictedList 释放。
                evictedList += previous
            }
            // 离屏立即暂停该面板自身的定时器/动画/媒体，减少多个 WebView 同时占用主线程。
            //
            // 边界说明（已按官方文档核实，勿改口径）：
            // WebView.onPause() 的契约是"best-effort 暂停可安全暂停的处理"，官方明确写着
            // **does not pause JavaScript；要全局停 JS 定时器必须用 pauseTimers()**。
            // 本工程从未调用 pauseTimers()/resumeTimers()，因此这里**不会**影响同进程其他
            // WebView（包括主运行时）的 setTimeout/Promise。
            // 曾被怀疑为「上游收不到请求」的根因，但该因果链与官方文档冲突，已排除。
            if (offscreenPauseEnabled) {
                runCatching {
                    mountState.webView?.evaluateJavascript(
                        "try{if(window.__rikkaPauseOffscreen)window.__rikkaPauseOffscreen();}catch(e){}",
                        null,
                    )
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching {
                    mountState.webView?.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_WAIVED, true)
                }
            }
            runCatching { mountState.webView?.onPause() }
            while (map.size > effectiveMaxDetached()) {
                val it = map.entries.iterator()
                if (!it.hasNext()) break
                val oldest = it.next().value
                it.remove()
                if (oldest.key != key) {
                    evictedList += oldest
                }
            }
        }
        evictedList.forEach { old ->
            ActivePanelWebViewPool.release(old.key)
            runCatching {
                (old.container.parent as? ViewGroup)?.removeView(old.container)
                old.mountState.releaseAfterDehydrate(old.appContext, old.snapshotKey)
            }
        }
    }

    fun size(): Int = synchronized(lock) { map.size }

    fun evictAndDestroy(key: String) {
        val removed = synchronized(lock) { map.remove(key) } ?: return
        Handler(Looper.getMainLooper()).post {
            runCatching {
                (removed.container.parent as? ViewGroup)?.removeView(removed.container)
                removed.mountState.releaseAfterDehydrate(removed.appContext, removed.snapshotKey)
            }
        }
    }

    fun clearAll() {
        val removedList = synchronized(lock) {
            val all = map.values.toList()
            map.clear()
            all
        }
        if (removedList.isEmpty()) return
        removedList.forEach { removed ->
            ActivePanelWebViewPool.release(removed.key)
        }
        Handler(Looper.getMainLooper()).post {
            removedList.forEach { removed ->
                runCatching {
                    (removed.container.parent as? ViewGroup)?.removeView(removed.container)
                    removed.mountState.releaseAfterDehydrate(removed.appContext, removed.snapshotKey)
                }
            }
        }
    }
}

