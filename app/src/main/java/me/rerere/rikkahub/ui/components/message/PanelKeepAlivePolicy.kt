package me.rerere.rikkahub.ui.components.message

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import me.rerere.ai.core.MessageRole

/**
 * 多独立 WebView 面板双约束保活策略：
 * - 业务窗口：最近 [KEEP_ALIVE_ASSISTANT_WINDOW]（5）条助手消息内的面板保持活体与全交互；
 * - 物理护栏：全局活体总数受物理内存分级上限 K 约束，超限时静态无脚本块优先让位。
 */
internal object PanelKeepAlivePolicy {
    const val KEEP_ALIVE_ASSISTANT_WINDOW = 5

    /**
     * 仅按 [MessageRole.ASSISTANT] 从最新到最旧编号：
     * - 最新助手消息 -> 0，次新 -> 1，…，第 5 新 -> 4（均在保活窗口内）；
     * - 第 6 条起助手消息 -> >= 5（历史楼层）；
     * - 非助手消息 -> -1。
     */
    fun computeAssistantRecencyRanks(roles: List<MessageRole>): IntArray {
        val ranks = IntArray(roles.size) { -1 }
        var assistantRank = 0
        for (i in roles.lastIndex downTo 0) {
            if (roles[i] == MessageRole.ASSISTANT) {
                ranks[i] = assistantRank++
            }
        }
        return ranks
    }

    fun isWithinAssistantKeepAliveWindow(
        assistantRecencyRank: Int,
        windowSize: Int = KEEP_ALIVE_ASSISTANT_WINDOW,
    ): Boolean = assistantRecencyRank in 0 until windowSize
}

/**
 * 单面板毒卡熔断隔离器：
 * 同一面板在 [CRASH_WINDOW_MS]（60 秒）内连续触发 >= [CRASH_THRESHOLD]（2）次真实 Renderer 崩溃，
 * 立即熔断隔离为原生安全错误卡片，避免问题角色卡把整段对话拖入无限白屏/闪退循环。
 */
internal object PanelCrashQuarantine {
    const val CRASH_WINDOW_MS = 60_000L
    const val CRASH_THRESHOLD = 2

    private data class CrashRecord(
        val firstCrashMs: Long,
        val count: Int,
        val quarantined: Boolean,
    )

    private val lock = Any()
    private val records = HashMap<String, CrashRecord>()

    fun recordCrash(key: String, nowMs: Long = currentTimeMs()): Boolean = synchronized(lock) {
        val prev = records[key]
        val next = if (prev == null || (nowMs - prev.firstCrashMs) > CRASH_WINDOW_MS) {
            CrashRecord(firstCrashMs = nowMs, count = 1, quarantined = false)
        } else {
            val nextCount = prev.count + 1
            CrashRecord(
                firstCrashMs = prev.firstCrashMs,
                count = nextCount,
                quarantined = prev.quarantined || nextCount >= CRASH_THRESHOLD,
            )
        }
        records[key] = next
        next.quarantined
    }

    fun isQuarantined(key: String, nowMs: Long = currentTimeMs()): Boolean = synchronized(lock) {
        val rec = records[key] ?: return false
        if (rec.quarantined) return true
        if ((nowMs - rec.firstCrashMs) > CRASH_WINDOW_MS) {
            records.remove(key)
        }
        false
    }

    fun clearQuarantine(key: String) {
        synchronized(lock) {
            records.remove(key)
        }
    }

    internal fun resetForTest() {
        synchronized(lock) {
            records.clear()
        }
    }

    private fun currentTimeMs(): Long = runCatching { android.os.SystemClock.uptimeMillis() }
        .getOrElse { System.currentTimeMillis() }
}

/**
 * 共享 Renderer 进程死亡代次去重器：
 * 同一波 Renderer 退出会对所有存活 WebView 连续触发 N 次 `onRenderProcessGone`，
 * 合并为单个代次事件，避免单次低内存事件重复叠加降档。
 */
internal class RenderProcessEpochDeduplicator(
    private val burstWindowMs: Long = 500L,
) {
    private val lock = Any()
    private var lastEpochMs: Long = Long.MIN_VALUE

    fun tryBeginEpoch(nowMs: Long = currentTimeMs()): Boolean = synchronized(lock) {
        if (lastEpochMs != Long.MIN_VALUE && (nowMs - lastEpochMs) in 0..burstWindowMs) {
            return false
        }
        lastEpochMs = nowMs
        true
    }

    fun reset() {
        synchronized(lock) {
            lastEpochMs = Long.MIN_VALUE
        }
    }

    private fun currentTimeMs(): Long = runCatching { android.os.SystemClock.uptimeMillis() }
        .getOrElse { System.currentTimeMillis() }
}

/**
 * 方案二（开关启用）：Android 17（targetSdk 37）冷启动内存限额强杀审计与自适应预算降档。
 * 监测 `REASON_LOW_MEMORY` 及 `REASON_OTHER` + `MemoryLimiter:AnonSwap` 退出指纹，
 * 命中后自动将本次会话活跃上限 K 下调 30%（最低保底 2）并禁用温池预热。
 */
internal object Android17MemoryGuard {
    const val REASON_LOW_MEMORY_CODE = 3
    const val REASON_OTHER_CODE = 13

    data class ExitReasonSample(
        val reason: Int,
        val description: String?,
    )

    @Volatile
    var isBudgetDowngraded: Boolean = false
        private set

    fun shouldDowngradeBudgetForExitReasons(reasons: List<ExitReasonSample>): Boolean {
        return reasons.any { sample ->
            sample.reason == REASON_LOW_MEMORY_CODE ||
                (sample.reason == REASON_OTHER_CODE &&
                    sample.description?.contains("MemoryLimiter:AnonSwap", ignoreCase = true) == true)
        }
    }

    fun applyLowMemoryScale(baseLimit: Int, downgraded: Boolean): Int {
        if (!downgraded) return baseLimit
        return (baseLimit * 0.7f).toInt().coerceAtLeast(2)
    }

    fun markTransientLowMemoryDowngrade() {
        isBudgetDowngraded = true
    }

    fun resetDowngrade() {
        isBudgetDowngraded = false
    }

    fun auditExitReasons(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val samples = runCatching {
            val am = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return false
            am.getHistoricalProcessExitReasons(context.packageName, 0, 10).map { info ->
                ExitReasonSample(reason = info.reason, description = info.description)
            }
        }.getOrDefault(emptyList())
        val shouldDowngrade = shouldDowngradeBudgetForExitReasons(samples)
        if (shouldDowngrade) {
            isBudgetDowngraded = true
        }
        return shouldDowngrade
    }
}
