package me.rerere.rikkahub.data.ai

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.handleTextGenerationResult
import me.rerere.ai.ui.limitContext
import me.rerere.rikkahub.data.st.runtime.TavernRuntimeManager
import me.rerere.rikkahub.data.st.preset.SpresetCompat
import me.rerere.rikkahub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.MessageTransformer
import me.rerere.rikkahub.data.ai.transformers.OutputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.findSafeInsertIndex
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.ai.transformers.onGenerationFinish
import me.rerere.rikkahub.data.ai.transformers.transforms
import me.rerere.rikkahub.data.ai.transformers.visualTransforms
import me.rerere.rikkahub.data.ai.tools.buildMemoryTools
import me.rerere.rikkahub.data.ai.tools.duplicateToolNames
import me.rerere.rikkahub.data.ai.tools.mergeToolsWithMemory
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.model.MemoryFile
import me.rerere.rikkahub.data.model.assembleContext
import me.rerere.rikkahub.data.model.assembleCharacterCardMessages
import me.rerere.rikkahub.data.model.assembleMainPrompt
import me.rerere.rikkahub.data.model.buildExampleMessages
import me.rerere.rikkahub.data.model.effectiveMaxToolSteps
import me.rerere.rikkahub.data.model.effectiveToolPolicy
import me.rerere.rikkahub.data.export.parseActiveStPresetConfig
import me.rerere.rikkahub.data.st.runtime.enabledPresetGroups
import me.rerere.rikkahub.data.model.isHidden
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.utils.applyPlaceholders
import java.util.Locale
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlin.time.Clock
import kotlin.uuid.Uuid

private const val TAG = "GenerationHandler"
private const val MAX_TOOL_OUTPUT_CHARS = 32 * 1024
private const val TOOL_OUTPUT_PREVIEW_CHARS = 4 * 1024
// 输出为空的工具会被当成没执行过（UIMessagePart.Tool.isExecuted == output.isNotEmpty()），
// 之后每一步都会再执行一次。上游 AgentLoop 用同一句占位文本兜住这种情况。
private const val EMPTY_TOOL_OUTPUT = "(no output)"
// 连续这么多步模型只调工具、一个字正文都没写，就解除 REQUIRED 并提示它收口出正文。
private const val MAX_CONSECUTIVE_TOOL_ONLY_STEPS = 3
// 连续这么多步工具「没有任何新产出」（输出与上一步实质相同），直接熔断跳出，
// 交给收尾请求出正文。这是 256 步死循环的真正刹车 —— 光靠步数上限不够，
// 模型换着参数反复 ls 时签名去重也救不了。
private const val MAX_NO_PROGRESS_STEPS = 6
private const val MAX_PROVIDER_NETWORK_RETRIES = 3
private const val INITIAL_PROVIDER_RETRY_DELAY_MS = 1_000L

private class StreamChunkHandlingException(cause: Throwable) : RuntimeException(cause)

@Serializable
sealed interface GenerationChunk {
    data class Messages(
        val messages: List<UIMessage>
    ) : GenerationChunk
}

/**
 * 决定「本轮生成要写进哪条消息」：复用会话末尾那条 assistant，还是新开一条空占位。
 *
 * 抽成纯函数是为了能被 JVM 单测直接覆盖 —— 「两条回复粘成一条」这类事故一旦回归，
 * 面板会整片消失，而它只在特定时序下触发，靠真机手测很容易漏掉。
 *
 * @param forceNewAssistantMessage 为 true 时，即使末尾已是 assistant 也不复用。
 * @return 新列表：复用则原样返回，新开则在末尾追加一条空助手消息。
 */
internal fun resolveResponseBaseMessages(
    messages: List<UIMessage>,
    forceNewAssistantMessage: Boolean,
    modelId: Uuid?,
    newMessageId: Uuid = Uuid.random(),
): List<UIMessage> {
    val canReuseTrailingAssistant = !forceNewAssistantMessage &&
        messages.lastOrNull()?.role == MessageRole.ASSISTANT
    return if (canReuseTrailingAssistant) {
        messages
    } else {
        messages + UIMessage(
            id = newMessageId,
            role = MessageRole.ASSISTANT,
            parts = emptyList(),
            modelId = modelId,
        )
    }
}

class GenerationLoop(
    private val context: Context,
    private val providerManager: ProviderManager,
    private val json: Json,
    private val memoryRepo: MemoryRepository,
    private val conversationRepo: ConversationRepository,
) {
    /** [v234 I1] STREAM_TOKEN_RECEIVED 节流时间戳（每次生成重置；~150ms 采样间隔） */
    private var lastStreamTokenEmitAt: Long = 0L

    fun describeTool(name: String): String = when {
        name.startsWith("execute_python") -> "🔧 Python → 正在执行代码..."
        name.startsWith("execute_command") -> "🔧 Shell → 正在执行命令..."
        name == "file" -> "🔧 文件 → 正在操作..."
        name.startsWith("database_") -> "🔧 数据库 → 正在查询..."
        name.startsWith("search_web") || name.startsWith("scrape_") -> "🔧 搜索 → 正在搜索..."
        name.startsWith("use_skill") -> "🔧 知识 → 正在读取..."
        name.startsWith("clipboard") -> "🔧 剪贴板 → 正在操作..."
        name.startsWith("get_time") -> "🔧 时间 → 获取中..."
        name.startsWith("text_to_speech") -> "🔧 语音 → 正在朗读..."
        name.startsWith("present_file") -> "🔧 文件 → 正在分享..."
        name.startsWith("eval_javascript") -> "🔧 JS → 正在执行..."
        name.startsWith("memory_") -> "🔧 记忆 → 正在处理..."
            else -> "🔧 $name → 正在处理..."
    }

    /**
     * 缓存 system prompt（循环不变，避免每步重建 PromptContext + tool.systemPrompt）
     */
    suspend fun buildCachedSystemPrompt(
        assistant: Assistant,
        settings: Settings,
        messages: List<UIMessage>,
        memories: List<AssistantMemory>,
        conversationSystemPrompt: String?,
        tools: List<Tool>,
        model: Model,
        context: android.content.Context,
        conversationRepo: me.rerere.rikkahub.data.repository.ConversationRepository,
        conversationModeInjectionIds: Set<Uuid> = emptySet(),
        /** 用户上下文（记忆摘要 + 当前日期）。并进 system 正文，绝不伪造 user 消息。 */
        userContext: String? = null,
        /** memory_file 表里的记忆文件；非空时注入完整记忆提示词。 */
        memoryFiles: List<MemoryFile> = emptyList(),
    ): List<UIMessage> {
        val activePersona = settings.personas
            .find { it.id == settings.activePersonaId }
            ?.takeIf { it.enabled && (it.lockedCharacterIds.isEmpty() || assistant.id in it.lockedCharacterIds) }
        val personaDesc = activePersona?.description?.takeIf { it.isNotBlank() } ?: ""
        // 官方：人设只在 IN_PROMPT 位置通过 {{persona}} 嵌入系统提示词，其余位置由独立消息注入
        val personaDescForPrompt = if (activePersona?.position == me.rerere.rikkahub.data.model.PersonaInjectionPosition.IN_PROMPT) {
            personaDesc
        } else {
            ""
        }
        val userName = settings.displaySetting.userNickname.ifBlank { "User" }

        // 官方 Chat Completion 结构：默认模板的角色卡拆成独立消息（主提示 + 角色卡字段）
        // 默认模板（空 或 与内置默认完全一致）才按官方拆分；contextTemplate 无 UI 入口，
        // 默认值就是内置模板文本，因此绝大多数角色卡都走官方拆分
        val useOfficialSplit = assistant.tavernData != null &&
            (assistant.contextTemplate.isBlank() ||
                assistant.contextTemplate.trim() == me.rerere.rikkahub.data.model.DEFAULT_CONTEXT_TEMPLATE)
        val conversationOverride = assistant.allowConversationSystemPrompt && !conversationSystemPrompt.isNullOrBlank()

        val activePresetCfg = parseActiveStPresetConfig(
            settings.tavernPresets,
            enabledPresetGroups(assistant, settings, conversationModeInjectionIds),
        )
        val mainIdentity = if ("main" in activePresetCfg.disabledMarkers && !conversationOverride) {
            ""
        } else if (conversationOverride) {
            conversationSystemPrompt
        } else if (useOfficialSplit) {
            // 官方默认 Main Prompt：角色卡没有 system_prompt 时必须明确"下一句由角色回复"，
            // 否则模型只能靠内容猜角色——/sendas 等插入助手消息后会把角色认反
            assistant.assembleMainPrompt(
                forbidOverrides = activePresetCfg.forbidOverridesMain,
                presetMainPrompt = activePresetCfg.mainPromptContent,
            ).ifBlank {
                "Write ${assistant.name}'s next reply in a fictional chat between ${assistant.name} and $userName."
            }
        } else if (assistant.tavernData != null) {
            assistant.assembleContext(userName = userName, personaDesc = personaDescForPrompt)
        } else {
            assistant.systemPrompt
        }

        // 酒馆角色卡模式（assistant.tavernData != null）下不注入 Coding Agent 的 <tool_selection> / <work_ethic> / Working directory，
        // 避免污染角色扮演人设与文风。
        val mainText = if (assistant.tavernData != null) {
            buildString {
                append(mainIdentity)
                if (assistant.enableRecentChatsReference) {
                    val recent = buildRecentChatsPrompt(assistant, conversationRepo)
                    if (recent.isNotBlank()) {
                        if (isNotEmpty()) appendLine()
                        append(recent)
                    }
                }
                if (tools.isNotEmpty()) {
                    if (isNotEmpty()) appendLine()
                    appendLine("除非用户明确要求执行搜索、读取文件、运行命令等操作，否则不要调用工具；用叙事直接回应用户，不要用工具代替角色扮演。")
                    tools.forEach { tool ->
                        if (isNotEmpty()) appendLine()
                        append(tool.systemPrompt(model, messages))
                    }
                }
            }
        } else {
            val assemblerContext = me.rerere.rikkahub.data.ai.prompts.PromptContext(
                identitySection = mainIdentity,
                // [P0 修复] 这里曾经手写死 11 个工具名，其中 5 个根本不存在
                // （workspace_read / workspace_write / workspace_edit / web_search / memory_tool）。
                // 模型照着提示词去找，全都找不到，只能退而求其次乱试——
                // 这正是「明明装了 31 个工具，却只用 shell」的直接原因。
                // 改成按真实 tools 列表生成：以后加/改工具，提示词自动跟着变，不可能再写错。
                leadInInstructions = if (tools.isEmpty()) "" else buildString {
                    appendLine("<tool_selection>")
                    tools.forEach { tool ->
                        // 描述只取第一行，避免把整段多行描述塞进提示词
                        val oneLine = tool.description.lineSequence()
                            .firstOrNull { it.isNotBlank() }
                            .orEmpty()
                            .trim()
                            .take(160)
                        appendLine(if (oneLine.isEmpty()) "- ${tool.name}" else "- ${tool.name} → $oneLine")
                    }
                    appendLine("</tool_selection>")
                    appendLine()
                    appendLine("<work_ethic>")
                    appendLine("❌ Do NOT describe what you will do — just do it")
                    appendLine("❌ Do NOT stop after writing a stub — complete then report")
                    appendLine("❌ Do NOT fabricate results — if a tool fails, say so")
                    appendLine("❌ Do NOT use shell when a dedicated tool exists")
                    // 按实际可用工具动态生成，避免指向不存在的工具（这里曾经硬编码过
                    // execute_python，一旦该工具被移除就变成误导）。
                    val hasPython = tools.any { it.name == "execute_python" }
                    val hasCalculator = tools.any { it.name == "calculator" }
                    if (hasCalculator) {
                        appendLine("❌ Do NOT use execute_python for simple math (use calculator)")
                    }
                    if (hasPython) {
                        // 关键：模型常在 workspace_shell 里敲 python3 然后失败，
                        // 误以为整个应用没有 Python。必须明确区分两个环境。
                        appendLine("✅ A Python 3.12 interpreter IS built in — use `execute_python`, never `python3` inside workspace_shell")
                    }
                    appendLine("✅ If you need user input, use ask_user directly")
                    appendLine("</work_ethic>")
                    appendLine()
                },
                workspaceDescription = "Working directory: ${context.filesDir?.absolutePath ?: "."}",
                extraInstructions = buildString {
                    if (assistant.enableRecentChatsReference) {
                        appendLine()
                        append(buildRecentChatsPrompt(assistant, conversationRepo))
                    }
                },
                constraints = emptyList(),
            )
            val system = me.rerere.rikkahub.data.ai.prompts.SystemPromptAssembler.assemble(assemblerContext)
            buildString {
                append(system)
                tools.forEach { tool ->
                    appendLine()
                    append(tool.systemPrompt(model, messages))
                }
            }
        }
        // 把 userContext 并进 system 正文（追加在末尾，不新建 user 消息）
        // buildUserContext 自带 <system-reminder> 包裹，这里直接拼，不要再套一层
        val mainTextWithContext = if (userContext.isNullOrBlank()) {
            mainText
        } else {
            mainText + "\n\n" + userContext
        }
        // [P0 修复 记忆全空] 注入 memory_file 里的真实记忆。
        // 上游 `buildMemoryPrompt(files)` 会全文注入 profile/preferences，其余文件给清单；
        // 过去这个函数只在死代码 ChatRequestFactory 里被调用过，主链路 GenerationLoop 完全没接，
        // 于是模型每次看到的记忆都是空的。
        val mainTextWithMemory = if (assistant.enableMemory && memoryFiles.isNotEmpty()) {
            mainTextWithContext + "\n\n" +
                me.rerere.rikkahub.data.ai.prompts.buildMemoryPrompt(memoryFiles)
        } else {
            mainTextWithContext
        }
        return buildList {
            if (mainTextWithMemory.isNotBlank()) {
                val baseMainMsg = when (activePresetCfg.mainPromptRole) {
                    MessageRole.USER -> UIMessage.user(prompt = mainTextWithMemory)
                    MessageRole.ASSISTANT -> UIMessage.assistant(prompt = mainTextWithMemory)
                    else -> UIMessage.system(prompt = mainTextWithMemory)
                }
                add(baseMainMsg.copy(annotations = listOf(me.rerere.ai.ui.UIMessageAnnotation.PresetSlot("main"))))
            }
            // 官方拆分：角色卡字段独立消息（按预设 prompt_order 插槽顺序与启停控制装配 charDescription/charPersonality/scenario）
            if (useOfficialSplit && !conversationOverride) {
                addAll(
                    assistant.assembleCharacterCardMessages(
                        personalityFormat = activePresetCfg.personalityFormat,
                        scenarioFormat = activePresetCfg.scenarioFormat,
                        orderedMarkers = activePresetCfg.orderedMarkers,
                        disabledMarkers = activePresetCfg.disabledMarkers,
                    )
                )
            }
        }
    }

    fun generateText(
        settings: Settings,
        model: Model,
        messages: List<UIMessage>,
        inputTransformers: List<InputMessageTransformer> = emptyList(),
        outputTransformers: List<OutputMessageTransformer> = emptyList(),
        assistant: Assistant,
        memories: List<AssistantMemory>? = null,
        /**
         * 记忆库里的 Markdown 文件（memory_file 表）。
         *
         * [memories] 是旧的扁平记忆（memoryentity 表，已废弃、永远是空的）；
         * 真正的内容在这里。过去只读了旧表，导致模型每次拿到的记忆都是空的，
         * 表现就是「调 memory_list 看一眼，然后什么都不写」。
         */
        memoryFiles: List<MemoryFile> = emptyList(),
        tools: List<Tool> = emptyList(),
        maxSteps: Int = 16,
        processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
        conversationSystemPrompt: String? = null,
        conversationId: Uuid? = null,
        conversationModeInjectionIds: Set<Uuid> = emptySet(),
        conversationLorebookIds: Set<Uuid> = emptySet(),
        workspaceCwd: String? = null,
        generationType: me.rerere.rikkahub.data.model.GenerationType = me.rerere.rikkahub.data.model.GenerationType.NORMAL,
        maxTokensOverride: Int? = null,
        /** messageId → swipe 元数据（宏 `{{currentSwipeId}}` / `{{lastSwipeId}}` 数据源） */
        swipeMeta: Map<Uuid, me.rerere.rikkahub.data.model.SwipeMeta> = emptyMap(),
        /**
         * 允许本轮第 0 步复用会话末尾已有的 assistant 消息（把新内容追加进那条消息）。
         *
         * 只有「本来就该续写同一条消息」的入口才置 true：
         * - `/continue`：续写最后一条助手回复，结果必须接在同一楼层里；
         * - 重生成第 0 楼（messageRange == null 的 REGENERATE）：等价于对该楼层做 swipe，
         *   必须复用同一条消息才能形成新分支，否则会变成在末尾多插一层楼。
         *
         * 其余入口（普通发送 / `/trigger` / 带 messageRange 的重生成）一律 false：
         * 会话末尾若已是写完的 assistant 回复，必须新开一条，否则两条回复会粘成一条。
         * 详见 [generateInternal] 里 responseBaseMessages 处的说明。
         */
        allowReuseTrailingAssistant: Boolean = false,
    ): Flow<GenerationChunk> = flow {
        // [v222] ST `GENERATION_STARTED`（vendor/st/events.js:23）：生成流真正开始的第一件事。
        // 走可复用的事件出口（焦点守卫 + developerMode 懒同步），codex 与 ChatService 的语义一致。
        TavernRuntimeManager.fireConversationEvent(
            conversationId = conversationId?.toString(),
            name = TavernRuntimeManager.EVENT_GENERATION_STARTED,
            payloadJson = "{\"args\":[\"normal\",{},false]}",
            developerMode = settings.developerMode,
        )
        // [P0 定位埋点] generation_started 之后到 STAGE_6 之间过去是**完全静默**的 700 行。
        // 真机取证（2026-10-28 17:17/17:25/17:30 三次）显示日志停在 generation_started 后
        // 整整 60 秒零输出，无法判断卡在哪一步。下面按段插桩，每一段都带耗时。
        fun stageMark(tag: String, startedAtMs: Long) {
            TavernRuntimeManager.appendLog(
                "info",
                "[gen-stage] $tag elapsedMs=${System.currentTimeMillis() - startedAtMs}",
            )
        }
        var __t = System.currentTimeMillis()
        val provider = model.findProvider(settings.providers) ?: error("Provider not found")
        val providerImpl = providerManager.getProviderByType(provider)
        stageMark("provider-resolved", __t)

        var messages: List<UIMessage> = messages
        // 本轮内已经执行过的工具调用签名。只挡"工具名 + 归一化参数"完全相同的调用，
        // 跨轮清零，避免误伤用户明确要求"再做一次"的场景。
        val executedCallSignatures = mutableSetOf<String>()
        var consecutiveToolOnlySteps = 0
        // 无进展熔断：记录连续多少步的工具输出与上一步实质相同
        var lastToolOutputFingerprint: String? = null
        var noProgressSteps = 0
        val toolPolicy = assistant.effectiveToolPolicy()
        val prePresetCfg = parseActiveStPresetConfig(
            settings.tavernPresets,
            enabledPresetGroups(assistant, settings, conversationModeInjectionIds),
        )
        val spresetBindingNames = if (
            toolPolicy == me.rerere.rikkahub.data.model.ToolPolicy.NONE &&
            prePresetCfg.spresetConfig.enabled &&
            prePresetCfg.functionCalling != false
        ) {
            SpresetCompat.enabledToolBindingNames(prePresetCfg.spresetConfig)
        } else {
            emptySet()
        }
        val effectiveTools = if (toolPolicy == me.rerere.rikkahub.data.model.ToolPolicy.NONE) {
            if (spresetBindingNames.isNotEmpty()) {
                tools.filter { it.name in spresetBindingNames }
            } else {
                emptyList()
            }
        } else {
            tools
        }
        val effectiveMaxSteps = assistant.effectiveMaxToolSteps().let {
            if (toolPolicy == me.rerere.rikkahub.data.model.ToolPolicy.NONE) 1 else it
        }.coerceAtLeast(1)

    // ── 预构建：tools + systemPrompt（循环不变，移到外面）──
    // [P0 修复] 工具清单的唯一汇聚点。原实现在这里**无条件**再 addAll(buildMemoryTools(...))，
    // 而上游 ChatToolFactory.createTools() 在 assistant.enableMemory 时已经注入过同一组 6 个
    // memory_* 工具 —— 于是每次请求都带 6 个重名工具。DeepSeek 等 Provider 对同名工具直接拒单
    // （"Tool names must be unique."），整个请求 400，用户看到的就是「一点发送就失败」。
    //
    // 但不能简单删掉这段：群聊路径（ChatService.generateForAssistant）是手写工具清单、
    // 不走 ChatToolFactory，它的记忆工具本来就靠这里补上。所以改成「缺了才补」+ 末尾按名去重。
    val memoryAssistantId = if (assistant.useGlobalMemory) {
        MemoryRepository.GLOBAL_MEMORY_ID
    } else {
        assistant.id.toString()
    }
    val toolsInternal: List<Tool> = mergeToolsWithMemory(
        existing = effectiveTools,
        includeMemory = assistant.enableMemory &&
            toolPolicy != me.rerere.rikkahub.data.model.ToolPolicy.NONE,
        memoryTools = { buildMemoryTools(repository = memoryRepo, assistantId = memoryAssistantId) },
    )
    duplicateToolNames(effectiveTools).forEach { name ->
        TavernRuntimeManager.appendLog("warn", "[tools] dropped duplicate tool name: $name")
    }
    Log.i(TAG, "generateInternal: build tools($assistant) enabled=${toolPolicy != me.rerere.rikkahub.data.model.ToolPolicy.NONE}")
    stageMark("tools-built(count=${toolsInternal.size})", __t)
    __t = System.currentTimeMillis()
    val statusTrackedTools: List<Tool> = toolsInternal.map { tool ->
        if (tool.name == "ask_user") tool else tool.copy(
            execute = { args ->
                processingStatus.value = describeTool(tool.name)
                try {
                    val result = tool.execute(args)
                    processingStatus.value = null
                    result
                } catch (e: Exception) {
                    processingStatus.value = null
                    throw e
                }
            }
        )
    }
    // ── 预构建：system 消息列表（循环不变，移到外面）──
    // [P0 修复 空消息] userContext（记忆摘要 + 当前日期）在这里算一次，直接并进 system 正文。
    // 过去它是以「伪造一条 user 消息」的形式追加到消息列表末尾，模型会把它当成用户新发的一句空话，
    // 工具审批续跑时更是直接判定「用户发了空消息」而反问。现在改成拼 system，消息列表里不再有合成 user。
    val userContextForSystem: String? = if (assistant.tavernData == null) {
        buildUserContext(memories ?: emptyList(), assistant, settings).ifBlank { null }
    } else {
        null
    }
    __t = System.currentTimeMillis()
    val prebuiltSystemMessages: List<UIMessage> = buildCachedSystemPrompt(
        assistant = assistant,
        settings = settings,
        messages = messages,
        memories = memories ?: emptyList(),
        conversationSystemPrompt = conversationSystemPrompt,
        tools = effectiveTools,
        model = model,
        context = context,
        conversationRepo = conversationRepo,
        conversationModeInjectionIds = conversationModeInjectionIds,
        userContext = userContextForSystem,
        memoryFiles = memoryFiles,
    )
    stageMark("systemPrompt-built(n=${prebuiltSystemMessages.size})", __t)

    // 主动记忆提醒：整轮只算一次，再传给每一步。
    // 按"当前对话里用户消息条数 % 间隔"判断，每个对话独立计算、重启后行为一致。
    // 必须放在步骤循环外面：同一轮里的工具步骤会反复进 generateInternal，
    // 在里面判断会每步都追加一遍，既浪费 token 又催模型反复写记忆。
    val proactiveMemoryReminder: String? = run {
        val userTurnCount = messages.count { it.role == MessageRole.USER }
        if (!me.rerere.rikkahub.data.ai.prompts.shouldInjectProactiveMemory(
                enableMemory = assistant.enableMemory,
                enableProactiveMemory = assistant.enableProactiveMemory,
                hasTools = effectiveTools.isNotEmpty(),
                userTurnCount = userTurnCount,
                interval = assistant.proactiveMemoryInterval,
            )
        ) {
            return@run null
        }
        TavernRuntimeManager.appendLog(
            "info",
            "[proactive-memory] inject reminder at user turn $userTurnCount " +
                "(every ${assistant.proactiveMemoryInterval.coerceIn(1, 20)})",
        )
        me.rerere.rikkahub.data.ai.prompts.buildProactiveMemoryReminder(assistant.proactiveMemoryPrompt)
    }

        for (stepIndex in 0 until effectiveMaxSteps) {
            Log.i(TAG, "streamText: start step #$stepIndex (${model.id})")

            // Check if we have tool calls ready to continue after user interaction.
            val pendingTools = messages.lastOrNull()?.getTools()?.filter {
                it.canResumeExecution
            } ?: emptyList()

            val toolsToProcess: List<UIMessagePart.Tool>

            // Skip generation if we have approved/denied tool calls to handle
            if (pendingTools.isEmpty()) {
                generateInternal(
                    assistant = assistant,
                    settings = settings,
                    messages = messages,
                    onUpdateMessages = {
                        messages = it.transforms(
                            transformers = outputTransformers,
                            context = context,
                            model = model,
                            assistant = assistant,
                            settings = settings,
                            conversationId = conversationId,
                            workspaceCwd = workspaceCwd,
                        )
                        emit(
                            GenerationChunk.Messages(
                                messages.visualTransforms(
                                    transformers = outputTransformers,
                                    context = context,
                                    model = model,
                                    assistant = assistant,
                                    settings = settings,
                                    conversationId = conversationId,
                                    workspaceCwd = workspaceCwd,
                                )
                            )
                        )
                    },
                    transformers = inputTransformers,
                    model = model,
                    providerImpl = providerImpl,
                    provider = provider,
                    tools = statusTrackedTools,
                    memories = memories ?: emptyList(),
                    stream = assistant.streamOutput,
                    processingStatus = processingStatus,
                    conversationSystemPrompt = conversationSystemPrompt,
                    conversationId = conversationId,
                    conversationModeInjectionIds = conversationModeInjectionIds,
                    conversationLorebookIds = conversationLorebookIds,
                    prebuiltSystemMessages = prebuiltSystemMessages,
                    workspaceCwd = workspaceCwd,
                    generationType = generationType,
                    maxTokensOverride = maxTokensOverride,
                    swipeMeta = swipeMeta,
                    isFinalStep = stepIndex == effectiveMaxSteps - 1,
                    // 连续多步只有工具没有正文时解除 REQUIRED：否则模型被强制一直调工具、永远出不来正文
                    forceToolsAuto = consecutiveToolOnlySteps >= MAX_CONSECUTIVE_TOOL_ONLY_STEPS,
                    proactiveMemoryReminder = proactiveMemoryReminder,
                    // [消息粘连修复] 只有第 0 步才需要判断要不要新开一条：后续步必须复用本轮
                    // 自己刚产出的那条助手消息（接着 tool part 往下写）。
                    forceNewAssistantMessage = stepIndex == 0 && !allowReuseTrailingAssistant,
                )
                messages = messages.visualTransforms(
                    transformers = outputTransformers,
                    context = context,
                    model = model,
                    assistant = assistant,
                    settings = settings,
                    conversationId = conversationId,
                    workspaceCwd = workspaceCwd,
                )
                messages = messages.onGenerationFinish(
                    transformers = outputTransformers,
                    context = context,
                    model = model,
                    assistant = assistant,
                    settings = settings,
                    conversationId = conversationId,
                    workspaceCwd = workspaceCwd,
                    conversationModeInjectionIds = conversationModeInjectionIds,
                )
                // [v243 BUGFIX B1] 空列表防御：下面两处 last() 在空列表上会抛 NoSuchElementException。
                // 放宽 StreamChunkHandler.handle() 的 require(messages.isNotEmpty()) 之后，
                // 空列表可以走到这里（重新生成第 0 条助手消息就是空列表起步）；
                // 若模型又恰好返回零个 chunk（内容过滤 / 空响应），旧代码会在这里崩。
                // 没有助手消息可写时直接结束本轮，不要崩。
                if (messages.isEmpty()) break
                messages = messages.slice(0 until messages.lastIndex) + messages.last().copy(
                    finishedAt = Clock.System.now()
                        .toLocalDateTime(TimeZone.currentSystemDefault())
                )
                emit(GenerationChunk.Messages(messages))

                var toolCalls = messages.last().getTools().filter { !it.isExecuted }
                if (toolCalls.isEmpty() && toolsInternal.isNotEmpty()) {
                    // 模型把工具调用写进了正文（DeepSeek 系常见）：保守识别并提升成真正的工具调用，
                    // 否则工具不执行、调用文本还会留在聊天记录里。
                    val promoted = ToolTextFallback.extractToolCall(
                        message = messages.last(),
                        availableToolNames = toolsInternal.mapTo(mutableSetOf()) { it.name },
                        json = json,
                    )
                    if (promoted != null) {
                        val (name, args) = promoted
                        val synthetic = UIMessagePart.Tool(
                            toolCallId = "text-fallback-${Uuid.random()}",
                            toolName = name,
                            input = args,
                        )
                        Log.w(TAG, "Promoted text-embedded tool call to real call: $name")
                        TavernRuntimeManager.appendLog(
                            "warn",
                            "[tool-text-fallback] model wrote a tool call as text, promoted: $name",
                        )
                        val last = messages.last()
                        // 去掉原始调用文本：它不是回复正文，留在消息里既占 token 又会误导模型
                        messages = messages.dropLast(1) + last.copy(
                            parts = last.parts.filterNot {
                                it is UIMessagePart.Text && it.text.isNotBlank()
                            } + synthetic,
                        )
                        emit(GenerationChunk.Messages(messages))
                        toolCalls = listOf(synthetic)
                    }
                }
                if (toolCalls.isEmpty()) {
                    // no tool calls, break
                    break
                }
                // 这一步模型有没有写正文：连续多步只调工具说明它陷入了工具循环。
                // 连续到阈值时解除 REQUIRED（见 forceToolsAuto），避免"必须调用工具"把模型锁死在工具里；
                // 整轮结束时仍没有正文的，由下面"收尾请求"补一次不带工具的生成。
                if (messages.last().parts.any { it is UIMessagePart.Text && it.text.isNotBlank() }) {
                    consecutiveToolOnlySteps = 0
                } else {
                    consecutiveToolOnlySteps++
                }

                // 1. 去重：同一批里完全相同的调用只执行一次（原有行为）
                val seenTools = mutableSetOf<Pair<String, String>>()
                val uniqueTools = toolCalls.filter { tool ->
                    val key = tool.toolName to tool.input
                    if (key in seenTools) {
                        Log.w(TAG, "Deduplicated duplicate tool call: ${tool.toolName}")
                        false
                    } else {
                        seenTools.add(key)
                        true
                    }
                }

                // Check for tools that need approval
                var hasPendingApproval = false
                val updatedTools = uniqueTools.map { tool ->
                    val toolDef = statusTrackedTools.find { it.name == tool.toolName }
                    when {
                        // Tool needs approval and state is Auto -> set to Pending
                        toolDef?.needsApproval(tool.inputAsJson()) == true && tool.approvalState is ToolApprovalState.Auto -> {
                            hasPendingApproval = true
                            tool.copy(approvalState = ToolApprovalState.Pending)
                        }
                        // State is Pending -> keep waiting
                        tool.approvalState is ToolApprovalState.Pending -> {
                            hasPendingApproval = true
                            tool
                        }

                        else -> tool
                    }
                }

                // If any tools were updated to Pending, update the message and break
                if (updatedTools != uniqueTools) {
                    val lastMessage = messages.last()
                    val updatedParts = lastMessage.parts.map { part ->
                        if (part is UIMessagePart.Tool) {
                            updatedTools.find { it.toolCallId == part.toolCallId } ?: part
                        } else {
                            part
                        }
                    }
                    messages = messages.dropLast(1) + lastMessage.copy(parts = updatedParts)
                    emit(GenerationChunk.Messages(messages))
                }

                // 3. Guardrail: 同批同名工具超限时「只丢弃超限那些」，不要整批 break。
                //    [P0 修复] 旧实现 break 发生在执行之前：同批读两个文件（参数不同，去重救不了）
                //    → 两个都不执行、循环结束、无正文且无提示。
                val perToolLimit = assistant.toolRecurringLimit.coerceAtLeast(1)
                val seenPerTool = HashMap<String, Int>()
                val keptTools = ArrayList<UIMessagePart.Tool>(updatedTools.size)
                val droppedTools = ArrayList<UIMessagePart.Tool>()
                for (tool in updatedTools) {
                    val n = (seenPerTool[tool.toolName] ?: 0) + 1
                    seenPerTool[tool.toolName] = n
                    if (n > perToolLimit) droppedTools += tool else keptTools += tool
                }
                val uniqueForExecution = keptTools
                if (droppedTools.isNotEmpty()) {
                    TavernRuntimeManager.appendLog(
                        "warn",
                        "[guardrail] dropped ${droppedTools.size} recurring tool call(s) over limit $perToolLimit: " +
                            droppedTools.map { it.toolName }.distinct(),
                    )
                }

                // If there are pending approvals, break and wait for user
                if (hasPendingApproval) {
                    Log.i(TAG, "generateText: waiting for tool approval")
                    break
                }

                // 4. 跨步骤去重：本轮前面已经执行过完全相同的「工具名 + 归一化参数」时不再执行，
                //    但必须回填一条明确的工具结果，否则模型会以为没执行、继续重试。
                val repeatedTools = ArrayList<UIMessagePart.Tool>()
                val freshTools = ArrayList<UIMessagePart.Tool>(uniqueForExecution.size)
                for (tool in uniqueForExecution) {
                    val signature = toolCallSignature(tool, json)
                    if (executedCallSignatures.add(signature)) {
                        freshTools += tool
                    } else {
                        Log.w(TAG, "Skipped repeated tool call across steps: ${tool.toolName}")
                        TavernRuntimeManager.appendLog(
                            "warn",
                            "[dedupe] skipped repeated tool call in this turn: ${tool.toolName}",
                        )
                        repeatedTools += tool
                    }
                }
                toolsToProcess = freshTools
                if (repeatedTools.isNotEmpty()) {
                    // 直接把"重复"作为工具输出写回消息，这样它也是 isExecuted，不会被再次当作待执行
                    val lastMessage = messages.last()
                    val repeatedIds = repeatedTools.associateBy { it.toolCallId }
                    val updatedParts = lastMessage.parts.map { part ->
                        if (part is UIMessagePart.Tool && repeatedIds.containsKey(part.toolCallId)) {
                            part.copy(
                                output = listOf(
                                    UIMessagePart.Text(
                                        json.encodeToString(
                                            buildJsonObject {
                                                put(
                                                    "error",
                                                    JsonPrimitive(
                                                        "This exact tool call was already executed earlier in this turn. " +
                                                            "Use the previous result instead of calling it again."
                                                    )
                                                )
                                            }
                                        )
                                    )
                                )
                            )
                        } else {
                            part
                        }
                    }
                    messages = messages.dropLast(1) + lastMessage.copy(parts = updatedParts)
                    emit(GenerationChunk.Messages(messages))
                    if (freshTools.isEmpty()) {
                        // 这一批全是重复调用：错误结果已经写回消息，直接进入下一步让模型看到它并收口，
                        // 不能落到下面的 "executedTools.isEmpty() -> break"，否则模型永远看不到这条错误。
                        continue
                    }
                }
            } else {
                // Resuming after user interaction - use the resumable tools directly.
                Log.i(TAG, "generateText: resuming with ${pendingTools.size} resumable tools")
                // [P0 修复] 续跑的工具必须在 toolsInternal 里真的有实现。酒馆卡默认 ToolPolicy.NONE
                // （toolsInternal 为空）+ effectiveMaxSteps 被压到 1 时，旧实现会「跳过请求 -> 执行一个
                // 查不到的工具 -> 循环结束」，整轮一次 chat completion 都不发且没有任何提示。
                val byName = toolsInternal.associateBy { it.name }
                toolsToProcess = messages.last().getTools()
                    .filter { it.canResumeExecution }
                    .filter { byName.containsKey(it.toolName) }
                TavernRuntimeManager.appendLog(
                    "info",
                    "[resume] resumable=${pendingTools.size} executable=${toolsToProcess.size} " +
                        "registered=${toolsInternal.map { it.name }}",
                )
            }

            // Handle tools (execute approved tools, handle denied tools)
            val executedTools = arrayListOf<UIMessagePart.Tool>()

            // 严格按模型给出的顺序**逐个**执行，对齐上游 AgentLoop.executeTools()。
            //
            // 曾经这里有一条「并行执行」分支（assistant.enableParallelToolExecution），
            // 默认开启，只要一批里超过 1 个工具就全部并发。它带来了一类**无法靠重试解决**的
            // 错误顺序问题（真机 2026-11-15 复现）：
            //   - memory_delete 后紧接 memory_list  → list 抢先执行，仍列出已删除的文件
            //   - workspace_edit_file 后紧接 workspace_read_file → read 抢先执行，读到旧内容
            //     （而同一时刻 workspace_shell 里 cat 能看到新内容，证明写入本身是成功的）
            //   - execute_python 并发时 executor 改了全局 sys.stdout / os.chdir，互相污染，
            //     甚至把输出丢到真实 stdout 后崩溃
            // 模型在同一批里发出的调用通常有隐含先后关系，并发执行会破坏它。
            // 串行执行的开销在手机场景可以忽略，正确性收益远大于此。
            toolsToProcess.forEach { tool ->
                val result = runCatching {
                    kotlinx.coroutines.withTimeout(assistant.toolExecTimeout * 1000L) {
                        executeToolCall(tool, toolsInternal, json)
                    }
                }
                addToolResult(executedTools, tool, result, json)
            }

            if (executedTools.isEmpty()) {
                // [P0 修复] 不能静默 break：pendingTools 非空但我们一个都执行不了时，
                // 说明工具实现缺失，必须给出可见错误，而不是「转圈 -> 什么都没有」。
                if (pendingTools.isNotEmpty() && toolsToProcess.isEmpty()) {
                    throw GenerationAbortedException(
                        reason = "待续跑的工具没有可用实现（${pendingTools.map { it.toolName }.distinct().joinToString()}）",
                    )
                }
                // No results to add (all tools were pending)
                break
            }

            // [P0 修复] 写操作改变世界状态后，必须清空「本 turn 已执行调用」去重集合。
            //
            // 旧实现只按「工具名 + 参数」判定重复，完全不感知状态变化。真机复现（2026-11-14）：
            // 模型先 memory_list → memory_delete 删掉一个文件 → 再 memory_list 验证删除是否生效，
            // 第二次 list 参数完全相同，被当成冗余调用拦下，模型只能退而用 memory_read 逐路径探测。
            // 同类问题：写入文件后想重新读、创建任务后想重新 list。
            //
            // 修法：一旦本批里执行过**可能改变状态**的工具，就认为此前记录的调用签名全部失效。
            // 只读工具（list/read/search/计算等）仍按原逻辑去重，循环保护不受影响。
            val stateChanged = executedTools.any { it.toolName in STATEFUL_TOOL_NAMES }
            if (stateChanged) {
                if (executedCallSignatures.isNotEmpty()) {
                    TavernRuntimeManager.appendLog(
                        "debug",
                        "[dedupe] state changed by ${executedTools.map { it.toolName }.distinct()}; " +
                            "cleared ${executedCallSignatures.size} recorded call signature(s)",
                    )
                }
                executedCallSignatures.clear()
            }

            // 2.5.6 上游新增：工具输出过长时落盘并截断（仅在有 shell 访问时）
            val hasShellAccess = toolsInternal.any { it.name == "workspace_shell" }
            val finalExecutedTools = executedTools.map { tool ->
                if (tool.approvalState is ToolApprovalState.Denied ||
                    tool.approvalState is ToolApprovalState.Answered
                ) {
                    tool
                } else {
                    tool.copy(
                        output = maybeTruncateToolOutput(tool.toolCallId, tool.output, hasShellAccess)
                    )
                }
            }

            // Update last message with executed tools (NOT create TOOL message)
            val lastMessage = messages.last()
            val updatedParts = lastMessage.parts.map { part ->
                if (part is UIMessagePart.Tool) {
                    finalExecutedTools.find { it.toolCallId == part.toolCallId } ?: part
                } else part
            }
            messages = messages.dropLast(1) + lastMessage.copy(parts = updatedParts)

            // ── [P0 修复 256 步死循环] 无进展熔断 ──────────────────────────
            // 只看「这一步拿到的工具输出」和上一步是不是实质相同。
            // 模型换着参数反复 ls 同一片区域时，签名去重（工具名+参数）救不了，
            // 但输出指纹能——它看到的东西一直没变，就说明在空转。
            run {
                val fingerprint = finalExecutedTools
                    .joinToString("\u0001") { tool ->
                        tool.toolName + "=" + tool.output
                            .filterIsInstance<UIMessagePart.Text>()
                            .joinToString("") { it.text }
                            .take(2000)
                    }
                if (fingerprint == lastToolOutputFingerprint) {
                    noProgressSteps++
                } else {
                    lastToolOutputFingerprint = fingerprint
                    noProgressSteps = 0
                }
                if (noProgressSteps >= MAX_NO_PROGRESS_STEPS) {
                    TavernRuntimeManager.appendLog(
                        "warn",
                        "[loop-guard] aborted after $noProgressSteps steps with identical tool output",
                    )
                    break
                }
            }

            emit(
                GenerationChunk.Messages(
                    messages.transforms(
                        transformers = outputTransformers,
                        context = context,
                        model = model,
                        assistant = assistant,
                        settings = settings,
                        conversationId = conversationId,
                        workspaceCwd = workspaceCwd,
                    )
                )
            )
        }

        // ── [P0 修复] 收尾请求 ────────────────────────────────────────────────
        // 步数耗尽 / REQUIRED / guardrail 都可能让整轮结束时「只有工具卡、没有正文」。
        // 这里补一次不带工具的请求，保证用户至少拿到一段叙事；仍无正文就明确报错，
        // 而不是让用户看到「转圈结束、什么都没有」。
        val lastAssistant = messages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }
        val hasNarration = lastAssistant?.parts?.any {
            it is UIMessagePart.Text && it.text.isNotBlank()
        } ?: false
        if (!hasNarration && lastAssistant != null &&
            lastAssistant.parts.any { it is UIMessagePart.Tool }
        ) {
            TavernRuntimeManager.appendLog(
                "info",
                "[final-turn] no narration after ${effectiveMaxSteps} step(s), requesting a tool-free completion",
            )
            // [P0 修复 空消息] 收尾时必须追加一条明确的合成 user 指令。
            // 否则 messages 的最后一条是 assistant（带一堆 tool parts），
            // 模型看到「最后是我自己在调工具、没有任何用户输入」，
            // 会判定「用户发来的是空消息」然后反问/寒暄，把原始需求整个丢掉。
            // 真机证据：模型思考里出现 "The user has sent an empty message? ... no actual question"。
            // isSynthetic = true 保证它不落库、不显示在聊天记录里。
            val wrapUpMessages = messages + UIMessage.user(
                prompt = "工具阶段已结束。请只基于上面已经拿到的结果，用正文回答我最初的请求；" +
                    "不要再调用任何工具，也不要反问。如果确实缺少关键信息，就直接说明缺什么。",
            ).copy(isSynthetic = true)

            generateInternal(
                assistant = assistant,
                settings = settings,
                messages = wrapUpMessages,
                onUpdateMessages = {
                    messages = it.transforms(
                        transformers = outputTransformers,
                        context = context,
                        model = model,
                        assistant = assistant,
                        settings = settings,
                        conversationId = conversationId,
                        workspaceCwd = workspaceCwd,
                    )
                    emit(
                        GenerationChunk.Messages(
                            messages.visualTransforms(
                                transformers = outputTransformers,
                                context = context,
                                model = model,
                                assistant = assistant,
                                settings = settings,
                                conversationId = conversationId,
                                workspaceCwd = workspaceCwd,
                            )
                        )
                    )
                },
                transformers = inputTransformers,
                model = model,
                providerImpl = providerImpl,
                provider = provider,
                tools = emptyList(),
                memories = memories ?: emptyList(),
                stream = assistant.streamOutput,
                processingStatus = processingStatus,
                conversationSystemPrompt = conversationSystemPrompt,
                conversationId = conversationId,
                conversationModeInjectionIds = conversationModeInjectionIds,
                conversationLorebookIds = conversationLorebookIds,
                prebuiltSystemMessages = prebuiltSystemMessages,
                workspaceCwd = workspaceCwd,
                generationType = generationType,
                maxTokensOverride = maxTokensOverride,
                swipeMeta = swipeMeta,
                isFinalStep = true,
            )
            messages = messages.visualTransforms(
                transformers = outputTransformers,
                context = context,
                model = model,
                assistant = assistant,
                settings = settings,
                conversationId = conversationId,
                workspaceCwd = workspaceCwd,
            )
            val narrated = messages.lastOrNull()?.parts?.any {
                it is UIMessagePart.Text && it.text.isNotBlank()
            } ?: false
            if (!narrated) {
                throw GenerationAbortedException(
                    reason = "工具调用轮数已用尽，模型仍未产出正文",
                )
            }
        }

    }.flowOn(Dispatchers.IO)

    private suspend fun generateInternal(
        assistant: Assistant,
        settings: Settings,
        messages: List<UIMessage>,
        onUpdateMessages: suspend (List<UIMessage>) -> Unit,
        transformers: List<MessageTransformer>,
        model: Model,
        providerImpl: Provider<ProviderSetting>,
        provider: ProviderSetting,
        tools: List<Tool>,
        memories: List<AssistantMemory>,
        stream: Boolean,
        processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
        conversationSystemPrompt: String? = null,
        conversationId: Uuid? = null,
        conversationModeInjectionIds: Set<Uuid> = emptySet(),
        conversationLorebookIds: Set<Uuid> = emptySet(),
        prebuiltSystemMessages: List<UIMessage> = emptyList(),
        workspaceCwd: String? = null,
        generationType: me.rerere.rikkahub.data.model.GenerationType = me.rerere.rikkahub.data.model.GenerationType.NORMAL,
        maxTokensOverride: Int? = null,
        swipeMeta: Map<Uuid, me.rerere.rikkahub.data.model.SwipeMeta> = emptyMap(),
        /** 当前是否已是本次生成的最后一步：是则不允许再强制 REQUIRED，否则永远出不来正文。 */
        isFinalStep: Boolean = false,
        /**
         * 本轮第 0 步是否强制新开一条助手消息（不复用会话末尾已有的 assistant 消息）。
         *
         * 用于修掉「两条回复粘成一条」：/trigger 这类不新增用户消息的生成入口，会话末尾
         * 已经是一条写完的 assistant 回复，旧实现会直接把新回复追加进那条消息。由
         * [generateText] 按调用方给出的 allowReuseTrailingAssistant 计算后传下来。
         */
        forceNewAssistantMessage: Boolean = false,
        /** 连续多步只有工具调用没有正文时置 true：解除 REQUIRED，逼模型本轮写出正文。 */
        forceToolsAuto: Boolean = false,
        /**
         * 本轮要追加的主动记忆提醒，null = 不注入。
         *
         * 由 [generateText] 在进入步骤循环**之前**算一次再传下来：同一轮里的工具步骤会反复进
         * [generateInternal]，如果在这里按消息数判断会每步都追加一遍，既浪费 token 又会催模型
         * 反复写记忆。
         */
        proactiveMemoryReminder: String? = null,
    ) {
        val __giStart = System.currentTimeMillis()
        fun giMark(tag: String, from: Long) {
            TavernRuntimeManager.appendLog(
                "info",
                "[gen-stage] generateInternal:$tag elapsedMs=${System.currentTimeMillis() - from}",
            )
        }
        // 工具策略在本函数内解析（generateText 的 toolPolicy 不在此作用域）
        val toolPolicy = assistant.effectiveToolPolicy()
        // ST兼容（/hide）：隐藏消息不进入上下文与提示词（对齐 ST `coreChat = chat.filter(x => !x.is_system ...)`）
        // 例外：启用工具时保留含工具调用的隐藏消息，避免 tool_call/tool 链断裂（对齐 ST canUseTools 分支）
        val visibleMessages = messages.filter { msg ->
            !msg.isHidden || (tools.isNotEmpty() && msg.parts.any { it is UIMessagePart.Tool })
        }
        val limitedChat = visibleMessages.limitContext(assistant.contextMessageLimit)
        val activePresetCfg = parseActiveStPresetConfig(
            settings.tavernPresets,
            enabledPresetGroups(assistant, settings, conversationModeInjectionIds),
        )
        val transformedMessages = buildList {
            val fallbackSystem = buildString {
                // ── s10: 使用 SystemPromptAssembler 替代硬编码 ──
                val assemblerContext = me.rerere.rikkahub.data.ai.prompts.PromptContext(
                identitySection = buildString {
                    val effectiveSystemPrompt =
                        if (assistant.allowConversationSystemPrompt && !conversationSystemPrompt.isNullOrBlank()) {
                            conversationSystemPrompt
                        } else {
                            val fallbackPersona = settings.personas
                                .find { it.id == settings.activePersonaId }
                                ?.takeIf { it.enabled && (it.lockedCharacterIds.isEmpty() || assistant.id in it.lockedCharacterIds) }
                            val fallbackPersonaDesc = fallbackPersona?.description?.takeIf { it.isNotBlank() } ?: ""
                            val fallbackPersonaForPrompt =
                                if (fallbackPersona?.position == me.rerere.rikkahub.data.model.PersonaInjectionPosition.IN_PROMPT) {
                                    fallbackPersonaDesc
                                } else {
                                    ""
                                }
                            if (assistant.tavernData != null) {
                                assistant.assembleContext(
                                    userName = settings.displaySetting.userNickname.ifBlank { "User" },
                                    personaDesc = fallbackPersonaForPrompt,
                                )
                            } else {
                                assistant.systemPrompt
                            }
                        }
                    append(effectiveSystemPrompt)
                },
                leadInInstructions = if (assistant.tavernData != null) "" else buildString {
                    appendLine("Guidelines:")
                    appendLine("- Prefer dedicated tools over shell commands for file operations")
                    appendLine("- When a tool fails, try an alternative approach before giving up")
                    appendLine("- If you need clarification, ask the user directly")
                },
                workspaceDescription = if (assistant.tavernData != null) "" else "Working directory: ${context.filesDir?.absolutePath ?: "."}",
                extraInstructions = buildString {
                    if (assistant.enableRecentChatsReference) {
                        appendLine()
                        append(buildRecentChatsPrompt(assistant, conversationRepo))
                    }
                },
                constraints = emptyList(),
            )
            val system = me.rerere.rikkahub.data.ai.prompts.SystemPromptAssembler.assemble(assemblerContext)

            // ── 工具prompt（追加在 assembler 结果之后）──
            append(system)
            tools.forEach { tool ->
                appendLine()
                append(tool.systemPrompt(model, messages))
            }
            }

            val mainAndCard = if (prebuiltSystemMessages.isNotEmpty()) {
                prebuiltSystemMessages
            } else if ("main" !in activePresetCfg.disabledMarkers && fallbackSystem.isNotBlank()) {
                listOf(UIMessage.system(prompt = fallbackSystem))
            } else {
                emptyList()
            }
            val exampleMessages = if (assistant.tavernData != null && "dialogueExamples" !in activePresetCfg.disabledMarkers) {
                assistant.buildExampleMessages(
                    userName = settings.displaySetting.userNickname.ifBlank { "User" },
                    newExampleChatPrompt = activePresetCfg.newExampleChatPrompt,
                )
            } else {
                emptyList()
            }

            val activeGroupChat = settings.groupChats.firstOrNull { gc ->
                (conversationId != null && gc.conversationId == conversationId) || assistant.id in gc.memberIds
            }
            val startChatPromptRaw = if (activeGroupChat != null && !activePresetCfg.newGroupChatPrompt.isNullOrBlank()) {
                activePresetCfg.newGroupChatPrompt
            } else {
                activePresetCfg.newChatPrompt
            }
            val startChatMessages = if ((assistant.tavernData != null || activeGroupChat != null) && !startChatPromptRaw.isNullOrBlank()) {
                val groupNames = activeGroupChat?.memberIds?.mapNotNull { mid ->
                    settings.assistants.firstOrNull { it.id == mid }?.name
                }?.joinToString(", ").orEmpty().ifBlank { assistant.name }
                val expandedStartPrompt = startChatPromptRaw
                    .replace("{{group}}", groupNames, ignoreCase = true)
                    .replace("{{charIfNotGroup}}", groupNames, ignoreCase = true)
                    .replace("{{char}}", assistant.name, ignoreCase = true)
                    .replace("{{user}}", settings.displaySetting.userNickname.ifBlank { "User" }, ignoreCase = true)
                listOf(UIMessage.system(prompt = expandedStartPrompt).copy(isSynthetic = true))
            } else {
                emptyList()
            }
            val chatHistoryMessages = if ("chatHistory" !in activePresetCfg.disabledMarkers) {
                startChatMessages + limitedChat.withMessageNames(activePresetCfg.namesBehavior)
            } else {
                startChatMessages
            }

            val embeddedBookName = assistant.tavernData?.embeddedBook?.name?.trim().orEmpty()
            val effectiveLorebookIdsForAssembly = buildSet {
                addAll(assistant.lorebookIds)
                settings.lorebooks
                    .filter { it.enabled && !it.isCharacterBook }
                    .forEach { add(it.id) }
                if (embeddedBookName.isNotEmpty()) {
                    settings.lorebooks
                        .filter { it.enabled && it.name.trim().equals(embeddedBookName, ignoreCase = true) }
                        .forEach { add(it.id) }
                }
                if (assistant.allowConversationPromptInjection) {
                    addAll(conversationLorebookIds)
                }
            }
            val hasEmbeddedPhiInLorebook = me.rerere.rikkahub.data.ai.transformers.hasEmbeddedPhiInLorebooks(
                lorebooks = settings.lorebooks,
                effectiveLorebookIds = effectiveLorebookIdsForAssembly,
            )
            val activePersonaForSlot = settings.personas.find { it.id == settings.activePersonaId }
            addAll(
                assemblePromptBaseMessages(
                    assistant = assistant,
                    activePresetCfg = activePresetCfg,
                    mainAndCard = mainAndCard,
                    exampleMessages = exampleMessages,
                    chatHistoryMessages = chatHistoryMessages,
                    conversationSystemPrompt = conversationSystemPrompt,
                    activePersona = activePersonaForSlot,
                    hasEmbeddedPhiInLorebook = hasEmbeddedPhiInLorebook,
                    hasActiveLorebooks = settings.lorebooks.any { it.enabled && it.id in effectiveLorebookIdsForAssembly },
                )
            )
        }.let { base ->
            val persona = settings.personas.find { it.id == settings.activePersonaId }
            if ("personaDescription" !in activePresetCfg.disabledMarkers &&
                persona != null && persona.enabled && persona.description.isNotBlank() &&
                (persona.lockedCharacterIds.isEmpty() || assistant.id in persona.lockedCharacterIds)
            ) {
                val personaText = "[User Persona]\n${persona.description}"
                when (persona.position) {
                    me.rerere.rikkahub.data.model.PersonaInjectionPosition.IN_PROMPT -> {
                        // IN_PROMPT 人设已统一由 assemblePromptBaseMessages 纳入 personaDescription 槽位，此处绝不重复注入
                        base
                    }

                    me.rerere.rikkahub.data.model.PersonaInjectionPosition.AT_DEPTH -> {
                        val depth = persona.depth.coerceAtLeast(0)
                        val lastChatIdx = base.indexOfLast { msg ->
                            !msg.isSynthetic &&
                                (msg.role == MessageRole.USER || msg.role == MessageRole.ASSISTANT) &&
                                msg.annotations.none { a ->
                                    a is me.rerere.ai.ui.UIMessageAnnotation.ExampleMessage ||
                                        a is me.rerere.ai.ui.UIMessageAnnotation.CharacterCardData
                                }
                        }
                        val chatEndExclusive = if (lastChatIdx >= 0) lastChatIdx + 1 else base.size
                        val chatStart = (chatEndExclusive - limitedChat.size).coerceAtLeast(0)
                        val idx = findSafeInsertIndex(
                            base,
                            (chatEndExclusive - minOf(depth, limitedChat.size))
                                .coerceIn(chatStart, chatEndExclusive),
                        )
                        val personaMsg = when (persona.role) {
                            MessageRole.ASSISTANT -> UIMessage.assistant(personaText)
                            MessageRole.USER -> UIMessage.user(personaText)
                            else -> UIMessage.system(personaText)
                        }.copy(isSynthetic = true)
                        base.take(idx) + personaMsg + base.drop(idx)
                    }

                    me.rerere.rikkahub.data.model.PersonaInjectionPosition.TOP_OF_CHAT -> {
                        val firstUserIdx = base.indexOfFirst { !it.isSynthetic && it.role == MessageRole.USER }
                            .takeIf { it >= 0 }
                            ?: base.indexOfFirst { it.role != MessageRole.SYSTEM }.takeIf { it >= 0 }
                            ?: base.size
                        val idx = findSafeInsertIndex(base, firstUserIdx)
                        val personaMsg = when (persona.role) {
                            MessageRole.ASSISTANT -> UIMessage.assistant(personaText)
                            MessageRole.USER -> UIMessage.user(personaText)
                            else -> UIMessage.system(personaText)
                        }.copy(isSynthetic = true)
                        base.take(idx) + personaMsg + base.drop(idx)
                    }

                    me.rerere.rikkahub.data.model.PersonaInjectionPosition.BOTTOM_OF_CHAT -> {
                        val lastChatIdx = base.indexOfLast { msg ->
                            !msg.isSynthetic &&
                                (msg.role == MessageRole.USER || msg.role == MessageRole.ASSISTANT) &&
                                msg.annotations.none { a ->
                                    a is me.rerere.ai.ui.UIMessageAnnotation.ExampleMessage ||
                                        a is me.rerere.ai.ui.UIMessageAnnotation.CharacterCardData
                                }
                        }
                        val idx = findSafeInsertIndex(base, if (lastChatIdx >= 0) lastChatIdx else base.size)
                        val personaMsg = when (persona.role) {
                            MessageRole.ASSISTANT -> UIMessage.assistant(personaText)
                            MessageRole.USER -> UIMessage.user(personaText)
                            else -> UIMessage.system(personaText)
                        }.copy(isSynthetic = true)
                        base.take(idx) + personaMsg + base.drop(idx)
                    }

                    else -> base
                }
            } else {
                base
            }
        }.let { __base ->
            giMark("prompt-base-built(msgs=${__base.size})", __giStart)
            __base
        }.let { __baseForTransforms ->
            val __preTransformUsers = snapshotRealUserTexts(__baseForTransforms)
            // [P0 定位] 给 transforms 加独立超时 + 卡住时 dump 线程栈。
            //
            // 真机取证（2026-10-28 17:58 / 18:03）显示日志停在
            // `[gen-stage] generateInternal:prompt-base-built` 之后整整 60 秒，
            // 而 `transforms-done` 从未出现 —— 卡点确凿在这 14 个 transformer 的串行链内。
            // 但只看「enter/done」埋点无法区分「卡在某个 transformer 内部」和「卡在等主线程」。
            //
            // 这里用独立协程在 20 秒后 dump 当前所有线程栈：若是纯 CPU 死循环，能看到具体方法；
            // 若是挂起等待，能看到等待点。这一步能把「猜」变成「读」。
            val __dumpJob = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default).launch {
                kotlinx.coroutines.delay(20_000L)
                val stacks = Thread.getAllStackTraces()
                TavernRuntimeManager.appendLog("error", "[gen-stage] transforms 超过 20s 未返回，线程栈转储开始")
                stacks.forEach { (thread, frames) ->
                    val relevant = frames.take(14).joinToString(" <- ") { it.className.substringAfterLast('.') + "." + it.methodName + ":" + it.lineNumber }
                    TavernRuntimeManager.appendLog(
                        "error",
                        "[gen-stage][thread] ${thread.name} state=${thread.state} $relevant",
                    )
                }
                TavernRuntimeManager.appendLog("error", "[gen-stage] 线程栈转储结束")
            }
            val __afterTransforms = try {
                __baseForTransforms.transforms(
            transformers = transformers,
            context = context,
            model = model,
            assistant = assistant,
            settings = settings,
            conversationModeInjectionIds = conversationModeInjectionIds,
            conversationLorebookIds = conversationLorebookIds,
            processingStatus = processingStatus,
            workspaceCwd = workspaceCwd,
            conversationId = conversationId,
            generationType = generationType,
            chatUserMessageCount = visibleMessages.count { it.role == MessageRole.USER },
            chatMessageCount = limitedChat.size,
                )
            } finally {
                __dumpJob.cancel()
            }
            protectRealUserMessagesAfterStage(
                stage = "transforms",
                preSnapshot = __preTransformUsers,
                postMessages = __afterTransforms,
                onLog = { level, msg -> TavernRuntimeManager.appendLog(level, msg) },
            )
        }
        giMark("transforms-done(msgs=${transformedMessages.size})", __giStart)
        // DeepSeek 缓存优化：把动态上下文（日期/记忆）追加为最后一条 user 消息，
        // 位于全部历史之后 —— 跨天/记忆更新时只有末尾新增部分失效，system+历史前缀全部命中缓存
        val postPresetCfg = parseActiveStPresetConfig(
            settings.tavernPresets,
            enabledPresetGroups(assistant, settings, conversationModeInjectionIds),
        )
        var internalMessages = transformedMessages
        // 第 0 楼（开场白）重生成时历史为空；若预设也未产生 user 轮次，
        // Gemini / Anthropic 及严格 OpenAI 中转会拒绝空或纯 system 请求。
        // 仅在出站 internalMessages 末尾补一条 synthetic user 触发指令，绝不写入聊天记录。
        if (generationType == me.rerere.rikkahub.data.model.GenerationType.REGENERATE &&
            messages.isEmpty() &&
            internalMessages.none { it.role == MessageRole.USER }
        ) {
            TavernRuntimeManager.appendLog("info", "[regenerate] floor-0 empty history -> injecting synthetic user opening trigger")
            internalMessages = internalMessages +
                UIMessage.user(prompt = "Please write an opening message for this roleplay scene, staying in character.")
                    .copy(isSynthetic = true)
        }
        // 主动记忆提醒放在末尾而不是 system：不注入的轮次前缀完全不变，注入的轮次只在末尾多一段，
        // 不会被 DeepSeek 的前缀缓存判成整段失效。
        if (proactiveMemoryReminder != null) {
            internalMessages = internalMessages +
                UIMessage.user(prompt = proactiveMemoryReminder).copy(isSynthetic = true)
        }

        val postGroupChat = settings.groupChats.firstOrNull { gc ->
            (conversationId != null && gc.conversationId == conversationId) || assistant.id in gc.memberIds
        }
        if (postGroupChat != null && !postPresetCfg.groupNudgePrompt.isNullOrBlank() &&
            generationType != me.rerere.rikkahub.data.model.GenerationType.IMPERSONATE
        ) {
            val groupNames = postGroupChat.memberIds.mapNotNull { mid ->
                settings.assistants.firstOrNull { it.id == mid }?.name
            }.joinToString(", ").ifBlank { assistant.name }
            val expandedGroupNudge = postPresetCfg.groupNudgePrompt
                .replace("{{group}}", groupNames, ignoreCase = true)
                .replace("{{charIfNotGroup}}", groupNames, ignoreCase = true)
                .replace("{{char}}", assistant.name, ignoreCase = true)
                .replace("{{user}}", settings.displaySetting.userNickname.ifBlank { "User" }, ignoreCase = true)
            internalMessages = internalMessages + UIMessage.system(prompt = expandedGroupNudge).copy(isSynthetic = true)
        }
        if (postPresetCfg.wrapInQuotes && internalMessages.isNotEmpty()) {
            val lastIdx = internalMessages.indexOfLast { it.role == MessageRole.USER && !it.isSynthetic }
            if (lastIdx >= 0) {
                val uMsg = internalMessages[lastIdx]
                val updatedParts = uMsg.parts.map { p ->
                    if (p is UIMessagePart.Text) {
                        val t = p.text.trim()
                        if (t.isNotEmpty() && !t.startsWith("\"") && !t.endsWith("\"")) {
                            p.copy(text = "\"$t\"")
                        } else p
                    } else p
                }
                internalMessages = internalMessages.toMutableList().apply { set(lastIdx, uMsg.copy(parts = updatedParts)) }
            }
        }
        // [今晚 P2] `/start-reply-with` 运行时覆写。
        // StSlashRuntimeOverrides.assistantPrefill 非 null 时**完全替代**预设里的 prefill
        // （与 ST 一致：命令是运行时改当前生成行为，不是叠加）。
        // 为 null 时保持原行为（预设 startReplyWith + assistantPrefill）。
        val overriddenPrefill = me.rerere.rikkahub.data.st.script.StSlashRuntimeOverrides.assistantPrefill
        val combinedPrefill = if (overriddenPrefill != null) {
            overriddenPrefill.trim()
        } else {
            listOfNotNull(
                postPresetCfg.startReplyWith.takeIf { it.isNotBlank() },
                postPresetCfg.assistantPrefill?.takeIf { it.isNotBlank() },
            ).distinct().joinToString("")
        }
        if (combinedPrefill.isNotBlank() &&
            generationType != me.rerere.rikkahub.data.model.GenerationType.IMPERSONATE
        ) {
            internalMessages = internalMessages + UIMessage.assistant(combinedPrefill).copy(isSynthetic = true)
        }
        val squashSep = postPresetCfg.spresetChatSquashSeparator.ifEmpty { "\n\n" }
        val spresetCfg = postPresetCfg.spresetConfig
        if (spresetCfg.enabled) {
            // MessageInjections 属于预设请求结构的一部分，必须先于 ChatSquash 折叠。
            internalMessages = runCatching {
                SpresetCompat.applyMessageInjections(internalMessages, spresetCfg)
            }.getOrDefault(internalMessages)
        }
        val chatSquash = spresetCfg.chatSquash
        if (spresetCfg.enabled && chatSquash?.enabled == true && internalMessages.size > 1) {
            // SPreset ChatSquash 完整语义（conditional 块合并 / 旧版角色合并、
            // prefix/suffix、<|sep|>、squashed_post_script）。失败时保留原消息。
            internalMessages = runCatching {
                SpresetCompat.applyChatSquash(
                    messages = internalMessages,
                    cfg = chatSquash,
                    userName = settings.displaySetting.userNickname.ifBlank { "User" },
                    charName = assistant.name,
                )
            }.getOrDefault(internalMessages)
        } else if (postPresetCfg.squashSystemMessages && internalMessages.size > 1) {
            internalMessages = squashAdjacentSystemMessages(internalMessages, squashSep)
        }
        val forcedPostMode = spresetCfg.forcedPostProcessing
            ?.takeIf { spresetCfg.enabled && it.enabled && it.mode.isNotBlank() }
            ?.mode
        // [P0 终极兜底] 任何旁路路径都不得把内部世界书哨兵发给模型 API 或下游钩子
        internalMessages = me.rerere.rikkahub.data.ai.transformers.stripMarkerSentinels(internalMessages)
        val effectivePostProcessing = forcedPostMode ?: postPresetCfg.promptPostProcessing
        if (effectivePostProcessing.isNotBlank() && internalMessages.isNotEmpty()) {
            internalMessages = applyPromptPostProcessing(internalMessages, effectivePostProcessing, squashSep)
        }
        // [v211] ST 生成前钩子（CHAT_COMPLETION_SETTINGS_READY）：让扩展（ST-PT 的 EJS 模板 /
        //  MVU 的 <UpdateVariable> 剥离）就地改写最终 messages。ST 契约：openai.js:1616-1623
        //   const eventData = { chat, dryRun }; await eventSource.emit(CHAT_COMPLETION_PROMPT_READY, eventData);
        //   return [chat, ...]  ← 改写后的结果继续用。ST-PT handler.ts:980 监听 SETTINGS_READY 并
        //   data.messages = await processGenerateAfter(data.messages)；MVU bundle 5 处监听（含 eventMakeLast）。
        // 仅对酒馆卡助手生效；WebView 未就绪 / 超时 / 无监听器 → null → 原样直通（零开销）。
        giMark("preset-post-processed(msgs=${internalMessages.size})", __giStart)
        val __tHooks = System.currentTimeMillis()
        if (assistant.tavernData != null || TavernRuntimeManager.isStarted) {
            var abortedByInterceptor = false
            runCatching {
                val preHookUsers = snapshotRealUserTexts(internalMessages)
                val payload = me.rerere.rikkahub.data.st.runtime.buildStMessagesJson(internalMessages)
                val rewritten = me.rerere.rikkahub.data.st.runtime.TavernRuntimeManager.runGenerationHooks(payload)
                if (rewritten != null) {
                    // base = 改写前的内部消息：让解析器优先按 _rikkaOriginIdx 合并，保住 Reasoning / Tool / Image / isSynthetic
                    val hookOutcome = runCatching {
                        me.rerere.rikkahub.data.st.runtime.parseStGenerationHookResult(rewritten, internalMessages)
                    }.getOrNull()
                    if (hookOutcome != null && hookOutcome.aborted) {
                        abortedByInterceptor = true
                        TavernRuntimeManager.appendLog("info", "[gen-hooks] generation aborted by extension generate_interceptor")
                    } else if (hookOutcome != null && hookOutcome.messages.isNotEmpty()) {
                        internalMessages = protectRealUserMessagesAfterStage(
                            stage = "gen-hooks",
                            preSnapshot = preHookUsers,
                            postMessages = hookOutcome.messages,
                            onLog = { level, msg -> TavernRuntimeManager.appendLog(level, msg) },
                        )
                        TavernRuntimeManager.appendLog("info", "[gen-hooks] messages rewritten by extensions (${internalMessages.size})")
                    } else {
                        TavernRuntimeManager.appendLog("warn", "[gen-hooks] rewrite rejected (empty messages or parse failed)")
                    }
                } else {
                    TavernRuntimeManager.appendLog("debug", "[gen-hooks] no rewrite (null/timeout/not-ready)")
                }
            }.onFailure { e ->
                if (e is CancellationException) throw e
                TavernRuntimeManager.appendLog("error", "[gen-hooks] failed: ${e.message}")
            }
            if (abortedByInterceptor) {
                TavernRuntimeManager.recordSendDiagnostic(
                    stage = TavernRuntimeManager.SendDiagnosticStage.STAGE_7_GENERATION_FINISHED,
                    conversationId = conversationId?.toString().orEmpty(),
                    detail = "status=ABORTED_BY_INTERCEPTOR",
                )
                // [P0 修复] 旧实现直接 return：flow 正常完成 -> ChatService 记 SUCCESS ->
                // 用户只看到转圈消失、没有请求、没有报错。改为抛出，由 onFailure 走 addError。
                throw GenerationAbortedException("扩展中止了本次生成（generate_interceptor）")
            }
        }
        var messages: List<UIMessage> = messages
        val effectiveReasoningLevel = if (
            assistant.reasoningLevel == me.rerere.ai.core.ReasoningLevel.AUTO &&
            !postPresetCfg.reasoningEffort.isNullOrBlank()
        ) {
            when (postPresetCfg.reasoningEffort.trim().lowercase()) {
                "none", "off", "minimal" -> me.rerere.ai.core.ReasoningLevel.OFF
                "low" -> me.rerere.ai.core.ReasoningLevel.LOW
                "medium" -> me.rerere.ai.core.ReasoningLevel.MEDIUM
                "high" -> me.rerere.ai.core.ReasoningLevel.HIGH
                "xhigh" -> me.rerere.ai.core.ReasoningLevel.XHIGH
                else -> me.rerere.ai.core.ReasoningLevel.AUTO
            }
        } else {
            assistant.reasoningLevel
        }
        var params = TextGenerationParams(
            model = model,
            temperature = assistant.temperature ?: postPresetCfg.temperature,
            topP = assistant.topP ?: postPresetCfg.topP,
            maxTokens = maxTokensOverride ?: assistant.maxTokens ?: postPresetCfg.maxTokens,
            tools = tools,
            // [P0 修复] REQUIRED 最后一步必须切回 AUTO：循环唯一的正常出口是「本轮没有 tool call」，
            // 每步都强制工具就永远拿不到叙事正文。
            toolChoice = if (toolPolicy == me.rerere.rikkahub.data.model.ToolPolicy.REQUIRED && !isFinalStep && !forceToolsAuto) {
                me.rerere.ai.provider.ToolChoice.REQUIRED
            } else {
                me.rerere.ai.provider.ToolChoice.AUTO
            },
            reasoningLevel = effectiveReasoningLevel,
            useSystemInstruction = postPresetCfg.useSysPrompt,
            includeThoughtsOverride = postPresetCfg.showThoughts,
            // [v247] ST `power_user.request_token_probabilities` → 索取 token 概率。
            // ST openai.js:2858 固定用 5（OpenAI 上限）。默认 0 = 不下发，请求形状不变。
            logprobs = if (me.rerere.rikkahub.data.st.runtime.TavernRuntimeManager.requestTokenProbabilities) 5 else 0,
            advancedSamplers = postPresetCfg.advancedSamplers,
            customHeaders = buildList {
                addAll(assistant.customHeaders)
                addAll(model.customHeaders)
            },
            customBody = buildPresetMergedCustomBodies(
                assistantBodies = assistant.customBodies,
                modelBodies = model.customBodies,
                preset = postPresetCfg,
            ),
            sessionId = (conversationId ?: Uuid.random()).toString(),
        )
        // SPreset FinalRequestProcessing：在请求发出前执行预设私有 JS。
        // 典型用途：把 system 中的 <run_tool_replacement> 标记与 assistant 长上下文
        // 折叠成 { system, user } + 一个 context 工具描述，并强制指定 soliumbra_reply。
        val finalRequestProcessor = spresetCfg.finalRequestProcessing
        if (spresetCfg.enabled && finalRequestProcessor.enabled && finalRequestProcessor.script.isNotBlank() &&
            postPresetCfg.functionCalling != false
        ) {
            val chatCompletionSource = if (provider is ProviderSetting.Google) "makersuite" else "custom"
            val reqReasoningEffort = if (params.reasoningLevel != me.rerere.ai.core.ReasoningLevel.AUTO) {
                params.reasoningLevel.effort
            } else {
                postPresetCfg.reasoningEffort
            }
            val rewritten = runCatching {
                SpresetCompat.applyFinalRequestProcessing(
                    messages = internalMessages,
                    tools = params.tools,
                    p = finalRequestProcessor,
                    model = model.modelId,
                    chatCompletionSource = chatCompletionSource,
                    toolChoice = params.toolChoice,
                    forcedToolName = params.forcedToolName,
                    reasoningEffort = reqReasoningEffort,
                    temperature = params.temperature,
                    topP = params.topP,
                    maxTokens = params.maxTokens,
                    stream = stream,
                    webViewRunner = { sc, req ->
                        TavernRuntimeManager.runSpresetFinalRequestProcessing(sc, req)
                    },
                )
            }.onFailure { e ->
                if (e is CancellationException) throw e
                TavernRuntimeManager.appendLog("warn", "[spreset-frp] failed: ${e.message}")
            }.getOrNull()
            if (rewritten != null && rewritten.messages.isNotEmpty()) {
                internalMessages = rewritten.messages
                val nextToolChoice = rewritten.toolChoice ?: params.toolChoice
                val nextForcedTool = when {
                    rewritten.forcedToolName != null -> rewritten.forcedToolName
                    rewritten.toolChoice == me.rerere.ai.provider.ToolChoice.AUTO -> null
                    else -> params.forcedToolName
                }
                val nextReasoning = if (rewritten.clearReasoningEffort) {
                    me.rerere.ai.core.ReasoningLevel.AUTO
                } else {
                    params.reasoningLevel
                }
                params = params.copy(
                    tools = rewritten.tools,
                    toolChoice = nextToolChoice,
                    forcedToolName = nextForcedTool,
                    reasoningLevel = nextReasoning,
                )
                TavernRuntimeManager.appendLog(
                    "info",
                    "[spreset-frp] applied msgs=${internalMessages.size} tools=${params.tools.size} " +
                        "toolChoice=${params.toolChoice} forcedTool=${params.forcedToolName ?: "none"} " +
                        "clearedEffort=${rewritten.clearReasoningEffort}",
                )
            }
        }
        giMark("gen-hooks-done(msgs=${internalMessages.size})", __tHooks)
        giMark("about-to-send-request", __giStart)
        TavernRuntimeManager.recordSendDiagnostic(
            stage = TavernRuntimeManager.SendDiagnosticStage.STAGE_6_MODEL_REQUEST_SENT,
            conversationId = conversationId?.toString().orEmpty(),
            detail = buildString {
                append("model=${model.modelId}")
                append(" internalMessages=${internalMessages.size}")
                append(" stream=$stream")
                // [取证] 世界书 / 预设是否真的进了请求体。
                // 只看 internalMessages=8 无法判断内容对不对，这里把「可验证的指纹」打出来：
                //   - 每条消息的 role / 字符数 / 首行摘要
                //   - 命中的世界书条目名（来自 WorldInfoOutlets 的注入标记）
                // 这样用户报「世界书没生效」时，日志里能直接看出是没注入还是注入了但被覆盖。
                append(" tools=${params.tools.size}")
                append(" msgFingerprint=[")
                append(
                    internalMessages.mapIndexed { index, message ->
                        val text = message.parts.filterIsInstance<me.rerere.ai.ui.UIMessagePart.Text>()
                            .joinToString("") { it.text }
                        val firstLine = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
                            ?.take(48)?.replace('\n', ' ') ?: ""
                        "#$index:${message.role.name.lowercase()}:${text.length}:$firstLine"
                    }.joinToString(" | ")
                )
                append("]")
                if (settings.developerMode) {
                    // 开发者模式下额外记录完整请求体，便于逐字核对世界书/预设组装。
                    append(" [requestDump]")
                    append(
                        internalMessages.mapIndexed { index, message ->
                            val text = message.parts.filterIsInstance<me.rerere.ai.ui.UIMessagePart.Text>()
                                .joinToString("") { it.text }
                            "\n===== #$index ${message.role.name} (${text.length} chars) =====\n$text"
                        }.joinToString("")
                    )
                }
            },
        )
        // [P0] 请求已发出但还没有第一个 token 的这段窗口，UI 上必须能看到「在等模型」，
        // 否则用户只能看到一个没有文案的转圈，无法区分「正在请求上游」和「卡在本地」。
        processingStatus.value = context.getString(R.string.chat_generation_waiting_first_token)
        try {
            if (stream) {
                // 每次重试都从本次模型调用开始前的消息快照重新合并，避免将重试响应
                // 追加到已经展示的半截回复后面。预先创建助手消息可让所有尝试复用同一 ID，
                // ChatService 因而会覆盖当前分支，而不是创建新的候选消息。
                //
                // [消息粘连修复] 这里不能无条件复用末尾的 assistant 消息。
                //
                // 旧实现是「末尾是 assistant 就直接复用」。多步工具续跑确实需要复用本轮
                // 自己刚产出的那条助手消息（第 2 步要接着第 1 步的 tool part 继续写），
                // 但一次全新生成的第 0 步同样会命中这个条件——只要会话末尾恰好是一条
                // 已经写完的 assistant 回复（/trigger 不新增消息、连点续写、生成被取消后
                // 立刻重发……），新回复就会被追加进那条旧消息里，两条回复粘成一条。
                //
                // 真机证据（2026-11-24 21:40，conv 7d1ae95f）：一条 assistant 消息里塞了
                // 3 段完整回复，usage.completionTokens 只有 1782 却装着 8103 字正文；
                // <think_nya> 出现 3 次、<game> 开标签 4 个而闭标签只有 3 个。标签配对被
                // 打破后，面板解析器切不出完整块，整片面板就消失了。
                //
                // 修复：只有「允许复用的场景」才复用，判据由调用方（ChatService）按
                // generationType / messageRange / 待续跑工具给出，见 allowReuseTrailingAssistant。
                val responseBaseMessages = resolveResponseBaseMessages(
                    messages = messages,
                    forceNewAssistantMessage = forceNewAssistantMessage,
                    modelId = model.id,
                )
                var retryCount = 0

                while (true) {
                    val streamChunkHandler = StreamChunkHandler(model)
                    val deltaBatcher = StreamDeltaBatcher(flushIntervalMs = 50L)
                    var attemptMessages = responseBaseMessages
                    var rawChunkCount = 0
                    var firstChunkLogged = false
                    var lastFinishReason: String? = null
                    suspend fun applyCoalescedChunk(coalesced: me.rerere.ai.ui.StreamChunk) {
                        if (retryCount > 0) {
                            processingStatus.value = null
                        }
                        attemptMessages = streamChunkHandler.handle(attemptMessages, coalesced)
                        onUpdateMessages(attemptMessages)
                        // [v234 I1] ST STREAM_TOKEN_RECEIVED（script.js:3901）：载荷 = 累积全文（this.result 语义）。
                        // 逐 token 类事件先量化再放量（红线 6）：developerMode 守卫 + ~150ms 节流。
                        if (settings.developerMode && coalesced is me.rerere.ai.ui.StreamChunk.TextDelta) {
                            val now = System.currentTimeMillis()
                            if (now - lastStreamTokenEmitAt >= 150) {
                                lastStreamTokenEmitAt = now
                                val accText = attemptMessages.lastOrNull()?.parts
                                    ?.filterIsInstance<UIMessagePart.Text>()?.joinToString("") { it.text } ?: ""
                                TavernRuntimeManager.fireConversationEvent(
                                    conversationId = conversationId?.toString(),
                                    name = TavernRuntimeManager.EVENT_STREAM_TOKEN_RECEIVED,
                                    payloadJson = org.json.JSONObject.quote(accText),
                                    developerMode = settings.developerMode,
                                )
                            }
                        }
                    }
                    try {
                        SpresetCompat.processStream(
                            providerImpl.streamText(
                                providerSetting = provider,
                                messages = internalMessages,
                                params = params,
                            ),
                            spresetCfg,
                        ).collect { chunk ->
                            try {
                                rawChunkCount++
                                if (chunk is me.rerere.ai.ui.StreamChunk.Finish) {
                                    lastFinishReason = chunk.finishReason ?: lastFinishReason
                                }
                                if (!firstChunkLogged) {
                                    firstChunkLogged = true
                                    TavernRuntimeManager.appendLog(
                                        "info",
                                        "[stream] first-chunk type=${chunk::class.simpleName} model=${model.modelId}",
                                    )
                                }
                                deltaBatcher.offer(chunk) { coalesced ->
                                    applyCoalescedChunk(coalesced)
                                }
                            } catch (error: CancellationException) {
                                throw error
                            } catch (error: Throwable) {
                                // 下游消息转换或 UI 更新失败不属于网络故障，不能重放模型请求。
                                throw StreamChunkHandlingException(error)
                            }
                        }
                        deltaBatcher.flush { coalesced ->
                            applyCoalescedChunk(coalesced)
                        }
                        val hasNewAssistant = attemptMessages.size > responseBaseMessages.size ||
                            (attemptMessages.lastOrNull()?.role == MessageRole.ASSISTANT &&
                                responseBaseMessages.lastOrNull()?.role == MessageRole.ASSISTANT)
                        val finalAssistant = if (hasNewAssistant) attemptMessages.lastOrNull() else null
                        val finalTextLen = finalAssistant?.parts
                            ?.filterIsInstance<UIMessagePart.Text>()?.sumOf { it.text.length } ?: 0
                        val finalReasonLen = finalAssistant?.parts
                            ?.filterIsInstance<UIMessagePart.Reasoning>()?.sumOf { it.reasoning.length } ?: 0
                        TavernRuntimeManager.appendLog(
                            "info",
                            "[stream] done rawChunks=$rawChunkCount textLen=$finalTextLen reasoningLen=$finalReasonLen finishReason=${lastFinishReason ?: "none"}",
                        )
                        val preFinalizeMessages = attemptMessages
                        messages = runCatching {
                            SpresetCompat.finalizeAssistantOutput(
                                messages = preFinalizeMessages,
                                config = spresetCfg,
                                toolCallsAlreadyFormatted = true,
                            )
                        }.getOrDefault(preFinalizeMessages)
                        val emptyReason = EmptyResponseGuard.diagnoseMessage(
                            messages = messages,
                            finishReason = lastFinishReason,
                            rawChunks = rawChunkCount,
                            hasNewAssistantMessage = hasNewAssistant,
                        )
                        if (emptyReason != null) {
                            TavernRuntimeManager.appendLog(
                                "warn",
                                "[stream] EMPTY_RESPONSE model=${model.modelId} finishReason=${lastFinishReason ?: "none"} " +
                                    "rawChunks=$rawChunkCount textLen=$finalTextLen reasoningLen=$finalReasonLen reason=$emptyReason",
                            )
                            if (finalReasonLen > 0) {
                                onUpdateMessages(messages)
                            }
                            throw StreamChunkHandlingException(IllegalStateException(emptyReason))
                        }
                        onUpdateMessages(messages)
                        break
                    } catch (error: Throwable) {
                        TavernRuntimeManager.appendLog(
                            "error",
                            "[stream] error rawChunks=$rawChunkCount type=${error::class.simpleName} msg=${error.message}",
                        )
                        if (error is StreamChunkHandlingException) {
                            throw error.cause ?: error
                        }
                        retryCount = awaitNetworkRetryOrThrow(
                            error = error,
                            retryCount = retryCount,
                            processingStatus = processingStatus,
                            enabled = settings.networkSetting.enableAutoRetry,
                        )
                    }
                }
            } else {
                val result = executeProviderRequestWithRetry(
                    processingStatus = processingStatus,
                    enabled = settings.networkSetting.enableAutoRetry,
                ) {
                    providerImpl.generateText(
                        providerSetting = provider,
                        messages = internalMessages,
                        params = params,
                    )
                }
                messages = messages.handleTextGenerationResult(result = result, model = model)
                messages = runCatching {
                    SpresetCompat.finalizeAssistantOutput(
                        messages = messages,
                        config = spresetCfg,
                        toolCallsAlreadyFormatted = false,
                    )
                }.getOrDefault(messages)
                val emptyReason = EmptyResponseGuard.diagnoseMessage(
                    messages = messages,
                    finishReason = result.finishReason,
                    rawChunks = 1,
                    hasNewAssistantMessage = messages.lastOrNull()?.role == MessageRole.ASSISTANT,
                )
                if (emptyReason != null) {
                    TavernRuntimeManager.appendLog(
                        "warn",
                        "[generate] EMPTY_RESPONSE model=${model.modelId} finishReason=${result.finishReason ?: "none"} reason=$emptyReason",
                    )
                    val hasReasoning = messages.lastOrNull()?.parts
                        ?.filterIsInstance<UIMessagePart.Reasoning>()?.any { it.reasoning.isNotBlank() } == true
                    if (hasReasoning) onUpdateMessages(messages)
                    throw IllegalStateException(emptyReason)
                }
                onUpdateMessages(messages)
            }
        } finally {
            processingStatus.value = null
        }
    }

    private suspend fun <T> executeProviderRequestWithRetry(
        processingStatus: MutableStateFlow<String?>,
        enabled: Boolean,
        block: suspend () -> T,
    ): T {
        var retryCount = 0
        while (true) {
            try {
                return block()
            } catch (error: Throwable) {
                retryCount = awaitNetworkRetryOrThrow(
                    error = error,
                    retryCount = retryCount,
                    processingStatus = processingStatus,
                    enabled = enabled,
                )
            }
        }
    }

    private suspend fun awaitNetworkRetryOrThrow(
        error: Throwable,
        retryCount: Int,
        processingStatus: MutableStateFlow<String?>,
        enabled: Boolean,
    ): Int {
        // 用户主动停止生成时，底层连接也可能以 IOException("canceled") 收尾；
        // 先检查协程状态，且若异常本身即为 Canceled 也直接按取消抛出，确保取消绝不会被当作网络波动重新拉起。
        currentCoroutineContext().ensureActive()
        if (error is CancellationException) throw error
        if (error is IOException && error.message?.contains("cancel", ignoreCase = true) == true) {
            throw CancellationException("Network call canceled", error)
        }
        if (!enabled || error !is IOException || retryCount >= MAX_PROVIDER_NETWORK_RETRIES) {
            throw error
        }

        val nextRetryCount = retryCount + 1
        val retryDelay = INITIAL_PROVIDER_RETRY_DELAY_MS shl retryCount
        processingStatus.value = context.getString(
            R.string.chat_generation_network_retrying,
            getNetworkErrorMessage(error),
            nextRetryCount,
            MAX_PROVIDER_NETWORK_RETRIES,
        )
        Log.w(
            TAG,
            "Provider connection failed, retrying in ${retryDelay}ms " +
                    "($nextRetryCount/$MAX_PROVIDER_NETWORK_RETRIES)",
            error,
        )
        delay(retryDelay)
        return nextRetryCount
    }

    private fun getNetworkErrorMessage(error: IOException): String {
        val messageRes = when (error) {
            is UnknownHostException -> R.string.chat_generation_network_unknown_host
            is SocketTimeoutException -> R.string.chat_generation_network_timeout
            is ConnectException, is NoRouteToHostException -> R.string.chat_generation_network_unreachable
            else -> R.string.chat_generation_network_disconnected
        }
        return context.getString(messageRes)
    }

    private fun maybeTruncateToolOutput(
        toolCallId: String,
        output: List<UIMessagePart>,
        hasShellAccess: Boolean,
    ): List<UIMessagePart> {
        val textParts = output.filterIsInstance<UIMessagePart.Text>()
        val nonTextParts = output.filter { it !is UIMessagePart.Text }
        val totalChars = textParts.sumOf { it.text.length }

        if (totalChars <= MAX_TOOL_OUTPUT_CHARS || !hasShellAccess) return output

        Log.i(TAG, "maybeTruncateToolOutput: truncating tool $toolCallId output ($totalChars chars)")

        val fullText = textParts.joinToString("\n") { it.text }
        val preview = fullText.take(TOOL_OUTPUT_PREVIEW_CHARS)

        val fileName = "${toolCallId}.txt"
        val outputDir = File(context.filesDir, FileFolders.TOOL_OUTPUTS).apply { mkdirs() }
        File(outputDir, fileName).writeText(fullText)

        return listOf(
            UIMessagePart.Text(
                buildString {
                    appendLine("[Tool output truncated: $totalChars characters total]")
                    appendLine("Full output saved to: /tool_outputs/$fileName")
                    appendLine("Use shell to read: `cat /tool_outputs/$fileName`")
                    appendLine("Use shell to search: `grep \"pattern\" /tool_outputs/$fileName`")
                    appendLine()
                    append(preview)
                }
            )
        ) + nonTextParts
    }

}

/**
 * 工具调用签名：工具名 + 归一化后的参数 JSON。
 *
 * 归一化用解析后再序列化，抹平键顺序和空白差异；参数本身不是合法 JSON 时退回原始文本 trim。
 * 只用于"本轮内完全相同的调用"判定，不做语义近似，避免误伤用户明确要求重复执行的场景。
 */
/**
 * 会**改变世界状态**的工具名集合。
 *
 * 这些工具执行后，此前记录的「已执行调用」去重签名必须失效 —— 因为同样的参数
 * 在新状态下会得到不同结果（删了文件再 list、写完文件再 read、建完任务再 list）。
 *
 * 只读/纯计算类工具（*_list、*_read、search_web、web_fetch、calculator、
 * get_time_info、eval_javascript 等）**不在**此列，它们仍受去重保护，
 * 避免模型把同一个查询重复发几十遍打转。
 */
internal val STATEFUL_TOOL_NAMES: Set<String> = setOf(
    // 记忆
    "memory_write",
    "memory_append",
    "memory_str_replace",
    "memory_delete",
    // 工作区 / 文件
    "workspace_write_file",
    "workspace_edit_file",
    "workspace_shell",
    "file",
    "execute_command",
    "execute_python",
    // 任务
    "task_create",
    "task_mgmt",
    // 世界书 / 数据库
    "database_query",
    // 用户交互
    "ask_user",
    "clipboard_tool",
)

internal fun toolCallSignature(
    tool: UIMessagePart.Tool,
    json: Json,
): String {
    val normalizedInput = runCatching {
        canonicalJson(json.parseToJsonElement(tool.input.ifBlank { "{}" }))
    }.getOrDefault(tool.input.trim())
    return tool.toolName + "\u0000" + normalizedInput
}

/**
 * 规范化 JSON 文本：对象键递归排序、去掉多余空白。
 *
 * kotlinx.serialization 的 `JsonObject.toString()` 保留插入顺序，
 * 所以 `{"a":1,"b":2}` 和 `{"b":2,"a":1}` 序列化结果不同，不能直接拿来当调用签名。
 */
internal fun canonicalJson(element: kotlinx.serialization.json.JsonElement): String =
    when (element) {
        is kotlinx.serialization.json.JsonObject -> element.entries
            .sortedBy { it.key }
            .joinToString(separator = ",", prefix = "{", postfix = "}") { (k, v) ->
                kotlinx.serialization.json.JsonPrimitive(k).toString() + ":" + canonicalJson(v)
            }

        is kotlinx.serialization.json.JsonArray ->
            element.joinToString(separator = ",", prefix = "[", postfix = "]") { canonicalJson(it) }

        else -> element.toString()
    }

/**
 * 执行单个工具调用（提取逻辑以避免并行/串行分支重复）
 */
private suspend fun executeToolCall(
    tool: UIMessagePart.Tool,
    toolsInternal: List<Tool>,
    json: kotlinx.serialization.json.Json,
): UIMessagePart.Tool {
    return when (tool.approvalState) {
        is ToolApprovalState.Denied -> {
            val reason = (tool.approvalState as ToolApprovalState.Denied).reason
            tool.copy(
                output = listOf(
                    UIMessagePart.Text(
                        json.encodeToString(
                            buildJsonObject {
                                put(
                                    "error",
                                    JsonPrimitive("Tool execution denied by user. Reason: ${reason.ifBlank { "No reason provided" }}")
                                )
                            }
                        )
                    )
                )
            )
        }

        is ToolApprovalState.Answered -> {
            val answer = (tool.approvalState as ToolApprovalState.Answered).answer
            tool.copy(
                output = listOf(UIMessagePart.Text(answer))
            )
        }

        is ToolApprovalState.Pending -> tool

        else -> {
            val toolDef = toolsInternal.find { it.name == tool.toolName }
                ?: error("Tool ${tool.toolName} not found")
            val args = runCatching {
                json.parseToJsonElement(tool.input.ifBlank { "{}" })
            }.getOrElse {
                error("Invalid tool arguments JSON for ${tool.toolName}: ${it.message}")
            }
            Log.i(TAG, "generateText: executing tool ${toolDef.name} with args: $args")

            val result = toolDef.execute(args)

            // 空输出必须占位：isExecuted 靠 output.isNotEmpty() 判定，返回空列表会被当成
            // 「没执行过」而在下一步再执行一次（重复调用 + token 浪费的根因之一）。
            tool.copy(output = result.ifEmpty { listOf(UIMessagePart.Text(EMPTY_TOOL_OUTPUT)) })
        }
    }
}

/**
 * 将工具执行结果添加到列表中（处理成功和失败两种情况）
 */
private fun addToolResult(
    executedTools: ArrayList<UIMessagePart.Tool>,
    tool: UIMessagePart.Tool,
    result: Result<UIMessagePart.Tool>,
    json: kotlinx.serialization.json.Json,
) {
    result.onSuccess { executedTools.add(it) }
        .onFailure {
            // 取消必须向上传播，否则用户点“停止”会被误报为工具执行错误
            // （对齐官方 2.5.6 GenerationLoop.kt:273-276）
            // 例外：withTimeout 抛的 TimeoutCancellationException 属于工具超时失败，照常记录
            if (it is CancellationException && it !is TimeoutCancellationException) throw it
            it.printStackTrace()
            executedTools.add(
                tool.copy(
                    output = listOf(
                        UIMessagePart.Text(
                            json.encodeToString(
                                buildJsonObject {
                                    put(
                                        "error",
                                        JsonPrimitive(buildString {
                                            append("[${it.javaClass.name}] ${it.message}")
                                            append("\n${it.stackTraceToString()}")
                                        })
                                    )
                                }
                            )
                        )
                    )
                )
            )
        }
}

/**
 * ── s10: getUserContext ──
 * 对标 Claude Code context.ts → getUserContext() → prependUserContext()
 *
 * CC 源码 (context.ts):
 *   getUserContext = memoize(async (): Promise<{claudeMd, currentDate}> => {
 *     const claudeMd = getClaudeMds(filterInjectedMemoryFiles(await getMemoryFiles()))
 *     return { ...(claudeMd && { claudeMd }), currentDate: "Today's date is ..." }
 *   })
 *
 * CC 源码 (api.ts → prependUserContext):
 *   createUserMessage({
 *     content: `<system-reminder>\nAs you answer the user's questions, you can use the following context:\n${
 *       Object.entries(context).map(([key, value]) => `# ${key}\n${value}`).join('\n')
 *     }\n\nIMPORTANT: this context may or may not be relevant...\n</system-reminder>\n`,
 *     isMeta: true,
 *   })
 *
 * 记忆：整轮对话缓存（memoize），仅当记忆列表变化时重建
 */
private var _lastUserContextKey: String? = null
private var _lastUserContext: String? = null

private fun buildUserContext(
    memories: List<AssistantMemory>,
    assistant: Assistant,
    settings: Settings,
): String {
    val contextMap = linkedMapOf<String, String>()

    // [P0 修复 记忆全空] 旧记忆分支已删除。
    // 这里读的是 memoryentity（扁平旧表），迁移到 memory_file 后那张表永远是空的；
    // 真实记忆现在由 buildCachedSystemPrompt 用 buildMemoryPrompt(memoryFiles) 注入，
    // 两处都留会重复注入同一份内容。

    // 对标 CC getUserContext: currentDate
    contextMap["currentDate"] = "Today's date is ${java.time.LocalDate.now()}."

    if (contextMap.isEmpty()) return ""

    // Memoize: 当 contextMap 内容不变时复用
    val key = contextMap.entries.joinToString("|") { "${it.key}=${it.value}" }
    if (key == _lastUserContextKey && _lastUserContext != null) {
        return _lastUserContext!!
    }

    val result = buildString {
        appendLine("<system-reminder>")
        appendLine("As you answer the user's questions, you can use the following context:")
        contextMap.forEach { (key, value) ->
            appendLine("# $key")
            appendLine(value)
        }
        appendLine()
        appendLine("IMPORTANT: this context may or may not be relevant to your tasks. You should not respond to this context unless it is highly relevant to your task.")
        append("</system-reminder>")
    }

    _lastUserContextKey = key
    _lastUserContext = result
    return result
}

/**
 * name= 注入：发送给模型前把消息自带的名字写入内容（对齐官方 names_behavior.DEFAULT），
 * 让 AI 明确知道这条消息是谁说的；本地保存与 UI 保持原始文本不变。
 *
 * 官方规则（openai.js:581-605）：sendas/群聊等 assistant 消息拼 "名字: " 前缀；
 * SYSTEM 角色（narrator，/sys /sysgen）不拼 —— 官方 narrator 消息带独立 name 字段但不进 content，
 * 否则会泄漏 "System: " 污染提示词。
 */
/**
 * 合并相邻的无名称、无工具调用的 SYSTEM 消息（对齐官方 SillyTavern `squash_system_messages` 语义）。
 */
internal fun buildPresetMergedCustomBodies(
    assistantBodies: List<me.rerere.ai.provider.CustomBody>,
    preset: me.rerere.rikkahub.data.export.StActivePresetConfig,
): List<me.rerere.ai.provider.CustomBody> =
    buildPresetMergedCustomBodies(assistantBodies = assistantBodies, modelBodies = emptyList(), preset = preset)

internal fun buildPresetMergedCustomBodies(
    assistantBodies: List<me.rerere.ai.provider.CustomBody>,
    modelBodies: List<me.rerere.ai.provider.CustomBody>,
    preset: me.rerere.rikkahub.data.export.StActivePresetConfig,
): List<me.rerere.ai.provider.CustomBody> {
    val existingKeys = (assistantBodies.map { it.key } + modelBodies.map { it.key }).toSet()
    val presetBodies = mutableListOf<me.rerere.ai.provider.CustomBody>()
    fun putIfAbsent(key: String, value: kotlinx.serialization.json.JsonElement) {
        if (key !in existingKeys) {
            presetBodies += me.rerere.ai.provider.CustomBody(key = key, value = value)
        }
    }
    // [今晚 P2] `/stop-strings` 运行时覆写优先于预设。
    // StSlashRuntimeOverrides.stopStrings 为 null 时退回预设值（原行为不变）。
    val effectiveStopStrings = me.rerere.rikkahub.data.st.script.StSlashRuntimeOverrides.stopStrings
        ?: preset.customStoppingStrings
    if (effectiveStopStrings.isNotEmpty()) {
        putIfAbsent(
            "stop",
            kotlinx.serialization.json.JsonArray(
                effectiveStopStrings.map { kotlinx.serialization.json.JsonPrimitive(it) }
            ),
        )
    }
    if (preset.logitBias.isNotEmpty()) {
        putIfAbsent(
            "logit_bias",
            kotlinx.serialization.json.buildJsonObject {
                preset.logitBias.forEach { (k, v) -> put(k, kotlinx.serialization.json.JsonPrimitive(v)) }
            },
        )
    }
    if (preset.seed >= 0) {
        putIfAbsent("seed", kotlinx.serialization.json.JsonPrimitive(preset.seed))
    }
    preset.frequencyPenalty?.takeIf { it != 0f }?.let {
        putIfAbsent("frequency_penalty", kotlinx.serialization.json.JsonPrimitive(it))
    }
    preset.presencePenalty?.takeIf { it != 0f }?.let {
        putIfAbsent("presence_penalty", kotlinx.serialization.json.JsonPrimitive(it))
    }
    preset.repetitionPenalty?.takeIf { it != 1f }?.let {
        putIfAbsent("repetition_penalty", kotlinx.serialization.json.JsonPrimitive(it))
    }
    preset.topK?.takeIf { it > 0 }?.let {
        putIfAbsent("top_k", kotlinx.serialization.json.JsonPrimitive(it))
    }
    preset.minP?.takeIf { it > 0f }?.let {
        putIfAbsent("min_p", kotlinx.serialization.json.JsonPrimitive(it))
    }
    preset.topA?.takeIf { it > 0f }?.let {
        putIfAbsent("top_a", kotlinx.serialization.json.JsonPrimitive(it))
    }
    if (preset.cfgScale != 1.0f && preset.cfgScale > 0f) {
        putIfAbsent("guidance_scale", kotlinx.serialization.json.JsonPrimitive(preset.cfgScale))
    }
    if (preset.negativePrompt.isNotBlank()) {
        putIfAbsent("negative_prompt", kotlinx.serialization.json.JsonPrimitive(preset.negativePrompt))
    }
    return buildList {
        addAll(presetBodies)
        addAll(assistantBodies)
        addAll(modelBodies)
    }
}

/**
 * 应用 SillyTavern `prompt_post_processing` 消息合并与角色归一化策略：
 * - `merge` / `merge_tools`：合并相邻同角色（SYSTEM/USER/ASSISTANT）纯文本消息；
 * - `semi` / `semi_tools`：合并相邻 SYSTEM 消息；
 * - `strict` / `strict_tools` / `single`：除首条 SYSTEM 消息外，其余 SYSTEM 消息转为 USER，并合并相邻同角色消息。
 */
internal fun applyPromptPostProcessing(
    messages: List<UIMessage>,
    mode: String,
    separator: String = "\n\n",
): List<UIMessage> {
    val norm = mode.trim().lowercase()
    if (norm.isEmpty() || norm == "none" || messages.isEmpty()) return messages
    val sep = separator.ifEmpty { "\n\n" }

    fun inlineName(msg: UIMessage): UIMessage {
        val n = msg.name?.trim().orEmpty()
        if (n.isEmpty() || msg.getTools().isNotEmpty() || !msg.parts.all { it is UIMessagePart.Text }) return msg
        val text = msg.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        val prefixed = if (text.startsWith("$n:")) text else "$n: $text"
        return msg.copy(name = null, parts = listOf(UIMessagePart.Text(prefixed)))
    }

    fun mergeConsecutive(list: List<UIMessage>): List<UIMessage> {
        val merged = mutableListOf<UIMessage>()
        for (raw in list) {
            val msg = inlineName(raw)
            val prev = merged.lastOrNull()
            if (prev != null && prev.role == msg.role &&
                prev.getTools().isEmpty() && msg.getTools().isEmpty() &&
                prev.parts.all { it is UIMessagePart.Text } && msg.parts.all { it is UIMessagePart.Text }
            ) {
                val prevText = prev.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
                val curText = msg.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
                val combined = listOf(prevText, curText).filter { it.isNotBlank() }.joinToString(sep)
                val keepRealMsg = prev.isSynthetic && !msg.isSynthetic
                merged[merged.lastIndex] = if (keepRealMsg) {
                    msg.copy(parts = listOf(UIMessagePart.Text(combined)), isSynthetic = false)
                } else {
                    prev.copy(
                        parts = listOf(UIMessagePart.Text(combined)),
                        isSynthetic = prev.isSynthetic && msg.isSynthetic,
                    )
                }
            } else {
                merged.add(msg)
            }
        }
        return merged
    }

    // single: 对齐 ST prompt-converters.js:872-885，所有纯文本消息统一转为 USER 并合并为单条 USER 消息
    if (norm == "single") {
        val allAsUser = messages.map { msg ->
            val named = inlineName(msg)
            if (named.getTools().isEmpty() && named.parts.all { it is UIMessagePart.Text }) {
                named.copy(role = MessageRole.USER)
            } else {
                named
            }
        }
        return mergeConsecutive(allAsUser)
    }

    // semi / semi_tools: 先合并相邻 SYSTEM，非首条 SYSTEM 转 USER，再跑二轮合并相邻同角色
    if (norm == "semi" || norm == "semi_tools") {
        val squashed = squashAdjacentSystemMessages(messages, sep)
        val converted = squashed.mapIndexed { idx, msg ->
            if (idx > 0 && msg.role == MessageRole.SYSTEM && msg.getTools().isEmpty()) {
                msg.copy(role = MessageRole.USER)
            } else {
                msg
            }
        }
        return mergeConsecutive(converted)
    }

    // strict / strict_tools: 非首条 SYSTEM 转 USER + 合并相邻同角色 + 首条非 USER 时补占位 USER 消息
    if (norm == "strict" || norm == "strict_tools") {
        val converted = messages.mapIndexed { idx, msg ->
            if (idx > 0 && msg.role == MessageRole.SYSTEM && msg.getTools().isEmpty()) {
                msg.copy(role = MessageRole.USER)
            } else {
                msg
            }
        }
        val merged = mergeConsecutive(converted).toMutableList()
        val firstNonSystemIdx = merged.indexOfFirst { it.role != MessageRole.SYSTEM }
        if (firstNonSystemIdx >= 0 && merged[firstNonSystemIdx].role == MessageRole.ASSISTANT) {
            merged.add(firstNonSystemIdx, UIMessage.user("[Start a new Chat]"))
        }
        return merged
    }

    if (norm == "merge" || norm == "merge_tools") {
        return mergeConsecutive(messages)
    }
    return messages
}

internal fun squashAdjacentSystemMessages(
    messages: List<UIMessage>,
    separator: String = "\n\n",
): List<UIMessage> {
    if (messages.size <= 1) return messages
    val squashSep = separator.ifEmpty { "\n\n" }
    val squashed = mutableListOf<UIMessage>()
    for (msg in messages) {
        val prev = squashed.lastOrNull()
        if (prev != null && prev.role == MessageRole.SYSTEM && msg.role == MessageRole.SYSTEM &&
            prev.name.isNullOrBlank() && msg.name.isNullOrBlank() &&
            prev.getTools().isEmpty() && msg.getTools().isEmpty()
        ) {
            val prevText = prev.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
            val curText = msg.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
            val mergedText = listOf(prevText, curText).filter { it.isNotBlank() }.joinToString(squashSep)
            squashed[squashed.lastIndex] = prev.copy(parts = listOf(UIMessagePart.Text(mergedText)))
        } else {
            squashed.add(msg)
        }
    }
    return squashed
}

private fun List<UIMessage>.withMessageNames(namesBehavior: Int? = null): List<UIMessage> {
    // 对齐 ST 1.19.0 openai.js:595-612：0=NONE / 2=COMPLETION 不把名字拼进正文内容
    if (namesBehavior == 0 || namesBehavior == 2) return this
    return map { message ->
        if (message.role == MessageRole.SYSTEM) return@map message
        val name = message.name?.takeIf { it.isNotBlank() } ?: return@map message
        val textIndex = message.parts.indexOfFirst { it is UIMessagePart.Text }
        if (textIndex >= 0) {
            val part = message.parts[textIndex] as UIMessagePart.Text
            message.copy(
                parts = message.parts.toMutableList().also { list ->
                    list[textIndex] = part.copy(text = "$name: ${part.text}")
                }
            )
        } else {
            message.copy(parts = listOf(UIMessagePart.Text("$name: ")) + message.parts)
        }
    }
}


/**
 * 解析 jailbreak 槽位最终正文（对齐 SillyTavern：预设 jailbreak 为空时，若未禁止覆盖且角色卡自带 PHI，仍需入槽）。
 */
internal fun resolveJailbreakSlotContent(
    presetJb: String?,
    cardPhi: String?,
    forbidOverrides: Boolean,
    disabled: Boolean,
    hasEmbeddedPhiInLorebook: Boolean = false,
): String? {
    if (disabled) return null
    val presetTrimmed = presetJb?.trim().orEmpty()
    val phiTrimmed = cardPhi?.trim().orEmpty()
    val resolved = when {
        !forbidOverrides && phiTrimmed.isNotEmpty() -> {
            // 若角色书内已启用「历史后续指令」(AFTER_DIALOG)，由 PromptInjectionTransformer 负责展开与注入，避免双发 PHI
            if (hasEmbeddedPhiInLorebook) {
                ""
            } else if (phiTrimmed.contains("{{original}}", ignoreCase = true)) {
                phiTrimmed.replace(Regex("""\{\{\s*original\s*\}\}""", RegexOption.IGNORE_CASE), presetTrimmed)
            } else {
                phiTrimmed
            }
        }
        presetTrimmed.isNotEmpty() -> presetTrimmed
        else -> ""
    }
    return resolved.takeIf { it.isNotBlank() }
}

/**
 * 统一 12-Marker 提示词基座组装（消除默认顺序 vs 自定义顺序双轨分叉）。
 *
 * - 无论预设是否自定义顺序，均通过 [UnifiedPromptOrderEngine.assembleSlotsInOrder] 组装；
 * - 对普通非酒馆助手（无 tavernData、无激活 preset、无激活世界书），不注入任何世界书哨兵，严格保持原有消息顺序；
 * - 为 nsfw / enhanceDefinitions / jailbreak 附加 [UIMessageAnnotation.PresetSlot]，防止宏展开后下游重复注入。
 */
internal fun assemblePromptBaseMessages(
    assistant: Assistant,
    activePresetCfg: me.rerere.rikkahub.data.export.StActivePresetConfig,
    mainAndCard: List<UIMessage>,
    exampleMessages: List<UIMessage>,
    chatHistoryMessages: List<UIMessage>,
    conversationSystemPrompt: String? = null,
    activePersona: me.rerere.rikkahub.data.model.Persona? = null,
    hasEmbeddedPhiInLorebook: Boolean = false,
    hasActiveLorebooks: Boolean = false,
): List<UIMessage> {
    val mainOnly = mainAndCard.filter { msg ->
        msg.annotations.none { it is me.rerere.ai.ui.UIMessageAnnotation.CharacterCardData }
    }
    val useOfficialSplit = assistant.tavernData != null &&
        (assistant.contextTemplate.isBlank() ||
            assistant.contextTemplate.trim() == me.rerere.rikkahub.data.model.DEFAULT_CONTEXT_TEMPLATE)
    val conversationOverride =
        assistant.allowConversationSystemPrompt && !conversationSystemPrompt.isNullOrBlank()
    val shouldEmitWiSentinels = assistant.tavernData != null ||
        activePresetCfg.orderedMarkers.isNotEmpty() ||
        hasActiveLorebooks

    val slotMap = linkedMapOf<String, List<UIMessage>>(
        "main" to mainOnly,
        "dialogueExamples" to exampleMessages,
        "chatHistory" to chatHistoryMessages,
    )
    if (shouldEmitWiSentinels) {
        slotMap["worldInfoBefore"] = listOf(UIMessage.system(me.rerere.rikkahub.data.ai.transformers.MARKER_SENTINEL_WI_BEFORE))
        slotMap["worldInfoAfter"] = listOf(UIMessage.system(me.rerere.rikkahub.data.ai.transformers.MARKER_SENTINEL_WI_AFTER))
    }
    fun makePresetSlotMessage(role: MessageRole, text: String, identifier: String): UIMessage {
        val msg = when (role) {
            MessageRole.USER -> UIMessage.user(text)
            MessageRole.ASSISTANT -> UIMessage.assistant(text)
            else -> UIMessage.system(text)
        }
        return msg.copy(
            isSynthetic = true,
            annotations = listOf(me.rerere.ai.ui.UIMessageAnnotation.PresetSlot(identifier)),
        )
    }
    if (!activePresetCfg.nsfwIsAtDepth && "nsfw" !in activePresetCfg.disabledMarkers && !activePresetCfg.nsfwPromptContent.isNullOrBlank()) {
        slotMap["nsfw"] = listOf(makePresetSlotMessage(activePresetCfg.nsfwPromptRole, activePresetCfg.nsfwPromptContent, "nsfw"))
    }
    if (!activePresetCfg.enhanceDefinitionsIsAtDepth && "enhanceDefinitions" !in activePresetCfg.disabledMarkers && !activePresetCfg.enhanceDefinitionsContent.isNullOrBlank()) {
        slotMap["enhanceDefinitions"] = listOf(makePresetSlotMessage(activePresetCfg.enhanceDefinitionsRole, activePresetCfg.enhanceDefinitionsContent, "enhanceDefinitions"))
    }
    if (!activePresetCfg.jailbreakIsAtDepth) {
        resolveJailbreakSlotContent(
            presetJb = activePresetCfg.jailbreakPromptContent,
            cardPhi = assistant.tavernData?.postHistoryInstructions,
            forbidOverrides = activePresetCfg.forbidOverridesJailbreak,
            disabled = "jailbreak" in activePresetCfg.disabledMarkers,
            hasEmbeddedPhiInLorebook = hasEmbeddedPhiInLorebook,
        )?.let { resolvedJb ->
            slotMap["jailbreak"] = listOf(makePresetSlotMessage(activePresetCfg.jailbreakPromptRole, resolvedJb, "jailbreak"))
        }
    }
    if (useOfficialSplit && !conversationOverride) {
        for (cardSlot in listOf("charDescription", "charPersonality", "scenario")) {
            if (cardSlot !in activePresetCfg.disabledMarkers) {
                val slotMsgs = assistant.assembleCharacterCardMessages(
                    personalityFormat = activePresetCfg.personalityFormat,
                    scenarioFormat = activePresetCfg.scenarioFormat,
                    orderedMarkers = listOf(cardSlot),
                    disabledMarkers = setOf("charDescription", "charPersonality", "scenario") - cardSlot,
                )
                if (slotMsgs.isNotEmpty()) {
                    slotMap[cardSlot] = slotMsgs
                }
            }
        }
    } else {
        val cardOnly = mainAndCard.filter { msg ->
            msg.annotations.any { it is me.rerere.ai.ui.UIMessageAnnotation.CharacterCardData }
        }
        if (cardOnly.isNotEmpty()) {
            val cardKey = listOf("charDescription", "charPersonality", "scenario")
                .firstOrNull { it !in activePresetCfg.disabledMarkers }
                ?: "__charCardFallback"
            slotMap[cardKey] = cardOnly
        }
    }
    if ("personaDescription" !in activePresetCfg.disabledMarkers &&
        activePersona != null && activePersona.enabled && activePersona.description.isNotBlank() &&
        activePersona.position == me.rerere.rikkahub.data.model.PersonaInjectionPosition.IN_PROMPT &&
        (activePersona.lockedCharacterIds.isEmpty() || assistant.id in activePersona.lockedCharacterIds)
    ) {
        val template = assistant.contextTemplate.ifBlank { me.rerere.rikkahub.data.model.DEFAULT_CONTEXT_TEMPLATE }
        val embedded = assistant.tavernData != null && !useOfficialSplit && !conversationOverride &&
            template.contains("{{persona}}")
        if (!embedded) {
            slotMap["personaDescription"] = listOf(
                UIMessage.system("[User Persona]\n${activePersona.description}").copy(isSynthetic = true)
            )
        }
    }
    return me.rerere.rikkahub.data.st.preview.UnifiedPromptOrderEngine.assembleSlotsInOrder(
        orderedIdentifiers = activePresetCfg.orderedMarkers,
        disabledIdentifiers = activePresetCfg.disabledMarkers - setOf("chatHistory"),
        slotMessages = slotMap,
    )
}

internal data class RealUserMessageSnapshot(
    val entries: List<Pair<Uuid, String>>,
)

internal fun snapshotRealUserTexts(messages: List<UIMessage>): RealUserMessageSnapshot {
    val entries = ArrayList<Pair<Uuid, String>>()
    for (msg in messages) {
        if (msg.isSynthetic || msg.role != MessageRole.USER) continue
        if (msg.annotations.any {
                it is me.rerere.ai.ui.UIMessageAnnotation.ExampleMessage ||
                    it is me.rerere.ai.ui.UIMessageAnnotation.CharacterCardData
            }
        ) continue
        val text = msg.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
        if (text.isNotBlank()) {
            entries.add(msg.id to text)
        }
    }
    return RealUserMessageSnapshot(entries)
}

/**
 * 发送完整性守卫（纯函数，可直接 JVM 单测）：
 * - 对历史真实 USER 消息（非最新一条）被阶段清空为 blank 的情况：打印 `warn` 诊断日志，保留阶段结果（尊重预设合法精简规则）；
 * - 对**最新一条**非空真实 USER 消息被阶段清空或删除的情况：打印 `error` 诊断日志，并**自动恢复其非空正文/消息**，
 *   从根部杜绝用户刚发出的消息静默变成 0 字符或丢失。
 */
internal fun protectRealUserMessagesAfterStage(
    stage: String,
    preSnapshot: RealUserMessageSnapshot,
    postMessages: List<UIMessage>,
    onLog: (level: String, message: String) -> Unit = { _, _ -> },
): List<UIMessage> {
    if (preSnapshot.entries.isEmpty()) return postMessages
    val latestId = preSnapshot.entries.last().first
    val postIndexById = HashMap<Uuid, Int>(postMessages.size)
    postMessages.forEachIndexed { idx, msg -> postIndexById[msg.id] = idx }

    var mutable: MutableList<UIMessage>? = null
    for ((id, beforeText) in preSnapshot.entries) {
        val postIdx = postIndexById[id]
        if (postIdx == null) {
            if (id == latestId) {
                onLog(
                    "error",
                    "[send-guard][$stage] latest real USER message disappeared! id=$id beforeLen=${beforeText.length}; restoring message before trailing synthetic blocks",
                )
                val targetList = mutable ?: postMessages.toMutableList().also { mutable = it }
                val insertAt = targetList.indexOfLast { !it.isSynthetic && it.role != MessageRole.SYSTEM }
                    .let { if (it >= 0) it + 1 else targetList.size }
                targetList.add(insertAt, UIMessage.user(beforeText).copy(id = id))
            }
            continue
        }
        val postMsg = postMessages[postIdx]
        val afterText = postMsg.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
        if (afterText.isBlank()) {
            if (id == latestId) {
                onLog(
                    "error",
                    "[send-guard][$stage] latest real USER message was wiped to empty (beforeLen=${beforeText.length}); restoring original text to prevent 0-char send",
                )
                val nonTextParts = postMsg.parts.filterNot { it is UIMessagePart.Text }
                val restored = postMsg.copy(
                    parts = listOf(UIMessagePart.Text(beforeText)) + nonTextParts,
                )
                if (mutable == null) mutable = postMessages.toMutableList()
                mutable[postIdx] = restored
            } else {
                onLog(
                    "warn",
                    "[send-guard][$stage] historical real USER message wiped to empty: id=$id beforeLen=${beforeText.length}",
                )
            }
        }
    }
    return mutable ?: postMessages
}
