package me.rerere.rikkahub.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.core.ReasoningLevel
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.MessageStyleOverride
import me.rerere.rikkahub.utils.SimpleCache
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

/** 助手级工具调用策略。null 表示自动：普通助手 auto，酒馆角色卡 none。 */
@Serializable
enum class ToolPolicy {
    @SerialName("none")
    NONE,

    @SerialName("auto")
    AUTO,

    @SerialName("required")
    REQUIRED,
}

@Serializable
data class Assistant(
    val id: Uuid = Uuid.random(),
    val chatModelId: Uuid? = null, // 如果为null, 使用全局默认模型
    val name: String = "",
    val avatar: Avatar = Avatar.Dummy,
    val useAssistantAvatar: Boolean = false, // 使用助手头像替代模型头像
    val tags: List<Uuid> = emptyList(),
    val systemPrompt: String = "",
    val temperature: Float? = null,
    val topP: Float? = null,
    // 上下文消息条数上限, 超出后阶梯式截断; 0 表示不限制
    val contextMessageLimit: Int = 0,
    val streamOutput: Boolean = true,
    val enableMemory: Boolean = false,
    val useGlobalMemory: Boolean = false, // 使用全局共享记忆而非助手隔离记忆
    val autoConsolidateMemory: Boolean = true, // 对话停下来后在后台自动整理记忆; 关闭后只能手动整理
    val enableRecentChatsReference: Boolean = false,
    val messageTemplate: String = "{{ message }}",
    val contextTemplate: String = DEFAULT_CONTEXT_TEMPLATE, // 上下文组装模板（ADF风格）
    val instructTemplate: InstructTemplate = InstructTemplate(), // Instruct 序列模板（ST Advanced Formatting）
    val presetMessages: List<UIMessage> = emptyList(),
    val quickMessageIds: Set<Uuid> = emptySet(),
    val regexes: List<AssistantRegex> = emptyList(),
    val reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
    val maxTokens: Int? = null,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBodies: List<CustomBody> = emptyList(),
    val mcpServers: Set<Uuid> = emptySet(),
    val localTools: List<LocalToolOption> = listOf(
        LocalToolOption.TimeInfo,
        LocalToolOption.FileTools,
        LocalToolOption.ShellTools,
        LocalToolOption.TaskTools,
        LocalToolOption.Calculator,
        LocalToolOption.AskUser,
        LocalToolOption.Clipboard,
    ),
    val enableWebSearch: Boolean = false, // 网络搜索开关(每个助手独立)
    val workspaceId: Uuid? = null,
    val background: String? = null, // 聊天页背景图地址(本地文件 URI 或网络 URL), 为 null 时无背景
    val backgroundOpacity: Float = 1.0f, // 背景图不透明度(0~1)
    val useGradientBackground: Boolean = false, // 开启后聊天页使用动态渐变背景
    val modeInjectionIds: Set<Uuid> = emptySet(),      // 关联的模式注入 ID
    val lorebookIds: Set<Uuid> = emptySet(),            // 关联的 Lorebook ID
    val enabledSkills: Set<String> = emptySet(),        // 启用的 skill 名称列表
    val enableTimeReminder: Boolean = false,            // 时间间隔提醒注入
    val timeReminderIntervalMinutes: Int = 60,          // 时间提醒间隔（分钟，至少 1 分钟）
    val allowConversationSystemPrompt: Boolean = false, // 允许对话单独重写 system prompt
    val allowConversationPromptInjection: Boolean = false, // 允许对话单独绑定提示词注入
    val tavernData: TavernCharacterData? = null,       // 酒馆角色卡结构化数据（从PNG/JSON导入时填充）
    /**
     * [v233 主人补充需求] 助手级「消息样式」覆盖：**null = 跟随全局**（settings.messageStyle）。
     * 有些角色卡不适合消息分块（如逐字演出的对话卡），主人要求在助手编辑页里单独改，只影响本助手。
     * 当前覆盖分块相关字段：splitSegmentsAsBubbles（分段多气泡）/ assistantBubbleWrapContent（贴合内容）。
     */
    val messageStyleOverride: MessageStyleOverride? = null,
    val enableTools: Boolean = true,                    // 助手级工具总开关
    val toolPolicy: ToolPolicy? = null,                 // null=自动（酒馆卡默认关闭，普通助手 auto）
    val toolRecurringLimit: Int = 2,                    // 单批同工具调用上限
    val totalStepsLimit: Int = 16,                      // 总工具调用轮数上限
    val toolExecTimeout: Int = 120,                     // 单工具执行超时(秒)
    val jsTimeout: Int = 15,                            // JavaScript引擎超时(秒)
    val shellTimeout: Int = 60,                         // Shell命令超时(秒)
    val enableKnowledgeBase: Boolean = false,           // 启用知识库检索
    val talkativeness: Float = 0.5f,                    // 群聊发言倾向 (0-1)，酒馆对齐
    val embeddingModelId: Uuid? = null,                  // 专用embedding模型（null=使用全局/聊天模型）
    val enableAutoCompact: Boolean = true,               // 自动压缩对话历史（token过多时）
    /**
     * 主动记忆提醒：开启后每隔 [proactiveMemoryInterval] 条用户消息，在主对话里追加一条
     * 「检查是否有值得长期记住的信息」的提醒，让模型在对话中及时写入。
     *
     * 与后台整理（[autoConsolidateMemory]）互补：这条负责及时，后台负责补漏和去重。
     * 间隔由代码控制而不是写进提示词，模型数不准轮次。
     */
    val enableProactiveMemory: Boolean = false,
    val proactiveMemoryInterval: Int = 5,
    /** 空 = 用内置默认提示词 */
    val proactiveMemoryPrompt: String = "",
)

/** 解析实际生效的工具策略：未显式设置时，酒馆角色卡默认关闭，普通助手保持 auto。 */
fun Assistant.effectiveToolPolicy(): ToolPolicy {
    if (!enableTools) return ToolPolicy.NONE
    return toolPolicy ?: if (tavernData != null) ToolPolicy.NONE else ToolPolicy.AUTO
}

fun Assistant.effectiveToolsEnabled(): Boolean = effectiveToolPolicy() != ToolPolicy.NONE

/** 酒馆角色扮演即使显式开启工具，也把单轮工具轮数限制在 1–2 次，避免模型把叙事变成工具调用。 */
fun Assistant.effectiveMaxToolSteps(): Int {
    val base = totalStepsLimit.coerceAtLeast(1)
    // [P0 修复] 旧实现把酒馆卡硬压到 2 步。一次 step 等于一次完整模型请求，
    // 压到 2 只够「1 轮工具 + 1 次收尾」，模型连续两轮要工具就直接没有正文。
    // 上限保留但放宽到 8，与「防频繁调工具」的目标仍然一致（默认 ToolPolicy 仍是 NONE）。
    //
    // [P0 修复 256 步] 这里过去**没有绝对上限**，`totalStepsLimit` 可以被设成 256，
    // 模型一旦进入「反复调工具」的循环就会真的发 256 次请求（真机日志：
    // `[final-turn] no narration after 256 step(s)`）。非酒馆助手也要有天花板。
    return if (tavernData != null) {
        base.coerceAtMost(TAVERN_MAX_TOOL_STEPS)
    } else {
        base.coerceAtMost(ABSOLUTE_MAX_TOOL_STEPS)
    }
}

/** 酒馆卡单轮允许的模型往返次数上限（含工具轮）。 */
const val TAVERN_MAX_TOOL_STEPS: Int = 8

/**
 * 非酒馆助手单轮允许的模型往返次数**绝对**上限。
 *
 * 只是防呆：正常多步任务 5~15 步就够。设成 256 这种值会让模型一旦陷入工具循环
 * 就真的发 256 次请求，既烧钱又永远出不来正文。
 */
const val ABSOLUTE_MAX_TOOL_STEPS: Int = 40

@Serializable
data class QuickMessage(
    val id: Uuid = Uuid.random(),
    val title: String = "",
    val content: String = "",
    /** 快速回复自动执行（对齐酒馆 QR）：点击时直接运行——`/`开头按 STscript 执行，否则直接发送消息。 */
    val autoExecute: Boolean = false,
    /** Quick Reply v2 所属集合名称（默认 "Default"） */
    val setName: String = "Default",
    /** 所属集合是否启用 */
    val setEnabled: Boolean = true,
    /** 绑定作用域："global" | "character" | "chat" */
    val scope: String = "global",
    /** 世界书条目或自动触发器关联的 automationId */
    val automationId: String = "",
    /** 打开会话/应用启动时自动执行（对齐 QR v2 executeOnStartup） */
    val executeOnStartup: Boolean = false,
    /** 用户发送消息时自动执行（对齐 QR v2 executeOnUser） */
    val executeOnUser: Boolean = false,
    /** AI 回复完成时自动执行（对齐 QR v2 executeOnAi） */
    val executeOnAi: Boolean = false,
    /** 切换会话时自动执行（对齐 QR v2 executeOnChatChange） */
    val executeOnChatChange: Boolean = false,
    /** 群聊成员点名生成前自动执行（对齐 QR v2 executeOnGroupMemberDraft） */
    val executeOnGroupMemberDraft: Boolean = false,
    /** 是否显示在右键/上下文菜单 */
    val contextMenu: Boolean = false,
    /** 是否在快捷栏隐藏按钮（仅通过 /qr 或钩子调用） */
    val hidden: Boolean = false,
    /** 是否阻止自动触发执行（对齐 QR v2 preventAutoExecute） */
    val preventAutoExecute: Boolean = false,
)

@Serializable
data class AssistantMemory(
    val id: Int,
    val content: String = "",
)

@Serializable
enum class AssistantAffectScope {
    USER,
    ASSISTANT,
}

@Serializable
data class AssistantRegex(
    val id: Uuid,
    val name: String = "",
    val enabled: Boolean = true,
    val findRegex: String = "", // 正则表达式
    val replaceString: String = "", // 替换字符串
    val affectingScope: Set<AssistantAffectScope> = setOf(),
    val visualOnly: Boolean = false, // 是否仅在视觉上影响
)

// 流式输出时每个chunk都会调用replaceRegexes，正则必须缓存编译结果，
// 否则长回复期间会重复编译上万次；编译失败也缓存，避免反复构造异常
private val regexCache = SimpleCache.builder<String, Result<Regex>>()
    .expireAfterWrite(10, TimeUnit.MINUTES)
    .build()

private fun compileRegexCached(pattern: String): Regex? {
    regexCache.getIfPresent(pattern)?.let { return it.getOrNull() }
    val result = runCatching {
        // 官方酒馆脚本支持 /pattern/flags 内联形式（如 /(?<=x)y/g），Kotlin Regex 不支持，解析成 flags + pattern
        val slashForm = Regex("""^/(.*)/([a-z]*)$""", RegexOption.DOT_MATCHES_ALL).matchEntire(pattern)
        if (slashForm != null) {
            val body = slashForm.groupValues[1]
            val flagChars = slashForm.groupValues[2]
            var options = 0
            for (c in flagChars) {
                options = when (c) {
                    'i' -> options or RegexOption.IGNORE_CASE.value
                    'm' -> options or RegexOption.MULTILINE.value
                    's' -> options or RegexOption.DOT_MATCHES_ALL.value
                    'x' -> options or RegexOption.COMMENTS.value
                    'u', 'y', 'g', 'd' -> options // JS 独有/默认标志，忽略
                    else -> throw IllegalArgumentException("Unknown regex flag: $c")
                }
            }
            // options 是 Pattern 位标志（Int），Kotlin Regex 构造需要 Set<RegexOption>
            val optionSet = RegexOption.entries.filter { options and it.value != 0 }.toSet()
            Regex(body, optionSet)
        } else {
            Regex(pattern)
        }
    }.onFailure { it.printStackTrace() }
    regexCache.put(pattern, result)
    return result.getOrNull()
}

fun List<UIMessagePart>.replaceUserRegexes(assistant: Assistant): List<UIMessagePart> = map { part ->
    if (part is UIMessagePart.Text) {
        part.copy(text = part.text.replaceRegexes(assistant, AssistantAffectScope.USER, visual = false))
    } else {
        part
    }
}

fun String.replaceRegexes(
    assistant: Assistant?,
    scope: AssistantAffectScope,
    visual: Boolean = false
): String {
    if (assistant == null) return this
    if (assistant.regexes.isEmpty()) return this
    return assistant.regexes.fold(this) { acc, regex ->
        if (regex.enabled && regex.visualOnly == visual && regex.affectingScope.contains(scope)) {
            replaceWithRegex(acc, regex)
        } else {
            acc
        }
    }
}

private fun replaceWithRegex(input: String, regex: AssistantRegex): String {
    val compiled = compileRegexCached(regex.findRegex)
    // 官方酒馆：替换字符串里的 {{match}}（不区分大小写）= 当前完整匹配，等价 $0
    val replacement = regex.replaceString.replace(
        Regex("""\{\{match\}\}""", RegexOption.IGNORE_CASE),
        "$0",
    )
    if (compiled != null) {
        try {
            return input.replace(regex = compiled, replacement = replacement)
        } catch (e: Exception) {
            e.printStackTrace()
            // 替换字符串可能引用不存在的分组，失败时返回原字符串
            return input
        }
    }
    // 编译失败：尝试变长 lookbehind 模拟（官方 JS 引擎支持，java.util.regex 不支持）
    val simulated = VariableLookbehind.replace(input, regex.findRegex, replacement)
    return simulated ?: input
}

/**
 * 变长 lookbehind 模拟（官方酒馆正则脚本常用 (?<=...) 变长断言，JS 支持而 java.util.regex 只支持固定长度）。
 *
 * 策略（只处理模式开头的 lookbehind，官方脚本的变长断言几乎都在开头）：
 * 1. 提取开头的 (?<=P) / (?<!P)，P 内不允许捕获组（移除后 $N 编号会错乱）
 * 2. 剩余主体编译，逐匹配验证"匹配位置之前的前缀以 P 结尾 / 不以 P 结尾"
 * 3. 验证通过的匹配手动应用替换字符串（支持 $N / ${name} / $& 引用）
 */
private object VariableLookbehind {
    fun replace(input: String, pattern: String, replacement: String): String? {
        val leading = extractLeadingLookbehinds(pattern) ?: return null
        val (assertions, body) = leading
        if (body.isEmpty()) return null
        val bodyRegex = runCatching { Regex(body) }.getOrNull() ?: return null
        val compiledAssertions = assertions.map { (negative, p) ->
            val compiled = runCatching { Regex(p) }.getOrNull() ?: return null
            Triple(negative, compiled, p)
        }

        val out = StringBuilder()
        var last = 0
        for (m in bodyRegex.findAll(input)) {
            val pass = compiledAssertions.all { (negative, compiled, _) ->
                val prefixOk = prefixEndsWith(input, m.range.first, compiled)
                if (negative) !prefixOk else prefixOk
            }
            if (!pass) continue
            out.append(input, last, m.range.first)
            out.append(applyReplacement(m, replacement))
            last = m.range.last + 1
        }
        out.append(input, last)
        return out.toString()
    }

    /** 前缀 input[0..end) 是否存在以 end 结束的匹配（即 lookbehind 断言成立）。 */
    private fun prefixEndsWith(input: String, end: Int, compiled: Regex): Boolean {
        for (m in compiled.findAll(input)) {
            if (m.range.first > end) return false
            if (m.range.last + 1 == end) return true
        }
        return false
    }

    /** 提取模式开头的 (?<=P) / (?<!P) 断言；P 内不允许捕获组或嵌套断言。 */
    private fun extractLeadingLookbehinds(pattern: String): Pair<List<Pair<Boolean, String>>, String>? {
        val assertions = mutableListOf<Pair<Boolean, String>>()
        var rest = pattern
        while (true) {
            if (!rest.startsWith("(?<")) break
            val negative = rest.startsWith("(?<!", 0)
            if (!negative && !rest.startsWith("(?<=", 0)) break
            val openLen = if (negative) 4 else 4
            // 扫描 P 到配对的 )（括号配对、跳过转义与字符类）
            var depth = 0
            var i = openLen
            var inClass = false
            while (i < rest.length) {
                val c = rest[i]
                if (c == '\\') {
                    i += 2
                    continue
                }
                if (c == '[') inClass = true
                if (c == ']') inClass = false
                if (!inClass) {
                    if (c == '(') depth++
                    if (c == ')') {
                        if (depth == 0) break
                        depth--
                    }
                }
                i++
            }
            if (i >= rest.length) return null
            val p = rest.substring(openLen, i)
            if (p.isEmpty() || !isSafeAssertionBody(p)) return null
            assertions.add(negative to p)
            rest = rest.substring(i + 1)
        }
        return if (assertions.isEmpty()) null else assertions to rest
    }

    /** 断言体安全：无捕获组（裸 (）、无嵌套 lookbehind、无未配对括号。 */
    private fun isSafeAssertionBody(p: String): Boolean {
        var i = 0
        var inClass = false
        while (i < p.length) {
            val c = p[i]
            if (c == '\\') {
                i += 2
                continue
            }
            if (c == '[') inClass = true
            if (c == ']') inClass = false
            if (!inClass) {
                if (c == '(') {
                    if (i + 1 < p.length && p[i + 1] == '?') {
                        // (?: (?= (?! (?<= (?<! (?<name —— 都不是捕获组
                        val special = p.substring(i, minOf(i + 4, p.length))
                        if (special.startsWith("(?<") && !special.startsWith("(?<=") && !special.startsWith("(?<!")) {
                            // (?<name> 命名捕获组，也排除
                            return false
                        }
                    } else {
                        return false
                    }
                }
            }
            i++
        }
        return true
    }

    /** 手动应用替换字符串：$N、${name}、$&（=$0）、\$ 与 \\ 转义。 */
    private fun applyReplacement(m: MatchResult, replacement: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < replacement.length) {
            val c = replacement[i]
            when {
                c == '\\' && i + 1 < replacement.length -> {
                    sb.append(replacement[i + 1])
                    i += 2
                }
                c == '$' && i + 1 < replacement.length && replacement[i + 1] == '{' -> {
                    val close = replacement.indexOf('}', i)
                    if (close > 0) {
                        val name = replacement.substring(i + 2, close)
                        val group = m.groups[name]
                        sb.append(group?.value ?: "")
                        i = close + 1
                    } else {
                        sb.append('$')
                        i++
                    }
                }
                c == '$' && i + 1 < replacement.length && replacement[i + 1] == '&' -> {
                    sb.append(m.groupValues.getOrElse(0) { "" })
                    i += 2
                }
                c == '$' -> {
                    var j = i + 1
                    while (j < replacement.length && replacement[j].isDigit()) j++
                    if (j > i + 1) {
                        val g = replacement.substring(i + 1, j).toIntOrNull() ?: 0
                        sb.append(if (g < m.groupValues.size) m.groupValues[g] else "")
                        i = j
                    } else {
                        sb.append('$')
                        i++
                    }
                }
                else -> {
                    sb.append(c)
                    i++
                }
            }
        }
        return sb.toString()
    }
}

/**
 * 注入位置
 */
@Serializable
enum class InjectionPosition {
    @SerialName("before_system_prompt")
    BEFORE_SYSTEM_PROMPT,   // 系统提示词之前

    @SerialName("after_system_prompt")
    AFTER_SYSTEM_PROMPT,    // 系统提示词之后（最常用）

    @SerialName("before_character")
    BEFORE_CHARACTER,       // 角色卡信息之前（酒馆 before_char）

    @SerialName("after_character")
    AFTER_CHARACTER,        // 角色卡信息之后（酒馆 after_char）

    @SerialName("antagonize")
    ANTAGONIZE,             // 对抗位：角色卡与对话之间（酒馆 antagonize）

    @SerialName("top_of_chat")
    TOP_OF_CHAT,            // 对话最开头（第一条用户消息之前）

    @SerialName("bottom_of_chat")
    BOTTOM_OF_CHAT,         // 最新消息之前（当前用户输入之前）

    @SerialName("after_dialog")
    AFTER_DIALOG,           // 最近一条 AI 回复之后（酒馆 after_dialog）

    @SerialName("at_depth")
    AT_DEPTH,               // 在指定深度位置插入（从最新消息往前数）

    @SerialName("author_note")
    AUTHOR_NOTE,            // Author's Note 位置（兼容旧值，同 BEFORE_AUTHOR_NOTE）

    @SerialName("before_author_note")
    BEFORE_AUTHOR_NOTE,     // 官方 ANTop (position=2)：Author's Note 之前

    @SerialName("after_author_note")
    AFTER_AUTHOR_NOTE,      // 官方 ANBottom (position=3)：Author's Note 之后

    @SerialName("em_top")
    EM_TOP,                 // 官方 EMTop：示例消息之前

    @SerialName("em_bottom")
    EM_BOTTOM,              // 官方 EMBottom：示例消息之后

    @SerialName("outlet")
    OUTLET,                 // 官方 outlet：不直接注入，经 {{outlet::name}} 宏引用展开
}

/**
 * 提示词注入
 *
 * - ModeInjection: 基于模式开关的注入（如学习模式）
 * - RegexInjection: 基于正则匹配的注入（Lorebook）
 */
@Serializable
sealed class PromptInjection {
    abstract val id: Uuid
    abstract val name: String
    abstract val enabled: Boolean
    abstract val priority: Int
    abstract val position: InjectionPosition
    abstract val content: String
    abstract val injectDepth: Int  // 当 position 为 AT_DEPTH 时使用，表示从最新消息往前数的位置
    abstract val role: MessageRole  // 注入角色：USER 或 ASSISTANT

    /**
     * 模式注入 - 基于开关状态触发
     */
    @Serializable
    @SerialName("mode")
    data class ModeInjection(
        override val id: Uuid = Uuid.random(),
        override val name: String = "",
        override val enabled: Boolean = true,
        override val priority: Int = 0,
        override val position: InjectionPosition = InjectionPosition.AFTER_SYSTEM_PROMPT,
        override val content: String = "",
        override val injectDepth: Int = 4,
        override val role: MessageRole = MessageRole.USER,
        val presetGroup: String? = null,                 // 预设来源分组（酒馆预设文件名；null=未分组）
        // ===== [第6轮 D3] 酒馆预设字段补齐：以下 4 个字段 ST 预设里**大量存在**，
        // 而旧解析器一个都不读 ⇒ 用户实测「预设导进来字段丢了」。这里先做到「一行都不丢」，
        // 执行语义按 App 现状保守处理，不擅自替卡改行为。
        // 实测（用户给的 3 个预设）：system_prompt 118/66/144 条、forbid_overrides 118/66/142、
        // injection_order 112/66/80、injection_trigger 3/66/79。
        val presetSystemPrompt: Boolean = false,         // ST prompts[].system_prompt（role=system 的 relative 块标记）
        val injectionOrder: Int = 0,                     // ST prompts[].injection_order（absolute 注入的同深度排序）
        val triggers: List<String> = emptyList(),        // ST prompts[].injection_trigger（生成类型过滤；在 PromptInjectionTransformer 中按 generationType 过滤）
        val forbidOverrides: Boolean = false,            // ST prompts[].forbid_overrides（暂只存，本 App 无 override 机制）
        val explicitOrder: Int? = null,                  // 预览拖拽跨组（预设条目 vs 独立规则）统一升序键；null 回落原桶序
    ) : PromptInjection()

    /**
     * 正则注入 - 基于内容匹配触发（世界书）
     */
    @Serializable
    @SerialName("regex")
    data class RegexInjection(
        override val id: Uuid = Uuid.random(),
        override val name: String = "",
        override val enabled: Boolean = true,
        override val priority: Int = 0,
        override val position: InjectionPosition = InjectionPosition.AFTER_SYSTEM_PROMPT,
        override val content: String = "",
        override val injectDepth: Int = 4,
        override val role: MessageRole = MessageRole.USER,
        val keywords: List<String> = emptyList(),       // 主触发关键词
        val secondaryKeys: List<String> = emptyList(), // 二级触发关键词
        val useRegex: Boolean = false,                  // 是否使用正则匹配
        val caseSensitive: Boolean = false,             // 大小写敏感
        val matchWholeWords: Boolean = false,           // 整词匹配（酒馆 match_whole_words）
        val scanDepth: Int? = null,                     // 扫描最近N条消息；null = 用全局默认（官方 world_info_depth=2）
        val constantActive: Boolean = false,            // 常驻激活（无需匹配）
        val selective: Boolean = true,                  // 是否启用二级关键词逻辑（对齐 ST 1.19 默认 true）
        val selectiveLogic: SelectiveLogic = SelectiveLogic.AND_ANY, // 触发逻辑
        val group: String = "",                         // 分组标签（同组条目互斥时只激活一个）
        val groupWeight: Int = 100,                     // 同组权重（随机选择时使用）
        val groupOverride: Boolean = false,             // 是否覆盖同组其他条目
        val probability: Int = 100,                     // 触发概率 0-100
        val sticky: Int = 0,                         // 激活后持续保留N轮（0=不粘）
        val cooldown: Int = 0,                          // 冷却轮数（0=无冷却）
        val delay: Int = 0,                             // 延迟激活轮数（0=立即，酒馆 extensions.delay）
        val excludeRecursion: Boolean = false,          // 内容不参与递归扫描（酒馆 extensions.exclude_recursion）
        val preventRecursion: Boolean = false,          // 禁止被递归触发（酒馆 extensions.prevent_recursion）
        // 官方 extensions.delay_until_recursion：true 或数字层级（1/2/3…）；0=关闭
        @Serializable(with = DelayUntilRecursionSerializer::class)
        val delayUntilRecursion: Int = 0,
        // 官方 extensions.outlet_name：position=OUTLET 条目的出口名（被 {{outlet::name}} 引用时展开）
        val outletName: String = "",
        val useProbability: Boolean = true,              // 是否启用概率过滤（false=忽略probability直接触发）
        val inclusionGroup: String = "",                 // 本地遗留字段（官方无此字段；官方分组用顶层 group 逗号分隔）
        val useGroupScoring: Boolean = false,            // 酒馆 extensions.use_group_scoring（按匹配关键词数选组胜者）
        val groupPriority: Boolean = false,              // 本地遗留字段（官方无此字段；官方优先用 group_override）
        val automationId: String = "",                   // 酒馆 extensions.automation_id（本App暂不执行，仅保留）
        val displayIndex: Int = 0,                       // 酒馆 display_index（展示顺序）
        val displayPosition: Int = 0,                    // 酒馆 display_position（展示位置）
        val triggers: List<String> = emptyList(),        // 酒馆 triggers（生成类型过滤；在 PromptInjectionTransformer 中按 generationType 过滤）
        val matchPersonaDescription: Boolean = false,    // 酒馆 extensions.match_persona_description
        val matchCharacterDescription: Boolean = false,  // 酒馆 extensions.match_character_description
        val matchCharacterPersonality: Boolean = false,  // 酒馆 extensions.match_character_personality
        val matchCharacterDepthPrompt: Boolean = false,  // 酒馆 extensions.match_character_depth_prompt
        val matchScenario: Boolean = false,              // 酒馆 extensions.match_scenario
        val matchCreatorNotes: Boolean = false,          // 酒馆 extensions.match_creator_notes
        val ignoreBudget: Boolean = false,               // 酒馆 extensions.ignore_budget
        val excludeKeys: List<String> = emptyList(),     // CCv3 @@exclude_keys 独立排除关键词（不污染正向 secondaryKeys）
        val characterFilterNames: List<String> = emptyList(), // 酒馆 characterFilter.names
        val characterFilterTags: List<String> = emptyList(),  // 酒馆 characterFilter.tags
        val characterFilterIsExclude: Boolean = false,        // 酒馆 characterFilter.isExclude（true=排除匹配角色，false=仅限匹配角色）
        val vectorized: Boolean = false,                      // 酒馆 vectorized（无关键词命中时允许向量语义相似度激活）
        val addMemo: Boolean = true,                          // 酒馆 addMemo（显示备注标题）
    ) : PromptInjection() {
        /**
         * 校验当前角色是否满足世界书条目的 characterFilter 过滤条件（对齐官方 world-info.js checkWorldInfo）。
         * 当 names 与 tags 均为空时不做限制（返回 true）。
         */
        fun matchesCharacterFilter(assistant: Assistant): Boolean {
            if (characterFilterNames.isEmpty() && characterFilterTags.isEmpty()) return true
            val charNames = buildSet {
                if (assistant.name.isNotBlank()) add(assistant.name.trim().lowercase())
                assistant.tavernData?.name?.takeIf { it.isNotBlank() }?.let { add(it.trim().lowercase()) }
                assistant.tavernData?.nickname?.takeIf { it.isNotBlank() }?.let { add(it.trim().lowercase()) }
            }
            val charTags = assistant.tavernData?.tags.orEmpty().map { it.trim().lowercase() }.toSet()
            val nameHit = characterFilterNames.any { it.trim().lowercase() in charNames }
            val tagHit = characterFilterTags.any { it.trim().lowercase() in charTags }
            val anyHit = nameHit || tagHit
            return if (characterFilterIsExclude) !anyHit else anyHit
        }
    }
}

/**
 * selectiveLogic 触发逻辑
 */
@Serializable
enum class SelectiveLogic {
    @SerialName("and_any")
    AND_ANY,      // 官方 0：主关键词命中 + 任一二级关键词命中（默认）
    @SerialName("and_all")
    AND_ALL,      // 官方 3：主关键词命中 + 全部二级关键词命中
    @SerialName("or_any")
    OR_ANY,       // 本地遗留扩展（官方无此模式）
    @SerialName("not_any")
    NOT_ANY,      // 官方 2：主关键词命中 + 没有任何二级关键词命中
    @SerialName("not_all")
    NOT_ALL,      // 官方 1：主关键词命中 + 二级关键词非全部命中
}

/**
 * 官方 extensions.delay_until_recursion 序列化：接受 true/false、数字层级（1/2/3…）与字符串，
 * 统一存成 Int（0=关闭，N=第 N 级）。
 */
object DelayUntilRecursionSerializer : kotlinx.serialization.KSerializer<Int> {
    override val descriptor = kotlinx.serialization.descriptors.PrimitiveSerialDescriptor(
        "DelayUntilRecursion",
        kotlinx.serialization.descriptors.PrimitiveKind.INT,
    )

    override fun serialize(encoder: kotlinx.serialization.encoding.Encoder, value: Int) {
        encoder.encodeInt(value)
    }

    override fun deserialize(decoder: kotlinx.serialization.encoding.Decoder): Int {
        val element = (decoder as? kotlinx.serialization.json.JsonDecoder)
            ?.decodeJsonElement()
            ?: return decoder.decodeInt()
        val content = element.jsonPrimitive.contentOrNull ?: return 0
        content.toBooleanStrictOrNull()?.let { return if (it) 1 else 0 }
        return content.toIntOrNull() ?: 0
    }
}

/**
 * Lorebook - 组织管理多个 RegexInjection
 */
@Serializable
data class Lorebook(
    val id: Uuid = Uuid.random(),
    val name: String = "",
    val description: String = "",
    val enabled: Boolean = true,
    val entries: List<PromptInjection.RegexInjection> = emptyList(),
    // 是否来自角色卡内嵌世界书（官方 world_info_character_strategy 排序用）
    val isCharacterBook: Boolean = false,
)

/**
 * 检查 RegexInjection 是否被触发
 *
 * @param context 要扫描的上下文文本
 * @return 是否触发
 */
fun PromptInjection.RegexInjection.isTriggered(
    context: String,
    activeSticky: Boolean = false,
    rollProbability: Boolean = true,
    substituteKey: (String) -> String = { it },
): Boolean {
    if (!enabled) return false

    // 粘性条目在激活后持续生效
    if (sticky > 0 && activeSticky) return true

    // 概率过滤（useProbability=false 时跳过；官方对 constant 条目同样掷概率）
    if (rollProbability) {
        val effectiveProb = if (useProbability) probability else 100
        if (effectiveProb < 100 && kotlin.random.Random.nextInt(100) >= effectiveProb) return false
    }

    // @@exclude_keys 独立排除判定（对普通条目与 constantActive 常驻条目均生效）
    val effectiveExcludeKeys = if (excludeKeys.isNotEmpty()) excludeKeys else parseWorldInfoDecorators(content).excludeKeys
    if (effectiveExcludeKeys.isNotEmpty() && matchesAnyKey(effectiveExcludeKeys, context, substituteKey)) return false

    // 官方：constant 条目无需关键词即可激活（概率已参与）
    if (constantActive) return true

    // 没有关键词 → 不触发
    if (keywords.isEmpty() && secondaryKeys.isEmpty()) return false

    fun matchResolved(rawKey: String): Boolean {
        val resolved = substituteKey(rawKey).trim()
        if (resolved.isEmpty()) return false
        return keyMatches(resolved, context, useRegex, caseSensitive, matchWholeWords)
    }

    if (selective) {
        // 官方 checkWorldInfo：必须先命中任意主关键词，否则直接跳过
        // （NOT_ANY / NOT_ALL 也必须以主关键词命中为前提，不能因“都没匹配”而触发）
        if (keywords.isEmpty()) return false
        val anyPrimary = keywords.any(::matchResolved)
        if (!anyPrimary) return false

        // 官方：无二级关键词时，命中主关键词即激活（selectiveLogic 不再参与）
        if (secondaryKeys.isEmpty()) return true

        val anySecondary = secondaryKeys.any(::matchResolved)
        val allSecondary = secondaryKeys.all(::matchResolved)

        return when (selectiveLogic) {
            // 官方 AND_ANY：主关键词命中 + 任一二级关键词命中
            SelectiveLogic.AND_ANY -> anySecondary
            // 官方 AND_ALL：主关键词命中 + 全部二级关键词命中
            SelectiveLogic.AND_ALL -> allSecondary
            // 官方 NOT_ANY：主关键词命中 + 没有任何二级关键词命中
            SelectiveLogic.NOT_ANY -> !anySecondary
            // 官方 NOT_ALL：主关键词命中 + 二级关键词非全部命中
            SelectiveLogic.NOT_ALL -> !allSecondary
            // 本地遗留扩展（官方无此模式）：主关键词已命中即可
            SelectiveLogic.OR_ANY -> true
        }
    } else {
        // 非选择性模式：只检查主关键词
        if (keywords.isEmpty()) return false
        return keywords.any(::matchResolved)
    }
}

/** 酒馆 use_group_scoring 用：统计匹配到的关键词数（主关键词1条=1分，二级按逻辑计分） */
fun PromptInjection.RegexInjection.matchedKeyScore(
    context: String,
    substituteKey: (String) -> String = { it },
): Int {
    if (!enabled) return 0
    fun matchResolved(rawKey: String): Boolean {
        val resolved = substituteKey(rawKey).trim()
        if (resolved.isEmpty()) return false
        return keyMatches(resolved, context, useRegex, caseSensitive, matchWholeWords)
    }
    val primaryMatches = keywords.count(::matchResolved)
    if (!selective) return primaryMatches
    val secondaryMatches = secondaryKeys.count(::matchResolved)
    return when (selectiveLogic) {
        SelectiveLogic.AND_ANY -> primaryMatches + secondaryMatches
        SelectiveLogic.AND_ALL -> if (secondaryKeys.isEmpty() || secondaryMatches == secondaryKeys.size) {
            primaryMatches + secondaryMatches
        } else {
            primaryMatches
        }
        SelectiveLogic.NOT_ANY, SelectiveLogic.NOT_ALL -> primaryMatches
        SelectiveLogic.OR_ANY -> primaryMatches + secondaryMatches
    }
}

internal fun PromptInjection.RegexInjection.matchesAnyKey(
    keys: List<String>,
    context: String,
    substituteKey: (String) -> String = { it },
): Boolean = keys.any { raw ->
    val resolved = substituteKey(raw).trim()
    resolved.isNotEmpty() && keyMatches(resolved, context, useRegex, caseSensitive, matchWholeWords)
}

/** 单个关键词匹配（对齐 SillyTavern world-info.js:337-366 `matchKeys`） */
internal fun keyMatches(
    key: String,
    context: String,
    useRegex: Boolean,
    caseSensitive: Boolean,
    matchWholeWords: Boolean,
): Boolean {
    if (key.isEmpty()) return false
    // 官方 matchKeys：先按 parseRegexFromString 识别 /pattern/flags 形式（覆盖所有其他开关）
    val officialRegex = parseRegexFromString(key)
    if (officialRegex != null) {
        return officialRegex.containsMatchIn(context)
    }

    return if (useRegex) {
        try {
            val options = if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
            val pattern = if (matchWholeWords) "(?:^|\\W)(?:${key.trim().trim('^', '$')})(?:$|\\W)" else key
            Regex(pattern, options).containsMatchIn(context)
        } catch (_: Exception) { false }
    } else {
        if (!matchWholeWords) {
            return context.contains(key, ignoreCase = !caseSensitive)
        }
        // 官方 world-info.js:349-360：多词短语（含空白）退回子串包含；单词使用 (?:^|\W)(escaped)(?:$|\W)
        val keyWords = key.trim().split(Regex("\\s+"))
        if (keyWords.size > 1) {
            return context.contains(key, ignoreCase = !caseSensitive)
        }
        val options = if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
        val pattern = "(?:^|\\W)(${Regex.escape(key)})(?:$|\\W)"
        try {
            Regex(pattern, options).containsMatchIn(context)
        } catch (_: Exception) { false }
    }
}

/**
 * 官方 parseRegexFromString 的 Kotlin 版本：
 * 形如 /pattern/flags（flags ∈ gimsuy）且模式内没有未转义斜杠时按正则处理。
 * Kotlin Regex 无 g/u/y 标志，忽略（containsMatchIn 天然全局；u=unicode 默认；y=sticky 不适用）。
 */
private fun parseRegexFromString(input: String): Regex? {
    val match = Regex("^/([\\w\\W]+?)/([gimsuy]*)$").find(input) ?: return null
    val pattern = match.groupValues[1]
    val flags = match.groupValues[2]
    // 重复 flags（如 /foo/gg、/foo/ii）在 JS new RegExp 中抛 SyntaxError → 对齐上游返回 null 按普通文本处理
    if (flags.length != flags.toSet().size) return null
    // 模式里出现未转义斜杠 → 官方视为非法正则，按普通文本处理
    if (Regex("(^|[^\\\\])/").containsMatchIn(pattern)) return null
    val unescaped = pattern.replace("\\/", "/")
    return try {
        val options = buildSet {
            if ('i' in flags) add(RegexOption.IGNORE_CASE)
            if ('m' in flags) add(RegexOption.MULTILINE)
            if ('s' in flags) add(RegexOption.DOT_MATCHES_ALL)
        }
        Regex(unescaped, options)
    } catch (_: Exception) {
        null
    }
}

/**
 * 从消息列表中提取用于匹配的上下文文本
 *
 * @param messages 消息列表
 * @param scanDepth 扫描深度（最近N条消息）
 * @param startDepth 已扫过的旧层数（官方 WorldInfoBuffer slice(startDepth, depth)：跳过最靠近开头的 startDepth 条消息）
 * @return 拼接的文本内容
 */
fun extractContextForMatching(
    messages: List<UIMessage>,
    scanDepth: Int,
    startDepth: Int = 0,
): String {
    if (scanDepth <= startDepth) return ""
    return messages
        .takeLast(scanDepth)
        .dropLast(startDepth)
        .joinToString("\n") { it.toText() }
}

/**
 * 获取所有被触发的注入，按优先级排序
 *
 * @param injections 所有注入规则
 * @param context 上下文文本
 * @return 被触发的注入列表，按优先级降序排列
 */
fun getTriggeredInjections(
    injections: List<PromptInjection.RegexInjection>,
    context: String
): List<PromptInjection.RegexInjection> {
    return injections
        .filter { it.isTriggered(context) }
        .sortedByDescending { it.priority }
}

/**
 * 默认上下文模板 — ADF 风格宏
 * 可用宏: {{system}}, {{description}}, {{personality}}, {{scenario}},
 *          {{mesExamples}}, {{char}}, {{user}}, {{persona}}
 * 结构与官方 SillyTavern 默认 Story String 对齐（mes_example 独立作为示例消息注入）
 */
val DEFAULT_CONTEXT_TEMPLATE = """
{{system}}

{{description}}

{{char}}'s personality: {{personality}}

Scenario: {{scenario}}

{{persona}}
""".trim()

/**
 * 根据上下文模板组装 system prompt
 * 展开 ADF 风格宏: {{char}}, {{user}}, {{description}}, {{personality}},
 *   {{scenario}}, {{mesExamples}}, {{system}}
 */
fun Assistant.assembleContext(
    userName: String,
    personaDesc: String,
): String {
    val template = this.contextTemplate.ifBlank { DEFAULT_CONTEXT_TEMPLATE }
    val tav = this.tavernData
    return template
        .replace("{{char}}", this.name)
        .replace("{{user}}", userName)
        .replace("{{persona}}", personaDesc)
        .replace("{{system}}", tav?.systemPrompt ?: this.systemPrompt.take(200))
        .replace("{{description}}", tav?.description ?: "")
        .replace("{{personality}}", tav?.personality ?: "")
        .replace("{{scenario}}", tav?.scenario ?: "")
        .replace("{{mesExamples}}", tav?.mesExample ?: "")
        .replace("{{original}}", this.systemPrompt)
}

/**
 * 官方 Chat Completion 结构拆分 — 主提示消息（对应官方 main prompt / system_prompt）。
 *
 * 对齐官方 SillyTavern `public/scripts/openai.js`：
 * - 当激活预设提供 `presetMainPrompt` 时，以此作为基础 `main`；
 * - 若 `forbidOverrides == true`，忽略角色卡的 `tavernData.systemPrompt`，仅使用基础 `main`（或非酒馆助手自身的 `systemPrompt`）；
 * - 若 `forbidOverrides == false` 且角色卡 `tavernData.systemPrompt` 非空：
 *   若其中含 `{{original}}` 则将其展开为基础 `main`，否则用角色卡 `tavernData.systemPrompt` 覆盖基础 `main`。
 */
fun Assistant.assembleMainPrompt(
    forbidOverrides: Boolean = false,
    presetMainPrompt: String? = null,
): String {
    val cardSys = tavernData?.systemPrompt?.trim().orEmpty()
    val baseMain = presetMainPrompt?.trim()?.takeIf { it.isNotEmpty() }
        ?: if (tavernData != null && systemPrompt.trim() == cardSys) "" else systemPrompt.trim()
    if (forbidOverrides) return baseMain
    if (cardSys.isNotEmpty()) {
        return if (cardSys.contains("{{original}}", ignoreCase = true)) {
            cardSys.replace(Regex("\\{\\{\\s*original\\s*\\}\\}", RegexOption.IGNORE_CASE), baseMain)
        } else {
            cardSys
        }
    }
    return baseMain
}

/**
 * 官方 Chat Completion 结构拆分 — 角色卡字段消息（对应官方 charDescription/charPersonality/scenario 独立 system 消息，
 * promptManagerDefaultPromptOrder 顺序：描述 → 性格 → 场景）。
 * 每字段独立一条消息，世界书 before/after_char 锚点（CharacterCardData 标记）才能精确落在官方位置。
 * 支持预设级 personality_format / scenario_format 模板（默认 {{personality}} / {{scenario}}）。
 */
fun Assistant.assembleCharacterCardMessages(
    personalityFormat: String? = null,
    scenarioFormat: String? = null,
    orderedMarkers: List<String> = emptyList(),
    disabledMarkers: Set<String> = emptySet(),
): List<UIMessage> {
    val tav = this.tavernData ?: return emptyList()
    val defaultSlotOrder = listOf("charDescription", "charPersonality", "scenario")
    val charSlots = orderedMarkers.filter { it in defaultSlotOrder }
        .ifEmpty { defaultSlotOrder }
        .filterNot { it in disabledMarkers }
    return buildList {
        for (slot in charSlots) {
            when (slot) {
                "charDescription" -> {
                    tav.description.takeIf { it.isNotBlank() }?.let {
                        add(
                            UIMessage(
                                role = MessageRole.SYSTEM,
                                parts = listOf(UIMessagePart.Text(it)),
                                annotations = listOf(UIMessageAnnotation.CharacterCardData),
                            )
                        )
                    }
                }
                "charPersonality" -> {
                    tav.personality.takeIf { it.isNotBlank() }?.let { rawPersonality ->
                        val formatted = if (!personalityFormat.isNullOrBlank()) {
                            personalityFormat
                                .replace("{{personality}}", rawPersonality, ignoreCase = true)
                                .replace("{personality}", rawPersonality, ignoreCase = true)
                        } else {
                            rawPersonality
                        }
                        add(
                            UIMessage(
                                role = MessageRole.SYSTEM,
                                parts = listOf(UIMessagePart.Text(formatted)),
                                annotations = listOf(UIMessageAnnotation.CharacterCardData),
                            )
                        )
                    }
                }
                "scenario" -> {
                    tav.scenario.takeIf { it.isNotBlank() }?.let { rawScenario ->
                        val formatted = if (!scenarioFormat.isNullOrBlank()) {
                            scenarioFormat
                                .replace("{{scenario}}", rawScenario, ignoreCase = true)
                                .replace("{scenario}", rawScenario, ignoreCase = true)
                        } else {
                            rawScenario
                        }
                        add(
                            UIMessage(
                                role = MessageRole.SYSTEM,
                                parts = listOf(UIMessagePart.Text(formatted)),
                                annotations = listOf(UIMessageAnnotation.CharacterCardData),
                            )
                        )
                    }
                }
            }
        }
    }
}

/**
 * 解析角色卡 mes_example 为示例消息（对齐官方 parseMesExamples + parseExampleIntoIndividual）：
 * - 按 <START> 分块
 * - 块内按 "{{user}}:" / "<USER>:" / "$userName:" 与 "{{char}}:" / "<BOT>:" / "$charName:" 前缀行切分
 * - 支持预设级 new_example_chat_prompt 块头提示词
 */
fun Assistant.buildExampleMessages(
    userName: String,
    newExampleChatPrompt: String? = null,
): List<UIMessage> {
    val raw = this.tavernData?.mesExample ?: return emptyList()
    if (raw.isBlank() || raw.trim().equals("<START>", ignoreCase = true)) return emptyList()

    val text = if (!raw.trimStart().startsWith("<START>", ignoreCase = true)) {
        "<START>\n" + raw.trim()
    } else {
        raw
    }
    val blocks = Regex("<START>", RegexOption.IGNORE_CASE).split(text).drop(1)

    return blocks.flatMap { block ->
        val parsed = parseExampleBlock(block, charName = this.name, userName = userName)
        if (parsed.isNotEmpty() && !newExampleChatPrompt.isNullOrBlank()) {
            listOf(
                UIMessage(
                    role = MessageRole.SYSTEM,
                    parts = listOf(UIMessagePart.Text(newExampleChatPrompt)),
                    annotations = listOf(UIMessageAnnotation.ExampleMessage),
                )
            ) + parsed
        } else {
            parsed
        }
    }
}

private fun parseExampleBlock(block: String, charName: String, userName: String): List<UIMessage> {
    val lines = block.trim().lines()
    // 官方跳过第一行（如 "This is how {bot name} should talk"）
    val startIndex = if (lines.firstOrNull()?.contains("should talk", ignoreCase = true) == true) 1 else 0

    val result = mutableListOf<UIMessage>()
    val currentLines = mutableListOf<String>()
    var currentRole: MessageRole? = null

    fun flush() {
        val role = currentRole ?: return
        val content = currentLines.joinToString("\n").trim()
        if (content.isNotBlank()) {
            val isUser = role == MessageRole.USER
            result.add(
                UIMessage(
                    role = if (isUser) MessageRole.USER else MessageRole.ASSISTANT,
                    parts = listOf(UIMessagePart.Text(content)),
                    annotations = listOf(UIMessageAnnotation.ExampleMessage),
                )
            )
        }
        currentLines.clear()
    }

    for (i in startIndex until lines.size) {
        val line = lines[i]
        val isUserLine = (userName.isNotBlank() && line.startsWith("$userName:", ignoreCase = true)) ||
            line.startsWith("{{user}}:", ignoreCase = true) ||
            line.startsWith("<USER>:", ignoreCase = true)
        val isCharLine = (charName.isNotBlank() && line.startsWith("$charName:", ignoreCase = true)) ||
            line.startsWith("{{char}}:", ignoreCase = true) ||
            line.startsWith("<BOT>:", ignoreCase = true)
        if (isUserLine || isCharLine) {
            flush()
            currentRole = if (isUserLine) MessageRole.USER else MessageRole.ASSISTANT
            currentLines.add(line.substringAfter(':'))
        } else {
            currentLines.add(line)
        }
    }
    flush()
    return result
}
