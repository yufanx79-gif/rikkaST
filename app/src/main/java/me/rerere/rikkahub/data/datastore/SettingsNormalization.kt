package me.rerere.rikkahub.data.datastore

/**
 * 读盘后和每次修改后都要过一遍，保证内存里的设置始终是规整的。
 *
 * 所有步骤均保持**引用稳定性（identity-preserving）**：当某张列表/对象本就规整时，
 * 原样返回原有引用（不复制新集合），避免触发 Compose 无谓重组并满足未改字段引用不变契约。
 */
internal fun Settings.normalized(): Settings =
    withBuiltInDefaults().withoutInvalidReferences().withValuesInRange()

// 补齐缺失的内置提供商/助手/TTS，内置提供商的描述信息始终以代码里的为准
internal fun Settings.withBuiltInDefaults(): Settings {
    val nextProviders = normalizeProvidersWithDefaults(providers)
    val nextAssistants = normalizeAssistantsWithDefaults(assistants)
    val nextTtsProviders = normalizeTtsWithDefaults(ttsProviders)
    if (nextProviders === providers && nextAssistants === assistants && nextTtsProviders === ttsProviders) {
        return this
    }
    return copy(
        providers = nextProviders,
        assistants = nextAssistants,
        ttsProviders = nextTtsProviders,
    )
}

private fun normalizeProvidersWithDefaults(
    current: List<me.rerere.ai.provider.ProviderSetting>,
): List<me.rerere.ai.provider.ProviderSetting> {
    var changed = current.isEmpty()
    val base = if (current.isEmpty()) DEFAULT_PROVIDERS else current
    val updated = ArrayList<me.rerere.ai.provider.ProviderSetting>(base.size + DEFAULT_PROVIDERS.size)
    for (provider in base) {
        val defaultProvider = DEFAULT_PROVIDERS.find { it.id == provider.id }
        if (defaultProvider != null && (
                provider.builtIn != defaultProvider.builtIn ||
                    provider.description != defaultProvider.description ||
                    provider.shortDescription != defaultProvider.shortDescription
                )
        ) {
            changed = true
            updated.add(
                provider.copyProvider(
                    builtIn = defaultProvider.builtIn,
                    description = defaultProvider.description,
                    shortDescription = defaultProvider.shortDescription,
                )
            )
        } else {
            updated.add(provider)
        }
    }
    for (defaultProvider in DEFAULT_PROVIDERS) {
        if (updated.none { it.id == defaultProvider.id }) {
            changed = true
            updated.add(defaultProvider.copyProvider())
        }
    }
    return if (changed) updated else current
}

private fun normalizeAssistantsWithDefaults(
    current: List<me.rerere.rikkahub.data.model.Assistant>,
): List<me.rerere.rikkahub.data.model.Assistant> {
    var changed = current.isEmpty()
    val base = if (current.isEmpty()) DEFAULT_ASSISTANTS else current
    val missing = DEFAULT_ASSISTANTS.filter { def -> base.none { it.id == def.id } }
    if (missing.isNotEmpty()) changed = true
    if (!changed) return current
    val out = ArrayList<me.rerere.rikkahub.data.model.Assistant>(base.size + missing.size)
    out.addAll(base)
    missing.forEach { out.add(it.copy()) }
    return out
}

private fun normalizeTtsWithDefaults(
    current: List<me.rerere.tts.provider.TTSProviderSetting>,
): List<me.rerere.tts.provider.TTSProviderSetting> {
    var changed = current.isEmpty()
    val base = if (current.isEmpty()) DEFAULT_TTS_PROVIDERS else current
    val missing = DEFAULT_TTS_PROVIDERS.filter { def -> base.none { it.id == def.id } }
    if (missing.isNotEmpty()) changed = true
    if (!changed) return current
    val out = ArrayList<me.rerere.tts.provider.TTSProviderSetting>(base.size + missing.size)
    out.addAll(base)
    missing.forEach { out.add(it.copyProvider()) }
    return out
}

private fun <T, K> distinctByKeepingIdentity(list: List<T>, selector: (T) -> K): List<T> {
    if (list.size <= 1) return list
    val seen = HashSet<K>(list.size)
    var hasDup = false
    for (item in list) {
        if (!seen.add(selector(item))) {
            hasDup = true
            break
        }
    }
    return if (hasDup) list.distinctBy(selector) else list
}

// 去重并清理无效引用（仅在确实存在重复/无效引用时才构造新集合）
internal fun Settings.withoutInvalidReferences(): Settings {
    val validMcpServerIds = mcpServers.mapTo(HashSet()) { it.id }
    val validModeInjectionIds = HashSet<kotlin.uuid.Uuid>(modeInjections.size + promptInjections.size).apply {
        modeInjections.forEach { add(it.id) }
        promptInjections.forEach { add(it.id) }
    }
    val validLorebookIds = lorebooks.mapTo(HashSet()) { it.id }
    val validQuickMessageIds = quickMessages.mapTo(HashSet()) { it.id }

    val dedupProviders = distinctByKeepingIdentity(providers) { it.id }
    var providersChanged = dedupProviders !== providers
    val nextProviders = if (dedupProviders.any { p -> distinctByKeepingIdentity(p.models) { it.id } !== p.models }) {
        providersChanged = true
        dedupProviders.map { p ->
            val dm = distinctByKeepingIdentity(p.models) { it.id }
            if (dm !== p.models) p.copyProvider(models = dm) else p
        }
    } else {
        dedupProviders
    }

    val dedupAssistants = distinctByKeepingIdentity(assistants) { it.id }
    var assistantsChanged = dedupAssistants !== assistants
    val nextAssistants = dedupAssistants.map { assistant ->
        val nextMcp = if (assistant.mcpServers.all { it in validMcpServerIds }) assistant.mcpServers
        else assistant.mcpServers.filterTo(LinkedHashSet()) { it in validMcpServerIds }
        val nextMode = if (assistant.modeInjectionIds.all { it in validModeInjectionIds }) assistant.modeInjectionIds
        else assistant.modeInjectionIds.filterTo(LinkedHashSet()) { it in validModeInjectionIds }
        val nextLore = if (assistant.lorebookIds.all { it in validLorebookIds }) assistant.lorebookIds
        else assistant.lorebookIds.filterTo(LinkedHashSet()) { it in validLorebookIds }
        val nextQuick = if (assistant.quickMessageIds.all { it in validQuickMessageIds }) assistant.quickMessageIds
        else assistant.quickMessageIds.filterTo(LinkedHashSet()) { it in validQuickMessageIds }
        if (nextMcp !== assistant.mcpServers || nextMode !== assistant.modeInjectionIds ||
            nextLore !== assistant.lorebookIds || nextQuick !== assistant.quickMessageIds
        ) {
            assistantsChanged = true
            assistant.copy(
                mcpServers = nextMcp,
                modeInjectionIds = nextMode,
                lorebookIds = nextLore,
                quickMessageIds = nextQuick,
            )
        } else {
            assistant
        }
    }.let { if (assistantsChanged) it else assistants }

    val nextTts = distinctByKeepingIdentity(ttsProviders) { it.id }
    val nextAsr = distinctByKeepingIdentity(asrProviders) { it.id }
    val nextSelectedAsr = selectedASRProviderId
        ?.takeIf { id -> nextAsr.any { it.id == id } }
        ?: nextAsr.firstOrNull()?.id

    val validModelIds = lazy {
        HashSet<kotlin.uuid.Uuid>().also { set ->
            nextProviders.forEach { p -> p.models.forEach { m -> set.add(m.id) } }
        }
    }
    val nextFavorites = if (
        favoriteModels.isEmpty() ||
        (favoriteModels.all { it in validModelIds.value } && favoriteModels.distinct().size == favoriteModels.size)
    ) {
        favoriteModels
    } else {
        favoriteModels.filter { it in validModelIds.value }.distinct()
    }

    val nextModeInjections = distinctByKeepingIdentity(modeInjections) { it.id }
    val nextPromptInjections = distinctByKeepingIdentity(promptInjections) { it.id }
    val nextLorebooks = distinctByKeepingIdentity(lorebooks) { it.id }
    val nextRegexScripts = distinctByKeepingIdentity(regexScripts) { it.id }
    val nextQuickMessages = distinctByKeepingIdentity(quickMessages) { it.id }

    val changed = providersChanged || assistantsChanged ||
        nextTts !== ttsProviders || nextAsr !== asrProviders ||
        nextSelectedAsr != selectedASRProviderId || nextFavorites !== favoriteModels ||
        nextModeInjections !== modeInjections || nextPromptInjections !== promptInjections ||
        nextLorebooks !== lorebooks || nextRegexScripts !== regexScripts ||
        nextQuickMessages !== quickMessages

    if (!changed) return this
    return copy(
        providers = if (providersChanged) nextProviders else providers,
        assistants = if (assistantsChanged) nextAssistants else assistants,
        ttsProviders = nextTts,
        asrProviders = nextAsr,
        selectedASRProviderId = nextSelectedAsr,
        favoriteModels = nextFavorites,
        modeInjections = nextModeInjections,
        promptInjections = nextPromptInjections,
        lorebooks = nextLorebooks,
        regexScripts = nextRegexScripts,
        quickMessages = nextQuickMessages,
    )
}

// 把取值收回合法范围，比如删掉搜索服务后选中的下标可能越界
private fun Settings.withValuesInRange(): Settings {
    val clampedSearch = searchServiceSelected.coerceIn(0, (searchServices.size - 1).coerceAtLeast(0))
    val clampedTts = defaultTTSPlaybackSpeed.coerceIn(0.5f, 2.0f)
    if (clampedSearch == searchServiceSelected && clampedTts == defaultTTSPlaybackSpeed) return this
    return copy(
        searchServiceSelected = clampedSearch,
        defaultTTSPlaybackSpeed = clampedTts,
    )
}
