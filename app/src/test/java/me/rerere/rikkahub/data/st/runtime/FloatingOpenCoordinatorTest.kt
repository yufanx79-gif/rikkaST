package me.rerere.rikkahub.data.st.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FloatingOpenCoordinatorTest {

    @Test
    fun deduplicatesRepeatedOpenForSameTargetWithinTimeout() {
        val coord = FloatingOpenCoordinator(timeoutMs = 10_000L)
        val first = coord.begin("card_floating", nowMs = 1_000L, force = false)
        assertTrue(first is FloatingOpenCoordinator.BeginDecision.Start)
        val seq = (first as FloatingOpenCoordinator.BeginDecision.Start).seq

        val dup = coord.begin("card_floating", nowMs = 2_500L, force = false)
        assertTrue(dup is FloatingOpenCoordinator.BeginDecision.Deduplicated)
        assertEquals(seq, (dup as FloatingOpenCoordinator.BeginDecision.Deduplicated).seq)
        assertEquals(1_500L, dup.elapsedMs)
    }

    @Test
    fun forceRetryStartsNewSequenceAndInvalidatesOldTimeout() {
        val coord = FloatingOpenCoordinator(timeoutMs = 10_000L)
        val first = coord.begin("card_floating", nowMs = 1_000L) as FloatingOpenCoordinator.BeginDecision.Start
        val retry = coord.begin("card_floating", nowMs = 3_000L, force = true) as FloatingOpenCoordinator.BeginDecision.Start
        assertTrue(retry.seq > first.seq)

        assertNull(coord.fireTimeout(first.seq, nowMs = 11_000L))
        val elapsed = coord.fireTimeout(retry.seq, nowMs = 13_000L)
        assertNotNull(elapsed)
        assertEquals(10_000L, elapsed)
    }

    @Test
    fun completionCancelsTimeoutAndRecordsElapsedMs() {
        val coord = FloatingOpenCoordinator(timeoutMs = 10_000L)
        val start = coord.begin("iphonie", nowMs = 5_000L) as FloatingOpenCoordinator.BeginDecision.Start

        val stale = coord.complete(target = "card_floating", requestedTarget = "iphonie", nowMs = 6_000L)
        assertTrue(stale is FloatingOpenCoordinator.ResultDecision.IgnoredStale)

        val accepted = coord.complete(target = "iphonie", requestedTarget = "iphonie", nowMs = 7_200L)
        assertTrue(accepted is FloatingOpenCoordinator.ResultDecision.Accepted)
        assertEquals(2_200L, (accepted as FloatingOpenCoordinator.ResultDecision.Accepted).elapsedMs)
        assertNull(coord.fireTimeout(start.seq, nowMs = 15_000L))
    }

    @Test
    fun cancelInvalidatesPendingTimeoutAndAllowsFreshOpen() {
        val coord = FloatingOpenCoordinator(timeoutMs = 10_000L)
        val first = coord.begin("card_floating", nowMs = 1_000L) as FloatingOpenCoordinator.BeginDecision.Start
        coord.cancel()
        assertNull(coord.fireTimeout(first.seq, nowMs = 12_000L))

        val reopened = coord.begin("card_floating", nowMs = 1_500L, force = false)
        assertTrue(reopened is FloatingOpenCoordinator.BeginDecision.Start)
    }

    @Test
    fun allowsDelayedReadyCallbackAfterTimeoutWithoutCrashing() {
        val coord = FloatingOpenCoordinator(timeoutMs = 10_000L)
        val first = coord.begin("card_floating", nowMs = 0L) as FloatingOpenCoordinator.BeginDecision.Start
        assertEquals(10_000L, coord.fireTimeout(first.seq, nowMs = 10_000L))

        val late = coord.complete(target = "card_floating", requestedTarget = "card_floating", nowMs = 12_000L)
        assertTrue(late is FloatingOpenCoordinator.ResultDecision.Accepted)
        assertEquals(-1L, (late as FloatingOpenCoordinator.ResultDecision.Accepted).elapsedMs)
    }
}
