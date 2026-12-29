package me.rerere.rikkahub.data.st.runtime

import me.rerere.rikkahub.data.st.runtime.TavernRuntimeManager.SendDiagnosticRecord
import me.rerere.rikkahub.data.st.runtime.TavernRuntimeManager.SendDiagnosticStage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TavernSendDiagnosticsBufferTest {

    private fun newBuffer(
        maxRecords: Int = 200,
        clock: () -> Long = { 1_000L },
    ) = TavernSendDiagnosticsBuffer<SendDiagnosticStage, SendDiagnosticRecord>(
        maxRecords = maxRecords,
        criticalWindowMs = 4_000L,
        stepNumberOf = { it.stepNumber },
        startsCriticalWindow = {
            it == SendDiagnosticStage.STAGE_1_SEND_CLICKED ||
                it == SendDiagnosticStage.STAGE_2_HANDLER_ENTERED ||
                it == SendDiagnosticStage.STAGE_3_USER_MSG_PERSISTED ||
                it == SendDiagnosticStage.STAGE_5_GENERATION_STARTED
        },
        endsCriticalWindow = {
            it == SendDiagnosticStage.STAGE_6_MODEL_REQUEST_SENT ||
                it == SendDiagnosticStage.STAGE_7_GENERATION_FINISHED
        },
        conversationIdOf = { it.conversationId },
        seqOf = { it.seq },
        stageOf = { it.stage },
        recordFactory = { seq, stage, convId, detail, ts ->
            SendDiagnosticRecord(seq = seq, stage = stage, conversationId = convId, detail = detail, timestampMs = ts)
        },
        clockMs = clock,
    )

    @Test
    fun `furthestStageSince prefers S5 over late async UI S4`() {
        val buf = newBuffer()
        buf.record(SendDiagnosticStage.STAGE_1_SEND_CLICKED, "c1", "click")
        buf.record(SendDiagnosticStage.STAGE_7_GENERATION_FINISHED, "c1", "prev done")

        val turnStartSeq = buf.currentSeq()
        buf.record(SendDiagnosticStage.STAGE_1_SEND_CLICKED, "c1", "turn2 click")
        buf.record(SendDiagnosticStage.STAGE_5_GENERATION_STARTED, "c1", "gen started")
        buf.record(SendDiagnosticStage.STAGE_4_SCROLL_TRIGGERED, "c1", "late ui scroll")

        assertEquals(SendDiagnosticStage.STAGE_4_SCROLL_TRIGGERED, buf.lastStageSince("c1", turnStartSeq)?.stage)
        assertEquals(SendDiagnosticStage.STAGE_5_GENERATION_STARTED, buf.furthestStageSince("c1", turnStartSeq)?.stage)
        assertNull(buf.furthestStageSince("c2", turnStartSeq))
        assertNull(buf.furthestStageSince(" ", turnStartSeq))
    }

    @Test
    fun `enforces bounded ring buffer eviction and clear resets critical window`() {
        val buf = newBuffer(maxRecords = 3)
        repeat(5) { i ->
            buf.record(SendDiagnosticStage.STAGE_1_SEND_CLICKED, "c1", "m$i")
        }
        val items = buf.getRecords("c1")
        assertEquals(listOf("m2", "m3", "m4"), items.map { it.detail })
        assertEquals(5L, buf.currentSeq())
        assertTrue(buf.isCriticalWindowActive())

        buf.clear()
        assertTrue(buf.getRecords().isEmpty())
        assertFalse(buf.isCriticalWindowActive())
    }

    @Test
    fun `critical window opens on S1-S5, closes on S6-S7, and expires after 4s`() {
        var now = 10_000L
        val buf = newBuffer(clock = { now })

        assertFalse(buf.isCriticalWindowActive())
        buf.record(SendDiagnosticStage.STAGE_1_SEND_CLICKED, "c1", "click")
        assertTrue(buf.isCriticalWindowActive())

        now = 14_000L
        assertTrue(buf.isCriticalWindowActive())
        now = 14_001L
        assertFalse(buf.isCriticalWindowActive())

        buf.record(SendDiagnosticStage.STAGE_5_GENERATION_STARTED, "c1", "gen")
        assertTrue(buf.isCriticalWindowActive())
        buf.record(SendDiagnosticStage.STAGE_6_MODEL_REQUEST_SENT, "c1", "sent")
        assertFalse(buf.isCriticalWindowActive())
    }
}
