package me.rerere.rikkahub.ui.components.message

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkahub.data.st.runtime.TavernRuntimeManager

/**
 * 面板分步加载阶段状态（驱动 `PanelLoadingPlaceholderCard` 显示明确进度文案）。
 */
sealed interface PanelLoadStage {
    data class Queued(val panelTitle: String, val position: Int, val totalQueued: Int) : PanelLoadStage
    data class WaitingHost(val panelTitle: String) : PanelLoadStage
    data class LoadingWebView(val panelTitle: String) : PanelLoadStage
    data class MountingDom(val panelTitle: String) : PanelLoadStage
    data class WaitingVars(val panelTitle: String) : PanelLoadStage
    data class ResourcesLoading(val panelTitle: String) : PanelLoadStage
    data object Ready : PanelLoadStage
}

/**
 * 全局 WebView 面板串行分步加载调度器：
 * - 主运行时优先屏障：等待 `TavernRuntimeManager.isPageReady`（最多 1500ms 超时自动放行）；
 * - 串行单令牌放行：同一时刻只允许 1 个面板实例化 WebView 并加载 `panel.html`；
 * - 单面板完成后留出 60ms 帧间冷却间隔，彻底避免多个 WebView 同帧哄抢 `CrRendererMain`。
 */
internal object TavernPanelLoadScheduler {
    const val HOST_READY_WAIT_MAX_MS = 800L
    /**
     * 单面板占用渲染槽位的超时。
     *
     * 语义：等待该面板「首次上报高度」(markDone)，之后立刻轮转给队列下一项。
     * 原值 2500ms 对重型角色卡够用，但一个卡死面板会把后续全部堵满 2.5 秒，
     * 连续滑过多个楼层时表现为"一直转圈"。
     *
     * 因此拆成两档：普通内容 1200ms 让位更积极；BIG（角色卡大面板）保留 2500ms 的容错。
     */
    const val SINGLE_PANEL_TIMEOUT_MS = 1200L
    const val SINGLE_PANEL_TIMEOUT_HEAVY_MS = 2500L
    const val INTER_PANEL_COOLDOWN_MS = 16L

    /**
     * 待加载队列上限。
     *
     * 背景：加载是严格串行的（同一时刻只允许 1 个面板），每面板最长占 2.5s 超时窗口。
     * 快速滑过 10 个楼层时若全部入队，最坏要排队 25 秒 —— 用户看到的就是「一直加载」。
     * 但排太久的楼层在真正轮到它时用户早已滑走，加载它纯属浪费。
     * 因此限制队列长度，超出的请求直接放行（不加载），由快照/占位卡片兜底。
     */
    // 队列上限：真机实测 3 太小 —— 正常滚动时可见楼层就可能同时 4~5 个，
    // 被丢弃的请求会一直停在"正在排队加载"的占位卡片上，观感比慢更差。
    // 放宽到 6，仍能在快速滑动时抑制无限排队。
    const val MAX_PENDING_QUEUE = 24
    const val SCROLL_SETTLE_DELAY_MS = 150L

    data class QueueRequest(
        val key: String,
        val title: String,
        /** 重型面板（如角色卡大面板）给更宽松的槽位超时。 */
        val heavy: Boolean = false,
        /** 是否因队列超长被丢弃（丢弃后应短暂等待再重排，而不是假装已获槽位）。 */
        @Volatile
        var dropped: Boolean = false,
        val gate: CompletableDeferred<Unit> = CompletableDeferred(),
        val done: CompletableDeferred<Unit> = CompletableDeferred(),
    )

    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val pendingQueue = ArrayDeque<QueueRequest>()
    private var activeRequest: QueueRequest? = null
    private var pumpJob: Job? = null

    private val _queueSnapshot = MutableStateFlow<List<String>>(emptyList())
    val queueSnapshot: StateFlow<List<String>> = _queueSnapshot.asStateFlow()

    @Volatile
    var hostReadyProvider: () -> Boolean = { TavernRuntimeManager.isPageReady }

    @Volatile
    var cooldownMsOverride: Long? = null

    @Volatile
    var scrollDeferEnabled: Boolean = true

    @Volatile
    private var lastScrollStoppedAtMs: Long = 0L

    private val _isListScrollingFlow = MutableStateFlow(false)
    val isListScrollingFlow: StateFlow<Boolean> = _isListScrollingFlow.asStateFlow()

    fun setListScrolling(scrolling: Boolean) {
        if (!scrolling && _isListScrollingFlow.value) {
            lastScrollStoppedAtMs = runCatching { android.os.SystemClock.uptimeMillis() }.getOrDefault(0L)
        }
        _isListScrollingFlow.value = scrolling
    }

    fun enqueue(
        key: String,
        title: String,
        prioritize: Boolean = false,
        heavy: Boolean = false,
    ): QueueRequest {
        val req: QueueRequest
        synchronized(lock) {
            val active = activeRequest
            if (active != null && active.key == key) {
                return active
            }
            val existingIdx = pendingQueue.indexOfFirst { it.key == key }
            if (existingIdx >= 0) {
                val existing = pendingQueue.removeAt(existingIdx)
                if (prioritize) {
                    pendingQueue.addFirst(existing)
                } else {
                    pendingQueue.addLast(existing)
                }
                publishSnapshotLocked()
                EnsurePumpLocked()
                return existing
            }
            req = QueueRequest(key = key, title = title, heavy = heavy)
            if (prioritize) {
                pendingQueue.addFirst(req)
            } else {
                pendingQueue.addLast(req)
            }
            // 队列超长时丢弃队尾（最老、最可能已被用户滑过）的请求。
            // 被丢弃者直接放行 gate/done，让调用方走占位或快照路径，不再干等。
            while (pendingQueue.size > MAX_PENDING_QUEUE) {
                val dropped = pendingQueue.removeAt(pendingQueue.size - 1)
                if (dropped.key != key) {
                    dropped.dropped = true
                    dropped.gate.complete(Unit)
                    dropped.done.complete(Unit)
                    runCatching {
                        TavernRuntimeManager.appendLog(
                            "debug",
                            "[panel-queue] dropped tail key=${dropped.key} (queue=${pendingQueue.size}/$MAX_PENDING_QUEUE)",
                        )
                    }
                }
            }
            publishSnapshotLocked()
            EnsurePumpLocked()
        }
        return req
    }

    fun markDone(key: String) {
        synchronized(lock) {
            val active = activeRequest
            if (active != null && active.key == key) {
                active.done.complete(Unit)
            }
            val idx = pendingQueue.indexOfFirst { it.key == key }
            if (idx >= 0) {
                val removed = pendingQueue.removeAt(idx)
                removed.done.complete(Unit)
                publishSnapshotLocked()
            }
        }
    }

    fun cancel(key: String) {
        synchronized(lock) {
            val active = activeRequest
            if (active != null && active.key == key) {
                active.gate.cancel()
                active.done.complete(Unit)
            }
            val idx = pendingQueue.indexOfFirst { it.key == key }
            if (idx >= 0) {
                val removed = pendingQueue.removeAt(idx)
                removed.gate.cancel()
                removed.done.complete(Unit)
                publishSnapshotLocked()
            }
        }
    }

    internal fun resetForTest() {
        _isListScrollingFlow.value = false
        lastScrollStoppedAtMs = 0L
        synchronized(lock) {
            pumpJob?.cancel()
            pumpJob = null
            activeRequest?.done?.complete(Unit)
            activeRequest = null
            pendingQueue.clear()
            _queueSnapshot.value = emptyList()
        }
    }

    private fun publishSnapshotLocked() {
        val list = buildList {
            activeRequest?.let { add(it.key) }
            pendingQueue.forEach { add(it.key) }
        }
        _queueSnapshot.value = list
    }

    private fun EnsurePumpLocked() {
        if (pumpJob?.isActive == true) return
        pumpJob = scope.launch {
            pumpLoop()
        }
    }

    private suspend fun pumpLoop() {
        var waited = 0L
        while (!hostReadyProvider() && waited < HOST_READY_WAIT_MAX_MS) {
            delay(50L)
            waited += 50L
        }

        while (true) {
            // 阶段 6.2：列表快速滑动期间延后挂载新 WebView，停止滚动 150ms 后再放行
            if (scrollDeferEnabled) {
                while (_isListScrollingFlow.value) {
                    delay(50L)
                }
                val stoppedAt = lastScrollStoppedAtMs
                if (stoppedAt > 0L) {
                    val now = runCatching { android.os.SystemClock.uptimeMillis() }.getOrDefault(0L)
                    val remaining = SCROLL_SETTLE_DELAY_MS - (now - stoppedAt)
                    if (remaining > 0L && remaining <= SCROLL_SETTLE_DELAY_MS) {
                        delay(remaining)
                    }
                }
            }
            var sendGuardWaited = 0L
            while (TavernRuntimeManager.isSendOrHookInFlight && sendGuardWaited < 3500L) {
                delay(60L)
                sendGuardWaited += 60L
            }

            val next: QueueRequest = synchronized(lock) {
                if (pendingQueue.isEmpty()) {
                    activeRequest = null
                    publishSnapshotLocked()
                    return
                }
                val popped = pendingQueue.removeFirst()
                activeRequest = popped
                publishSnapshotLocked()
                popped
            }

            next.gate.complete(Unit)

            val slotTimeout = if (next.heavy) SINGLE_PANEL_TIMEOUT_HEAVY_MS else SINGLE_PANEL_TIMEOUT_MS
            withTimeoutOrNull(slotTimeout) {
                next.done.await()
            }

            synchronized(lock) {
                if (activeRequest?.key == next.key) {
                    activeRequest = null
                }
                publishSnapshotLocked()
            }

            val cooldown = cooldownMsOverride ?: INTER_PANEL_COOLDOWN_MS
            if (cooldown > 0) {
                delay(cooldown)
            }
        }
    }
}
