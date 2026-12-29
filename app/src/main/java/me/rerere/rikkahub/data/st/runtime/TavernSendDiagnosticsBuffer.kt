package me.rerere.rikkahub.data.st.runtime

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong

/**
 * Thread-safe bounded ring buffer and critical-window tracker for the 7-stage send pipeline.
 * Extracted from [TavernRuntimeManager] so ordering/eviction/race semantics are unit-testable on JVM.
 */
internal class TavernSendDiagnosticsBuffer<S, R>(
    private val maxRecords: Int = 200,
    private val criticalWindowMs: Long = 4_000L,
    private val stepNumberOf: (S) -> Int,
    private val startsCriticalWindow: (S) -> Boolean,
    private val endsCriticalWindow: (S) -> Boolean,
    private val conversationIdOf: (R) -> String,
    private val seqOf: (R) -> Long,
    private val stageOf: (R) -> S,
    private val recordFactory: (seq: Long, stage: S, conversationId: String, detail: String, timestampMs: Long) -> R,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val seq = AtomicLong(0)
    private val records = ConcurrentLinkedQueue<R>()

    @Volatile
    var lastCriticalWindowStartMs: Long = 0L
        private set

    fun isCriticalWindowActive(): Boolean {
        val started = lastCriticalWindowStartMs
        if (started <= 0L) return false
        return (clockMs() - started) in 0L..criticalWindowMs
    }

    fun record(stage: S, conversationId: String, detail: String): R {
        val now = clockMs()
        when {
            startsCriticalWindow(stage) -> lastCriticalWindowStartMs = now
            endsCriticalWindow(stage) -> lastCriticalWindowStartMs = 0L
        }
        val item = recordFactory(seq.incrementAndGet(), stage, conversationId, detail, now)
        records.offer(item)
        while (records.size > maxRecords) {
            records.poll()
        }
        return item
    }

    fun getRecords(conversationId: String? = null): List<R> {
        val all = records.toList()
        return if (conversationId == null) all else all.filter { conversationIdOf(it) == conversationId }
    }

    fun lastStage(conversationId: String?): R? {
        if (conversationId.isNullOrBlank()) return null
        return records.toList().lastOrNull { conversationIdOf(it) == conversationId }
    }

    fun currentSeq(): Long = seq.get()

    fun lastStageSince(conversationId: String?, sinceSeq: Long): R? {
        if (conversationId.isNullOrBlank()) return null
        return records.toList()
            .lastOrNull { conversationIdOf(it) == conversationId && seqOf(it) > sinceSeq }
    }

    /**
     * Returns the furthest stage reached (max stepNumber) since [sinceSeq] so an async UI
     * scroll marker (S4) arriving after S5 does not mask the real stall point.
     */
    fun furthestStageSince(conversationId: String?, sinceSeq: Long): R? {
        if (conversationId.isNullOrBlank()) return null
        return records.toList()
            .filter { conversationIdOf(it) == conversationId && seqOf(it) > sinceSeq }
            .maxByOrNull { stepNumberOf(stageOf(it)) }
    }

    fun clear() {
        records.clear()
        lastCriticalWindowStartMs = 0L
    }
}
