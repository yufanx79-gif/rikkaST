package me.rerere.rikkahub.data.ai

import me.rerere.ai.ui.StreamChunk

/**
 * 流式增量合批器：
 * 在 [flushIntervalMs] 时间窗内将连续同 id 的 TextDelta / ReasoningDelta 合并进单一 StringBuilder，
 * 避免每个 SSE token 都触发一次 StreamChunkHandler 列表复制、StateFlow 发射与 Compose 重组。
 * 遇到不同类型或不同 id 的分片时立即先刷出缓冲，严格保持原有事件顺序。
 */
internal class StreamDeltaBatcher(
    private val flushIntervalMs: Long = 50L,
) {
    private var pendingKind: Int = KIND_NONE
    private var pendingId: String? = null
    private var pendingMetadata: kotlinx.serialization.json.JsonObject? = null
    private var pendingReasoningType: me.rerere.ai.ui.ReasoningType = me.rerere.ai.ui.ReasoningType.entries.first()
    private val buffer = StringBuilder(256)
    private var lastFlushMs: Long = 0L

    inline fun offer(
        chunk: StreamChunk,
        nowMs: Long = System.nanoTime() / 1_000_000L,
        emit: (StreamChunk) -> Unit,
    ) {
        if (lastFlushMs == 0L) {
            lastFlushMs = nowMs
        }
        when (chunk) {
            is StreamChunk.TextDelta -> {
                if (pendingKind == KIND_TEXT && pendingId == chunk.id) {
                    buffer.append(chunk.text)
                    if (chunk.metadata != null) pendingMetadata = chunk.metadata
                    if (nowMs - lastFlushMs >= flushIntervalMs) {
                        flush(nowMs, emit)
                    }
                } else {
                    flush(nowMs, emit)
                    pendingKind = KIND_TEXT
                    pendingId = chunk.id
                    pendingMetadata = chunk.metadata
                    buffer.append(chunk.text)
                    if (nowMs - lastFlushMs >= flushIntervalMs) {
                        flush(nowMs, emit)
                    }
                }
            }
            is StreamChunk.ReasoningDelta -> {
                if (pendingKind == KIND_REASONING && pendingId == chunk.id && pendingReasoningType == chunk.reasoningType) {
                    buffer.append(chunk.text)
                    if (chunk.metadata != null) pendingMetadata = chunk.metadata
                    if (nowMs - lastFlushMs >= flushIntervalMs) {
                        flush(nowMs, emit)
                    }
                } else {
                    flush(nowMs, emit)
                    pendingKind = KIND_REASONING
                    pendingId = chunk.id
                    pendingMetadata = chunk.metadata
                    pendingReasoningType = chunk.reasoningType
                    buffer.append(chunk.text)
                    if (nowMs - lastFlushMs >= flushIntervalMs) {
                        flush(nowMs, emit)
                    }
                }
            }
            else -> {
                flush(nowMs, emit)
                emit(chunk)
            }
        }
    }

    inline fun flush(
        nowMs: Long = System.nanoTime() / 1_000_000L,
        emit: (StreamChunk) -> Unit,
    ) {
        if (pendingKind == KIND_NONE || buffer.isEmpty()) {
            resetPending()
            return
        }
        val id = pendingId.orEmpty()
        val text = buffer.toString()
        val meta = pendingMetadata
        val rType = pendingReasoningType
        val kind = pendingKind
        resetPending()
        lastFlushMs = nowMs
        when (kind) {
            KIND_TEXT -> emit(StreamChunk.TextDelta(id = id, text = text, metadata = meta))
            KIND_REASONING -> emit(StreamChunk.ReasoningDelta(id = id, text = text, metadata = meta, reasoningType = rType))
        }
    }

    private fun resetPending() {
        pendingKind = KIND_NONE
        pendingId = null
        pendingMetadata = null
        pendingReasoningType = me.rerere.ai.ui.ReasoningType.entries.first()
        buffer.setLength(0)
        if (buffer.capacity() > 64 * 1024) {
            buffer.trimToSize()
        }
    }

    companion object {
        private const val KIND_NONE = 0
        private const val KIND_TEXT = 1
        private const val KIND_REASONING = 2
    }
}
