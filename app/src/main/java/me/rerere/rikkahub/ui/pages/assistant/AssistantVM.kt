package me.rerere.rikkahub.ui.pages.assistant

import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import kotlin.uuid.Uuid

class AssistantVM(
    private val settingsStore: SettingsStore,
    private val memoryRepository: MemoryRepository,
    private val conversationRepo: ConversationRepository,
    private val filesManager: FilesManager,
) : ViewModel() {
    val settings: StateFlow<Settings> = settingsStore.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, Settings.dummy())

    fun updateSettings(settings: Settings) {
        viewModelScope.launch {
            settingsStore.update(settings)
        }
    }

    fun addAssistant(assistant: Assistant) {
        viewModelScope.launch {
            settingsStore.update { current ->
                current.copy(
                    assistants = current.assistants.filterNot { it.id == assistant.id } + assistant
                )
            }
        }
    }

    fun addAssistantAndActivate(assistant: Assistant, newLorebooks: List<Lorebook> = emptyList()): Assistant {
        val lorebookIds = newLorebooks.map { it.id }.toSet()
        val boundAssistant = if (lorebookIds.isNotEmpty()) {
            assistant.copy(lorebookIds = assistant.lorebookIds + lorebookIds)
        } else {
            assistant
        }
        viewModelScope.launch {
            settingsStore.update { current ->
                current.copy(
                    lorebooks = if (newLorebooks.isNotEmpty()) current.lorebooks + newLorebooks else current.lorebooks,
                    assistants = current.assistants.filterNot { it.id == boundAssistant.id } + boundAssistant,
                    assistantId = boundAssistant.id,
                )
            }
        }
        return boundAssistant
    }

    /**
     * 批量导入并激活：所有成功解析的助手 + 世界书只做**一次** Settings 更新，
     * 避免多文件循环调用 [importAndActivateAssistant] 时多个协程用旧快照互相覆盖。
     *
     * 默认把最后一个成功导入的助手设为当前助手（与逐个导入时"最后导入的那个生效"一致）。
     */
    suspend fun importAndActivateAssistants(
        results: List<me.rerere.rikkahub.ui.pages.assistant.detail.TavernImportResult>,
        activateAsCurrent: Boolean = true,
    ): List<Assistant> {
        if (results.isEmpty()) return emptyList()
        val allLorebooks = results.flatMap { it.newLorebooks }
        var finalBound: List<Assistant> = emptyList()
        settingsStore.update { current ->
            val mergedQuickMessages = current.quickMessages.toMutableList()
            val qrIdByKey = mergedQuickMessages.associate { (it.title to it.content) to it.id }.toMutableMap()
            val bound = results.map { result ->
                val lorebookIds = result.newLorebooks.map { it.id }.toSet()
                val qrIds = result.newQuickMessages.map { qm ->
                    val key = qm.title to qm.content
                    qrIdByKey.getOrPut(key) {
                        mergedQuickMessages += qm
                        qm.id
                    }
                }.toSet()
                result.assistant.copy(
                    lorebookIds = result.assistant.lorebookIds + lorebookIds,
                    quickMessageIds = result.assistant.quickMessageIds + qrIds,
                )
            }
            finalBound = bound
            val activeId = bound.last().id
            current.copy(
                lorebooks = if (allLorebooks.isEmpty()) current.lorebooks else current.lorebooks + allLorebooks,
                quickMessages = mergedQuickMessages,
                assistants = current.assistants.filterNot { existing -> bound.any { it.id == existing.id } } + bound,
                assistantId = if (activateAsCurrent) activeId else current.assistantId,
            )
        }
        return finalBound
    }

    fun importAndActivateAssistant(
        result: me.rerere.rikkahub.ui.pages.assistant.detail.TavernImportResult,
        activateAsCurrent: Boolean = true,
    ): Assistant {
        val lorebookIds = result.newLorebooks.map { it.id }.toSet()
        val qrIds = result.newQuickMessages.map { it.id }.toSet()
        val boundAssistant = result.assistant.copy(
            lorebookIds = result.assistant.lorebookIds + lorebookIds,
            quickMessageIds = result.assistant.quickMessageIds + qrIds,
        )
        viewModelScope.launch {
            settingsStore.update { current ->
                val mergedQuickMessages = current.quickMessages.toMutableList()
                val qrIdByKey = mergedQuickMessages.associate { (it.title to it.content) to it.id }.toMutableMap()
                val resolvedQrIds = result.newQuickMessages.map { qm ->
                    val key = qm.title to qm.content
                    qrIdByKey.getOrPut(key) {
                        mergedQuickMessages += qm
                        qm.id
                    }
                }.toSet()
                val persistedAssistant = result.assistant.copy(
                    lorebookIds = result.assistant.lorebookIds + lorebookIds,
                    quickMessageIds = result.assistant.quickMessageIds + resolvedQrIds,
                )
                current.copy(
                    lorebooks = if (result.newLorebooks.isNotEmpty()) current.lorebooks + result.newLorebooks else current.lorebooks,
                    quickMessages = mergedQuickMessages,
                    assistants = current.assistants.filterNot { it.id == persistedAssistant.id } + persistedAssistant,
                    assistantId = if (activateAsCurrent) persistedAssistant.id else current.assistantId,
                )
            }
        }
        return boundAssistant
    }

    fun removeAssistant(assistant: Assistant) {
        viewModelScope.launch {
            cleanupAssistantFiles(assistant)

            val settings = settings.value
            settingsStore.update(
                settings.copy(
                    assistants = settings.assistants.filter { it.id != assistant.id }
                )
            )
            memoryRepository.deleteMemoriesOfAssistant(assistant.id.toString())
            conversationRepo.deleteConversationOfAssistant(assistant.id)
        }
    }

    private fun cleanupAssistantFiles(assistant: Assistant) {
        val uris = buildList {
            (assistant.avatar as? Avatar.Image)?.let { add(it.url.toUri()) }
            assistant.background?.let { add(it.toUri()) }
        }

        if (uris.isNotEmpty()) {
            filesManager.deleteChatFiles(uris)
        }
    }

    fun copyAssistant(assistant: Assistant, copyMemories: Boolean = false) {
        viewModelScope.launch {
            val settings = settings.value
            val copiedAssistant = assistant.copy(
                id = kotlin.uuid.Uuid.random(),
                name = "${assistant.name} (Clone)",
                avatar = if(assistant.avatar is Avatar.Image) Avatar.Dummy else assistant.avatar,
            )
            settingsStore.update(
                settings.copy(
                    assistants = settings.assistants.plus(copiedAssistant)
                )
            )
            if (copyMemories) {
                memoryRepository.copyMemories(
                    fromAssistantId = assistant.id.toString(),
                    toAssistantId = copiedAssistant.id.toString(),
                )
            }
        }
    }

    private val memoriesFlowCache = java.util.concurrent.ConcurrentHashMap<String, StateFlow<List<me.rerere.rikkahub.data.model.AssistantMemory>>>()

    fun getMemories(assistant: Assistant): StateFlow<List<me.rerere.rikkahub.data.model.AssistantMemory>> =
        memoriesFlowCache.getOrPut(if (assistant.useGlobalMemory) "__global__" else assistant.id.toString()) {
            val source = if (assistant.useGlobalMemory) {
                memoryRepository.getGlobalMemoriesFlow()
            } else {
                memoryRepository.getMemoriesOfAssistantFlow(assistant.id.toString())
            }
            source.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
        }

    /**
     * 添加 Lorebook 到 settings，返回新创建的 ID 列表
     */
    fun addLorebooks(lorebooks: List<Lorebook>): List<Uuid> {
        val ids = lorebooks.map { it.id }
        viewModelScope.launch {
            val s = settings.value
            settingsStore.update(s.copy(lorebooks = s.lorebooks + lorebooks))
        }
        return ids
    }
}
