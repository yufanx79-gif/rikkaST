package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AuthorNotePosition
import me.rerere.rikkahub.data.model.InjectionPosition
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.extractContextForMatching
import me.rerere.rikkahub.data.model.parseWorldInfoDecorators
import me.rerere.rikkahub.data.model.applyWorldInfoDecoratorOverrides
import me.rerere.rikkahub.data.export.parseActiveStPresetConfig
import me.rerere.rikkahub.data.st.runtime.enabledPresetGroups
import me.rerere.rikkahub.data.model.WORLD_INFO_DECORATOR_ACTIVATE
import me.rerere.rikkahub.data.model.WORLD_INFO_DECORATOR_DONT_ACTIVATE
import me.rerere.rikkahub.data.st.regex.RegexPlacement
import me.rerere.rikkahub.data.st.runtime.TavernWorldInfoEvents
import me.rerere.rikkahub.data.st.runtime.TimedEffectRecord
import me.rerere.rikkahub.data.st.runtime.TavernRuntimeManager
import me.rerere.rikkahub.data.st.tokenizer.TokenizerMode
import me.rerere.rikkahub.data.st.tokenizer.countTokens
import me.rerere.rikkahub.data.st.tokenizer.estimateTokensHeuristic
import me.rerere.rikkahub.data.st.regex.RegexScript
import me.rerere.rikkahub.data.st.regex.RegexScriptEngine
import me.rerere.rikkahub.data.st.regex.mergeActiveRegexScripts
import me.rerere.rikkahub.data.st.regex.mergeRegexScripts
import me.rerere.rikkahub.data.model.isTriggered
import me.rerere.rikkahub.data.model.matchedKeyScore
import me.rerere.rikkahub.data.model.matchesAnyKey
import kotlin.uuid.Uuid
import kotlin.random.Random
import kotlin.math.roundToInt

/**
 * 提示词注入转换器
 *
 * 根据 Assistant 关联的 ModeInjection 和 Lorebook 进行提示词注入
 */
internal fun hasEmbeddedPhiInLorebooks(
    lorebooks: List<Lorebook>,
    effectiveLorebookIds: Set<Uuid>,
): Boolean = lorebooks.any { b ->
    b.enabled && effectiveLorebookIds.contains(b.id) && b.isCharacterBook &&
        b.entries.any { e -> e.enabled && e.position == InjectionPosition.AFTER_DIALOG && e.name == "历史后续指令" }
}

internal const val MARKER_SENTINEL_WI_BEFORE = "__RIKKA_MARKER_SLOT_WORLD_INFO_BEFORE__"
internal const val MARKER_SENTINEL_WI_AFTER = "__RIKKA_MARKER_SLOT_WORLD_INFO_AFTER__"

internal fun stripMarkerSentinels(messages: List<UIMessage>): List<UIMessage> =
    messages.filterNot {
        it.role == MessageRole.SYSTEM &&
            (it.toText() == MARKER_SENTINEL_WI_BEFORE || it.toText() == MARKER_SENTINEL_WI_AFTER)
    }

object PromptInjectionTransformer : InputMessageTransformer {

    // 粘性追踪：assistantId:conversationId → (injectionId → 剩余轮数，兼容读取与旧快照)
    private val stickyTracker = mutableMapOf<String, MutableMap<Uuid, Int>>()
    // 冷却追踪：assistantId:conversationId → (injectionId → 剩余冷却轮数，兼容读取与旧快照)
    private val cooldownTracker = mutableMapOf<String, MutableMap<Uuid, Int>>()
    // 消息高度区间追踪（对齐 ST WorldInfoTimedEffects: {start, end, protected}）
    private val stickyRecordsTracker = mutableMapOf<String, MutableMap<Uuid, TimedEffectRecord>>()
    private val cooldownRecordsTracker = mutableMapOf<String, MutableMap<Uuid, TimedEffectRecord>>()
    // 延迟覆盖追踪（供 /wi-set-timed-effect effect=delay 动态覆写）
    private val delayOverrides = mutableMapOf<String, MutableMap<Uuid, Int>>()
    // 并发锁与已从磁盘懒加载过的 scopeKey 集合
    private val timedEffectsLock = Any()
    private val loadedTimedScopes = mutableSetOf<String>()
    @Volatile
    private var timedEffectsStore: me.rerere.rikkahub.data.st.runtime.WorldInfoTimedEffectsStore? = null

    fun attachTimedEffectsStore(store: me.rerere.rikkahub.data.st.runtime.WorldInfoTimedEffectsStore?) {
        synchronized(timedEffectsLock) {
            timedEffectsStore = store
            loadedTimedScopes.clear()
        }
    }

    fun resetTimedEffectsMemoryForTest() {
        synchronized(timedEffectsLock) {
            stickyTracker.clear()
            cooldownTracker.clear()
            stickyRecordsTracker.clear()
            cooldownRecordsTracker.clear()
            delayOverrides.clear()
            loadedTimedScopes.clear()
        }
        activatedAutomationIds.clear()
    }

    /**
     * 一站式清理已删除会话的世界书内存追踪状态与磁盘持久化文件，避免内存泄漏与残留。
     */
    fun clearScope(scopeKey: String) {
        synchronized(timedEffectsLock) {
            stickyTracker.remove(scopeKey)
            cooldownTracker.remove(scopeKey)
            stickyRecordsTracker.remove(scopeKey)
            cooldownRecordsTracker.remove(scopeKey)
            delayOverrides.remove(scopeKey)
            loadedTimedScopes.remove(scopeKey)
        }
        activatedAutomationIds.remove(scopeKey)
        timedEffectsStore?.clear(scopeKey)
    }

    private fun ensureTimedEffectsLoaded(scopeKey: String) {
        val store = timedEffectsStore ?: return
        synchronized(timedEffectsLock) {
            if (scopeKey in loadedTimedScopes) return
            loadedTimedScopes.add(scopeKey)
            val full = store.loadFull(scopeKey)
            if (full.sticky.isNotEmpty()) stickyTracker.getOrPut(scopeKey) { mutableMapOf() }.putAll(full.sticky)
            if (full.cooldown.isNotEmpty()) cooldownTracker.getOrPut(scopeKey) { mutableMapOf() }.putAll(full.cooldown)
            if (full.delay.isNotEmpty()) delayOverrides.getOrPut(scopeKey) { mutableMapOf() }.putAll(full.delay)
            if (full.stickyRecords.isNotEmpty()) stickyRecordsTracker.getOrPut(scopeKey) { mutableMapOf() }.putAll(full.stickyRecords)
            if (full.cooldownRecords.isNotEmpty()) cooldownRecordsTracker.getOrPut(scopeKey) { mutableMapOf() }.putAll(full.cooldownRecords)
        }
    }

    private fun persistTimedEffects(scopeKey: String) {
        val store = timedEffectsStore ?: return
        val sSnap: Map<Uuid, Int>
        val cSnap: Map<Uuid, Int>
        val dSnap: Map<Uuid, Int>
        val sRecSnap: Map<Uuid, TimedEffectRecord>
        val cRecSnap: Map<Uuid, TimedEffectRecord>
        synchronized(timedEffectsLock) {
            sSnap = stickyTracker[scopeKey]?.toMap().orEmpty()
            cSnap = cooldownTracker[scopeKey]?.toMap().orEmpty()
            dSnap = delayOverrides[scopeKey]?.toMap().orEmpty()
            sRecSnap = stickyRecordsTracker[scopeKey]?.toMap().orEmpty()
            cRecSnap = cooldownRecordsTracker[scopeKey]?.toMap().orEmpty()
        }
        store.saveFull(
            scopeKey = scopeKey,
            sticky = sSnap,
            cooldown = cSnap,
            delay = dSnap,
            stickyRecords = sRecSnap,
            cooldownRecords = cRecSnap,
        )
    }
    // 最近一次扫描激活的 automationId 列表：assistantId:conversationId → List<String>
    private val activatedAutomationIds = java.util.concurrent.ConcurrentHashMap<String, List<String>>()

    /** 世界书向量语义激活开关（供 /vector-worldinfo-state 控制，默认开启） */
    @Volatile
    var vectorWorldInfoEnabled: Boolean = true

    /** 向量相似度激活阈值（供 /vector-threshold 控制，默认 0.35） */
    @Volatile
    var vectorThreshold: Double = 0.35

    /** 向量检索最大召回条目数（供 /vector-max-entries 控制，默认 5） */
    @Volatile
    var vectorMaxEntries: Int = 5

    fun getTimedEffect(scopeKey: String, entryId: Uuid, effect: String): Int {
        ensureTimedEffectsLoaded(scopeKey)
        return synchronized(timedEffectsLock) {
            when (effect.trim().lowercase()) {
                "sticky" -> stickyTracker[scopeKey]?.get(entryId)
                    ?: stickyRecordsTracker[scopeKey]?.get(entryId)?.let { (it.end - it.start).coerceAtLeast(1) }
                    ?: 0
                "cooldown" -> cooldownTracker[scopeKey]?.get(entryId)
                    ?: cooldownRecordsTracker[scopeKey]?.get(entryId)?.let { (it.end - it.start).coerceAtLeast(1) }
                    ?: 0
                "delay" -> delayOverrides[scopeKey]?.get(entryId) ?: 0
                else -> 0
            }
        }
    }

    fun setTimedEffect(scopeKey: String, entryId: Uuid, effect: String, value: Int) {
        ensureTimedEffectsLoaded(scopeKey)
        val v = value.coerceAtLeast(0)
        synchronized(timedEffectsLock) {
            when (effect.trim().lowercase()) {
                "sticky" -> {
                    val map = stickyTracker.getOrPut(scopeKey) { mutableMapOf() }
                    val recMap = stickyRecordsTracker.getOrPut(scopeKey) { mutableMapOf() }
                    if (v == 0) {
                        map.remove(entryId)
                        recMap.remove(entryId)
                    } else {
                        map[entryId] = v
                        recMap.remove(entryId) // 下次扫描按当前 chatLength 重新锚定
                    }
                }
                "cooldown" -> {
                    val map = cooldownTracker.getOrPut(scopeKey) { mutableMapOf() }
                    val recMap = cooldownRecordsTracker.getOrPut(scopeKey) { mutableMapOf() }
                    if (v == 0) {
                        map.remove(entryId)
                        recMap.remove(entryId)
                    } else {
                        map[entryId] = v
                        recMap.remove(entryId)
                    }
                }
                "delay" -> {
                    val map = delayOverrides.getOrPut(scopeKey) { mutableMapOf() }
                    if (v == 0) map.remove(entryId) else map[entryId] = v
                }
            }
        }
        persistTimedEffects(scopeKey)
    }

    fun findTimedEffectScopeKey(conversationId: String?): String {
        val suffix = ":${conversationId ?: "no-conversation"}"
        return synchronized(timedEffectsLock) {
            stickyRecordsTracker.keys.firstOrNull { it.endsWith(suffix) }
                ?: cooldownRecordsTracker.keys.firstOrNull { it.endsWith(suffix) }
                ?: stickyTracker.keys.firstOrNull { it.endsWith(suffix) }
                ?: cooldownTracker.keys.firstOrNull { it.endsWith(suffix) }
                ?: delayOverrides.keys.firstOrNull { it.endsWith(suffix) }
                ?: "default$suffix"
        }
    }

    fun recordActivatedAutomationIds(scopeKey: String, ids: List<String>) {
        activatedAutomationIds[scopeKey] = ids
    }

    fun getLastActivatedAutomationIds(scopeKey: String): List<String> =
        activatedAutomationIds[scopeKey].orEmpty()

    /**
     * 计算查询文本与世界书条目文本的二元/词袋余弦相似度（[0.0, 1.0]），严格防止除零。
     */
    internal fun computeVectorSimilarity(queryText: String, docText: String): Double {
        if (queryText.isBlank() || docText.isBlank()) return 0.0
        fun tokenize(s: String): Map<String, Int> {
            val lower = s.lowercase()
            val counts = HashMap<String, Int>()
            // 英文/数字词元
            Regex("[a-z0-9_]{2,}").findAll(lower).forEach { m ->
                val tok = m.value
                counts[tok] = (counts[tok] ?: 0) + 1
            }
            // CJK 字符与二元语法（bigrams）
            val cjk = lower.filter { it.code in 0x4E00..0x9FFF }
            for (i in cjk.indices) {
                val ch = cjk[i].toString()
                counts[ch] = (counts[ch] ?: 0) + 1
                if (i + 1 < cjk.length) {
                    val bg = cjk.substring(i, i + 2)
                    counts[bg] = (counts[bg] ?: 0) + 1
                }
            }
            return counts
        }
        val qVec = tokenize(queryText)
        val dVec = tokenize(docText)
        if (qVec.isEmpty() || dVec.isEmpty()) return 0.0
        var dot = 0.0
        var normQ = 0.0
        var normD = 0.0
        for ((k, qv) in qVec) {
            val qd = qv.toDouble()
            normQ += qd * qd
            val dv = dVec[k]
            if (dv != null) {
                dot += qd * dv.toDouble()
            }
        }
        for (dv in dVec.values) {
            val dd = dv.toDouble()
            normD += dd * dd
        }
        val denom = kotlin.math.sqrt(normQ) * kotlin.math.sqrt(normD)
        return if (denom <= 1e-12) 0.0 else (dot / denom).coerceIn(0.0, 1.0)
    }

    /**
     * [v248] 真实语义向量：embedding 结果缓存（文本 → 单位向量）。
     *
     * 世界书条目内容是静态的，同一批条目每轮都会被重新比较，缓存能省掉绝大部分
     * embedding 调用。用 LRU 限制在 512 条，避免长会话把内存吃光。
     */
    private val embeddingCache = object : LinkedHashMap<String, List<Float>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Float>>) =
            size > 512
    }

    /** 缓存是否命中过（用于统计/日志，不参与逻辑）。 */
    @Volatile
    var lastEmbeddingCacheHit: Boolean = false
        private set

    /**
     * [v248] 批量取 embedding（有缓存）。失败返回空 Map，调用方回退到词袋余弦。
     *
     * 为什么必须带超时：embedding 是网络请求，世界书注入在生成主链路上，
     * 一旦卡住就是「点发送没反应」。3 秒拿不到就放弃，用词袋兜底。
     */
    private suspend fun fetchEmbeddings(
        texts: List<String>,
        settings: Settings,
    ): Map<String, List<Float>> {
        if (texts.isEmpty()) return emptyMap()
        val result = HashMap<String, List<Float>>()
        val missing = mutableListOf<String>()
        for (t in texts) {
            val cached = synchronized(embeddingCache) { embeddingCache[t] }
            if (cached != null) result[t] = cached else missing += t
        }
        lastEmbeddingCacheHit = missing.isEmpty() && result.isNotEmpty()
        if (missing.isEmpty()) return result

        return try {
            kotlinx.coroutines.withTimeoutOrNull(3_000L) {
                val providerManager = org.koin.java.KoinJavaComponent.get<
                    me.rerere.ai.provider.ProviderManager>(
                    me.rerere.ai.provider.ProviderManager::class.java
                )
                val model = settings.findModelById(settings.embeddingModelId)
                    ?: settings.findModelById(settings.chatModelId)
                    ?: return@withTimeoutOrNull emptyMap<String, List<Float>>()
                val provider = model.findProvider(settings.providers)
                    ?: return@withTimeoutOrNull emptyMap<String, List<Float>>()
                val impl = providerManager.getProviderByType(provider)
                // 单批上限 32 条：部分后端对 batch size 有限制，超了会整批失败
                for (chunk in missing.chunked(32)) {
                    val resp = impl.generateEmbedding(
                        provider,
                        me.rerere.ai.provider.EmbeddingGenerationParams(
                            model = model,
                            input = chunk,
                        ),
                    )
                    resp.embeddings.forEachIndexed { i, vec ->
                        if (i < chunk.size) {
                            result[chunk[i]] = vec
                            synchronized(embeddingCache) { embeddingCache[chunk[i]] = vec }
                        }
                    }
                }
                result
            } ?: emptyMap()
        } catch (_e: Exception) {
            // 没配 embedding 模型 / 网络失败 / 模型不支持 —— 一律回退词袋，不打断生成
            emptyMap()
        }
    }

    /** 余弦相似度（Float 版，与词袋版数值语义一致）。 */
    private fun cosine(a: List<Float>, b: List<Float>): Double {
        if (a.size != b.size || a.isEmpty()) return 0.0
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in a.indices) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        val denom = kotlin.math.sqrt(na) * kotlin.math.sqrt(nb)
        return if (denom <= 1e-12) 0.0 else (dot / denom).coerceIn(0.0, 1.0)
    }

    /**
     * [v248] 语义相似度提供者：优先真 embedding，缺模型时回退词袋余弦。
     *
     * 为什么不是纯 embedding：ST 的 vectors 扩展要求用户配好 embedding 源
     * （OpenAI / Ollama / WebLLM 等），没配就整个扩展不工作。我们的产品决策是
     * 「没配也不能让世界书功能退化」，所以保留词袋作为兜底 —— 精度低但永远可用。
     */
    internal fun makeSemanticScorer(
        settings: Settings,
        embeddings: Map<String, List<Float>>,
    ): (String, String) -> Double {
        return { query, doc ->
            val qv = embeddings[query]
            val dv = embeddings[doc]
            if (qv != null && dv != null) {
                val sim = cosine(qv, dv)
                // embedding 失败/维度不一致时 cosine 返回 0，此时退回词袋更可靠
                if (sim > 0.0) sim else computeVectorSimilarity(query, doc)
            } else {
                computeVectorSimilarity(query, doc)
            }
        }
    }

    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        // 官方把 sticky/cooldown 存在 chat_metadata（按对话），这里也必须按对话隔离，
        // 避免 A 对话的粘性/冷却泄漏到同一助手的 B 对话
        val key = "${ctx.assistant.id}:${ctx.conversationId ?: "no-conversation"}"
        ensureTimedEffectsLoaded(key)
        val activeSticky: MutableMap<Uuid, Int>
        val cooldowns: MutableMap<Uuid, Int>
        val delayMap: Map<Uuid, Int>
        val stickyRecs: MutableMap<Uuid, TimedEffectRecord>
        val cooldownRecs: MutableMap<Uuid, TimedEffectRecord>
        synchronized(timedEffectsLock) {
            activeSticky = stickyTracker[key]?.toMutableMap() ?: mutableMapOf()
            cooldowns = cooldownTracker[key]?.toMutableMap() ?: mutableMapOf()
            delayMap = delayOverrides[key]?.toMap().orEmpty()
            stickyRecs = stickyRecordsTracker[key]?.toMutableMap() ?: mutableMapOf()
            cooldownRecs = cooldownRecordsTracker[key]?.toMutableMap() ?: mutableMapOf()
        }

        val activeGroups = enabledPresetGroups(ctx.assistant, ctx.settings, ctx.conversationModeInjectionIds)
        val activePresetConfig = parseActiveStPresetConfig(ctx.settings.tavernPresets, activeGroups)
        val activePersona = ctx.settings.personas
            .firstOrNull { p -> p.id == ctx.settings.activePersonaId && p.enabled }
        val effectiveUserName = activePersona?.name?.takeIf { it.isNotBlank() }
            ?: ctx.settings.displaySetting.userNickname.ifBlank { "User" }
        val userMsgCount = messages.count { it.role == MessageRole.USER }
        val anActiveThisTurn = ctx.settings.authorNoteEnabled &&
            ctx.settings.authorNote.isNotBlank() &&
            ctx.settings.authorNoteInterval > 0 &&
            userMsgCount > 0 &&
            (userMsgCount % ctx.settings.authorNoteInterval == 0)
        // 确保在「提示词管理」全局开启的提示词注入（promptInjections）与外置全局世界书（!isCharacterBook）
        // 以及助手级绑定在 allowConversationPromptInjection 开启时不会因会话级集合为空而被静默丢弃
        val allPromptInjectionIds = ctx.settings.promptInjections.map { it.id }.toSet()
        val enabledPromptInjectionIds = ctx.settings.promptInjections.filter { it.enabled }.map { it.id }.toSet()
        val baseAssistantModeIds = if (ctx.assistant.modeInjectionIds.intersect(allPromptInjectionIds).isEmpty() && enabledPromptInjectionIds.isNotEmpty()) {
            ctx.assistant.modeInjectionIds + enabledPromptInjectionIds
        } else {
            ctx.assistant.modeInjectionIds
        }
        val enabledGlobalLorebookIds = ctx.settings.lorebooks
            .filter { it.enabled && !it.isCharacterBook }
            .map { it.id }
            .toSet()
        val embeddedBookName = ctx.assistant.tavernData?.embeddedBook?.name?.trim().orEmpty()
        val matchedCharLorebookIds = if (embeddedBookName.isNotEmpty()) {
            ctx.settings.lorebooks
                .filter { it.enabled && it.name.trim().equals(embeddedBookName, ignoreCase = true) }
                .map { it.id }
                .toSet()
        } else emptySet()
        val baseAssistantLorebookIds = ctx.assistant.lorebookIds + enabledGlobalLorebookIds + matchedCharLorebookIds
        val runtimeAssistant = ctx.assistant.copy(
            modeInjectionIds = baseAssistantModeIds,
            lorebookIds = baseAssistantLorebookIds,
        )
        val runtimeConvModeIds = if (ctx.assistant.allowConversationPromptInjection) {
            baseAssistantModeIds + ctx.conversationModeInjectionIds
        } else {
            ctx.conversationModeInjectionIds
        }
        val runtimeConvLorebookIds = if (ctx.assistant.allowConversationPromptInjection) {
            baseAssistantLorebookIds + ctx.conversationLorebookIds
        } else {
            ctx.conversationLorebookIds
        }

        // [v248] 世界书向量激活：预先算好 query + 所有 vectorized 条目的 embedding。
        //
        // 为什么在 transform（suspend）里算、而不是在 transformMessages（纯函数）里算：
        //  - transformMessages 是同步纯函数，被 10+ 个单测直接调用，改成 suspend 会波及全部；
        //  - embedding 要走网络，必须在挂起上下文里做，且要有超时。
        // 做法：这里一次性算完，把「怎么算相似度」作为函数注入进去。
        val semanticScorer: ((String, String) -> Double)? = run {
            if (!vectorWorldInfoEnabled) return@run null
            val allVecEntries = ctx.settings.lorebooks.flatMap { it.entries }
            val vectorizedEntries = allVecEntries.filter { it.vectorized }
            // [v249] 诊断日志（debug 级）：确认世界书条目里的 vectorized 是否真的被读到
            runCatching {
                TavernRuntimeManager.appendLog(
                    "debug",
                    "[wi-vector-diag] books=" + ctx.settings.lorebooks.size +
                        " entries=" + allVecEntries.size + " vectorized=" + vectorizedEntries.size +
                        " enabled=" + vectorWorldInfoEnabled,
                )
            }
            if (vectorizedEntries.isEmpty()) return@run null

            // query 用与激活逻辑一致的上下文拼法：最近若干条消息
            val queryText = messages.asReversed()
                .take(4)
                .joinToString("\n") { m ->
                    m.parts.filterIsInstance<UIMessagePart.Text>().joinToString(" ") { it.text }
                }
            if (queryText.isBlank()) return@run null

            val docTexts = vectorizedEntries.map { entry ->
                (entry.keywords + entry.secondaryKeys + listOf(entry.name, entry.content))
                    .joinToString(" ")
            }.filter { it.isNotBlank() }

            val embeddings = fetchEmbeddings(listOf(queryText) + docTexts, ctx.settings)
            if (embeddings.isEmpty()) {
                // 没有可用 embedding 模型：返回 null → transformMessages 自动回退词袋余弦
                null
            } else {
                makeSemanticScorer(ctx.settings, embeddings)
            }
        }

        val settingsStoreForWi = runCatching {
            org.koin.java.KoinJavaComponent.getOrNull<me.rerere.rikkahub.data.datastore.SettingsStore>(
                me.rerere.rikkahub.data.datastore.SettingsStore::class.java
            )
        }.getOrNull()
        val wiMacroSubstitute: ((String) -> String)? = settingsStoreForWi?.let { store ->
            val vars = PlaceholderTransformer.createVars(store, ctx.settings)
            val placeholderCtx = PlaceholderCtx(
                context = ctx.context,
                settingsStore = store,
                settings = ctx.settings,
                model = ctx.model,
                assistant = runtimeAssistant,
                messages = messages,
                conversationId = ctx.conversationId,
                generationType = ctx.generationType,
                swipeMeta = ctx.swipeMeta,
                conversationModeInjectionIds = runtimeConvModeIds,
            )
            val preparedEnv by lazy {
                StMacroSupport.prepare(placeholderCtx, vars, DefaultPlaceholderProvider)
            }
            val substituteFn: (String) -> String = { text ->
                if (!text.contains("{{")) text else StMacroSupport.substitute(text, preparedEnv)
            }
            substituteFn
        }

        val result = transformMessages(
            messages = messages,
            assistant = runtimeAssistant,
            // [第6轮 D1 方案 A] 两通道并集：预设仓（modeInjections）+ 提示词注入（promptInjections），按 id 去重对齐 PREVIEW。
            modeInjections = (ctx.settings.modeInjections + ctx.settings.promptInjections).distinctBy { it.id },
            lorebooks = ctx.settings.lorebooks,
            regexScripts = mergeActiveRegexScripts(ctx.settings, runtimeAssistant, runtimeConvModeIds),
            wiFormat = activePresetConfig.wiFormat,
            forbidOverridesMain = activePresetConfig.forbidOverridesMain,
            forbidOverridesJailbreak = activePresetConfig.forbidOverridesJailbreak,
            maxContextTokens = activePresetConfig.maxContext ?: 0,
            userName = effectiveUserName,
            orderedMarkers = activePresetConfig.orderedMarkers,
            disabledMarkers = activePresetConfig.disabledMarkers,
            conversationModeInjectionIds = runtimeConvModeIds,
            conversationLorebookIds = runtimeConvLorebookIds,
            activeStickyEntries = activeSticky,
            cooldownEntries = cooldowns,
            delayOverrideEntries = delayMap,
            stickyRecords = stickyRecs,
            cooldownRecords = cooldownRecs,
            scopeKey = key,
            authorNotePosition = ctx.settings.authorNotePosition,
            authorNoteDepth = ctx.settings.authorNoteDepth,
            authorNote = if (anActiveThisTurn) ctx.settings.authorNote else "",
            authorNoteRole = ctx.settings.authorNoteRole,
            worldInfoBudget = ctx.settings.worldInfoBudget,
            worldInfoBudgetCap = ctx.settings.worldInfoBudgetCap,
            worldInfoMinActivations = ctx.settings.worldInfoMinActivations,
            worldInfoMinActivationsDepthMax = ctx.settings.worldInfoMinActivationsDepthMax,
            worldInfoRecursive = ctx.settings.worldInfoRecursive,
            worldInfoMaxRecursionSteps = ctx.settings.worldInfoMaxRecursionSteps,
            worldInfoDepth = ctx.settings.worldInfoDepth,
            worldInfoCharacterStrategy = ctx.settings.worldInfoCharacterStrategy,
            worldInfoOverflowAlert = ctx.settings.worldInfoOverflowAlert,
            worldInfoUseGroupScoring = ctx.settings.worldInfoUseGroupScoring,
            // [v240 W5] 真 tokenizer 模式（cl100k / o200k / off）；off 或词表缺失时回退启发式
            tokenizerMode = ctx.settings.tokenizerMode,
            generationType = ctx.generationType,
            onOverflow = { ctx.processingStatus?.value = "世界书预算已满，部分条目未注入" },
            personaDescription = ctx.settings.personas
                .firstOrNull { p -> p.id == ctx.settings.activePersonaId && p.enabled }
                ?.description ?: "",
            semanticScorer = semanticScorer,
            vectorMaxEntries = vectorMaxEntries,
            // 官方 outlet（position=7）汇聚结果发布给宏引擎（{{outlet::name}} 读取）
            outletSink = { outlets ->
                WorldInfoOutlets.publish(ctx.conversationId?.toString(), outlets)
            },
            // [v228 S5] 世界书事件出口：会话级守卫 + developerMode 显式同步（[event] 日志可见）
            worldInfoEventSink = { name, payload ->
                me.rerere.rikkahub.data.st.runtime.TavernRuntimeManager.fireConversationEvent(
                    conversationId = ctx.conversationId?.toString(),
                    name = name,
                    payloadJson = payload,
                    developerMode = ctx.settings.developerMode,
                )
            },
            macroSubstitute = wiMacroSubstitute,
        )

        synchronized(timedEffectsLock) {
            if (activeSticky.isEmpty()) stickyTracker.remove(key) else stickyTracker[key] = activeSticky
            if (cooldowns.isEmpty()) cooldownTracker.remove(key) else cooldownTracker[key] = cooldowns
            if (stickyRecs.isEmpty()) stickyRecordsTracker.remove(key) else stickyRecordsTracker[key] = stickyRecs
            if (cooldownRecs.isEmpty()) cooldownRecordsTracker.remove(key) else cooldownRecordsTracker[key] = cooldownRecs
        }
        persistTimedEffects(key)
        return result
    }
}

/**
 * 核心注入逻辑（可测试的纯函数）
 */
internal fun transformMessages(
    messages: List<UIMessage>,
    assistant: Assistant,
    modeInjections: List<PromptInjection.ModeInjection>,
    lorebooks: List<Lorebook>,
    conversationModeInjectionIds: Set<Uuid> = emptySet(),
    conversationLorebookIds: Set<Uuid> = emptySet(),
    activeStickyEntries: MutableMap<Uuid, Int> = mutableMapOf(),
    cooldownEntries: MutableMap<Uuid, Int> = mutableMapOf(),
    delayOverrideEntries: Map<Uuid, Int> = emptyMap(),
    stickyRecords: MutableMap<Uuid, TimedEffectRecord>? = null,
    cooldownRecords: MutableMap<Uuid, TimedEffectRecord>? = null,
    isDryRun: Boolean = false,
    scopeKey: String? = null,
    authorNotePosition: AuthorNotePosition = AuthorNotePosition.IN_CHAT,
    authorNoteDepth: Int = 4,
    worldInfoBudget: Int = 25,
    worldInfoBudgetCap: Int = 0,
    worldInfoMinActivations: Int = 0,
    worldInfoMinActivationsDepthMax: Int = 0,
    worldInfoRecursive: Boolean = false,
    worldInfoMaxRecursionSteps: Int = 0,
    worldInfoDepth: Int = 2,
    worldInfoCharacterStrategy: Int = 1,
    worldInfoOverflowAlert: Boolean = false,
    worldInfoUseGroupScoring: Boolean = false,
    generationType: me.rerere.rikkahub.data.model.GenerationType = me.rerere.rikkahub.data.model.GenerationType.NORMAL,
    personaDescription: String = "",
    /**
     * [v248] 语义相似度函数（query, doc → [0,1]）。
     *
     * 默认 null = 用词袋余弦（`computeVectorSimilarity`），保证纯函数测试与
     * 未配置 embedding 的场景行为完全不变。非 null 时由调用方注入真 embedding 版本。
     */
    semanticScorer: ((String, String) -> Double)? = null,
    /** [v249] 每轮向量激活最多召回几条（ST vector_max_entries）；<=0 = 不限制 */
    vectorMaxEntries: Int = 5,
    onOverflow: () -> Unit = {},
    regexScripts: List<RegexScript> = emptyList(),
    /**
     * 官方 outlet（position=7）汇聚结果回调：扫描结束后把 `outlet_name -> 内容(join "\n")`
     * 发布给宏引擎（`{{outlet::name}}`）。为空表表示本次未激活任何 outlet 条目。
     * 默认 null = 纯函数模式（测试不影响运行时状态）。
     */
    outletSink: ((Map<String, String>) -> Unit)? = null,
    /**
     * [v228 S5] 世界书事件出口（ST `WORLDINFO_ENTRIES_LOADED` / `WORLDINFO_SCAN_DONE`）。
     * null = 纯函数模式（单测不受影响）；运行时由 [PromptInjectionTransformer.transform] 注入。
     */
    worldInfoEventSink: ((String, String) -> Unit)? = null,
    /** [v240 W5] tokenizer 模式：cl100k / o200k / off（off 或词表缺失时回退启发式估算） */
    tokenizerMode: TokenizerMode = TokenizerMode.CL100K,
    wiFormat: String? = null,
    forbidOverridesMain: Boolean = false,
    forbidOverridesJailbreak: Boolean = false,
    maxContextTokens: Int = 0,
    userName: String = "User",
    orderedMarkers: List<String> = emptyList(),
    disabledMarkers: Set<String> = emptySet(),
    authorNote: String = "",
    authorNoteRole: MessageRole = MessageRole.SYSTEM,
    macroSubstitute: ((String) -> String)? = null,
): List<UIMessage> {
    // 收集所有需要注入的内容（timedEffects 的前置检查与后置落盘已统一收敛在 collectInjections 内部）
    val injections = collectInjections(
        wiFormat = wiFormat,
        forbidOverridesMain = forbidOverridesMain,
        forbidOverridesJailbreak = forbidOverridesJailbreak,
        maxContextTokens = maxContextTokens,
        userName = userName,
        disabledMarkers = disabledMarkers,
        messages = messages,
        assistant = assistant,
        modeInjections = modeInjections,
        lorebooks = lorebooks,
        conversationModeInjectionIds = conversationModeInjectionIds,
        regexScripts = regexScripts,
        conversationLorebookIds = conversationLorebookIds,
        activeStickyEntries = activeStickyEntries,
        cooldownEntries = cooldownEntries,
        delayOverrideEntries = delayOverrideEntries,
        stickyRecords = stickyRecords,
        cooldownRecords = cooldownRecords,
        isDryRun = isDryRun,
        scopeKey = scopeKey,
        semanticScorer = semanticScorer,
        vectorMaxEntries = vectorMaxEntries,
        worldInfoBudget = worldInfoBudget,
        worldInfoBudgetCap = worldInfoBudgetCap,
        worldInfoMinActivations = worldInfoMinActivations,
        worldInfoMinActivationsDepthMax = worldInfoMinActivationsDepthMax,
        worldInfoRecursive = worldInfoRecursive,
        worldInfoMaxRecursionSteps = worldInfoMaxRecursionSteps,
        worldInfoDepth = worldInfoDepth,
        worldInfoCharacterStrategy = worldInfoCharacterStrategy,
        worldInfoOverflowAlert = worldInfoOverflowAlert,
        worldInfoUseGroupScoring = worldInfoUseGroupScoring,
        tokenizerMode = tokenizerMode,
        generationType = generationType,
        personaDescription = personaDescription,
        onOverflow = onOverflow,
        worldInfoEventSink = worldInfoEventSink,
        macroSubstitute = macroSubstitute,
    )

    if (injections.isEmpty()) {
        // 本次未激活任何条目 → 清除旧 outlet 快照（官方 extension_prompts 每次扫描重建）
        outletSink?.invoke(emptyMap())
        return stripMarkerSentinels(messages)
    }

    // 按位置分组（严格满足传递性的全序比较器，杜绝混排触发 JVM TimSort 传递性异常）：
    // - 预览拖拽写入 explicitOrder 的条目排在第 0 桶，按 explicitOrder 升序（支持预设条目与独立规则跨组排序）；
    // - 未拖拽过的预设条目（presetGroup != null）与世界书条目归第 1 桶，按 priority 升序；
    // - 未拖拽过的独立规则（presetGroup == null）归第 2 桶，按 priority 降序（高权重在前）。
    val sortedInjections = injections.sortedWith(PROMPT_INJECTION_ORDER_COMPARATOR)
    val byPosition = sortedInjections.groupBy { it.position }

    // 官方 outlet（position=7，world-info.js:5203,5254）：在 order 降序遍历中 push 汇聚（高 order 在前），
    // 发布给 {{outlet::name}} 宏（对齐 world-info.js setExtensionPrompt(CUSTOM_WI_OUTLET)）
    val outletValues = LinkedHashMap<String, MutableList<String>>()
    for (injection in injections.filterIsInstance<PromptInjection.RegexInjection>()
        .filter { it.position == InjectionPosition.OUTLET }
        .sortedByDescending { it.priority }
    ) {
        val name = injection.outletName.trim()
        if (name.isEmpty() || injection.content.isEmpty()) continue
        outletValues.getOrPut(name) { mutableListOf() }.add(injection.content)
    }
    outletSink?.invoke(outletValues.mapValues { (_, contents) -> contents.joinToString("\n") })

    // 应用注入
    return applyInjections(
        messages = messages,
        byPosition = byPosition,
        authorNotePosition = authorNotePosition,
        authorNoteDepth = authorNoteDepth,
        authorNote = authorNote,
        authorNoteRole = authorNoteRole,
        orderedMarkers = orderedMarkers,
        wiFormat = wiFormat,
    )
}

/**
 * 收集需要注入的内容
 */
internal fun collectInjections(
    messages: List<UIMessage>,
    assistant: Assistant,
    modeInjections: List<PromptInjection.ModeInjection>,
    lorebooks: List<Lorebook>,
    conversationModeInjectionIds: Set<Uuid> = emptySet(),
    conversationLorebookIds: Set<Uuid> = emptySet(),
    activeStickyEntries: MutableMap<Uuid, Int> = mutableMapOf(),
    cooldownEntries: MutableMap<Uuid, Int> = mutableMapOf(),
    delayOverrideEntries: Map<Uuid, Int> = emptyMap(),
    stickyRecords: MutableMap<Uuid, TimedEffectRecord>? = null,
    cooldownRecords: MutableMap<Uuid, TimedEffectRecord>? = null,
    isDryRun: Boolean = false,
    scopeKey: String? = null,
    worldInfoBudget: Int = 25,
    worldInfoBudgetCap: Int = 0,
    worldInfoMinActivations: Int = 0,
    worldInfoMinActivationsDepthMax: Int = 0,
    worldInfoRecursive: Boolean = false,
    worldInfoMaxRecursionSteps: Int = 0,
    worldInfoDepth: Int = 2,
    worldInfoCharacterStrategy: Int = 1,
    worldInfoOverflowAlert: Boolean = false,
    worldInfoUseGroupScoring: Boolean = false,
    generationType: me.rerere.rikkahub.data.model.GenerationType = me.rerere.rikkahub.data.model.GenerationType.NORMAL,
    personaDescription: String = "",
    /**
     * [v248] 语义相似度函数（query, doc → [0,1]）。null = 词袋余弦（旧行为）。
     */
    semanticScorer: ((String, String) -> Double)? = null,
    /**
     * [v249] 每轮向量激活最多召回几条（对应 ST vectors 扩展的 vector_max_entries）。
     *
     * 修复前的行为：只按阈值逐条放行，没有数量上限。一张卡若有 200 个 vectorized 条目、
     * 而本轮 query 与其中 50 个都过阈值，50 条全被激活，只剩世界书 token 预算兜底，
     * /vector-max-entries 5 设了完全不生效。
     *
     * 0 或负数 = 不限制（保持旧行为，供调试/兼容）。
     */
    vectorMaxEntries: Int = 5,
    onOverflow: () -> Unit = {},
    regexScripts: List<RegexScript> = emptyList(),
    /**
     * [v228 S5] 世界书事件出口（ST `WORLDINFO_ENTRIES_LOADED` / `WORLDINFO_SCAN_DONE`）。
     * null = 纯函数模式（单测不受影响）；运行时由 [PromptInjectionTransformer.transform] 注入。
     */
    worldInfoEventSink: ((String, String) -> Unit)? = null,
    /** [v240 W5] tokenizer 模式：cl100k / o200k / off（off 或词表缺失时回退启发式估算） */
    tokenizerMode: TokenizerMode = TokenizerMode.CL100K,
    wiFormat: String? = null,
    forbidOverridesMain: Boolean = false,
    forbidOverridesJailbreak: Boolean = false,
    maxContextTokens: Int = 0,
    userName: String = "User",
    disabledMarkers: Set<String> = emptySet(),
    macroSubstitute: ((String) -> String)? = null,
): List<PromptInjection> {
    val injections = mutableListOf<PromptInjection>()
    val effectiveModeInjectionIds = if (assistant.allowConversationPromptInjection) {
        conversationModeInjectionIds
    } else {
        assistant.modeInjectionIds
    }
    val effectiveLorebookIds = if (assistant.allowConversationPromptInjection) {
        conversationLorebookIds
    } else {
        assistant.lorebookIds
    }

    val cardSysPrompt = assistant.tavernData?.systemPrompt?.trim().orEmpty()
    val cardPhi = assistant.tavernData?.postHistoryInstructions?.trim().orEmpty()
    val firstSysMsgText = messages.firstOrNull { it.role == MessageRole.SYSTEM }?.toText().orEmpty()
    val hasEmbeddedPhiInLorebook = hasEmbeddedPhiInLorebooks(lorebooks, effectiveLorebookIds)
    var presetJailbreakBaseContent: String? = null

    // 1. 获取关联的 ModeInjection（同时按 generationType 过滤 injection_trigger，并处理 main / jailbreak 的 forbid_overrides 与 {{original}}）
    modeInjections
        .filter {
            it.enabled &&
                effectiveModeInjectionIds.contains(it.id) &&
                (it.triggers.isEmpty() || generationType.value in it.triggers)
        }
        .mapNotNull { inj ->
            val pGroup = inj.presetGroup
            if (!pGroup.isNullOrBlank()) {
                val mainId = Uuid.parse(java.util.UUID.nameUUIDFromBytes("$pGroup::main".toByteArray(Charsets.UTF_8)).toString())
                val jbId = Uuid.parse(java.util.UUID.nameUUIDFromBytes("$pGroup::jailbreak".toByteArray(Charsets.UTF_8)).toString())
                val nsfwId = Uuid.parse(java.util.UUID.nameUUIDFromBytes("$pGroup::nsfw".toByteArray(Charsets.UTF_8)).toString())
                val enhanceId = Uuid.parse(java.util.UUID.nameUUIDFromBytes("$pGroup::enhanceDefinitions".toByteArray(Charsets.UTF_8)).toString())
                if (inj.id == enhanceId) {
                    if ("enhanceDefinitions" in disabledMarkers) return@mapNotNull null
                    if (messages.any { m ->
                            m.annotations.any { a -> a is UIMessageAnnotation.PresetSlot && a.identifier == "enhanceDefinitions" } ||
                                (m.role == MessageRole.SYSTEM && m.toText().trim() == inj.content.trim())
                        }
                    ) {
                        return@mapNotNull null
                    }
                    return@mapNotNull inj
                }
                if (inj.id == nsfwId) {
                    if ("nsfw" in disabledMarkers) return@mapNotNull null
                    if (messages.any { m ->
                            m.annotations.any { a -> a is UIMessageAnnotation.PresetSlot && a.identifier == "nsfw" } ||
                                (m.role == MessageRole.SYSTEM && m.toText().trim() == inj.content.trim())
                        }
                    ) {
                        return@mapNotNull null
                    }
                    return@mapNotNull inj
                }
                if (inj.id == mainId) {
                    if ("main" in disabledMarkers) return@mapNotNull null
                    if (messages.any { m -> m.annotations.any { a -> a is UIMessageAnnotation.PresetSlot && a.identifier == "main" } }) {
                        return@mapNotNull null
                    }
                    val effectiveForbidMain = forbidOverridesMain || inj.forbidOverrides
                    if (effectiveForbidMain) {
                        if (firstSysMsgText.isNotEmpty() && firstSysMsgText.contains(inj.content)) {
                            return@mapNotNull null
                        }
                        return@mapNotNull inj
                    }
                    if (cardSysPrompt.isNotEmpty()) {
                        val resolvedMain = if (cardSysPrompt.contains("{{original}}", ignoreCase = true)) {
                            cardSysPrompt.replace(Regex("\\{\\{\\s*original\\s*\\}\\}", RegexOption.IGNORE_CASE), inj.content)
                        } else {
                            cardSysPrompt
                        }
                        if (firstSysMsgText.isNotEmpty() && firstSysMsgText.contains(resolvedMain)) {
                            return@mapNotNull null
                        }
                        return@mapNotNull inj.copy(content = resolvedMain)
                    }
                    if (firstSysMsgText.isNotEmpty() && firstSysMsgText.contains(inj.content)) {
                        return@mapNotNull null
                    }
                }
                if (inj.id == jbId) {
                    if ("jailbreak" in disabledMarkers) return@mapNotNull null
                    if (messages.any { m ->
                            m.annotations.any { a -> a is UIMessageAnnotation.PresetSlot && a.identifier == "jailbreak" } ||
                                (m.role == MessageRole.SYSTEM && m.toText().trim() == inj.content.trim())
                        }
                    ) {
                        return@mapNotNull null
                    }
                    if (presetJailbreakBaseContent == null || inj.id == jbId) {
                        presetJailbreakBaseContent = inj.content
                    }
                    val effectiveForbidJb = forbidOverridesJailbreak || inj.forbidOverrides
                    if (!effectiveForbidJb && cardPhi.isNotEmpty()) {
                        return@mapNotNull if (hasEmbeddedPhiInLorebook) {
                            null
                        } else {
                            val resolvedJb = if (cardPhi.contains("{{original}}", ignoreCase = true)) {
                                cardPhi.replace(Regex("\\{\\{\\s*original\\s*\\}\\}", RegexOption.IGNORE_CASE), inj.content)
                            } else {
                                cardPhi
                            }
                            if (messages.any { it.role == MessageRole.SYSTEM && it.toText().trim() == resolvedJb.trim() }) {
                                null
                            } else {
                                inj.copy(content = resolvedJb)
                            }
                        }
                    }
                }
            }
            inj
        }
        .forEach { injections.add(it) }

    // 2. 获取关联的 Lorebook 中被触发的 RegexInjection。
    //    官方模型（world-info.js checkWorldInfo）：角色卡内嵌书在导入时转成独立外置书并绑定，
    //    注入只读外置绑定；解绑后不再注入。所有选中书的条目合并成一个列表统一扫描（全局设置）
    val enabledLorebooks = lorebooks.filter {
        it.enabled && effectiveLorebookIds.contains(it.id)
    }
    if (enabledLorebooks.isNotEmpty()) {
        // 提取上下文用于匹配（只取真实聊天消息 + 显式标记参与扫描的 JSR scan-only 注入）
        val realMessages = messages.filter { it.isRealChatMessageForSt() }
        // sticky/cooldown/delay/maxDepth count strictly real chat turns, never synthetic scan markers
        val nonSystemMessages = realMessages
        val scanOnlyMarkers = messages.filter { msg ->
            msg.isSynthetic && msg.parts.filterIsInstance<UIMessagePart.Text>()
                .any { it.text.startsWith(JSR_INJECT_SCAN_MARKER) }
        }

        // 官方 getSortedEntries（world-info.js:4515-4525）：条目拼装后先 parseDecorators 剥壳，
        // @@activate / @@dont_activate 存进 entry.decorators，content 换成剥壳后的文本，再按策略排序、
        // 参与关键词扫描。剥离只作用在「扫描副本」上：存储里的 content 原样保留 → 导入/导出仍然无损。
        val decoratorsByEntryId = mutableMapOf<Uuid, List<String>>()
        val sortedEntries = enabledLorebooks
            .flatMap { book ->
                book.entries.mapNotNull { entry ->
                    // 若预设 jailbreak 声明 forbid_overrides = true，抑制角色卡内嵌的 post_history_instructions 覆盖条目；
                    // 若 forbid_overrides = false 且条目包含 {{original}}，展开为预设 jailbreak 内容
                    if (book.isCharacterBook &&
                        entry.position == InjectionPosition.AFTER_DIALOG && entry.name == "历史后续指令"
                    ) {
                        val anyPresetForbidsJb = forbidOverridesJailbreak || modeInjections.any { m ->
                            m.enabled && effectiveModeInjectionIds.contains(m.id) && m.forbidOverrides && !m.presetGroup.isNullOrBlank() &&
                                (m.id == Uuid.parse(java.util.UUID.nameUUIDFromBytes("${m.presetGroup}::jailbreak".toByteArray(Charsets.UTF_8)).toString()) ||
                                    m.id == Uuid.parse(java.util.UUID.nameUUIDFromBytes("${m.presetGroup}::nsfw".toByteArray(Charsets.UTF_8)).toString()))
                        }
                        if (anyPresetForbidsJb) {
                            return@mapNotNull null
                        }
                        if (entry.content.contains("{{original}}", ignoreCase = true)) {
                            val expandedPhi = entry.content.replace(
                                Regex("\\{\\{\\s*original\\s*\\}\\}", RegexOption.IGNORE_CASE),
                                presetJailbreakBaseContent.orEmpty(),
                            )
                            return@mapNotNull book to entry.copy(content = expandedPhi)
                        }
                    }
                    val parsed = parseWorldInfoDecorators(entry.content)
                    // 官方无条件用 parseDecorators 的结果替换 content：
                    // 即使装饰器列表为空，未知 @@ 行 / @@@ 转义行也可能被剥掉；并应用扩展装饰器属性覆盖。
                    if (parsed.decorators.isEmpty() && parsed.content == entry.content) {
                        book to entry
                    } else {
                        decoratorsByEntryId[entry.id] = parsed.decorators
                        book to entry.copy(content = parsed.content).applyWorldInfoDecoratorOverrides(parsed.decorators)
                    }
                }
            }
            .let { pairs ->
                when (worldInfoCharacterStrategy) {
                    // 0 = evenly：全局与角色卡条目混排（官方 [...globalLore, ...characterLore].sort(sortFn)）
                    0 -> pairs.sortedWith(compareByDescending { it.second.priority })
                    // 1 = character_first：角色卡条目在前
                    1 -> pairs.sortedWith(
                        compareByDescending<Pair<Lorebook, PromptInjection.RegexInjection>> { it.first.isCharacterBook }
                            .thenByDescending { it.second.priority }
                    )
                    // 2 = global_first：全局条目在前
                    else -> pairs.sortedWith(
                        compareBy<Pair<Lorebook, PromptInjection.RegexInjection>> { it.first.isCharacterBook }
                            .thenByDescending { it.second.priority }
                    )
                }
            }

        // 仅对本次世界书扫描实际可能读取的尾部窗口消息执行正则预处理，避免长对话（200K+ 字符）
        // 对永不会被 extractContextForMatching 读取的历史楼层重复跑全量正则导致 15~22s 卡顿。
        val maxScanDepthNeeded = computeMaxWorldInfoScanDepth(
            entries = sortedEntries.map { it.second },
            totalRealMessages = realMessages.size,
            worldInfoDepth = worldInfoDepth,
            worldInfoMinActivations = worldInfoMinActivations,
            worldInfoMinActivationsDepthMax = worldInfoMinActivationsDepthMax,
        )

        // 官方 world-info.js：关键词扫描前先对真实聊天消息执行正则（isMarkdown=false, isPrompt=true），避免合成注入偏移 regexDepth
        val regexedReal = if (regexScripts.isEmpty() || maxScanDepthNeeded <= 0) {
            realMessages
        } else {
            val cName = assistant.tavernData?.nickname?.takeIf { it.isNotBlank() } ?: assistant.name
            val uName = userName.ifBlank { "User" }
            val wiScanSub: (String) -> String = { s ->
                val basic = s.replace("{{char}}", cName, ignoreCase = true)
                    .replace("{{user}}", uName, ignoreCase = true)
                macroSubstitute?.invoke(basic) ?: basic
            }
            realMessages.mapIndexed { index, message ->
                val regexDepth = realMessages.size - 1 - index
                if (regexDepth >= maxScanDepthNeeded) {
                    return@mapIndexed message
                }
                message.copy(
                    parts = message.parts.map { part ->
                        if (part is UIMessagePart.Text) {
                            part.copy(
                                text = RegexScriptEngine.getRegexedString(
                                    rawString = part.text,
                                    scripts = regexScripts,
                                    placement = if (message.role == MessageRole.USER) RegexPlacement.USER_INPUT else RegexPlacement.AI_OUTPUT,
                                    isPrompt = true,
                                    depth = regexDepth,
                                    substitute = wiScanSub,
                                )
                            )
                        } else {
                            part
                        }
                    }
                )
            }
        }
        val scanMessages = if (scanOnlyMarkers.isEmpty()) regexedReal else regexedReal + scanOnlyMarkers
        // 官方 failedProbabilityChecks：本次扫描中概率未通过的条目，后续递归/补扫不再重新掷
        val failedProbabilityIds = mutableSetOf<Uuid>()
        // 官方 match_* 开关：按条目决定哪些角色卡字段纳入扫描（默认只扫聊天）
        val tav = assistant.tavernData
        fun buildCharScanContext(entry: PromptInjection.RegexInjection): String = buildString {
            if (tav != null) {
                if (entry.matchCharacterDescription && tav.description.isNotBlank()) appendLine(tav.description)
                if (entry.matchCharacterPersonality && tav.personality.isNotBlank()) appendLine(tav.personality)
                if (entry.matchScenario && tav.scenario.isNotBlank()) appendLine(tav.scenario)
                if (entry.matchCreatorNotes && tav.creatorNotes.isNotBlank()) appendLine(tav.creatorNotes)
                if (entry.matchCharacterDepthPrompt && tav.depthPrompt.isNotBlank()) appendLine(tav.depthPrompt)
            }
            if (entry.matchPersonaDescription && personaDescription.isNotBlank()) appendLine(personaDescription)
        }.trim()

        // [v228 S5] ST WORLDINFO_ENTRIES_LOADED（world-info.js:4604，events.js:97）：
        //   全部世界书**加载完成、关键词扫描开始之前**，载荷 {globalLore, characterLore, chatLore, personaLore}。
        //   本地无 chat 级 / persona 级世界书（chatLore / personaLore 恒空数组，而不是编条目）。
        worldInfoEventSink?.invoke(
            TavernWorldInfoEvents.EVENT_ENTRIES_LOADED,
            TavernWorldInfoEvents.entriesLoadedPayload(
                globalLore = enabledLorebooks.filter { !it.isCharacterBook }.flatMap { it.entries },
                characterLore = enabledLorebooks.filter { it.isCharacterBook }.flatMap { it.entries },
            ),
        )
        // [v228 S5] sortedEntries 的 ST 形状 JSON 只构造一次（循环里每轮 SCAN_DONE 复用，避免大世界书重复序列化）。
        // ⚠️ 只有真的有人订阅（sink != null）才构造：没人订阅时纯函数路径零开销，
        //    也让 JVM 单测（WorldInfoOutletTest 等）不依赖 JSON 构造。
        val sortedEntriesJson = if (worldInfoEventSink != null) {
            TavernWorldInfoEvents.sortedEntriesJson(sortedEntries)
        } else {
            null
        }

        // 宏替换函数提前构造：同时用于关键词匹配前 substituteParams 与扫描后 WORLD_INFO 正则替换
        val charName = assistant.tavernData?.nickname?.takeIf { it.isNotBlank() } ?: assistant.name
        val resolvedUserName = userName.ifBlank { "User" }
        val wiMacroSub: (String) -> String = { s ->
            if (!s.contains("{{")) {
                s
            } else {
                val basic = s.replace("{{char}}", charName, ignoreCase = true)
                    .replace("{{user}}", resolvedUserName, ignoreCase = true)
                macroSubstitute?.invoke(basic) ?: basic
            }
        }

        // 记录每条目的所属世界书名与 sortedEntries 中的策略位次（保留 worldInfoCharacterStrategy 顺序）
        val worldByEntryId = HashMap<Uuid, String>(sortedEntries.size)
        val sortedEntriesIndex = HashMap<Uuid, Int>(sortedEntries.size)
        val allEntriesById = HashMap<Uuid, PromptInjection.RegexInjection>(sortedEntries.size)
        sortedEntries.forEachIndexed { idx, (book, entry) ->
            worldByEntryId[entry.id] = book.name
            sortedEntriesIndex[entry.id] = idx
            allEntriesById[entry.id] = entry
        }

        // 对齐上游 WorldInfoTimedEffects.checkTimedEffects()（world-info.js:619-688）：
        // 扫描前先基于当前 chatLength = nonSystemMessages.size 评估本轮生效的 sticky / cooldown，
        // 删楼/回滚（chatLength <= start && !protected）自动撤销，sticky 到期无缝转入 protected cooldown。
        val chatLength = nonSystemMessages.size
        val activeStickyIds = mutableSetOf<Uuid>()
        val activeCooldownIds = mutableSetOf<Uuid>()
        val priorLegacyStickyIds: Set<Uuid>
        val priorLegacyCooldownIds: Set<Uuid>
        if (stickyRecords != null && cooldownRecords != null) {
            priorLegacyStickyIds = emptySet()
            priorLegacyCooldownIds = emptySet()
            checkTimedEffectRecords(
                chatLength = chatLength,
                allEntriesById = allEntriesById,
                stickyRecords = stickyRecords,
                cooldownRecords = cooldownRecords,
                legacySticky = activeStickyEntries,
                legacyCooldown = cooldownEntries,
                isDryRun = isDryRun,
                outActiveStickyIds = activeStickyIds,
                outActiveCooldownIds = activeCooldownIds,
            )
        } else {
            priorLegacyStickyIds = activeStickyEntries.filterValues { it > 0 }.keys.toSet()
            priorLegacyCooldownIds = cooldownEntries.filterValues { it > 0 }.keys.toSet()
            activeStickyIds.addAll(priorLegacyStickyIds)
            activeCooldownIds.addAll(priorLegacyCooldownIds)
        }

        // 官方 checkWorldInfo 单循环共享状态：
        // allActivatedEntries（Map，key=world.uid 去重）、递归缓冲、failedProbabilityChecks、skew、预算
        val activatedEntries = mutableListOf<PromptInjection.RegexInjection>()
        val knownIds = mutableSetOf<Uuid>()
        var recursionContext = ""
        var allActivatedBudgetTokens = 0
        var skew = 0
        var overflowed = false
        var count = 0
        // 官方 scan_state：INITIAL / RECURSION / MIN_ACTIVATIONS（官方 world_info_scan_type 枚举）
        var scanState = 0 // 0=INITIAL 1=RECURSION 2=MIN_ACTIVATIONS
        // 官方 availableRecursionDelayLevels（world-info.js:4754-4759）：
        // 全部条目的 delay_until_recursion 去重升序，并在循环开始前预加载第 1 级（避免首轮递归空转）
        val availableLevels = sortedEntries
            .map { it.second.delayUntilRecursion }
            .filter { it > 0 }
            .distinct()
            .sorted()
            .toMutableList()
        var currentLevel = if (availableLevels.isNotEmpty()) availableLevels.removeAt(0) else 0
        // 官方预算（world-info.js）：budget = round(world_info_budget% × maxContext / 100) || 1；cap > 0 时封顶。
        // maxContext 必须取模型/预设上下文窗口上限（默认 16384），绝不能用当前聊天消息实时 token 数作为分母（否则新对话只有几十 token 会导致正常世界书条目全部被判溢出丢弃）。
        val effectiveMaxContext = when {
            maxContextTokens > 0 -> maxContextTokens
            assistant.maxTokens != null && assistant.maxTokens > 0 -> maxOf(assistant.maxTokens * 4, 16384)
            else -> 16384
        }
        val budget = ((worldInfoBudget * effectiveMaxContext) / 100.0).roundToInt().coerceAtLeast(1)
            .let { if (worldInfoBudgetCap > 0 && it > worldInfoBudgetCap) worldInfoBudgetCap else it }

        // 官方 while (scanState)：INITIAL → (RECURSION / MIN_ACTIVATIONS / 层级开放) 循环
        // 上游 world-info.js:4767, 6241：min_activations 开启时与 max_recursion_steps 互斥；同时设置安全硬上限防异常死循环。
        val effectiveMaxSteps = when {
            worldInfoMinActivations > 0 -> MAX_WORLD_INFO_SCAN_DEPTH + 64
            worldInfoMaxRecursionSteps > 0 -> worldInfoMaxRecursionSteps
            else -> MAX_WORLD_INFO_SCAN_DEPTH + 64
        }
        while (count < effectiveMaxSteps) {
            count++
            val isRecursion = scanState == 1
            val newlyTriggered = mutableListOf<PromptInjection.RegexInjection>()
            // 触发时的关键词匹配分（酒馆 use_group_scoring 用）
            val triggeredScores = mutableMapOf<Uuid, Int>()
            // [v249] 本轮向量命中候选（条目 to 相似度）。逐条放行时无法比较哪几条更像，
            // 必须攒齐后统一按相似度取前 N 条（vector_max_entries 语义）。
            val vectorHits = mutableListOf<Pair<PromptInjection.RegexInjection, Double>>()

            for ((_, entry) in sortedEntries) {
                // 官方：已激活条目和概率失败过的条目直接跳过
                if (knownIds.contains(entry.id) || failedProbabilityIds.contains(entry.id)) continue

                // 官方：disable 条目跳过（在 triggers 过滤之前；官方 disable 字段导入后映射为 enabled）
                if (!entry.enabled) continue

                // 官方 checkWorldInfo characterFilter：按角色名或标签黑白名单过滤
                if (!entry.matchesCharacterFilter(assistant)) continue

                // 生成类型过滤（酒馆 triggers）
                if (entry.triggers.isNotEmpty() && generationType.value !in entry.triggers) continue

                // 官方：delay 中的条目跳过（在 cooldown 之前，无豁免；支持 /wi-set-timed-effect effect=delay 动态覆写）
                val effectiveDelay = delayOverrideEntries[entry.id] ?: entry.delay
                if (effectiveDelay > 0 && nonSystemMessages.size < effectiveDelay) continue

                val isSticky = entry.id in activeStickyIds
                val isCooldown = entry.id in activeCooldownIds

                // 冷却中的条目跳过（官方 isCooldown && !isSticky：粘性豁免）
                if (isCooldown && !isSticky) continue

                // 官方：非递归扫描跳过所有 delay_until_recursion 条目（粘性豁免）
                if (entry.delayUntilRecursion > 0 && !isRecursion && !isSticky) {
                    continue
                }

                // 官方：递归扫描只放行层级 <= 当前开放层级的条目（粘性豁免）
                if (isRecursion && entry.delayUntilRecursion > currentLevel && !isSticky) {
                    continue
                }

                // 官方：exclude_recursion 条目在递归扫描中被跳过（官方还要求全局递归开关开启；
                // 全局递归关时 delay_until_recursion 层级开放也走 RECURSION 状态，但官方不视其为递归，不排除）
                if (isRecursion && worldInfoRecursive && entry.excludeRecursion && !isSticky) continue

                // 官方 world-info.js:4875-4884：装饰器判定在关键词扫描之前、constant/sticky 之前。
                // @@activate → 无条件激活（仍走后续分组/概率/预算检查）；@@dont_activate → 直接跳过。
                val decorators = decoratorsByEntryId[entry.id].orEmpty()
                if (decorators.contains(WORLD_INFO_DECORATOR_ACTIVATE)) {
                    newlyTriggered.add(entry)
                    continue
                }
                if (decorators.contains(WORLD_INFO_DECORATOR_DONT_ACTIVATE)) {
                    continue
                }

                // 官方 WorldInfoBuffer.get：条目 scanDepth 优先，否则全局深度 + skew，并截断至 MAX_SCAN_DEPTH(1000)
                val depth = (entry.scanDepth ?: (worldInfoDepth + skew)).coerceIn(0, MAX_WORLD_INFO_SCAN_DEPTH)
                val chatContext = extractContextForMatching(scanMessages, depth, 0)
                // 官方 match_*：只把该条目开启的角色卡字段纳入扫描
                val entryCharScan = buildCharScanContext(entry)
                val context = buildString {
                    if (entryCharScan.isNotEmpty()) {
                        append(entryCharScan)
                        appendLine()
                    }
                    // 官方 buffer.get：递归缓冲拼入除 MIN_ACTIVATIONS 外的所有扫描
                    if (scanState != 2 && recursionContext.isNotEmpty()) {
                        append(recursionContext)
                        appendLine()
                    }
                    append(chatContext)
                }

                // CCv3 @@exclude_keys：只要扫描上下文命中任一排除词（含 constantActive 常驻条目，仅 @@activate 除外），本轮立即跳过
                if (entry.excludeKeys.isNotEmpty() &&
                    entry.matchesAnyKey(entry.excludeKeys, context, substituteKey = wiMacroSub)
                ) {
                    continue
                }

                // 官方：constant / 激活中 sticky 条目直接加入（constant 在前，sticky 在后）
                if (entry.constantActive || isSticky) {
                    newlyTriggered.add(entry)
                    continue
                }

                if (entry.isTriggered(context, rollProbability = false, substituteKey = wiMacroSub)) {
                    newlyTriggered.add(entry)
                    triggeredScores[entry.id] = entry.matchedKeyScore(context, substituteKey = wiMacroSub)
                } else if (entry.vectorized && PromptInjectionTransformer.vectorWorldInfoEnabled) {
                    // [v249] 诊断：确认向量分支真的被进入（真机验证用，后续可降级）
                    if (vectorHits.isEmpty()) {
                        runCatching {
                            TavernRuntimeManager.appendLog(
                                "debug",
                                "[wi-vector-probe] first vectorized entry reached: " + entry.name +
                                    " scorer=" + (semanticScorer != null) + " threshold=" + PromptInjectionTransformer.vectorThreshold,
                            )
                        }
                    }
                    val docText = (entry.keywords + entry.secondaryKeys + listOf(entry.name, entry.content)).joinToString(" ")
                    // [v248] 有 embedding 用真语义相似度，没有则回退词袋余弦（行为与旧版一致）
                    val sim = (semanticScorer ?: { q: String, d: String ->
                        PromptInjectionTransformer.computeVectorSimilarity(q, d)
                    })(context, docText)
                    if (sim >= PromptInjectionTransformer.vectorThreshold) {
                        // [v249] 不立即放行：先攒候选，循环结束后按相似度取前 N 条
                        vectorHits.add(entry to sim)
                    }
                }
            }

            // [v249] 向量激活数量上限（ST vectors 扩展 vector_max_entries 语义）：
            // 相似度降序取前 N 条。此前没有上限，vectorized 条目多时全部被激活，
            // /vector-max-entries 设置完全不生效，只剩 token 预算兜底。
            if (vectorHits.isNotEmpty()) {
                val picked = if (vectorMaxEntries > 0) {
                    vectorHits.sortedByDescending { it.second }.take(vectorMaxEntries)
                } else {
                    vectorHits.sortedByDescending { it.second }
                }
                // [v249] 真机诊断：证明上限真的截断了（出现即代表行为生效，不是仅仅不报错）
                runCatching {
                    TavernRuntimeManager.appendLog(
                        "info",
                        "[wi-vector] candidates=" + vectorHits.size + " cap=" + vectorMaxEntries +
                            " picked=" + picked.size + " entries=" + picked.joinToString(",") { it.first.name },
                    )
                }
                for ((vecEntry, vecSim) in picked) {
                    newlyTriggered.add(vecEntry)
                    triggeredScores[vecEntry.id] = (vecSim * 100.0).roundToInt().coerceAtLeast(1)
                }
            }

            // 官方：先按 sticky 优先 + sortedEntries 位次排序（保留 worldInfoCharacterStrategy 顺序），再执行 Inclusion Groups 筛选
            val orderedTriggered = newlyTriggered.sortedWith(
                compareByDescending<PromptInjection.RegexInjection> { it.id in activeStickyIds }
                    .thenBy { sortedEntriesIndex[it.id] ?: Int.MAX_VALUE }
            )
            val found = selectGroupWinners(
                newlyTriggered = orderedTriggered,
                triggeredScores = triggeredScores,
                activeStickyIds = activeStickyIds,
                alreadyActivated = activatedEntries,
                globalUseGroupScoring = worldInfoUseGroupScoring,
            )
            val accepted = mutableListOf<PromptInjection.RegexInjection>()
            var pendingIgnoreBudget = found.count { it.ignoreBudget }
            var newContentTokens = 0
            for (entry in found) {
                pendingIgnoreBudget -= if (entry.ignoreBudget) 1 else 0
                // 官方：预算溢出后非 ignoreBudget 条目不再注入（后面还有 ignoreBudget 则跳过，否则停止）
                if (overflowed && !entry.ignoreBudget) {
                    if (pendingIgnoreBudget > 0) continue else break
                }
                // 官方 verifyProbability：useProbability 且 <100 才掷；sticky 免掷；失败记入 failedProbabilityChecks
                if (entry.useProbability && entry.probability < 100 && entry.id !in activeStickyIds) {
                    if (Random.nextInt(100) >= entry.probability) {
                        failedProbabilityIds.add(entry.id)
                        continue
                    }
                }
                if (!entry.ignoreBudget) {
                    val entryTokens = countTokens(entry.content, tokenizerMode)
                    // 跨轮预算累计：使用所有已激活非 ignoreBudget 条目 token 总和（含 preventRecursion 条目），避免跨轮漏算；
                    // 溢出被跳过的条目不再累加 newContentTokens。
                    if (allActivatedBudgetTokens + newContentTokens + entryTokens >= budget) {
                        overflowed = true
                        if (worldInfoOverflowAlert) onOverflow()
                        continue
                    }
                    newContentTokens += entryTokens
                }
                accepted.add(entry)
            }
            allActivatedBudgetTokens += newContentTokens

            val newOnes = accepted.filter { it.id !in knownIds }
            newOnes.forEach { knownIds.add(it.id) }
            activatedEntries.addAll(newOnes)

            // 官方 successfulNewEntriesForRecursion：prevent_recursion 条目的内容不进递归缓冲，逐轮累积
            val newRecursionText = newOnes
                .filter { !it.preventRecursion }
                .joinToString("\n") { it.content }
            if (newRecursionText.isNotBlank()) {
                recursionContext = listOf(recursionContext, newRecursionText)
                    .filter { it.isNotBlank() }
                    .joinToString("\n")
            }

            // 官方状态机：
            // 1. 本轮有成功新条目（不含 prevent_recursion）且未溢出 → 递归扫描
            var nextScanState = -1 // -1 = 无下一步（停止）
            if (worldInfoRecursive && !overflowed && newRecursionText.isNotBlank()) {
                nextScanState = 1
            }
            // 2. min_activations 扫描中且有递归缓冲 → 先递归一次（官方 buffer.hasRecurse() 分支）
            if (nextScanState == -1 && worldInfoRecursive && !overflowed &&
                scanState == 2 && recursionContext.isNotBlank()
            ) {
                nextScanState = 1
            }
            // 3. min_activations 未满足 → 扫描深度 +1 重扫（官方 buffer.advanceScan），
            //    严格以「下一步深度」对照 min_activations_depth_max / MAX_SCAN_DEPTH(1000) / 消息总数，杜绝越界 +1 与空转
            val minNotSatisfied = worldInfoMinActivations > 0 && activatedEntries.size < worldInfoMinActivations
            val nextDepth = worldInfoDepth + skew + 1
            val maxAllowedDepth = if (worldInfoMinActivationsDepthMax > 0) {
                minOf(worldInfoMinActivationsDepthMax, MAX_WORLD_INFO_SCAN_DEPTH)
            } else {
                MAX_WORLD_INFO_SCAN_DEPTH
            }
            val overMaxDepth = nextDepth > maxAllowedDepth || nextDepth > nonSystemMessages.size
            if (nextScanState == -1 && !overflowed && minNotSatisfied && !overMaxDepth) {
                nextScanState = 2
                skew++
            }
            // 4. 还有未开放的 delay_until_recursion 层级 → 开放下一级继续扫描
            if (nextScanState == -1 && availableLevels.isNotEmpty()) {
                nextScanState = 1
                currentLevel = availableLevels.removeAt(0)
            }
            // [v228 S5] ST WORLDINFO_SCAN_DONE（world-info.js:5149-5175，events.js:98）：
            //   官方注释「after each scan loop」——**每轮扫描结束后发一次**（含最后一轮）。
            //   new.all = 组选后、概率检查前的候选列表（found）；new.successful = 最终通过本轮的条目（newOnes）。
            if (sortedEntriesJson != null) worldInfoEventSink?.invoke(
                TavernWorldInfoEvents.EVENT_SCAN_DONE,
                TavernWorldInfoEvents.scanDonePayload(
                    loopCount = count,
                    currentState = scanState,
                    nextState = nextScanState,
                    newAll = found,
                    newSuccessful = newOnes,
                    activatedEntries = activatedEntries,
                    activatedText = activatedEntries.joinToString("\n") { it.content },
                    sortedEntriesJson = sortedEntriesJson,
                    recursionLevel = currentLevel,
                    availableLevels = availableLevels.toList(),
                    budget = budget,
                    overflowed = overflowed,
                    stickyEffects = activeStickyEntries,
                    cooldownEffects = cooldownEntries,
                    delayEffects = delayOverrideEntries,
                ),
            )
            if (nextScanState == -1) break
            scanState = nextScanState
        }

        // [取证] 世界书激活结果落日志。
        runCatching {
            val summary = activatedEntries.joinToString(", ") { entry ->
                "${entry.name}[${entry.position.name.lowercase()}/${entry.content.length}ch]"
            }
            TavernRuntimeManager.appendLog(
                "info",
                "[worldinfo] activated=${activatedEntries.size} budget=$budget " +
                    "entries=[${summary.take(600)}]",
            )
        }
        if (!isDryRun) {
            val autoIds = activatedEntries.mapNotNull { it.automationId.trim().takeIf { id -> id.isNotEmpty() } }.distinct()
            PromptInjectionTransformer.recordActivatedAutomationIds(scopeKey ?: "${assistant.id}:default", autoIds)
        }

        val wiPromptScripts = regexScripts.filter {
            !it.disabled && it.promptOnly && RegexPlacement.WORLD_INFO in it.placement
        }
        val wiRegexStartNs = System.nanoTime()
        var slowestEntryName = ""
        var slowestEntryMs = 0L
        val finalActivatedForEvent = mutableListOf<PromptInjection.RegexInjection>()
        for (entry in activatedEntries) {
            if ("worldInfoBefore" in disabledMarkers && entry.position == InjectionPosition.BEFORE_CHARACTER) {
                continue
            }
            if ("worldInfoAfter" in disabledMarkers && entry.position == InjectionPosition.AFTER_CHARACTER) {
                continue
            }
            val regexedContent = if (wiPromptScripts.isNotEmpty() && entry.content.isNotEmpty()) {
                val t0 = System.nanoTime()
                val out = RegexScriptEngine.getRegexedString(
                    rawString = entry.content,
                    scripts = wiPromptScripts,
                    placement = RegexPlacement.WORLD_INFO,
                    isMarkdown = false,
                    isPrompt = true,
                    depth = if (entry.position == InjectionPosition.AT_DEPTH) entry.injectDepth else null,
                    substitute = wiMacroSub,
                )
                val dtMs = (System.nanoTime() - t0) / 1_000_000L
                if (dtMs > slowestEntryMs) {
                    slowestEntryMs = dtMs
                    slowestEntryName = entry.name
                }
                out
            } else {
                entry.content
            }
            val formattedContent = regexedContent
            val formattedEntry = if (formattedContent != entry.content) {
                entry.copy(content = formattedContent)
            } else {
                entry
            }
            // 对齐上游 world-info.js:5207-5210：经 WORLD_INFO 正则或本身为空的条目不向 prompt 注入空消息，
            // 但仍保留在 activatedEntries / WORLD_INFO_ACTIVATED 供 timedEffects 与 WI Tracer 追踪。
            if (formattedContent.isNotEmpty()) {
                injections.add(formattedEntry)
            }
            finalActivatedForEvent.add(formattedEntry)
        }
        val wiRegexMs = (System.nanoTime() - wiRegexStartNs) / 1_000_000L

        // 对齐上游 world-info.js:5274 `timedEffects.setTimedEffects(allActivatedEntries)`：
        // dry run 绝不修改 timedEffects 状态。
        if (!isDryRun) {
            if (stickyRecords != null && cooldownRecords != null) {
                applyActivatedTimedEffectRecords(
                    chatLength = chatLength,
                    activatedEntries = activatedEntries,
                    stickyRecords = stickyRecords,
                    cooldownRecords = cooldownRecords,
                    legacySticky = activeStickyEntries,
                    legacyCooldown = cooldownEntries,
                )
            } else {
                // 兼容旧 Map 模式：先推进本轮前已存在的 sticky/cooldown，再登记本轮新激活的条目（避免当轮刚激活就被扣 1）
                val newlyEnteredCooldownFromSticky = tickLegacySticky(
                    activeStickyEntries = activeStickyEntries,
                    cooldownTracker = cooldownEntries,
                    priorStickyIds = priorLegacyStickyIds,
                    entriesById = allEntriesById,
                )
                tickLegacyCooldowns(
                    cooldownEntries = cooldownEntries,
                    priorCooldownIds = priorLegacyCooldownIds - newlyEnteredCooldownFromSticky,
                )
                for (entry in activatedEntries) {
                    handleStickyCooldown(entry, activeStickyEntries, cooldownEntries)
                }
            }
        }

        // 对齐上游 world-info.js:900-903 `WORLD_INFO_ACTIVATED`：
        // 仅在非 dry-run 且有激活条目时广播，供 JS-Slash-Runner WI Tracer 与 LittleWhiteBox 消费。
        var wiEventMs = 0L
        if (!isDryRun && finalActivatedForEvent.isNotEmpty()) {
            val evStartNs = System.nanoTime()
            worldInfoEventSink?.invoke(
                TavernWorldInfoEvents.EVENT_WORLD_INFO_ACTIVATED,
                TavernWorldInfoEvents.activatedPayload(
                    entries = finalActivatedForEvent,
                    worldByEntryId = worldByEntryId,
                ),
            )
            wiEventMs = (System.nanoTime() - evStartNs) / 1_000_000L
        }
        if (wiRegexMs + wiEventMs >= 200L) {
            TavernRuntimeManager.appendLog(
                "warn",
                "[worldinfo] slow post-process regexMs=$wiRegexMs eventMs=$wiEventMs " +
                    "entries=${activatedEntries.size} wiScripts=${wiPromptScripts.size} " +
                    "allScripts=${regexScripts.size} slowest=$slowestEntryName(${slowestEntryMs}ms)",
            )
        }
    }

    return injections
}

/**
 * 官方 filterByInclusionGroups 的本地实现：
 * 1. 同组内有粘性条目 → 只保留粘性条目（官方 filterGroupsByTimedEffects）
 * 2. 本次运行已有同组条目被激活 → 整组跳过（官方 allActivatedEntries 检查）
 * 3. group_override 条目 → 取优先级（order）最高的
 * 4. use_group_scoring 生效 → 移除分数低于组内最高分的条目（官方仅移除非最高分，未开启评分的条目保留）
 * 5. 剩余条目按 group_weight 加权随机选 1 条
 *
 * 分组跨全部 Lorebook（官方 global/character/chat/persona 世界书共同参与分组）。
 */
private const val MAX_WORLD_INFO_SCAN_DEPTH = 1000

internal fun computeMaxWorldInfoScanDepth(
    entries: List<PromptInjection.RegexInjection>,
    totalRealMessages: Int,
    worldInfoDepth: Int,
    worldInfoMinActivations: Int,
    worldInfoMinActivationsDepthMax: Int,
): Int {
    if (totalRealMessages <= 0) return 0
    val enabled = entries.filter { it.enabled }
    if (enabled.isEmpty()) return 0
    if (worldInfoMinActivations > 0) {
        val cap = if (worldInfoMinActivationsDepthMax > 0) {
            minOf(worldInfoMinActivationsDepthMax, MAX_WORLD_INFO_SCAN_DEPTH)
        } else {
            MAX_WORLD_INFO_SCAN_DEPTH
        }
        return minOf(cap, totalRealMessages)
    }
    val scanningEntries = enabled.filter { !it.constantActive || it.excludeKeys.isNotEmpty() }
    if (scanningEntries.isEmpty()) return 0
    val maxEntryDepth = scanningEntries.maxOf { (it.scanDepth ?: worldInfoDepth).coerceIn(0, MAX_WORLD_INFO_SCAN_DEPTH) }
    return minOf(maxEntryDepth, totalRealMessages)
}

private fun extractGroupLabels(entry: PromptInjection.RegexInjection): List<String> = buildList {
    entry.group.split(",").map { it.trim() }.filter { it.isNotEmpty() }.let { addAll(it) }
    entry.inclusionGroup.split(",").map { it.trim() }.filter { it.isNotEmpty() }.let { addAll(it) }
}.distinct()

private fun selectGroupWinners(
    newlyTriggered: List<PromptInjection.RegexInjection>,
    triggeredScores: Map<Uuid, Int>,
    activeStickyIds: Set<Uuid>,
    alreadyActivated: List<PromptInjection.RegexInjection>,
    globalUseGroupScoring: Boolean = false,
): List<PromptInjection.RegexInjection> {
    if (newlyTriggered.isEmpty()) return emptyList()

    // 对齐上游 filterByInclusionGroups（world-info.js:5388-5465）：
    // 使用共享 survivingIds 集合做跨组联动剔除，彻底避免同属多分组的条目被重复激活或在 A 组落选 B 组胜出。
    val grouped = LinkedHashMap<String, MutableList<PromptInjection.RegexInjection>>()
    for (entry in newlyTriggered) {
        val labels = extractGroupLabels(entry)
        for (label in labels) {
            grouped.getOrPut(label) { mutableListOf() }.add(entry)
        }
    }
    if (grouped.isEmpty()) return newlyTriggered

    val survivingIds = newlyTriggered.map { it.id }.toMutableSet()
    val hasStickyMap = HashMap<String, Boolean>(grouped.size)

    // 1. filterGroupsByTimedEffects：组内存在粘性条目时，仅保留粘性条目并从全局存活集中剔除非粘性条目
    for ((groupKey, entries) in grouped) {
        val stickyEntries = entries.filter { it.id in activeStickyIds }
        if (stickyEntries.isNotEmpty()) {
            hasStickyMap[groupKey] = true
            val stickySet = stickyEntries.map { it.id }.toSet()
            for (e in entries) {
                if (e.id !in stickySet) survivingIds.remove(e.id)
            }
        } else {
            hasStickyMap[groupKey] = false
        }
    }

    // 2. filterGroupsByScoring：对组内全部成员算分取 maxScore，仅淘汰参与评分且分数低于 maxScore 的条目
    val isScored = { entry: PromptInjection.RegexInjection -> entry.useGroupScoring || globalUseGroupScoring }
    for ((groupKey, entries) in grouped) {
        if (hasStickyMap[groupKey] == true) continue
        if (!globalUseGroupScoring && entries.none { it.useGroupScoring }) continue
        val alive = entries.filter { it.id in survivingIds }
        if (alive.size <= 1) continue
        val maxScore = alive.maxOf { triggeredScores[it.id] ?: 0 }
        for (e in alive) {
            if (isScored(e) && (triggeredScores[e.id] ?: 0) < maxScore) {
                survivingIds.remove(e.id)
            }
        }
    }

    val alreadyActivatedLabels = alreadyActivated.flatMap(::extractGroupLabels).toSet()

    // 3. 逐组决出唯一胜者（跨轮仅检查当前组键 groupKey 是否已激活）
    for ((groupKey, entries) in grouped) {
        if (hasStickyMap[groupKey] == true) continue
        val alive = entries.filter { it.id in survivingIds }
        if (alive.isEmpty()) continue

        if (groupKey in alreadyActivatedLabels) {
            alive.forEach { survivingIds.remove(it.id) }
            continue
        }
        if (alive.size <= 1) continue

        val overrides = alive.filter { it.groupOverride || it.groupPriority }
        val winner = if (overrides.isNotEmpty()) {
            overrides.maxByOrNull { it.priority } ?: overrides.first()
        } else {
            val totalWeight = alive.sumOf { it.groupWeight.toLong() }
            if (totalWeight <= 0) {
                alive.first()
            } else {
                var roll = Random.nextLong(totalWeight)
                var picked: PromptInjection.RegexInjection? = null
                for (entry in alive) {
                    roll -= entry.groupWeight.toLong()
                    if (roll < 0) {
                        picked = entry
                        break
                    }
                }
                picked ?: alive.first()
            }
        }
        for (e in alive) {
            if (e.id != winner.id) survivingIds.remove(e.id)
        }
    }

    return newlyTriggered.filter { it.id in survivingIds }.distinctBy { it.id }
}

/**
 * 对齐上游 WorldInfoTimedEffects.checkTimedEffects()（world-info.js:619-688）：
 * 基于当前非系统消息数 [chatLength] 评估并清理 sticky/cooldown 区间记录。
 */
private fun checkTimedEffectRecords(
    chatLength: Int,
    allEntriesById: Map<Uuid, PromptInjection.RegexInjection>,
    stickyRecords: MutableMap<Uuid, TimedEffectRecord>,
    cooldownRecords: MutableMap<Uuid, TimedEffectRecord>,
    legacySticky: MutableMap<Uuid, Int>,
    legacyCooldown: MutableMap<Uuid, Int>,
    isDryRun: Boolean,
    outActiveStickyIds: MutableSet<Uuid>,
    outActiveCooldownIds: MutableSet<Uuid>,
) {
    // 兼容旧版快照或 /wi-set-timed-effect 手动设置（存在 legacy int 但尚无 record 时自动锚定到当前 chatLength；
    // dry-run 模式下只读生效、不修改任何 Map，保证 Preview 与 Live 一致）
    if (!isDryRun) {
        for ((id, remaining) in legacySticky) {
            if (remaining > 0 && id !in stickyRecords) {
                stickyRecords[id] = TimedEffectRecord(start = chatLength - 1, end = chatLength + remaining, protected = true)
            }
        }
        for ((id, remaining) in legacyCooldown) {
            if (remaining > 0 && id !in cooldownRecords) {
                cooldownRecords[id] = TimedEffectRecord(start = chatLength - 1, end = chatLength + remaining, protected = true)
            }
        }
    } else {
        for ((id, remaining) in legacySticky) {
            if (remaining > 0 && id !in stickyRecords) outActiveStickyIds.add(id)
        }
        for ((id, remaining) in legacyCooldown) {
            if (remaining > 0 && id !in cooldownRecords) outActiveCooldownIds.add(id)
        }
    }

    // 1. 检查 sticky
    val stickyToRemove = mutableListOf<Uuid>()
    val endedStickyEntries = mutableListOf<PromptInjection.RegexInjection>()
    for ((id, rec) in stickyRecords) {
        if (chatLength <= rec.start && !rec.protected) {
            // 删楼/回滚/同楼层重生成：撤销效果
            if (!isDryRun) stickyToRemove.add(id)
            continue
        }
        val entry = allEntriesById[id]
        if (entry == null) {
            if (chatLength >= rec.end && !isDryRun) stickyToRemove.add(id)
            continue
        }
        if (entry.sticky <= 0 && !rec.protected) {
            if (!isDryRun) stickyToRemove.add(id)
            continue
        }
        if (chatLength >= rec.end) {
            if (!isDryRun) {
                stickyToRemove.add(id)
                endedStickyEntries.add(entry)
            } else if (entry.cooldown > 0) {
                outActiveCooldownIds.add(entry.id)
            }
            continue
        }
        outActiveStickyIds.add(id)
        if (!isDryRun) legacySticky[id] = (rec.end - chatLength).coerceAtLeast(1)
    }
    if (!isDryRun) {
        for (id in stickyToRemove) {
            stickyRecords.remove(id)
            legacySticky.remove(id)
        }
        // sticky 到期回调：若条目配置了 cooldown，立即进入 protected cooldown 并在当轮生效
        for (entry in endedStickyEntries) {
            if (entry.cooldown > 0) {
                cooldownRecords[entry.id] = TimedEffectRecord(
                    start = chatLength,
                    end = chatLength + entry.cooldown,
                    protected = true,
                )
                legacyCooldown[entry.id] = entry.cooldown
                outActiveCooldownIds.add(entry.id)
            }
        }
    }

    // 2. 检查 cooldown
    val cooldownToRemove = mutableListOf<Uuid>()
    for ((id, rec) in cooldownRecords) {
        if (id in outActiveCooldownIds) continue // 刚由 sticky 到期转入的 protected cooldown，当轮已生效
        if (chatLength <= rec.start && !rec.protected) {
            if (!isDryRun) cooldownToRemove.add(id)
            continue
        }
        val entry = allEntriesById[id]
        if (entry == null) {
            if (chatLength >= rec.end && !isDryRun) cooldownToRemove.add(id)
            continue
        }
        if (entry.cooldown <= 0 && !rec.protected) {
            if (!isDryRun) cooldownToRemove.add(id)
            continue
        }
        if (chatLength >= rec.end) {
            if (!isDryRun) cooldownToRemove.add(id)
            continue
        }
        outActiveCooldownIds.add(id)
        if (!isDryRun) legacyCooldown[id] = (rec.end - chatLength).coerceAtLeast(1)
    }
    if (!isDryRun) {
        for (id in cooldownToRemove) {
            cooldownRecords.remove(id)
            legacyCooldown.remove(id)
        }
    }
}

/** 对齐上游 WorldInfoTimedEffects.setTimedEffects()（world-info.js:710-736） */
private fun applyActivatedTimedEffectRecords(
    chatLength: Int,
    activatedEntries: List<PromptInjection.RegexInjection>,
    stickyRecords: MutableMap<Uuid, TimedEffectRecord>,
    cooldownRecords: MutableMap<Uuid, TimedEffectRecord>,
    legacySticky: MutableMap<Uuid, Int>,
    legacyCooldown: MutableMap<Uuid, Int>,
) {
    for (entry in activatedEntries) {
        if (entry.sticky > 0 && entry.id !in stickyRecords) {
            stickyRecords[entry.id] = TimedEffectRecord(
                start = chatLength,
                end = chatLength + entry.sticky,
                protected = false,
            )
            legacySticky[entry.id] = entry.sticky
        }
        if (entry.cooldown > 0 && entry.id !in cooldownRecords) {
            cooldownRecords[entry.id] = TimedEffectRecord(
                start = chatLength,
                end = chatLength + entry.cooldown,
                protected = false,
            )
            legacyCooldown[entry.id] = entry.cooldown
        }
    }
}

/**
 * 估算文本 token 数（启发式，降级路径）。
 *
 * [v240 W5] 起真值由 [countTokens]（tiktoken BPE）提供；本函数保留为「关闭 / 词表缺失 /
 * 加载失败」时的回退，语义不变：中日韩字符按 1 token，其余字符按 4 字符 1 token（近似）。
 */
internal fun estimateTokens(text: String): Int = estimateTokensHeuristic(text)

/** 处理粘性和冷却状态（兼容旧 Map 模式） */
private fun handleStickyCooldown(
    entry: PromptInjection.RegexInjection,
    activeStickyEntries: MutableMap<Uuid, Int>,
    cooldownEntries: MutableMap<Uuid, Int>,
) {
    // 官方 setTimedEffectOfType：效果已存在时不重置计数（重复激活不延长粘性）
    if (entry.sticky > 0 && !activeStickyEntries.containsKey(entry.id)) {
        activeStickyEntries[entry.id] = entry.sticky
    }
    if (entry.cooldown > 0 && !cooldownEntries.containsKey(entry.id)) {
        cooldownEntries[entry.id] = entry.cooldown
    }
}

/** 推进旧 Map 模式粘性计数器：仅扣减扫描前已存在的 sticky，到期时自动转入 cooldown（当轮不再扣减） */
private fun tickLegacySticky(
    activeStickyEntries: MutableMap<Uuid, Int>,
    cooldownTracker: MutableMap<Uuid, Int>,
    priorStickyIds: Set<Uuid>,
    entriesById: Map<Uuid, PromptInjection.RegexInjection>,
): Set<Uuid> {
    val newlyAddedCooldowns = mutableSetOf<Uuid>()
    val toRemove = mutableListOf<Uuid>()
    for (id in priorStickyIds) {
        val remaining = activeStickyEntries[id] ?: continue
        if (remaining <= 1) {
            toRemove.add(id)
            val entry = entriesById[id]
            if (entry != null && entry.cooldown > 0) {
                cooldownTracker[id] = entry.cooldown
                newlyAddedCooldowns.add(id)
            }
        } else {
            activeStickyEntries[id] = remaining - 1
        }
    }
    toRemove.forEach { activeStickyEntries.remove(it) }
    return newlyAddedCooldowns
}

/** 推进旧 Map 模式冷却计数器：仅扣减扫描前已存在的 cooldown */
private fun tickLegacyCooldowns(
    cooldownEntries: MutableMap<Uuid, Int>,
    priorCooldownIds: Set<Uuid>,
) {
    val toRemove = mutableListOf<Uuid>()
    for (id in priorCooldownIds) {
        val remaining = cooldownEntries[id] ?: continue
        if (remaining <= 1) {
            toRemove.add(id)
        } else {
            cooldownEntries[id] = remaining - 1
        }
    }
    toRemove.forEach { cooldownEntries.remove(it) }
}

/**
 * 应用注入到消息列表
 */
private val WI_FORMAT_TEXT_MACRO_RE = Regex("""\{\{\s*text\s*\}\}""", RegexOption.IGNORE_CASE)

/**
 * 格式化世界书条目内容（同时支持官方 `{0}` 与 `{{text}}` 占位符，大小写不敏感）。
 */
internal fun formatWorldInfoContent(wiFormat: String?, content: String): String {
    if (wiFormat.isNullOrBlank() || content.isEmpty()) return content
    if (wiFormat == "{0}" || wiFormat.trim().equals("{{text}}", ignoreCase = true)) return content
    var out = wiFormat.replace("{0}", content)
    if (WI_FORMAT_TEXT_MACRO_RE.containsMatchIn(out)) {
        out = WI_FORMAT_TEXT_MACRO_RE.replace(out) { content }
    }
    return out
}

private fun applyWorldInfoBlockFormat(
    messages: List<UIMessage>,
    wiFormat: String?,
): List<UIMessage> {
    if (messages.isEmpty() || wiFormat.isNullOrBlank()) return messages
    if (wiFormat == "{0}" || wiFormat.trim().equals("{{text}}", ignoreCase = true)) return messages
    return if (messages.size == 1) {
        val msg = messages[0]
        val text = msg.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
        if (text.isEmpty()) messages
        else listOf(msg.copy(parts = listOf(UIMessagePart.Text(formatWorldInfoContent(wiFormat, text)))))
    } else {
        val joined = messages.joinToString("\n") {
            it.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { p -> p.text }
        }.trim()
        if (joined.isEmpty()) messages
        else listOf(UIMessage.system(formatWorldInfoContent(wiFormat, joined)).copy(isSynthetic = true))
    }
}

internal fun applyInjections(
    messages: List<UIMessage>,
    byPosition: Map<InjectionPosition, List<PromptInjection>>,
    authorNotePosition: AuthorNotePosition = AuthorNotePosition.IN_CHAT,
    authorNoteDepth: Int = 4,
    authorNote: String = "",
    authorNoteRole: MessageRole = MessageRole.SYSTEM,
    orderedMarkers: List<String> = emptyList(),
    wiFormat: String? = null,
): List<UIMessage> {
    val result = messages.toMutableList()
    val charSlotMarkers = setOf("charDescription", "charPersonality", "scenario")

    // 若已由 UnifiedPromptOrderEngine 完成自定义 12-Marker 排序，保留其精确槽位顺序不再强行聚拢；
    // 否则在默认顺序基础上，仅按旧规则兼容 dialogueExamples 位于角色卡之前的场景。
    val hasCustomOrder = me.rerere.rikkahub.data.st.preview.UnifiedPromptOrderEngine.hasCustomMarkerOrder(orderedMarkers)
    if (orderedMarkers.isNotEmpty() && !hasCustomOrder) {
        val exOrderIdx = orderedMarkers.indexOf("dialogueExamples")
        val firstCharOrderIdx = orderedMarkers.indexOfFirst { it in charSlotMarkers }
        if (exOrderIdx >= 0 && firstCharOrderIdx >= 0 && exOrderIdx < firstCharOrderIdx) {
            val exMsgs = result.filter { m -> m.annotations.any { it is UIMessageAnnotation.ExampleMessage } }
            val cardMsgs = result.filter { m -> m.annotations.any { it is UIMessageAnnotation.CharacterCardData } }
            if (exMsgs.isNotEmpty() && cardMsgs.isNotEmpty()) {
                val firstSpecialIdx = result.indexOfFirst { m ->
                    m.annotations.any { it is UIMessageAnnotation.ExampleMessage || it is UIMessageAnnotation.CharacterCardData }
                }
                if (firstSpecialIdx >= 0) {
                    result.removeAll { m ->
                        m.annotations.any { it is UIMessageAnnotation.ExampleMessage || it is UIMessageAnnotation.CharacterCardData }
                    }
                    result.addAll(firstSpecialIdx, exMsgs + cardMsgs)
                }
            }
        }
    }

    // 无示例消息时退化为系统消息之后（官方 story string 之后）
    val fallbackAfterSystem = result.indexOfFirst { it.role == MessageRole.SYSTEM }
        .let { if (it >= 0) it + 1 else 0 }

    fun resolveMarkerInsertIndex(markerName: String, defaultBeforeChar: Boolean): Int {
        val curCardIndices = result.indices.filter { idx ->
            result[idx].annotations.any { it is UIMessageAnnotation.CharacterCardData }
        }
        val curExampleIndices = result.indices.filter { idx ->
            result[idx].annotations.any { it is UIMessageAnnotation.ExampleMessage }
        }
        val markerIdx = orderedMarkers.indexOf(markerName)
        if (markerIdx >= 0) {
            val lastCharOrderIdx = orderedMarkers.indexOfLast { it in charSlotMarkers }
            val firstCharOrderIdx = orderedMarkers.indexOfFirst { it in charSlotMarkers }
            val exOrderIdx = orderedMarkers.indexOf("dialogueExamples")
            if (exOrderIdx >= 0 && markerIdx > exOrderIdx && curExampleIndices.isNotEmpty() &&
                (lastCharOrderIdx < 0 || exOrderIdx > lastCharOrderIdx || markerIdx < firstCharOrderIdx)
            ) {
                return curExampleIndices.last() + 1
            }
            if (lastCharOrderIdx >= 0 && markerIdx > lastCharOrderIdx && curCardIndices.isNotEmpty()) {
                return curCardIndices.last() + 1
            }
            if (firstCharOrderIdx >= 0 && markerIdx < firstCharOrderIdx && curCardIndices.isNotEmpty()) {
                return curCardIndices.first()
            }
        }
        return if (defaultBeforeChar) {
            if (curCardIndices.isNotEmpty()) curCardIndices.first() else fallbackAfterSystem
        } else {
            if (curCardIndices.isNotEmpty()) curCardIndices.last() + 1 else fallbackAfterSystem
        }
    }

    // 决定 worldInfoBefore 与 worldInfoAfter 的处理顺序（遵循 orderedMarkers）
    val wibOrder = orderedMarkers.indexOf("worldInfoBefore")
    val wiaOrder = orderedMarkers.indexOf("worldInfoAfter")
    val afterBeforeFirst = wibOrder >= 0 && wiaOrder >= 0 && wiaOrder < wibOrder

    fun insertBeforeCharBlock() {
        val beforeCharInjections = byPosition[InjectionPosition.BEFORE_CHARACTER]
        val sentinelIdx = result.indexOfFirst { it.role == MessageRole.SYSTEM && it.toText() == MARKER_SENTINEL_WI_BEFORE }
        if (sentinelIdx >= 0) {
            result.removeAt(sentinelIdx)
            if (!beforeCharInjections.isNullOrEmpty()) {
                var insertIndex = sentinelIdx
                applyWorldInfoBlockFormat(createMergedInjectionMessages(beforeCharInjections), wiFormat).forEach { message ->
                    result.add(insertIndex, message)
                    insertIndex++
                }
            }
            return
        }
        if (!beforeCharInjections.isNullOrEmpty()) {
            var insertIndex = resolveMarkerInsertIndex("worldInfoBefore", defaultBeforeChar = true)
            insertIndex = findSafeInsertIndex(result, insertIndex)
            applyWorldInfoBlockFormat(createMergedInjectionMessages(beforeCharInjections), wiFormat).forEach { message ->
                result.add(insertIndex, message)
                insertIndex++
            }
        }
    }

    fun insertAfterCharBlock() {
        val afterCharInjections = byPosition[InjectionPosition.AFTER_CHARACTER]
        val sentinelIdx = result.indexOfFirst { it.role == MessageRole.SYSTEM && it.toText() == MARKER_SENTINEL_WI_AFTER }
        if (sentinelIdx >= 0) {
            result.removeAt(sentinelIdx)
            if (!afterCharInjections.isNullOrEmpty()) {
                var insertIndex = sentinelIdx
                applyWorldInfoBlockFormat(createMergedInjectionMessages(afterCharInjections), wiFormat).forEach { message ->
                    result.add(insertIndex, message)
                    insertIndex++
                }
            }
            return
        }
        if (!afterCharInjections.isNullOrEmpty()) {
            var insertIndex = resolveMarkerInsertIndex("worldInfoAfter", defaultBeforeChar = false)
            insertIndex = findSafeInsertIndex(result, insertIndex)
            applyWorldInfoBlockFormat(createMergedInjectionMessages(afterCharInjections), wiFormat).forEach { message ->
                result.add(insertIndex, message)
                insertIndex++
            }
        }
    }

    if (afterBeforeFirst) {
        insertAfterCharBlock()
        insertBeforeCharBlock()
    } else {
        insertBeforeCharBlock()
        insertAfterCharBlock()
    }

    // 处理 EM_TOP：第一条示例消息之前
    val emTopInjections = byPosition[InjectionPosition.EM_TOP]
    if (!emTopInjections.isNullOrEmpty()) {
        val currentExampleIndices = result.indices.filter { idx ->
            result[idx].annotations.any { it is UIMessageAnnotation.ExampleMessage }
        }
        var insertIndex = if (currentExampleIndices.isNotEmpty()) currentExampleIndices.first() else fallbackAfterSystem
        insertIndex = findSafeInsertIndex(result, insertIndex)
        createMergedInjectionMessages(emTopInjections).forEach { message ->
            result.add(insertIndex, message)
            insertIndex++
        }
    }

    // 处理 EM_BOTTOM：最后一条示例消息之后
    val emBottomInjections = byPosition[InjectionPosition.EM_BOTTOM]
    if (!emBottomInjections.isNullOrEmpty()) {
        // EM_TOP 插入后重新定位示例消息（插入内容不带标记，索引可能已变化）
        val currentExampleIndices = result.indices.filter { idx ->
            result[idx].annotations.any { it is UIMessageAnnotation.ExampleMessage }
        }
        var insertIndex = if (currentExampleIndices.isNotEmpty()) currentExampleIndices.last() + 1 else fallbackAfterSystem
        insertIndex = findSafeInsertIndex(result, insertIndex)
        createMergedInjectionMessages(emBottomInjections).forEach { message ->
            result.add(insertIndex, message)
            insertIndex++
        }
    }

    // 找到主系统提示词消息的索引（自定义重排后角色卡/人设/PresetSlot/合成头可能排在 main 前面；
    // 若 main 被禁用导致无真正主系统消息，返回 -1 走下方新建 synthetic SYSTEM 消息分支，绝不误覆其他 SYSTEM 消息）
    val systemIndex = result.indexOfFirst { msg ->
        msg.annotations.any { a -> a is UIMessageAnnotation.PresetSlot && a.identifier == "main" }
    }.takeIf { it >= 0 } ?: result.indexOfFirst { msg ->
        msg.role == MessageRole.SYSTEM &&
            !msg.isSynthetic &&
            msg.annotations.none { a ->
                a is UIMessageAnnotation.CharacterCardData ||
                    a is UIMessageAnnotation.ExampleMessage ||
                    a is UIMessageAnnotation.PresetSlot
            } &&
            !msg.toText().startsWith("[User Persona]") &&
            !msg.toText().startsWith("[Author's Note]")
    }

    // 处理 BEFORE_SYSTEM_PROMPT 和 AFTER_SYSTEM_PROMPT
    if (systemIndex >= 0) {
        val beforeContent = byPosition[InjectionPosition.BEFORE_SYSTEM_PROMPT]
            ?.joinToString("\n") { it.content } ?: ""
        val afterContent = byPosition[InjectionPosition.AFTER_SYSTEM_PROMPT]
            ?.joinToString("\n") { it.content } ?: ""

        if (beforeContent.isNotEmpty() || afterContent.isNotEmpty()) {
            val systemMessage = result[systemIndex]
            val originalText = systemMessage.parts
                .filterIsInstance<UIMessagePart.Text>()
                .joinToString("") { it.text }

            val newText = buildString {
                if (beforeContent.isNotEmpty()) {
                    append(beforeContent)
                    appendLine()
                }
                append(originalText)
                if (afterContent.isNotEmpty()) {
                    appendLine()
                    append(afterContent)
                }
            }

            result[systemIndex] = systemMessage.copy(
                parts = listOf(UIMessagePart.Text(newText)),
                isSynthetic = true,
            )
        }
    } else {
        // 没有系统消息时，创建一个新的系统消息
        val beforeContent = byPosition[InjectionPosition.BEFORE_SYSTEM_PROMPT]
            ?.joinToString("\n") { it.content } ?: ""
        val afterContent = byPosition[InjectionPosition.AFTER_SYSTEM_PROMPT]
            ?.joinToString("\n") { it.content } ?: ""

        val combinedContent = buildString {
            if (beforeContent.isNotEmpty()) {
                append(beforeContent)
                if (afterContent.isNotEmpty()) appendLine()
            }
            if (afterContent.isNotEmpty()) {
                append(afterContent)
            }
        }

        if (combinedContent.isNotEmpty()) {
            result.add(0, UIMessage.system(combinedContent).copy(isSynthetic = true))
        }
    }

    // 处理 ANTAGONIZE：角色卡（系统消息）之后、第一条对话消息之前
    val antagonizeInjections = byPosition[InjectionPosition.ANTAGONIZE]
    if (!antagonizeInjections.isNullOrEmpty()) {
        var insertIndex = result.indexOfFirst { it.role != MessageRole.SYSTEM }
            .takeIf { it >= 0 } ?: result.size
        insertIndex = findSafeInsertIndex(result, insertIndex)
        createMergedInjectionMessages(antagonizeInjections).forEach { message ->
            result.add(insertIndex, message)
            insertIndex++
        }
    }

    // 处理 TOP_OF_CHAT：在第一条用户消息之前插入
    val topInjections = byPosition[InjectionPosition.TOP_OF_CHAT]
    if (!topInjections.isNullOrEmpty()) {
        // 重新计算索引（因为可能插入了系统消息）
        var insertIndex = result.indexOfFirst { it.role == MessageRole.USER && it.isRealChatMessageForSt() }
            .takeIf { it >= 0 }
            ?: result.indexOfFirst { it.role == MessageRole.USER }.takeIf { it >= 0 }
            ?: result.size
        insertIndex = findSafeInsertIndex(result, insertIndex)
        createMergedInjectionMessages(topInjections).forEach { message ->
            result.add(insertIndex, message)
            insertIndex++
        }
    }

    // 计算聊天记录区的尾部边界（默认顺序下等于 result.size；若 chatHistory 被拖到前面则精确锚定在聊天区末尾）
    fun resolveChatEndExclusive(): Int {
        val lastChatIdx = result.indexOfLast { msg ->
            !msg.isSynthetic &&
                (msg.role == MessageRole.USER || msg.role == MessageRole.ASSISTANT) &&
                msg.annotations.none { a ->
                    a is UIMessageAnnotation.ExampleMessage || a is UIMessageAnnotation.CharacterCardData
                }
        }
        return if (lastChatIdx >= 0) lastChatIdx + 1 else result.size
    }

    // 处理 BOTTOM_OF_CHAT：在聊天记录最后一条消息之前插入
    val bottomInjections = byPosition[InjectionPosition.BOTTOM_OF_CHAT]
    if (!bottomInjections.isNullOrEmpty()) {
        var insertIndex = (resolveChatEndExclusive() - 1).coerceAtLeast(0)
        insertIndex = findSafeInsertIndex(result, insertIndex)
        createMergedInjectionMessages(bottomInjections).forEach { message ->
            result.add(insertIndex, message)
            insertIndex++
        }
    }

    // 处理 AFTER_DIALOG：紧跟聊天记录区末尾（对齐 PromptPreviewAssembler 与 ST chatHistory 之后语义），
    // 不再用 indexOfLast(ASSISTANT)，防止插在用户最新消息之前。
    val afterDialogInjections = byPosition[InjectionPosition.AFTER_DIALOG]
    if (!afterDialogInjections.isNullOrEmpty()) {
        var insertIndex = findSafeInsertIndex(result, resolveChatEndExclusive())
        createMergedInjectionMessages(afterDialogInjections).forEach { message ->
            result.add(insertIndex, message)
            insertIndex++
        }
    }

    // 处理 AT_DEPTH：在指定深度位置插入（从最新消息往前数）
    // 按 injectDepth 分组，相同深度的合并，按深度从大到小处理（避免索引变化问题）
    val atDepthInjections = byPosition[InjectionPosition.AT_DEPTH]
    if (!atDepthInjections.isNullOrEmpty()) {
        val byDepth = atDepthInjections.groupBy { it.injectDepth }
        byDepth.keys.sortedDescending().forEach { depth ->
            val injections = byDepth[depth] ?: return@forEach
            // 官方 populationInjectionPrompts（openai.js:842-864）：同一 depth 内按 injection_order 降序
            // （缺省 100），再在每个 order 组内按角色顺序 [system, user, assistant] 落位。
            val ordered = injections.sortedWith(
                compareByDescending<PromptInjection> {
                    (it as? PromptInjection.ModeInjection)?.injectionOrder ?: 100
                }.thenBy { atDepthRoleRank(it.role) }
                    // 对齐 ST 1.19.0 world-info.js:88,5238：世界书（RegexInjection）经 order 降序遍历后 unshift，
                    // 同 (depth, role, order) 组内最终为 priority 升序；预设规则（ModeInjection）保持 priority 降序。
                    .thenByDescending { if (it is PromptInjection.RegexInjection) -it.priority else it.priority }
            )
            // 计算插入位置：以聊天记录区尾部 chatEndExclusive 为基准向前数 depth 条
            // depth=0 表示在聊天区最后一条消息之后，depth=1 表示在最后一条消息之前...
            val chatEnd = resolveChatEndExclusive()
            var insertIndex = (chatEnd - depth).coerceIn(0, chatEnd)
            insertIndex = findSafeInsertIndex(result, insertIndex)
            createMergedInjectionMessages(ordered).forEach { message ->
                result.add(insertIndex, message)
                insertIndex++
            }
        }
    }

    // 处理 BEFORE_AUTHOR_NOTE (ANTop, position=2) / AUTHOR_NOTE 与 AFTER_AUTHOR_NOTE (ANBottom, position=3)：
    // 严格按「BEFORE_AUTHOR_NOTE → 作者备注本体 → AFTER_AUTHOR_NOTE」顺序注入。
    val anTopList = (byPosition[InjectionPosition.AUTHOR_NOTE].orEmpty() +
        byPosition[InjectionPosition.BEFORE_AUTHOR_NOTE].orEmpty()).sortedBy { it.priority }
    val anBottomList = byPosition[InjectionPosition.AFTER_AUTHOR_NOTE].orEmpty().sortedBy { it.priority }
    if (anTopList.isNotEmpty() || anBottomList.isNotEmpty()) {
        val existingAnIdx = result.indexOfFirst { msg ->
            msg.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }.startsWith("[Author's Note]")
        }
        if (existingAnIdx >= 0) {
            var topIdx = findSafeInsertIndex(result, existingAnIdx)
            val topMsgs = createMergedInjectionMessages(anTopList)
            topMsgs.forEach { msg ->
                result.add(topIdx, msg)
                topIdx++
            }
            val newAnIdx = result.indexOfFirst { msg ->
                msg.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }.startsWith("[Author's Note]")
            }.takeIf { it >= 0 } ?: topIdx
            var bottomIdx = (newAnIdx + 1).coerceIn(0, result.size)
            createMergedInjectionMessages(anBottomList).forEach { msg ->
                result.add(bottomIdx, msg)
                bottomIdx++
            }
        } else if (authorNote.isNotBlank()) {
            // 对齐官方 world-info.js (shouldWIAddPrompt)：仅当本轮激活 Author's Note（或已有 [Author's Note]）时，才注入 ANTop / Author's Note / ANBottom
            val targetIdx = when (authorNotePosition) {
                AuthorNotePosition.BEFORE_PROMPT -> 0
                AuthorNotePosition.IN_PROMPT -> {
                    val mainSysIdx = result.indexOfFirst { msg ->
                        msg.annotations.any { a -> a is UIMessageAnnotation.PresetSlot && a.identifier == "main" }
                    }.takeIf { it >= 0 } ?: result.indexOfFirst { msg ->
                        msg.role == MessageRole.SYSTEM &&
                            !msg.isSynthetic &&
                            msg.annotations.none { a ->
                                a is UIMessageAnnotation.CharacterCardData ||
                                    a is UIMessageAnnotation.ExampleMessage ||
                                    a is UIMessageAnnotation.PresetSlot
                            } &&
                            !msg.toText().startsWith("[User Persona]") &&
                            !msg.toText().startsWith("[Author's Note]")
                    }
                    (mainSysIdx + 1).coerceAtLeast(0)
                }
                AuthorNotePosition.IN_CHAT -> {
                    val d = authorNoteDepth.coerceAtLeast(0)
                    val chatEnd = resolveChatEndExclusive()
                    findSafeInsertIndex(result, (chatEnd - d).coerceIn(0, chatEnd))
                }
            }
            var curIdx = targetIdx.coerceIn(0, result.size)
            createMergedInjectionMessages(anTopList).forEach { msg ->
                result.add(curIdx, msg)
                curIdx++
            }
            if (authorNote.isNotBlank()) {
                val body = "[Author's Note]\n$authorNote"
                val noteMsg = when (authorNoteRole) {
                    MessageRole.ASSISTANT -> UIMessage.assistant(body)
                    MessageRole.USER -> UIMessage.user(body)
                    else -> UIMessage.system(body)
                }.copy(isSynthetic = true)
                result.add(curIdx, noteMsg)
                curIdx++
            }
            createMergedInjectionMessages(anBottomList).forEach { msg ->
                result.add(curIdx, msg)
                curIdx++
            }
        }
    }

    return stripMarkerSentinels(result)
}

/**
 * 将相邻且相同 role 的注入合并成消息列表（Run-Length Encoding），
 * 严禁使用全局 groupBy { it.role } 跨不同角色跳跃归组，确保预设 SYSTEM -> USER -> ASSISTANT -> SYSTEM 交错顺序完全保留。
 */
private fun createMergedInjectionMessages(injections: List<PromptInjection>): List<UIMessage> {
    if (injections.isEmpty()) return emptyList()
    val result = mutableListOf<UIMessage>()
    var currentRole: MessageRole? = null
    val currentContents = mutableListOf<String>()

    fun flushGroup() {
        val role = currentRole ?: return
        if (currentContents.isEmpty()) return
        val mergedContent = currentContents.joinToString("\n")
        val msg = when (role) {
            MessageRole.ASSISTANT -> UIMessage.assistant(mergedContent)
            MessageRole.SYSTEM -> UIMessage.system(mergedContent)
            else -> UIMessage.user(mergedContent)
        }.copy(isSynthetic = true)
        result.add(msg)
        currentContents.clear()
    }

    for (inj in injections) {
        if (inj.role != currentRole) {
            flushGroup()
            currentRole = inj.role
        }
        currentContents.add(inj.content)
    }
    flushGroup()
    return result
}

/**
 * 查找安全的插入位置，避免注入到 USER → ASSISTANT(含Tool) 之间
 *
 * 某些提供商（如 deepseek）要求 USER 之后紧跟带工具的 ASSISTANT，
 * 在两者之间插入消息会导致报错或破坏推理连续性。
 */
internal fun findSafeInsertIndex(messages: List<UIMessage>, targetIndex: Int): Int {
    var index = targetIndex.coerceIn(0, messages.size)

    // 向前查找，直到找到一个安全的位置
    while (index > 0) {
        val prevMessage = messages.getOrNull(index - 1)
        val currentMessage = messages.getOrNull(index)

        // 不能插入到 USER → ASSISTANT(含Tool) 之间
        val isPrevUser = prevMessage?.role == MessageRole.USER
        val isCurrentAssistantWithTools = currentMessage?.role == MessageRole.ASSISTANT
            && currentMessage.getTools().isNotEmpty()

        if (isPrevUser && isCurrentAssistantWithTools) {
            index--
        } else {
            break
        }
    }

    return index
}

/**
 * 官方 AT_DEPTH 同深度多角色消息顺序（openai.js:847 `const roles = ['system','user','assistant']`）。
 * 同深度内若同时有多个角色命中，落位顺序必须是 system → user → assistant，
 * 否则提示词结构与 ST 不一致（宿主旧实现按遇到顺序，已修正）。
 */
private fun atDepthRoleRank(role: MessageRole): Int = when (role) {
    MessageRole.SYSTEM -> 0
    MessageRole.USER -> 1
    MessageRole.ASSISTANT -> 2
    else -> 3
}

/**
 * 统一的注入条目排序比较器（同时供发包 [transformMessages] 与消息结构预览 [PromptPreviewAssembler] 复用）：
 * - 桶 0：拖拽写入 explicitOrder 的 ModeInjection（按 explicitOrder 升序）
 * - 桶 1：presetGroup != null 的预设 ModeInjection 与世界书 RegexInjection（按 priority 升序混排）
 * - 桶 2：未拖拽过的独立 ModeInjection（presetGroup == null，按 priority 降序）
 */
internal val PROMPT_INJECTION_ORDER_COMPARATOR: Comparator<PromptInjection> = compareBy(
    { inj ->
        val explicit = (inj as? PromptInjection.ModeInjection)?.explicitOrder
        when {
            explicit != null -> 0
            inj is PromptInjection.ModeInjection && inj.presetGroup == null -> 2
            else -> 1
        }
    },
    { inj ->
        val explicit = (inj as? PromptInjection.ModeInjection)?.explicitOrder
        when {
            explicit != null -> explicit
            inj is PromptInjection.ModeInjection && inj.presetGroup == null -> -inj.priority
            else -> inj.priority
        }
    },
)
