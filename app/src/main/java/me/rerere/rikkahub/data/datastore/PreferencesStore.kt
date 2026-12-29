package me.rerere.rikkahub.data.datastore

import android.content.Context
import android.util.Log
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.IOException
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.asr.ASRProviderSetting
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_COMPRESS_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_OCR_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_SUGGESTION_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_TITLE_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_TRANSLATION_PROMPT
import me.rerere.rikkahub.data.datastore.migration.PreferenceStoreV1Migration
import me.rerere.rikkahub.data.datastore.migration.PreferenceStoreV2Migration
import me.rerere.rikkahub.data.datastore.migration.PreferenceStoreV3Migration
import me.rerere.rikkahub.data.datastore.migration.PreferenceStoreV4Migration
import me.rerere.rikkahub.data.datastore.migration.PreferenceStoreV5Migration
import me.rerere.rikkahub.data.datastore.migration.PreferenceStoreV6Migration
import me.rerere.rikkahub.data.datastore.migration.migrateProviderQuotaQuery
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AuthorNotePosition
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.GroupChat
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.Persona
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.data.model.QuickMessage
import me.rerere.rikkahub.data.model.Tag
import me.rerere.rikkahub.data.model.parseAuthorNotePosition
import me.rerere.rikkahub.data.st.expressions.ExpressionClassifier
import me.rerere.rikkahub.data.st.expressions.ExpressionLabels
import me.rerere.rikkahub.data.st.regex.RegexScript
import me.rerere.rikkahub.data.st.runtime.TavernRuntimeManager
import me.rerere.rikkahub.data.st.tokenizer.TokenizerMode
import me.rerere.rikkahub.data.sync.s3.S3Config
import me.rerere.rikkahub.ui.theme.CustomTheme
import me.rerere.rikkahub.ui.theme.PresetThemes
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.jsonPrimitiveOrNull
import me.rerere.search.SearchCommonOptions
import me.rerere.search.SearchServiceOptions
import me.rerere.tts.provider.TTSProviderSetting
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import java.io.File
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid

private const val TAG = "PreferencesStore"

private const val SETTINGS_STORE_NAME = "settings"

// 读取失败时的最大重试次数
private const val READ_MAX_RETRIES = 3

private val SUPPORTED_PROVIDER_TYPES = setOf("openai", "google", "claude", "chatgpt", "grok")
private val SUPPORTED_MODEL_TYPES = setOf("CHAT", "IMAGE", "EMBEDDING")
private val SUPPORTED_MODALITIES = setOf("TEXT", "IMAGE")
private val SUPPORTED_ABILITIES = setOf("TOOL", "REASONING")
private val SUPPORTED_BUILTIN_TOOLS = setOf("search", "url_context", "image_generation")

private fun deterministicUuid(seed: String): Uuid {
    val jvmUuid = UUID.nameUUIDFromBytes(seed.toByteArray(Charsets.UTF_8))
    return Uuid.parse(jvmUuid.toString())
}

private fun parseUuidOrNull(raw: String?): Uuid? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return runCatching { Uuid.parse(trimmed) }.getOrNull()
}

private fun parseUuidOrDefault(raw: String?, fallback: Uuid): Uuid =
    parseUuidOrNull(raw) ?: fallback

/**
 * 清洗并修复单个 [Model] JSON 对象：
 * - 缺失或非法的 UUID `id` 使用基于 `modelId`/`displayName` 的确定性 UUID 修复；
 * - 未知枚举值（`type` / `inputModalities` / `outputModalities` / `abilities` / `tools`）自动收敛为安全合法值；
 * - 损坏的嵌套 `providerOverwrite` 被隔离降级为 `null`，绝不连带丢弃该模型或所属提供商。
 */
internal fun sanitizeModelJsonObject(
    obj: JsonObject,
    index: Int = 0,
    onDiagnostic: ((String) -> Unit)? = null,
): JsonObject {
    val map = LinkedHashMap<String, JsonElement>()
    for ((k, v) in obj) {
        if (v !is JsonNull) {
            map[k] = v
        }
    }
    val modelId = (map["modelId"] as? JsonPrimitive)?.contentOrNull?.trim()
        ?: (map["name"] as? JsonPrimitive)?.contentOrNull?.trim()
        ?: ""
    val displayName = (map["displayName"] as? JsonPrimitive)?.contentOrNull?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: modelId
    map["modelId"] = JsonPrimitive(modelId)
    map["displayName"] = JsonPrimitive(displayName)

    val rawId = (map["id"] as? JsonPrimitive)?.contentOrNull
    val validId = parseUuidOrNull(rawId) ?: deterministicUuid("model:$modelId:$displayName:$index")
    map["id"] = JsonPrimitive(validId.toString())

    val rawType = (map["type"] as? JsonPrimitive)?.contentOrNull?.trim()?.uppercase()
    map["type"] = JsonPrimitive(if (rawType in SUPPORTED_MODEL_TYPES) rawType!! else "CHAT")

    (map["inputModalities"] as? JsonArray)?.let { arr ->
        val filtered = arr.mapNotNull { el ->
            val s = (el as? JsonPrimitive)?.contentOrNull?.trim()?.uppercase()
            if (s in SUPPORTED_MODALITIES) JsonPrimitive(s!!) else null
        }
        map["inputModalities"] = JsonArray(filtered.ifEmpty { listOf(JsonPrimitive("TEXT")) })
    } ?: map.remove("inputModalities")

    (map["outputModalities"] as? JsonArray)?.let { arr ->
        val filtered = arr.mapNotNull { el ->
            val s = (el as? JsonPrimitive)?.contentOrNull?.trim()?.uppercase()
            if (s in SUPPORTED_MODALITIES) JsonPrimitive(s!!) else null
        }
        map["outputModalities"] = JsonArray(filtered.ifEmpty { listOf(JsonPrimitive("TEXT")) })
    } ?: map.remove("outputModalities")

    (map["abilities"] as? JsonArray)?.let { arr ->
        val filtered = arr.mapNotNull { el ->
            val s = (el as? JsonPrimitive)?.contentOrNull?.trim()?.uppercase()
            if (s in SUPPORTED_ABILITIES) JsonPrimitive(s!!) else null
        }
        map["abilities"] = JsonArray(filtered)
    } ?: map.remove("abilities")

    (map["tools"] as? JsonArray)?.let { arr ->
        val filtered = arr.mapNotNull { el ->
            val s = (el as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
            when {
                s in SUPPORTED_BUILTIN_TOOLS -> JsonPrimitive(s!!)
                el is JsonObject -> {
                    val t = (el["type"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
                    if (t in SUPPORTED_BUILTIN_TOOLS) JsonObject(mapOf("type" to JsonPrimitive(t!!))) else null
                }
                else -> null
            }
        }
        map["tools"] = JsonArray(filtered)
    } ?: map.remove("tools")

    val overwriteEl = map["providerOverwrite"]
    if (overwriteEl != null) {
        val sanitizedOverwrite = (overwriteEl as? JsonObject)?.let {
            sanitizeProviderJsonObject(it, index = index, onDiagnostic = onDiagnostic)
        }
        if (sanitizedOverwrite != null) {
            val canDecodeOverwrite = runCatching {
                JsonInstant.decodeFromJsonElement(ProviderSetting.serializer(), sanitizedOverwrite)
            }.isSuccess
            if (canDecodeOverwrite) {
                map["providerOverwrite"] = sanitizedOverwrite
            } else {
                map.remove("providerOverwrite")
                onDiagnostic?.invoke("[providers] dropped malformed providerOverwrite on model index=$index")
            }
        } else {
            map.remove("providerOverwrite")
            onDiagnostic?.invoke("[providers] dropped non-object providerOverwrite on model index=$index")
        }
    }

    return JsonObject(map)
}

internal fun sanitizeProviderJsonObject(
    rawObj: JsonObject,
    index: Int = 0,
    onDiagnostic: ((String) -> Unit)? = null,
): JsonObject? {
    val migratedObj = migrateProviderQuotaQuery(rawObj) as? JsonObject ?: rawObj
    val map = LinkedHashMap<String, JsonElement>()
    for ((k, v) in migratedObj) {
        if (v !is JsonNull) {
            map[k] = v
        }
    }

    val rawType = (map["type"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
    val resolvedType = when {
        rawType in SUPPORTED_PROVIDER_TYPES -> rawType!!
        rawType == "anthropic" -> "claude"
        rawType == "gemini" || rawType == "vertex" || rawType == "vertexai" -> "google"
        rawType == "openai-compatible" || rawType == "custom" -> "openai"
        rawType == null -> when {
            "vertexAI" in map || "serviceAccountEmail" in map || "projectId" in map -> "google"
            "promptCaching" in map || "promptCacheTtl" in map -> "claude"
            "credential" in map -> "chatgpt"
            "baseUrl" in map || "apiKey" in map || "models" in map -> "openai"
            else -> null
        }
        else -> null
    }
    if (resolvedType == null) {
        onDiagnostic?.invoke("[providers] skipped provider at index=$index: unsupported type='${rawType ?: "missing"}'")
        return null
    }
    map["type"] = JsonPrimitive(resolvedType)

    val name = (map["name"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        ?: resolvedType.replaceFirstChar { it.uppercase() }
    map["name"] = JsonPrimitive(name)

    val rawId = (map["id"] as? JsonPrimitive)?.contentOrNull
    val validId = parseUuidOrNull(rawId) ?: deterministicUuid("provider:$resolvedType:$name:$index")
    map["id"] = JsonPrimitive(validId.toString())

    val rawModels = map["models"]
    if (rawModels is JsonArray) {
        val validModels = ArrayList<JsonElement>(rawModels.size)
        rawModels.forEachIndexed { mIdx, mEl ->
            val mObj = mEl as? JsonObject
            if (mObj == null) {
                onDiagnostic?.invoke("[providers] skipped non-object model at providerIndex=$index modelIndex=$mIdx")
                return@forEachIndexed
            }
            val sanitizedModel = sanitizeModelJsonObject(mObj, mIdx, onDiagnostic)
            val decodedModel = runCatching {
                JsonInstant.decodeFromJsonElement(Model.serializer(), sanitizedModel)
            }.onFailure { err ->
                onDiagnostic?.invoke(
                    "[providers] skipped malformed model at providerIndex=$index modelIndex=$mIdx error=${err.javaClass.simpleName}"
                )
            }.getOrNull()
            if (decodedModel != null) {
                validModels.add(sanitizedModel)
            }
        }
        map["models"] = JsonArray(validModels)
    } else if (rawModels != null) {
        map.remove("models")
    }

    if (resolvedType == "claude") {
        val rawTtl = (map["promptCacheTtl"] as? JsonPrimitive)?.contentOrNull?.trim()
        if (rawTtl != null && rawTtl != "5m" && rawTtl != "1h") {
            map["promptCacheTtl"] = JsonPrimitive("5m")
        }
    }

    if (map["customHeaders"] !is JsonArray) {
        map.remove("customHeaders")
    }
    if (map["quotaQuery"] != null && map["quotaQuery"] !is JsonObject) {
        map.remove("quotaQuery")
    }

    return JsonObject(map)
}

/**
 * 逐条容错解码提供商列表（Task C 核心根因修复）：
 * - 先幂等执行 `migrateProviderQuotaQuery`（兼容升级前未跑完 V5 迁移或备份导入的旧 `balanceOption` 字段）；
 * - 逐元素独立解码 `ProviderSetting` 与其内部 `models`：单条损坏、未知 discriminator、非法 UUID 或损坏的 `providerOverwrite`
 *   只跳过故障项并记录脱敏分类日志（绝不打印 `apiKey` / `accessToken` / `privateKey`），其余合法提供商 100% 保留。
 */
internal fun sanitizeProviderLogSummary(message: String): String {
    return message
        .replace(Regex("(apiKey|accessToken|refreshToken|idToken|privateKey|secretKey|jwt|password)\\s*[:=]\\s*[^,\\s}\\]]+", RegexOption.IGNORE_CASE), "$1=***")
        .replace(Regex("Bearer\\s+[A-Za-z0-9._\\-]+", RegexOption.IGNORE_CASE), "Bearer ***")
        .replace(Regex("sk-[A-Za-z0-9._\\-]{6,}"), "sk-***")
}

internal fun sanitizeProviderLogSummary(
    rawObj: JsonObject,
    index: Int,
    reason: String,
): String {
    val rawType = (rawObj["type"] as? JsonPrimitive)?.contentOrNull?.trim() ?: "missing"
    val rawId = (rawObj["id"] as? JsonPrimitive)?.contentOrNull?.trim() ?: "missing"
    val rawName = (rawObj["name"] as? JsonPrimitive)?.contentOrNull?.trim() ?: "unnamed"
    val redactedKeys = rawObj.keys.filter { key ->
        val lower = key.lowercase()
        lower.contains("key") || lower.contains("token") || lower.contains("secret") ||
            lower.contains("password") || lower.contains("credential") || lower.contains("jwt")
    }.sorted()
    val redactedSummary = if (redactedKeys.isEmpty()) "none" else redactedKeys.joinToString(",") { "$it=<REDACTED>" }
    return "[providers] index=$index type=$rawType id=$rawId name=$rawName reason=$reason redacted=[$redactedSummary]"
}

internal fun decodeProvidersResilient(
    rawJson: String?,
    json: Json = JsonInstant,
    onCorruptBackup: ((String) -> Unit)? = null,
    onDiagnostic: ((String) -> Unit)? = null,
): List<ProviderSetting> {
    val text = rawJson?.trim().orEmpty()
    if (text.isEmpty() || text == "[]") return emptyList()

    val logDiag: (String) -> Unit = { msg ->
        val safeMsg = sanitizeProviderLogSummary(msg)
        onDiagnostic?.invoke(safeMsg)
        runCatching { Log.w(TAG, safeMsg) }
        runCatching { TavernRuntimeManager.appendLog("warn", safeMsg) }
    }

    val root = runCatching { json.parseToJsonElement(text) }.getOrElse { err ->
        onCorruptBackup?.invoke(text)
        logDiag("[providers] top-level JSON parse failed: category=${err.javaClass.simpleName}")
        return emptyList()
    }
    val array = root as? JsonArray ?: run {
        onCorruptBackup?.invoke(text)
        logDiag("[providers] top-level JSON is not an array: actual=${root::class.simpleName}")
        return emptyList()
    }

    val result = ArrayList<ProviderSetting>(array.size)
    var skippedCount = 0
    array.forEachIndexed { index, element ->
        val obj = element as? JsonObject
        if (obj == null) {
            skippedCount++
            logDiag("[providers] skipped non-object provider record at index=$index")
            return@forEachIndexed
        }
        val sanitized = sanitizeProviderJsonObject(obj, index, logDiag)
        if (sanitized == null) {
            skippedCount++
            logDiag(sanitizeProviderLogSummary(obj, index, "unsupported_or_malformed_object"))
            return@forEachIndexed
        }
        val decoded = runCatching {
            json.decodeFromJsonElement(ProviderSetting.serializer(), sanitized)
        }.onFailure { err ->
            skippedCount++
            logDiag(sanitizeProviderLogSummary(obj, index, "decode_${err.javaClass.simpleName}"))
        }.getOrNull()
        if (decoded != null) {
            result.add(decoded)
        }
    }
    if (skippedCount > 0) {
        onCorruptBackup?.invoke(text)
        logDiag("[providers] resilient decode summary: total=${array.size} valid=${result.size} skipped=$skippedCount")
    }
    return result
}

private inline fun <reified T> decodeListResilient(
    rawJson: String?,
    fieldName: String,
    json: Json = JsonInstant,
): List<T> {
    val text = rawJson?.trim().orEmpty()
    if (text.isEmpty() || text == "[]") return emptyList()
    runCatching { return json.decodeFromString<List<T>>(text) }
    val arr = runCatching { json.parseToJsonElement(text) as? JsonArray }.getOrNull() ?: return emptyList()
    val out = ArrayList<T>(arr.size)
    arr.forEachIndexed { idx, el ->
        runCatching {
            out.add(json.decodeFromString<T>(el.toString()))
        }.onFailure { err ->
            runCatching {
                Log.w(TAG, "[$fieldName] skipped malformed element at index=$idx (${err.javaClass.simpleName})")
            }
        }
    }
    return out
}

private inline fun <reified T> decodeObjectOrDefault(
    rawJson: String?,
    defaultValue: T,
    json: Json = JsonInstant,
): T {
    val text = rawJson?.trim().orEmpty()
    if (text.isEmpty()) return defaultValue
    return runCatching { json.decodeFromString<T>(text) }.getOrDefault(defaultValue)
}

@Volatile
private var settingsDataStore: DataStore<Preferences>? = null

// 进程内单例, 同一文件只能存在一个 DataStore 实例
private val Context.settingsStore: DataStore<Preferences>
    get() = settingsDataStore ?: synchronized(SettingsStore::class) {
        settingsDataStore ?: createSettingsDataStore(applicationContext).also { settingsDataStore = it }
    }

private fun createSettingsDataStore(context: Context): DataStore<Preferences> {
    val file = context.preferencesDataStoreFile(SETTINGS_STORE_NAME)
    return PreferenceDataStoreFactory.create(
        corruptionHandler = ReplaceFileCorruptionHandler { exception ->
            // 文件已损坏无法解析, 先留一份原文件用于排查/抢救, 再重建为空
            Log.e(TAG, "Settings datastore corrupted, resetting", exception)
            runCatching {
                file.copyTo(File(file.parentFile, "${file.name}.corrupt-${System.currentTimeMillis()}"))
            }.onFailure {
                Log.e(TAG, "Failed to backup corrupted settings file", it)
            }
            emptyPreferences()
        },
        migrations = listOf(
            PreferenceStoreV1Migration(),
            PreferenceStoreV2Migration(),
            PreferenceStoreV3Migration(),
            PreferenceStoreV4Migration(),
            PreferenceStoreV5Migration(),
            PreferenceStoreV6Migration(),
        ),
        produceFile = { file },
    )
}

/**
 * 设置仓库。
 *
 * 主构造函数接收 [DataStore]，用于单测注入内存 / 带闸门的假盘；
 * 生产代码走 [SettingsStore] 的 (Context, AppScope) 重载。
 */
class SettingsStore internal constructor(
    private val dataStore: DataStore<Preferences>,
    private val scope: CoroutineScope,
) : KoinComponent {
    constructor(context: Context, scope: AppScope) : this(context.settingsStore, scope)

    companion object {
        // 版本号
        val VERSION = intPreferencesKey("data_version")

        // UI设置
        val DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val ENABLE_WEB_SEARCH = booleanPreferencesKey("enable_web_search")
        val THEME_ID = stringPreferencesKey("theme_id")
        val CUSTOM_THEMES = stringPreferencesKey("custom_themes")
        val DISPLAY_SETTING = stringPreferencesKey("display_setting")
        /** [v225 F2] 消息样式（MessageStyleSetting）。v222~v224 漏读漏写 -> 值被默认值覆盖。 */
        val MESSAGE_STYLE = stringPreferencesKey(MESSAGE_STYLE_KEY_NAME)
        val NETWORK_SETTING = stringPreferencesKey("network_setting")
        val DEVELOPER_MODE = booleanPreferencesKey("developer_mode")

        // 模型选择
        val FAVORITE_MODELS = stringPreferencesKey("favorite_models")
        val SELECT_MODEL = stringPreferencesKey("chat_model")
        val FAST_MODEL = stringPreferencesKey("fast_model")
        val TITLE_MODEL = stringPreferencesKey("title_model")
        val FAST_MODEL_REASONING_LEVEL = stringPreferencesKey("fast_model_reasoning_level")
        val MEMORY_MODEL = stringPreferencesKey("memory_model")
        val MEMORY_MODEL_REASONING_LEVEL = stringPreferencesKey("memory_model_reasoning_level")
        val TRANSLATE_MODEL = stringPreferencesKey("translate_model")
        val ENABLE_SUGGESTION = booleanPreferencesKey("enable_suggestion")
        val SUGGESTION_MODEL = stringPreferencesKey("suggestion_model")
        val IMAGE_GENERATION_MODEL = stringPreferencesKey("image_generation_model")
        val ENABLE_AUTO_TITLE = booleanPreferencesKey("enable_auto_title")
        val ENABLE_AUTO_COMPRESS = booleanPreferencesKey("enable_auto_compress")
        val AUTO_COMPRESS_THRESHOLD = floatPreferencesKey("auto_compress_threshold")
        val TITLE_PROMPT = stringPreferencesKey("title_prompt")
        val TRANSLATION_PROMPT = stringPreferencesKey("translation_prompt")
        val TRANSLATE_THINKING_BUDGET = intPreferencesKey("translate_thinking_budget")
        val TRANSLATE_TARGET_LANGUAGE = stringPreferencesKey("translate_target_language")
        val UPLOAD_S3_CONFIG = stringPreferencesKey("upload_s3_config")
        val MEDIA_GENERATION_PROVIDERS = stringPreferencesKey("media_generation_providers")
        val SUGGESTION_PROMPT = stringPreferencesKey("suggestion_prompt")
        val OCR_MODEL = stringPreferencesKey("ocr_model")
        val OCR_PROMPT = stringPreferencesKey("ocr_prompt")
        val COMPRESS_MODEL = stringPreferencesKey("compress_model")
        val COMPRESS_PROMPT = stringPreferencesKey("compress_prompt")
        val EMBEDDING_MODEL = stringPreferencesKey("embedding_model")
        val KB_INJECTION_SETTINGS = stringPreferencesKey("kb_injection_settings")

        // 提供商
        val PROVIDERS = stringPreferencesKey("providers")
        val PROVIDERS_CORRUPT_BACKUP = stringPreferencesKey("providers_corrupt_backup")

        // 助手
        val SELECT_ASSISTANT = stringPreferencesKey("select_assistant")
        val ASSISTANTS = stringPreferencesKey("assistants")
        val ASSISTANT_TAGS = stringPreferencesKey("assistant_tags")

        // 搜索
        val SEARCH_SERVICES = stringPreferencesKey("search_services")
        val SEARCH_COMMON = stringPreferencesKey("search_common")
        val SEARCH_SELECTED = intPreferencesKey("search_selected")

        // MCP
        val MCP_SERVERS = stringPreferencesKey("mcp_servers")

        // WebDAV
        val WEBDAV_CONFIG = stringPreferencesKey("webdav_config")

        // S3
        val S3_CONFIG = stringPreferencesKey("s3_config")

        // TTS
        val TTS_PROVIDERS = stringPreferencesKey("tts_providers")
        val SELECTED_TTS_PROVIDER = stringPreferencesKey("selected_tts_provider")
        val DEFAULT_TTS_PLAYBACK_SPEED = floatPreferencesKey("default_tts_playback_speed")

        // ASR
        val ASR_PROVIDERS = stringPreferencesKey("asr_providers")
        val SELECTED_ASR_PROVIDER = stringPreferencesKey("selected_asr_provider")

        // Web Server
        val WEB_SERVER_ENABLED = booleanPreferencesKey("web_server_enabled")
        val WEB_SERVER_PORT = intPreferencesKey("web_server_port")
        val WEB_SERVER_JWT_ENABLED = booleanPreferencesKey("web_server_jwt_enabled")
        val WEB_SERVER_ACCESS_PASSWORD = stringPreferencesKey("web_server_access_password")
        val WEB_SERVER_LOCALHOST_ONLY = booleanPreferencesKey("web_server_localhost_only")

        // 提示词注入
        val MODE_INJECTIONS = stringPreferencesKey("mode_injections")
        val PROMPT_INJECTIONS = stringPreferencesKey("prompt_injections")
        val TAVERN_PRESETS = stringPreferencesKey("tavern_presets")
        val TAVERN_GLOBAL_SCRIPTS = stringPreferencesKey("tavern_global_scripts")
        val TAVERN_GLOBAL_SCRIPTS_ENABLED = booleanPreferencesKey("tavern_global_scripts_enabled")
        val TAVERN_PRESET_SCRIPTS = stringPreferencesKey("tavern_preset_scripts")
        val TAVERN_THIRD_PARTY_DISABLED = stringPreferencesKey("tavern_third_party_disabled")
        val TAVERN_EXTENSION_SETTINGS = stringPreferencesKey("tavern_extension_settings")
        val LOREBOOKS = stringPreferencesKey("lorebooks")
        val REGEX_SCRIPTS = stringPreferencesKey("regex_scripts")
        val WORLD_INFO_BUDGET = intPreferencesKey("world_info_budget")
        val WORLD_INFO_BUDGET_CAP = intPreferencesKey("world_info_budget_cap")
        val WORLD_INFO_MIN_ACTIVATIONS = intPreferencesKey("world_info_min_activations")
        val WORLD_INFO_MIN_ACTIVATIONS_DEPTH_MAX = intPreferencesKey("world_info_min_activations_depth_max")
        val WORLD_INFO_RECURSIVE = booleanPreferencesKey("world_info_recursive")
        val WORLD_INFO_MAX_RECURSION_STEPS = intPreferencesKey("world_info_max_recursion_steps")
        val WORLD_INFO_DEPTH = intPreferencesKey("world_info_depth")
        val WORLD_INFO_CHARACTER_STRATEGY = intPreferencesKey("world_info_character_strategy")
        val WORLD_INFO_OVERFLOW_ALERT = booleanPreferencesKey("world_info_overflow_alert")
        val WORLD_INFO_USE_GROUP_SCORING = booleanPreferencesKey("world_info_use_group_scoring")
        val QUICK_MESSAGES = stringPreferencesKey("quick_messages")
        val MACRO_GLOBAL_VARIABLES = stringPreferencesKey("macro_global_variables")
        val MACRO_CHAT_VARIABLES = stringPreferencesKey("macro_chat_variables")
        val DEEPSEEK_CACHE_OPTIMIZATION = booleanPreferencesKey("deepseek_cache_optimization")
        val TAVERN_EJS_RENDERING = booleanPreferencesKey("tavern_ejs_rendering")

        // 备份提醒
        val BACKUP_REMINDER_CONFIG = stringPreferencesKey("backup_reminder_config")

        // GitHub
        val GITHUB_TOKEN = stringPreferencesKey("github_token")

        // 统计
        val LAUNCH_COUNT = intPreferencesKey("launch_count")

        // 赞助提醒
        val SPONSOR_ALERT_DISMISSED_AT = intPreferencesKey("sponsor_alert_dismissed_at")

        // 人设 & 导演备注
        val PERSONAS = stringPreferencesKey("personas")
        val ACTIVE_PERSONA_ID = stringPreferencesKey("active_persona_id")
        val AUTHOR_NOTE = stringPreferencesKey("author_note")
        val AUTHOR_NOTE_ENABLED = booleanPreferencesKey("author_note_enabled")
        val AUTHOR_NOTE_POSITION = stringPreferencesKey("author_note_position")
        val AUTHOR_NOTE_DEPTH = intPreferencesKey("author_note_depth")
        val AUTHOR_NOTE_ROLE = stringPreferencesKey("author_note_role")
        val AUTHOR_NOTE_INTERVAL = intPreferencesKey("author_note_interval")
        val GROUP_CHATS = stringPreferencesKey("group_chats")

        // [v240 W3] Character Expressions（立绘）
        val EXPRESSION_ENABLED = booleanPreferencesKey("expression_enabled")
        val EXPRESSION_CLASSIFIER = stringPreferencesKey("expression_classifier")
        val EXPRESSION_FALLBACK_LABEL = stringPreferencesKey("expression_fallback_label")

        // [v240 W5] 真 tokenizer 模式
        val TOKENIZER_MODE = stringPreferencesKey("tokenizer_mode")

        internal suspend fun restoreBeforeInitialization(
            context: Context,
            settings: Settings,
            launchCount: Int = settings.launchCount,
        ) {
            require(!settings.init) { "Cannot restore uninitialized settings" }
            persistSettings(context.settingsStore, settings.copy(launchCount = launchCount))
        }

        private suspend fun persistSettings(
            dataStore: DataStore<Preferences>,
            settings: Settings,
            previous: Settings? = null,
            forceKeys: Set<Preferences.Key<*>> = emptySet(),
        ) {
            dataStore.edit { preferences ->
                fun <T> putIfChanged(key: Preferences.Key<T>, value: T, prevValue: T?) {
                    if (previous == null || key in forceKeys || value != prevValue) {
                        preferences[key] = value
                    }
                }
                fun putNullableStringIfChanged(key: Preferences.Key<String>, value: String?, prevValue: String?) {
                    if (previous == null || key in forceKeys || value != prevValue) {
                        if (value != null) preferences[key] = value else preferences.remove(key)
                    }
                }
                fun <T> putEncodedIfChanged(
                    key: Preferences.Key<String>,
                    value: T,
                    prevValue: T?,
                    encode: (T) -> String,
                ) {
                    if (previous == null || key in forceKeys || value != prevValue) {
                        preferences[key] = encode(value)
                    }
                }

                putIfChanged(DYNAMIC_COLOR, settings.dynamicColor, previous?.dynamicColor)
                putIfChanged(ENABLE_WEB_SEARCH, settings.enableWebSearch, previous?.enableWebSearch)
                putIfChanged(THEME_ID, settings.themeId, previous?.themeId)
                putEncodedIfChanged(CUSTOM_THEMES, settings.customThemes, previous?.customThemes) { JsonInstant.encodeToString(it) }
                putIfChanged(DEVELOPER_MODE, settings.developerMode, previous?.developerMode)
                putEncodedIfChanged(DISPLAY_SETTING, settings.displaySetting, previous?.displaySetting) { JsonInstant.encodeToString(it) }
                putEncodedIfChanged(MESSAGE_STYLE, settings.messageStyle, previous?.messageStyle) { encodeMessageStyle(it) }

                putEncodedIfChanged(FAVORITE_MODELS, settings.favoriteModels, previous?.favoriteModels) { JsonInstant.encodeToString(it) }
                putIfChanged(SELECT_MODEL, settings.chatModelId.toString(), previous?.chatModelId?.toString())
                putIfChanged(FAST_MODEL, settings.fastModelId.toString(), previous?.fastModelId?.toString())
                putIfChanged(FAST_MODEL_REASONING_LEVEL, settings.fastModelReasoningLevel.name, previous?.fastModelReasoningLevel?.name)
                putNullableStringIfChanged(TITLE_MODEL, settings.titleModelId?.toString(), previous?.titleModelId?.toString())
                putIfChanged(TRANSLATE_MODEL, settings.translateModeId.toString(), previous?.translateModeId?.toString())
                putIfChanged(ENABLE_SUGGESTION, settings.enableSuggestion, previous?.enableSuggestion)
                putIfChanged(DEEPSEEK_CACHE_OPTIMIZATION, settings.deepseekCacheOptimization, previous?.deepseekCacheOptimization)
                putIfChanged(TAVERN_EJS_RENDERING, settings.tavernEjsRendering, previous?.tavernEjsRendering)
                putNullableStringIfChanged(SUGGESTION_MODEL, settings.suggestionModelId?.toString(), previous?.suggestionModelId?.toString())
                putIfChanged(IMAGE_GENERATION_MODEL, settings.imageGenerationModelId.toString(), previous?.imageGenerationModelId?.toString())
                putIfChanged(ENABLE_AUTO_TITLE, settings.enableAutoTitle, previous?.enableAutoTitle)
                putIfChanged(ENABLE_AUTO_COMPRESS, settings.enableAutoCompress, previous?.enableAutoCompress)
                putIfChanged(AUTO_COMPRESS_THRESHOLD, settings.autoCompressThreshold, previous?.autoCompressThreshold)
                putIfChanged(TITLE_PROMPT, settings.titlePrompt, previous?.titlePrompt)
                putIfChanged(TRANSLATION_PROMPT, settings.translatePrompt, previous?.translatePrompt)
                putIfChanged(TRANSLATE_THINKING_BUDGET, settings.translateThinkingBudget, previous?.translateThinkingBudget)
                putIfChanged(TRANSLATE_TARGET_LANGUAGE, settings.translateTargetLanguage, previous?.translateTargetLanguage)
                putIfChanged(SUGGESTION_PROMPT, settings.suggestionPrompt, previous?.suggestionPrompt)
                putIfChanged(OCR_MODEL, settings.ocrModelId.toString(), previous?.ocrModelId?.toString())
                putIfChanged(OCR_PROMPT, settings.ocrPrompt, previous?.ocrPrompt)
                putIfChanged(COMPRESS_MODEL, settings.compressModelId.toString(), previous?.compressModelId?.toString())
                putIfChanged(COMPRESS_PROMPT, settings.compressPrompt, previous?.compressPrompt)
                putNullableStringIfChanged(EMBEDDING_MODEL, settings.embeddingModelId?.toString(), previous?.embeddingModelId?.toString())
                putEncodedIfChanged(KB_INJECTION_SETTINGS, settings.kbInjectionSettings, previous?.kbInjectionSettings) { JsonInstant.encodeToString(it) }

                putEncodedIfChanged(PROVIDERS, settings.providers, previous?.providers) { JsonInstant.encodeToString(it) }

                putEncodedIfChanged(ASSISTANTS, settings.assistants, previous?.assistants) { JsonInstant.encodeToString(it) }
                putIfChanged(SELECT_ASSISTANT, settings.assistantId.toString(), previous?.assistantId?.toString())
                putEncodedIfChanged(ASSISTANT_TAGS, settings.assistantTags, previous?.assistantTags) { JsonInstant.encodeToString(it) }

                putEncodedIfChanged(SEARCH_SERVICES, settings.searchServices, previous?.searchServices) { JsonInstant.encodeToString(it) }
                putEncodedIfChanged(SEARCH_COMMON, settings.searchCommonOptions, previous?.searchCommonOptions) { JsonInstant.encodeToString(it) }
                val clampedSearch = settings.searchServiceSelected.coerceIn(0, (settings.searchServices.size - 1).coerceAtLeast(0))
                putIfChanged(SEARCH_SELECTED, clampedSearch, previous?.searchServiceSelected)

                putEncodedIfChanged(MCP_SERVERS, settings.mcpServers, previous?.mcpServers) { JsonInstant.encodeToString(it) }
                putEncodedIfChanged(WEBDAV_CONFIG, settings.webDavConfig, previous?.webDavConfig) { JsonInstant.encodeToString(it) }
                putEncodedIfChanged(S3_CONFIG, settings.s3Config, previous?.s3Config) { JsonInstant.encodeToString(it) }
                putEncodedIfChanged(UPLOAD_S3_CONFIG, settings.uploadS3Config, previous?.uploadS3Config) { JsonInstant.encodeToString(it) }
                putEncodedIfChanged(MEDIA_GENERATION_PROVIDERS, settings.mediaGenerationProviders, previous?.mediaGenerationProviders) { JsonInstant.encodeToString(it) }
                putEncodedIfChanged(TTS_PROVIDERS, settings.ttsProviders, previous?.ttsProviders) { JsonInstant.encodeToString(it) }
                putIfChanged(SELECTED_TTS_PROVIDER, settings.selectedTTSProviderId.toString(), previous?.selectedTTSProviderId?.toString())
                val clampedTts = settings.defaultTTSPlaybackSpeed.coerceIn(0.5f, 2.0f)
                putIfChanged(DEFAULT_TTS_PLAYBACK_SPEED, clampedTts, previous?.defaultTTSPlaybackSpeed)
                putEncodedIfChanged(ASR_PROVIDERS, settings.asrProviders, previous?.asrProviders) { JsonInstant.encodeToString(it) }
                putNullableStringIfChanged(SELECTED_ASR_PROVIDER, settings.selectedASRProviderId?.toString(), previous?.selectedASRProviderId?.toString())
                putEncodedIfChanged(MODE_INJECTIONS, settings.modeInjections, previous?.modeInjections) { JsonInstant.encodeToString(it) }
                putEncodedIfChanged(PROMPT_INJECTIONS, settings.promptInjections, previous?.promptInjections) { JsonInstant.encodeToString(it) }
                putIfChanged(TAVERN_PRESETS, settings.tavernPresets, previous?.tavernPresets)
                putIfChanged(TAVERN_GLOBAL_SCRIPTS, settings.tavernGlobalScripts, previous?.tavernGlobalScripts)
                putIfChanged(TAVERN_GLOBAL_SCRIPTS_ENABLED, settings.tavernGlobalScriptsEnabled, previous?.tavernGlobalScriptsEnabled)
                putIfChanged(TAVERN_PRESET_SCRIPTS, settings.tavernPresetScripts, previous?.tavernPresetScripts)
                putEncodedIfChanged(TAVERN_THIRD_PARTY_DISABLED, settings.tavernThirdPartyDisabled, previous?.tavernThirdPartyDisabled) { JsonInstant.encodeToString(it) }
                putIfChanged(TAVERN_EXTENSION_SETTINGS, settings.tavernExtensionSettings, previous?.tavernExtensionSettings)
                putEncodedIfChanged(LOREBOOKS, settings.lorebooks, previous?.lorebooks) { JsonInstant.encodeToString(it) }
                putEncodedIfChanged(REGEX_SCRIPTS, settings.regexScripts, previous?.regexScripts) { JsonInstant.encodeToString(it) }
                putIfChanged(WORLD_INFO_BUDGET, settings.worldInfoBudget, previous?.worldInfoBudget)
                putIfChanged(WORLD_INFO_BUDGET_CAP, settings.worldInfoBudgetCap, previous?.worldInfoBudgetCap)
                putIfChanged(WORLD_INFO_MIN_ACTIVATIONS, settings.worldInfoMinActivations, previous?.worldInfoMinActivations)
                putIfChanged(WORLD_INFO_MIN_ACTIVATIONS_DEPTH_MAX, settings.worldInfoMinActivationsDepthMax, previous?.worldInfoMinActivationsDepthMax)
                putIfChanged(WORLD_INFO_RECURSIVE, settings.worldInfoRecursive, previous?.worldInfoRecursive)
                putIfChanged(WORLD_INFO_MAX_RECURSION_STEPS, settings.worldInfoMaxRecursionSteps, previous?.worldInfoMaxRecursionSteps)
                putIfChanged(WORLD_INFO_DEPTH, settings.worldInfoDepth, previous?.worldInfoDepth)
                putIfChanged(WORLD_INFO_CHARACTER_STRATEGY, settings.worldInfoCharacterStrategy, previous?.worldInfoCharacterStrategy)
                putIfChanged(WORLD_INFO_OVERFLOW_ALERT, settings.worldInfoOverflowAlert, previous?.worldInfoOverflowAlert)
                putIfChanged(WORLD_INFO_USE_GROUP_SCORING, settings.worldInfoUseGroupScoring, previous?.worldInfoUseGroupScoring)
                putEncodedIfChanged(QUICK_MESSAGES, settings.quickMessages, previous?.quickMessages) { JsonInstant.encodeToString(it) }
                putIfChanged(WEB_SERVER_ENABLED, settings.webServerEnabled, previous?.webServerEnabled)
                putIfChanged(WEB_SERVER_PORT, settings.webServerPort, previous?.webServerPort)
                putIfChanged(WEB_SERVER_JWT_ENABLED, settings.webServerJwtEnabled, previous?.webServerJwtEnabled)
                putIfChanged(WEB_SERVER_ACCESS_PASSWORD, settings.webServerAccessPassword, previous?.webServerAccessPassword)
                putIfChanged(WEB_SERVER_LOCALHOST_ONLY, settings.webServerLocalhostOnly, previous?.webServerLocalhostOnly)
                putIfChanged(GITHUB_TOKEN, settings.githubToken, previous?.githubToken)
                putEncodedIfChanged(BACKUP_REMINDER_CONFIG, settings.backupReminderConfig, previous?.backupReminderConfig) { JsonInstant.encodeToString(it) }
                putIfChanged(LAUNCH_COUNT, settings.launchCount, previous?.launchCount)
                putIfChanged(SPONSOR_ALERT_DISMISSED_AT, settings.sponsorAlertDismissedAt, previous?.sponsorAlertDismissedAt)
                putEncodedIfChanged(PERSONAS, settings.personas, previous?.personas) { JsonInstant.encodeToString(it) }
                putNullableStringIfChanged(ACTIVE_PERSONA_ID, settings.activePersonaId?.toString(), previous?.activePersonaId?.toString())
                putIfChanged(AUTHOR_NOTE, settings.authorNote, previous?.authorNote)
                putIfChanged(AUTHOR_NOTE_ENABLED, settings.authorNoteEnabled, previous?.authorNoteEnabled)
                putIfChanged(AUTHOR_NOTE_POSITION, settings.authorNotePosition.name, previous?.authorNotePosition?.name)
                putIfChanged(AUTHOR_NOTE_DEPTH, settings.authorNoteDepth, previous?.authorNoteDepth)
                putIfChanged(AUTHOR_NOTE_ROLE, settings.authorNoteRole.name, previous?.authorNoteRole?.name)
                putIfChanged(AUTHOR_NOTE_INTERVAL, settings.authorNoteInterval, previous?.authorNoteInterval)
                putIfChanged(EXPRESSION_ENABLED, settings.expressionEnabled, previous?.expressionEnabled)
                putIfChanged(EXPRESSION_CLASSIFIER, settings.expressionClassifier.name.lowercase(), previous?.expressionClassifier?.name?.lowercase())
                putIfChanged(EXPRESSION_FALLBACK_LABEL, settings.expressionFallbackLabel, previous?.expressionFallbackLabel)
                val tokMode = when (settings.tokenizerMode) {
                    TokenizerMode.OFF -> "off"
                    TokenizerMode.CL100K -> "cl100k"
                    TokenizerMode.O200K -> "o200k"
                }
                val prevTokMode = previous?.tokenizerMode?.let {
                    when (it) {
                        TokenizerMode.OFF -> "off"
                        TokenizerMode.CL100K -> "cl100k"
                        TokenizerMode.O200K -> "o200k"
                    }
                }
                putIfChanged(TOKENIZER_MODE, tokMode, prevTokMode)
                putEncodedIfChanged(GROUP_CHATS, settings.groupChats, previous?.groupChats) { JsonInstant.encodeToString(it) }
                putEncodedIfChanged(MACRO_GLOBAL_VARIABLES, settings.macroGlobalVariables, previous?.macroGlobalVariables) { JsonInstant.encodeToString(it) }
                putEncodedIfChanged(MACRO_CHAT_VARIABLES, settings.macroChatVariables, previous?.macroChatVariables) { JsonInstant.encodeToString(it) }
                putEncodedIfChanged(NETWORK_SETTING, settings.networkSetting, previous?.networkSetting) { JsonInstant.encodeToString(it) }
            }
        }
    }

    // Must be declared before settingsFlowRaw and init { scope.launch { ... } }
    // so Dispatchers.Default never observes null stateLock / dirtyLoadedKeys during construction.
    private val stateLock = Any()
    private val persistMutex = Mutex()
    private val dirtyLoadedKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<Preferences.Key<*>>()
    @Volatile
    private var lastPersistedSettings: Settings? = null
    private val persistWriteSeq = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile
    private var lastFullPersistedSeq: Long = 0L

    val settingsFlowRaw = dataStore.data
        .retryWhen { cause, attempt ->
            val shouldRetry = cause is IOException && cause !is CorruptionException && attempt < READ_MAX_RETRIES
            if (shouldRetry) {
                Log.w(TAG, "Failed to read settings, retrying (${attempt + 1}/$READ_MAX_RETRIES)", cause)
                delay((100L shl attempt.toInt()).milliseconds)
            }
            shouldRetry
        }.map { preferences ->
            // 搜索服务列表与选中下标必须**同时**收敛，否则会出现「下标越界」的脏值。
            // 历史问题：写盘时 coerceIn 了，读盘时却直接 preferences[SEARCH_SELECTED] ?: 0，
            // 于是盘上留着的越界下标（例如 3）会被原样读出来。等以后搜索服务变多、
            // 这个下标重新落回范围内时，用户选中的搜索服务会莫名其妙变掉（真机 2026-11-15 排查）。
            val loadedSearchServices = decodeListResilient<SearchServiceOptions>(
                preferences[SEARCH_SERVICES], "searchServices",
            ).ifEmpty { listOf(SearchServiceOptions.DEFAULT) }
            Settings(
                favoriteModels = decodeListResilient<Uuid>(preferences[FAVORITE_MODELS], "favoriteModels"),
                chatModelId = parseUuidOrDefault(preferences[SELECT_MODEL], DEFAULT_AUTO_MODEL_ID),
                fastModelId = parseUuidOrDefault(preferences[FAST_MODEL], DEFAULT_AUTO_MODEL_ID),
                fastModelReasoningLevel = preferences[FAST_MODEL_REASONING_LEVEL]
                    ?.let { value -> ReasoningLevel.entries.find { it.name == value } }
                    ?: ReasoningLevel.AUTO,
                memoryModelId = parseUuidOrNull(preferences[MEMORY_MODEL]),
                memoryModelReasoningLevel = preferences[MEMORY_MODEL_REASONING_LEVEL]
                    ?.let { value -> ReasoningLevel.entries.find { it.name == value } }
                    ?: ReasoningLevel.AUTO,
                titleModelId = parseUuidOrNull(preferences[TITLE_MODEL]),
                translateModeId = parseUuidOrDefault(preferences[TRANSLATE_MODEL], DEFAULT_AUTO_MODEL_ID),
                enableSuggestion = preferences[ENABLE_SUGGESTION] != false,
                deepseekCacheOptimization = preferences[DEEPSEEK_CACHE_OPTIMIZATION] ?: true,
                tavernEjsRendering = preferences[TAVERN_EJS_RENDERING] ?: true,
                suggestionModelId = parseUuidOrNull(preferences[SUGGESTION_MODEL]),
                imageGenerationModelId = parseUuidOrDefault(preferences[IMAGE_GENERATION_MODEL], Uuid.random()),
                enableAutoTitle = preferences[ENABLE_AUTO_TITLE] ?: true,
                enableAutoCompress = preferences[ENABLE_AUTO_COMPRESS] ?: false,
                autoCompressThreshold = preferences[AUTO_COMPRESS_THRESHOLD] ?: 0.8f,
                titlePrompt = preferences[TITLE_PROMPT] ?: DEFAULT_TITLE_PROMPT,
                translatePrompt = preferences[TRANSLATION_PROMPT] ?: DEFAULT_TRANSLATION_PROMPT,
                translateThinkingBudget = preferences[TRANSLATE_THINKING_BUDGET] ?: 0,
                translateTargetLanguage = preferences[TRANSLATE_TARGET_LANGUAGE] ?: "zh-CN",
                suggestionPrompt = preferences[SUGGESTION_PROMPT] ?: DEFAULT_SUGGESTION_PROMPT,
                ocrModelId = parseUuidOrDefault(preferences[OCR_MODEL], Uuid.random()),
                ocrPrompt = preferences[OCR_PROMPT] ?: DEFAULT_OCR_PROMPT,
                compressModelId = parseUuidOrDefault(preferences[COMPRESS_MODEL], DEFAULT_AUTO_MODEL_ID),
                compressPrompt = preferences[COMPRESS_PROMPT] ?: DEFAULT_COMPRESS_PROMPT,
                embeddingModelId = parseUuidOrNull(preferences[EMBEDDING_MODEL]),
                kbInjectionSettings = decodeObjectOrDefault(preferences[KB_INJECTION_SETTINGS], KbInjectionSettings()),
                assistantId = parseUuidOrDefault(preferences[SELECT_ASSISTANT], DEFAULT_ASSISTANT_ID),
                assistantTags = decodeListResilient<Tag>(preferences[ASSISTANT_TAGS], "assistantTags"),
                providers = decodeProvidersResilient(
                    rawJson = preferences[PROVIDERS],
                    onCorruptBackup = { corruptRaw ->
                        if (preferences[PROVIDERS_CORRUPT_BACKUP].isNullOrEmpty() && corruptRaw.isNotEmpty()) {
                            scope.launch(Dispatchers.IO) {
                                runCatching {
                                    dataStore.edit { editPrefs ->
                                        if (editPrefs[PROVIDERS_CORRUPT_BACKUP].isNullOrEmpty()) {
                                            editPrefs[PROVIDERS_CORRUPT_BACKUP] = corruptRaw
                                        }
                                    }
                                }
                            }
                        }
                    },
                ),
                assistants = decodeListResilient<Assistant>(preferences[ASSISTANTS], "assistants"),
                dynamicColor = preferences[DYNAMIC_COLOR] != false,
                enableWebSearch = preferences[ENABLE_WEB_SEARCH] != false,
                themeId = preferences[THEME_ID] ?: PresetThemes[0].id,
                customThemes = decodeListResilient<CustomTheme>(preferences[CUSTOM_THEMES], "customThemes"),
                developerMode = preferences[DEVELOPER_MODE] == true,
                displaySetting = decodeObjectOrDefault(preferences[DISPLAY_SETTING], DisplaySetting()),
                messageStyle = decodeMessageStyle(preferences[MESSAGE_STYLE]),
                networkSetting = decodeObjectOrDefault(preferences[NETWORK_SETTING], NetworkSetting()),
                searchServices = loadedSearchServices,
                searchCommonOptions = decodeObjectOrDefault(preferences[SEARCH_COMMON], SearchCommonOptions()),
                // 与写盘时同样的收敛规则，保证读出来的下标一定落在 searchServices 范围内。
                searchServiceSelected = (preferences[SEARCH_SELECTED] ?: 0)
                    .coerceIn(0, (loadedSearchServices.size - 1).coerceAtLeast(0))
                    .also { clamped ->
                        val raw = preferences[SEARCH_SELECTED]
                        if (raw != null && raw != clamped) dirtyLoadedKeys.add(SEARCH_SELECTED)
                    },
                mcpServers = decodeListResilient<McpServerConfig>(preferences[MCP_SERVERS], "mcpServers"),
                webDavConfig = decodeObjectOrDefault(preferences[WEBDAV_CONFIG], WebDavConfig()),
                s3Config = decodeObjectOrDefault(preferences[S3_CONFIG], S3Config()),
                uploadS3Config = decodeObjectOrDefault(preferences[UPLOAD_S3_CONFIG], S3Config()),
                mediaGenerationProviders = decodeListResilient<MediaGenerationProviderSetting>(
                    preferences[MEDIA_GENERATION_PROVIDERS],
                    "mediaGenerationProviders",
                ),
                ttsProviders = decodeListResilient<TTSProviderSetting>(preferences[TTS_PROVIDERS], "ttsProviders"),
                selectedTTSProviderId = parseUuidOrDefault(preferences[SELECTED_TTS_PROVIDER], DEFAULT_SYSTEM_TTS_ID),
                defaultTTSPlaybackSpeed = (preferences[DEFAULT_TTS_PLAYBACK_SPEED]?.coerceIn(0.5f, 2.0f) ?: 1.0f)
                    .also { clamped ->
                        val raw = preferences[DEFAULT_TTS_PLAYBACK_SPEED]
                        if (raw != null && raw != clamped) dirtyLoadedKeys.add(DEFAULT_TTS_PLAYBACK_SPEED)
                    },
                asrProviders = decodeListResilient<ASRProviderSetting>(preferences[ASR_PROVIDERS], "asrProviders"),
                selectedASRProviderId = parseUuidOrNull(preferences[SELECTED_ASR_PROVIDER]),
                // 首次安装时 MODE_INJECTIONS 这个 key 还不存在，decodeListResilient(null) 返回空列表。
                // 但 Settings.modeInjections 的默认值是 DEFAULT_MODE_INJECTIONS（内置 Learning Mode），
                // 所以这里必须用「key 不存在」来区分「用户主动清空」和「从没写过」：
                //   - key 不存在 → 给内置默认值（新用户能看到 Learning Mode）
                //   - key 存在但为 "[]" → 尊重用户清空（不能又塞回去）
                modeInjections = if (preferences.contains(MODE_INJECTIONS)) {
                    decodeListResilient<PromptInjection.ModeInjection>(preferences[MODE_INJECTIONS], "modeInjections")
                } else {
                    DEFAULT_MODE_INJECTIONS
                },
                promptInjections = decodeListResilient<PromptInjection.ModeInjection>(preferences[PROMPT_INJECTIONS], "promptInjections"),
                tavernPresets = preferences[TAVERN_PRESETS] ?: "{}",
                tavernGlobalScripts = preferences[TAVERN_GLOBAL_SCRIPTS] ?: "[]",
                tavernGlobalScriptsEnabled = preferences[TAVERN_GLOBAL_SCRIPTS_ENABLED] ?: true,
                tavernPresetScripts = preferences[TAVERN_PRESET_SCRIPTS] ?: "{}",
                tavernThirdPartyDisabled = preferences[TAVERN_THIRD_PARTY_DISABLED]?.let {
                    runCatching { JsonInstant.decodeFromString<Set<String>>(it) }.getOrDefault(emptySet())
                } ?: emptySet(),
                tavernExtensionSettings = preferences[TAVERN_EXTENSION_SETTINGS] ?: "{}",
                lorebooks = decodeListResilient<Lorebook>(preferences[LOREBOOKS], "lorebooks"),
                regexScripts = decodeListResilient<RegexScript>(preferences[REGEX_SCRIPTS], "regexScripts"),
                worldInfoBudget = preferences[WORLD_INFO_BUDGET]?.coerceIn(0, 100) ?: 25,
                worldInfoBudgetCap = preferences[WORLD_INFO_BUDGET_CAP] ?: 0,
                worldInfoMinActivations = preferences[WORLD_INFO_MIN_ACTIVATIONS] ?: 0,
                worldInfoMinActivationsDepthMax = preferences[WORLD_INFO_MIN_ACTIVATIONS_DEPTH_MAX] ?: 0,
                worldInfoRecursive = preferences[WORLD_INFO_RECURSIVE] ?: false,
                worldInfoMaxRecursionSteps = preferences[WORLD_INFO_MAX_RECURSION_STEPS] ?: 0,
                worldInfoDepth = preferences[WORLD_INFO_DEPTH] ?: 2,
                worldInfoCharacterStrategy = preferences[WORLD_INFO_CHARACTER_STRATEGY] ?: 1,
                worldInfoOverflowAlert = preferences[WORLD_INFO_OVERFLOW_ALERT] ?: false,
                worldInfoUseGroupScoring = preferences[WORLD_INFO_USE_GROUP_SCORING] ?: false,
                quickMessages = decodeListResilient<QuickMessage>(preferences[QUICK_MESSAGES], "quickMessages"),
                webServerEnabled = preferences[WEB_SERVER_ENABLED] == true,
                webServerPort = preferences[WEB_SERVER_PORT] ?: 8080,
                webServerJwtEnabled = preferences[WEB_SERVER_JWT_ENABLED] == true,
                webServerAccessPassword = preferences[WEB_SERVER_ACCESS_PASSWORD] ?: "",
                webServerLocalhostOnly = preferences[WEB_SERVER_LOCALHOST_ONLY] == true,
                backupReminderConfig = decodeObjectOrDefault(preferences[BACKUP_REMINDER_CONFIG], BackupReminderConfig()),
                githubToken = preferences[GITHUB_TOKEN] ?: "",
                launchCount = preferences[LAUNCH_COUNT] ?: 0,
                sponsorAlertDismissedAt = preferences[SPONSOR_ALERT_DISMISSED_AT] ?: 0,
                personas = decodeListResilient<Persona>(preferences[PERSONAS], "personas").ifEmpty { DEFAULT_PERSONAS },
                activePersonaId = parseUuidOrNull(preferences[ACTIVE_PERSONA_ID]),
                authorNote = preferences[AUTHOR_NOTE] ?: "",
                authorNoteEnabled = preferences[AUTHOR_NOTE_ENABLED] ?: false,
                authorNotePosition = parseAuthorNotePosition(preferences[AUTHOR_NOTE_POSITION]),
                authorNoteDepth = preferences[AUTHOR_NOTE_DEPTH] ?: 4,
                authorNoteRole = preferences[AUTHOR_NOTE_ROLE]?.let {
                    runCatching { MessageRole.valueOf(it) }.getOrNull()
                } ?: MessageRole.SYSTEM,
                authorNoteInterval = preferences[AUTHOR_NOTE_INTERVAL] ?: 1,
                expressionEnabled = preferences[EXPRESSION_ENABLED] ?: false,
                expressionClassifier = ExpressionClassifier.parse(preferences[EXPRESSION_CLASSIFIER]),
                expressionFallbackLabel = preferences[EXPRESSION_FALLBACK_LABEL]
                    ?.takeIf { it.isNotBlank() } ?: ExpressionLabels.DEFAULT_FALLBACK,
                tokenizerMode = TokenizerMode.parse(preferences[TOKENIZER_MODE]),
                groupChats = decodeListResilient<GroupChat>(preferences[GROUP_CHATS], "groupChats"),
                macroGlobalVariables = decodeObjectOrDefault(preferences[MACRO_GLOBAL_VARIABLES], emptyMap()),
                macroChatVariables = decodeObjectOrDefault(preferences[MACRO_CHAT_VARIABLES], emptyMap()),
            )
        }
        .map {
            var providers = it.providers.ifEmpty { DEFAULT_PROVIDERS }.toMutableList()
            DEFAULT_PROVIDERS.forEach { defaultProvider ->
                if (providers.none { it.id == defaultProvider.id }) {
                    providers.add(defaultProvider.copyProvider())
                }
            }
            providers = providers.map { provider ->
                val defaultProvider = DEFAULT_PROVIDERS.find { it.id == provider.id }
                if (defaultProvider != null) {
                    provider.copyProvider(
                        builtIn = defaultProvider.builtIn,
                        description = defaultProvider.description,
                        shortDescription = defaultProvider.shortDescription,
                    )
                } else provider
            }.toMutableList()
            val assistants = it.assistants.ifEmpty { DEFAULT_ASSISTANTS }.toMutableList()
            DEFAULT_ASSISTANTS.forEach { defaultAssistant ->
                if (assistants.none { it.id == defaultAssistant.id }) {
                    assistants.add(defaultAssistant.copy())
                }
            }
            val ttsProviders = it.ttsProviders.ifEmpty { DEFAULT_TTS_PROVIDERS }.toMutableList()
            DEFAULT_TTS_PROVIDERS.forEach { defaultTTSProvider ->
                if (ttsProviders.none { provider -> provider.id == defaultTTSProvider.id }) {
                    ttsProviders.add(defaultTTSProvider.copyProvider())
                }
            }
            it.copy(
                providers = providers,
                assistants = assistants,
                ttsProviders = ttsProviders,
            )
        }
        .map { settings ->
            val validMcpServerIds = settings.mcpServers.map { it.id }.toSet()
            val validModeInjectionIds =
                (settings.modeInjections + settings.promptInjections).map { it.id }.toSet()
            val validLorebookIds = settings.lorebooks.map { it.id }.toSet()
            val validQuickMessageIds = settings.quickMessages.map { it.id }.toSet()
            val asrProviders = settings.asrProviders.distinctBy { it.id }
            settings.copy(
                providers = settings.providers.distinctBy { it.id }.map { provider ->
                    provider.copyProvider(models = provider.models.distinctBy { model -> model.id })
                },
                assistants = settings.assistants.distinctBy { it.id }.map { assistant ->
                    assistant.copy(
                        mcpServers = assistant.mcpServers.filter { serverId ->
                            serverId in validMcpServerIds
                        }.toSet(),
                        modeInjectionIds = assistant.modeInjectionIds.filter { id ->
                            id in validModeInjectionIds
                        }.toSet(),
                        lorebookIds = assistant.lorebookIds.filter { id ->
                            id in validLorebookIds
                        }.toSet(),
                        quickMessageIds = assistant.quickMessageIds.filter { id ->
                            id in validQuickMessageIds
                        }.toSet()
                    )
                },
                ttsProviders = settings.ttsProviders.distinctBy { it.id },
                asrProviders = asrProviders,
                selectedASRProviderId = settings.selectedASRProviderId
                    ?.takeIf { id -> asrProviders.any { provider -> provider.id == id } }
                    ?: asrProviders.firstOrNull()?.id,
                favoriteModels = settings.favoriteModels.filter { uuid ->
                    settings.providers.flatMap { it.models }.any { it.id == uuid }
                },
                modeInjections = settings.modeInjections.distinctBy { it.id },
                promptInjections = settings.promptInjections.distinctBy { it.id },
                lorebooks = settings.lorebooks.distinctBy { it.id },
                regexScripts = settings.regexScripts.distinctBy { it.id },
                quickMessages = settings.quickMessages.distinctBy { it.id },
            )
        }
        .onEach {
            runCatching { get<PebbleEngine>().templateCache.invalidateAll() }
        }

    private val echoGate = SettingsEchoGate()

    private fun markLocalWrite(next: Settings) {
        echoGate.mark(next)
        settingsFlow.value = next
    }

    val settingsFlow = MutableStateFlow(Settings.dummy())
    val launchCountFlow: Flow<Int> = settingsFlowRaw.map { it.launchCount }
    suspend fun awaitLoaded(): Settings = settingsFlow.first { !it.init }
    suspend fun selectAssistant(assistantId: Uuid) { updateAssistant(assistantId) }

    init {
        scope.launch {
            settingsFlowRaw
                .flowOn(Dispatchers.Default)
                .distinctUntilChanged()
                .catch { t ->
                    Log.e(TAG, "settingsFlow collect failed: ${t.javaClass.simpleName}: ${t.message}")
                    if (settingsFlow.value.init) {
                        // 兜底也要保证 awaitLoaded() 能结束等待：
                        // 即使 normalized() 本身抛异常，也必须把 init 置为 false，
                        // 否则所有依赖 awaitLoaded() 的 update()/patch() 会永远挂住。
                        settingsFlow.value = runCatching { Settings().normalized() }
                            .getOrElse { Settings().copy(init = false) }
                    }
                }
                .collect { incoming ->
                    val accepted = synchronized(stateLock) {
                        if (echoGate.accept(incoming)) {
                            if (settingsFlow.value.init && lastPersistedSettings == null) {
                                lastPersistedSettings = incoming
                            }
                            settingsFlow.value = incoming
                            true
                        } else {
                            false
                        }
                    }
                    if (!accepted) {
                        val n = echoGate.droppedCount()
                        if (n <= 3L || n % 20L == 0L) {
                            Log.d(TAG, "[a4] dropped stale DataStore echo #$n (pending local write)")
                        }
                    }
                }
        }
    }

    private suspend fun flushPendingFullPersist(mySeq: Long) {
        withContext(NonCancellable + Dispatchers.IO) {
            persistMutex.withLock {
                if (lastFullPersistedSeq >= mySeq) return@withLock
                val targetSeq = persistWriteSeq.get()
                val latest = settingsFlow.value
                if (!latest.init) {
                    val force = if (dirtyLoadedKeys.isEmpty()) emptySet() else HashSet(dirtyLoadedKeys)
                    persistSettings(
                        dataStore = dataStore,
                        settings = latest,
                        previous = lastPersistedSettings,
                        forceKeys = force,
                    )
                    if (force.isNotEmpty()) dirtyLoadedKeys.removeAll(force)
                    lastPersistedSettings = latest
                    lastFullPersistedSeq = targetSeq
                }
            }
        }
    }

    suspend fun update(settings: Settings) {
        if (settings.init) {
            Log.w(TAG, "Cannot update dummy settings")
            TavernRuntimeManager.appendLog("warn", "[settings] update rejected: dummy (init=true)")
            return
        }
        val normalized = settings.normalized()
        val previous: Settings
        val mySeq: Long
        synchronized(stateLock) {
            previous = settingsFlow.value
            markLocalWrite(normalized)
            // 必须在 markLocalWrite（更新 settingsFlow.value）之后再递增序号，
            // 保证 persister 先读 persistWriteSeq 再读 settingsFlow.value 时必然看到 >= targetSeq 的最新值。
            mySeq = persistWriteSeq.incrementAndGet()
        }
        fireSettingsEvents(previous, normalized)
        flushPendingFullPersist(mySeq)
    }

    /**
     * 基于**当前已加载**的设置做一次原子变换后写回。
     *
     * 尚未加载时先 awaitLoaded()，避免拿 dummy 覆盖盘上数据；
     * 内存变换在 stateLock 内原子执行并经引用稳定的 [normalized] 规整，杜绝并发丢写。
     */
    suspend fun update(fn: (Settings) -> Settings) {
        if (settingsFlow.value.init) awaitLoaded()
        val previous: Settings
        val next: Settings
        val mySeq: Long
        synchronized(stateLock) {
            previous = settingsFlow.value
            if (previous.init) return
            next = fn(previous).normalized()
            markLocalWrite(next)
            mySeq = persistWriteSeq.incrementAndGet()
        }
        fireSettingsEvents(previous, next)
        flushPendingFullPersist(mySeq)
    }

    /** 原子更新当前 Settings（与 [update] 共用同一套无丢写原子路径）。 */
    suspend fun patch(fn: (Settings) -> Settings) = update(fn)

    private suspend fun patchKey(
        key: Preferences.Key<String>,
        transform: (Settings) -> Settings,
        encode: (Settings) -> String,
    ): Boolean {
        val current: Settings
        val next: Settings
        synchronized(stateLock) {
            current = settingsFlow.value
            if (current.init) {
                Log.w(TAG, "Cannot update dummy settings")
                TavernRuntimeManager.appendLog("warn", "[settings] patchKey rejected: dummy (init=true) key=${key.name}")
                return false
            }
            next = transform(current).normalized()
            if (next == current) return false
            markLocalWrite(next)
            persistWriteSeq.incrementAndGet()
        }
        fireSettingsEvents(current, next)
        withContext(NonCancellable + Dispatchers.IO) {
            persistMutex.withLock {
                val latest = settingsFlow.value
                if (!latest.init) {
                    dataStore.edit { preferences ->
                        preferences[key] = encode(latest)
                    }
                    val prev = lastPersistedSettings
                    if (prev != null) {
                        lastPersistedSettings = when (key) {
                            DISPLAY_SETTING -> prev.copy(displaySetting = latest.displaySetting)
                            MESSAGE_STYLE -> prev.copy(messageStyle = latest.messageStyle)
                            else -> prev
                        }
                    }
                }
            }
        }
        return true
    }

    /** [v227 D4] 只改 [DisplaySetting]（1 个 key）。 */
    suspend fun patchDisplaySetting(transform: (DisplaySetting) -> DisplaySetting): Boolean =
        patchKey(
            key = DISPLAY_SETTING,
            transform = { it.copy(displaySetting = transform(it.displaySetting)) },
            encode = { JsonInstant.encodeToString(it.displaySetting) },
        )

    /** [v227 D4] 只改 [MessageStyleSetting]（1 个 key）。 */
    suspend fun patchMessageStyle(transform: (MessageStyleSetting) -> MessageStyleSetting): Boolean =
        patchKey(
            key = MESSAGE_STYLE,
            transform = { it.copy(messageStyle = transform(it.messageStyle)) },
            encode = { encodeMessageStyle(it.messageStyle) },
        )

    private fun fireSettingsEvents(previous: Settings, next: Settings) {
        for (name in settingsEventsFor(previous, next)) {
            TavernRuntimeManager.fireEvent(name)
        }
    }

    /**
     * 盘上占用不小于 [minChars] 个字符的字段：key 名和字符数，从大到小。
     *
     * 只看盘上的原始字符串长度，不做解码，给安全模式找出撑爆内存的数据用。
     */
    fun largeStoredFieldsFlow(minChars: Int): Flow<List<Pair<String, Int>>> = dataStore.data
        .map { preferences ->
            SETTINGS_FIELDS
                .mapNotNull { field -> (preferences[field.key] as? String)?.let { field.key.name to it.length } }
                .filter { (_, chars) -> chars >= minChars }
                .sortedByDescending { (_, chars) -> chars }
        }
        .distinctUntilChanged()

    /** 把 [keyName] 对应的字段恢复成默认值，返回时已经落盘。认不出的 key 不做任何事。 */
    suspend fun resetStoredField(keyName: String) {
        val field = SETTINGS_FIELDS.find { it.key.name == keyName } ?: return
        update { field.reset(it) }
    }

    // 只原子地修改单个 key, 不能用 update() 写回整份快照
    suspend fun incrementLaunchCount(): Int {
        var count = 0
        dataStore.edit { preferences ->
            count = (preferences[LAUNCH_COUNT] ?: 0) + 1
            preferences[LAUNCH_COUNT] = count
        }
        return count
    }

    suspend fun setLaunchCount(count: Int) {
        dataStore.edit { preferences ->
            preferences[LAUNCH_COUNT] = count
        }
    }

    suspend fun updateAssistant(assistantId: Uuid) {
        update { it.copy(assistantId = assistantId) }
    }

    suspend fun updateAssistantModel(assistantId: Uuid, modelId: Uuid) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(chatModelId = modelId)
                    } else {
                        assistant
                    }
                }
            )
        }
    }

    suspend fun updateAssistantReasoningLevel(assistantId: Uuid, reasoningLevel: ReasoningLevel) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(reasoningLevel = reasoningLevel)
                    } else {
                        assistant
                    }
                }
            )
        }
    }

    suspend fun updateAssistantWebSearch(assistantId: Uuid, enabled: Boolean) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(enableWebSearch = enabled)
                    } else {
                        assistant
                    }
                }
            )
        }
    }

    suspend fun updateAssistantMcpServers(assistantId: Uuid, mcpServers: Set<Uuid>) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(mcpServers = mcpServers)
                    } else {
                        assistant
                    }
                }
            )
        }
    }

    suspend fun updateAssistantInjections(
        assistantId: Uuid,
        modeInjectionIds: Set<Uuid>,
        lorebookIds: Set<Uuid>,
        quickMessageIds: Set<Uuid> = emptySet(),
    ) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(
                            modeInjectionIds = modeInjectionIds,
                            lorebookIds = lorebookIds,
                            quickMessageIds = quickMessageIds,
                        )
                    } else {
                        assistant
                    }
                }
            )
        }
    }
}

@Serializable
enum class WebViewPerfMode {
    @SerialName("hibernate_pool")
    HIBERNATE_POOL,

    @SerialName("live_quiescent")
    LIVE_QUIESCENT,

    @SerialName("historical_snapshot_image")
    HISTORICAL_SNAPSHOT_IMAGE,
}

@Serializable
enum class ResourceFetchMode {
    @SerialName("auto")
    AUTO,

    @SerialName("direct")
    DIRECT,

    @SerialName("vpn")
    VPN,
}

/** 发送消息后聊天列表的滚动方式；见 [DisplaySetting.chatScrollMode]。 */
@Serializable
enum class ChatScrollMode {
    /** 滚到底部并跟随回复输出（默认，与既有行为一致，继续受 [DisplaySetting.enableAutoScroll] 控制）。 */
    @SerialName("follow_reply")
    FOLLOW_REPLY,

    /** 用户消息停在顶部，回复在下方展开不跟随滚动。 */
    @SerialName("pin_message")
    PIN_MESSAGE,
}

/** 页面转场动效档位；见 [DisplaySetting.transitMotion]。 */
@Serializable
enum class TransitMotion {
    /** 只要 slide + fade：渲染最稳，切页最跟手。 */
    FLUID,

    /** slide + fade + scale(0.7f)：更有弹性，但整页逐帧重绘，低端机可能掉帧。 */
    EXPRESSIVE,
}

@Serializable
data class DisplaySetting(
    val userAvatar: Avatar = Avatar.Dummy,
    val userNickname: String = "",
    val useAppIconStyleLoadingIndicator: Boolean = true,
    val showUserAvatar: Boolean = true,
    val showAssistantBubble: Boolean = false,
    val bubbleOpacity: Float = 1.0f,
    val showModelIcon: Boolean = true,
    val showModelName: Boolean = true,
    val showDateTimeInMessage: Boolean = false,
    val showTokenUsage: Boolean = true,
    val showThinkingContent: Boolean = true,
    val autoCloseThinking: Boolean = true,
    val updateCheckDisabledUntilEpochMillis: Long = 0L,
    val showMessageJumper: Boolean = true,
    val messageJumperOnLeft: Boolean = false,
    val fontSizeRatio: Float = 1.0f,
    val enableMessageGenerationHapticEffect: Boolean = false,
    val skipCropImage: Boolean = true,
    val enableNotificationOnMessageGeneration: Boolean = true,
    val enableLiveUpdateNotification: Boolean = false,
    val codeBlockAutoWrap: Boolean = false,
    val codeBlockAutoCollapse: Boolean = false,
    val showLineNumbers: Boolean = false,
    val ttsOnlyReadQuoted: Boolean = false,
    val ttsOnlyReadOutsideBrackets: Boolean = false,
    val autoPlayTTSAfterGeneration: Boolean = false,
    val pasteLongTextAsFile: Boolean = false,
    val pasteLongTextThreshold: Int = 1000,
    val sendOnEnter: Boolean = false,
    val enableAutoScroll: Boolean = true,
    val chatScrollMode: ChatScrollMode = ChatScrollMode.FOLLOW_REPLY,
    val enableLatexRendering: Boolean = false,
    val enableRichTextEngine: Boolean = false,
    val enableBlurEffect: Boolean = true,

    /**
     * 页面转场动效档位。
     *
     * [TransitMotion.FLUID]（默认）只做「横向滑入 + 淡入」；
     * [TransitMotion.EXPRESSIVE] 额外叠加 scale(0.7f) 缩放，观感更「有弹性」，
     * 但整页在动画期间会逐帧重新光栅化，低端机上表现为页面切换「卡一下」。
     *
     * 之所以默认改成 FLUID：主人反馈「上滑下滑、返回下一级菜单那种流畅度」不足，
     * 而 scale 是转场里唯一的整页重绘来源（slide / fade 都能走硬件层缓存）。
     */
    val transitMotion: TransitMotion = TransitMotion.FLUID,
    val backgroundEffectType: BackgroundEffectType = BackgroundEffectType.BLUR,
    val chatFontFamily: ChatFontFamily = ChatFontFamily.DEFAULT,
    val chatCustomFontPath: String = "",
    val chatCustomFontName: String = "",
    val enableVolumeKeyScroll: Boolean = false,
    val volumeKeyScrollRatio: Float = 1.0f,
    val conversationSortOrder: ConversationSortOrder = ConversationSortOrder.UPDATE_TIME,
    val enableTextColor: Boolean = true,
    val quoteColor: String = "",
    val italicsColor: String = "",
    val autoEmbedOnImport: Boolean = true,
    val embeddingEnabled: Boolean = true,
    val embeddingEngineMode: EmbeddingEngineMode = EmbeddingEngineMode.AUTO,
    val activeLocalEmbeddingModelId: String = "bge-small-zh-v1.5-int8",
    val localEmbeddingCustomUrl: String = "",
    val voiceModeListenWhileReplying: Boolean = false,
    val enableWebViewPerfReduction: Boolean = false,
    val webViewPerfMode: WebViewPerfMode = WebViewPerfMode.HIBERNATE_POOL,
    /** 0 = 自动按设备内存分级（<=6GB:4, 8GB:8, >=12GB:16）；1..16 = 手动覆盖活跃 WebView 上限。 */
    val webViewMaxActiveOverride: Int = 0,
    /** 阶段 6.1：离屏时暂停该面板的 CSS 动画与 requestAnimationFrame（不调用全局 pauseTimers）。 */
    val enableWebViewOffscreenPause: Boolean = true,
    /** 阶段 6.2：聊天列表快速滑动期间延后挂载新 WebView，停止 150ms 后恢复。 */
    val enableWebViewScrollDefer: Boolean = true,
    /** 阶段 6.3：GPU 减负（禁用 backdrop-filter / box-shadow / text-shadow / filter，默认关闭）。 */
    val enableWebViewGpuReduction: Boolean = false,
    /** 阶段 6.4：大图降采样（限制超大静态立绘解码宽度，默认关闭）。 */
    val enableWebViewImageDownsample: Boolean = false,
    /** 方案二（实验）：纯净 WebView 预热温池（1~2 个空壳）与 Android 17 内存退出自适应降档，默认关闭。 */
    val enableWebViewWarmPool: Boolean = false,
    /** 路线 ①：通用防闪烁安全模式（禁止 Offscreen FBO / Haze 包裹含 WebView 的列表，并瞬时完成高度类 CSS 过渡），默认开启。 */
    val enableWebViewAntiFlickerSafeMode: Boolean = true,
    /** 路线 ②：静态快照优先 + 全局单活交互 WebView（静止卡片零并发 WebView，点击原地唤醒并回放），默认开启。 */
    val enableSnapshotFirstSingleWebView: Boolean = true,
    /** 路线 ③：全聊天流单 WebView 模式（整条消息流在单一 WebView 内渲染，彻底消除 Compose×WebView 跨层合成边界），默认关闭。 */
    val enableSingleWebViewChatStream: Boolean = false,
    val resourceNetworkMode: ResourceFetchMode = ResourceFetchMode.AUTO,
)

@Serializable
data class KbInjectionSettings(
    val enabled: Boolean = true,
    val chunkCount: Int = 3,
    val tokenBudget: Int = 2048,
    val scoreThreshold: Float = 0.25f,
    val useHybridSearch: Boolean = true,
    val useQueryRewrite: Boolean = true,
    val enableDedup: Boolean = true,
)

@Serializable
enum class EmbeddingEngineMode {
    /** 自动：已安装本地 ONNX 模型时优先本地离线计算，否则回退到已配置的云端 Embedding API */
    AUTO,
    /** 仅本地离线 ONNX 模型，不调用云端 Embedding API */
    LOCAL_ONLY,
    /** 仅使用云端 Embedding API */
    REMOTE_ONLY,
}
