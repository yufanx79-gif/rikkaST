package me.rerere.rikkahub.data.sync

import android.content.Context
import android.util.Log
import androidx.sqlite.db.SupportSQLiteDatabase
import io.requery.android.database.sqlite.SQLiteDatabase
import io.requery.android.database.sqlite.SQLiteDatabaseConfiguration
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.db.SQLiteConfiguration
import me.rerere.rikkahub.data.db.migrations.ExpectedSchema
import java.io.File

private const val TAG = "UpstreamBackupCompat"

/**
 * Unit 4 核心兼容层：
 * - 方向 A2（导入上游 RikkaHub v3.3.1 及未来版本备份包）：多态未知子类容错清洗 + Staged Room 动态列投影与索引补齐；
 * - 方向 B3（导出可直接导入上游 RikkaHub v3.3.1 的备份包）：干净 v34 SQLite 投影 + ST 扩展剥离/降级 + 导出前预览统计。
 */
object UpstreamBackupCompat {

    const val UPSTREAM_PACKAGE_NAME = "me.rerere.rikkahub"
    const val UPSTREAM_DB_VERSION = 34
    const val UPSTREAM_IDENTITY_HASH = "4c94f9b43fb6614c97afcc5e53648650"

    private val compactJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    // 当前 rikkaST 已知合法的多态 @SerialName 集合（严格对齐真实源码注解，防止误删合法配置）
    private val KNOWN_PROVIDER_TYPES = setOf(
        "openai", "google", "claude", "chatgpt", "grok",
    )
    private val KNOWN_SEARCH_SERVICE_TYPES = setOf(
        "bing_local", "zhipu", "doubao", "tavily", "exa", "searxng", "linkup",
        "brave", "metaso", "ollama", "perplexity", "firecrawl", "jina", "bocha",
        "rikkahub", "grok", "tinyfish", "serper", "deepseek", "custom_js",
    )
    private val KNOWN_MEDIA_GEN_TYPES = setOf(
        "openai", "aliyun", "volcengine", "minimax", "openrouter",
    )
    private val KNOWN_ASR_TYPES = setOf(
        "openai_realtime", "dashscope", "volcengine", "mimo", "step", "deepseek",
    )
    private val KNOWN_TTS_TYPES = setOf(
        "system", "openai", "elevenlabs", "fish_audio", "groq", "minimax",
        "dashscope", "volcengine", "mimo", "step", "xai", "deepseek", "edge", "custom",
        "gemini", "qwen",
    )
    private val KNOWN_LOCAL_TOOL_TYPES = setOf(
        "javascript_engine", "time_info", "clipboard", "tts", "ask_user",
        "present_file", "python_engine", "file_tools", "shell_tools",
        "database_query", "task_tools", "calculator", "worker_tools",
        "teammate_tools", "send_message", "screen_time", "calendar", "chart_display",
    )
    private val KNOWN_UI_MESSAGE_PART_TYPES = setOf(
        "text", "image", "audio", "video", "document", "reasoning",
        "tool", "tool_call", "tool_result", "search", "server_tool",
        "me.rerere.ai.ui.UIMessagePart.Text",
        "me.rerere.ai.ui.UIMessagePart.Image",
        "me.rerere.ai.ui.UIMessagePart.Audio",
        "me.rerere.ai.ui.UIMessagePart.Video",
        "me.rerere.ai.ui.UIMessagePart.Document",
        "me.rerere.ai.ui.UIMessagePart.Reasoning",
        "me.rerere.ai.ui.UIMessagePart.Tool",
        "me.rerere.ai.ui.UIMessagePart.ToolCall",
        "me.rerere.ai.ui.UIMessagePart.ToolResult",
        "me.rerere.ai.ui.UIMessagePart.Search",
        "me.rerere.ai.ui.UIMessagePart.ServerTool",
    )

    // 上游 RikkaHub v3.3.1 合法 @SerialName 集合（用于 B3 导出剥离）
    private val UPSTREAM_LOCAL_TOOL_TYPES = setOf(
        "javascript_engine", "time_info", "clipboard", "tts", "ask_user",
        "screen_time", "calendar", "chart_display", "phone_use",
    )
    private val ST_ONLY_ANNOTATIONS = setOf(
        "Hidden", "CharacterCardData", "ExampleMessage", "StCheckpointLink", "PresetSlot",
        "hidden", "character_card_data", "example_message", "st_checkpoint_link", "preset_slot",
    )
    // 上游 RikkaHub v3.3.1 InjectionPosition 真实 @SerialName（小写蛇形）
    private val UPSTREAM_INJECTION_POSITIONS = setOf(
        "before_system_prompt",
        "after_system_prompt",
        "top_of_chat",
        "bottom_of_chat",
        "at_depth",
    )
    private val ST_ONLY_TABLES = listOf(
        "MemoryEntity",
        "knowledge_sources",
        "knowledge_chunks",
        "knowledge_source_assistants",
    )

    data class SanitizeResult(
        val sanitizedJson: String,
        val droppedProviders: Int = 0,
        val droppedSearchServices: Int = 0,
        val droppedMediaProviders: Int = 0,
        val droppedAsrProviders: Int = 0,
        val droppedTtsProviders: Int = 0,
        val droppedLocalTools: Int = 0,
        val convertedMessageParts: Int = 0,
        val warnings: List<String> = emptyList(),
    )

    data class DatabaseAdaptResult(
        val strippedColumns: List<String> = emptyList(),
        val recreatedIndexes: List<String> = emptyList(),
        val sanitizedMessageRows: Int = 0,
    )

    data class UpstreamExportPreview(
        val conversationCount: Int,
        val messageNodeCount: Int,
        val assistantCount: Int,
        val attachmentCount: Int,
        val strippedStTables: List<String>,
        val strippedStColumns: List<String>,
        val strippedStToolsCount: Int,
        val strippedStAnnotationsCount: Int,
        val downgradedInjectionsCount: Int,
        val fixedScanDepthCount: Int,
        val targetSchemaVersion: Int = UPSTREAM_DB_VERSION,
        val targetIdentityHash: String = UPSTREAM_IDENTITY_HASH,
    )

    data class SettingsProjectionResult(
        val projectedJson: String,
        val strippedStToolsCount: Int = 0,
        val downgradedInjectionsCount: Int = 0,
        val fixedScanDepthCount: Int = 0,
        val rewrittenPathCount: Int = 0,
    )

    data class MessageProjectionResult(
        val projectedJson: String,
        val strippedAnnotationsCount: Int = 0,
    )

    // ==================== A2: 导入上游前向兼容 ====================

    /**
     * 对导入的 settings.json 做前向兼容清洗：
     * 过滤掉当前版本不认识的多态子类（如上游 v3.3.1 的 apimart / phone_use 或未来版本新增类型），
     * 并将未知 UIMessagePart（如 notice）降级为可读 Text，确保绝不因未知子类抛 SerializationException。
     */
    fun sanitizeUpstreamSettingsJson(rawJson: String): SanitizeResult {
        val rootObj = runCatching { compactJson.parseToJsonElement(rawJson).jsonObject }.getOrNull()
            ?: return SanitizeResult(rawJson)
        val root = rootObj.toMutableMap()
        val warnings = mutableListOf<String>()
        var droppedProviders = 0
        var droppedSearchServices = 0
        var droppedMedia = 0
        var droppedAsr = 0
        var droppedTts = 0
        var droppedTools = 0
        var convertedParts = 0

        fun filterTypedArray(key: String, knownTypes: Set<String>, label: String): Int {
            val arr = root[key] as? JsonArray ?: return 0
            var dropped = 0
            val kept = buildJsonArray {
                arr.forEach { el ->
                    val type = (el as? JsonObject)?.get("type")?.jsonPrimitive?.contentOrNull
                    if (type == null || type in knownTypes || type.substringAfterLast('.').lowercase() in knownTypes) {
                        add(el)
                    } else {
                        dropped++
                        warnings += "跳过未支持的 $label 类型：$type"
                    }
                }
            }
            if (dropped > 0) root[key] = kept
            return dropped
        }

        droppedProviders += filterTypedArray("providers", KNOWN_PROVIDER_TYPES, "模型服务商")
        (root["searchServices"] as? JsonArray)?.let { ssArr ->
            val oldSelected = root["searchServiceSelected"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            var newSelected: Int? = null
            var keptIndex = 0
            var dropped = 0
            val kept = buildJsonArray {
                ssArr.forEachIndexed { idx, el ->
                    val type = (el as? JsonObject)?.get("type")?.jsonPrimitive?.contentOrNull
                    if (type == null || type in KNOWN_SEARCH_SERVICE_TYPES || type.substringAfterLast('.').lowercase() in KNOWN_SEARCH_SERVICE_TYPES) {
                        if (oldSelected != null && idx == oldSelected) {
                            newSelected = keptIndex
                        }
                        add(el)
                        keptIndex++
                    } else {
                        dropped++
                        warnings += "跳过未支持的 搜索服务商 类型：$type"
                    }
                }
            }
            if (dropped > 0) {
                root["searchServices"] = kept
                droppedSearchServices += dropped
                if (oldSelected != null) {
                    root["searchServiceSelected"] = JsonPrimitive(newSelected ?: 0)
                }
            }
        }
        droppedMedia += filterTypedArray("mediaGenerationProviders", KNOWN_MEDIA_GEN_TYPES, "图像/媒体服务商")
        droppedAsr += filterTypedArray("asrProviders", KNOWN_ASR_TYPES, "ASR 服务商")
        droppedTts += filterTypedArray("ttsProviders", KNOWN_TTS_TYPES, "TTS 服务商")

        // 清洗 assistants 内的 localTools 与 presetMessages.parts
        (root["assistants"] as? JsonArray)?.let { assistants ->
            val newAssistants = buildJsonArray {
                assistants.forEach { el ->
                    val obj = el as? JsonObject
                    if (obj == null) {
                        add(el)
                        return@forEach
                    }
                    val mutable = obj.toMutableMap()
                    (mutable["localTools"] as? JsonArray)?.let { tools ->
                        val keptTools = buildJsonArray {
                            tools.forEach { toolEl ->
                                val tObj = toolEl as? JsonObject
                                val tType = tObj?.get("type")?.jsonPrimitive?.contentOrNull
                                if (tType == null || tType in KNOWN_LOCAL_TOOL_TYPES || tType.substringAfterLast('.').lowercase() in KNOWN_LOCAL_TOOL_TYPES) {
                                    add(toolEl)
                                } else {
                                    droppedTools++
                                    warnings += "跳过未支持的本地工具：$tType"
                                }
                            }
                        }
                        mutable["localTools"] = keptTools
                    }
                    (mutable["presetMessages"] as? JsonArray)?.let { msgs ->
                        val (cleanMsgs, count) = sanitizeMessageArray(msgs)
                        if (count > 0) {
                            convertedParts += count
                            mutable["presetMessages"] = cleanMsgs
                        }
                    }
                    add(JsonObject(mutable))
                }
            }
            root["assistants"] = newAssistants
        }

        return SanitizeResult(
            sanitizedJson = compactJson.encodeToString(JsonObject.serializer(), JsonObject(root)),
            droppedProviders = droppedProviders,
            droppedSearchServices = droppedSearchServices,
            droppedMediaProviders = droppedMedia,
            droppedAsrProviders = droppedAsr,
            droppedTtsProviders = droppedTts,
            droppedLocalTools = droppedTools,
            convertedMessageParts = convertedParts,
            warnings = warnings,
        )
    }

    /**
     * 清洗消息 JSON 数组中的未知 UIMessagePart（例如上游 v3.3.1 的 `notice`），将其转为可读文本而不崩溃。
     */
    fun sanitizeMessagesJson(messagesJson: String): Pair<String, Int> {
        val arr = runCatching { compactJson.parseToJsonElement(messagesJson).jsonArray }.getOrNull()
            ?: return messagesJson to 0
        val (clean, count) = sanitizeMessageArray(arr)
        return if (count == 0) messagesJson to 0 else compactJson.encodeToString(JsonArray.serializer(), clean) to count
    }

    private fun sanitizeMessageArray(arr: JsonArray): Pair<JsonArray, Int> {
        var converted = 0
        val out = buildJsonArray {
            arr.forEach { msgEl ->
                val msgObj = msgEl as? JsonObject
                val parts = msgObj?.get("parts") as? JsonArray
                if (msgObj == null || parts == null) {
                    add(msgEl)
                    return@forEach
                }
                var msgChanged = false
                val newParts = buildJsonArray {
                    parts.forEach { partEl ->
                        val partObj = partEl as? JsonObject
                        val type = partObj?.get("type")?.jsonPrimitive?.contentOrNull
                        if (partObj == null || type == null || type in KNOWN_UI_MESSAGE_PART_TYPES) {
                            add(partEl)
                        } else {
                            msgChanged = true
                            converted++
                            val fallbackText = partObj["text"]?.jsonPrimitive?.contentOrNull
                                ?: partObj["message"]?.jsonPrimitive?.contentOrNull
                                ?: partObj["title"]?.jsonPrimitive?.contentOrNull
                                ?: "[$type]"
                            add(
                                buildJsonObject {
                                    put("type", "text")
                                    put("text", fallbackText)
                                }
                            )
                        }
                    }
                }
                if (msgChanged) {
                    val m = msgObj.toMutableMap()
                    m["parts"] = newParts
                    add(JsonObject(m))
                } else {
                    add(msgObj)
                }
            }
        }
        return out to converted
    }

    /**
     * 对暂存的上游备份 SQLite 数据库做动态前向适配，使 Room v35 可无缝打开并迁移：
     * 1. 剥离已知表上的未知上游新增列（如 workspaces.storage_mounts）；
     * 2. 补齐缺失的 message_node(conversation_id) 索引；
     * 3. 清洗 message_node.messages 中的未知 UIMessagePart（如 notice）。
     */
    fun adaptStagedUpstreamDatabase(context: Context, databaseFile: File): DatabaseAdaptResult {
        if (!databaseFile.isFile || databaseFile.length() == 0L) return DatabaseAdaptResult()
        val configuration = SQLiteConfiguration.configure(
            context,
            SQLiteDatabaseConfiguration(databaseFile.absolutePath, SQLiteDatabase.OPEN_READWRITE),
        )
        return SQLiteDatabase.openDatabase(configuration, null) {
            error("Staged backup database is corrupt")
        }.use { db ->
            adaptOpenDatabase(db)
        }
    }

    internal fun adaptOpenDatabase(db: SupportSQLiteDatabase): DatabaseAdaptResult {
        val strippedColumns = mutableListOf<String>()
        val recreatedIndexes = mutableListOf<String>()
        var sanitizedRows = 0

        val actualTables = queryUserTables(db)
        db.beginTransaction()
        try {
            // 1. 对本分支已知表的多余上游列做表重建投影（保留全部已知列数据）
            for ((table, actualCols) in actualTables) {
                val expectedCols = ExpectedSchema.columnsOf(table) ?: continue
                val extra = actualCols - expectedCols
                if (extra.isEmpty()) continue
                val keepCols = actualCols.filter { it in expectedCols }
                if (keepCols.isEmpty()) continue
                rebuildTableKeepingColumns(db, table, keepCols)
                extra.sorted().forEach { strippedColumns += "$table.$it" }
            }

            // 2. 上游 v34 删除了 index_message_node_conversation_id，而 rikkaST v35 schema 需要它
            if ("message_node" in actualTables) {
                val hasIdx = db.query(
                    "SELECT 1 FROM sqlite_master WHERE type='index' AND name='index_message_node_conversation_id'"
                ).use { it.moveToFirst() }
                if (!hasIdx) {
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS `index_message_node_conversation_id` ON `message_node` (`conversation_id`)"
                    )
                    recreatedIndexes += "index_message_node_conversation_id"
                }

                // 3. 清洗 message_node.messages 中的上游新增 UIMessagePart（如 notice）
                val updates = mutableListOf<Pair<String, String>>()
                db.query("SELECT id, messages FROM message_node").use { cursor ->
                    while (cursor.moveToNext()) {
                        val id = cursor.getString(0) ?: continue
                        val raw = cursor.getString(1) ?: continue
                        if (!raw.contains("\"notice\"") && !raw.contains("\"type\"")) continue
                        val (clean, count) = sanitizeMessagesJson(raw)
                        if (count > 0) {
                            updates += id to clean
                        }
                    }
                }
                for ((id, clean) in updates) {
                    db.execSQL("UPDATE message_node SET messages = ? WHERE id = ?", arrayOf(clean, id))
                    sanitizedRows++
                }
            }

            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        Log.i(TAG, "adaptOpenDatabase: stripped=$strippedColumns, indexes=$recreatedIndexes, sanitizedRows=$sanitizedRows")
        return DatabaseAdaptResult(strippedColumns, recreatedIndexes, sanitizedRows)
    }

    // ==================== B3: 导出上游 RikkaHub 可导入备份包 ====================

    /**
     * 将 rikkaST 的 settings.json 投影为上游 RikkaHub v3.3.1 可直接导入的干净格式：
     * - 剥离 ST 专属 localTools；
     * - 降级 ST 专属 InjectionPosition；
     * - 补齐 RegexInjection.scanDepth null -> 4；
     * - 将包名路径从 currentPackage 重写回 me.rerere.rikkahub。
     */
    fun projectSettingsForUpstream(
        settingsJson: String,
        currentPackage: String,
    ): SettingsProjectionResult {
        val rootObj = runCatching { compactJson.parseToJsonElement(settingsJson).jsonObject }.getOrNull()
            ?: return SettingsProjectionResult(settingsJson)
        val root = rootObj.toMutableMap()
        var strippedTools = 0
        var downgradedInjections = 0
        var fixedScanDepth = 0

        // 1. 清洗 assistants 里的 ST 专属工具与字段
        (root["assistants"] as? JsonArray)?.let { assistants ->
            root["assistants"] = buildJsonArray {
                assistants.forEach { el ->
                    val obj = el as? JsonObject
                    if (obj == null) {
                        add(el)
                        return@forEach
                    }
                    val m = obj.toMutableMap()
                    (m["localTools"] as? JsonArray)?.let { tools ->
                        m["localTools"] = buildJsonArray {
                            tools.forEach { tEl ->
                                val tType = (tEl as? JsonObject)?.get("type")?.jsonPrimitive?.contentOrNull
                                if (tType == null || tType in UPSTREAM_LOCAL_TOOL_TYPES) {
                                    add(tEl)
                                } else {
                                    strippedTools++
                                }
                            }
                        }
                    }
                    (m["promptInjections"] as? JsonArray)?.let { injs ->
                        val (cleanInjs, dCount, sCount) = projectPromptInjectionsForUpstream(injs)
                        downgradedInjections += dCount
                        fixedScanDepth += sCount
                        m["promptInjections"] = cleanInjs
                    }
                    (m["regexes"] as? JsonArray)?.let { regs ->
                        val (cleanRegs, sCount) = fixRegexScanDepthForUpstream(regs)
                        fixedScanDepth += sCount
                        m["regexes"] = cleanRegs
                    }
                    add(JsonObject(m))
                }
            }
        }

        // 2. 清洗全局 promptInjections 与 regexes（如有）
        (root["promptInjections"] as? JsonArray)?.let { injs ->
            val (cleanInjs, dCount, sCount) = projectPromptInjectionsForUpstream(injs)
            downgradedInjections += dCount
            fixedScanDepth += sCount
            root["promptInjections"] = cleanInjs
        }
        (root["regexes"] as? JsonArray)?.let { regs ->
            val (cleanRegs, sCount) = fixRegexScanDepthForUpstream(regs)
            fixedScanDepth += sCount
            root["regexes"] = cleanRegs
        }
        (root["lorebooks"] as? JsonArray)?.let { books ->
            val cleanBooks = buildJsonArray {
                books.forEach { bookEl ->
                    val bookObj = bookEl as? JsonObject
                    if (bookObj == null) {
                        add(bookEl)
                    } else {
                        val m = bookObj.toMutableMap()
                        (m["entries"] as? JsonArray)?.let { entries ->
                            val (cleanEntries, dCount, sCount) = projectPromptInjectionsForUpstream(entries)
                            downgradedInjections += dCount
                            fixedScanDepth += sCount
                            m["entries"] = cleanEntries
                        }
                        add(JsonObject(m))
                    }
                }
            }
            root["lorebooks"] = cleanBooks
        }

        // 3. 剥离 displaySetting 中的 ST 扩展字段（如 enableRichTextEngine）
        (root["displaySetting"] as? JsonObject)?.let { ds ->
            val m = ds.toMutableMap()
            m.remove("enableRichTextEngine")
            root["displaySetting"] = JsonObject(m)
        }

        var encoded = compactJson.encodeToString(JsonObject.serializer(), JsonObject(root))
        var rewrittenPaths = 0
        if (currentPackage.isNotBlank() && currentPackage != UPSTREAM_PACKAGE_NAME) {
            val fromPrefix = "/data/user/0/$currentPackage/"
            val toPrefix = "/data/user/0/$UPSTREAM_PACKAGE_NAME/"
            if (encoded.contains(fromPrefix)) {
                rewrittenPaths += encoded.split(fromPrefix).size - 1
                encoded = encoded.replace(fromPrefix, toPrefix)
            }
            val fromData = "/data/data/$currentPackage/"
            val toData = "/data/data/$UPSTREAM_PACKAGE_NAME/"
            if (encoded.contains(fromData)) {
                rewrittenPaths += encoded.split(fromData).size - 1
                encoded = encoded.replace(fromData, toData)
            }
        }

        return SettingsProjectionResult(
            projectedJson = encoded,
            strippedStToolsCount = strippedTools,
            downgradedInjectionsCount = downgradedInjections,
            fixedScanDepthCount = fixedScanDepth,
            rewrittenPathCount = rewrittenPaths,
        )
    }

    private fun projectPromptInjectionsForUpstream(arr: JsonArray): Triple<JsonArray, Int, Int> {
        var downgraded = 0
        var fixedScan = 0
        val out = buildJsonArray {
            arr.forEach { el ->
                val obj = el as? JsonObject
                if (obj == null) {
                    add(el)
                    return@forEach
                }
                val m = obj.toMutableMap()
                val pos = m["position"]?.jsonPrimitive?.contentOrNull
                if (pos != null && pos !in UPSTREAM_INJECTION_POSITIONS) {
                    m["position"] = JsonPrimitive(downgradeInjectionPosition(pos))
                    downgraded++
                }
                if (m["scanDepth"] == JsonNull) {
                    m["scanDepth"] = JsonPrimitive(4)
                    fixedScan++
                }
                add(JsonObject(m))
            }
        }
        return Triple(out, downgraded, fixedScan)
    }

    private fun fixRegexScanDepthForUpstream(arr: JsonArray): Pair<JsonArray, Int> {
        var fixed = 0
        val out = buildJsonArray {
            arr.forEach { el ->
                val obj = el as? JsonObject
                if (obj == null) {
                    add(el)
                    return@forEach
                }
                val m = obj.toMutableMap()
                if (m["scanDepth"] == JsonNull) {
                    m["scanDepth"] = JsonPrimitive(4)
                    fixed++
                }
                add(JsonObject(m))
            }
        }
        return out to fixed
    }

    internal fun downgradeInjectionPosition(stPosition: String): String = when {
        stPosition.contains("depth", ignoreCase = true) -> "at_depth"
        stPosition.contains("top", ignoreCase = true) -> "top_of_chat"
        stPosition.contains("bottom", ignoreCase = true) -> "bottom_of_chat"
        stPosition.contains("before", ignoreCase = true) -> "before_system_prompt"
        else -> "after_system_prompt"
    }

    /**
     * 剥离 message_node.messages 中上游 RikkaHub 不认识的 ST 专属注解。
     */
    fun projectMessagesJsonForUpstream(messagesJson: String): MessageProjectionResult {
        val arr = runCatching { compactJson.parseToJsonElement(messagesJson).jsonArray }.getOrNull()
            ?: return MessageProjectionResult(messagesJson)
        var stripped = 0
        val out = buildJsonArray {
            arr.forEach { msgEl ->
                val msgObj = msgEl as? JsonObject
                val annotations = msgObj?.get("annotations") as? JsonArray
                if (msgObj == null || annotations == null) {
                    add(msgEl)
                    return@forEach
                }
                var changed = false
                val kept = buildJsonArray {
                    annotations.forEach { annEl ->
                        val annType = (annEl as? JsonObject)?.get("type")?.jsonPrimitive?.contentOrNull
                        val simple = annType?.substringAfterLast('.')
                        if (annType != null && (annType in ST_ONLY_ANNOTATIONS || simple in ST_ONLY_ANNOTATIONS)) {
                            changed = true
                            stripped++
                        } else {
                            add(annEl)
                        }
                    }
                }
                if (changed) {
                    val m = msgObj.toMutableMap()
                    m["annotations"] = kept
                    add(JsonObject(m))
                } else {
                    add(msgObj)
                }
            }
        }
        return if (stripped == 0) {
            MessageProjectionResult(messagesJson, 0)
        } else {
            MessageProjectionResult(compactJson.encodeToString(JsonArray.serializer(), out), stripped)
        }
    }

    /**
     * 将 rikkaST v35 数据库快照投影为上游 RikkaHub v34 干净数据库（可直接通过上游 Room 校验）：
     * - 删除 4 张 ST 专属表；
     * - 重建 conversationentity 剥离 st_parent_conversation_id；
     * - 为 workspaces 补齐 storage_mounts TEXT NOT NULL DEFAULT '[]'；
     * - 删除 index_message_node_conversation_id；
     * - 清洗 message_node.messages 中的 ST 注解并重写包名路径回 me.rerere.rikkahub；
     * - 设置 PRAGMA user_version = 34 与 room_master_table identity_hash = 4c94f9b43fb6614c97afcc5e53648650。
     */
    fun projectDatabaseForUpstream(
        context: Context,
        stagedCopy: File,
        currentPackage: String,
    ): Int {
        val configuration = SQLiteConfiguration.configure(
            context,
            SQLiteDatabaseConfiguration(stagedCopy.absolutePath, SQLiteDatabase.OPEN_READWRITE),
        )
        return SQLiteDatabase.openDatabase(configuration, null) {
            error("Failed to open staged copy for upstream projection")
        }.use { db ->
            var totalStrippedAnnotations = 0
            val tables = queryUserTables(db)
            db.beginTransaction()
            try {
                // 1. 删除 ST 专属表
                for (stTable in ST_ONLY_TABLES) {
                    if (stTable in tables) {
                        db.execSQL("DROP TABLE IF EXISTS `$stTable`")
                    }
                }

                // 2. 重建 ConversationEntity（大小写不敏感匹配真实表名）剥离 st_parent_conversation_id，并移除 rikkaST 专属索引
                db.execSQL("DROP INDEX IF EXISTS `index_ConversationEntity_assistant_id_folder_id_is_pinned_update_at`")
                val convEntry = tables.entries.firstOrNull { it.key.equals("ConversationEntity", ignoreCase = true) }
                if (convEntry != null && "st_parent_conversation_id" in convEntry.value) {
                    rebuildTableKeepingColumns(
                        db,
                        convEntry.key,
                        convEntry.value.filter { it != "st_parent_conversation_id" },
                    )
                }

                // 3. workspaces 补齐上游 v34 新增列 storage_mounts
                tables.entries.firstOrNull { it.key.equals("workspaces", ignoreCase = true) }?.value?.let { cols ->
                    if ("storage_mounts" !in cols) {
                        db.execSQL("ALTER TABLE `workspaces` ADD COLUMN `storage_mounts` TEXT NOT NULL DEFAULT '[]'")
                    }
                }

                // 4. 删除上游 v34 移除的 index_message_node_conversation_id
                db.execSQL("DROP INDEX IF EXISTS `index_message_node_conversation_id`")

                // 5. 清洗 message_node.messages 中的 ST 注解并重写包名路径
                if ("message_node" in tables) {
                    val updates = mutableListOf<Pair<String, String>>()
                    db.query("SELECT id, messages FROM message_node").use { cursor ->
                        while (cursor.moveToNext()) {
                            val id = cursor.getString(0) ?: continue
                            var raw = cursor.getString(1) ?: continue
                            val proj = projectMessagesJsonForUpstream(raw)
                            totalStrippedAnnotations += proj.strippedAnnotationsCount
                            var next = proj.projectedJson
                            if (currentPackage.isNotBlank() && currentPackage != UPSTREAM_PACKAGE_NAME) {
                                next = next
                                    .replace("/data/user/0/$currentPackage/", "/data/user/0/$UPSTREAM_PACKAGE_NAME/")
                                    .replace("/data/data/$currentPackage/", "/data/data/$UPSTREAM_PACKAGE_NAME/")
                            }
                            if (next != raw) {
                                updates += id to next
                            }
                        }
                    }
                    for ((id, next) in updates) {
                        db.execSQL("UPDATE message_node SET messages = ? WHERE id = ?", arrayOf(next, id))
                    }
                }

                // 6. 写入上游 v34 Room 元信息与 user_version
                db.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
                db.execSQL(
                    "INSERT OR REPLACE INTO room_master_table (id, identity_hash) VALUES(42, ?)",
                    arrayOf(UPSTREAM_IDENTITY_HASH),
                )
                db.execSQL("PRAGMA user_version = $UPSTREAM_DB_VERSION")
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            totalStrippedAnnotations
        }
    }

    private fun queryUserTables(db: SupportSQLiteDatabase): Map<String, List<String>> {
        val result = linkedMapOf<String, List<String>>()
        db.query("SELECT name FROM sqlite_master WHERE type='table'").use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.getString(0) ?: continue
                if (name.startsWith("sqlite_") || name.startsWith("room_") ||
                    name.startsWith("android_metadata") || name.startsWith("message_fts")
                ) continue
                val safeName = quoteSqlId(name)
                val cols = mutableListOf<String>()
                db.query("PRAGMA table_info($safeName)").use { ci ->
                    val nameIdx = ci.getColumnIndex("name")
                    while (ci.moveToNext()) {
                        if (nameIdx >= 0) ci.getString(nameIdx)?.let { cols += it }
                    }
                }
                result[name] = cols
            }
        }
        return result
    }

    private fun quoteSqlId(id: String): String = "`${id.replace("`", "``")}`"

    private fun rebuildTableKeepingColumns(
        db: SupportSQLiteDatabase,
        table: String,
        keepCols: List<String>,
    ) {
        val safeTable = quoteSqlId(table)
        val preservedIndexSqls = mutableListOf<String>()
        db.query(
            "SELECT name, sql FROM sqlite_master WHERE type = 'index' AND tbl_name = ? AND sql IS NOT NULL",
            arrayOf(table),
        ).use { idxCursor ->
            while (idxCursor.moveToNext()) {
                val idxName = idxCursor.getString(0) ?: continue
                val idxSql = idxCursor.getString(1)?.takeIf { it.isNotBlank() } ?: continue
                var allColsKept = true
                db.query("PRAGMA index_info(${quoteSqlId(idxName)})").use { infoCursor ->
                    val nameIdx = infoCursor.getColumnIndex("name")
                    while (infoCursor.moveToNext()) {
                        val colName = if (nameIdx >= 0) infoCursor.getString(nameIdx) else null
                        if (colName != null && colName !in keepCols) {
                            allColsKept = false
                            break
                        }
                    }
                }
                if (allColsKept) preservedIndexSqls += idxSql
            }
        }

        val colDefs = mutableListOf<String>()
        val pkCols = mutableListOf<Pair<Int, String>>()
        db.query("PRAGMA table_info($safeTable)").use { cursor ->
            val nameIdx = cursor.getColumnIndex("name")
            val typeIdx = cursor.getColumnIndex("type")
            val notNullIdx = cursor.getColumnIndex("notnull")
            val dfltIdx = cursor.getColumnIndex("dflt_value")
            val pkIdx = cursor.getColumnIndex("pk")
            while (cursor.moveToNext()) {
                val name = cursor.getString(nameIdx) ?: continue
                if (name !in keepCols) continue
                val type = cursor.getString(typeIdx).orEmpty().ifBlank { "TEXT" }
                val notNull = cursor.getInt(notNullIdx) != 0
                val dflt = cursor.getString(dfltIdx)
                val pk = cursor.getInt(pkIdx)
                if (pk > 0) pkCols += pk to name
                val sb = StringBuilder("${quoteSqlId(name)} $type")
                if (notNull) sb.append(" NOT NULL")
                if (dflt != null) sb.append(" DEFAULT $dflt")
                colDefs += sb.toString()
            }
        }
        val pkClause = if (pkCols.isNotEmpty()) {
            val ordered = pkCols.sortedBy { it.first }.joinToString(", ") { quoteSqlId(it.second) }
            ", PRIMARY KEY($ordered)"
        } else {
            ""
        }
        val safeTmp = quoteSqlId("${table}__adapt_tmp")
        val colsSql = keepCols.joinToString(", ") { quoteSqlId(it) }
        db.execSQL("CREATE TABLE $safeTmp (${colDefs.joinToString(", ")}$pkClause)")
        db.execSQL("INSERT INTO $safeTmp ($colsSql) SELECT $colsSql FROM $safeTable")
        db.execSQL("DROP TABLE $safeTable")
        db.execSQL("ALTER TABLE $safeTmp RENAME TO $safeTable")
        for (idxSql in preservedIndexSqls) {
            db.execSQL(idxSql)
        }
    }
}
