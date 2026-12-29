package me.rerere.rikkahub.ui.components.message

import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.MutableContextWrapper
import android.view.ViewTreeObserver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.os.Build
import java.io.File
import java.io.FileOutputStream
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.Keep
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.runtime.produceState
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Refresh03
import me.rerere.rikkahub.data.datastore.WebViewPerfMode
import me.rerere.rikkahub.data.st.runtime.RikkaWebChromeClient
import me.rerere.rikkahub.data.st.runtime.TavernResourceRoute
import me.rerere.rikkahub.data.st.runtime.TavernRuntimeManager
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import org.json.JSONObject

private const val MAX_PANEL_CRASH_REBUILDS = 5
private const val GPU_SOFTWARE_LAYER_THRESHOLD_PX = 14_000
// 分块截图允许的物理高度上限（超过则放弃快照并保持保活）。
internal const val MAX_TILE_CAPTURE_HEIGHT_PX = 32_768


@Composable
internal fun PanelHibernatedPlaceholderCard(
    panelTitle: String,
    onWakeUp: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        onClick = onWakeUp,
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = panelTitle,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "历史交互面板已自动休眠（防多 WebView 卡顿与闪退）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = onWakeUp) {
                Text("唤醒面板", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

/**
 * 流式生成期间的 HTML 面板占位卡片。
 *
 * 为什么需要它：面板要等整条消息生成完才挂 WebView（streaming 期间每个 token 都重建面板代价太高），
 * 但这段窗口里也**不能**把 HTML 原文扔给 MarkdownBlock —— 那会把 `<style>`/`<div>` 显示成代码。
 * 所以：能抽出可读正文就显示正文预览（见 [StTextContent]），抽不出正文时显示这张卡片。
 */
@Composable
internal fun PanelStreamingPlaceholderCard(
    panelTitle: String,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ContainedLoadingIndicator(modifier = Modifier.size(16.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = panelTitle,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "正在生成界面内容，完成后自动渲染",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * 面板分步加载期间的显式动态占位提示卡片（展示具体面板名称、当前阶段与「优先加载」插队按钮）。
 */
data class PanelDiagnostic(
    val messageKey: String?,
    val panelTitle: String,
    val stage: String,
    val mounted: Boolean,
    val heightDp: Int,
    val retries: Int,
    val lastError: String?,
)

@Composable
internal fun PanelLoadingPlaceholderCard(
    stage: PanelLoadStage,
    panelTitle: String,
    onPrioritize: (() -> Unit)? = null,
    onReload: (() -> Unit)? = null,
    errorText: String? = null,
    modifier: Modifier = Modifier,
) {
    val statusText = when (stage) {
        is PanelLoadStage.Queued ->
            "正在按序排队加载「${stage.panelTitle}」（队列 ${stage.position}/${stage.totalQueued}）…"
        is PanelLoadStage.WaitingHost ->
            "正在等待酒馆主运行时就绪以加载「${stage.panelTitle}」…"
        is PanelLoadStage.LoadingWebView ->
            "正在加载「${stage.panelTitle}」WebView 渲染容器…"
        is PanelLoadStage.MountingDom ->
            "正在渲染「${stage.panelTitle}」界面排版与脚本…"
        is PanelLoadStage.WaitingVars ->
            "正在同步「${stage.panelTitle}」状态变量数据…"
        is PanelLoadStage.ResourcesLoading ->
            "骨架已显示，正在加载「${stage.panelTitle}」的图片/字体/脚本…"
        PanelLoadStage.Ready ->
            "「$panelTitle」资源已就绪"
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                )
                Spacer(modifier = Modifier.width(10.dp))
                Column {
                    Text(
                        text = panelTitle,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (stage is PanelLoadStage.Queued && stage.position > 1 && onPrioritize != null) {
                    TextButton(onClick = onPrioritize) {
                        Text("优先加载", style = MaterialTheme.typography.labelSmall)
                    }
                }
                if (onReload != null) {
                    TextButton(onClick = onReload) {
                        Text("重载面板", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
        if (!errorText.isNullOrBlank()) {
            Text(
                text = "错误：$errorText",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            )
        }
    }
}


@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
@Composable
fun MessageHtmlBlock(
    html: String,
    messageKey: String? = null,
    modifier: Modifier = Modifier,
    panelTitle: String = "预设渲染面板",
    unboundedHeight: Boolean = false,
    isHistoricalFloor: Boolean = false,
) {
    val panelTier = remember(html) { HtmlPanelTierClassifier.classify(html) }
    if (panelTier == PanelRenderTier.STATIC_NATIVE) {
        val plainText = remember(html) { HtmlPanelTierClassifier.extractPlainTextForNativeRender(html) }
        if (plainText.isNotEmpty()) {
            androidx.compose.foundation.text.selection.SelectionContainer(modifier = modifier.fillMaxWidth()) {
                Text(
                    text = plainText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            }
        }
        return
    }
    val entryFile = remember(panelTier) { HtmlPanelTierClassifier.resolveEntryFile(panelTier) }
    val context = LocalContext.current
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    val displaySetting = LocalSettings.current.displaySetting
    val perfEnabled = displaySetting.enableWebViewPerfReduction
    val perfMode = displaySetting.webViewPerfMode
    LaunchedEffect(
        displaySetting.enableWebViewOffscreenPause,
        displaySetting.enableWebViewScrollDefer,
        displaySetting.enableWebViewImageDownsample,
        displaySetting.enableWebViewWarmPool,
    ) {
        DetachedPanelWebViewCache.offscreenPauseEnabled = displaySetting.enableWebViewOffscreenPause
        TavernPanelLoadScheduler.scrollDeferEnabled = displaySetting.enableWebViewScrollDefer
        TavernResourceRoute.downsampleLargeImages = displaySetting.enableWebViewImageDownsample
        WarmWebViewPool.enabled = displaySetting.enableWebViewWarmPool
        if (!displaySetting.enableWebViewWarmPool) {
            WarmWebViewPool.drain()
        }
    }
    val useBoundedWebViewPool = true
    val useHibernatePool = perfEnabled && perfMode == WebViewPerfMode.HIBERNATE_POOL
    val useLiveQuiescent = !perfEnabled || perfMode == WebViewPerfMode.LIVE_QUIESCENT
    val useHistoricalSnapshot = perfEnabled && perfMode == WebViewPerfMode.HISTORICAL_SNAPSHOT_IMAGE
    val totalMemBytes = remember(context) { ActivePanelWebViewPool.detectDeviceTotalMemBytes(context) }
    val useSnapshotFirstSingle = displaySetting.enableSnapshotFirstSingleWebView &&
        displaySetting.webViewMaxActiveOverride <= 0
    val maxActivePoolSize = remember(
        totalMemBytes,
        perfEnabled,
        perfMode,
        displaySetting.webViewMaxActiveOverride,
        displaySetting.enableWebViewWarmPool,
        useSnapshotFirstSingle,
    ) {
        if (useSnapshotFirstSingle) {
            1
        } else {
            val baseCap = ActivePanelWebViewPool.resolveEffectiveMaxActive(
                totalMemBytes = totalMemBytes,
                perfEnabled = perfEnabled,
                perfMode = perfMode,
                userOverride = displaySetting.webViewMaxActiveOverride,
            )
            if (displaySetting.webViewMaxActiveOverride <= 0 &&
                (displaySetting.enableWebViewWarmPool || Android17MemoryGuard.isBudgetDowngraded)
            ) {
                Android17MemoryGuard.applyLowMemoryScale(baseCap, Android17MemoryGuard.isBudgetDowngraded)
            } else {
                baseCap
            }
        }
    }
    // 离屏保活上限跟随活跃上限：单活模式严格压为 1，常规模式保持 4..MEM_TIER_HIGH_LIMIT。
    LaunchedEffect(maxActivePoolSize, useSnapshotFirstSingle) {
        DetachedPanelWebViewCache.dynamicMaxDetached = if (useSnapshotFirstSingle || maxActivePoolSize <= 1) {
            1
        } else {
            maxActivePoolSize.coerceIn(4, ActivePanelWebViewPool.MEM_TIER_HIGH_LIMIT)
        }
    }
    val basePoolPriority = if (!isHistoricalFloor) {
        PanelPoolPriority.LATEST_FLOOR
    } else {
        PanelPoolPriority.VISIBLE
    }
    val screenHeightDp = configuration.screenHeightDp.coerceAtLeast(480)
    val minHeightDp = 48
    // [v251] 统一走 panelMaxHeightDp()：与 computePanelHeightConstraint 共享同一份纹理预算，
    // 杜绝「两处各写一个 4096」这种迟早会漂移的重复定义。
    val gpuSafeMaxDp = panelMaxHeightDp(density.density)
    val safetyMaxHeightDp = if (unboundedHeight) {
        UNBOUNDED_PANEL_MAX_HEIGHT_DP
    } else {
        minOf(screenHeightDp * 2, gpuSafeMaxDp).coerceAtLeast(480)
    }

    val rendererGen by TavernRuntimeManager.rendererGeneration.collectAsState()
    var localCrashCount by remember(messageKey) { mutableIntStateOf(0) }
    val contentHash = remember(html) { html.hashCode() }
    val panelClass = remember(contentHash) { PanelClassificationCache.getOrClassify(html) }
    val staticPlainText = remember(contentHash, panelClass) {
        if (panelClass == PanelClass.STATIC) extractStaticPanelPlainText(html) else ""
    }
    val effectiveQueueKey = remember(messageKey, contentHash, localCrashCount, entryFile) {
        resolvePanelInstanceKey(
            messageKey = messageKey,
            contentHash = contentHash,
            localCrashCount = localCrashCount,
            entryFile = entryFile,
        )
    }

    var heightDp by remember(effectiveQueueKey) {
        val cached = PanelHeightCache.get(messageKey, contentHash)
        mutableIntStateOf(cached)
    }
    LaunchedEffect(messageKey, contentHash) {
        val cached = PanelHeightCache.get(messageKey, contentHash)
        if (cached > 0 && heightDp <= 0) {
            heightDp = cached
        }
    }
    val isPanelTouchingRef = remember(effectiveQueueKey) { AtomicBoolean(false) }
    val deferredTouchHeightRef = remember(effectiveQueueKey) { java.util.concurrent.atomic.AtomicInteger(-1) }
    // B 方案（最后手段）：BIG 类面板（角色卡大面板等）强制使用「固定视口高度」，
    // 让 WebView 内部滚动成为一个独立滚动区，彻底绕开与外层 LazyColumn 的嵌套冲突。
    // 依据：真机反复验证 requestDisallowIntercept / nestedScroll / pointerInteropFilter
    // 都挡不住 LazyColumn 抢事件（gesture-probe 显示大量 ACTION_CANCEL）。
    // 固定高度后，面板高度不再随内容/滚动变化，外层列表也不需要跟随，
    // 用户手感上就是「面板内部独立滚动」。
    val forceFixedViewport = panelClass == PanelClass.BIG

    val (computedHeightDp, computedScrollable) = computePanelHeightConstraint(
        rawContentHeightDp = heightDp,
        density = density.density,
        unboundedHeight = unboundedHeight,
    )
    val isCappedScrollable = computedScrollable || heightDp > safetyMaxHeightDp
    val boundedHeightDp = computedHeightDp.coerceIn(minHeightDp, safetyMaxHeightDp)

    // 组合刚创建时离屏池里可能还没有这个面板（上一份组合还没 park），这时先拿到一个空的占位实例。
    // 等 factory 真正取回缓存容器时，把引用改成"容器所属的那一份"（见 factory 缓存命中分支），
    // 保证 UI 观察的状态和 JS 桥写入的状态是同一个对象。
    var mountStateRef by remember(effectiveQueueKey) {
        mutableStateOf(
            DetachedPanelWebViewCache.getMountState(effectiveQueueKey) ?: PanelMountState()
        )
    }
    val mountState = mountStateRef
    val initialScrolling = TavernPanelLoadScheduler.isListScrollingFlow.value &&
        displaySetting.enableWebViewScrollDefer &&
        !mountState.mounted
    val isListScrolling by remember(mountState, displaySetting.enableWebViewScrollDefer) {
        TavernPanelLoadScheduler.isListScrollingFlow
            .map { scrolling -> scrolling && displaySetting.enableWebViewScrollDefer && !mountState.mounted }
            .distinctUntilChanged()
    }.collectAsState(initial = initialScrolling)
    // 把"当前存活组合"的 heightDp 挂到 mountState 上。
    // JS 桥(PanelBridge)是 WebView 创建时就绑定好的；容器被别的组合复用后，
    // 它仍然只认 mountState。这里让它总是写到最新那份组合的 heightDp，
    // 而不是创建它的那份已经销毁的组合。
    DisposableEffect(mountState) {
        val sink: (Int) -> Unit = { h -> heightDp = h }
        val getter: () -> Int = { heightDp }
        mountState.heightSink = sink
        mountState.heightGetter = getter
        if (heightDp <= 0 && mountState.lastReportedHeightDp > 0) {
            heightDp = mountState.lastReportedHeightDp
        }
        onDispose {
            if (mountState.heightSink === sink) mountState.heightSink = null
            if (mountState.heightGetter === getter) mountState.heightGetter = null
        }
    }
    val handler = remember { Handler(Looper.getMainLooper()) }
    val onSurfaceColor = MaterialTheme.colorScheme.onSurface
    val foregroundHex = remember(onSurfaceColor) {
        String.format(Locale.US, "#%06X", 0xFFFFFF and onSurfaceColor.toArgb())
    }

    // 串行分步加载队列状态：若 DetachedPanelWebViewCache 已有存活实例，则直接放行（0ms 恢复，不重新排队渲染）
    var slotGranted by remember(effectiveQueueKey) {
        mutableStateOf(DetachedPanelWebViewCache.has(effectiveQueueKey))
    }
    val queueProgress by remember(effectiveQueueKey, slotGranted) {
        TavernPanelLoadScheduler.queueSnapshot
            .map { keys ->
                if (slotGranted) {
                    0 to 0
                } else {
                    val pos = (keys.indexOf(effectiveQueueKey) + 1).coerceAtLeast(1)
                    val total = keys.size.coerceAtLeast(pos)
                    pos to total
                }
            }
            .distinctUntilChanged()
    }.collectAsState(initial = 0 to 0)
    var stage by remember(effectiveQueueKey) {
        mutableStateOf<PanelLoadStage>(
            if (DetachedPanelWebViewCache.has(effectiveQueueKey)) {
                PanelLoadStage.ResourcesLoading(panelTitle)
            } else {
                PanelLoadStage.Queued(panelTitle, 1, 1)
            }
        )
    }

    LaunchedEffect(queueProgress, slotGranted, panelTitle) {
        if (!slotGranted) {
            val (pos, total) = queueProgress
            val safePos = pos.coerceAtLeast(1)
            val safeTotal = total.coerceAtLeast(safePos)
            stage = if (!TavernRuntimeManager.isPageReady && safePos == 1) {
                PanelLoadStage.WaitingHost(panelTitle)
            } else {
                PanelLoadStage.Queued(panelTitle, safePos, safeTotal)
            }
        }
    }

    val isDarkTheme = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val containerWidthPx = (configuration.screenWidthDp * density.density).toInt().coerceAtLeast(1)
    val effectiveFontScale = (density.fontScale * displaySetting.fontSizeRatio).coerceIn(0.5f, 3.0f)
    val snapshotCompositeKey = remember(messageKey, contentHash, isDarkTheme, containerWidthPx, effectiveFontScale) {
        PanelSnapshotStore.compositeKey(
            messageKey = messageKey,
            contentHash = contentHash,
            isDarkTheme = isDarkTheme,
            widthPx = containerWidthPx,
            fontScale = effectiveFontScale,
        )
    }
    var snapshotEntry by remember(snapshotCompositeKey) {
        mutableStateOf(PanelSnapshotStore.getMemory(snapshotCompositeKey))
    }

    // ---- 内容级快照缓存（跨楼层共享） ----
    // 同一段 HTML 在多楼出现时（典型：发送按钮面板、状态栏），外观完全一致，
    // 只需渲染一次。这里按「内容 + 主题 + 宽度 + 字号」寻址，key 里不含 messageKey。
    val contentSnapshotKey = remember(contentHash, isDarkTheme, containerWidthPx, effectiveFontScale) {
        PanelSnapshotStore.contentKey(
            contentHash = contentHash,
            isDarkTheme = isDarkTheme,
            widthPx = containerWidthPx,
            fontScale = effectiveFontScale,
        )
    }
    var contentSnapshot by remember(contentSnapshotKey) {
        mutableStateOf(PanelSnapshotStore.getMemory(contentSnapshotKey))
    }
    // [Unit 3 P0-4] 不再无条件从磁盘预解码 ready=false 的废图塞入 24MB 内存 LRU，
    // 防止驱逐真正 ready=true 的有效内存快照导致历史面板反复重建 WebView。

    var userWokenUp by remember(effectiveQueueKey) { mutableStateOf(false) }
    var pendingWakeClickCss by remember(effectiveQueueKey) { mutableStateOf<Pair<Float, Float>?>(null) }
    var wakeStartedAtMs by remember(effectiveQueueKey) { mutableLongStateOf(0L) }
    // 阶段 4 修复：唤醒时优先挂载「脚本执行后的真实 DOM 快照」(state_<key>.html)。
    // 原先只把 exportedHtml 存盘从不回灌，导致脚本驱动面板（角色卡大面板 / MVU 状态栏）
    // 重新渲染后回到初始态，再用裸 index 补水必然错位 -> 冻结状态等于白存。
    var frozenExportHtml by remember(effectiveQueueKey, contentHash) { mutableStateOf<String?>(null) }
    var frozenLoadDone by remember(effectiveQueueKey, contentHash, userWokenUp) {
        mutableStateOf(!userWokenUp || snapshotCompositeKey == null)
    }
    LaunchedEffect(userWokenUp, snapshotCompositeKey) {
        if (!userWokenUp || snapshotCompositeKey == null) {
            frozenLoadDone = true
            return@LaunchedEffect
        }
        if (frozenExportHtml != null) {
            frozenLoadDone = true
            return@LaunchedEffect
        }
        try {
            val frozen = PanelFrozenStateStore.loadIfNeeded(context, snapshotCompositeKey)
            if (frozen != null && frozen.exportedHtml.isNotBlank()) {
                frozenExportHtml = frozen.exportedHtml
                TavernRuntimeManager.appendLog(
                    "info",
                    "[panel-wake] loaded frozen dom key=$effectiveQueueKey htmlLen=${frozen.exportedHtml.length}",
                )
            } else {
                TavernRuntimeManager.appendLog(
                    "info",
                    "[panel-wake] no frozen dom, fallback to re-render key=$effectiveQueueKey",
                )
            }
        } finally {
            frozenLoadDone = true
        }
    }
    val isInteractiveClass = panelClass == PanelClass.LIGHT || panelClass == PanelClass.SEND || panelClass == PanelClass.BIG
    val canFreezeInteractiveHistorical = isInteractiveClass && isHistoricalFloor && !userWokenUp && !useHistoricalSnapshot

    val renderedOnceVersion by PanelSnapshotStore.renderedOnceVersion.collectAsState()
    val contentRenderedOnce = remember(contentSnapshotKey, renderedOnceVersion) {
        PanelSnapshotStore.isRenderedOnce(contentSnapshotKey, context)
    }
    val isInActivePool by remember(effectiveQueueKey) {
        ActivePanelWebViewPool.activeKeysFlow
            .map { effectiveQueueKey in it }
            .distinctUntilChanged()
    }.collectAsState(initial = effectiveQueueKey in ActivePanelWebViewPool.activeKeysFlow.value)

    // 路线 ②：消息级快照优先；内容级快照仅允许纯 STATIC 面板跨楼层共享，避免 MVU/交互态串楼层。
    val effectiveSnapshotEntry = snapshotEntry?.takeIf { it.ready }
        ?: if (panelClass == PanelClass.STATIC) contentSnapshot?.takeIf { it.ready } else null
    val hasUsableSnapshot = (snapshotEntry?.ready == true) ||
        (contentRenderedOnce && panelClass == PanelClass.STATIC && contentSnapshot?.ready == true)

    val restAsSnapshotSingleActive = useSnapshotFirstSingle &&
        !userWokenUp &&
        !isInActivePool &&
        (isHistoricalFloor || mountState.mounted || hasUsableSnapshot)

    val shouldPreferSnapshot = hasUsableSnapshot && (
        restAsSnapshotSingleActive ||
            (panelClass == PanelClass.STATIC && isHistoricalFloor) ||
            (panelClass == PanelClass.ANIMATED && isHistoricalFloor && !userWokenUp) ||
            (useHistoricalSnapshot && isHistoricalFloor) ||
            canFreezeInteractiveHistorical ||
            (displaySetting.enableWebViewScrollDefer && isListScrolling && !mountState.mounted)
        )

    LaunchedEffect(snapshotCompositeKey, useSnapshotFirstSingle, isHistoricalFloor, isListScrolling) {
        if (snapshotEntry == null && snapshotCompositeKey != null &&
            (useSnapshotFirstSingle || isHistoricalFloor || isListScrolling)
        ) {
            val loaded = PanelSnapshotStore.loadFromDiskIfNeeded(
                context = context,
                compositeKey = snapshotCompositeKey,
                fallbackHeightDp = heightDp,
                density = density.density,
            )
            if (loaded != null) {
                snapshotEntry = loaded
                if (heightDp <= 0 && loaded.heightDp > 0) {
                    heightDp = loaded.heightDp
                }
            }
        }
    }

    // 静态面板（STATIC）、历史动态展示（ANIMATED）、已冻结的历史交互面板或路线 ② 静止卡片：
    // 命中快照直接显示同宽高图片（高度不跳、0 并发 WebView），交互/单活模式支持点击坐标唤醒并补发点击。
    if (shouldPreferSnapshot && effectiveSnapshotEntry != null) {
        val snap = effectiveSnapshotEntry
        val safeAspectRatio = snap.aspectRatio.coerceIn(0.05f, 20f)
        val allowTapWake = canFreezeInteractiveHistorical ||
            (panelClass == PanelClass.ANIMATED && isHistoricalFloor) ||
            (useSnapshotFirstSingle && !useHistoricalSnapshot)
        Image(
            bitmap = snap.imageBitmap,
            contentDescription = if (staticPlainText.isNotEmpty()) staticPlainText else panelTitle,
            contentScale = ContentScale.FillWidth,
            modifier = modifier
                .fillMaxWidth()
                .aspectRatio(safeAspectRatio)
                .clip(RoundedCornerShape(8.dp))
                .then(
                    if (allowTapWake) {
                        Modifier.pointerInput(snapshotCompositeKey, effectiveQueueKey) {
                            detectTapGestures { offset ->
                                val xCss = offset.x / density.density.coerceAtLeast(1f)
                                val yCss = offset.y / density.density.coerceAtLeast(1f)
                                wakeStartedAtMs = android.os.SystemClock.uptimeMillis()
                                pendingWakeClickCss = xCss to yCss
                                userWokenUp = true
                                ActivePanelWebViewPool.acquire(
                                    key = effectiveQueueKey,
                                    maxActive = maxActivePoolSize,
                                    priority = PanelPoolPriority.INTERACTING,
                                    forceSingleActiveEvict = useSnapshotFirstSingle,
                                )
                                TavernPanelLoadScheduler.enqueue(effectiveQueueKey, panelTitle, prioritize = true)
                            }
                        }
                    } else {
                        Modifier
                    }
                ),
        )
        return
    }

    LaunchedEffect(effectiveQueueKey, useBoundedWebViewPool, maxActivePoolSize, useSnapshotFirstSingle) {
        if (!slotGranted) {
            val req = TavernPanelLoadScheduler.enqueue(
                effectiveQueueKey,
                panelTitle,
                prioritize = userWokenUp,
                // 角色卡大面板更容易在首帧耗时较长，给它更宽松的槽位超时。
                heavy = panelClass == PanelClass.BIG,
            )
            req.gate.await()
            // 被队列挤掉的请求：给一小段退避后重排，而不是立刻假装"已拿到槽位"，
            // 否则会停在"正在排队加载"的死状态（真机已复现）。
            while (req.dropped && !mountState.isDisposed) {
                req.dropped = false
                delay(180L)
                val retry = TavernPanelLoadScheduler.enqueue(
                    effectiveQueueKey,
                    panelTitle,
                    prioritize = userWokenUp,
                    heavy = panelClass == PanelClass.BIG,
                )
                retry.gate.await()
                if (!retry.dropped) break
                req.dropped = retry.dropped
            }
        }
        kotlinx.coroutines.currentCoroutineContext().let { ctx ->
            if (!ctx[Job]?.isActive.let { it ?: true } || mountState.isDisposed) return@LaunchedEffect
        }
        if (useBoundedWebViewPool) {
            ActivePanelWebViewPool.acquire(
                key = effectiveQueueKey,
                maxActive = maxActivePoolSize,
                priority = if (userWokenUp) PanelPoolPriority.INTERACTING else basePoolPriority,
                staticYield = (panelClass == PanelClass.STATIC),
                forceSingleActiveEvict = useSnapshotFirstSingle,
            )
        }
        slotGranted = true
        if (!mountState.mounted) {
            stage = PanelLoadStage.LoadingWebView(panelTitle)
        } else {
            stage = if (mountState.resourcesSettled || mountState.renderReady) {
                PanelLoadStage.Ready
            } else {
                PanelLoadStage.ResourcesLoading(panelTitle)
            }
        }
    }

    DisposableEffect(effectiveQueueKey, useBoundedWebViewPool, isHistoricalFloor) {
        onDispose {
            TavernPanelLoadScheduler.cancel(effectiveQueueKey)
            if (useBoundedWebViewPool) {
                if (!isHistoricalFloor && !mountState.isDisposed) {
                    // 最近 ≤5 条助手消息保活窗口内：滑出视口不移出活跃池，仅降级为 ADJACENT_OFFSCREEN，
                    // 与 DetachedPanelWebViewCache 统一受全局上限 K 约束，彻底根治双池分裂。
                    ActivePanelWebViewPool.updatePriority(effectiveQueueKey, PanelPoolPriority.ADJACENT_OFFSCREEN)
                } else {
                    ActivePanelWebViewPool.release(effectiveQueueKey)
                }
            }
        }
    }

    LaunchedEffect(rendererGen) {
        if (rendererGen > 0) {
            mountState.onHostRendererRestarted()
        }
    }

    LaunchedEffect(isCappedScrollable, mountState.mounted) {
        if (mountState.mounted) {
            mountState.setInternalScrollEnabled(isCappedScrollable)
        }
    }

    LaunchedEffect(displaySetting.enableWebViewGpuReduction, mountState.mounted) {
        if (mountState.mounted && !mountState.isDisposed) {
            val enabled = displaySetting.enableWebViewGpuReduction
            runCatching {
                mountState.webView?.evaluateJavascript(
                    "try{if(window.__rikkaSetGpuReduction)window.__rikkaSetGpuReduction($enabled);}catch(e){}",
                    null,
                )
            }
        }
    }

    LaunchedEffect(displaySetting.enableWebViewAntiFlickerSafeMode, mountState.mounted) {
        if (mountState.mounted && !mountState.isDisposed) {
            val enabled = displaySetting.enableWebViewAntiFlickerSafeMode
            runCatching {
                mountState.webView?.evaluateJavascript(
                    "try{if(window.__rikkaSetHeightTransitionDisabled)window.__rikkaSetHeightTransitionDisabled($enabled);}catch(e){}",
                    null,
                )
            }
        }
    }

    // 仅对真正拿到渲染槽位的面板预取外链图片，离屏/排队面板不抢网络。
    LaunchedEffect(slotGranted, contentHash) {
        if (slotGranted) {
            TavernResourceRoute.prefetchImages(context, html)
        }
    }

    // renderReady 一旦为真，立刻把 stage 推到 Ready —— 这是最可靠的"渲染完成"信号。
    // 之前依赖 resources_settled 回调，回调丢失时 UI 会永远停在"正在加载"。
    LaunchedEffect(mountState.renderReady) {
        if (mountState.renderReady && stage !is PanelLoadStage.Ready) {
            stage = PanelLoadStage.Ready
        }
    }

    // 高度抖动抑制：真机观察到同一面板在 90/92dp 之间反复跳变，
    // 每次跳变都会触发重组 -> stage 重算 -> UI 闪烁（"一直转"的直接成因）。
    // 这里把 2dp 以内的抖动吸收掉，只有真实变化才更新。
    LaunchedEffect(mountState.mounted, mountState.resourcesSettled, mountState.resourcesTimedOut, heightDp) {
        if (mountState.mounted && heightDp > 0) {
            stage = if (mountState.resourcesSettled || mountState.renderReady) {
                PanelLoadStage.Ready
            } else {
                PanelLoadStage.ResourcesLoading(panelTitle)
            }
        }
    }

    // JS 侧 settle 回调缺失（旧页面/脚本异常）时的宿主兜底：4 秒后明确标成“仍有资源在加载”，
    // 不允许一个小转圈永久挂在面板底部。
    LaunchedEffect(mountState.mounted, mountState.resourcesSettled, heightDp) {
        if (mountState.mounted && heightDp > 0 && !mountState.resourcesSettled) {
            delay(4_000)
            if (!mountState.resourcesSettled) {
                mountState.markResourcesSettled(timedOut = true)
            }
        }
    }

    LaunchedEffect(slotGranted, messageKey, contentHash, localCrashCount) {
        if (!slotGranted) return@LaunchedEffect
        delay(5000)
        if (!mountState.isDisposed && (!mountState.mounted || heightDp <= 0)) {
            val retried = mountState.onWatchdogTimeout()
            if (retried) {
                TavernRuntimeManager.appendLog(
                    "warn",
                    "[panel] watchdog retry key=$messageKey mounted=${mountState.mounted} heightDp=$heightDp",
                )
            }
        }
    }

    val isQuarantined = PanelCrashQuarantine.isQuarantined(effectiveQueueKey)
    if (isQuarantined || localCrashCount > MAX_PANEL_CRASH_REBUILDS) {
        Column(
            modifier = modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = if (isQuarantined) {
                    "面板「$panelTitle」在 60 秒内连续触发渲染器崩溃，已自动熔断隔离以保护当前对话"
                } else {
                    "面板「$panelTitle」渲染器连续异常退出（已自动重试 $MAX_PANEL_CRASH_REBUILDS 次）"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            TextButton(
                onClick = {
                    PanelCrashQuarantine.clearQuarantine(effectiveQueueKey)
                    localCrashCount = 0
                },
            ) {
                Text("手动重新加载面板")
            }
        }
        return
    }

    // 活跃池之外的面板一律休眠（不仅历史楼层），确保“活跃 WebView 数量上限”是真实上限。
    val isHibernated = useBoundedWebViewPool && slotGranted && !isInActivePool
    val isPanelVisiblyReady = slotGranted && !isHibernated && mountState.mounted && heightDp > 0

    // 面板完成渲染后：
    // 1. 始终在后台预捕获一张等比例高清快照存入 PanelSnapshotStore（无论当前处于方案一、二还是三），
    //    这样用户在偏好设置里切换到方案三时直接秒切静态图，完全无需重新渲染 WebView！
    // 2. 若开启方案二（全视觉保活+静默降频），自动静默后台轮询定时器。
    // 阶段 4：唤醒就绪后先复水保存的 DOM 状态（防止脚本重跑重置状态），再补发点击坐标并记录唤醒耗时
    LaunchedEffect(mountState.renderReady, userWokenUp, snapshotCompositeKey) {
        if (!mountState.renderReady || mountState.isDisposed) return@LaunchedEffect
        val wv = mountState.webView ?: return@LaunchedEffect
        val frozen = PanelFrozenStateStore.loadIfNeeded(context, snapshotCompositeKey)
        if (frozen != null && frozen.stateJson.isNotEmpty()) {
            val quoted = JSONObject.quote(frozen.stateJson)
            runCatching {
                wv.evaluateJavascript(
                    "try{if(window.__rikkaHydrateState)window.__rikkaHydrateState($quoted);}catch(e){}",
                    null,
                )
            }
        }
        val tapCoords = pendingWakeClickCss
        if (tapCoords != null) {
            pendingWakeClickCss = null
            val (xCss, yCss) = tapCoords
            val elapsedMs = if (wakeStartedAtMs > 0L) {
                (android.os.SystemClock.uptimeMillis() - wakeStartedAtMs).coerceAtLeast(0L)
            } else 0L
            // renderReady 后脚本可能仍在跑（尤其先 hydrate 再重排的面板），单次点击可能落空。
            // 最多重试 3 次（间隔 120ms），命中即停；全部落空明确记 warn，不静默吞掉。
            var clickHit = false
            for (attempt in 0 until 3) {
                if (attempt > 0) delay(120L)
                if (mountState.isDisposed) break
                val hit = suspendCoroutine<Boolean> { cont ->
                    val resumed = java.util.concurrent.atomic.AtomicBoolean(false)
                    runCatching {
                        wv.evaluateJavascript(
                            "try{String(!!(window.__rikkaReplayClick&&window.__rikkaReplayClick($xCss,$yCss)))}catch(e){\"false\"}",
                        ) { result ->
                            if (resumed.compareAndSet(false, true)) {
                                cont.resume(result?.contains("true") == true)
                            }
                        }
                    }.onFailure {
                        if (resumed.compareAndSet(false, true)) {
                            cont.resume(false)
                        }
                    }
                }
                if (hit) {
                    clickHit = true
                    break
                }
            }
            TavernRuntimeManager.appendLog(
                if (clickHit) "info" else "warn",
                "[panel-wake] key=$effectiveQueueKey class=$panelClass elapsedMs=$elapsedMs " +
                    "x=${xCss.toInt()} y=${yCss.toInt()} clickHit=$clickHit frozenDom=${frozenExportHtml != null}",
            )
        }
    }

    LaunchedEffect(isPanelVisiblyReady, heightDp, mountState.resourcesSettled, mountState.renderReady, useLiveQuiescent, useHistoricalSnapshot, isHistoricalFloor) {
        if (!isPanelVisiblyReady || heightDp <= 0) return@LaunchedEffect
        delay(420L)
        if (!mountState.isDisposed && mountState.mounted) {
            // 只认 renderReady（JS 明确报告「布局与资源都稳定了」）。
            // 旧逻辑在 resourcesTimedOut 时也放行捕获 —— 真机上那正是空白帧的时段，
            // 结果把空白图缓存下来并在下次顶替渲染，造成整块面板空白。
            val readyForSnapshot = mountState.renderReady
            // 捕获「内容级快照」（跨楼层共享）。注意：必须等 readyForSnapshot，
            // 否则会抓到未完成渲染的空图 —— 真机上已因此出现过整块面板空白。
            val snapshotNeedsRefresh = snapshotEntry == null ||
                kotlin.math.abs(boundedHeightDp - (snapshotEntry?.heightDp ?: 0)) > 12
            if (readyForSnapshot && snapshotNeedsRefresh && snapshotCompositeKey != null) {
                // 若面板在滑动中就绪或停滑 220ms 内再次起滑，循环等待真正静止后再捕获，避免永久漏抓快照
                while (!mountState.isDisposed && mountState.mounted && TavernPanelLoadScheduler.isListScrollingFlow.value) {
                    TavernPanelLoadScheduler.isListScrollingFlow.first { !it }
                    delay(220L)
                }
                if (!mountState.isDisposed && mountState.mounted && !TavernPanelLoadScheduler.isListScrollingFlow.value) {
                    val captured = panelSnapshotCaptureMutex.withLock {
                        if (mountState.isDisposed || !mountState.mounted || TavernPanelLoadScheduler.isListScrollingFlow.value) {
                            null
                        } else {
                            val res = PanelSnapshotStore.captureFromWebView(
                        context = context,
                        compositeKey = snapshotCompositeKey,
                        webView = mountState.webView,
                        heightDp = boundedHeightDp,
                        // 只有 renderReady 之后捕获的帧才可信；否则标记未就绪，
                        // 该快照不会被用来顶替渲染（避免把空白图固化下来）。
                        renderReadyAtCapture = mountState.renderReady,
                        contentKey = if (panelClass == PanelClass.STATIC) contentSnapshotKey else null,
                    )
                            delay(60L)
                            res
                        }
                    }
                    if (captured != null) {
                        snapshotEntry = captured
                        // 内容级快照仅对纯 STATIC 面板跨楼层共享，避免 MVU/动态面板串楼层。
                        if (panelClass == PanelClass.STATIC) {
                            contentSnapshot = captured
                            PanelSnapshotStore.putContentEntry(contentSnapshotKey, captured, context, writeDisk = false)
                            PanelSnapshotStore.markRenderedOnce(contentSnapshotKey, context)
                        }
                    }
                }
            }
            if (useLiveQuiescent && (perfEnabled || isHistoricalFloor)) {
                delay(280L)
                runCatching {
                    mountState.webView?.evaluateJavascript(
                        "try{if(window.__rikkaQuiescePanel)window.__rikkaQuiescePanel();}catch(e){}",
                        null,
                    )
                }
            }
        }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        if (isHibernated) {
            // 休眠时优先显示消息级已缓存外观图（仅 STATIC 允许回退到内容级图）。
            val hibernatedSnapshot = snapshotEntry?.takeIf { it.ready }
                ?: if (panelClass == PanelClass.STATIC) contentSnapshot?.takeIf { it.ready } else null
            if (hibernatedSnapshot != null) {
                val safeAspect = hibernatedSnapshot.aspectRatio.coerceIn(0.05f, 20f)
                Image(
                    bitmap = hibernatedSnapshot.imageBitmap,
                    contentDescription = panelTitle,
                    contentScale = ContentScale.FillWidth,
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(safeAspect)
                        .clip(RoundedCornerShape(8.dp))
                        .pointerInput(effectiveQueueKey) {
                            detectTapGestures {
                                stage = PanelLoadStage.LoadingWebView(panelTitle)
                                userWokenUp = true
                                ActivePanelWebViewPool.acquire(
                                    key = effectiveQueueKey,
                                    maxActive = maxActivePoolSize,
                                    priority = PanelPoolPriority.INTERACTING,
                                    forceSingleActiveEvict = useSnapshotFirstSingle,
                                )
                            }
                        },
                )
            } else {
                PanelHibernatedPlaceholderCard(
                    panelTitle = panelTitle,
                    onWakeUp = {
                        stage = PanelLoadStage.LoadingWebView(panelTitle)
                        userWokenUp = true
                        ActivePanelWebViewPool.acquire(
                            key = effectiveQueueKey,
                            maxActive = maxActivePoolSize,
                            priority = PanelPoolPriority.INTERACTING,
                            forceSingleActiveEvict = useSnapshotFirstSingle,
                        )
                    },
                )
            }
        } else if (!isPanelVisiblyReady && !mountState.renderReady && (!slotGranted || !mountState.mounted)) {
            PanelLoadingPlaceholderCard(
                stage = stage,
                panelTitle = panelTitle,
                errorText = mountState.lastError,
                onPrioritize = {
                    TavernPanelLoadScheduler.enqueue(effectiveQueueKey, panelTitle, prioritize = true)
                },
                onReload = {
                    PanelHeightCache.invalidateForMessage(messageKey)
                    PanelSnapshotStore.invalidateForMessage(messageKey, context)
                    snapshotEntry = null
                    DetachedPanelWebViewCache.evictAndDestroy(effectiveQueueKey)
                    mountState.reloadNow()
                },
            )
        }

        if (slotGranted && !isHibernated && frozenLoadDone) {
            key(effectiveQueueKey) {
                var reattachMaskVisible by remember(effectiveQueueKey) { mutableStateOf(false) }
                val reattachMaskSnapshot = snapshotEntry?.takeIf { it.ready }
                    ?: if (panelClass == PanelClass.STATIC) contentSnapshot?.takeIf { it.ready } else null
                val reservedHeightDp = remember(messageKey, contentHash, snapshotEntry) {
                    maxOf(
                        PanelHeightCache.get(messageKey, contentHash),
                        snapshotEntry?.heightDp ?: 0,
                    )
                }
                val slotHeightDp = if (isPanelVisiblyReady) {
                    boundedHeightDp.coerceAtLeast(1)
                } else {
                    reservedHeightDp.coerceIn(1, safetyMaxHeightDp)
                }
                val detachAndParkContainer: (FrameLayout) -> Unit = { container ->
                    val ownerState = (container as? PanelScrollBridge)?.ownerState ?: mountState
                    val freezeKey = if (isInteractiveClass) snapshotCompositeKey else null
                    val appCtx = context.applicationContext
                    TavernPanelLoadScheduler.markDone(effectiveQueueKey)
                    if (useBoundedWebViewPool && effectiveQueueKey !in ActivePanelWebViewPool.activeKeysFlow.value) {
                        DetachedPanelWebViewCache.evictAndDestroy(effectiveQueueKey)
                        ownerState.releaseAfterDehydrate(appCtx, freezeKey)
                    } else if (ownerState.mounted && !ownerState.isDisposed) {
                        if (freezeKey != null) {
                            runCatching {
                                ownerState.webView?.evaluateJavascript(
                                    "window.__rikkaDehydratePanel?window.__rikkaDehydratePanel():''"
                                ) { raw ->
                                    if (!raw.isNullOrBlank() && raw != "null" && raw != "\"\"") {
                                        panelDehydrateScope.launch {
                                            PanelFrozenStateStore.parseDehydratePayload(raw)?.let { (stateJson, exportedHtml) ->
                                                PanelFrozenStateStore.save(appCtx, freezeKey, stateJson, exportedHtml)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        DetachedPanelWebViewCache.parkContainer(
                            key = effectiveQueueKey,
                            container = container,
                            mountState = ownerState,
                            snapshotKey = freezeKey,
                            appContext = appCtx,
                            contextWrapper = ownerState.contextWrapper,
                        )
                    } else {
                        ownerState.release()
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(slotHeightDp.dp)
                        .clip(RectangleShape),
                ) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        TavernRuntimeManager.ensureContext(ctx)
                        TavernRuntimeManager.ensureStarted(ctx)
                        // 优先从离屏保活池取回已渲染好的容器，杜绝切换页面或切换方案时重新创建 WebView
                        val cachedEntry = DetachedPanelWebViewCache.takeContainer(effectiveQueueKey, ctx)
                        if (cachedEntry != null) {
                            // ① 先认领：容器里的 PanelBridge 绑定的是 cachedEntry.mountState，
                            //    组合必须观察同一个实例，否则永远看不到 mounted / renderReady。
                            if (mountStateRef !== cachedEntry.mountState) {
                                TavernRuntimeManager.appendLog(
                                    "info",
                                    "[panel] adopt cached mountState key=$effectiveQueueKey " +
                                        "composed=${System.identityHashCode(mountStateRef)} " +
                                        "cached=${System.identityHashCode(cachedEntry.mountState)}",
                                )
                                mountStateRef = cachedEntry.mountState
                            }
                            // 瞬时快照掩蔽：吸收 Detach->Attach 1~3 帧 GPU 瓦片重建短闪。
                            // 仅在快照高度与当前高度接近（<=16dp）时才掩蔽，防止把折叠态旧快照闪到展开态面板上；
                            // 优先用 postVisualStateCallback 等待渲染器真正提交新帧后再撤除遮罩（避免首次空白 onDraw 提前撤除）。
                            val maskHeightMatches = reattachMaskSnapshot != null &&
                                kotlin.math.abs(reattachMaskSnapshot.heightDp - boundedHeightDp) <= 16
                            if (maskHeightMatches) {
                                reattachMaskVisible = true
                                val dismissed = AtomicBoolean(false)
                                val dismissMask = {
                                    if (dismissed.compareAndSet(false, true)) {
                                        handler.post { reattachMaskVisible = false }
                                    }
                                }
                                val wvForDraw = cachedEntry.mountState.webView
                                if (wvForDraw != null) {
                                    runCatching {
                                        wvForDraw.postVisualStateCallback(
                                            System.nanoTime(),
                                            object : WebView.VisualStateCallback() {
                                                override fun onComplete(requestId: Long) {
                                                    dismissMask()
                                                }
                                            },
                                        )
                                    }.onFailure {
                                        val listener = object : ViewTreeObserver.OnDrawListener {
                                            override fun onDraw() {
                                                dismissMask()
                                                handler.post {
                                                    runCatching { wvForDraw.viewTreeObserver.removeOnDrawListener(this) }
                                                }
                                            }
                                        }
                                        runCatching { wvForDraw.viewTreeObserver.addOnDrawListener(listener) }
                                    }
                                }
                                handler.postDelayed({ dismissMask() }, 140L)
                            }
                            val frozenForCached = frozenExportHtml
                            if (frozenForCached != null) {
                                cachedEntry.mountState.submitFrozen(frozenForCached, foregroundHex, messageKey, screenHeightDp)
                            } else {
                                cachedEntry.mountState.submit(html, foregroundHex, messageKey, screenHeightDp)
                            }
                            // ② 高度和阶段无条件同步。原来整段包在 if (cachedHeight > 0) 里，
                            //    高度缓存没命中时什么都不同步，面板高度会一直是 0。
                            val cachedHeight = maxOf(
                                PanelHeightCache.get(messageKey, contentHash),
                                cachedEntry.mountState.lastReportedHeightDp,
                            )
                            if (cachedHeight > 0) {
                                heightDp = cachedHeight
                            }
                            // 缓存高度只能用于占位，必须重新等本轮 resources_settled；
                            // 否则缓存复挂载会瞬间显示“加载完成”，实际图片还没回来。
                            stage = if (cachedEntry.mountState.resourcesSettled) {
                                PanelLoadStage.Ready
                            } else {
                                PanelLoadStage.ResourcesLoading(panelTitle)
                            }
                            TavernPanelLoadScheduler.markDone(effectiveQueueKey)
                            return@AndroidView cachedEntry.container
                        }

                        val rendererGoneHandled = AtomicBoolean(false)
                        val warmAcquired = WarmWebViewPool.acquireOrCreate(ctx)
                        mountState.contextWrapper = warmAcquired.contextWrapper
                        val webView = warmAcquired.webView.apply {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                runCatching { setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_BOUND, true) }
                            }
                            setBackgroundColor(Color.TRANSPARENT)
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            settings.mediaPlaybackRequiresUserGesture = false
                            settings.blockNetworkImage = false
                            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                            isNestedScrollingEnabled = false
                            overScrollMode = View.OVER_SCROLL_NEVER
                            isVerticalScrollBarEnabled = false
                            isFocusable = false
                            isFocusableInTouchMode = false
                            var firstInteractionLogged = false
                            setOnTouchListener { v, event ->
                                if (event.action == MotionEvent.ACTION_DOWN) {
                                    ActivePanelWebViewPool.updatePriority(effectiveQueueKey, PanelPoolPriority.INTERACTING)
                                    ActivePanelWebViewPool.touch(effectiveQueueKey)
                                } else if (event.action == MotionEvent.ACTION_UP || event.action == MotionEvent.ACTION_CANCEL) {
                                    ActivePanelWebViewPool.updatePriority(effectiveQueueKey, basePoolPriority)
                                }
                                if (event.action == MotionEvent.ACTION_DOWN) {
                                    if (!firstInteractionLogged) {
                                        firstInteractionLogged = true
                                        TavernRuntimeManager.recordWebViewBootStage(
                                            hostType = "panel",
                                            hostId = messageKey ?: "anon",
                                            stage = "first_interaction",
                                            detail = "action=ACTION_DOWN",
                                        )
                                    }
                                }
                                if (event.action == MotionEvent.ACTION_DOWN || event.action == MotionEvent.ACTION_UP) {
                                    val wv = v as? WebView
                                    val hitType = runCatching { wv?.hitTestResult?.type }.getOrNull()
                                        ?: WebView.HitTestResult.UNKNOWN_TYPE
                                    val needsImeFocus = hitType == WebView.HitTestResult.EDIT_TEXT_TYPE
                                    if (needsImeFocus) {
                                        if (!v.isFocusable || !v.isFocusableInTouchMode) {
                                            v.isFocusable = true
                                            v.isFocusableInTouchMode = true
                                        }
                                        if (event.action == MotionEvent.ACTION_UP) {
                                            v.requestFocus()
                                        }
                                    } else if (event.action == MotionEvent.ACTION_DOWN && !v.hasFocus()) {
                                        v.isFocusable = false
                                        v.isFocusableInTouchMode = false
                                    }
                                }
                                false
                            }
                            setOnFocusChangeListener { v, hasFocus ->
                                if (!hasFocus) {
                                    v.isFocusable = false
                                    v.isFocusableInTouchMode = false
                                }
                            }
                            webChromeClient = RikkaWebChromeClient(
                                context = ctx,
                                sourceTag = "panel:${messageKey ?: "anon"}",
                                onConsoleError = { errMsg ->
                                    mountState.lastError = errMsg
                                },
                            )
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(
                                    view: WebView,
                                    request: WebResourceRequest,
                                ): Boolean {
                                    val targetUrl = request.url?.toString()?.trim().orEmpty()
                                    if (targetUrl.startsWith("https://appassets.androidplatform.net", ignoreCase = true) ||
                                        targetUrl.equals("about:blank", ignoreCase = true)
                                    ) {
                                        return false
                                    }
                                    if (request.isForMainFrame &&
                                        (targetUrl.startsWith("http://", ignoreCase = true) || targetUrl.startsWith("https://", ignoreCase = true)) &&
                                        request.hasGesture()
                                    ) {
                                        runCatching {
                                            val intent = android.content.Intent(
                                                android.content.Intent.ACTION_VIEW,
                                                request.url,
                                            ).apply {
                                                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                            }
                                            ctx.startActivity(intent)
                                        }
                                        return true
                                    }
                                    TavernRuntimeManager.appendLog("warn", "[panel] blocked top-level navigation to $targetUrl")
                                    return true
                                }

                                override fun shouldInterceptRequest(
                                    view: WebView,
                                    request: WebResourceRequest,
                                ): WebResourceResponse? {
                                    return TavernRuntimeManager.interceptAsset(request.url, request.requestHeaders)
                                }

                                override fun onPageFinished(view: WebView, url: String) {
                                    if (mountState.isDisposed || rendererGoneHandled.get()) return
                                    stage = PanelLoadStage.MountingDom(panelTitle)
                                    TavernRuntimeManager.recordWebViewBootStage(
                                        hostType = "panel",
                                        hostId = messageKey ?: "anon",
                                        stage = "dom_content_loaded",
                                        detail = "url=$url (onPageFinished != runtime_ready)",
                                    )
                                    view.evaluateJavascript("typeof window.__rikkaPanelMount") { r ->
                                        if (mountState.isDisposed || rendererGoneHandled.get()) return@evaluateJavascript
                                        val ok = r != null && r.contains("function")
                                        if (ok) {
                                            TavernRuntimeManager.recordWebViewBootStage(
                                                hostType = "panel",
                                                hostId = messageKey ?: "anon",
                                                stage = "runtime_ready",
                                                detail = "url=$url",
                                            )
                                            mountState.onPageReady()
                                            mountState.tryMountIfNeeded()
                                        } else {
                                            // ES module script may still be linking asynchronously after onPageFinished;
                                            // re-probe once after 220ms if onPanelRuntimeReady() has not fired yet.
                                            mountState.scheduleReadyProbe(220L) {
                                                if (mountState.isDisposed || rendererGoneHandled.get() || mountState.mounted) return@scheduleReadyProbe
                                                view.evaluateJavascript("typeof window.__rikkaPanelMount") { r2 ->
                                                    if (mountState.isDisposed || rendererGoneHandled.get() || mountState.mounted) return@evaluateJavascript
                                                    val ok2 = r2 != null && r2.contains("function")
                                                    if (ok2) {
                                                        mountState.onPageReady()
                                                        mountState.tryMountIfNeeded()
                                                    } else {
                                                        TavernRuntimeManager.appendLog(
                                                            "warn",
                                                            "[panel] page finished but runtime missing (typeof=$r2) key=$messageKey url=$url — module link error or asset miss",
                                                        )
                                                        mountState.onRuntimeMissing()
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }

                                override fun onRenderProcessGone(
                                    view: WebView,
                                    detail: RenderProcessGoneDetail?,
                                ): Boolean {
                                    if (!rendererGoneHandled.compareAndSet(false, true)) {
                                        return true
                                    }
                                    val wasDisposed = mountState.isDisposed
                                    val didCrash = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                        detail?.didCrash() == true
                                    } else false
                                    val priority = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                        detail?.rendererPriorityAtExit() ?: -1
                                    } else -1
                                    ActivePanelWebViewPool.recordRenderProcessGone(messageKey, didCrash, priority)
                                    if (didCrash) {
                                        PanelCrashQuarantine.recordCrash(effectiveQueueKey)
                                    }
                                    DetachedPanelWebViewCache.evictAndDestroy(effectiveQueueKey)
                                    mountState.onRendererGone()
                                    TavernPanelLoadScheduler.markDone(effectiveQueueKey)
                                    TavernRuntimeManager.onPanelRendererGone(view, messageKey, didCrash, priority)
                                    runCatching {
                                        (view.parent as? ViewGroup)?.removeView(view)
                                        view.destroy()
                                    }
                                    if (!wasDisposed) {
                                        handler.post {
                                            if (!mountState.isDisposed) {
                                                localCrashCount += 1
                                            }
                                        }
                                    }
                                    return true
                                }
                            }
                            addJavascriptInterface(
                                PanelBridge(
                                    handler = handler,
                                    mountState = mountState,
                                    onHeight = { h ->
                                        if (mountState.isDisposed || rendererGoneHandled.get()) return@PanelBridge
                                        val currentKey = mountState.currentPendingKey().ifEmpty { messageKey.orEmpty() }
                                        val currentHash = mountState.currentPendingHtmlHash()
                                        val physicalPx = (h * density.density).toInt()
                                        if (this.layerType != View.LAYER_TYPE_NONE) {
                                            this.setLayerType(View.LAYER_TYPE_NONE, null)
                                        }
                                        if (!unboundedHeight && (physicalPx > 4096 || h >= safetyMaxHeightDp)) {
                                            TavernRuntimeManager.appendLog(
                                                "warn",
                                                "[panel] height capped for internal scroll key=$currentKey h=${h}dp bounded=${h.coerceIn(minHeightDp, safetyMaxHeightDp)}dp " +
                                                    "screenHeightDp=$screenHeightDp safetyMaxHeightDp=$safetyMaxHeightDp physicalPx=${physicalPx}px",
                                            )
                                        }
                                        if (mountState.panelTouching) {
                                            mountState.deferredTouchHeightDp = h
                                        } else {
                                            val liveHeightDp = mountState.heightGetter?.invoke() ?: heightDp
                                            val shouldUpdate = ChatPerfPolicies.shouldAcceptPanelHeightChange(
                                                currentHeightDp = liveHeightDp,
                                                incomingHeightDp = h,
                                                minHeightDp = minHeightDp,
                                                maxHeightDp = safetyMaxHeightDp,
                                            )
                                            if (shouldUpdate) {
                                                if (mountState.mounted && h >= minHeightDp) {
                                                    PanelHeightCache.put(currentKey, currentHash, h)
                                                }
                                                val sink = mountState.heightSink
                                                if (sink != null) {
                                                    sink(h)
                                                } else {
                                                    heightDp = h
                                                }
                                            }
                                        }
                                        if (h > 0) {
                                            // 高度 > 0 只代表骨架已经排版，绝不再冒充“加载完成”。
                                            if (!mountState.resourcesSettled) {
                                                stage = PanelLoadStage.ResourcesLoading(panelTitle)
                                            }
                                            TavernPanelLoadScheduler.markDone(effectiveQueueKey)
                                        }
                                    },
                                ),
                                "RikkaPanel",
                            )
                            addJavascriptInterface(TavernRuntimeManager.TavernJsBridge(), "RikkaBridge")
                            mountState.attach(this)
                            val frozenForFresh = frozenExportHtml
                            if (frozenForFresh != null) {
                                mountState.submitFrozen(frozenForFresh, foregroundHex, messageKey, screenHeightDp)
                            } else {
                                mountState.submit(html, foregroundHex, messageKey, screenHeightDp)
                            }
                            TavernRuntimeManager.registerAuxWebView(this, "panel")
                            TavernRuntimeManager.recordWebViewBootStage(
                                hostType = "panel",
                                hostId = messageKey ?: "anon",
                                stage = "webview_create",
                                detail = "created panel WebView",
                            )
                            TavernRuntimeManager.recordWebViewBootStage(
                                hostType = "panel",
                                hostId = messageKey ?: "anon",
                                stage = "first_navigation",
                                detail = "url=${TavernRuntimeManager.BASE_URL}$entryFile (tier=$panelTier)",
                            )
                            mountState.entryFile = entryFile
                            loadUrl(TavernRuntimeManager.BASE_URL + entryFile)
                        }
                        if (displaySetting.enableWebViewWarmPool) {
                            WarmWebViewPool.scheduleWarmUp(ctx)
                        }
                        PanelScrollBridge(ctx).apply {
                            // 这个容器里的 WebView 真正归属哪份 PanelMountState（onRelease 要用）
                            ownerState = mountState
                            verticalScrollProbe = {
                                webView.canScrollVertically(-1) || webView.canScrollVertically(1)
                            }
                            // 注：横向手势已由 JS 侧逐元素接管（hscroll 增强），
                            // 这里只需保证事件能进 WebView，不必单独探测横向可滚性。
                            // 纵向边界：dir=1 手指下滑（看是否已在顶部），dir=-1 手指上滑（看是否到底部）。
                            // 到边界就让外层列表接管，保证竖滑自然衔接。
                            verticalEdgeProbe = { dir ->
                                if (dir > 0) !webView.canScrollVertically(-1) else !webView.canScrollVertically(1)
                            }
                            // 落点探测：手指按下的位置是否落在内层 overflow-y 滚动区里。
                            // webView.canScrollVertically() 只看根文档，看不到 .roster 这类内部滚动容器。
                            // 返回 null = 不在任何内层滚动区（回退到上面的整页探测）；
                            // true/false = 该滑动方向内层还能不能继续滚。
                            verticalZoneProbe = { x, y, fingerDown ->
                                val zones = mountState.innerZones
                                val pxPerCssPx = if (zones.viewportCssWidth > 0f && webView.width > 0) {
                                    webView.width / zones.viewportCssWidth
                                } else {
                                    density.density
                                }
                                zones.canScrollAt(x / pxPerCssPx, y / pxPerCssPx, fingerDown)
                            }
                            onTouchActiveChanged = { touching ->
                                isPanelTouchingRef.set(touching)
                                mountState.panelTouching = touching
                                ActivePanelWebViewPool.setPinnedLive(effectiveQueueKey, touching)
                                if (!touching) {
                                    val deferredH = mountState.deferredTouchHeightDp
                                    mountState.deferredTouchHeightDp = -1
                                    if (deferredH > 0) {
                                        val liveHeightDp = mountState.heightGetter?.invoke() ?: heightDp
                                        val shouldUpdate = ChatPerfPolicies.shouldAcceptPanelHeightChange(
                                            currentHeightDp = liveHeightDp,
                                            incomingHeightDp = deferredH,
                                            minHeightDp = minHeightDp,
                                            maxHeightDp = safetyMaxHeightDp,
                                        )
                                        if (shouldUpdate) {
                                            if (mountState.mounted && deferredH >= minHeightDp) {
                                                val currentKey = mountState.currentPendingKey().ifEmpty { messageKey.orEmpty() }
                                                PanelHeightCache.put(currentKey, mountState.currentPendingHtmlHash(), deferredH)
                                            }
                                            val sink = mountState.heightSink
                                            if (sink != null) {
                                                sink(deferredH)
                                            } else {
                                                heightDp = deferredH
                                            }
                                        }
                                    }
                                }
                            }
                            addView(
                                webView,
                                ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                ),
                            )
                        }
                    },
                    update = {
                        // 已用冻结 DOM 挂载时，不要再被原始 html 覆盖（否则唤醒立即失效）。
                        if (frozenExportHtml == null) {
                            mountState.submit(html, foregroundHex, messageKey, screenHeightDp)
                        }
                    },
                    // 严禁传非空 onReset：factory 直接返回 PanelScrollBridge 而非外层固定槽位，
                    // 若传 onReset 会触发 Compose 复用已掏空的 AndroidViewHolder 且不再调 factory，
                    // 导致滚回屏幕时面板彻底空白（真机日志已定位）。只留 onRelease 确保滚回必走 factory -> takeContainer。
                    onRelease = { container ->
                        ActivePanelWebViewPool.setPinnedLive(effectiveQueueKey, false)
                        detachAndParkContainer(container)
                    },
                )
                if (reattachMaskVisible && reattachMaskSnapshot != null && isPanelVisiblyReady) {
                    Image(
                        bitmap = reattachMaskSnapshot.imageBitmap,
                        contentDescription = null,
                        contentScale = ContentScale.FillWidth,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                }
                // 只有真正需要时才显示底部状态行：加载中 / 超时 / 出错。
                // 面板健康（renderReady 且无错误）时不显示任何按钮，避免"明明已渲染完却挂着重载"的误判。
                // 只有「确实还在加载」或「确实超时」才显示状态行。
                // 不再因为 console 里的一条 js 警告(lastError) 就报"面板资源或脚本异常"，
                // 那会让正常渲完的动画面板被误标成故障（真机已复现）。
                val showPanelStatusRow = isPanelVisiblyReady && (
                    (!mountState.resourcesSettled && !mountState.renderReady) ||
                        mountState.resourcesTimedOut
                    )
                if (showPanelStatusRow) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp, end = 2.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        when {
                            // renderReady 已经代表「图片/字体/布局都稳定了」，此时不该再提示加载中。
                            !mountState.resourcesSettled && !mountState.renderReady -> {
                                Text(
                                    text = "正在加载图片/字体/脚本…",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                                )
                            }
                            mountState.resourcesTimedOut -> {
                                Text(
                                    text = "部分图片仍在加载，可下拉稍候或点右侧重载",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.tertiary,
                                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                                )
                            }
                            !mountState.lastError.isNullOrBlank() -> {
                                Text(
                                    text = "面板资源或脚本异常，可点右侧重载",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error.copy(alpha = 0.85f),
                                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                                )
                            }
                            else -> Spacer(modifier = Modifier.weight(1f))
                        }
                        Surface(
                            onClick = {
                                PanelHeightCache.invalidateForMessage(messageKey)
                                PanelSnapshotStore.invalidateForMessage(messageKey, context)
                                snapshotEntry = null
                                DetachedPanelWebViewCache.evictAndDestroy(effectiveQueueKey)
                                mountState.reloadNow()
                            },
                            shape = RoundedCornerShape(8.dp),
                            color = if (!mountState.lastError.isNullOrBlank()) {
                                MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f)
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.55f)
                            },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Refresh03,
                                    contentDescription = "重载面板",
                                    modifier = Modifier.size(13.dp),
                                    tint = if (!mountState.lastError.isNullOrBlank()) {
                                        MaterialTheme.colorScheme.onErrorContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                                Text(
                                    text = "重载面板",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (!mountState.lastError.isNullOrBlank()) {
                                        MaterialTheme.colorScheme.onErrorContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 消息文本渲染：
 * - 若包含交互式 HTML 面板，通过 [splitMixedMessagePieces] 拆分为「Markdown 正文（原生 0 延迟秒出）+ 局部 HTML 面板（按序分步加载）」；
 * - 否则直接走原生 [MarkdownBlock]。
 */
@Composable
internal fun rememberAfterMarkdownHtml(content: String): String {
    val formatterVersion by TavernRuntimeManager.messageFormatterVersionFlow.collectAsState()
    val hasHooks = TavernRuntimeManager.hasMessageFormatterHooks
    if (!hasHooks || content.isEmpty() || !shouldInvokeWebViewMessageFormatter(content)) {
        return content
    }
    val out by produceState(initialValue = content, content, formatterVersion, hasHooks) {
        value = withContext(Dispatchers.Default) {
            TavernRuntimeManager.runMessageFormatterStageAsync("afterMarkdown", content, "", false)
        }
    }
    return out
}

@Composable
internal fun StTextContent(
    content: String,
    loading: Boolean,
    onClickCitation: (String) -> Unit,
    messageKey: String? = null,
    modifier: Modifier = Modifier,
    isHistoricalFloor: Boolean = false,
) {
    val html = if (!loading) rememberAfterMarkdownHtml(content) else content
    val panelCandidate = remember(html) { shouldRenderAsHtmlPanel(html) }
    if (loading) {
        // [P0 修复] 流式生成期间绝不能把 HTML 面板原文交给 MarkdownBlock。
        //
        // 旧行为：`if (!loading && shouldRenderAsHtmlPanel(html))` —— loading=true 时直接落到
        // MarkdownBlock(content)。实测两种后果（用仓库真实依赖 markdown 0.7.3 + jsoup 复现）：
        //   · 面板列首 0 缩进（酒馆卡标准形状）→ `<style>` 落进 Jsoup 的 DataNode，
        //     而 MarkdownNew 只处理 Element/TextNode → CSS 被静默丢弃，只剩无样式平文本或空白；
        //   · 面板带 4 空格/TAB 缩进或 ```html 围栏（含未闭合的流式态）→ 命中
        //     Markdown.kt 的 HighlightCodeBlock → **整块显示成代码**（带语言标签和复制按钮）。
        // 这就是用户说的「点发送后 WebView 界面概率变成代码」。
        //
        // 这里改为：流式期间命中面板就显示**剥标签后的可读正文预览**，既不出代码，
        // 也不在 streaming 期间挂 WebView —— 后者不可行：PanelMountState.decideUpdateAction
        // 对含 <script> 的面板一律 RELOAD_DOCUMENT，等于每个 token 全量重载 WebView。
        // 预览计算必须离开组合期主线程（长开场白上 5 趟正则/每 token 会吃掉帧预算）。
        if (panelCandidate) {
            // [P0] 预览必须节流：content 每个 token 都变，若以 content 为 key，
            // produceState 会每 token 重启一次协程并跑一遍正则（长开场白上等于逐字做重活）。
            // 这里按「长度分桶」取样 + 120ms 去抖：视觉上仍然是持续增长的正文，
            // 但计算次数从 O(字符数) 降到 O(秒数)。
            var previewSource by remember(messageKey) { mutableStateOf(content) }
            val latestContent by rememberUpdatedState(content)
            LaunchedEffect(messageKey) {
                var lastUpdateMs = 0L
                androidx.compose.runtime.snapshotFlow { latestContent }
                    .collect { current ->
                        val now = android.os.SystemClock.uptimeMillis()
                        val elapsed = now - lastUpdateMs
                        if (lastUpdateMs == 0L || elapsed >= 150L) {
                            previewSource = current
                            lastUpdateMs = now
                        } else {
                            delay(150L - elapsed)
                            previewSource = latestContent
                            lastUpdateMs = android.os.SystemClock.uptimeMillis()
                        }
                    }
            }
            val preview by produceState(initialValue = "", previewSource) {
                value = withContext(Dispatchers.Default) { extractQuickPlainPreview(previewSource) }
            }
            Column(modifier = modifier.fillMaxWidth()) {
                if (preview.isNotBlank()) {
                    MarkdownBlock(
                        content = preview,
                        onClickCitation = onClickCitation,
                        loading = true,
                    )
                } else {
                    PanelStreamingPlaceholderCard(panelTitle = extractPanelDisplayName(content, 0))
                }
            }
            return
        }
        MarkdownBlock(content = content, modifier = modifier, onClickCitation = onClickCitation, loading = true)
        return
    }
    if (panelCandidate) {
        val pieces = remember(html) { splitMixedMessagePieces(html) }
        Column(
            modifier = modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            pieces.forEach { piece ->
                when (piece) {
                    is MixedContentPiece.MarkdownBody -> {
                        MarkdownBlock(
                            content = piece.text,
                            onClickCitation = onClickCitation,
                        )
                    }
                    is MixedContentPiece.HtmlPanel -> {
                        val subKey = resolveMixedPanelSubKey(
                            messageKey = messageKey,
                            subIndex = piece.subIndex,
                            pieceCount = pieces.size,
                            htmlHash = piece.html.hashCode(),
                        )
                        MessageHtmlBlock(
                            html = piece.html,
                            messageKey = subKey,
                            panelTitle = piece.panelTitle,
                            isHistoricalFloor = isHistoricalFloor,
                        )
                    }
                }
            }
        }
    } else {
        MarkdownBlock(content = content, modifier = modifier, onClickCitation = onClickCitation)
    }
}

/**
 * 阶段 5：方向角手势锁容器。
 * - `ACTION_DOWN` 先锁外层拦截，待超过 `touchSlop` 后判定方向：
 *   - `dx >= dy * 0.7f` 视为横滑，持续锁死外层 `LazyColumn`，保留横滑与松手惯性；
 *   - 否则视为竖滑：仅当 WebView 内部可竖滚时保留拦截，否则放行给外层聊天列表。
 * - 触摸期间通知外层暂停更新 Compose 高度状态，避免重排打断滑动惯性。
 */
/**
 * 面板触摸桥：决定「这次手势交给面板内部，还是让外层聊天列表接管」。
 *
 * ## 为什么不再用固定角度锁
 * 旧实现用 `dx >= dy * 0.7` 单一判据：手指斜 35 度以上横滑就被判成竖滑，
 * 事件交还外层，宽面板的横向标签页/横向滚动容器直接断掉，也拿不到惯性。
 * 用户的诉求是「不要只有严格向左滑的趋势才认」。
 *
 * ## 现在的策略（按优先级）
 * 1. 按下后先暂扣事件，等首个有效位移明确方向；
 * 2. 横向位移占优（dx >= dy）即判为横向意图，整轮手势锁给面板 ——
 *    横向容器获得完整连续事件流，WebView 自身的 fling/惯性得以保留；
 * 3. 纵向占优时看面板此刻能否真的往该方向滚：
 *    - 能滚 -> 锁给面板（如角色卡 12 人列表的内部滚动）；
 *    - 已到边界（顶部继续上滑 / 底部继续下滑）-> 让外层列表接走，自然衔接；
 * 4. 一旦锁定，同一轮手势内不再改判，避免中途横跳造成抖动。
 *
 * 注意：不调用 pauseTimers，也不替换 WebView 的滚动实现，
 * 只为面板争取完整的事件流。
 */
/**
 * 面板触摸桥：决定「手势交给面板内部 WebView，还是让外层聊天列表接管」。
 *
 * ## 设计原则（针对"卡手、没惯性"的修复）
 * 旧实现在 ACTION_MOVE 里反复调用 requestDisallowInterceptTouchEvent，
 * 而且先「暂扣」事件再判定 —— 这会让 WebView 内部的滚动被打断，
 * 松手时的 fling/惯性被吃掉，手感发黏。
 *
 * 现在的做法：
 * - 按下时**不抢**，让事件自然流向 WebView（保持原生手感与惯性）；
 * - 只在手指位移超过 slop 的**第一瞬间**判定一次轴向，然后立刻做最终决定：
 *   * 横向意图 -> 锁给面板，整轮不再干预；
 *   * 纵向且面板能滚 -> 锁给面板，整轮不再干预；
 *   * 纵向且面板已到边界 -> 让外层列表接管（自然衔接滚动）；
 * - 判定完成后不再重判、不再反复 requestDisallow，避免抖动与惯性丢失。
 */
