package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.data.model.replaceRegexes
import me.rerere.rikkahub.data.st.regex.RegexScript
import me.rerere.rikkahub.data.st.regex.applyPersistedStRegexToParts
import me.rerere.rikkahub.data.st.regex.mergeActiveRegexScripts
import org.koin.core.component.KoinComponent
import org.koin.core.component.get

/**
 * 将 SillyTavern 遗留尖括号宏（`<USER>` / `<CHAR>` / `<BOT>`）归一化为 `{{user}}` / `{{char}}`，
 * 避免上游 `StMacroSupport.substitute` 的 `!text.contains("{{")` 快路径提前跳过纯遗留宏文本。
 */
internal fun normalizeLegacyAngleMacrosForSt(text: String): String {
    if (!text.contains('<')) return text
    return text
        .replace("<USER>", "{{user}}", ignoreCase = true)
        .replace("<CHAR>", "{{char}}", ignoreCase = true)
        .replace("<BOT>", "{{char}}", ignoreCase = true)
}

object RegexOutputTransformer : OutputMessageTransformer, KoinComponent {
    override suspend fun visualTransform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        val assistant = ctx.assistant
        if (assistant.regexes.isEmpty()) return messages // No regexes, return original messages
        return messages.map { message ->
            val scope = when (message.role) {
                MessageRole.ASSISTANT -> AssistantAffectScope.ASSISTANT
                else -> return@map message // Skip non-assistant messages
            }
            message.copy(
                parts = message.parts.map { part ->
                    when (part) {
                        is UIMessagePart.Text -> {
                            part.copy(text = part.text.replaceRegexes(assistant, scope, visual = false))
                        }

                        is UIMessagePart.Reasoning -> {
                            part.copy(reasoning = part.reasoning.replaceRegexes(assistant, scope, visual = false))
                        }

                        else -> part
                    }
                }
            )
        }
    }

    /**
     * 对齐 SillyTavern `script.js:5503, 6481`：
     * - 仅作用于本轮新生成的最后一条 `ASSISTANT` 消息，绝不重复处理历史楼层；
     * - `Text` 走 `AI_OUTPUT`，`Reasoning` 走 `REASONING`，统一 `isMarkdown = false, isPrompt = false, depth = null`
     *   （上游非临时落盘通道不传 `depth`，故带 `minDepth`/`maxDepth` 的非临时脚本同样生效）。
     */
    internal fun applyGenerationFinishStRegex(
        messages: List<UIMessage>,
        scripts: List<RegexScript>,
        substitute: (String) -> String = { it },
    ): List<UIMessage> {
        if (messages.isEmpty() || scripts.isEmpty()) return messages
        val lastIndex = messages.lastIndex
        val lastMessage = messages[lastIndex]
        if (lastMessage.role != MessageRole.ASSISTANT) return messages

        val updatedParts = applyPersistedStRegexToParts(
            parts = lastMessage.parts,
            role = MessageRole.ASSISTANT,
            scripts = scripts,
            isEdit = false,
            depth = null,
            substitute = substitute,
        )
        if (updatedParts == lastMessage.parts) return messages
        return messages.toMutableList().apply {
            this[lastIndex] = lastMessage.copy(parts = updatedParts)
        }
    }

    override suspend fun onGenerationFinish(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        if (messages.isEmpty()) return messages
        val lastMessage = messages.last()
        if (lastMessage.role != MessageRole.ASSISTANT) return messages

        val scripts = mergeActiveRegexScripts(
            settings = ctx.settings,
            assistant = ctx.assistant,
            extraModeInjectionIds = ctx.conversationModeInjectionIds,
        )
        if (scripts.isEmpty()) return messages

        val charName = ctx.assistant.tavernData?.nickname?.takeIf { it.isNotBlank() }
            ?: ctx.assistant.name
        val userName = ctx.settings.personas.firstOrNull { it.id == ctx.settings.activePersonaId }?.name
            ?.takeIf { it.isNotBlank() }
            ?: ctx.settings.displaySetting.userNickname.ifBlank { "User" }

        val settingsStore = runCatching { get<SettingsStore>() }.getOrNull()
        val vars = settingsStore?.let { PlaceholderTransformer.createVars(it, ctx.settings) }
        val placeholderCtx = settingsStore?.let {
            PlaceholderCtx(
                context = ctx.context,
                settingsStore = it,
                settings = ctx.settings,
                model = ctx.model,
                assistant = ctx.assistant,
                messages = messages,
                conversationId = ctx.conversationId,
                generationType = ctx.generationType,
                swipeMeta = ctx.swipeMeta,
                conversationModeInjectionIds = ctx.conversationModeInjectionIds,
            )
        }
        val substitute: (String) -> String = { text ->
            val normalized = normalizeLegacyAngleMacrosForSt(text)
            if (placeholderCtx != null && vars != null) {
                if (normalized.contains("{{")) {
                    StMacroSupport.substitute(normalized, placeholderCtx, vars, DefaultPlaceholderProvider)
                } else {
                    text
                }
            } else {
                normalized.replace("{{char}}", charName, ignoreCase = true)
                    .replace("{{user}}", userName, ignoreCase = true)
            }
        }

        val updated = applyGenerationFinishStRegex(
            messages = messages,
            scripts = scripts,
            substitute = substitute,
        )
        vars?.flush()
        return updated
    }
}
