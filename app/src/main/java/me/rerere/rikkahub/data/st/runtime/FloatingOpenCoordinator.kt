package me.rerere.rikkahub.data.st.runtime

/**
 * Pure state coordinator for floating window open requests.
 *
 * Prevents duplicate JS `evaluateJavascript` storms while a heavy WebView script is still busy,
 * tracks per-request sequence IDs so canceled/superseded timeout callbacks never clobber newer
 * requests, and exposes elapsed timings for diagnostics.
 */
internal class FloatingOpenCoordinator(
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) {
    sealed interface BeginDecision {
        data class Start(val seq: Long, val timeoutMs: Long) : BeginDecision
        data class Deduplicated(val seq: Long, val elapsedMs: Long) : BeginDecision
    }

    sealed interface ResultDecision {
        data class Accepted(val elapsedMs: Long) : ResultDecision
        data object IgnoredStale : ResultDecision
    }

    private var seqCounter: Long = 0L
    private var inFlightSeq: Long = 0L
    private var inFlightTarget: String? = null
    private var inFlightStartedAtMs: Long = 0L

    @Synchronized
    fun begin(target: String, nowMs: Long, force: Boolean = false): BeginDecision {
        val currentTarget = inFlightTarget
        if (!force && currentTarget == target && inFlightSeq > 0L) {
            val elapsed = (nowMs - inFlightStartedAtMs).coerceAtLeast(0L)
            if (elapsed < timeoutMs) {
                return BeginDecision.Deduplicated(seq = inFlightSeq, elapsedMs = elapsed)
            }
        }
        val nextSeq = ++seqCounter
        inFlightSeq = nextSeq
        inFlightTarget = target
        inFlightStartedAtMs = nowMs
        return BeginDecision.Start(seq = nextSeq, timeoutMs = timeoutMs)
    }

    @Synchronized
    fun complete(target: String, requestedTarget: String?, nowMs: Long): ResultDecision {
        if (!requestedTarget.isNullOrBlank() && requestedTarget != target) {
            return ResultDecision.IgnoredStale
        }
        val elapsed = if (inFlightTarget == target && inFlightStartedAtMs > 0L) {
            (nowMs - inFlightStartedAtMs).coerceAtLeast(0L)
        } else {
            -1L
        }
        if (inFlightTarget == target) {
            inFlightTarget = null
            inFlightSeq = 0L
            inFlightStartedAtMs = 0L
        }
        return ResultDecision.Accepted(elapsedMs = elapsed)
    }

    @Synchronized
    fun fireTimeout(seq: Long, nowMs: Long): Long? {
        if (inFlightSeq != seq || inFlightTarget == null) return null
        val elapsed = (nowMs - inFlightStartedAtMs).coerceAtLeast(0L)
        inFlightTarget = null
        inFlightSeq = 0L
        inFlightStartedAtMs = 0L
        return elapsed
    }

    @Synchronized
    fun cancel() {
        seqCounter++
        inFlightTarget = null
        inFlightSeq = 0L
        inFlightStartedAtMs = 0L
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 10_000L
    }
}
