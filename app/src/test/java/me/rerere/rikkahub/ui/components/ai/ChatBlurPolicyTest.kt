package me.rerere.rikkahub.ui.components.ai

import android.content.ComponentCallbacks2
import me.rerere.rikkahub.data.datastore.BlurStrength
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class ChatBlurPolicyTest {

    @Test
    fun blurEnabledNormallyAttachesDualHazeSourcesAndKeepsUpstreamTopFadingEdge() {
        assertTrue(ChatBlurPolicy.shouldAttachDualHazeSources(enableBlurEffect = true, isMemoryCritical = false))
        assertTrue(ChatBlurPolicy.shouldApplyTopFadingEdge(enableBlurEffect = true, isMemoryCritical = false))
        assertEquals(
            0.0f,
            ChatBlurPolicy.resolveBlurSurfaceAlpha(enableBlurEffect = true, isFrostedGlass = false, isMemoryCritical = false),
            0.0001f,
        )
        assertEquals(
            0.0f,
            ChatBlurPolicy.resolveBlurSurfaceAlpha(enableBlurEffect = true, isFrostedGlass = true, isMemoryCritical = false),
            0.0001f,
        )
    }

    @Test
    fun blurDisabledSkipsHazeSourcesKeepsTopFadingEdgeAndOpaqueSurface() {
        assertFalse(ChatBlurPolicy.shouldAttachDualHazeSources(enableBlurEffect = false, isMemoryCritical = false))
        assertTrue(ChatBlurPolicy.shouldApplyTopFadingEdge(enableBlurEffect = false, isMemoryCritical = false))
        assertEquals(
            1.0f,
            ChatBlurPolicy.resolveBlurSurfaceAlpha(enableBlurEffect = false, isFrostedGlass = true, isMemoryCritical = false),
            0.0001f,
        )
    }

    @Test
    fun memoryCriticalFallsBackToTranslucentSurfaceWithoutStaticBackgroundSlice() {
        assertFalse(ChatBlurPolicy.shouldAttachDualHazeSources(enableBlurEffect = true, isMemoryCritical = true))
        assertTrue(ChatBlurPolicy.shouldApplyTopFadingEdge(enableBlurEffect = true, isMemoryCritical = true))
        assertEquals(
            0.86f,
            ChatBlurPolicy.resolveBlurSurfaceAlpha(enableBlurEffect = true, isFrostedGlass = false, isMemoryCritical = true),
            0.0001f,
        )
        assertEquals(
            0.86f,
            ChatBlurPolicy.resolveBlurSurfaceAlpha(enableBlurEffect = true, isFrostedGlass = true, isMemoryCritical = true),
            0.0001f,
        )
    }

    @Suppress("DEPRECATION")
    @Test
    fun criticalTrimLevelOnlyTriggersOnRunningCriticalOrComplete() {
        assertTrue(ChatBlurPolicy.isCriticalTrimLevel(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL))
        assertTrue(ChatBlurPolicy.isCriticalTrimLevel(ComponentCallbacks2.TRIM_MEMORY_COMPLETE))
        assertFalse(ChatBlurPolicy.isCriticalTrimLevel(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN))
        assertFalse(ChatBlurPolicy.isCriticalTrimLevel(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE))
        assertFalse(ChatBlurPolicy.isCriticalTrimLevel(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW))
        assertFalse(ChatBlurPolicy.isCriticalTrimLevel(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND))
    }

    @Test
    fun criticalStateAutomaticallyRecoversWhenSystemLowMemoryClears() {
        assertTrue(ChatBlurPolicy.shouldRecoverFromCritical(isCurrentlyCritical = true, systemLowMemory = false))
        assertFalse(ChatBlurPolicy.shouldRecoverFromCritical(isCurrentlyCritical = true, systemLowMemory = true))
        assertFalse(ChatBlurPolicy.shouldRecoverFromCritical(isCurrentlyCritical = false, systemLowMemory = false))
        assertFalse(ChatBlurPolicy.shouldRecoverFromCritical(isCurrentlyCritical = false, systemLowMemory = true))
    }

    @Test
    fun frostedGlassBlurStrengthMappingProducesMonotonicSigmaDpValues() {
        val off = BlurStrength.sigmaDp(0)
        val weak = BlurStrength.sigmaDp(1)
        val medium = BlurStrength.sigmaDp(BlurStrength.DEFAULT_INDEX)
        val strong = BlurStrength.sigmaDp(3)
        val max = BlurStrength.sigmaDp(4)
        assertEquals(0f, off, 0.0001f)
        assertTrue(weak > off && medium > weak && strong > medium && max > strong)
    }

    @Test
    fun criticalMemoryRecoveryLoopRunsChecksOnIoDispatcherAndRecoversCleanly() = runBlocking {
        val ioExec = Executors.newSingleThreadExecutor { r -> Thread(r, "blur-io-test-thread") }
        val ioDispatcher = ioExec.asCoroutineDispatcher()
        try {
            val threadNames = mutableListOf<String>()
            var critical = true
            val checks = AtomicInteger(0)
            var recoveredCount = 0

            runCriticalMemoryRecoveryLoop(
                pollIntervalMs = 15L,
                ioDispatcher = ioDispatcher,
                isStillCritical = { critical },
                checkSystemLowMemory = {
                    threadNames += Thread.currentThread().name
                    checks.incrementAndGet() < 2
                },
                onRecovered = {
                    recoveredCount++
                    critical = false
                },
            )

            assertEquals(2, checks.get())
            assertEquals(1, recoveredCount)
            assertFalse(critical)
            assertTrue(threadNames.isNotEmpty() && threadNames.all { it.startsWith("blur-io-test-thread") })
        } finally {
            ioExec.shutdownNow()
        }
    }

    @Test
    fun criticalMemoryRecoveryLoopStopsPollingImmediatelyWhenCancelled() = runBlocking {
        val ioExec = Executors.newSingleThreadExecutor { r -> Thread(r, "blur-io-cancel-thread") }
        val ioDispatcher = ioExec.asCoroutineDispatcher()
        try {
            val checks = AtomicInteger(0)
            val job = launch {
                runCriticalMemoryRecoveryLoop(
                    pollIntervalMs = 5_000L,
                    ioDispatcher = ioDispatcher,
                    isStillCritical = { true },
                    checkSystemLowMemory = {
                        checks.incrementAndGet()
                        true
                    },
                    onRecovered = { },
                )
            }
            while (checks.get() < 1) {
                kotlinx.coroutines.delay(5L)
            }
            job.cancelAndJoin()
            assertEquals(1, checks.get())
        } finally {
            ioExec.shutdownNow()
        }
    }

    @Test
    fun antiFlickerSafeModeDetachesListHazeAndOffscreenFadeWhenWebViewPanelsPresent() {
        // Default safe mode ON + panels present -> no list haze recording, no offscreen fading edge FBO
        assertFalse(
            ChatBlurPolicy.shouldAttachListHazeSource(
                enableBlurEffect = true,
                isMemoryCritical = false,
                hasWebViewPanels = true,
                antiFlickerSafeMode = true,
            ),
        )
        assertFalse(
            ChatBlurPolicy.shouldAllowOffscreenFadingEdge(
                hasWebViewPanels = true,
                antiFlickerSafeMode = true,
            ),
        )
        // Safe mode ON + NO panels -> preserve full blur & fading edge
        assertTrue(
            ChatBlurPolicy.shouldAttachListHazeSource(
                enableBlurEffect = true,
                isMemoryCritical = false,
                hasWebViewPanels = false,
                antiFlickerSafeMode = true,
            ),
        )
        assertTrue(
            ChatBlurPolicy.shouldAllowOffscreenFadingEdge(
                hasWebViewPanels = false,
                antiFlickerSafeMode = true,
            ),
        )
        // Safe mode explicitly OFF -> preserve legacy behavior even with panels
        assertTrue(
            ChatBlurPolicy.shouldAttachListHazeSource(
                enableBlurEffect = true,
                isMemoryCritical = false,
                hasWebViewPanels = true,
                antiFlickerSafeMode = false,
            ),
        )
        assertTrue(
            ChatBlurPolicy.shouldAllowOffscreenFadingEdge(
                hasWebViewPanels = true,
                antiFlickerSafeMode = false,
            ),
        )
        // Memory critical always disables list haze regardless of safe mode
        assertFalse(
            ChatBlurPolicy.shouldAttachListHazeSource(
                enableBlurEffect = true,
                isMemoryCritical = true,
                hasWebViewPanels = false,
                antiFlickerSafeMode = false,
            ),
        )
    }
}
