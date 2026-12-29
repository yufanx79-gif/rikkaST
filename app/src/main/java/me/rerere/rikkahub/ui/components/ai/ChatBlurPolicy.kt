package me.rerere.rikkahub.ui.components.ai

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * 聊天页输入栏与顶栏/状态栏动态模糊策略（纯函数，可直接 JVM 单测验证）。
 *
 * 原则：
 * - 开启模糊且未处于系统临界低内存（TRIM_MEMORY_RUNNING_CRITICAL）时，常驻启用双源 hazeSource
 *   （背景层 zIndex=0f + 消息列表层 zIndex=1f），绝不因多 WebView 面板而中途关闭动态模糊；
 * - 开启双源模糊时关闭 ChatList 的 topFadingEdge（避免 DstIn 把滚到状态栏/顶栏下的消息擦成透明，导致顶栏无内容可糊）；
 * - 处于临界低内存时，平滑降级为高通透半透明磨砂底色（0.86f），并在内存压力缓解后自动恢复真动态模糊。
 */
internal object ChatBlurPolicy {

    internal const val CRITICAL_RECOVERY_POLL_MS: Long = 6_000L

    /**
     * 仅在真正处于前台运行时临界低内存（TRIM_MEMORY_RUNNING_CRITICAL）或进程级完整回收（TRIM_MEMORY_COMPLETE）时降级；
     * 常规后台/UI隐藏（TRIM_MEMORY_UI_HIDDEN = 20）或轻中度压力不触发降级。
     */
    @Suppress("DEPRECATION")
    fun isCriticalTrimLevel(level: Int): Boolean =
        level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE

    /**
     * 系统内存恢复时自动解除临界降级状态，避免触发一次 TRIM_MEMORY_RUNNING_CRITICAL 后整页永久锁死无模糊。
     */
    fun shouldRecoverFromCritical(
        isCurrentlyCritical: Boolean,
        systemLowMemory: Boolean,
    ): Boolean = isCurrentlyCritical && !systemLowMemory

    fun shouldAttachDualHazeSources(
        enableBlurEffect: Boolean,
        isMemoryCritical: Boolean = false,
    ): Boolean = enableBlurEffect && !isMemoryCritical

    /**
     * 对齐上游 rikkahub：顶栏使用透明 TopAppBar + 浮动胶囊 [ChatTopBarCapsule]，
     * 列表顶部始终保留柔和的 topFadingEdge（BlendMode.DstIn）让滚到顶栏下方的消息平滑淡出。
     */
    fun shouldApplyTopFadingEdge(
        enableBlurEffect: Boolean,
        isMemoryCritical: Boolean = false,
    ): Boolean = true

    /**
     * 路线 ①：当列表包含 WebView HTML 面板且开启防闪烁安全模式时，
     * 避免将含 WebView 的整个 LazyColumn 作为 hazeSource(zIndex=1f) 录制到离屏 GraphicsLayer，
     * 以消除与 Chromium 瓦片池的 GPU 争抢及 Haze 滚动降采样闪烁（背景层 zIndex=0f 仍保留给输入栏采样）。
     */
    fun shouldAttachListHazeSource(
        enableBlurEffect: Boolean,
        isMemoryCritical: Boolean = false,
        hasWebViewPanels: Boolean = false,
        antiFlickerSafeMode: Boolean = true,
    ): Boolean = shouldAttachDualHazeSources(enableBlurEffect, isMemoryCritical) &&
        !(antiFlickerSafeMode && hasWebViewPanels)

    /**
     * 路线 ①：自定义背景图/渐变背景下，若列表包含 WebView 面板且开启防闪烁安全模式，
     * 不再对整个 LazyColumn 套 CompositingStrategy.Offscreen + BlendMode.DstIn，杜绝每帧全屏离屏 FBO 与 WebView 闪烁。
     */
    fun shouldAllowOffscreenFadingEdge(
        hasWebViewPanels: Boolean = false,
        antiFlickerSafeMode: Boolean = true,
    ): Boolean = !(antiFlickerSafeMode && hasWebViewPanels)

    /**
     * 对齐上游 rikkahub：开启模糊且未处于临界低内存时，容器底色恒为透明（0.0f），
     * 完全交由 Haze 2.1.0 BLUR / GLASS 负责铺底与着色；临界低内存时降级为 0.86f 半透明兜底。
     */
    fun resolveBlurSurfaceAlpha(
        enableBlurEffect: Boolean,
        isFrostedGlass: Boolean,
        isMemoryCritical: Boolean = false,
    ): Float = when {
        !enableBlurEffect -> 1.0f
        isMemoryCritical -> 0.86f
        else -> 0.0f
    }
}

private fun querySystemLowMemory(context: Context): Boolean = runCatching {
    val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    val memInfo = ActivityManager.MemoryInfo()
    am?.getMemoryInfo(memInfo)
    memInfo.lowMemory
}.getOrDefault(false)

/**
 * 在页面顶层（ChatPageContent / GroupChatPage）单次注册系统低内存监听，
 * 并将结果作为布尔状态向下透传至 TopBar / ChatList / ChatInput，避免同页重复注册与 IPC。
 * 当触发临界低内存后，通过低频探测在系统内存压力解除时自动恢复动态模糊。
 */
internal suspend fun runCriticalMemoryRecoveryLoop(
    pollIntervalMs: Long = ChatBlurPolicy.CRITICAL_RECOVERY_POLL_MS,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    checkImmediately: Boolean = true,
    isStillCritical: () -> Boolean,
    checkSystemLowMemory: () -> Boolean,
    onRecovered: () -> Unit,
) {
    var firstCheck = checkImmediately
    while (isStillCritical()) {
        if (!firstCheck) {
            delay(pollIntervalMs)
        }
        firstCheck = false
        val lowMemory = withContext(ioDispatcher) { checkSystemLowMemory() }
        if (ChatBlurPolicy.shouldRecoverFromCritical(isStillCritical(), lowMemory)) {
            onRecovered()
            break
        }
    }
}

@Composable
internal fun rememberIsMemoryCritical(enabled: Boolean): Boolean {
    if (!enabled) return false
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val lifecycleOwner = LocalLifecycleOwner.current
    var isCritical by remember(appContext) { mutableStateOf(false) }

    DisposableEffect(appContext) {
        val callback = object : ComponentCallbacks2 {
            override fun onTrimMemory(level: Int) {
                if (ChatBlurPolicy.isCriticalTrimLevel(level)) {
                    isCritical = true
                }
            }

            override fun onConfigurationChanged(newConfig: Configuration) = Unit

            @Deprecated("Deprecated in Java")
            override fun onLowMemory() {
                isCritical = true
            }
        }
        appContext.registerComponentCallbacks(callback)
        onDispose {
            appContext.unregisterComponentCallbacks(callback)
        }
    }

    LaunchedEffect(appContext, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val initialLowMemory = withContext(Dispatchers.IO) { querySystemLowMemory(appContext) }
            if (initialLowMemory) {
                isCritical = true
            } else if (ChatBlurPolicy.shouldRecoverFromCritical(isCritical, false)) {
                isCritical = false
            }
        }
    }

    LaunchedEffect(appContext, lifecycleOwner, isCritical) {
        if (!isCritical) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            runCriticalMemoryRecoveryLoop(
                pollIntervalMs = ChatBlurPolicy.CRITICAL_RECOVERY_POLL_MS,
                ioDispatcher = Dispatchers.IO,
                checkImmediately = false,
                isStillCritical = { isCritical },
                checkSystemLowMemory = { querySystemLowMemory(appContext) },
                onRecovered = { isCritical = false },
            )
        }
    }
    return isCritical
}
