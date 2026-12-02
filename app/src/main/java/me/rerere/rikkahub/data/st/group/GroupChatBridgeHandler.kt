package me.rerere.rikkahub.data.st.group

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.GroupActivationStrategy
import me.rerere.rikkahub.data.model.GroupChat
import me.rerere.rikkahub.data.model.GroupGenerationMode
import kotlin.uuid.Uuid

/**
 * `RikkaBridge.groupChatOp(op, payloadJson)` 的 Kotlin 持久化处理器。
 *
 * 支持白名单操作：
 * - `list`       : 读取当前全部群聊配置
 * - `createChat` : 为指定群聊创建新 Conversation 并原子持久化更新 `GroupChat.conversationId`（若并发删群则自动回滚孤儿会话）
 * - `edit`       : 仅解析 patch 中显式指定的字段并在 `updateSettings` 内基于最新 `Settings` 原子校验与合并（消除 TOCTOU 覆盖）
 * - `delete`     : 先原子移除 `GroupChat` 捕获被删群的真实 `conversationId`，再删除关联 `Conversation`
 *
 * 参数均接受可空 `String?`，所有异常均被捕获并转换为 `{"ok":false,"error":"..."}`，绝不向 WebView 抛出未捕获异常。
 */
class GroupChatBridgeHandler(
    private val readSettings: () -> Settings,
    private val updateSettings: ((Settings) -> Settings) -> Unit,
    private val createConversation: (Conversation) -> Unit,
    private val deleteConversationById: (Uuid) -> Boolean,
) {
    companion object {
        private val ALLOWED_OPS = setOf("list", "createChat", "edit", "delete")
        private const val MIN_DELAY_SECONDS = 0
        private const val MAX_DELAY_SECONDS = 30
        private const val MIN_AUTO_ROUNDS = 0
        private const val MAX_AUTO_ROUNDS = 30
    }

    fun handle(op: String?, payloadJson: String?): String {
        return try {
            if (op == null) {
                return errorJson("unsupported groupChatOp: null")
            }
            val normalizedOp = op.trim()
            if (normalizedOp !in ALLOWED_OPS) {
                return errorJson("unsupported groupChatOp: $normalizedOp")
            }
            val payload = parsePayloadObject(payloadJson)
                ?: return errorJson("invalid payload json")

            when (normalizedOp) {
                "list" -> handleList()
                "createChat" -> handleCreateChat(payload)
                "edit" -> handleEdit(payload)
                "delete" -> handleDelete(payload)
                else -> errorJson("unsupported groupChatOp: $normalizedOp")
            }
        } catch (e: Exception) {
            errorJson(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun handleList(): String {
        val groups = readSettings().groupChats
        return buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("groups", JsonArray(groups.map { toGroupJson(it) }))
        }.toString()
    }

    private fun handleCreateChat(payload: JsonObject): String {
        val groupId = parseRequiredUuid(payload, "groupId")
            ?: return errorJson("invalid or missing groupId")
        val target = readSettings().groupChats.find { it.id == groupId }
            ?: return errorJson("group not found: $groupId")

        val newConvId = Uuid.random()
        val newConv = Conversation(
            id = newConvId,
            assistantId = target.memberIds.firstOrNull() ?: Uuid.random(),
            messageNodes = emptyList(),
        )
        createConversation(newConv)

        var updatedGroup: GroupChat? = null
        updateSettings { s ->
            if (s.groupChats.none { it.id == groupId }) {
                s
            } else {
                s.copy(
                    groupChats = s.groupChats.map { gc ->
                        if (gc.id == groupId) {
                            gc.copy(conversationId = newConvId).also { updatedGroup = it }
                        } else {
                            gc
                        }
                    },
                )
            }
        }

        val finalGroup = updatedGroup
        if (finalGroup == null) {
            // 并发删群导致未能绑定：立即清理刚插入的孤儿会话
            runCatching { deleteConversationById(newConvId) }
            return errorJson("group not found: $groupId")
        }
        return buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("chatId", JsonPrimitive(newConvId.toString()))
            put("group", toGroupJson(finalGroup))
        }.toString()
    }

    private fun handleEdit(payload: JsonObject): String {
        val groupId = parseRequiredUuid(payload, "groupId")
            ?: return errorJson("invalid or missing groupId")
        val patch = payload["patch"] as? JsonObject
            ?: return errorJson("missing or invalid patch object")

        // 1. 仅对 patch 显式包含的键做纯语法与边界预解析（不读取旧 Settings 快照，彻底避免 TOCTOU）
        var patchName: String? = null
        if ("name" in patch) {
            val nameEl = patch["name"] as? JsonPrimitive
            if (nameEl == null || !nameEl.isString) {
                return errorJson("group name must be a string")
            }
            val candidate = nameEl.content.trim()
            if (candidate.isEmpty()) {
                return errorJson("group name cannot be blank")
            }
            patchName = candidate
        }

        val memberKey = when {
            "members" in patch -> "members"
            "memberIds" in patch -> "memberIds"
            else -> null
        }
        val patchMemberIds: List<Uuid>? = if (memberKey != null) {
            parseUuidList(patch[memberKey])?.distinct()
                ?: return errorJson("invalid $memberKey: must be an array of UUID strings")
        } else {
            null
        }

        val disabledKey = when {
            "disabled_members" in patch -> "disabled_members"
            "disabledMemberIds" in patch -> "disabledMemberIds"
            else -> null
        }
        val patchDisabledIds: List<Uuid>? = if (disabledKey != null) {
            parseUuidList(patch[disabledKey])?.distinct()
                ?: return errorJson("invalid $disabledKey: must be an array of UUID strings")
        } else {
            null
        }

        val strategyKey = when {
            "activation_strategy" in patch -> "activation_strategy"
            "activationStrategy" in patch -> "activationStrategy"
            else -> null
        }
        val patchStrategy: GroupActivationStrategy? = if (strategyKey != null) {
            parseActivationStrategy(patch[strategyKey])
                ?: return errorJson("invalid $strategyKey")
        } else {
            null
        }

        val genModeKey = when {
            "generation_mode" in patch -> "generation_mode"
            "generationMode" in patch -> "generationMode"
            else -> null
        }
        val patchGenMode: GroupGenerationMode? = if (genModeKey != null) {
            parseGenerationMode(patch[genModeKey])
                ?: return errorJson("invalid $genModeKey")
        } else {
            null
        }

        val selfKey = when {
            "allow_self_responses" in patch -> "allow_self_responses"
            "allowSelfResponses" in patch -> "allowSelfResponses"
            else -> null
        }
        val patchAllowSelf: Boolean? = if (selfKey != null) {
            val prim = patch[selfKey] as? JsonPrimitive
            val boolVal = if (prim != null && !prim.isString) prim.booleanOrNull else null
            boolVal ?: return errorJson("invalid $selfKey: must be boolean")
        } else {
            null
        }

        val delayKey = when {
            "auto_mode_delay" in patch -> "auto_mode_delay"
            "autoModeDelay" in patch -> "autoModeDelay"
            else -> null
        }
        val patchDelay: Int? = if (delayKey != null) {
            val intVal = parseStrictInt(patch[delayKey])
            if (intVal == null || intVal !in MIN_DELAY_SECONDS..MAX_DELAY_SECONDS) {
                return errorJson("invalid $delayKey: must be integer in $MIN_DELAY_SECONDS..$MAX_DELAY_SECONDS")
            }
            intVal
        } else {
            null
        }

        val roundsKey = when {
            "auto_chat_rounds" in patch -> "auto_chat_rounds"
            "autoChatRounds" in patch -> "autoChatRounds"
            else -> null
        }
        val patchRounds: Int? = if (roundsKey != null) {
            val intVal = parseStrictInt(patch[roundsKey])
            if (intVal == null || intVal !in MIN_AUTO_ROUNDS..MAX_AUTO_ROUNDS) {
                return errorJson("invalid $roundsKey: must be integer in $MIN_AUTO_ROUNDS..$MAX_AUTO_ROUNDS")
            }
            intVal
        } else {
            null
        }

        // 2. 在 updateSettings 原子闭包内基于最新 s 校验并仅覆盖显式字段
        var updatedGroup: GroupChat? = null
        var validationError: String? = null
        updateSettings { s ->
            val current = s.groupChats.find { it.id == groupId }
            if (current == null) {
                validationError = "group not found: $groupId"
                return@updateSettings s
            }
            val validAssistantIds = s.assistants.map { it.id }.toSet()

            val effectiveMemberIds = if (patchMemberIds != null) {
                val unknown = patchMemberIds.firstOrNull { it !in validAssistantIds }
                if (unknown != null) {
                    validationError = "unknown member id: $unknown"
                    return@updateSettings s
                }
                patchMemberIds
            } else {
                current.memberIds
            }

            val effectiveDisabledIds = if (patchDisabledIds != null) {
                val invalid = patchDisabledIds.firstOrNull { it !in effectiveMemberIds || it !in validAssistantIds }
                if (invalid != null) {
                    validationError = "disabled member id not in group members: $invalid"
                    return@updateSettings s
                }
                patchDisabledIds
            } else if (patchMemberIds != null) {
                current.disabledMemberIds.filter { it in effectiveMemberIds }
            } else {
                current.disabledMemberIds
            }

            val effectiveWeights = if (patchMemberIds != null) {
                current.speakerWeights.filterKeys { it in effectiveMemberIds }
            } else {
                current.speakerWeights
            }

            val merged = current.copy(
                name = patchName ?: current.name,
                memberIds = effectiveMemberIds,
                disabledMemberIds = effectiveDisabledIds,
                speakerWeights = effectiveWeights,
                activationStrategy = patchStrategy ?: current.activationStrategy,
                generationMode = patchGenMode ?: current.generationMode,
                allowSelfResponses = patchAllowSelf ?: current.allowSelfResponses,
                autoModeDelay = patchDelay ?: current.autoModeDelay,
                autoChatRounds = patchRounds ?: current.autoChatRounds,
            )
            updatedGroup = merged
            s.copy(
                groupChats = s.groupChats.map { gc -> if (gc.id == groupId) merged else gc },
            )
        }

        validationError?.let { return errorJson(it) }
        val finalGroup = updatedGroup ?: return errorJson("group not found: $groupId")
        return buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("group", toGroupJson(finalGroup))
        }.toString()
    }

    private fun handleDelete(payload: JsonObject): String {
        val groupId = parseRequiredUuid(payload, "groupId")
            ?: return errorJson("invalid or missing groupId")

        // 先原子移除群并捕获真实被移除群快照，避免并发 createChat 换绑新 conversationId 后漏删
        var removedGroup: GroupChat? = null
        updateSettings { s ->
            val target = s.groupChats.find { it.id == groupId }
            if (target == null) {
                s
            } else {
                removedGroup = target
                s.copy(groupChats = s.groupChats.filterNot { it.id == groupId })
            }
        }

        val removed = removedGroup ?: return errorJson("group not found: $groupId")
        val deletedChatIds = mutableListOf<String>()
        removed.conversationId?.let { convId ->
            deleteConversationById(convId)
            deletedChatIds.add(convId.toString())
        }

        return buildJsonObject {
            put("ok", JsonPrimitive(true))
            put("deletedId", JsonPrimitive(groupId.toString()))
            put("deletedChatIds", JsonArray(deletedChatIds.map { JsonPrimitive(it) }))
        }.toString()
    }

    private fun parsePayloadObject(payloadJson: String?): JsonObject? {
        if (payloadJson.isNullOrBlank()) return buildJsonObject {}
        val element = runCatching { Json.parseToJsonElement(payloadJson) }.getOrNull() ?: return null
        return element as? JsonObject
    }

    private fun parseRequiredUuid(obj: JsonObject, key: String): Uuid? {
        val raw = (obj[key] as? JsonPrimitive)?.contentOrNull?.trim() ?: return null
        if (raw.isEmpty()) return null
        return runCatching { Uuid.parse(raw) }.getOrNull()
    }

    private fun parseUuidList(el: JsonElement?): List<Uuid>? {
        val arr = el as? JsonArray ?: return null
        val out = mutableListOf<Uuid>()
        for (item in arr) {
            val prim = item as? JsonPrimitive ?: return null
            if (!prim.isString) return null
            val parsed = runCatching { Uuid.parse(prim.content.trim()) }.getOrNull() ?: return null
            out.add(parsed)
        }
        return out
    }

    private fun parseStrictInt(el: JsonElement?): Int? {
        val prim = el as? JsonPrimitive ?: return null
        if (prim.isString) return null
        return prim.intOrNull
    }

    private fun parseActivationStrategy(el: JsonElement?): GroupActivationStrategy? {
        val prim = el as? JsonPrimitive ?: return null
        if (!prim.isString) {
            val ord = prim.intOrNull ?: return null
            return GroupActivationStrategy.entries.getOrNull(ord)
        }
        val text = prim.content.trim()
        text.toIntOrNull()?.let { ord ->
            return GroupActivationStrategy.entries.getOrNull(ord)
        }
        return GroupActivationStrategy.entries.firstOrNull { it.name.equals(text, ignoreCase = true) }
    }

    private fun parseGenerationMode(el: JsonElement?): GroupGenerationMode? {
        val prim = el as? JsonPrimitive ?: return null
        if (!prim.isString) {
            val ord = prim.intOrNull ?: return null
            return GroupGenerationMode.entries.getOrNull(ord)
        }
        val text = prim.content.trim()
        text.toIntOrNull()?.let { ord ->
            return GroupGenerationMode.entries.getOrNull(ord)
        }
        return GroupGenerationMode.entries.firstOrNull { it.name.equals(text, ignoreCase = true) }
    }

    private fun toGroupJson(gc: GroupChat): JsonObject = buildJsonObject {
        put("id", JsonPrimitive(gc.id.toString()))
        put("name", JsonPrimitive(gc.name))
        val memberArr = JsonArray(gc.memberIds.map { JsonPrimitive(it.toString()) })
        put("members", memberArr)
        val disabledArr = JsonArray(gc.disabledMemberIds.map { JsonPrimitive(it.toString()) })
        put("disabled_members", disabledArr)
        put("activation_strategy", JsonPrimitive(gc.activationStrategy.ordinal))
        put("generation_mode", JsonPrimitive(gc.generationMode.ordinal))
        put("allow_self_responses", JsonPrimitive(gc.allowSelfResponses))
        put("auto_mode_delay", JsonPrimitive(gc.autoModeDelay))
        put("auto_chat_rounds", JsonPrimitive(gc.autoChatRounds))
        val convStr = gc.conversationId?.toString()
        put("chat_id", if (convStr != null) JsonPrimitive(convStr) else JsonNull)
        put("chats", JsonArray(if (convStr != null) listOf(JsonPrimitive(convStr)) else emptyList()))
    }

    private fun errorJson(message: String): String = buildJsonObject {
        put("ok", JsonPrimitive(false))
        put("error", JsonPrimitive(message))
    }.toString()
}
