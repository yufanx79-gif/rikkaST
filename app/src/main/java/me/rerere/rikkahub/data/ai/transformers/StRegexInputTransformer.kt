package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.st.regex.RegexPlacement
import me.rerere.rikkahub.data.st.regex.RegexScript
import me.rerere.rikkahub.data.st.regex.RegexScriptEngine
import me.rerere.rikkahub.data.st.regex.mergeActiveRegexScripts
import me.rerere.rikkahub.data.st.runtime.TavernRuntimeManager
import org.koin.core.component.KoinComponent
import org.koin.core.component.get

/**
 * ST 正则脚本 · 提示词通道（对齐 SillyTavern `getMessage` 的 `getRegexedString` 调用）。
 *
 * 在消息组装为提示词之前应用 `settings.regexScripts`：
 * - USER 消息 → placement = USER_INPUT
 * - ASSISTANT 消息 → placement = AI_OUTPUT
 * - Reasoning 片段 → placement = REASONING
 * - 统一 isPrompt = true，depth = 距离最新真实聊天消息的距离（0 = 最新一条）
 *
 * 对齐 ST `script.js:4496-4506`（`coreChat` 仅包含真实对话消息）：
 * 跳过 `isSynthetic`（预设槽位/jailbreak/WI/AT_DEPTH 等）、注入块、示例对话与角色卡消息，
 * 防止合成消息窃取 depth=0 或被 USER_INPUT 正则误处理。
 *
 * 不修改消息源（PORT NOTE 1）：只作用于本次发送给模型的副本；
 * 显示通道由 ChatMessage / ChatMessageReasoning 在渲染时叠加，两条通道净效果与 ST 等价。
 */
object StRegexInputTransformer : InputMessageTransformer, KoinComponent {
    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        val scripts = mergeActiveRegexScripts(ctx.settings, ctx.assistant, ctx.conversationModeInjectionIds)
        if (scripts.isEmpty()) return messages

        val settingsStore = get<SettingsStore>()
        val vars = PlaceholderTransformer.createVars(settingsStore, ctx.settings)
        val placeholderCtx = PlaceholderCtx(
            context = ctx.context,
            settingsStore = settingsStore,
            settings = ctx.settings,
            model = ctx.model,
            assistant = ctx.assistant,
            messages = messages,
            conversationId = ctx.conversationId,
            generationType = ctx.generationType,
            swipeMeta = ctx.swipeMeta,
            conversationModeInjectionIds = ctx.conversationModeInjectionIds,
        )
        val substitute: (String) -> String = { text ->
            StMacroSupport.substitute(text, placeholderCtx, vars, DefaultPlaceholderProvider)
        }

        val result = applyStRegexInput(
            messages = messages,
            scripts = scripts,
            substitute = substitute,
            onUserMessageWiped = { msgIdx, depth, offender, beforeLen ->
                val scriptDesc = if (offender != null) {
                    "id=${offender.id} name=${offender.scriptName} group=${offender.sourcePresetGroup ?: "global"} minD=${offender.minDepth} maxD=${offender.maxDepth}"
                } else {
                    "combined-scripts"
                }
                TavernRuntimeManager.appendLog(
                    "warn",
                    "[regex-guard] USER_INPUT regex wiped non-empty user msg to empty: idx=$msgIdx depth=$depth beforeLen=$beforeLen $scriptDesc",
                )
            },
        )
        vars.flush()
        return result
    }
}

internal fun UIMessage.isRealChatMessageForSt(): Boolean =
    !isSynthetic &&
        !isInjectedBlock() &&
        (role == MessageRole.USER || role == MessageRole.ASSISTANT) &&
        annotations.none { a ->
            a is UIMessageAnnotation.ExampleMessage || a is UIMessageAnnotation.CharacterCardData
        }

internal fun applyStRegexInput(
    messages: List<UIMessage>,
    scripts: List<RegexScript>,
    substitute: (String) -> String = { it },
    onUserMessageWiped: ((msgIdx: Int, depth: Int, offender: RegexScript?, beforeLen: Int) -> Unit)? = null,
): List<UIMessage> {
    if (scripts.isEmpty()) return messages
    val realChatDepthByIndex = computeRealChatDepthMap(messages)
    return messages.mapIndexed { index, message ->
        if (!message.isRealChatMessageForSt()) return@mapIndexed message
        val placement = when (message.role) {
            MessageRole.USER -> RegexPlacement.USER_INPUT
            MessageRole.ASSISTANT -> RegexPlacement.AI_OUTPUT
            else -> null
        } ?: return@mapIndexed message
        val depth = realChatDepthByIndex[index] ?: return@mapIndexed message
        val nextParts = message.parts.map { part ->
            when (part) {
                is UIMessagePart.Text -> {
                    val before = part.text
                    val subCache = if (onUserMessageWiped != null && placement == RegexPlacement.USER_INPUT) HashMap<String, String>() else null
                    val cachedSub: (String) -> String = if (subCache != null) {
                        { raw -> subCache.getOrPut(raw) { substitute(raw) } }
                    } else {
                        substitute
                    }
                    val after = RegexScriptEngine.getRegexedString(
                        rawString = before,
                        scripts = scripts,
                        placement = placement,
                        isPrompt = true,
                        depth = depth,
                        substitute = cachedSub,
                    )
                    if (placement == RegexPlacement.USER_INPUT && before.isNotBlank() && after.isBlank() && onUserMessageWiped != null) {
                        val offender = findFirstWipingScript(before, scripts, placement, depth) { raw ->
                            subCache?.get(raw) ?: raw
                        }
                        onUserMessageWiped(index, depth, offender, before.length)
                    }
                    part.copy(text = after)
                }
                is UIMessagePart.Reasoning -> part.copy(
                    reasoning = RegexScriptEngine.getRegexedString(
                        rawString = part.reasoning,
                        scripts = scripts,
                        placement = RegexPlacement.REASONING,
                        isPrompt = true,
                        depth = depth,
                        substitute = substitute,
                    )
                )
                else -> part
            }
        }
        message.copy(parts = nextParts)
    }
}

private fun findFirstWipingScript(
    rawText: String,
    scripts: List<RegexScript>,
    placement: Int,
    depth: Int,
    substitute: (String) -> String,
): RegexScript? {
    var current = rawText
    for (script in scripts) {
        val next = RegexScriptEngine.getRegexedString(
            rawString = current,
            scripts = listOf(script),
            placement = placement,
            isPrompt = true,
            depth = depth,
            substitute = substitute,
        )
        if (current.isNotBlank() && next.isBlank()) return script
        current = next
    }
    return null
}

/**
 * 严格按真实聊天消息（USER / ASSISTANT，排除 isSynthetic、注入块、示例与角色卡）倒序计算 0-based depth，
 * 避免尾部 jailbreak / AT_DEPTH / AFTER_DIALOG 注入块把最新一条真实消息的 depth 偏移成 >=1。
 */
internal fun computeRealChatDepthMap(messages: List<UIMessage>): Map<Int, Int> {
    val realIndices = messages.indices.filter { idx -> messages[idx].isRealChatMessageForSt() }
    val out = HashMap<Int, Int>(realIndices.size)
    val lastPos = realIndices.lastIndex
    realIndices.forEachIndexed { pos, msgIdx ->
        out[msgIdx] = lastPos - pos
    }
    return out
}
