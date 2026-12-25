package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

/**
 * Diagnoses empty assistant responses returned by upstream models (空回).
 *
 * Returns `null` when the turn produced meaningful output (non-blank text, tool calls, or images);
 * otherwise returns a concise, actionable Chinese error description explaining the exact upstream
 * `finishReason` and token split so silent blank bubbles never confuse the user.
 */
internal object EmptyResponseGuard {

    private val BLOCKED_FINISH_REASONS = setOf(
        "SAFETY",
        "PROHIBITED_CONTENT",
        "RECITATION",
        "BLOCKLIST",
        "SPII",
        "CONTENT_FILTER",
        "MALFORMED_FUNCTION_CALL",
        "IMAGE_SAFETY",
        "IMAGE_PROHIBITED_CONTENT",
    )

    private val LENGTH_FINISH_REASONS = setOf(
        "MAX_TOKENS",
        "LENGTH",
    )

    fun diagnoseMessage(
        messages: List<UIMessage>,
        finishReason: String?,
        rawChunks: Int,
        hasNewAssistantMessage: Boolean = true,
    ): String? {
        if (!hasNewAssistantMessage) {
            return formatReason(
                finishReason = finishReason,
                textLen = 0,
                reasoningLen = 0,
                rawChunks = rawChunks,
            )
        }
        val assistantMsg = messages.lastOrNull { it.role == MessageRole.ASSISTANT }
            ?: return formatReason(
                finishReason = finishReason,
                textLen = 0,
                reasoningLen = 0,
                rawChunks = rawChunks,
            )
        val hasToolCalls = assistantMsg.parts.any {
            it is UIMessagePart.Tool || it is UIMessagePart.ServerTool
        }
        val hasImages = assistantMsg.parts.any { it is UIMessagePart.Image }
        if (hasToolCalls || hasImages) return null

        val textLen = assistantMsg.parts
            .filterIsInstance<UIMessagePart.Text>()
            .sumOf { it.text.trim().length }
        if (textLen > 0) return null

        val reasoningLen = assistantMsg.parts
            .filterIsInstance<UIMessagePart.Reasoning>()
            .sumOf { it.reasoning.trim().length }
        return formatReason(
            finishReason = finishReason,
            textLen = 0,
            reasoningLen = reasoningLen,
            rawChunks = rawChunks,
        )
    }

    internal fun formatReason(
        finishReason: String?,
        textLen: Int,
        reasoningLen: Int,
        rawChunks: Int,
    ): String {
        val reasonNorm = finishReason?.trim()?.uppercase().orEmpty()
        val reasonLabel = finishReason?.takeIf { it.isNotBlank() } ?: "none"
        return when {
            reasonNorm in BLOCKED_FINISH_REASONS ->
                "上游模型拦截或拒绝了本次输出（finishReason=$reasonLabel，正文 ${textLen} 字，思考 ${reasoningLen} 字）"
            reasonNorm in LENGTH_FINISH_REASONS ->
                "上游模型已达输出上限且未生成正文（finishReason=$reasonLabel，思考消耗 ${reasoningLen} 字）"
            reasoningLen > 0 ->
                "上游模型仅返回思考内容（${reasoningLen} 字），未输出正文（finishReason=$reasonLabel）"
            else ->
                "上游模型返回了空回复（正文 0 字，思考 0 字，rawChunks=$rawChunks，finishReason=$reasonLabel）"
        }
    }
}
