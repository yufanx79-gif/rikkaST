package me.rerere.rikkahub.data.ai.transformers

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.GenerationType
import me.rerere.rikkahub.data.model.SwipeMeta
import kotlin.uuid.Uuid

class TransformerContext(
    val context: Context,
    val model: Model,
    val assistant: Assistant,
    val settings: Settings,
    val conversationId: Uuid? = null,
    val conversationModeInjectionIds: Set<Uuid> = emptySet(),
    val conversationLorebookIds: Set<Uuid> = emptySet(),
    val processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
    val workspaceCwd: String? = null,
    /** 当前生成类型（官方 triggers 过滤用），默认普通发送 */
    val generationType: GenerationType = GenerationType.NORMAL,
    /** 当前对话真实用户消息数（完整对话，未截断、不含注入与示例），导演备注间隔计数用 */
    val chatUserMessageCount: Int? = null,
    /** 送入上下文的消息条数（截断后），导演备注 In-chat 深度计算用 */
    val chatMessageCount: Int? = null,
    /**
     * messageId → swipe 元数据（宏 `{{currentSwipeId}}` / `{{lastSwipeId}}` 数据源）。
     * 由生成入口（ChatService）从会话节点信息构建；缺省空表 = 宏退化为空串。
     */
    val swipeMeta: Map<Uuid, SwipeMeta> = emptyMap(),
)

interface MessageTransformer {
    /**
     * 消息转换器，用于对消息进行转换
     *
     * 对于输入消息，消息会转换被提供给API模块
     *
     * 对于输出消息，会对消息输出chunk进行转换
     */
    suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        return messages
    }
}

interface InputMessageTransformer : MessageTransformer

interface OutputMessageTransformer : MessageTransformer {
    /**
     * 一个视觉的转换，例如转换think tag为reasoning parts
     * 但是不实际转换消息，因为流式输出需要处理消息delta chunk
     * 不能还没结束生成就transform，因此提供一个visualTransform
     */
    suspend fun visualTransform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        return messages
    }

    /**
     * 消息生成完成后调用
     */
    suspend fun onGenerationFinish(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        return messages
    }
}

suspend fun List<UIMessage>.transforms(
    transformers: List<MessageTransformer>,
    context: Context,
    model: Model,
    assistant: Assistant,
    settings: Settings,
    conversationId: Uuid? = null,
    conversationModeInjectionIds: Set<Uuid> = emptySet(),
    conversationLorebookIds: Set<Uuid> = emptySet(),
    processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
    workspaceCwd: String? = null,
    generationType: GenerationType = GenerationType.NORMAL,
    chatUserMessageCount: Int? = null,
    chatMessageCount: Int? = null,
    swipeMeta: Map<Uuid, SwipeMeta> = emptyMap(),
): List<UIMessage> {
    val ctx = TransformerContext(
        context = context,
        model = model,
        assistant = assistant,
        settings = settings,
        conversationId = conversationId,
        conversationModeInjectionIds = conversationModeInjectionIds,
        conversationLorebookIds = conversationLorebookIds,
        processingStatus = processingStatus,
        workspaceCwd = workspaceCwd,
        generationType = generationType,
        chatUserMessageCount = chatUserMessageCount,
        chatMessageCount = chatMessageCount,
        swipeMeta = swipeMeta,
    )
    // [P0 定位埋点] 逐个 transformer 计时。
    // 真机取证（2026-10-28 17:58 / 18:03）显示：日志停在 `[gen-stage] generateInternal:prompt-base-built`
    // 之后整整 60 秒零输出，而 `transforms-done` 从未打印 —— 说明卡在这 14 个 transformer 的串行链里。
    // 每个 transformer 单独计时后，下一次复现能直接指出是哪一个。
    return transformers.foldIndexed(this) { idx, acc, transformer ->
        val __name = transformer::class.simpleName ?: "?"
        val __t0 = System.currentTimeMillis()
        val __out = transformer.transform(ctx, acc)
        val __elapsed = System.currentTimeMillis() - __t0
        // 不再为每个 transformer 进出写日志：visualTransforms 在每个流式 token 上都会跑一遍，
        // 一个 token 就是 8 行，日志被彻底淹没（真机上一分钟几万行）。
        // 只保留「慢 transformer」这一条，它才是真正需要定位卡顿时看的信息。
        if (__elapsed >= 50L) {
            me.rerere.rikkahub.data.st.runtime.TavernRuntimeManager.appendLog(
                "warn",
                "[transformer] slow #$idx $__name ${__elapsed}ms msgs=${acc.size}",
            )
        }
        __out
    }
}

suspend fun List<UIMessage>.visualTransforms(
    transformers: List<MessageTransformer>,
    context: Context,
    model: Model,
    assistant: Assistant,
    settings: Settings,
    conversationId: Uuid? = null,
    workspaceCwd: String? = null,
): List<UIMessage> {
    val ctx = TransformerContext(
        context = context,
        model = model,
        assistant = assistant,
        settings = settings,
        conversationId = conversationId,
        workspaceCwd = workspaceCwd,
    )
    return transformers.fold(this) { acc, transformer ->
        if (transformer is OutputMessageTransformer) {
            transformer.visualTransform(ctx, acc)
        } else {
            acc
        }
    }
}

suspend fun List<UIMessage>.onGenerationFinish(
    transformers: List<MessageTransformer>,
    context: Context,
    model: Model,
    assistant: Assistant,
    settings: Settings,
    conversationId: Uuid? = null,
    workspaceCwd: String? = null,
    conversationModeInjectionIds: Set<Uuid> = emptySet(),
): List<UIMessage> {
    val ctx = TransformerContext(
        context = context,
        model = model,
        assistant = assistant,
        settings = settings,
        conversationId = conversationId,
        workspaceCwd = workspaceCwd,
        conversationModeInjectionIds = conversationModeInjectionIds,
    )
    return transformers.fold(this) { acc, transformer ->
        if (transformer is OutputMessageTransformer) {
            transformer.onGenerationFinish(ctx, acc)
        } else {
            acc
        }
    }
}
