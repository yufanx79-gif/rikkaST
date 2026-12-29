package me.rerere.baselineprofile

import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Real-device chat scroll frame-timing benchmark (P50 / P90 / P95 / P99).
 *
 * Run on a physical device via:
 *   ./gradlew :app:baselineprofile:connectedBenchmarkReleaseAndroidTest \
 *     -Pandroid.testInstrumentationRunnerArguments.class=me.rerere.baselineprofile.ChatScrollBenchmarks
 */
@RunWith(AndroidJUnit4::class)
@LargeTest
class ChatScrollBenchmarks {

    @get:Rule
    val rule = MacrobenchmarkRule()

    @Test
    fun chatListScrollFrameTiming() {
        val packageName = InstrumentationRegistry.getArguments().getString("targetAppId")
            ?: throw IllegalStateException("targetAppId not passed as instrumentation runner arg")

        rule.measureRepeated(
            packageName = packageName,
            metrics = listOf(FrameTimingMetric()),
            compilationMode = CompilationMode.Partial(),
            startupMode = StartupMode.WARM,
            iterations = 5,
            setupBlock = {
                startActivityAndWait()
                device.waitForIdle()
            },
            measureBlock = {
                val scrollable = device.wait(Until.findObject(By.scrollable(true)), 5_000L)
                if (scrollable != null) {
                    scrollable.setGestureMargin(device.displayWidth / 5)
                    repeat(3) {
                        scrollable.fling(Direction.UP)
                        device.waitForIdle()
                    }
                    repeat(3) {
                        scrollable.fling(Direction.DOWN)
                        device.waitForIdle()
                    }
                }
            },
        )
    }
}
