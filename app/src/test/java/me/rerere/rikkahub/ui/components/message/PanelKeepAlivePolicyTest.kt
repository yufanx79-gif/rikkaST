package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.core.MessageRole
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PanelKeepAlivePolicyTest {

    @Test
    fun computeAssistantRecencyRanksCountsOnlyAssistantMessages() {
        val roles = listOf(
            MessageRole.SYSTEM,    // 0 -> -1
            MessageRole.USER,      // 1 -> -1
            MessageRole.ASSISTANT, // 2 -> rank 5 (6th latest -> historical)
            MessageRole.USER,      // 3 -> -1
            MessageRole.ASSISTANT, // 4 -> rank 4 (in window)
            MessageRole.ASSISTANT, // 5 -> rank 3 (in window)
            MessageRole.TOOL,      // 6 -> -1
            MessageRole.ASSISTANT, // 7 -> rank 2 (in window)
            MessageRole.USER,      // 8 -> -1
            MessageRole.ASSISTANT, // 9 -> rank 1 (in window)
            MessageRole.ASSISTANT, // 10 -> rank 0 (latest, in window)
        )

        val ranks = PanelKeepAlivePolicy.computeAssistantRecencyRanks(roles)
        assertArrayEquals(intArrayOf(-1, -1, 5, -1, 4, 3, -1, 2, -1, 1, 0), ranks)

        assertFalse(PanelKeepAlivePolicy.isWithinAssistantKeepAliveWindow(ranks[0]))
        assertFalse(PanelKeepAlivePolicy.isWithinAssistantKeepAliveWindow(ranks[2]))
        assertTrue(PanelKeepAlivePolicy.isWithinAssistantKeepAliveWindow(ranks[4]))
        assertTrue(PanelKeepAlivePolicy.isWithinAssistantKeepAliveWindow(ranks[5]))
        assertTrue(PanelKeepAlivePolicy.isWithinAssistantKeepAliveWindow(ranks[7]))
        assertTrue(PanelKeepAlivePolicy.isWithinAssistantKeepAliveWindow(ranks[9]))
        assertTrue(PanelKeepAlivePolicy.isWithinAssistantKeepAliveWindow(ranks[10]))
    }

    @Test
    fun crashQuarantineTripsAfterTwoCrashesWithinSixtySeconds() {
        PanelCrashQuarantine.resetForTest()
        val key = "msg-1#p0"

        assertFalse(PanelCrashQuarantine.recordCrash(key, nowMs = 1_000L))
        assertFalse(PanelCrashQuarantine.isQuarantined(key, nowMs = 2_000L))

        // Second crash within 60s window trips quarantine
        assertTrue(PanelCrashQuarantine.recordCrash(key, nowMs = 30_000L))
        assertTrue(PanelCrashQuarantine.isQuarantined(key, nowMs = 31_000L))

        // Manual clear lifts quarantine
        PanelCrashQuarantine.clearQuarantine(key)
        assertFalse(PanelCrashQuarantine.isQuarantined(key, nowMs = 32_000L))

        // Crashes spaced > 60s apart do not trip quarantine
        assertFalse(PanelCrashQuarantine.recordCrash(key, nowMs = 100_000L))
        assertFalse(PanelCrashQuarantine.recordCrash(key, nowMs = 161_000L))
        assertFalse(PanelCrashQuarantine.isQuarantined(key, nowMs = 162_000L))
    }

    @Test
    fun renderProcessEpochDeduplicatorMergesBurstCallbacks() {
        val dedup = RenderProcessEpochDeduplicator(burstWindowMs = 500L)

        assertTrue(dedup.tryBeginEpoch(nowMs = 1_000L))
        assertFalse(dedup.tryBeginEpoch(nowMs = 1_050L))
        assertFalse(dedup.tryBeginEpoch(nowMs = 1_499L))
        assertTrue(dedup.tryBeginEpoch(nowMs = 1_501L))
    }

    @Test
    fun android17MemoryGuardDetectsLowMemoryAndAnonSwapExits() {
        val benign = listOf(
            Android17MemoryGuard.ExitReasonSample(reason = 1, description = "normal exit"),
            Android17MemoryGuard.ExitReasonSample(reason = 13, description = "user force stop"),
        )
        assertFalse(Android17MemoryGuard.shouldDowngradeBudgetForExitReasons(benign))

        val anonSwap = listOf(
            Android17MemoryGuard.ExitReasonSample(reason = 13, description = "MemoryLimiter:AnonSwap exceeded"),
        )
        assertTrue(Android17MemoryGuard.shouldDowngradeBudgetForExitReasons(anonSwap))

        val lowMem = listOf(
            Android17MemoryGuard.ExitReasonSample(reason = 3, description = null),
        )
        assertTrue(Android17MemoryGuard.shouldDowngradeBudgetForExitReasons(lowMem))

        assertEquals(11, Android17MemoryGuard.applyLowMemoryScale(baseLimit = 16, downgraded = true))
        assertEquals(5, Android17MemoryGuard.applyLowMemoryScale(baseLimit = 8, downgraded = true))
        assertEquals(2, Android17MemoryGuard.applyLowMemoryScale(baseLimit = 3, downgraded = true))
        assertEquals(16, Android17MemoryGuard.applyLowMemoryScale(baseLimit = 16, downgraded = false))
    }

    @Test
    fun staticPanelYieldsBeforeInteractivePanelWhenPoolSaturated() {
        ActivePanelWebViewPool.resetForTest()
        ActivePanelWebViewPool.acquire(
            key = "interactive-older",
            maxActive = 3,
            priority = PanelPoolPriority.ADJACENT_OFFSCREEN,
            staticYield = false,
        )
        ActivePanelWebViewPool.acquire(
            key = "static-newer",
            maxActive = 3,
            priority = PanelPoolPriority.ADJACENT_OFFSCREEN,
            staticYield = true,
        )
        ActivePanelWebViewPool.acquire(
            key = "latest",
            maxActive = 3,
            priority = PanelPoolPriority.LATEST_FLOOR,
            staticYield = false,
        )

        // Adding a 4th panel should evict static-newer before interactive-older
        ActivePanelWebViewPool.acquire(
            key = "incoming",
            maxActive = 3,
            priority = PanelPoolPriority.VISIBLE,
            staticYield = false,
        )

        val keys = ActivePanelWebViewPool.activeKeysFlow.value
        assertEquals(3, keys.size)
        assertFalse("static panel should yield first under saturation", "static-newer" in keys)
        assertTrue("interactive panel should survive", "interactive-older" in keys)
        assertTrue("latest should survive", "latest" in keys)
        assertTrue("incoming should survive", "incoming" in keys)
        ActivePanelWebViewPool.clearAll()
    }

    @Test
    fun warmWebViewPoolTargetCapacityRespectsToggleAndA17Guard() {
        val ram12G = 12L * 1024 * 1024 * 1024
        val ram8G = 8L * 1024 * 1024 * 1024
        val ram4G = 4L * 1024 * 1024 * 1024

        WarmWebViewPool.enabled = false
        Android17MemoryGuard.resetDowngrade()
        assertEquals(0, WarmWebViewPool.targetCapacity(ram12G))

        WarmWebViewPool.enabled = true
        assertEquals(2, WarmWebViewPool.targetCapacity(ram12G))
        assertEquals(1, WarmWebViewPool.targetCapacity(ram8G))
        assertEquals(0, WarmWebViewPool.targetCapacity(ram4G))

        Android17MemoryGuard.markTransientLowMemoryDowngrade()
        assertEquals(0, WarmWebViewPool.targetCapacity(ram12G))

        // Restore clean state
        WarmWebViewPool.enabled = false
        Android17MemoryGuard.resetDowngrade()
    }
}
