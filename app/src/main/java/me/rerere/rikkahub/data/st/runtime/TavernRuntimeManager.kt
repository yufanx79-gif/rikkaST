package me.rerere.rikkahub.data.st.runtime

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.util.Log
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.Keep
import java.io.File
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.flow.StateFlow
import kotlin.coroutines.resume
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.StreamChunk
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.st.extensions.extensionsBaseDir
import me.rerere.rikkahub.data.st.extensions.isSafeExtensionSegment
import me.rerere.rikkahub.data.st.extensions.resolveExtensionFile
import me.rerere.rikkahub.data.st.regex.RegexScriptEngine
import org.json.JSONObject

/**
 * 酒馆 JS 运行时宿主（WebView + 资产链路 + 事件桥）。
 *
 * 架构：
 * - WebView 加载 `https://appassets.androidplatform.net/st-runtime/index.html`
 *   （自研资产拦截器提供 ES module 友好的 https 同源环境）
 * - `window.SillyTavern.getContext()` → RikkaBridge（@JavascriptInterface，同步）
 * - JS 侧：TavernHelper / 事件总线 / MVU iframe
 * - Kotlin → JS 事件：`fireEvent(name, payload)`（走 evaluateJavascript）
 */
/** `/js` 脚本执行结果（UI 可观察）。 */
data class JsResult(val ok: Boolean, val text: String, val seq: Long)
/** 脚本按钮（JSR 语义）：由运行时 JS 经 RikkaBridge.onScriptButtons 上报。 */
data class TavernScriptButton(
    val scriptId: String,
    val scriptName: String,
    val name: String,
    val event: String = "",
)

/** 第三方扩展或卡脚本通过 `registerFunctionTool` 注册的 LLM 函数工具描述。 */
data class JsFunctionToolSpec(
    val name: String,
    val displayName: String = name,
    val description: String = "",
    val parametersJson: String = "{}",
    val stealth: Boolean = false,
)

/** STscript `/popup`、`/input`、`/buttons` 交互弹窗请求（后台协程挂起等待 UI 响应）。 */
sealed class SlashModalRequest {
    abstract val deferred: CompletableDeferred<String>

    data class Popup(
        val text: String,
        val title: String?,
        val expectResult: Boolean,
        val okButton: String?,
        val cancelButton: String?,
        override val deferred: CompletableDeferred<String> = CompletableDeferred(),
    ) : SlashModalRequest()

    data class Input(
        val prompt: String,
        val title: String?,
        val defaultValue: String,
        override val deferred: CompletableDeferred<String> = CompletableDeferred(),
    ) : SlashModalRequest()

    data class Buttons(
        val prompt: String,
        val labels: List<String>,
        val multiple: Boolean,
        override val deferred: CompletableDeferred<String> = CompletableDeferred(),
    ) : SlashModalRequest()
}

object TavernRuntimeManager {
    private const val TAG = "TavernRuntime"
    private const val HOST = "appassets.androidplatform.net"
    const val BASE_URL = "https://$HOST/st-runtime/"

    // ==================== ST 事件名（逐行核对 vendor/st/events.js） ====================
    const val EVENT_MESSAGE_SWIPED = "message_swiped"          // events.js:7
    const val EVENT_MESSAGE_EDITED = "message_edited"          // events.js:10
    const val EVENT_MESSAGE_DELETED = "message_deleted"        // events.js:11
    const val EVENT_MESSAGE_UPDATED = "message_updated"        // events.js:12
    const val EVENT_GENERATION_STOPPED = "generation_stopped"  // events.js:24
    const val EVENT_GENERATION_ENDED = "generation_ended"      // events.js:25
    // [v222] 生成期事件（events.js:22 / 23）。GENERATION_AFTER_COMMANDS 逐字大写 —— ST 原名如此。
    const val EVENT_GENERATION_AFTER_COMMANDS = "GENERATION_AFTER_COMMANDS" // events.js:22
    const val EVENT_GENERATION_STARTED = "generation_started"               // events.js:23
    // [v227 N1] 预设·设置面事件（逐字对齐 ST events.js:30/37/38/92/93/94/95）。
    // 这是「适配所有卡 / 接得上扩展」的地基：ST-Prompt-Template 的 PromptManager.js:74 订阅
    // OAI_PRESET_CHANGED_BEFORE 做预设迁移，JSR 预设页订阅 PRESET_* 刷新列表。
    const val EVENT_SETTINGS_UPDATED = "settings_updated"                     // events.js:30
    const val EVENT_OAI_PRESET_CHANGED_BEFORE = "oai_preset_changed_before"   // events.js:37
    const val EVENT_OAI_PRESET_CHANGED_AFTER = "oai_preset_changed_after"     // events.js:38
    const val EVENT_PRESET_CHANGED = "preset_changed"                         // events.js:92
    const val EVENT_PRESET_DELETED = "preset_deleted"                         // events.js:93
    const val EVENT_PRESET_RENAMED = "preset_renamed"                         // events.js:94
    const val EVENT_PRESET_RENAMED_BEFORE = "preset_renamed_before"           // events.js:95
    // [v227 N1] 世界书设置变更（events.js:41；ST 真源在 world-info.js:5842/:6228 发，**无载荷**）。
    // 订阅方实证：ST-Prompt-Template PromptManager.js:835 -> renderDebounced()。
    const val EVENT_WORLDINFO_SETTINGS_UPDATED = "worldinfo_settings_updated" // events.js:41
    // [v234 I1/I2] STREAM_TOKEN_RECEIVED（events.js:74；script.js:3901 emit，载荷 = 累积全文）+
    //   MESSAGE_SWIPE_DELETED（events.js:16；script.js:9388 emit，载荷 = {messageId, swipeId, newSwipeId}；
    //   JSR event.d.ts:320 / src/swipe.ts:8 订阅实证）。
    const val EVENT_STREAM_TOKEN_RECEIVED = "stream_token_received"      // events.js:74
    const val EVENT_MESSAGE_SWIPE_DELETED = "message_swipe_deleted"     // events.js:16
    private const val MAX_LOGS = 400
    /** 持久化日志文件名（app 外部专属目录 /sdcard/Android/data/<pkg>/files/）。 */
    private const val LOG_FILE_NAME = "tavern-runtime.log"
    /** 持久化日志滚动阈值（超过后保留尾部约一半）。 */
    private const val LOG_FILE_MAX_BYTES = 256 * 1024L

    /** 需要本地化的 jsDelivr 镜像域名（卡脚本裸 import 的落点）。 */
    private val CDN_HOSTS = setOf(
        "cdn.jsdelivr.net",
        "testingcf.jsdelivr.net",
        "fastly.jsdelivr.net",
        "gcore.jsdelivr.net",
        "cdnjs.cloudflare.com",
        "unpkg.com",
        "esm.sh",
        "cdn.bootcdn.net",
        "s4.zstatic.net",
    )

    private val OFFLINE_FONT_AND_STYLE_HOSTS = setOf(
        "fonts.googleapis.com",
        "fonts.gstatic.com",
        "use.fontawesome.com",
        "kit.fontawesome.com",
        "at.alicdn.com",
        "ka-f.fontawesome.com",
    )

    // 延迟创建：JVM 单元测试（android.jar 桩）下 Looper.getMainLooper() 会抛 "not mocked"，
    // 静态初始化失败会导致整个类不可用；改为首次 post 时再创建。
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    val json = Json { ignoreUnknownKeys = true }
    private val logs = ConcurrentLinkedQueue<String>()
    /** 日志文件写入锁（append 可能由主线程 / JavaBridge 线程并发触发）。 */
    private val logFileLock = Any()
    private val logTimeFormat = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    }
    private val logWriteChannel = kotlinx.coroutines.channels.Channel<String>(
        capacity = 256,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )
    private val logWriterStarted = java.util.concurrent.atomic.AtomicBoolean(false)
    private val _lastJsResult = MutableStateFlow<JsResult?>(null)
    /** 脚本按钮列表（跨脚本汇总，聊天页 UI 订阅渲染）。 */
    val scriptButtonsFlow = MutableStateFlow<List<TavernScriptButton>>(emptyList())
    /** EJS 渲染等待槽（seq → deferred；由 RikkaBridge.onEjsResult 回填）。 */
    val pendingEjs = ConcurrentHashMap<Long, CompletableDeferred<String>>()
    private val ejsSeqCounter = AtomicLong(0)

    /** [v234 S2] MacrosParser JS 注册表快照（JS 'macros_updated' 推送；key = 宏名 → (type, value)）。 */
    val macrosRegistry = AtomicReference<Map<String, Pair<String, String>>>(emptyMap())

    /** JS 侧通过 SlashCommandParser.addCommandObject / addCommand 注册的扩展斜杠命令名集合（小写）。 */
    private val jsSlashCommandNames: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** 标记当前线程或当前同步桥调用栈是否正在阻塞等待 WebView JavaBridge 返回，防止向同一 WebView 发起重入 evaluateJavascript 造成 V8 死锁。 */
    private val inJavaBridgeCall = object : ThreadLocal<Boolean>() {
        override fun initialValue(): Boolean = false
    }
    private val activeJavaBridgeBlockingCalls = java.util.concurrent.atomic.AtomicInteger(0)

    private val filterEvalSeqCounter = AtomicLong(0)
    private val pendingFilterEvals = ConcurrentHashMap<Long, CompletableDeferred<Unit>>()

    /** 判断当前是否处于 WebView @JavascriptInterface 同步调用栈内（含内部启动的 runBlocking 子协程）。 */
    fun isInJavaBridgeCall(): Boolean = (inJavaBridgeCall.get() == true) || activeJavaBridgeBlockingCalls.get() > 0

    /** 判断指定命令名是否已在 JS 侧注册（O(1) 无锁查询）。 */
    fun hasJsSlashCommand(name: String): Boolean = name.trim().lowercase() in jsSlashCommandNames

    /** 供测试或宿主同步更新已注册的 JS 斜杠命令名集合。 */
    fun updateRegisteredJsSlashCommands(names: Collection<String>) {
        jsSlashCommandNames.clear()
        names.forEach { n ->
            val trimmed = n.trim().lowercase()
            if (trimmed.isNotEmpty()) jsSlashCommandNames.add(trimmed)
        }
    }

    /** JS 侧通过 `registerFunctionTool` 注册的 LLM 函数工具规格列表。 */
    private val jsFunctionToolsRef = AtomicReference<List<JsFunctionToolSpec>>(emptyList())
    val pendingFunctionTools = ConcurrentHashMap<Long, CompletableDeferred<String>>()
    private val functionToolSeqCounter = AtomicLong(0)

    fun updateRegisteredJsFunctionTools(specs: List<JsFunctionToolSpec>) {
        jsFunctionToolsRef.set(specs.filter { it.name.isNotBlank() })
    }

    fun getRegisteredJsFunctionTools(): List<JsFunctionToolSpec> = jsFunctionToolsRef.get()

    fun listJsFunctionTools(): List<JsFunctionToolSpec> = jsFunctionToolsRef.get()

    fun registerJsFunctionTool(spec: JsFunctionToolSpec): Boolean {
        val cleanName = spec.name.trim()
        if (cleanName.isEmpty()) return false
        val current = jsFunctionToolsRef.get().filterNot { it.name.equals(cleanName, ignoreCase = true) }
        jsFunctionToolsRef.set(current + spec.copy(name = cleanName))
        return true
    }

    fun unregisterJsFunctionTool(name: String): Boolean {
        val cleanName = name.trim()
        if (cleanName.isEmpty()) return false
        val before = jsFunctionToolsRef.get()
        val after = before.filterNot { it.name.equals(cleanName, ignoreCase = true) }
        jsFunctionToolsRef.set(after)
        return after.size < before.size
    }

    fun hasJsFunctionTool(name: String): Boolean =
        jsFunctionToolsRef.get().any { it.name.equals(name.trim(), ignoreCase = true) }

    /** 进程内 `executeOnStartup` Quick Reply 是否已触发过（避免每次切换会话重复跑 startup 钩子）。 */
    private val startupQrExecuted = java.util.concurrent.atomic.AtomicBoolean(false)
    fun markStartupQrExecuted(): Boolean = startupQrExecuted.compareAndSet(false, true)

    /** STscript `/popup`、`/input`、`/buttons` 模态弹窗状态流与 UI 挂载计数。 */
    val pendingSlashModal = MutableStateFlow<SlashModalRequest?>(null)
    @Volatile var isSlashModalUiAttached: Boolean = false

    fun awaitSlashModal(request: SlashModalRequest, timeoutMs: Long = 120_000L): String? {
        if (!isSlashModalUiAttached) return null
        if (Looper.myLooper() == Looper.getMainLooper()) return null
        pendingSlashModal.value = request
        return try {
            kotlinx.coroutines.runBlocking(Dispatchers.IO) {
                withTimeoutOrNull(timeoutMs) { request.deferred.await() }
            }
        } finally {
            if (pendingSlashModal.value === request) {
                pendingSlashModal.value = null
            }
        }
    }

    /** [v234 S2] 函数宏批量执行等待槽（seq → deferred）。 */
    val pendingMacros = ConcurrentHashMap<Long, CompletableDeferred<String>>()
    private val macrosSeqCounter = AtomicLong(0)

    /** [v211] 生成管线钩子（CHAT_COMPLETION_SETTINGS_READY）的挂起回调表。 */
    val pendingGenHooks = ConcurrentHashMap<Long, CompletableDeferred<String>>()
    private val genHookSeqCounter = AtomicLong(0)

    /** SPreset FinalRequestProcessing 在主 WebView 运行时的挂起回调表（访问 SillyTavern/localStorage/CatGodOracle）。 */
    val pendingSpresetFrp = ConcurrentHashMap<Long, CompletableDeferred<String>>()
    private val spresetFrpSeqCounter = AtomicLong(0)

    /** [ST 1.19.0] MessageFormatter 三阶段钩子状态与挂起回调表。 */
    @Volatile var hasMessageFormatterHooks: Boolean = false
        private set
    private val messageFormatterVersionCounter = AtomicLong(0)
    private val _messageFormatterVersionFlow = MutableStateFlow(0L)
    val messageFormatterVersionFlow: StateFlow<Long> get() = _messageFormatterVersionFlow
    val messageFormatterVersion: Long get() = messageFormatterVersionCounter.get()
    val pendingFormatterStages = ConcurrentHashMap<Long, CompletableDeferred<String>>()
    private val formatterStageSeqCounter = AtomicLong(0)

    /** Optional test/host hook for evaluating MessageFormatter stages without an Android WebView instance. */
    @Volatile
    var customMessageFormatterEvaluator: (suspend (stage: String, text: String, characterName: String, isUser: Boolean) -> String?)? = null

    fun updateMessageFormatterHooksState(active: Boolean) {
        hasMessageFormatterHooks = active
        val next = messageFormatterVersionCounter.incrementAndGet()
        _messageFormatterVersionFlow.value = next
    }

    /**
     * 判断 ST-Prompt-Template 第三方扩展是否已加载且正在接管生成期 EJS 渲染，
     * 避免 Kotlin `EjsInputTransformer` 与 ST-PT `CHAT_COMPLETION_SETTINGS_READY` 双重执行模板与变量副作用。
     */
    @Volatile var stPromptTemplateLoaded: Boolean = false
    @Volatile private var lastCharMsgRenderedKey: String? = null
    @Volatile private var lastCharMsgRenderedAtMs: Long = 0L

    fun markCharacterMessageRendered(conversationId: String?, messageIndex: Int) {
        if (conversationId.isNullOrBlank() || messageIndex < 0) return
        lastCharMsgRenderedKey = "$conversationId:$messageIndex"
        lastCharMsgRenderedAtMs = System.currentTimeMillis()
    }

    private fun shouldEmitPanelRendered(conversationId: String?, messageIndex: Int): Boolean {
        if (conversationId.isNullOrBlank() || messageIndex < 0) return false
        val key = "$conversationId:$messageIndex"
        val now = System.currentTimeMillis()
        if (lastCharMsgRenderedKey == key && now - lastCharMsgRenderedAtMs < 5_000L) {
            return false
        }
        lastCharMsgRenderedKey = key
        lastCharMsgRenderedAtMs = now
        return true
    }

    fun isStPromptTemplateHandlingGenerate(tavernExtensionSettingsJson: String?): Boolean {
        if (!stPromptTemplateLoaded) return false
        // If the runtime WebView isn't ready, runGenerationHooks won't execute — let Kotlin EJS run as fallback.
        if (webView != null && !pageReady) return false
        if (tavernExtensionSettingsJson.isNullOrBlank()) return true
        return runCatching {
            val root = kotlinx.serialization.json.Json.parseToJsonElement(tavernExtensionSettingsJson)
                as? kotlinx.serialization.json.JsonObject ?: return false
            val cfg = (root["EjsTemplate"] as? kotlinx.serialization.json.JsonObject)
                ?: (root["ST_Prompt_Template"] as? kotlinx.serialization.json.JsonObject)
                ?: return true
            fun parseFlag(el: kotlinx.serialization.json.JsonElement?): Boolean {
                val content = (el as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim()?.lowercase()
                    ?: return true
                return when (content) {
                    "false", "0", "off", "no" -> false
                    else -> true
                }
            }
            parseFlag(cfg["enabled"]) && parseFlag(cfg["generate_enabled"])
        }.getOrDefault(false)
    }

    private val pluginStateLock = Any()

    private fun pluginStateFile(conversationId: String, createDir: Boolean = true): File? {
        val ctx = appContext ?: return null
        val trimmed = conversationId.trim()
        val sanitized = trimmed.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            .takeIf { it.isNotEmpty() && it != "." && it != ".." } ?: return null
        val safeId = if (sanitized == trimmed) {
            sanitized
        } else {
            val hash = trimmed.hashCode().toUInt().toString(16)
            "${sanitized}_$hash"
        }
        val dir = File(ctx.filesDir, "tavern-user/plugin-state")
        if (createDir && !dir.exists()) dir.mkdirs()
        return File(dir, "$safeId.json")
    }

    private fun loadConversationPluginState(conversationId: String): JSONObject = synchronized(pluginStateLock) {
        val file = pluginStateFile(conversationId, createDir = false) ?: return@synchronized JSONObject()
        if (!file.isFile) return@synchronized JSONObject()
        return@synchronized runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrElse { e ->
            appendLog("warn", "[plugin-state] unreadable state file ${file.name}: ${e.message}")
            JSONObject()
        }
    }

    private fun updateConversationPluginState(conversationId: String, mutate: (JSONObject) -> Unit): Boolean = synchronized(pluginStateLock) {
        val file = pluginStateFile(conversationId, createDir = true) ?: return@synchronized false
        val root = if (file.isFile) {
            try {
                JSONObject(file.readText(Charsets.UTF_8))
            } catch (e: Exception) {
                val backup = File(file.parentFile, "${file.name}.corrupt.${System.currentTimeMillis()}")
                runCatching { file.copyTo(backup, overwrite = true) }
                appendLog("warn", "[plugin-state] backed up corrupt ${file.name} to ${backup.name}: ${e.message}")
                JSONObject()
            }
        } else {
            JSONObject()
        }
        mutate(root)
        return@synchronized runCatching {
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(root.toString(), Charsets.UTF_8)
                tmp.delete()
            }
            true
        }.getOrElse { e ->
            appendLog("error", "[plugin-state] failed to persist ${file.name}: ${e.message}")
            false
        }
    }

    suspend fun runMessageFormatterStageAsync(
        stage: String,
        text: String,
        characterName: String = "",
        isUser: Boolean = false,
        timeoutMs: Long = 1_500L,
        messageId: Int = -1,
        depth: Int? = null,
    ): String {
        if (!hasMessageFormatterHooks) return text
        if (isInJavaBridgeCall()) return text
        customMessageFormatterEvaluator?.let { evaluator ->
            return runCatching {
                withTimeoutOrNull(timeoutMs) {
                    evaluator(stage, text, characterName, isUser)
                } ?: text
            }.getOrDefault(text)
        }
        val overallDeadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(100L)
        // WebView 可能比消息文本晚就绪：短暂等待并与总超时共享同一个 deadline。
        if (!pageReady) {
            while (!pageReady && System.currentTimeMillis() < overallDeadline) {
                delay(80)
            }
        }
        if (!pageReady) return text
        val remainingMs = (overallDeadline - System.currentTimeMillis()).coerceAtLeast(1L)
        if (remainingMs <= 1L) return text
        val wv = webView ?: return text
        val seq = formatterStageSeqCounter.incrementAndGet()
        val deferred = CompletableDeferred<String>()
        pendingFormatterStages[seq] = deferred
        val ctxJson = JSONObject().apply {
            put("characterName", characterName)
            put("ch_name", characterName)
            put("isSystem", false)
            put("isUser", isUser)
            put("messageId", messageId)
            if (depth != null) put("depth", depth)
            put("isReasoning", false)
        }.toString()
        mainHandler.post {
            if (webView !== wv) {
                pendingFormatterStages.remove(seq)?.complete(text)
                return@post
            }
            runCatching {
                wv.evaluateJavascript(
                    "window.__rikkaRunMessageFormatterStage && window.__rikkaRunMessageFormatterStage($seq, ${JSONObject.quote(stage)}, ${JSONObject.quote(text)}, ${JSONObject.quote(ctxJson)});",
                    null,
                )
            }.onFailure {
                pendingFormatterStages.remove(seq)?.complete(text)
            }
        }
        return try {
            withTimeoutOrNull(remainingMs) { deferred.await() } ?: text
        } catch (_: Exception) {
            text
        } finally {
            pendingFormatterStages.remove(seq)
        }
    }

    fun runMessageFormatterStageBlocking(
        stage: String,
        text: String,
        characterName: String = "",
        isUser: Boolean = false,
        timeoutMs: Long = 1_500L,
        messageId: Int = -1,
        depth: Int? = null,
    ): String {
        if (!hasMessageFormatterHooks) return text
        val isMain = runCatching { Looper.myLooper() == Looper.getMainLooper() && Looper.getMainLooper() != null }.getOrDefault(false)
        if (isMain && customMessageFormatterEvaluator == null) return text
        return try {
            kotlinx.coroutines.runBlocking(Dispatchers.IO) {
                runMessageFormatterStageAsync(stage, text, characterName, isUser, timeoutMs, messageId, depth)
            }
        } catch (_: Exception) {
            text
        }
    }

    // ==================== [Bug B] 7 阶段发送诊断记录 ====================
    enum class SendDiagnosticStage(val stepNumber: Int, val label: String) {
        STAGE_1_SEND_CLICKED(1, "用户点击发送"),
        STAGE_2_HANDLER_ENTERED(2, "进入发送处理函数"),
        STAGE_3_USER_MSG_PERSISTED(3, "用户消息写入会话状态与持久化层"),
        STAGE_4_SCROLL_TRIGGERED(4, "触发列表滚动"),
        STAGE_5_GENERATION_STARTED(5, "启动助手生成任务"),
        STAGE_6_MODEL_REQUEST_SENT(6, "发起模型请求"),
        STAGE_7_GENERATION_FINISHED(7, "生成完成/失败/取消"),
    }

    data class SendDiagnosticRecord(
        val seq: Long,
        val stage: SendDiagnosticStage,
        val conversationId: String,
        val detail: String,
        val timestampMs: Long = System.currentTimeMillis(),
    )

    private val sendDiagnosticSeq = AtomicLong(0)
    private val sendDiagnosticRecords = ConcurrentLinkedQueue<SendDiagnosticRecord>()
    private const val MAX_SEND_DIAG_RECORDS = 200

    @Volatile
    var lastSendCriticalWindowStartMs: Long = 0L
        private set

    val isSendOrHookInFlight: Boolean
        get() {
            if (pendingGenHooks.isNotEmpty()) return true
            val started = lastSendCriticalWindowStartMs
            if (started <= 0L) return false
            return (System.currentTimeMillis() - started) in 0L..4_000L
        }

    fun recordSendDiagnostic(
        stage: SendDiagnosticStage,
        conversationId: String,
        detail: String,
    ): SendDiagnosticRecord {
        when (stage) {
            SendDiagnosticStage.STAGE_1_SEND_CLICKED,
            SendDiagnosticStage.STAGE_2_HANDLER_ENTERED,
            SendDiagnosticStage.STAGE_3_USER_MSG_PERSISTED,
            SendDiagnosticStage.STAGE_5_GENERATION_STARTED -> {
                lastSendCriticalWindowStartMs = System.currentTimeMillis()
            }
            SendDiagnosticStage.STAGE_6_MODEL_REQUEST_SENT,
            SendDiagnosticStage.STAGE_7_GENERATION_FINISHED -> {
                lastSendCriticalWindowStartMs = 0L
            }
            else -> {}
        }
        val record = SendDiagnosticRecord(
            seq = sendDiagnosticSeq.incrementAndGet(),
            stage = stage,
            conversationId = conversationId,
            detail = detail,
        )
        sendDiagnosticRecords.offer(record)
        while (sendDiagnosticRecords.size > MAX_SEND_DIAG_RECORDS) {
            sendDiagnosticRecords.poll()
        }
        appendLog(
            "info",
            "[send-diag][#${record.seq}][S${stage.stepNumber}:${stage.name}] conv=$conversationId $detail",
        )
        return record
    }

    fun getSendDiagnosticRecords(conversationId: String? = null): List<SendDiagnosticRecord> {
        val all = sendDiagnosticRecords.toList()
        return if (conversationId == null) all else all.filter { it.conversationId == conversationId }
    }

    /** 该会话最后一条发送阶段记录（看门狗/开发者测试台用它判断「卡在哪一阶段」）。 */
    fun lastSendStage(conversationId: String?): SendDiagnosticRecord? {
        if (conversationId.isNullOrBlank()) return null
        return sendDiagnosticRecords.toList().lastOrNull { it.conversationId == conversationId }
    }

    /** 当前诊断序号（单调递增）。用于把「本轮的阶段记录」和上一轮的残留区分开。 */
    fun currentSendDiagnosticSeq(): Long = sendDiagnosticSeq.get()

    /**
     * 该会话在 [sinceSeq] **之后**产生的最后一条发送阶段记录。
     *
     * 用途：让发送看门狗只根据**本轮**的阶段记录判断「有没有真的发出请求」。
     * `sendDiagnosticRecords` 是跨轮次共用的环形缓冲，上一轮的 STAGE_6/STAGE_7 会一直留在里面；
     * 正常路径下本轮必先写入 STAGE_1/STAGE_2 因而无碍，但按序号过滤可以让判据在
     * 「本轮一条记录都没有」时也不会被上一轮的残留误导。
     */
    fun lastSendStageSince(conversationId: String?, sinceSeq: Long): SendDiagnosticRecord? {
        if (conversationId.isNullOrBlank()) return null
        return sendDiagnosticRecords.toList()
            .lastOrNull { it.conversationId == conversationId && it.seq > sinceSeq }
    }

    /**
     * 该会话在本轮内**推进得最远**的阶段（按 stepNumber 取最大），而不是「最后写入的那一条」。
     *
     * 为什么不能用「最后一条」：STAGE_4（触发列表滚动）是 **UI 侧**埋点，由 ChatPage 在
     * `onSendClick` 之后异步写入，天然晚于 ChatService 内的 STAGE_5。真机日志实证（2026-10-28 17:30）：
     *   #30 S5 STAGE_5_GENERATION_STARTED  18.093
     *   #31 S4 STAGE_4_SCROLL_TRIGGERED    18.103   ← 序号更大、写入更晚
     * 于是「最后一条」= STAGE_4，看门狗把卡点误报成「卡在触发列表滚动」，
     * 用户被引导去查网络/代理，而真实卡点在 STAGE_5 之后。
     *
     * 用 stepNumber 取最大后，卡点只会是「本轮真正到达过的最远阶段」，不会被 UI 埋点带偏。
     */
    fun furthestSendStageSince(conversationId: String?, sinceSeq: Long): SendDiagnosticRecord? {
        if (conversationId.isNullOrBlank()) return null
        return sendDiagnosticRecords.toList()
            .filter { it.conversationId == conversationId && it.seq > sinceSeq }
            .maxByOrNull { it.stage.stepNumber }
    }

    fun clearSendDiagnosticRecords() {
        sendDiagnosticRecords.clear()
    }
    private var jsResultSeq = 0L

    /** [v229 A1] 运行时自持协程作用域（跑 `/generate` 的流式生成；不阻塞 WebView 线程）。 */
    private val runtimeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // ==================== [v214] 正则诊断接线 ====================

    /** 正则诊断钩子是否已接线（幂等）。 */
    @Volatile private var regexDiagnosticsWired = false

    init {
        wireRegexDiagnostics()
    }

    /**
     * [v214] 把 RegexScriptEngine 的编译失败 / 不定长 lookbehind 降级诊断接到 [appendLog]
     * （→ 真机 tavern-runtime.log）。对象初始化即接线，早于 ChatVM / 生成 / 渲染管线。
     */
    private fun wireRegexDiagnostics() {
        if (regexDiagnosticsWired) return
        regexDiagnosticsWired = true
        RegexScriptEngine.onCompileError = { msg -> appendLog("warn", msg) }
        RegexScriptEngine.onCompileDegraded = { msg -> appendLog("warn", msg) }
    }

    @Volatile private var webView: WebView? = null

    private val pendingWebStorageCaptures = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<String>>()

    /**
     * 主动触发主宿主 WebView 异步导出 localStorage + IndexedDB 全量逻辑快照，并原子落盘供 BackupManager 打包。
     */
    suspend fun captureWebViewStorageSnapshotPayload(timeoutMs: Long = 3_000L): String {
        val wv = webView ?: return ""
        val reqId = "wvsnap_" + System.nanoTime()
        val deferred = kotlinx.coroutines.CompletableDeferred<String>()
        pendingWebStorageCaptures[reqId] = deferred
        try {
            wv.post {
                runCatching {
                    wv.evaluateJavascript(
                        "window.__rikkaTriggerWebViewStorageCapture && window.__rikkaTriggerWebViewStorageCapture('$reqId');",
                        null,
                    )
                }.onFailure {
                    pendingWebStorageCaptures.remove(reqId)?.complete("")
                }
            }
            return kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { deferred.await() }.orEmpty()
        } finally {
            pendingWebStorageCaptures.remove(reqId)
        }
    }

    suspend fun captureWebViewStorageSnapshot(filesDir: java.io.File, timeoutMs: Long = 3_000L): Boolean {
        val payload = captureWebViewStorageSnapshotPayload(timeoutMs)
        return me.rerere.rikkahub.data.sync.TavernBackupSupport.writeSnapshotAtomically(filesDir, payload)
    }

    // [batch17] 除主运行时页面外，还可能有若干「消息面板」WebView（每个面板一个）。
    // 脚本按钮可能注册在任意一个页面里，而 eval() 只打主页面 —— 这就是「按钮点了没反应」的原因。
    private val auxWebViews = java.util.Collections.synchronizedMap(java.util.WeakHashMap<WebView, String>())

    /**
     * [P0-1 / P0-2] 主运行时渲染进程代数：
     * - 采用 1500ms 合并窗口（coalesce window），避免同一次共享渲染进程崩溃引发多个 WebView
     *   连续回调时反复递增代数导致级联重建风暴；
     * - 单个面板的局部崩溃走 [onPanelRendererGone]，仅重建失效面板自身，不强制销毁其他健康面板。
     */
    private val _rendererGeneration = MutableStateFlow(0)
    val rendererGeneration: StateFlow<Int> get() = _rendererGeneration
    private val rendererBumpLock = Any()
    @Volatile private var lastRendererBumpAtMs: Long = 0L
    private const val RENDERER_BUMP_COALESCE_MS = 1500L

    fun bumpRendererGeneration(nowMs: Long = System.currentTimeMillis()): Int = synchronized(rendererBumpLock) {
        if (lastRendererBumpAtMs > 0L && (nowMs - lastRendererBumpAtMs) in 0 until RENDERER_BUMP_COALESCE_MS) {
            appendLog("debug", "[webview] coalesced duplicate bumpRendererGeneration within ${nowMs - lastRendererBumpAtMs}ms (gen=${_rendererGeneration.value})")
            return _rendererGeneration.value
        }
        lastRendererBumpAtMs = nowMs
        val next = _rendererGeneration.value + 1
        _rendererGeneration.value = next
        return next
    }

    /**
     * 面板 WebView 发生 `onRenderProcessGone` 时的协调入口：
     * 1) 立即注销失效面板辅助视图；
     * 2) 探测主运行时 WebView 是否仍然存活（若共享同一渲染进程但主 WebView 回调尚未到达或已失效，则触发主运行时自愈）；
     * 3) 不无条件递增全局代数，防止其他未崩溃面板丢失输入与 DOM 状态。
     */
    fun onPanelRendererGone(
        panelView: WebView,
        messageKey: String?,
        didCrash: Boolean,
        priority: Int,
    ) {
        unregisterAuxWebView(panelView)
        appendLog(
            "error",
            "[webview] renderer gone (panel key=$messageKey) didCrash=$didCrash priority=$priority",
        )
        mainHandler.post {
            val hostWv = webView ?: return@post
            runCatching {
                hostWv.evaluateJavascript("1") { res ->
                    if (res == null) {
                        appendLog("warn", "[webview] host runtime unresponsive after panel renderer gone -> recovering host")
                        val gen = bumpRendererGeneration()
                        if (webView === hostWv) {
                            webView = null
                            pageReady = false
                            isMvuActive = false
                        }
                        runCatching {
                            hostWv.stopLoading()
                            hostWv.destroy()
                        }
                        appContext?.let { ctx ->
                            runCatching { createWebView(ctx) }
                                .onFailure { appendLog("error", "[webview] host recovery failed (gen=$gen): ${it.message}") }
                        }
                    }
                }
            }
        }
    }

    /**
     * 在提示词组装前异步求值当前会话所有带动态 JS `filter` 的注入提示词（带超时保护，绝不永久阻塞生成管线）。
     */
    suspend fun evaluateActiveInjectFilters(conversationId: String?, timeoutMs: Long = 1200L) {
        if (conversationId.isNullOrBlank()) return
        if (isInJavaBridgeCall()) return
        val rawList = InjectedPromptStore.rawSnapshot(conversationId)
        if (rawList.none { it.hasFilter }) return
        val wv = webView ?: return
        if (!pageReady) return
        val seq = filterEvalSeqCounter.incrementAndGet()
        val deferred = CompletableDeferred<Unit>()
        pendingFilterEvals[seq] = deferred
        mainHandler.post {
            val currentWv = webView
            if (currentWv == null || !pageReady) {
                pendingFilterEvals.remove(seq)?.complete(Unit)
                return@post
            }
            runCatching {
                currentWv.evaluateJavascript(
                    "(async function(){try{if(window.__rikkaEvaluateAllInjectFilters){await window.__rikkaEvaluateAllInjectFilters($seq);}else if(window.RikkaBridge&&window.RikkaBridge.onInjectFiltersEvaluated){window.RikkaBridge.onInjectFiltersEvaluated($seq);}}catch(e){if(window.RikkaBridge&&window.RikkaBridge.onInjectFiltersEvaluated){window.RikkaBridge.onInjectFiltersEvaluated($seq);}}})()",
                    null,
                )
            }.onFailure {
                pendingFilterEvals.remove(seq)?.complete(Unit)
            }
        }
        try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            pendingFilterEvals.remove(seq)
        }
    }

    @Volatile private var exitInfoLogged = false
    @Volatile var lastAbnormalExitSummary: String? = null
        private set

    /** [P0-2] Android 11+ 启动时自取证：读取上一次进程退出的内核级原因（Native abort / LMKD / OOM / ANR 及 PSS/RSS）写入日志与崩溃报告目录。 */
    private fun logLastProcessExitInfo(context: Context) {
        if (exitInfoLogged) return
        exitInfoLogged = true
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            runCatching {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
                val exits = am?.getHistoricalProcessExitReasons(context.packageName, 0, 3).orEmpty()
                for ((idx, info) in exits.withIndex()) {
                    val summary = "[exit-info] prev_exit[$idx]: reason=${info.reason} status=${info.status} " +
                        "importance=${info.importance} pss=${info.pss}kB rss=${info.rss}kB " +
                        "ts=${info.timestamp} desc=${info.description}"
                    appendLog("warn", summary)
                    if (idx == 0 && info.reason in setOf(
                            android.app.ApplicationExitInfo.REASON_CRASH,
                            android.app.ApplicationExitInfo.REASON_CRASH_NATIVE,
                            android.app.ApplicationExitInfo.REASON_ANR,
                            android.app.ApplicationExitInfo.REASON_LOW_MEMORY,
                            android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
                            android.app.ApplicationExitInfo.REASON_SIGNALED,
                        )
                    ) {
                        lastAbnormalExitSummary = summary
                        runCatching {
                            val crashDir = java.io.File(context.filesDir, "crash_logs").apply { mkdirs() }
                            val reportFile = java.io.File(crashDir, "native_exit_${info.timestamp}.log")
                            if (!reportFile.exists()) {
                                val traceText = runCatching {
                                    info.traceInputStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText().take(32_000) }
                                }.getOrNull().orEmpty()
                                reportFile.writeText(
                                    buildString {
                                        appendLine("=== RikkaST Process Exit Diagnostic Report ===")
                                        appendLine(summary)
                                        if (traceText.isNotBlank()) {
                                            appendLine("--- Trace ---")
                                            appendLine(traceText)
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }.onFailure { t ->
                appendLog("warn", "[exit-info] query failed: ${t.message}")
            }
        }
    }

    fun registerAuxWebView(wv: WebView, tag: String) {
        auxWebViews[wv] = tag
        appendLog("debug", "[webview] aux registered: $tag (total=${auxWebViews.size})")
    }

    fun unregisterAuxWebView(wv: WebView) {
        val removed = auxWebViews.remove(wv)
        if (removed != null) {
            appendLog("debug", "[webview] aux unregistered: $removed (total=${auxWebViews.size})")
        }
    }

    /** 在主运行时 + 所有辅助 WebView 里执行同一段 JS（按钮派发用）。 */
    fun broadcast(script: String) {
        var n = 0
        val targets = synchronized(auxWebViews) { auxWebViews.keys.toList() }
        for (wv in targets) {
            n++
            try { wv.post { runCatching { wv.evaluateJavascript(script, null) } } } catch (_: Throwable) { }
        }
        appendLog("debug", "[buttons] broadcast to main + $n aux webview(s)")
        eval(script)
    }
    /**
     * [v247] 是否在生成请求里索取 token 概率（ST `power_user.request_token_probabilities`）。
     *
     * JS 侧 `setRequestTokenProbabilities(true)` 后置位，GenerationLoop 读取它决定
     * `TextGenerationParams.logprobs`。默认 false —— 与改动前请求形状完全一致。
     */
    @Volatile var requestTokenProbabilities: Boolean = false

    @Volatile private var appContext: Context? = null
    @Volatile private var pageReady = false

    /** 当前焦点会话（由聊天页面/生成流程更新）。 */
    @Volatile var activeConversationId: String? = null
        private set

    /** 当前焦点会话所属的助手 ID（用于立绘/CG 资源解析与 Node 伴生服务会话隔离）。 */
    @Volatile var activeAssistantId: String? = null
        get() = field ?: activeAssistant?.id?.toString()
        private set

    /** 由 UI 层注入：当前焦点会话的 Assistant 实例提供器。 */
    @Volatile var activeAssistantSupplier: (() -> Assistant?)? = null

    val activeAssistant: Assistant?
        get() = runCatching { activeAssistantSupplier?.invoke() }.getOrNull()

    fun setActiveAssistantId(assistantId: String?) {
        activeAssistantId = assistantId?.takeIf { it.isNotBlank() }
    }

    /** [R9] 开发者模式：开启后 [fireEvent] 额外把事件写入 tavern-runtime.log。 */
    @Volatile var developerMode: Boolean = false
        private set

    /** [R9] 由 ChatService 在发射事件前同步当前 Settings.developerMode。 */
    fun setDeveloperMode(enabled: Boolean) {
        developerMode = enabled
    }

    /** 由 UI 层注入：构建当前会话的消息数组 JSON（JSR `getChatMessages` 语义）。 */
    @Volatile var chatJsonSupplier: (() -> String)? = null

    /** 由 UI 层注入：JS 侧聊天记录内容变更回写（入参为楼层更新 JSON 数组，由 UI 解析并持久化）。 */
    @Volatile var chatUpdater: ((String) -> Unit)? = null

    /** 由 UI 层注入：当前助手卡内 `tavern_helper` 原始 JSON（JSR 卡脚本语义）。 */
    @Volatile var tavernScriptsSupplier: (() -> String)? = null

    /**
     * [v251 根因修复] 由 UI 层注入：按脚本 id 切换启用状态。
     *
     * 入参 (scriptId, enabled)，返回是否成功写入。
     *
     * 为什么需要它：脚本库面板此前**只能看不能改**（只渲染 ✅/⏸ 徽标，没有任何可点控件），
     * 用户在真机上「想关掉某个脚本只能把全局脚本总开关一起关掉」。这不是少一个按钮，
     * 而是「脚本库」缺少了它存在的核心能力。
     *
     * 三种来源（全局 / 卡内 / 预设内嵌）由宿主决定落到哪个存储 —— JS 侧不需要知道，
     * 这样以后新增第四种脚本来源时，脚本库面板不用改。
     */
    @Volatile var tavernScriptToggleSupplier: ((String, Boolean) -> Boolean)? = null

    /** 由 UI 层注入：卡内嵌世界书读取（入参世界书名，返回 ST 风格 world info JSON）。 */
    @Volatile var tavernLorebookSupplier: ((String) -> String)? = null

    /** 由 UI 层注入：当前角色卡最小信息 JSON（name / world）。 */
    @Volatile var tavernCharacterSupplier: (() -> String)? = null

    /** [v208] 由 UI 层注入：可用世界书名列表 JSON（world_names / selected / charLore）。 */
    @Volatile var worldNamesSupplier: (() -> String)? = null

    /**
     * [v246] 由 UI 层注入：当前生效的酒馆预设原始 JSON（`Settings.tavernPresets` 里对应预设的 raw root）。
     *
     * 为什么需要：TRANS-AM / SPreset 系脚本用 `getPreset('in_use').prompts` 读**条目开关**来决定
     * 功能是否生效（如 `ta.enabled`、`ta-history-window`）。此前 runtime 完全没有 `getPreset`，
     * 脚本第一步 `getPreset('in_use').prompts` 就抛 TypeError，整块面板/输出处理全部失效。
     * 返回空串表示当前没有生效预设，JS 侧据此返回 null 而不是抛错。
     */
    @Volatile var tavernPresetSupplier: (() -> String)? = null

    /**
     * [v246] 由 UI 层注入：把修改后的预设写回 `Settings.tavernPresets`。
     * 入参 (presetName, rawJson)；返回是否写入成功。
     * 对应 JSR `replacePreset()` / 预设面板的「保存」动作。
     */
    @Volatile var tavernPresetUpdater: ((String, String) -> Boolean)? = null

    /**
     * [v246] 由 UI 层注入：代理预设名列表 JSON（JSR `getProxyPresetNames` 语义）。
     * 数据源是 `Settings.providers` 里的名字——社区大量用户用第三方中转 API，
     * 这些中转配置在酒馆里就叫「代理预设」。
     */
    @Volatile var proxyPresetNamesSupplier: (() -> String)? = null

    /** [v246] 由 UI 层注入：可用模型 id 列表 JSON（JSR `getModelList` 简化版）。 */
    @Volatile var modelListSupplier: (() -> String)? = null

    /**
     * [v250] 由 UI 层注入：ST `chatCompletionSettings`（`oai_settings` 形状）JSON。
     *
     * 为什么必须一劳永逸：大量预设脚本（双马尾 / TRANS-AM / 各种「按模型分流」脚本）
     * 都靠 `SillyTavern.getContext().chatCompletionSettings.<source>_model` 判断当前模型。
     * 而我们此前给的是**硬编码 stub**（`openai_model: 'unknown'`、没有 `custom_model`），
     * 于是所有按模型分支的逻辑全部落到「未知」，面板显示「未读取到酒馆当前模型」。
     * 这不是某个插件的个性化问题 —— 是宿主对外契约缺字段，改一次全体受益。
     *
     * 数据源 = 当前生效模型 + 该模型所属 provider（见 ChatService）。
     * 未接线时退回 stub（保持旧行为，不崩）。
     */
    @Volatile var chatCompletionSettingsSupplier: (() -> String)? = null

    /**
     * [今晚 P0] 由 UI 层注入：ST `ConnectionProfile[]` JSON（对齐 ST 1.19.0
     * `extensions/connection-manager/index.js` 的 ConnectionProfile 形状）。
     *
     * 为什么需要：9 个真实第三方插件调 `ConnectionManagerRequestService`
     * （22 处 sendRequest / 9 处 getProfile / 2 处 getSupportedProfiles …），
     * 其 `getSupportedProfiles()` 第一行就读
     * `getContext().extensionSettings.connectionManager.profiles`。
     * 此前该键根本不存在 → TypeError。
     *
     * 安全：**绝不包含 API Key**。secret-id 恒为空串，密钥只在 Kotlin 侧取用。
     */
    @Volatile var connectionProfilesSupplier: (() -> String)? = null

    /**
     * [v247 B 组] 由 UI 层注入：全部角色卡 → ST `characters[]` 数组 JSON。
     *
     * 为什么需要：JSR `getCharacterNames()` / `getCharacterIds()` 直接 `characters.map(...)`
     * （`src/function/character.ts:63-69`），`RawCharacter.findIndex(name)` 也遍历它
     * （同文件 :95-101）。此前 runtime 只把**当前**角色塞进 `state.characters`，
     * 于是所有「按名字查别的卡」的 API 全部失效（多卡场景下 `getCharacter('另一张卡')` 抛错）。
     */
    @Volatile var charactersSupplier: (() -> String)? = null

    /**
     * [v247 B 组] 由 UI 层注入：人设数据 → ST `power_user.personas` 形状 JSON。
     *
     * JSR 的人设 API 全部建立在 ST 的 `power_user.personas[avatar_id] = name` +
     * `power_user.persona_descriptions[avatar_id] = {...}` 双表结构上
     * （`src/function/persona.ts:108-140`）。我们的 `Persona` 模型字段完整，
     * 但存储形态不同，必须在这里做形状映射。
     */
    @Volatile var personasSupplier: (() -> String)? = null

    /**
     * [v247 D 组] 由 UI 层注入：当前生效的全部 ST 正则脚本（`RegexScriptData[]` 形状）。
     *
     * 消费方有两处：
     *  1. runtime.js 把它写进 `globalThis.__rikkahub_regex_scripts__`，
     *     供 `st-compat/regex-engine.js` 的 `getRegexedString()` 使用；
     *  2. JSR `getTavernRegexes()`（`src/function/tavern_regex.ts:120-135`）读 `extension_settings.regex`。
     *
     * 数据源 = `mergeActiveRegexScripts(settings, assistant)`（全局 → 预设内嵌 → 卡片内嵌，已去重）。
     */
    @Volatile var regexScriptsSupplier: (() -> String)? = null

    /** 由 UI 层注入：已安装第三方扩展装载列表 JSON（文件夹/入口文件；供 runtime 注入）。 */
    @Volatile var thirdPartyExtensionsSupplier: (() -> String)? = null

    /** 由 UI 层注入：第三方扩展设置（extension_settings 非 variables 部分）JSON。 */
    @Volatile var thirdPartySettingsSupplier: (() -> String)? = null

    /** 由 UI 层注入：第三方扩展设置保存回调（JS `saveSettingsDebounced` 时回写）。 */
    @Volatile var thirdPartySettingsSaver: ((String) -> Unit)? = null

    /** 由 UI 层注入：把用户脚本送进运行时的通道（保留）。 */
    @Volatile var onJsEvent: ((name: String, payloadJson: String) -> Unit)? = null

    /** 由 UI 层注入：STscript 执行入口（JS `triggerSlash` / 快速回复共用；返回管道值）。 */
    @Volatile var slashRunner: ((String) -> String)? = null

    /** 由 UI 层注入：静默生成直连通道（prompt, raw, systemPrompt -> 生成文本），不受管道符 `|` 切分干扰。 */
    @Volatile var quietGenerator: ((String, Boolean, String) -> String)? = null

    /**
     * [v229 A1] 由 ChatService 注入：跑一次「JSR 生成的回复」。
     * 入参 = JSR `/generate` 的请求体（OpenAI 形状），返回宿主 Provider 归一化后的流。
     * 未接线时返回 emptyFlow（调用方回 JSON 错误体，而不是 500 空响应）。
     */
    @Volatile var textGenerationHook: ((String) -> Flow<StreamChunk>)? = null

    /** [v229 A1] 由 ChatService 注入：`/status` 要回报的模型名列表（JSR `getModelList`）。 */
    @Volatile var generationModelIdsSupplier: (() -> List<String>)? = null

    /** [v229 A1] 由 ChatService 注入：当前默认模型名（请求体没带 model 时的回退）。 */
    @Volatile var currentModelIdSupplier: (() -> String?)? = null

    /** [v214] 由 UI 层注入：世界书条目写回（bookName, entriesJson → 是否受理）。 */
    @Volatile var lorebookUpdater: ((String, String) -> Boolean)? = null

    /** [v214] 由 UI 层注入：面板表单发送用户消息（text → 是否受理）。 */
    @Volatile var userMessageSender: ((String) -> Boolean)? = null

    /** 带落库回执的面板发送：(text, answer, onPersisted) -> 是否受理。answer=false 表示只插入用户消息、不触发生成。 */
    @Volatile var userMessageSenderWithReceipt: ((String, Boolean, (Boolean) -> Unit) -> Boolean)? = null

    /** 面板以助手身份插入消息（sendMessageAsAssistant / 卡片剧情推进）。 */
    @Volatile var assistantMessageInserter: ((String) -> Boolean)? = null

    /** 面板 saveChat() 的宿主落点；未接线时视为成功（变量已由去抖持久化）。 */
    @Volatile var chatSaver: (() -> Boolean)? = null

    /**
     * [v243 BUGFIX A2] 由 UI 层注入：JS `createChatMessages` 的宿主落点
     * （jsonText = [{role,name,message,data}] → 是否受理）。
     *
     * ⚠️ 必须**同步**完成会话状态更新（见 ChatVM.insertRuntimeChatMessages 的注释）：
     * 卡脚本的典型序列是 `await createChatMessages(...); await triggerSlash('/trigger')`，
     * 而 ChatService 每个入口都会 cancel 上一个 job —— 排队的异步插入会被 /trigger 直接取消。
     */
    @Volatile var chatInserter: ((String) -> Boolean)? = null

    /** JS `deleteChatMessages` 的宿主落点（idsJson = [0, 1, ...] → 是否受理）。 */
    @Volatile var chatDeleter: ((String) -> Boolean)? = null

    /**
     * [v247] 聊天分支：从指定楼层分叉出新会话。
     *
     * 入参 (messageIndex, swipeId, title)：
     *  - messageIndex：要分叉的楼层（含该楼层）
     *  - swipeId：-1 表示用当前 swipe，否则用指定 swipe
     *  - title：书签标题（空串 = 普通分支）
     * 返回 `{"ok":true,"id":"<新会话uuid>"}` 或 `{"ok":false,"error":"..."}`。
     *
     * 对应 ST `public/scripts/bookmarks.js:452 branchChat()` / `createBranch()`。
     */
    @Volatile var conversationBrancher: ((Int, Int, String) -> String)? = null

    /**
     * [Dim 3] 创建书签/检查点（ST `bookmarks.js:255 createNewBookmark` 落点）。
     * 入参 (messageIndex, title)，返回 `{"ok":true,"id":"<新会话uuid>"}` 或 `{"ok":false,"error":"..."}`。
     */
    @Volatile var checkpointCreator: ((Int, String) -> String)? = null

    /**
     * [Dim 3] 直连切换指定楼层的 Swipe 变体（ST `swipe-picker.js:jumpToSwipe` 落点）。
     * 入参 (messageIndex, swipeIndex)，返回是否持久化成功。
     */
    @Volatile var messageSwipeSelector: ((Int, Int) -> Boolean)? = null

    /**
     * [v247] 切换到指定会话（ST `openCharacterChat(fileName)` 语义）。
     * 入参 = 会话 id 字符串；返回是否成功。
     */
    @Volatile var conversationOpener: ((String) -> Boolean)? = null

    /**
     * [v247] 图片描述（ST `extensions/caption` 语义）。
     *
     * 入参 (imageUrlOrDataUrl, prompt)，返回描述文本；未接线/失败返回空串。
     * 宿主侧走已有 OCR 管线（`OcrTransformer.kt` + `Settings.ocrModelId/ocrPrompt`）。
     */
    @Volatile var imageCaptioner: ((String, String) -> String)? = null

    /**
     * [v248] ActionLoader 活跃状态（ST `action-loader.js` 的 `loader` 对象语义）。
     *
     * 扩展会 `loader.show({ blocking: true })` 然后读 `loader.isBlocking()`
     * 决定是否拦截用户输入。宿主侧必须真的记住这个状态，不能永远是 false。
     */
    @Volatile var actionLoaderCount: Int = 0
    @Volatile var actionLoaderBlocking: Boolean = false

    /**
     * [v248] 文本翻译（ST `extensions/translate/index.js:translate()` 语义）。
     *
     * 入参 (text, targetLang)，返回译文；未接线/失败返回空串（调用方自行回退原文）。
     * 宿主侧走已有 `TranslationHandler`（`Settings.translateModeId/translatePrompt`），
     * 与「翻译消息」按钮、TranslatorPage 用同一个模型、同一份用量记账。
     *
     * 为什么不能返回 null：`st-compat/extensions/translate/index.js` 的 `translate()`
     * 是 ST 的公开导出，第三方扩展会 `import { translate }`。返回 null 时调用方
     * 拿到的是 null 而不是字符串，`.trim()` / 模板拼接都会炸或写出 "null"。
     */
    @Volatile var textTranslator: ((String, String) -> String)? = null

    /**
     * [v247] Instruct 序列模板（ST `power_user.instruct` 语义）。
     *
     * 数据源：当前助手的 `Assistant.instructTemplate`（`InstructTemplate.kt:24-49`，
     * 字段与 ST 的 `instruct` 一一对应）。
     *
     * 为什么需要：`st-compat/instruct-mode.js` 的 `formatInstructModePrompt()` 是
     * Instruct 模式的核心格式化函数，扩展会用它组装 prompt。没有数据源时它只能返回原文，
     * 表现是「Instruct 开了但没生效」。
     */
    @Volatile var instructTemplateSupplier: (() -> String)? = null

    /**
     * [v243 BUGFIX A3] 由 UI 层注入：JSR 世界书条目写入
     * （bookName, payloadJson = {upsert:[...],delete:[uid],replaceAll:bool} → 是否受理）。
     */
    @Volatile var lorebookUpserter: ((String, String) -> Boolean)? = null

    /** JSR `createOrReplaceWorldbook` / `createWorldbook` 整书创建或替换回调（bookName, entriesJson, replaceIfExists）。 */
    @Volatile var lorebookCreator: ((String, String, Boolean) -> Boolean)? = null

    /** JSR `deleteWorldbook` 整书删除回调（bookName）。 */
    @Volatile var lorebookDeleter: ((String) -> Boolean)? = null

    /** JSR `setChatLorebook` / `rebindCharWorldbooks` / `rebindGlobalWorldbooks` 绑定回调（scope, namesJson）。 */
    @Volatile var lorebookRebinder: ((String, String) -> Boolean)? = null

    /** [Dim 6] st-compat/group-chats.js 群聊写接口（list/createChat/edit/delete）回写 Kotlin 持久化处理器 */
    @Volatile var groupChatHandler: ((String?, String?) -> String)? = null

    /** JS 自定义斜杠命令异步等待槽（seq → deferred）。 */
    val pendingSlash = ConcurrentHashMap<Long, CompletableDeferred<String>>()
    private val slashSeqCounter = AtomicLong(0)

    /** MVU bundle 是否已就绪（由 JS 侧 mvu_ready / mvu_error 事件维护）。 */
    @Volatile var isMvuActive: Boolean = false
        private set

    // ==================== [10-19-21] 通用悬浮窗状态 & 双通道 TTS 隔离 ====================
    data class FloatingWindowSummary(
        val hasIphonie: Boolean = false,
        val hasMemory: Boolean = false,
        val hasLittleWhiteBox: Boolean = false,
        val hasCardFloating: Boolean = false,
        val cardFloatingCount: Int = 0,
    ) {
        val hasAny: Boolean
            get() = hasIphonie || hasMemory || hasLittleWhiteBox || hasCardFloating
    }

    data class StIphonieTtsState(
        val phase: String = "idle",
        val playing: Boolean = false,
        val message: String = "等待播放",
    )

    private val _floatingWindowsFlow = MutableStateFlow(FloatingWindowSummary())
    val floatingWindowsFlow: StateFlow<FloatingWindowSummary> get() = _floatingWindowsFlow

    private val _requestedFloatingTargetFlow = MutableStateFlow<String?>(null)
    val requestedFloatingTargetFlow: StateFlow<String?> get() = _requestedFloatingTargetFlow

    /** 浮窗目标状态机：只有 JS 校验 DOM 并真正打开后才进入 Ready。 */
    sealed interface FloatingTargetState {
        data object Closed : FloatingTargetState
        data class Opening(val target: String) : FloatingTargetState
        data class Ready(val target: String) : FloatingTargetState
        data class Failed(val target: String, val reason: String) : FloatingTargetState
    }

    private val _floatingTargetStateFlow = MutableStateFlow<FloatingTargetState>(FloatingTargetState.Closed)
    val floatingTargetStateFlow: StateFlow<FloatingTargetState> get() = _floatingTargetStateFlow

    @Volatile
    var lastSuccessfulFloatingTarget: String? = null
        private set

    private val _stIphonieTtsStateFlow = MutableStateFlow(StIphonieTtsState())
    val stIphonieTtsStateFlow: StateFlow<StIphonieTtsState> get() = _stIphonieTtsStateFlow

    /** 由上游系统原生 TTS (LocalTTSState) 注册的停止回调：当 ST-iPhonie 开始播音时自动停止原生 TTS，防止双通道冲突。 */
    @Volatile
    var nativeTtsStopper: (() -> Unit)? = null

    val isStIphonieSpeaking: Boolean
        get() = _stIphonieTtsStateFlow.value.playing || _stIphonieTtsStateFlow.value.phase == "playing"

    private val _isBootReadyFlow = MutableStateFlow(false)
    val isBootReadyFlow: StateFlow<Boolean> get() = _isBootReadyFlow
    val isBootReady: Boolean get() = _isBootReadyFlow.value

    @Volatile private var webviewCreateAtMs: Long = 0L
    @Volatile private var indexFirstByteAtMs: Long = 0L
    @Volatile private var pageFinishedAtMs: Long = 0L
    @Volatile private var bootCompleteAtMs: Long = 0L

    data class WebViewBootRecord(
        val seq: Long,
        val hostType: String,
        val hostId: String,
        val stage: String,
        val detail: String,
        val timestampMs: Long = System.currentTimeMillis(),
    )

    private val bootRecordSeq = AtomicLong(0)
    private val bootRecords = ConcurrentLinkedQueue<WebViewBootRecord>()
    private const val MAX_BOOT_RECORDS = 240

    fun recordWebViewBootStage(
        hostType: String,
        hostId: String,
        stage: String,
        detail: String = "",
    ): WebViewBootRecord {
        val rec = WebViewBootRecord(
            seq = bootRecordSeq.incrementAndGet(),
            hostType = hostType,
            hostId = hostId,
            stage = stage,
            detail = detail,
        )
        bootRecords.offer(rec)
        while (bootRecords.size > MAX_BOOT_RECORDS) {
            bootRecords.poll()
        }
        appendLog(
            "info",
            "[webview-boot][#${rec.seq}][$hostType:$hostId][$stage] $detail",
        )
        return rec
    }

    fun getWebViewBootRecords(hostType: String? = null): List<WebViewBootRecord> {
        val all = bootRecords.toList()
        return if (hostType == null) all else all.filter { it.hostType == hostType }
    }

    fun clearWebViewBootRecords() {
        bootRecords.clear()
    }

    fun auxWebViewCount(): Int = auxWebViews.size

    fun bootTimeline(): List<WebViewBootRecord> = bootRecords.toList()

    /** 开发者测试台用：对所有辅助 WebView（消息面板）执行同一段探针 JS。 */
    suspend fun evaluateJsOnAuxProbes(script: String, timeoutMs: Long = 2_000L): List<String> {
        val views = synchronized(auxWebViews) { auxWebViews.keys.toList() }
        if (views.isEmpty()) return emptyList()
        return coroutineScope {
            views.map { wv ->
                async(Dispatchers.Main.immediate) {
                    withTimeoutOrNull(timeoutMs) {
                        suspendCancellableCoroutine<String?> { continuation ->
                            runCatching {
                                wv.evaluateJavascript(script) { result ->
                                    if (continuation.isActive) continuation.resume(result)
                                }
                            }.onFailure {
                                if (continuation.isActive) continuation.resume(null)
                            }
                        }
                    } ?: "null"
                }
            }.awaitAll()
        }
    }

    /** 开发者测试台用：在主运行时执行一段返回 JSON/字符串的 JS，带超时且不抛异常。 */
    suspend fun evaluateJsProbe(script: String, timeoutMs: Long = 3_000L): String? {
        if (!pageReady || isInJavaBridgeCall()) return null
        val wv = webView ?: return null
        return withTimeoutOrNull(timeoutMs) {
            withContext(Dispatchers.Main.immediate) {
                suspendCancellableCoroutine<String?> { continuation ->
                    runCatching {
                        wv.evaluateJavascript(script) { result ->
                            if (continuation.isActive) continuation.resume(result)
                        }
                    }.onFailure {
                        if (continuation.isActive) continuation.resume(null)
                    }
                }
            }
        }
    }

    /** 由 UI 层（ChatPage / ChatVM）注入：停止当前会话生成（响应 JS 侧 SillyTavern.getContext().stopGeneration）。 */
    @Volatile
    var generationStopper: (() -> Boolean)? = null

    fun cancelAllPendingOperations(reason: String = "manual") {
        cancelAllChatCompletions()
        val hookKeys = pendingGenHooks.keys.toList()
        hookKeys.forEach { seq ->
            pendingGenHooks.remove(seq)?.cancel()
        }
        val frpKeys = pendingSpresetFrp.keys.toList()
        frpKeys.forEach { seq ->
            pendingSpresetFrp.remove(seq)?.cancel()
        }
        val slashKeys = pendingSlash.keys.toList()
        slashKeys.forEach { seq ->
            pendingSlash.remove(seq)?.cancel()
        }
        val ejsKeys = pendingEjs.keys.toList()
        ejsKeys.forEach { seq ->
            pendingEjs.remove(seq)?.cancel()
        }
        val macroKeys = pendingMacros.keys.toList()
        macroKeys.forEach { seq ->
            pendingMacros.remove(seq)?.cancel()
        }
        val fmtKeys = pendingFormatterStages.keys.toList()
        fmtKeys.forEach { seq ->
            pendingFormatterStages.remove(seq)?.cancel()
        }
        val filterKeys = pendingFilterEvals.keys.toList()
        filterKeys.forEach { seq ->
            pendingFilterEvals.remove(seq)?.cancel()
        }
        val proxyKeys = activeProxyHttpJobs.keys.toList()
        proxyKeys.forEach { id -> abortProxyHttpRequest(id) }
        val imgKeys = activeJsImageGenJobs.keys.toList()
        imgKeys.forEach { id -> cancelJsImageGeneration(id) }
        eval("window.__rikkaAbortActiveGeneration && window.__rikkaAbortActiveGeneration(${JSONObject.quote(reason)});")
        appendLog(
            "info",
            "[cancel] cancelAllPendingOperations reason=$reason genHooks=${hookKeys.size} slash=${slashKeys.size} ejs=${ejsKeys.size}",
        )
    }

    fun dispatchStopGeneration(): Boolean {
        cancelAllPendingOperations("js_stopGeneration")
        val stopper = generationStopper
        val ok = if (stopper != null) {
            runCatching { stopper.invoke() }.getOrDefault(false)
        } else {
            false
        }
        appendLog("info", "[cancel] dispatchStopGeneration from JS bridge: stopperWired=${stopper != null} ok=$ok")
        return ok
    }

    /** 外链资源网络模式（设置页修改后由 ChatPage 同步到资源加载器）。 */
    var resourceNetworkMode: me.rerere.rikkahub.data.datastore.ResourceFetchMode = me.rerere.rikkahub.data.datastore.ResourceFetchMode.AUTO
        set(value) {
            field = value
            TavernResourceRoute.updateMode(
                when (value) {
                    me.rerere.rikkahub.data.datastore.ResourceFetchMode.AUTO -> ResourceNetworkMode.AUTO
                    me.rerere.rikkahub.data.datastore.ResourceFetchMode.DIRECT -> ResourceNetworkMode.DIRECT
                    me.rerere.rikkahub.data.datastore.ResourceFetchMode.VPN -> ResourceNetworkMode.VPN
                }
            )
        }

    private val floatingHiddenTargetsByConv = ConcurrentHashMap<String, MutableSet<String>>()
    private val _floatingHiddenVersionFlow = MutableStateFlow(0L)
    val floatingHiddenVersionFlow: StateFlow<Long> get() = _floatingHiddenVersionFlow

    @Volatile
    private var pendingFloatingAttachment: Pair<java.lang.ref.WeakReference<android.view.ViewGroup>, String>? = null

    @Volatile
    internal var lastAttachedFloatingTarget: String? = null

    private val activeProxyHttpJobs = ConcurrentHashMap<String, kotlinx.coroutines.Job>()
    private val activeProxyHttpCalls = ConcurrentHashMap<String, java.net.HttpURLConnection>()
    private val activeJsImageGenJobs = ConcurrentHashMap<String, kotlinx.coroutines.Job>()

    /** 可选宿主生图钩子（请求 JSON -> Base64 PNG 字符串或抛异常）；未注入时自动从 SettingsStore + ProviderManager 解析。 */
    @Volatile
    var imageGenerationHook: (suspend (String) -> String)? = null

    @Volatile
    var imageGenerationStatusSupplier: (() -> String)? = null

    @Volatile
    var webViewFileChooserLauncher: ((mimeTypes: Array<String>, allowMultiple: Boolean, callback: android.webkit.ValueCallback<Array<Uri>>) -> Boolean)? = null

    data class WebViewJsDialogEvent(
        val type: String, // "alert" | "confirm" | "prompt"
        val message: String,
        val defaultValue: String = "",
        val onConfirm: (String?) -> Unit,
        val onCancel: () -> Unit,
    )

    private val _webViewJsDialogFlow = MutableStateFlow<WebViewJsDialogEvent?>(null)
    val webViewJsDialogFlow: StateFlow<WebViewJsDialogEvent?> get() = _webViewJsDialogFlow

    fun dismissWebViewJsDialog() {
        _webViewJsDialogFlow.value = null
    }

    fun requestWebViewFileChooser(
        callback: android.webkit.ValueCallback<Array<Uri>>,
        mimeTypes: Array<String>,
        allowMultiple: Boolean,
    ): Boolean {
        val launcher = webViewFileChooserLauncher ?: return false
        return runCatching { launcher(mimeTypes, allowMultiple, callback) }.getOrDefault(false)
    }

    fun dispatchWebViewJsAlert(message: String, result: android.webkit.JsResult?): Boolean {
        if (result == null) return false
        _webViewJsDialogFlow.value = WebViewJsDialogEvent(
            type = "alert",
            message = message,
            onConfirm = {
                _webViewJsDialogFlow.value = null
                runCatching { result.confirm() }
            },
            onCancel = {
                _webViewJsDialogFlow.value = null
                runCatching { result.confirm() }
            },
        )
        return true
    }

    fun dispatchWebViewJsConfirm(message: String, result: android.webkit.JsResult?): Boolean {
        if (result == null) return false
        _webViewJsDialogFlow.value = WebViewJsDialogEvent(
            type = "confirm",
            message = message,
            onConfirm = {
                _webViewJsDialogFlow.value = null
                runCatching { result.confirm() }
            },
            onCancel = {
                _webViewJsDialogFlow.value = null
                runCatching { result.cancel() }
            },
        )
        return true
    }

    fun dispatchWebViewJsPrompt(
        message: String,
        defaultValue: String,
        result: android.webkit.JsPromptResult?,
    ): Boolean {
        if (result == null) return false
        _webViewJsDialogFlow.value = WebViewJsDialogEvent(
            type = "prompt",
            message = message,
            defaultValue = defaultValue,
            onConfirm = { input ->
                _webViewJsDialogFlow.value = null
                runCatching { result.confirm(input ?: defaultValue) }
            },
            onCancel = {
                _webViewJsDialogFlow.value = null
                runCatching { result.cancel() }
            },
        )
        return true
    }

    fun isFloatingTargetHidden(conversationId: String?, target: String): Boolean {
        val convKey = conversationId?.takeIf { it.isNotBlank() } ?: activeConversationId ?: "default"
        val set = floatingHiddenTargetsByConv[convKey] ?: return false
        return target in set || "all" in set
    }

    fun hideFloatingTargetForCurrentChat(target: String = "card") {
        val convKey = activeConversationId?.takeIf { it.isNotBlank() } ?: "default"
        val set = floatingHiddenTargetsByConv.getOrPut(convKey) { ConcurrentHashMap.newKeySet() }
        set.add(target.ifBlank { "card" })
        _floatingHiddenVersionFlow.value = _floatingHiddenVersionFlow.value + 1L
        dismissFloatingWindow()
    }

    fun clearHiddenFloatingTargetsForCurrentChat() {
        val convKey = activeConversationId?.takeIf { it.isNotBlank() } ?: "default"
        floatingHiddenTargetsByConv.remove(convKey)
        _floatingHiddenVersionFlow.value = _floatingHiddenVersionFlow.value + 1L
    }

    fun closeFloatingWindowFromJs(target: String = "", hideForCurrentChat: Boolean = false): Boolean {
        mainHandler.post {
            if (hideForCurrentChat) {
                hideFloatingTargetForCurrentChat(target.ifBlank { _requestedFloatingTargetFlow.value ?: "card" })
            } else {
                dismissFloatingWindow()
            }
        }
        return true
    }

    fun requestOpenFloatingWindow(target: String = "iphonie") {
        if (isFloatingTargetHidden(activeConversationId, target)) {
            appendLog("info", "[floating] skipped opening hidden target='$target' for conv=$activeConversationId")
            return
        }
        _requestedFloatingTargetFlow.value = target
        _floatingTargetStateFlow.value = FloatingTargetState.Opening(target)
    }

    private val floatingOpenCoordinator = FloatingOpenCoordinator()
    @Volatile
    private var floatingOpenTimeoutRunnable: Runnable? = null

    private fun cancelFloatingOpenTimeout() {
        val pending = floatingOpenTimeoutRunnable
        floatingOpenTimeoutRunnable = null
        if (pending != null) {
            runCatching { mainHandler.removeCallbacks(pending) }
        }
    }

    fun dismissFloatingWindow() {
        floatingOpenCoordinator.cancel()
        cancelFloatingOpenTimeout()
        _requestedFloatingTargetFlow.value = null
        _floatingTargetStateFlow.value = FloatingTargetState.Closed
        eval("window.__rikkaCloseFloatingStage && window.__rikkaCloseFloatingStage();")
    }

    fun switchFloatingWindowTarget(target: String) {
        floatingOpenCoordinator.cancel()
        cancelFloatingOpenTimeout()
        _requestedFloatingTargetFlow.value = target
        _floatingTargetStateFlow.value = FloatingTargetState.Opening(target)
        // 真正的 WebView 挂载/切换由 TavernFloatingWindowModal 的 LaunchedEffect(selectedTarget)
        // 调 attachHostWebViewToContainer 完成，避免同一次点击重复执行两次 open 把二级菜单重置。
    }

    fun retryFloatingWindowTarget(target: String) {
        if (webView == null || !pageReady) {
            _floatingTargetStateFlow.value = FloatingTargetState.Opening(target)
            return
        }
        evalFloatingOpen(target, JSONObject.quote(target), force = true)
    }

    /** 开发者测试台清理：不把测试目标写进用户下次默认选择。 */
    fun resetFloatingTargetSelection() {
        floatingOpenCoordinator.cancel()
        cancelFloatingOpenTimeout()
        lastSuccessfulFloatingTarget = null
        lastAttachedFloatingTarget = null
        _floatingTargetStateFlow.value = FloatingTargetState.Closed
    }

    fun reportFloatingTargetResult(target: String, ok: Boolean, reason: String = "") {
        val requested = _requestedFloatingTargetFlow.value
        val decision = floatingOpenCoordinator.complete(
            target = target,
            requestedTarget = requested,
            nowMs = System.currentTimeMillis(),
        )
        if (decision is FloatingOpenCoordinator.ResultDecision.IgnoredStale) {
            appendLog("debug", "[floating] ignore stale result target='$target' requested='$requested'")
            return
        }
        val elapsedMs = (decision as FloatingOpenCoordinator.ResultDecision.Accepted).elapsedMs
        mainHandler.post {
            cancelFloatingOpenTimeout()
            if (ok) {
                lastSuccessfulFloatingTarget = target
                lastAttachedFloatingTarget = target
                _floatingTargetStateFlow.value = FloatingTargetState.Ready(target)
                val timing = if (elapsedMs >= 0L) " elapsedMs=$elapsedMs" else ""
                appendLog("info", "[floating] target ready='$target'$timing")
            } else {
                if (lastAttachedFloatingTarget == target) lastAttachedFloatingTarget = null
                _floatingTargetStateFlow.value = FloatingTargetState.Failed(
                    target = target,
                    reason = reason.ifBlank { "目标 DOM 未就绪" },
                )
                appendLog("warn", "[floating] target failed='$target' reason='$reason'")
            }
        }
    }

    private fun evalFloatingOpen(target: String, escapedTarget: String, force: Boolean = false) {
        val wv = webView
        if (wv == null || !pageReady) {
            _floatingTargetStateFlow.value = FloatingTargetState.Opening(target)
            pendingFloatingAttachment?.let { pending ->
                pendingFloatingAttachment = pending.first.get()?.let {
                    java.lang.ref.WeakReference(it) to target
                }
            }
            return
        }
        val decision = floatingOpenCoordinator.begin(
            target = target,
            nowMs = System.currentTimeMillis(),
            force = force,
        )
        if (decision is FloatingOpenCoordinator.BeginDecision.Deduplicated) {
            appendLog("debug", "[floating] dedup in-flight open target='$target' seq=${decision.seq} elapsedMs=${decision.elapsedMs}")
            return
        }
        val seq = (decision as FloatingOpenCoordinator.BeginDecision.Start).seq
        val timeoutMs = decision.timeoutMs
        _floatingTargetStateFlow.value = FloatingTargetState.Opening(target)
        cancelFloatingOpenTimeout()
        val timeoutRunnable = Runnable {
            val elapsedMs = floatingOpenCoordinator.fireTimeout(seq, System.currentTimeMillis()) ?: return@Runnable
            if (_floatingTargetStateFlow.value is FloatingTargetState.Opening &&
                _requestedFloatingTargetFlow.value == target
            ) {
                if (lastAttachedFloatingTarget == target) lastAttachedFloatingTarget = null
                _floatingTargetStateFlow.value = FloatingTargetState.Failed(
                    target = target,
                    reason = "运行时没有返回浮窗打开结果（超时 ${timeoutMs / 1000}s）",
                )
                appendLog("warn", "[floating] open timeout target='$target' seq=$seq elapsedMs=$elapsedMs")
            }
        }
        floatingOpenTimeoutRunnable = timeoutRunnable
        mainHandler.postDelayed(timeoutRunnable, timeoutMs)
        runCatching {
            wv.evaluateJavascript(
                "window.__rikkaOpenFloatingTarget && window.__rikkaOpenFloatingTarget($escapedTarget, $force);",
            ) { raw ->
                val obj = runCatching {
                    if (raw.isNullOrBlank() || raw == "null") null else JSONObject(raw)
                }.getOrNull()
                // async function 返回 Promise，evaluateJavascript 回调通常拿到 {}；
                // 真正的结果由 JS 内部 RikkaBridge.onFloatingTargetResult 回执，这里只在
                // 回调明确带 ok 字段时处理，避免把 Promise 的 {} 误判成失败。
                if (obj != null && obj.has("ok")) {
                    reportFloatingTargetResult(
                        target = target,
                        ok = obj.optBoolean("ok", false),
                        reason = obj.optString("reason", ""),
                    )
                }
            }
        }.onFailure {
            reportFloatingTargetResult(target, ok = false, reason = it.message ?: "JS 调用失败")
        }
    }

    /** 停止 ST-iPhonie 角色语音（当上游系统原生 TTS 启动或用户点击停止时调用）。 */
    fun stopStIphonieTts(reason: String = "manual") {
        appendLog("debug", "[tts-isolation] stopping ST-iPhonie TTS (reason=$reason)")
        _stIphonieTtsStateFlow.value = _stIphonieTtsStateFlow.value.copy(phase = "idle", playing = false)
        broadcast("window.__rikkaStopIphonieTts && window.__rikkaStopIphonieTts();")
    }

    /** 切换 ST-iPhonie 暂停/继续播放。 */
    fun toggleStIphonieTts() {
        nativeTtsStopper?.let { stopper -> mainHandler.post { runCatching { stopper() } } }
        broadcast("window.__rikkaToggleIphonieTts && window.__rikkaToggleIphonieTts();")
    }

    /** 使用 ST-iPhonie 角色语音通道朗读指定楼层（与系统原生 TTS 通道独立区分）。 */
    fun playFloorWithStIphonie(floorIndex: Int) {
        nativeTtsStopper?.let { stopper -> mainHandler.post { runCatching { stopper() } } }
        eval("window.__rikkaPlayFloorIphonieTts && window.__rikkaPlayFloorIphonieTts($floorIndex);")
    }

    /**
     * 将常驻主运行时 WebView 挂载到可视悬浮窗容器（零二次白屏、零 IndexedDB 锁冲突、100% 保持小手机与卡脚本实时状态）。
     */
    fun attachHostWebViewToContainer(container: android.view.ViewGroup, target: String) {
        pendingFloatingAttachment = java.lang.ref.WeakReference(container) to target
        ensureStarted(container.context)
        val wv = webView ?: return
        runCatching {
            wv.setBackgroundColor(android.graphics.Color.parseColor("#121318"))
            wv.visibility = android.view.View.VISIBLE
            wv.isFocusable = true
            wv.isFocusableInTouchMode = true
            val parentChanged = wv.parent !== container
            if (parentChanged) {
                (wv.parent as? android.view.ViewGroup)?.removeView(wv)
                container.addView(
                    wv,
                    android.view.ViewGroup.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    ),
                )
            }
            if (pageReady && (parentChanged || lastAttachedFloatingTarget != target)) {
                // 只有 JS 校验 DOM 并返回 ok 后才写入 lastAttachedFloatingTarget；
                // 打开失败仍可对同一目标重试，不会把失败状态误记为已附加。
                val escaped = JSONObject.quote(target)
                evalFloatingOpen(target, escaped, force = false)
            } else if (pageReady && _floatingTargetStateFlow.value !is FloatingTargetState.Ready) {
                evalFloatingOpen(target, JSONObject.quote(target), force = false)
            }
        }.onFailure { e ->
            appendLog("error", "[floating] attachHostWebViewToContainer failed: ${e.message}")
        }
    }

    private fun flushPendingFloatingAttachment() {
        val pending = pendingFloatingAttachment ?: return
        val container = pending.first.get() ?: return
        val target = pending.second
        mainHandler.post {
            if (pendingFloatingAttachment?.first?.get() === container) {
                attachHostWebViewToContainer(container, target)
            }
        }
    }

    /**
     * 从可视悬浮窗容器安全摘除常驻主运行时 WebView（不销毁实例，继续在后台保持小手机语音与脚本运行）。
     */
    fun detachHostWebViewFromContainer(container: android.view.ViewGroup) {
        if (pendingFloatingAttachment?.first?.get() === container) {
            pendingFloatingAttachment = null
        }
        floatingOpenCoordinator.cancel()
        cancelFloatingOpenTimeout()
        lastAttachedFloatingTarget = null
        val wv = webView ?: return
        runCatching {
            wv.evaluateJavascript("window.__rikkaCloseFloatingStage && window.__rikkaCloseFloatingStage();", null)
            wv.clearFocus()
            wv.isFocusable = false
            wv.isFocusableInTouchMode = false
            if (wv.parent === container) {
                container.removeView(wv)
            }
        }
    }

    /** 处理 JS 侧生命周期事件（由桥回调触发）。 */
    fun handleJsLifecycleEvent(name: String, payloadJson: String = "{}") {
        when (name) {
            "runtime_imported" -> {
                val mode = runCatching {
                    (Json.parseToJsonElement(payloadJson) as? JsonObject)
                        ?.get("mode")?.jsonPrimitive?.contentOrNull
                }.getOrNull()?.ifBlank { "host" } ?: "host"
                val (hostType, hostId) = when (mode) {
                    "panel" -> "panel" to "aux"
                    "ext-settings" -> "ext-settings" to "aux"
                    else -> "host-runtime" to "main"
                }
                recordWebViewBootStage(hostType, hostId, "runtime_imported", payloadJson)
            }
            "script_ready" -> {
                recordWebViewBootStage("host-runtime", "main", "script_ready", payloadJson)
            }
            "panel_ready" -> {
                recordWebViewBootStage("panel", "aux", "panel_ready", payloadJson)
            }
            "ext_settings_loaded" -> {
                recordWebViewBootStage("ext-settings", "aux", "ext_settings_loaded", payloadJson)
            }
            "boot_complete" -> {
                _isBootReadyFlow.value = true
                bootCompleteAtMs = System.currentTimeMillis()
                recordWebViewBootStage("host-runtime", "main", "boot_complete", payloadJson)
                val totalMs = if (webviewCreateAtMs > 0L) (bootCompleteAtMs - webviewCreateAtMs) else -1L
                val firstByteMs = if (webviewCreateAtMs > 0L && indexFirstByteAtMs > 0L) (indexFirstByteAtMs - webviewCreateAtMs) else -1L
                val domMs = if (webviewCreateAtMs > 0L && pageFinishedAtMs > 0L) (pageFinishedAtMs - webviewCreateAtMs) else -1L
                appendLog(
                    "info",
                    "[perf] webview boot_complete: total=${totalMs}ms index_first_byte=${firstByteMs}ms dom_ready=${domMs}ms payload=$payloadJson",
                )
                flushPendingFloatingAttachment()
            }
            "close_floating_window" -> runCatching {
                val obj = JSONObject(payloadJson)
                val target = obj.optString("target", "")
                val hideForChat = obj.optBoolean("hideForChat", false)
                closeFloatingWindowFromJs(target, hideForChat)
            }
            "mvu_ready" -> isMvuActive = true
            "mvu_error" -> isMvuActive = false
            "iphonie_tts_state" -> runCatching {
                val obj = JSONObject(payloadJson)
                val phase = obj.optString("phase", "idle")
                val playing = obj.optBoolean("playing", false)
                val msg = obj.optString("message", "")
                _stIphonieTtsStateFlow.value = StIphonieTtsState(
                    phase = phase,
                    playing = playing,
                    message = msg,
                )
                if (playing) {
                    nativeTtsStopper?.let { stopper ->
                        mainHandler.post { runCatching { stopper() } }
                    }
                }
            }
            "floating_windows_changed" -> runCatching {
                val obj = JSONObject(payloadJson)
                _floatingWindowsFlow.value = FloatingWindowSummary(
                    hasIphonie = obj.optBoolean("hasIphonie", false),
                    hasMemory = obj.optBoolean("hasMemory", false),
                    hasLittleWhiteBox = obj.optBoolean("hasLittleWhiteBox", false),
                    hasCardFloating = obj.optBoolean("hasCardFloating", false),
                    cardFloatingCount = obj.optInt("cardFloatingCount", 0),
                )
            }
            "request_open_floating_window" -> runCatching {
                val obj = JSONObject(payloadJson)
                val target = obj.optString("target", "iphonie").ifBlank { "iphonie" }
                requestOpenFloatingWindow(target)
            }
            // [v218.1] 面板渲染完成 → 主运行时补发 ST 的 RENDERED 事件（防与 ChatService 重复双发）。
            "panel_rendered" -> runCatching {
                val obj = JSONObject(payloadJson)
                val id = obj.optInt("messageId", -1)
                if (id >= 0) {
                    val isUser = obj.optBoolean("isUser")
                    if (isUser) {
                        fireEvent("user_message_rendered", "{\"args\":[$id]}")
                    } else if (shouldEmitPanelRendered(activeConversationId, id)) {
                        fireEvent("character_message_rendered", "{\"args\":[$id,\"normal\"]}")
                    }
                }
            }
        }
    }

    /** 发布 `/js` 执行结果到 UI 观察流（由桥回调触发）。 */
    fun publishJsResult(payloadJson: String) {
        runCatching {
            val obj = JSONObject(payloadJson)
            val ok = obj.optBoolean("ok")
            val raw = if (ok) obj.optString("value") else obj.optString("error")
            val text = if (raw.length > 400) raw.take(400) + "..." else raw
            _lastJsResult.value = JsResult(ok, text.ifBlank { "(empty)" }, ++jsResultSeq)
        }
    }

    val isPageReady: Boolean get() = pageReady
    val isStarted: Boolean get() = webView != null

    /** 最近一次 `/js` 执行结果（供 UI 展示）。 */
    val lastJsResult: StateFlow<JsResult?> get() = _lastJsResult

    // ==================== 生命周期 ====================

    /** 只设置资产拦截器上下文，不创建主运行时 WebView（扩展设置等辅助 WebView 用）。 */
    fun ensureContext(context: Context) {
        val appCtx = context.applicationContext
        appContext = appCtx
        me.rerere.rikkahub.data.ai.transformers.PromptInjectionTransformer.attachTimedEffectsStore(WorldInfoTimedEffectsStore(appCtx.filesDir))
        logLastProcessExitInfo(appCtx)
    }

    /**
     * 启动主运行时 WebView。
     *
     * ⚠️⚠️ [第6轮 P0-1 · 白条根因] `appContext` 必须**同步**赋值，绝不能放进 `mainHandler.post`。
     *
     * 真机铁证（2026-10-14 14:48:42.638 ~ 14:48:43.199）：
     *   · `MessageHtmlBlock` 的面板 WebView 在 `factory` 里先调 `ensureStarted(context)`，
     *     紧接着**同一帧内**就 `loadUrl(BASE_URL + "panel.html")`；
     *   · 旧实现里 `appContext` 是在 `post` 出去的 `createWebView()` 内部才赋值的，
     *     于是这段窗口里 `interceptAsset()` 走到 `openAsset()` 的
     *     `val ctx = appContext ?: return null` 直接返回 null；
     *   · `shouldInterceptRequest` 返回 null ⇒ WebView 真的去访问
     *     `appassets.androidplatform.net` ⇒ 加载失败（空白错误页）；
     *   · 页面里没有 runtime.js ⇒ `window.__rikkaPanelMount` 不存在
     *     ⇒ HTML 被暂存进 `__rikkaPanelPendingHtml` 后**永远挂不上**；
     *   · 面板于是停在 `MessageHtmlBlock.minHeightDp = 48`
     *     ⇒ 用户看到的「**白色的条**」（同卡的「主角图不显示 / 可修改处点不动」是同一个原因）。
     *   · 「用久了就好」= 主运行时 WebView 起来之后 / 面板被 LazyColumn 销毁重建时，
     *     `appContext` 已经有值了。
     *
     * 同步赋值后，`ensureStarted()` 一返回资产拦截器就可用（`createWebView` 内重复赋值无害）。
     */
    fun ensureStarted(context: Context) {
        val appCtx = context.applicationContext
        appContext = appCtx
        logLastProcessExitInfo(appCtx)
        if (webView != null) return
        mainHandler.post {
            if (webView != null) return@post
            runCatching { createWebView(appCtx) }
                .onFailure { appendLog("error", "WebView 初始化失败: ${it.message}") }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(context: Context) {
        appContext = context
        webviewCreateAtMs = System.currentTimeMillis()
        _isBootReadyFlow.value = false
        stPromptTemplateLoaded = false
        val wv = WebView(context)
        // [P1-2] 离屏主运行时 WebView 永不需要输入焦点，禁止其抢夺软键盘焦点
        wv.isFocusable = false
        wv.isFocusableInTouchMode = false
        wv.settings.javaScriptEnabled = true
        wv.settings.domStorageEnabled = true
        wv.settings.allowFileAccess = false
        wv.settings.allowContentAccess = false
        wv.settings.mediaPlaybackRequiresUserGesture = false
        wv.settings.blockNetworkImage = false
        wv.settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        wv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? {
                return interceptAsset(request.url, request.requestHeaders)
            }

            override fun onPageFinished(view: WebView, url: String) {
                pageReady = true
                pageFinishedAtMs = System.currentTimeMillis()
                recordWebViewBootStage("host-runtime", "main", "dom_content_loaded", "url=$url (onPageFinished != runtime_ready)")
                appendLog("info", "运行时页面 DOM 就绪 (等待 ESM boot_complete): $url")
                flushPendingFloatingAttachment()
                fireEvent("app_ready", "{}")
                // 若是渲染器崩溃后的自愈重建，补发一次 active_conversation_changed 恢复当前会话脚本与 MVU
                val activeConv = activeConversationId
                if (_rendererGeneration.value > 0 && !activeConv.isNullOrBlank()) {
                    fireEvent(
                        "active_conversation_changed",
                        buildJsonObject { put("conversation_id", activeConv) }.toString(),
                    )
                }
            }

            override fun onRenderProcessGone(
                view: WebView,
                detail: android.webkit.RenderProcessGoneDetail?,
            ): Boolean {
                val didCrash = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    detail?.didCrash() == true
                } else false
                val priority = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    detail?.rendererPriorityAtExit() ?: -1
                } else -1
                val gen = bumpRendererGeneration()
                appendLog(
                    "error",
                    "[webview] renderer gone (host) didCrash=$didCrash priority=$priority gen=$gen -> rebuilding runtime WebView",
                )
                mainHandler.post {
                    if (webView === view) {
                        webView = null
                        pageReady = false
                        isMvuActive = false
                    }
                    runCatching {
                        view.stopLoading()
                        view.destroy()
                    }
                    val ctx = appContext
                    if (ctx != null && webView == null) {
                        runCatching { createWebView(ctx) }
                            .onFailure { appendLog("error", "[webview] host rebuild failed: ${it.message}") }
                    }
                }
                // 必须返回 true，阻止 Chromium 调 abort() 连带强杀整个 App 进程
                return true
            }
        }
        wv.webChromeClient = RikkaWebChromeClient(context, sourceTag = "host-runtime")
        wv.addJavascriptInterface(TavernJsBridge(), "RikkaBridge")
        webView = wv
        recordWebViewBootStage("host-runtime", "main", "webview_create", "created offscreen host WebView")
        flushPendingFloatingAttachment()
        recordWebViewBootStage("host-runtime", "main", "first_navigation", "url=${BASE_URL}index.html")
        wv.loadUrl("${BASE_URL}index.html")
    }

    /** 资产拦截：/st-runtime/... → assets/st-runtime/...（含 ES module MIME）；角色立绘/CG资产多级回退；CDN 请求 → 本地 vendor。 */
    internal fun interceptAsset(
        uri: Uri,
        requestHeaders: Map<String, String>? = null,
    ): WebResourceResponse? {
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme == "embeded" || scheme == "embedded" || scheme == "ccdefault") {
            val ctx = appContext ?: return notFound()
            val rawTarget = uri.toString()
                .removePrefix("embeded://")
                .removePrefix("embedded://")
                .removePrefix("ccdefault:")
            val resolved = resolveLocalCharacterAssetFile(ctx, rawTarget)
            return if (resolved != null) openFileResponse(resolved) ?: notFound() else notFound()
        }
        if (uri.host != HOST && uri.host != "st.rikka.local") {
            return interceptCdn(uri)
                ?: appContext?.let { TavernResourceRoute.intercept(it, uri, requestHeaders) }
        }
        val path = uri.path ?: return notFound()
        // 0) 第三方扩展资源（真实文件端点）：
        if (path.startsWith("/scripts/extensions/third-party/")) return openThirdPartyAsset(path)
        if (path.startsWith("/st-runtime/scripts/extensions/third-party/")) {
            return openThirdPartyAsset(path.removePrefix("/st-runtime"))
        }
        if (path.startsWith("/third-party/")) {
            return openThirdPartyAsset("/scripts/extensions$path")
        }
        // 0.15) [ST 1.19.0 / LittleWhiteBox / ST-iPhonie] 用户文件与图片存储端点：/user/files/* 与 /user/images/*
        if (path.startsWith("/user/files/") || path.startsWith("/user/images/")) {
            val ctx = appContext ?: return notFound()
            val subRel = path.removePrefix("/user/")
            val allowedRoot = runCatching { File(ctx.filesDir, "tavern-user").canonicalFile }.getOrNull()
            val targetFile = runCatching { File(File(ctx.filesDir, "tavern-user"), subRel).canonicalFile }.getOrNull()
            if (allowedRoot != null && targetFile != null &&
                targetFile.path.startsWith(allowedRoot.path + File.separator) &&
                targetFile.isFile
            ) {
                return openFileResponse(targetFile) ?: notFound()
            }
            resolveLocalCharacterAssetFile(ctx, subRel)?.let { return openFileResponse(it) ?: notFound() }
            return notFound()
        }
        // 0.2) 本地角色资产（.charx 解压资产、表情立绘、/characters/、/api/sprites/ 与 /charx_assets/lookup/）：
        if (path.startsWith("/charx_assets/") ||
            path.startsWith("/sprites/") ||
            path.startsWith("/characters/") ||
            path.startsWith("/api/sprites/")
        ) {
            val ctx = appContext ?: return notFound()
            val resolved = resolveLocalCharacterAssetFile(ctx, path)
            if (resolved != null) {
                return openFileResponse(resolved) ?: notFound()
            }
            return notFound()
        }
        // 0.3) [Req 3] ST `/thumbnail` 头像缩略图端点（`/thumbnail?type=avatar|persona&file=xxx.png`）
        if (path == "/thumbnail") {
            val ctx = appContext ?: return notFound()
            val typeParam = uri.getQueryParameter("type")?.trim()?.lowercase().orEmpty()
            val fileParam = uri.getQueryParameter("file")?.trim().orEmpty()
            if (typeParam == "persona") {
                if (fileParam.isNotEmpty()) {
                    val safeFile = fileParam.replace(Regex("[^a-zA-Z0-9._\\u4e00-\\u9fa5-]"), "_")
                    if (safeFile != "." && safeFile != "..") {
                        val baseDirs = listOf(
                            File(ctx.filesDir, "tavern-user/avatars"),
                            File(ctx.filesDir, "tavern-user/images/personas"),
                            File(ctx.filesDir, "tavern-user/files"),
                        )
                        val found = baseDirs.firstNotNullOfOrNull { dir ->
                            val candidate = File(dir, safeFile)
                            val dirCan = runCatching { dir.canonicalPath }.getOrNull() ?: return@firstNotNullOfOrNull null
                            val fileCan = runCatching { candidate.canonicalPath }.getOrNull() ?: return@firstNotNullOfOrNull null
                            if (candidate.isFile && fileCan.startsWith(dirCan + File.separator)) candidate else null
                        }
                        if (found != null) {
                            return openFileResponse(found) ?: notFound()
                        }
                    }
                }
                openAsset("icons/tavern.png")?.let { return it }
                return notFound()
            }
            if (fileParam.isNotEmpty()) {
                resolveLocalCharacterAssetFile(ctx, "characters/$fileParam")?.let {
                    return openFileResponse(it) ?: notFound()
                }
            }
            resolveActiveAssistantAvatarFile(ctx)?.let {
                return openFileResponse(it) ?: notFound()
            }
            openAsset("icons/tavern.png")?.let { return it }
            return notFound()
        }
        // 0.5) [v228 S1] ST `/version` 端点
        if (path == "/version") return versionResponse()
        // 1) ST 核心模块兼容层
        routeStCompat(path)?.let { return it }
        // 2) /npm/ 前缀 → st-runtime/vendor/npm/
        val assetPath = when {
            path.startsWith("/npm/") -> "st-runtime/vendor$path"
            else -> path.trimStart('/')
        }
        openAsset(assetPath)?.let { return it }
        // 3) 若 panel.html 内相对路径图片（如 <img src="织乃_zcw_2.png"> 或 <img src="sprites/xxx.webp">）
        //    解析到了 /st-runtime/<rel> 且非内置静态资源，则自动回退到角色立绘/charx_assets 查找！
        val ctx = appContext
        if (ctx != null) {
            val candidateRel = path.removePrefix("/st-runtime/").trimStart('/')
            if (candidateRel.isNotEmpty() && !candidateRel.endsWith(".js") && !candidateRel.endsWith(".html")) {
                resolveLocalCharacterAssetFile(ctx, candidateRel)?.let {
                    return openFileResponse(it) ?: notFound()
                }
            }
        }
        return notFound()
    }

    /**
     * 统一解析角色卡立绘 / CG / CharX 资产文件（供 WebView `interceptAsset` 与原生 `ZoomableAsyncImage` 共同调用）：
     * 1. 先检查 `filesDir/charx_assets`、`filesDir/sprites`、`filesDir/tavern-user` 下的精确路径；
     * 2. 若精确路径不存在（例如卡片正则写了 `.png` 但实际资源为 `.webp`/`.jpg`，或按 `asset.name` 如 `织乃_zcw_2` 引用），
     *    调用 [me.rerere.rikkahub.data.st.expressions.SpriteRepository.resolveAnySpriteOrAssetFile] 按文件名/stem 跨扩展名检索；
     * 3. 若磁盘上仍未找到（例如用户在旧版本已导入该角色卡，当时 `data.assets` 未落盘），
     *    直接检查当前活跃助手内存中的 `tavernData.assets` 并即时解码落盘后返回！
     */
    internal fun resolveLocalCharacterAssetFile(ctx: Context, rawPath: String): File? {
        val clean = runCatching { Uri.decode(rawPath) }.getOrDefault(rawPath)
            .substringBefore('?')
            .substringBefore('#')
            .replace('\\', '/')
            .removePrefix("embeded://")
            .removePrefix("embedded://")
            .removePrefix("ccdefault:")
            .trimStart('/')
        if (clean.isBlank()) return null

        val topDir = clean.substringBefore('/')
        if (topDir == "charx_assets" || topDir == "sprites") {
            val subAfterTop = clean.substringAfter('/', "")
            if (!subAfterTop.startsWith("lookup/")) {
                val allowedRoot = runCatching { File(ctx.filesDir, topDir).canonicalFile }.getOrNull()
                val exactFile = runCatching { File(ctx.filesDir, clean).canonicalFile }.getOrNull()
                if (allowedRoot != null && exactFile != null &&
                    exactFile.path.startsWith(allowedRoot.path + File.separator) &&
                    exactFile.isFile
                ) {
                    return exactFile
                }
            }
        }

        val explicitAssistantId = if (clean.startsWith("charx_assets/") && !clean.startsWith("charx_assets/lookup/")) {
            clean.removePrefix("charx_assets/").substringBefore('/').let { runCatching { kotlin.uuid.Uuid.parse(it) }.getOrNull() }
        } else null
        val queryTarget = when {
            clean.startsWith("charx_assets/lookup/") -> clean.removePrefix("charx_assets/lookup/")
            clean.startsWith("charx_assets/") -> clean.removePrefix("charx_assets/").substringAfter('/', clean.substringAfterLast('/'))
            clean.startsWith("sprites/") -> clean.removePrefix("sprites/").substringAfter('/', clean.substringAfterLast('/'))
            clean.startsWith("characters/") -> clean.removePrefix("characters/").substringAfter('/', clean.substringAfterLast('/'))
            clean.startsWith("api/sprites/") -> clean.removePrefix("api/sprites/").substringAfter('/', clean.substringAfterLast('/'))
            else -> clean
        }

        val activeAst = activeAssistant
        me.rerere.rikkahub.data.st.expressions.SpriteRepository.resolveAnySpriteOrAssetFile(
            context = ctx,
            assistantId = explicitAssistantId ?: activeAst?.id,
            rawNameOrPath = queryTarget,
        )?.let { return it }

        // 惰性从当前助手内存 tavernData.assets 解码落盘（兼容旧版本已导入未落盘的角色卡）
        if (activeAst != null) {
            val assets = activeAst.tavernData?.assets.orEmpty()
            if (assets.isNotEmpty()) {
                val targetBase = queryTarget.substringAfterLast('/')
                val targetStem = targetBase.substringBeforeLast('.').ifBlank { targetBase }
                val safeTargetStem = me.rerere.rikkahub.data.st.expressions.SpriteRepository.sanitizeAssetStem(targetStem)
                val matchedAsset = assets.firstOrNull { a ->
                    val aBase = a.name.substringAfterLast('/')
                    val aStem = aBase.substringBeforeLast('.').ifBlank { aBase }
                    val aSafe = me.rerere.rikkahub.data.st.expressions.SpriteRepository.sanitizeAssetStem(aStem)
                    a.name.equals(targetBase, ignoreCase = true) ||
                        aStem.equals(targetStem, ignoreCase = true) ||
                        aSafe.equals(safeTargetStem, ignoreCase = true)
                }
                if (matchedAsset != null) {
                    val decoded = me.rerere.rikkahub.data.st.expressions.SpriteRepository.decodeDataUri(matchedAsset.uri)
                    if (decoded != null) {
                        val ext = (decoded.second ?: matchedAsset.ext.ifBlank { "png" }).lowercase()
                        val outDir = me.rerere.rikkahub.data.st.expressions.SpriteRepository.charxAssetDir(ctx, activeAst.id)
                        val outFile = File(outDir, "${safeTargetStem.ifBlank { "sprite" }}.$ext")
                        runCatching { outFile.writeBytes(decoded.first) }
                        if (outFile.isFile) return outFile
                    }
                }
            }
        }
        // 4) 若请求为 /characters/<id>.png 或当前角色头像别名，回退解析当前助手的 Avatar.Image
        if (clean.startsWith("characters/") || queryTarget.endsWith(".png", ignoreCase = true)) {
            resolveActiveAssistantAvatarFile(ctx, explicitAssistantId ?: activeAst?.id)?.let { return it }
        }
        return null
    }

    internal fun resolveActiveAssistantAvatarFile(
        ctx: Context,
        targetAssistantId: kotlin.uuid.Uuid? = activeAssistant?.id,
    ): File? {
        val id = targetAssistantId ?: return null
        val aliasFile = File(ctx.filesDir, "charx_assets/$id/$id.png")
        if (aliasFile.isFile && aliasFile.length() > 0L) return aliasFile
        val ast = activeAssistant?.takeIf { it.id == id } ?: return null
        val avatarUrl = (ast.avatar as? me.rerere.rikkahub.data.model.Avatar.Image)?.url ?: return null
        me.rerere.rikkahub.ui.pages.assistant.detail.ensureAssistantAvatarAlias(ctx, id, avatarUrl)
        if (aliasFile.isFile && aliasFile.length() > 0L) return aliasFile
        val parsed = runCatching { Uri.parse(avatarUrl) }.getOrNull()
        val directFile = parsed?.path?.let { File(it) }?.takeIf { it.isFile }
        return directFile
    }

    /**
     * 供 Coil (`ZoomableAsyncImage`) 解析本地角色立绘/CG 资产或 `data:image/...` URI。
     */
    fun resolveLocalAssetForCoil(context: Context, rawUrlOrPath: String): Any? {
        val m = rawUrlOrPath.trim()
        if (m.isEmpty()) return null
        if (m.startsWith("embeded://", ignoreCase = true) ||
            m.startsWith("embedded://", ignoreCase = true) ||
            m.startsWith("ccdefault:", ignoreCase = true)
        ) {
            return resolveLocalCharacterAssetFile(context, m)
        }
        val localPrefix = listOf(
            "https://appassets.androidplatform.net/",
            "https://st.rikka.local/",
            "http://appassets.androidplatform.net/",
            "http://st.rikka.local/",
        ).firstOrNull { m.startsWith(it, ignoreCase = true) }
        if (localPrefix != null) {
            val rel = m.substring(localPrefix.length)
            return resolveLocalCharacterAssetFile(context, rel)
        }
        if (m.startsWith("/charx_assets/") ||
            m.startsWith("/sprites/") ||
            m.startsWith("/characters/") ||
            m.startsWith("/api/sprites/") ||
            m.startsWith("/user/images/")
        ) {
            return resolveLocalCharacterAssetFile(context, m)
        }
        if (!m.contains("://") && !m.startsWith("data:", ignoreCase = true) && !m.startsWith("content:", ignoreCase = true) && !m.startsWith("file:", ignoreCase = true)) {
            resolveLocalCharacterAssetFile(context, m)?.let { return it }
        }
        return null
    }

    internal fun assetHeaders(assetPath: String, contentLength: Long? = null): Map<String, String> {
        val lower = assetPath.lowercase(Locale.ROOT)
        val cacheControl = when {
            lower.contains("/vendor/") || lower.contains("/katex/") || lower.contains("/mvu/") ||
                lower.endsWith(".woff2") || lower.endsWith(".woff") || lower.endsWith(".ttf") ->
                "public, max-age=31536000, immutable"
            else ->
                "public, max-age=3600"
        }
        val headers = LinkedHashMap<String, String>(4)
        headers["Access-Control-Allow-Origin"] = "*"
        headers["Cache-Control"] = cacheControl
        if (contentLength != null && contentLength >= 0L) {
            headers["Content-Length"] = contentLength.toString()
        }
        return headers
    }

    /** 打开本地资产（命中返回 200 响应，未命中返回 null）。 */
    private fun openAsset(assetPath: String): WebResourceResponse? {
        val ctx = appContext ?: return null
        return try {
            if (assetPath.endsWith("index.html") && indexFirstByteAtMs == 0L) {
                indexFirstByteAtMs = System.currentTimeMillis()
            }
            val lowerPath = assetPath.lowercase()
            val skipFd = lowerPath.endsWith(".js") || lowerPath.endsWith(".mjs") ||
                lowerPath.endsWith(".css") || lowerPath.endsWith(".html") ||
                lowerPath.endsWith(".json") || lowerPath.endsWith(".svg") ||
                lowerPath.endsWith(".txt") || lowerPath.endsWith(".md")
            val length = if (skipFd) {
                null
            } else {
                runCatching { ctx.assets.openFd(assetPath).use { it.length } }.getOrNull()
            }
            val stream = ctx.assets.open(assetPath)
            WebResourceResponse(
                mimeOf(assetPath),
                null,
                200,
                "OK",
                assetHeaders(assetPath, length),
                stream,
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 第三方扩展文件伺服：/scripts/extensions/third-party/<folder>/<path> → 真实文件。
     * 路径安全规则对齐 TauriTavern（拒 `..` / 分隔符 / 控制字符；canonical 前缀双保险）。
     */
    private fun openThirdPartyAsset(path: String): WebResourceResponse? {
        val ctx = appContext ?: return notFound()
        val cleanPath = path.substringBefore('#').substringBefore('?')
        val rest = cleanPath.removePrefix("/scripts/extensions/third-party/")
        val segs = rest.split('/').filter { it.isNotEmpty() }
        if (segs.size < 2) return notFound()
        val folder = segs.first()
        if (!isSafeExtensionSegment(folder)) return notFound()
        val rel = segs.drop(1).joinToString("/")
        val file = resolveExtensionFile(extensionsBaseDir(ctx), folder, rel) ?: return notFound()
        return openFileResponse(file) ?: notFound()
    }

    /** 打开文件系统文件（命中返回 200 响应，未命中返回 null）。 */
    private fun openFileResponse(file: File): WebResourceResponse? {
        return try {
            val len = file.length().takeIf { it >= 0L }
            val stream = FileInputStream(file)
            WebResourceResponse(
                mimeOf(file.name),
                null,
                200,
                "OK",
                assetHeaders(file.name, len),
                stream,
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * ST 核心模块兼容 shim 路由（返回 null 表示该路径不属于兼容层，放行后续资产链路）。
     *
     * ## 为什么需要「层级归一化」和「lib 归一化」
     *
     * 第三方插件在 ST 里位于 `public/scripts/extensions/third-party/<folder>/`，
     * 它们用相对路径导入 ST 核心模块。但**入口可能位于子目录**
     * （例如 `dist/index.js`），相对路径的基准随之加深，于是同一个
     * `../../../script.js` 在两种入口下会归一化成不同 URL：
     *
     * | 插件入口 | `../../../script.js` 归一化结果 | ST 真实位置 |
     * |---|---|---|
     * | `index.js` | `/scripts/script.js` | `/script.js`（public 根） |
     * | `dist/index.js` | `/script.js` | `/script.js` |
     *
     * 同理 `../../../lib/yaml.esm.js` 会变成 `/scripts/lib/yaml.esm.js`，
     * 而 ST 的真实位置是 `public/lib/yaml.esm.js`。
     *
     * 用真实插件实测（dev-scripts/plugin_compat_lab.mjs，38 个社区插件）：
     * 不做归一化时有 7 个插件因 `lib.js` / `script.js` 落到 `/scripts/` 下而整模块加载失败。
     * 归一化后这 7 个全部通过。
     */
    private fun routeStCompat(path: String): WebResourceResponse? {
        val shimPath = resolveStCompatShimPath(path) ?: return null
        return openAsset(shimPath) ?: run {
            appendLog("error", "[compat] 缺少 st-compat shim: $path → $shimPath（第三方扩展会整模块加载失败）")
            notFound()
        }
    }

    /**
     * ST 模块 URL → assets 内 shim 路径的**纯映射**（无 Android 依赖，可单测）。
     *
     * 返回 null 表示该路径不属于兼容层，应放行给后续资产链路。
     *
     * 之所以把「层级归一化」做成独立纯函数：真实插件上溯层数取决于入口深度，
     * 同一个 ST 模块会出现多种 URL 形态。这段规则是本轮修复的核心，
     * 必须有单元测试锁住（见 StCompatRouteTest）。
     */
    internal fun resolveStCompatShimPath(path: String): String? =
        resolveStCompatShimPathPure(path) { rel -> stCompatAssetExists(rel) }

    /** 查询 st-compat 目录下是否存在某个相对模块（只用于层级归一化判定）。 */
    private fun stCompatAssetExists(rel: String): Boolean {
        val ctx = appContext ?: return false
        return runCatching {
            ctx.assets.open("st-runtime/st-compat/$rel").use { }
            true
        }.getOrDefault(false)
    }

    /** 兼容层路径形态校验：`xxx.js` 或 `a/b.js`（段字符白名单，防目录穿越）。 */
    private fun isPlausibleStModulePath(rel: String): Boolean {
        if (!rel.endsWith(".js")) return false
        val segs = rel.split('/')
        if (segs.isEmpty()) return false
        return segs.all { seg ->
            seg.isNotEmpty() && seg != "." && seg != ".." && seg.none { c ->
                !(c.isLetterOrDigit() || c == '_' || c == '-' || c == '.')
            }
        }
    }

    /**
     * jsDelivr CDN 本地化（卡脚本里的裸 `import 'https://cdn.jsdelivr.net/...'`）：
     * - /gh/<user>/<repo>@<ver>/<path> → vendor/gh/...
     * - /npm/<pkg>@<ver>/<path>        → vendor/npm/...（未命中时尝试去版本回退）
     * 未命中本地资产时返回 null 放行真实网络（在线可用，离线降级为加载失败）。
     */
    private fun interceptCdn(uri: Uri): WebResourceResponse? {
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        val path = uri.path.orEmpty()
        val lowerPath = path.lowercase(Locale.ROOT)

        // 0) 拦截 st-memory-enhancement 版本检查等外网阻塞探针，0ms 离线返回
        if (host == "api.muyoo.com.cn") {
            return WebResourceResponse(
                "application/json",
                "utf-8",
                200,
                "OK",
                mapOf("Access-Control-Allow-Origin" to "*"),
                "{\"success\":true,\"isLatest\":true}".byteInputStream(Charsets.UTF_8),
            )
        }

        // 1) 拦截无 VPN 下导致 WebView 卡死 15~30s 的 Google Fonts / FontAwesome 等外网字体与样式表
        if (host in OFFLINE_FONT_AND_STYLE_HOSTS) {
            return emptyOfflineStyleOrFontResponse(lowerPath)
        }

        // 2) CDN 本地化优先匹配 vendor/
        if (host in CDN_HOSTS) {
            if (path.isNotEmpty()) {
                openAsset("st-runtime/vendor$path")?.let { return it }
                deversionNpm(path)?.let { de ->
                    openAsset("st-runtime/vendor$de")?.let { return it }
                }
                // 针对 cdnjs / bootcdn / unpkg / jsdelivr 常见库文件名映射到内置 vendor/lib/
                val fileName = lowerPath.substringAfterLast('/')
                when {
                    fileName.startsWith("jquery") && fileName.endsWith(".js") ->
                        openAsset("st-runtime/vendor/lib/jquery-3.5.1.min.js")?.let { return it }
                    fileName.startsWith("lodash") && fileName.endsWith(".js") ->
                        openAsset("st-runtime/vendor/lib/lodash.min.js")?.let { return it }
                    fileName.startsWith("toastr") && fileName.endsWith(".js") ->
                        openAsset("st-runtime/vendor/lib/toastr.min.js")?.let { return it }
                    fileName.startsWith("select2") && fileName.endsWith(".js") ->
                        openAsset("st-runtime/vendor/lib/select2.min.js")?.let { return it }
                    fileName.startsWith("select2") && fileName.endsWith(".css") ->
                        openAsset("st-runtime/vendor/lib/select2.min.css")?.let { return it }
                    fileName.startsWith("katex") && fileName.endsWith(".js") ->
                        openAsset("st-runtime/vendor/katex/katex.min.js")?.let { return it }
                    fileName.startsWith("katex") && fileName.endsWith(".css") ->
                        openAsset("st-runtime/vendor/katex/katex.min.css")?.let { return it }
                    (fileName.contains("font-awesome") || fileName.contains("fontawesome") || fileName.endsWith(".css") || fileName.endsWith(".woff2") || fileName.endsWith(".woff") || fileName.endsWith(".ttf")) ->
                        return emptyOfflineStyleOrFontResponse(lowerPath)
                }
            }
        }
        return null
    }

    private fun emptyOfflineStyleOrFontResponse(lowerPath: String): WebResourceResponse {
        val isFont = lowerPath.endsWith(".woff2") || lowerPath.endsWith(".woff") || lowerPath.endsWith(".ttf") || lowerPath.endsWith(".otf")
        val mime = if (isFont) "font/woff2" else "text/css"
        val bytes = if (isFont) ByteArray(0) else "/* offline css shim */".toByteArray(Charsets.UTF_8)
        return WebResourceResponse(
            mime,
            "utf-8",
            200,
            "OK",
            mapOf(
                "Access-Control-Allow-Origin" to "*",
                "Cache-Control" to "max-age=86400",
            ),
            bytes.inputStream(),
        )
    }

    /** /npm/name@1.2.3/rest → /npm/name/rest（兼容 scoped 包名 @scope/name@1.2.3）。 */
    private fun deversionNpm(path: String): String? {
        if (!path.startsWith("/npm/")) return null
        val m = Regex("^/npm/((?:@[^/]+/)?[^/@]+)@[^/]+(.*)$").find(path) ?: return null
        return "/npm/${m.groupValues[1]}${m.groupValues[2]}"
    }

    private fun notFound(): WebResourceResponse =
        WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), null)

    /**
     * [v228 S1] ST `/version` 响应体（canonical 形状，对齐 ST `src/util.js:164-165` + `src/server-main.js:272-275`）。
     *
     * JSR 只读 `pkgVersion`；TauriTavern 读 `tauriVersion || pkgVersion` → 给全 canonical 字段更稳。
     * 判据（为什么是 1.13.5，而不是 1.15.0/1.16.0）：`notes/recon-version-gate-20261008.md` §4 ——
     *   · 1.13.5 打开 G1/G2/G3（swipe 清理 / macro 走 GENERATE_AFTER_DATA / preset 删除重命名同步）；
     *   · 1.15.0 会把生成参数构造切到宿主**桩**实现（payload 缩水）+ 缺 MacroRegistry 模块（宏文档 404）；
     *   · 1.16.0 仅 TauriTavern 有意义（rikkaST 无 `__TAURITAVERN__`，零收益）。
     * ⚠️ 与 JS 侧 runtime.js 的 `TAVERN_ST_COMPAT_VERSION` 必须逐字一致（回归测试会比对）。
     */
    private fun versionResponse(): WebResourceResponse {
        val body = org.json.JSONObject().apply {
            put("agent", "SillyTavern:$TAVERN_ST_COMPAT_VERSION:rikkaST")
            put("pkgVersion", TAVERN_ST_COMPAT_VERSION)
            put("gitRevision", org.json.JSONObject.NULL)
            put("gitBranch", org.json.JSONObject.NULL)
            put("commitDate", org.json.JSONObject.NULL)
            put("isLatest", true)
        }.toString()
        return WebResourceResponse(
            "application/json",
            "utf-8",
            200,
            "OK",
            mapOf(
                "Access-Control-Allow-Origin" to "*",
                "Cache-Control" to "no-cache",
            ),
            body.byteInputStream(Charsets.UTF_8),
        )
    }

    internal fun mimeOf(path: String): String {
        val clean = path.substringBefore('?').substringBefore('#').trim().lowercase(Locale.ROOT)
        return when {
            clean.endsWith(".html") || clean.endsWith(".htm") -> "text/html"
            clean.endsWith(".js") || clean.endsWith(".mjs") || clean.endsWith("+esm") -> "application/javascript"
            clean.endsWith(".css") -> "text/css"
            clean.endsWith(".json") || clean.endsWith(".map") -> "application/json"
            clean.endsWith(".wasm") -> "application/wasm"
            clean.endsWith(".png") -> "image/png"
            clean.endsWith(".jpg") || clean.endsWith(".jpeg") -> "image/jpeg"
            clean.endsWith(".webp") -> "image/webp"
            clean.endsWith(".gif") -> "image/gif"
            clean.endsWith(".svg") -> "image/svg+xml"
            clean.endsWith(".avif") -> "image/avif"
            clean.endsWith(".bmp") -> "image/bmp"
            clean.endsWith(".ico") -> "image/x-icon"
            clean.endsWith(".woff2") -> "font/woff2"
            clean.endsWith(".woff") -> "font/woff"
            clean.endsWith(".ttf") -> "font/ttf"
            clean.endsWith(".otf") -> "font/otf"
            clean.endsWith(".mp3") -> "audio/mpeg"
            clean.endsWith(".wav") -> "audio/wav"
            clean.endsWith(".ogg") -> "audio/ogg"
            clean.endsWith(".mp4") -> "video/mp4"
            clean.endsWith(".webm") -> "video/webm"
            clean.endsWith(".xml") -> "application/xml"
            clean.endsWith(".txt") -> "text/plain"
            else -> "application/octet-stream"
        }
    }

    /**
     * [v228 S1] `/version` 上报的 ST 兼容版本号（**能力闸门口径，不是 rikkaST 自身版本**）。
     * 改动它 = 一次性切换所有下游扩展的能力分支，必须同步改 `assets/st-runtime/runtime.js` 的
     * `TAVERN_ST_COMPAT_VERSION`，并更新 `notes/recon-version-gate-20261008.md` §4 的判据。
     */
    const val TAVERN_ST_COMPAT_VERSION = "1.19.0"

    /**
     * [v247 B 组] 空人设骨架。
     *
     * JSR `toPersona()`（`src/function/persona.ts:108-140`）做
     * `{ ...getDefaultDescriptor(), ...power_user.persona_descriptions[avatar_id] }`，
     * 缺 `persona_descriptions` 会直接 `Cannot convert undefined or null to object`。
     * 所以「没有人设」也必须返回完整骨架，不能返回 `{}`。
     */
    private const val EMPTY_PERSONAS_JSON =
        """{"personas":{},"persona_descriptions":{},"default_persona":null,"user_avatar":"","user_name":""}"""

    // ==================== 执行 / 事件 ====================

    fun eval(script: String, callback: ((String) -> Unit)? = null) {
        mainHandler.post {
            val wv = webView ?: return@post
            if (callback != null) {
                wv.evaluateJavascript(script) { value -> callback(value ?: "null") }
            } else {
                wv.evaluateJavascript(script, null)
            }
        }
    }

    /**
     * [v222] 会话级宿主事件出口：给够不到 `ChatService.fireTavernEvent`（private）的调用点复用，
     * 语义完全一致 —— **焦点会话守卫 + developerMode 写前同步**（懒同步，保证非本 helper 发的事件也写 [event] 日志）。
     *
     * @param conversationId null = 不做守卫（如 app 级事件）
     * @param developerMode 非 null 时先同步到 [setDeveloperMode]，决定是否写日志
     */
    fun fireConversationEvent(
        conversationId: String?,
        name: String,
        payloadJson: String = "{}",
        developerMode: Boolean? = null,
    ) {
        if (developerMode != null) setDeveloperMode(developerMode)
        val active = activeConversationId
        if (conversationId != null && active != null && conversationId != active) return
        fireEvent(name, payloadJson)
    }

    /** Kotlin → JS 事件。 */
    fun fireEvent(name: String, payloadJson: String = "{}", onResult: ((String) -> Unit)? = null) {
        if (developerMode) appendLog("debug", "[event] $name $payloadJson")
        val safePayload = JSONObject.quote(payloadJson.ifBlank { "{}" })
        val script = "window.__rikkaEmit && window.__rikkaEmit(${JSONObject.quote(name)}, (function(p){try{return JSON.parse(p);}catch(_e){return {};}})($safePayload));"
        if (onResult != null) eval(script, onResult) else eval(script)
    }

    private val vectorReqIdRegex = Regex("^[a-zA-Z0-9._-]{1,64}$")

    internal fun isValidVectorReqId(reqId: String?): Boolean =
        reqId != null && vectorReqIdRegex.matches(reqId)

    internal fun escapeJsJsonLiteral(raw: String): String =
        JSONObject.quote(raw)
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")

    internal fun buildVectorCallbackScript(reqId: String, resultJson: String): String {
        val safeReqId = escapeJsJsonLiteral(reqId)
        val safeResult = escapeJsJsonLiteral(resultJson)
        return "window.__rikkaVectorCallback && window.__rikkaVectorCallback($safeReqId, $safeResult);"
    }

    private fun vectorErrorJson(message: String): String =
        kotlinx.serialization.json.buildJsonObject {
            put("ok", kotlinx.serialization.json.JsonPrimitive(false))
            put("error", kotlinx.serialization.json.JsonPrimitive(message))
        }.toString()

    internal fun dispatchVectorOpAsync(
        reqId: String?,
        op: String?,
        payloadJson: String?,
        timeoutMs: Long = 60_000L,
        executor: suspend (String, String) -> String = { o, p -> TavernVectorStore.execute(o, p) },
        sink: (String) -> Unit = { script -> eval(script) },
    ): Boolean {
        if (reqId == null || !isValidVectorReqId(reqId)) {
            appendLog("warn", "[vector] rejected invalid reqId")
            return false
        }
        val safeOp = op ?: ""
        val safePayload = payloadJson ?: "{}"
        val opScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        opScope.launch {
            try {
                val out = withTimeoutOrNull(timeoutMs) {
                    runCatching { executor(safeOp, safePayload) }.getOrElse { e ->
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        appendLog("warn", "[vector] $safeOp failed: ${e.message}")
                        vectorErrorJson(e.message ?: "vector op failed")
                    }
                } ?: run {
                    appendLog("warn", "[vector] $safeOp async timeout")
                    vectorErrorJson("vector op timeout")
                }
                sink(buildVectorCallbackScript(reqId, out))
            } finally {
                opScope.cancel()
            }
        }
        return true
    }

    /** 在运行时（WebView）中执行一段 JS 脚本（/js 命令）。结果经 emitEvent("js_result") 异步回传。 */
    fun runScript(code: String) {
        eval("window.__rikkaRunScript && window.__rikkaRunScript(${JSONObject.quote(code)});")
    }

    /** 手动重载 MVU（v182 C2：错误 toast / 命令入口调用），复用 JS 侧 __rikkaMvuReload。 */
    fun reloadMvu() {
        eval("window.__rikkaMvuReload && window.__rikkaMvuReload();")
    }

    /** 脚本按钮点击派发（UI → JS）：经 __rikkaButtonHub.fire 触发脚本侧按钮事件。 */
    fun fireScriptButton(button: TavernScriptButton) {
        val sid = JSONObject.quote(button.scriptId)
        val name = JSONObject.quote(button.name)
        broadcast("window.__rikkaButtonHub && window.__rikkaButtonHub.fire && window.__rikkaButtonHub.fire($sid, $name);")
    }

    /**
     * EJS 批量渲染（发送前，ST-Prompt-Template 语义）：
     * 挂起等待运行时 JS 回调（RikkaBridge.onEjsResult）；超时/未就绪返回 null（调用方保留原文）。
     */
    /**
     * [v234 S2] 函数宏批量执行（Kotlin → JS）：requestsJson = [{id, name, nonce}, ...]，
     * JS 侧调 MacrosParser 函数宏并经 onMacrosResult 回传 [{id, value}, ...]；超时/未就绪返回 null。
     */
    suspend fun runMacrosBatch(requestsJson: String, timeoutMs: Long = 10_000): List<Pair<Int, String>>? {
        if (isInJavaBridgeCall()) return null
        val wv = webView ?: return null
        val seq = macrosSeqCounter.incrementAndGet()
        val deferred = CompletableDeferred<String>()
        pendingMacros[seq] = deferred
        mainHandler.post {
            wv.evaluateJavascript(
                "window.__rikkaEvalMacrosBatch && window.__rikkaEvalMacrosBatch($seq, ${JSONObject.quote(requestsJson)});",
                null,
            )
        }
        return try {
            val raw = withTimeoutOrNull(timeoutMs) { deferred.await() }
            if (raw == null) {
                appendLog("warn", "[macros] batch timeout after ${timeoutMs}ms")
                null
            } else {
                runCatching {
                    val arr = org.json.JSONArray(raw)
                    (0 until arr.length()).map { i ->
                        val o = arr.optJSONObject(i) ?: org.json.JSONObject()
                        Pair(o.optInt("id", -1), o.optString("value", ""))
                    }
                }.getOrElse { e ->
                    appendLog("error", "[macros] decode failed: ${e.message}")
                    null
                }
            }
        } finally {
            pendingMacros.remove(seq)
        }
    }

    suspend fun renderEjsBatch(texts: List<String>, timeoutMs: Long = 10_000): List<String>? {
        if (texts.isEmpty()) return texts
        if (isInJavaBridgeCall()) return null
        val wv = webView ?: return null
        val seq = ejsSeqCounter.incrementAndGet()
        val textsArray = org.json.JSONArray()
        texts.forEach { textsArray.put(it) }
        val deferred = CompletableDeferred<String>()
        pendingEjs[seq] = deferred
        mainHandler.post {
            wv.evaluateJavascript(
                "window.__rikkaEvalEjsBatch && window.__rikkaEvalEjsBatch($seq, ${JSONObject.quote(textsArray.toString())});",
                null,
            )
        }
        return try {
            val raw = withTimeoutOrNull(timeoutMs) { deferred.await() }
            if (raw == null) {
                appendLog("warn", "[ejs] render timeout after ${timeoutMs}ms")
                null
            } else {
                runCatching { json.decodeFromString<List<String>>(raw) }.getOrElse { e ->
                    appendLog("error", "[ejs] decode failed: ${e.message}")
                    null
                }
            }
        } finally {
            pendingEjs.remove(seq)
        }
    }

    /**
     * [v211] 生成前钩子（ST CHAT_COMPLETION_SETTINGS_READY 语义）：
     * 把最终 messages 交给运行时 WebView，让扩展（ST-PT 的 EJS 模板 / MVU 的 <UpdateVariable> 剥离）
     * 就地改写，返回改写后的 JSON 数组；超时 / WebView 未就绪 / 无监听器返回 null（调用方保留原文，零开销直通）。
     *
     * JS 侧契约：window.__rikkaRunGenerationHooks(seq, messagesJson) -> JSON 字符串 | null
     * 回调：RikkaBridge.onGenerationHooksResult(seq, json)
     */
    suspend fun runGenerationHooks(messagesJson: String, timeoutMs: Long = 15_000): String? {
        if (isInJavaBridgeCall()) return null
        val wv = webView ?: return null
        if (!pageReady) return null
        val seq = genHookSeqCounter.incrementAndGet()
        val deferred = CompletableDeferred<String>()
        pendingGenHooks[seq] = deferred
        val seqArg = seq.toString()
        val jsonArg = JSONObject.quote(messagesJson)
        mainHandler.post {
            // [P0 修复] 双保险：JS 侧 async 函数内部已保证任何分支都回调 settle()（见 runtime.js），
            // 这里再兜住「函数不存在 / 同步抛异常 / 返回 rejected Promise」三种失效模式。
            // 旧实现只写 `window.__rikkaRunGenerationHooks && ...`：函数缺失时静默什么都不做，
            // 宿主必然空等满 15 秒超时，表现为「点发送后转圈、上游收不到请求」。
            runCatching {
                wv.evaluateJavascript(
                    "(function(){" +
                        "var done=function(v){try{if(window.RikkaBridge&&window.RikkaBridge.onGenerationHooksResult)" +
                        "window.RikkaBridge.onGenerationHooksResult($seqArg,v);}catch(e){}};" +
                        "try{" +
                        "if(typeof window.__rikkaRunGenerationHooks!=='function'){done('null');return;}" +
                        "var r=window.__rikkaRunGenerationHooks($seqArg,$jsonArg);" +
                        "if(r&&typeof r.then==='function'){r.catch(function(e){done('null');});}" +
                        "}catch(e){done('null');}" +
                        "})()",
                    null,
                )
            }.onFailure {
                pendingGenHooks.remove(seq)?.complete("null")
            }
        }
        return try {
            val raw = withTimeoutOrNull(timeoutMs) { deferred.await() }
            if (raw == null) {
                appendLog("warn", "[gen-hooks] timeout after ${timeoutMs}ms (seq=$seq)")
                null
            } else {
                runCatching { json.parseToJsonElement(raw).jsonPrimitive.content }
                    .getOrNull()
                    ?.takeIf { it != "null" && it.isNotBlank() }
            }
        } finally {
            pendingGenHooks.remove(seq)
        }
    }

    /**
     * 在主 WebView 运行时内执行 `SPreset.FinalRequestProcessing`，让预设脚本完整访问
     * `window.SillyTavern.getContext()`、`localStorage`、`window.top.CatGodOracle`、
     * `TavernHelper` 与 `EjsTemplate`（与 SillyTavern 浏览器环境完全一致）。
     * WebView 未就绪或超时时返回 null，由调用方安全回退至 QuickJS 并记录日志。
     */
    suspend fun runSpresetFinalRequestProcessing(
        script: String,
        requestJson: String,
        timeoutMs: Long = 12_000L,
    ): String? {
        if (isInJavaBridgeCall()) return null
        val wv = webView ?: return null
        if (!pageReady) return null
        val seq = spresetFrpSeqCounter.incrementAndGet()
        val deferred = CompletableDeferred<String>()
        pendingSpresetFrp[seq] = deferred
        val seqArg = seq.toString()
        val scriptArg = JSONObject.quote(script)
        val reqArg = JSONObject.quote(requestJson)
        mainHandler.post {
            runCatching {
                wv.evaluateJavascript(
                    "(function(){" +
                        "var done=function(v){try{if(window.RikkaBridge&&window.RikkaBridge.onSpresetFinalRequestResult)" +
                        "window.RikkaBridge.onSpresetFinalRequestResult($seqArg,v);}catch(e){}};" +
                        "try{" +
                        "if(typeof window.__rikkaRunSpresetFinalRequest!=='function'){done('null');return;}" +
                        "var r=window.__rikkaRunSpresetFinalRequest($seqArg,$scriptArg,$reqArg);" +
                        "if(r&&typeof r.then==='function'){r.catch(function(e){done(JSON.stringify({__rikkaError:String(e&&e.message||e)}));});}" +
                        "}catch(e){done(JSON.stringify({__rikkaError:String(e&&e.message||e)}));}" +
                        "})()",
                    null,
                )
            }.onFailure {
                pendingSpresetFrp.remove(seq)?.complete("null")
            }
        }
        return try {
            val raw = withTimeoutOrNull(timeoutMs) { deferred.await() }
            if (raw == null) {
                appendLog("warn", "[spreset-frp] WebView timeout after ${timeoutMs}ms (seq=$seq)")
                null
            } else {
                raw.takeIf { it != "null" && it.isNotBlank() }
            }
        } finally {
            pendingSpresetFrp.remove(seq)
        }
    }

    /** 查询 MVU 状态（JSON 文本回调）。 */
    fun queryMvuStatus(callback: (String) -> Unit) {
        eval("window.__rikkaMvuStatus ? JSON.stringify(window.__rikkaMvuStatus()) : '{}'") { raw ->
            val text = runCatching { json.parseToJsonElement(raw).jsonPrimitive.content }.getOrDefault(raw)
            callback(text)
        }
    }

    fun setActiveConversation(conversationId: String?) {
        val previous = activeConversationId
        activeConversationId = conversationId
        if (previous != null && previous != conversationId) {
            runCatching {
                me.rerere.rikkahub.ui.components.message.TavernPanelLoadScheduler.resetForTest()
                me.rerere.rikkahub.ui.components.message.ActivePanelWebViewPool.clearAll()
                me.rerere.rikkahub.ui.components.message.DetachedPanelWebViewCache.clearAll()
            }
        }
        fireEvent(
            "active_conversation_changed",
            buildJsonObject { put("conversation_id", conversationId ?: "") }.toString(),
        )
    }

    /**
     * [v250] 强制重装角色卡/全局/预设脚本（脚本启停变化后调用）。
     *
     * 为什么必须 force：runtime 侧 `loadTavernScripts(force)` 用「脚本 id:name 签名」判重，
     * 单纯切换 enabled 不改变签名 → 不 force 时会直接跳过，停用的脚本 iframe 仍在跑、
     * 新启用的脚本不会挂载。用户看到的就是「开关点了没反应」。
     */
    fun reloadTavernScripts() {
        broadcast("window.__rikkaReloadTavernScripts && window.__rikkaReloadTavernScripts();")
    }

    @Volatile
    private var cachedAllThirdPartyExtJson: String? = null
    @Volatile
    private var cachedAllThirdPartyExtAtMs: Long = 0L

    /** 重新扫描并通知主运行时与辅助 WebView 重载第三方扩展。 */
    fun reloadThirdPartyExtensions() {
        stPromptTemplateLoaded = false
        cachedAllThirdPartyExtJson = null
        cachedAllThirdPartyExtAtMs = 0L
        broadcast("window.__rikkaReloadThirdPartyExtensions && window.__rikkaReloadThirdPartyExtensions();")
        fireEvent(EVENT_SETTINGS_UPDATED, "{}")
    }

    // ==================== [v214] JS 写回桥（世界书 / 面板表单发送） ====================

    /** [v214] JS `RikkaBridge.updateLorebookEntries`：整本书条目 disable 补丁 → 宿主持久化。 */
    fun dispatchLorebookCreate(bookName: String, entriesJson: String, replaceIfExists: Boolean): Boolean {
        val creator = lorebookCreator ?: run {
            appendLog("warn", "[lorebook] createOrReplaceLorebook: creator not wired (name='$bookName')")
            return false
        }
        val ok = runCatching { creator(bookName, entriesJson, replaceIfExists) }.getOrDefault(false)
        appendLog("info", "[lorebook] createOrReplaceLorebook name='$bookName' replace=$replaceIfExists ok=$ok")
        return ok
    }

    fun dispatchLorebookDelete(bookName: String): Boolean {
        val deleter = lorebookDeleter ?: run {
            appendLog("warn", "[lorebook] deleteLorebook: deleter not wired (name='$bookName')")
            return false
        }
        val ok = runCatching { deleter(bookName) }.getOrDefault(false)
        appendLog("info", "[lorebook] deleteLorebook name='$bookName' ok=$ok")
        return ok
    }

    fun dispatchLorebookRebind(scope: String, namesJson: String): Boolean {
        val rebinder = lorebookRebinder ?: run {
            appendLog("warn", "[lorebook] rebindLorebooks: rebinder not wired (scope='$scope')")
            return false
        }
        val ok = runCatching { rebinder(scope, namesJson) }.getOrDefault(false)
        appendLog("info", "[lorebook] rebindLorebooks scope='$scope' names=$namesJson ok=$ok")
        return ok
    }

    /**
     * 调用 WebView `window.__rikkaExecuteJsSlashCommand` 执行通过 `SlashCommandParser.addCommandObject` 注册的 JS 扩展斜杠命令。
     * @return 若 JS 侧已注册该命令则返回执行结果字符串；若未注册或 WebView 未就绪则返回 `null`。
     */
    suspend fun executeJsSlashCommand(
        name: String,
        namedArgs: Map<String, String>,
        unnamedArgs: String,
        pipe: String = "",
        timeoutMs: Long = 5_000L,
    ): String? {
        if (isInJavaBridgeCall()) return null
        if (name.trim().lowercase() !in jsSlashCommandNames) return null
        val wv = webView ?: return null
        if (!pageReady) return null
        val seq = slashSeqCounter.incrementAndGet()
        val deferred = CompletableDeferred<String>()
        pendingSlash[seq] = deferred
        val namedObj = JSONObject()
        namedArgs.forEach { (k, v) -> namedObj.put(k, v) }
        val namedJsonQuoted = JSONObject.quote(namedObj.toString())
        val nameQuoted = JSONObject.quote(name)
        val unnamedQuoted = JSONObject.quote(unnamedArgs)
        val pipeQuoted = JSONObject.quote(pipe)
        mainHandler.post {
            runCatching {
                wv.evaluateJavascript(
                    "if (window.__rikkaExecuteJsSlashCommand) { window.__rikkaExecuteJsSlashCommand($nameQuoted, $namedJsonQuoted, $unnamedQuoted, $pipeQuoted, $seq); } else if (window.RikkaBridge && window.RikkaBridge.onSlashResult) { window.RikkaBridge.onSlashResult($seq, '{\"found\":false}'); }",
                    null,
                )
            }.onFailure {
                pendingSlash.remove(seq)?.complete("{\"found\":false}")
            }
        }
        return try {
            val raw = withTimeoutOrNull(timeoutMs) { deferred.await() } ?: return null
            val obj = JSONObject(raw)
            if (obj.optBoolean("found", false)) {
                obj.optString("value", "")
            } else {
                null
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            pendingSlash.remove(seq)
        }
    }

    /**
     * 调用 WebView `window.__rikkaInvokeJsFunctionTool` 执行通过 `registerFunctionTool` 注册的 JS 扩展函数工具。
     */
    suspend fun executeJsFunctionTool(
        name: String,
        argsJson: String,
        timeoutMs: Long = 15_000L,
    ): String? {
        if (isInJavaBridgeCall()) return null
        if (!hasJsFunctionTool(name)) return null
        val wv = webView ?: return null
        if (!pageReady) return null
        val seq = functionToolSeqCounter.incrementAndGet()
        val deferred = CompletableDeferred<String>()
        pendingFunctionTools[seq] = deferred
        val nameQuoted = JSONObject.quote(name)
        val argsQuoted = JSONObject.quote(argsJson.ifBlank { "{}" })
        mainHandler.post {
            runCatching {
                wv.evaluateJavascript(
                    "if (window.__rikkaInvokeJsFunctionTool) { window.__rikkaInvokeJsFunctionTool($nameQuoted, $argsQuoted, $seq); } else if (window.RikkaBridge && window.RikkaBridge.onFunctionToolResult) { window.RikkaBridge.onFunctionToolResult($seq, '{\"ok\":false,\"error\":\"bridge missing\"}'); }",
                    null,
                )
            }.onFailure {
                pendingFunctionTools.remove(seq)?.complete("{\"ok\":false,\"error\":\"eval failed\"}")
            }
        }
        return try {
            val raw = withTimeoutOrNull(timeoutMs) { deferred.await() } ?: return null
            val obj = JSONObject(raw)
            if (obj.optBoolean("ok", false)) {
                obj.optString("value", "")
            } else {
                "Error: ${obj.optString("error", "tool execution failed")}"
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            pendingFunctionTools.remove(seq)
        }
    }

    fun dispatchLorebookUpdate(bookName: String, entriesJson: String): Boolean {
        val updater = lorebookUpdater ?: run {
            appendLog("warn", "[lorebook] updateLorebookEntries: updater not wired (name='$bookName')")
            return false
        }
        val ok = runCatching { updater(bookName, entriesJson) }.getOrDefault(false)
        appendLog("info", "[lorebook] updateLorebookEntries name='$bookName' patches=${countLorebookPatches(entriesJson)} ok=$ok")
        return ok
    }

    /** 统计世界书补丁条目数（[{uid,disable},...]）。 */
    private fun countLorebookPatches(json: String): Int =
        if (json.isBlank()) 0 else Regex("\"uid\"").findAll(json).count()

    /**
     * [v214] JS `RikkaBridge.sendUserMessage`：面板表单提交 → 宿主按普通用户消息发送。
     * 调度到主线程执行，避免在 JavaBridge 线程触碰会话状态；返回是否受理（未接线 false）。
     */
    fun dispatchUserMessage(text: String): Boolean {
        val sender = userMessageSender ?: return false
        if (text.isBlank()) return false
        mainHandler.post { runCatching { sender(text) } }
        return true
    }

    /**
     * 面板命令总线（问题 2）：所有命令都带 requestId，宿主处理完广播 ack；
     * JS 侧 4 秒超时并显示明确错误，绝不允许「只变颜色、没有动作」。
     */
    private fun dispatchPanelCommand(payloadJson: String): Boolean {
        val obj = runCatching { JSONObject(payloadJson) }.getOrNull() ?: return false
        val requestId = obj.optString("requestId", "").ifBlank { return false }
        val kind = obj.optString("kind", "").trim()
        val text = obj.optString("text", "")
        val script = obj.optString("script", "")
        val eventName = obj.optString("event", "")
        val eventPayload = obj.optString("payload", "{}").ifBlank { "{}" }
        appendLog("debug", "[panel-cmd] kind=$kind id=${requestId.take(24)} textLen=${text.length}")

        fun ack(ok: Boolean, error: String = "", result: String = "") {
            val ackJson = JSONObject().apply {
                put("requestId", requestId)
                put("ok", ok)
                put("error", error)
                if (result.isNotBlank()) put("result", result)
            }.toString()
            broadcast(
                "window.__rikkaPanelCommandResult && window.__rikkaPanelCommandResult(" +
                    JSONObject.quote(requestId) + "," + JSONObject.quote(ackJson) + ");"
            )
        }

        when (kind) {
            "send_message", "send_as_user" -> {
                if (text.isBlank()) {
                    ack(false, "消息内容为空")
                    return true
                }
                // [P0 修复] JS 侧一直会传 answer（sendMessageAsUser 语义是「只插入、不生成」），
                // 旧实现完全不解析它，导致 send_as_user 也会额外触发一次 AI 生成。
                val wantsAnswer = when (kind) {
                    "send_as_user" -> obj.optBoolean("answer", false)
                    else -> obj.optBoolean("answer", true)
                }
                val asyncSender = userMessageSenderWithReceipt
                if (asyncSender != null) {
                    mainHandler.post {
                        val accepted = runCatching {
                            // [P0 修复] ack 语义 = 「宿主已受理」，不再等落库。
                            // 生成中入队时落库会等上几十秒，旧实现必然 5 秒超时 -> 卡片误判失败 -> 可能重复发送。
                            asyncSender(text, wantsAnswer) { persisted ->
                                if (!persisted) {
                                    appendLog(
                                        "warn",
                                        "[panel-cmd] accepted but not persisted yet kind=$kind len=${text.length}",
                                    )
                                }
                            }
                        }.getOrDefault(false)
                        if (accepted) {
                            ack(true, result = "accepted")
                        } else {
                            ack(false, "宿主未受理发送请求（当前会话未就绪）")
                        }
                    }
                } else {
                    val sender = userMessageSender
                    if (sender == null) {
                        ack(false, "发送桥未接线（当前不在聊天页）")
                    } else {
                        mainHandler.post {
                            val accepted = runCatching { sender(text) }.getOrDefault(false)
                            if (accepted) ack(true, result = "accepted") else ack(false, "宿主拒绝发送")
                        }
                    }
                }
            }

            "send_as_assistant" -> {
                if (text.isBlank()) {
                    ack(false, "消息内容为空")
                    return true
                }
                val inserter = assistantMessageInserter
                if (inserter == null) {
                    ack(false, "助手消息插入桥未接线")
                } else {
                    mainHandler.post {
                        val ok = runCatching { inserter(text) }.getOrDefault(false)
                        ack(ok, if (ok) "" else "插入助手消息失败")
                    }
                }
            }

            "trigger_slash" -> {
                if (script.isBlank()) {
                    ack(false, "slash 脚本为空")
                    return true
                }
                runtimeScope.launch {
                    val runner = slashRunner
                    if (runner == null) {
                        ack(false, "slash runner 未接线（当前不在聊天页）")
                        return@launch
                    }
                    val result = runCatching { runner(script) }.getOrElse { e ->
                        ack(false, "slash 执行失败: ${e.message}")
                        return@launch
                    }
                    // [P0 修复] 与 JS 侧 toExecutionResult 的白名单对齐：斜杠失败一律带 (slash error: 前缀。
                    val isError = result.startsWith("(slash error:") || result == "(slash runner not ready)" ||
                        result.startsWith("未知命令") || result.startsWith("命令执行失败") || result.startsWith("命令不可用") ||
                        result.startsWith("命令缺少")
                    if (isError) ack(false, result) else ack(true, result = result)
                }
            }

            "emit_event" -> {
                if (eventName.isBlank()) {
                    ack(false, "事件名为空")
                } else if (webView == null || !pageReady) {
                    // [P0 修复] 运行时未就绪时 fireEvent 会静默丢弃，不能假装成功。
                    ack(false, "运行时未就绪，事件未派发")
                } else {
                    fireEvent(eventName, eventPayload)
                    ack(true)
                }
            }

            "save_chat" -> {
                // [P0 修复] 未接线时必须失败，不能 `?: true` 假装保存成功。
                val saver = chatSaver
                if (saver == null) {
                    ack(false, "保存桥未接线（当前不在聊天页）")
                } else {
                    val ok = runCatching { saver.invoke() }.getOrDefault(false)
                    ack(ok, if (ok) "" else "保存会话失败")
                }
            }

            "stop_generation" -> {
                val ok = dispatchStopGeneration()
                ack(ok, if (ok) "" else "没有正在生成的回复")
            }

            // 开发者测试台专用：只验证 requestId → host → ack 往返，不产生任何会话副作用。
            "ping" -> ack(true, result = "pong")

            else -> ack(false, "未知面板命令: $kind")
        }
        return true
    }

    // ==================== 日志 ====================

    fun appendLog(level: String, message: String) {
        val ts = logTimeFormat.get()!!.format(Date())
        val line = "[$ts][$level] $message"
        logs.offer(line)
        while (logs.size > MAX_LOGS) logs.poll()
        runCatching { android.util.Log.d(TAG, line) }
        persistLogAsync(line)
    }

    /** 异步批量写入持久化日志文件（单 IO 消费者聚合写盘，杜绝高频单行开协程与主线程锁竞争）。 */
    private fun persistLogAsync(line: String) {
        if (appContext == null) return
        logWriteChannel.trySend(line)
        if (logWriterStarted.compareAndSet(false, true)) {
            runtimeScope.launch(Dispatchers.IO) {
                try {
                    val batch = StringBuilder(4096)
                    for (first in logWriteChannel) {
                        batch.setLength(0)
                        batch.append(first).append('\n')
                        var count = 1
                        while (count < 64) {
                            val next = logWriteChannel.tryReceive().getOrNull() ?: break
                            batch.append(next).append('\n')
                            count++
                        }
                        persistLogBatchSync(batch.toString())
                    }
                } finally {
                    logWriterStarted.set(false)
                }
            }
        }
    }

    data class RuntimeLogStatus(
        val file: File?,
        val path: String,
        val sizeBytes: Long,
        val usedFallback: Boolean,
        val error: String?,
    )

    @Volatile
    private var activeLogFilePath: String? = null
    @Volatile
    private var activeLogUsedFallback: Boolean = false
    @Volatile
    private var activeLogError: String? = null

    /** 立即排空内存中待落盘的日志行并同步写入磁盘（供导出/分享使用）。 */
    fun flushLogsSync() {
        val batch = StringBuilder(4096)
        while (true) {
            val next = logWriteChannel.tryReceive().getOrNull() ?: break
            batch.append(next).append('\n')
        }
        if (batch.isNotEmpty()) {
            persistLogBatchSync(batch.toString())
        }
    }

    fun getRuntimeLogStatus(context: android.content.Context): RuntimeLogStatus {
        val ctx = context.applicationContext ?: context
        val primaryDir = runCatching { ctx.getExternalFilesDir(null) }.getOrNull()
        val fallbackDir = ctx.filesDir
        val recordedFile = activeLogFilePath?.let { File(it) }?.takeIf { it.isFile }
        val (file, isFallback) = if (recordedFile != null) {
            recordedFile to activeLogUsedFallback
        } else {
            RuntimeLogFileWriter.resolveExisting(primaryDir, fallbackDir, LOG_FILE_NAME)
        }
        val expectedPath = file?.absolutePath
            ?: primaryDir?.let { File(it, LOG_FILE_NAME).absolutePath }
            ?: File(fallbackDir, LOG_FILE_NAME).absolutePath
        return RuntimeLogStatus(
            file = file,
            path = expectedPath,
            sizeBytes = file?.length() ?: 0L,
            usedFallback = isFallback,
            error = activeLogError,
        )
    }

    private fun persistLogBatchSync(text: String) {
        val ctx = appContext ?: return
        val primaryDir = runCatching { ctx.getExternalFilesDir(null) }.getOrNull()
        val fallbackDir = ctx.filesDir
        val result = synchronized(logFileLock) {
            RuntimeLogFileWriter.append(
                primaryDir = primaryDir,
                fallbackDir = fallbackDir,
                fileName = LOG_FILE_NAME,
                maxBytes = LOG_FILE_MAX_BYTES,
                text = text,
            )
        }
        val prevFallback = activeLogUsedFallback
        val prevError = activeLogError
        activeLogFilePath = result.file?.absolutePath
        activeLogUsedFallback = result.usedFallback
        activeLogError = result.error
        if (result.file == null && result.error != null && result.error != prevError) {
            runCatching { android.util.Log.e(TAG, "tavern-runtime.log write failed: ${result.error}") }
        } else if (result.usedFallback && !prevFallback) {
            runCatching {
                android.util.Log.w(
                    TAG,
                    "tavern-runtime.log fell back to internal filesDir (${result.file?.absolutePath}); primary error=${result.error}",
                )
            }
        }
    }

    fun logs(): List<String> = logs.toList()

    fun clearLogs() = logs.clear()

    internal const val MAX_PROXY_REDIRECTS = 5
    internal const val MAX_PROXY_RESPONSE_BYTES = 15 * 1024 * 1024 // 15 MB cap

    private val SENSITIVE_REDIRECT_HEADERS = setOf(
        "authorization",
        "proxy-authorization",
        "cookie",
        "set-cookie",
        "x-api-key",
        "api-key",
        "x-auth-token",
    )

    internal fun isBlockedIpv4Bytes(b0: Int, b1: Int, b2: Int, b3: Int): Boolean {
        if (b0 == 0) return true // 0.0.0.0/8
        if (b0 == 10) return true // 10.0.0.0/8
        if (b0 == 100 && b1 in 64..127) return true // 100.64.0.0/10 CGNAT
        if (b0 == 127) return true // 127.0.0.0/8 loopback
        if (b0 == 169 && b1 == 254) return true // 169.254.0.0/16 link-local & cloud metadata
        if (b0 == 172 && b1 in 16..31) return true // 172.16.0.0/12
        if (b0 == 192 && b1 == 0 && (b2 == 0 || b2 == 2)) return true
        if (b0 == 192 && b1 == 168) return true // 192.168.0.0/16
        if (b0 == 198 && (b1 == 18 || b1 == 19)) return true
        if (b0 == 198 && b1 == 51 && b2 == 100) return true
        if (b0 == 203 && b1 == 0 && b2 == 113) return true
        if (b0 >= 224) return true // multicast / reserved
        return false
    }

    internal fun isBlockedProxyInetAddress(addr: java.net.InetAddress): Boolean {
        if (
            addr.isAnyLocalAddress ||
            addr.isLoopbackAddress ||
            addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress ||
            addr.isMulticastAddress
        ) {
            return true
        }
        val raw = addr.address ?: return true
        if (raw.size == 4) {
            return isBlockedIpv4Bytes(
                raw[0].toInt() and 0xff,
                raw[1].toInt() and 0xff,
                raw[2].toInt() and 0xff,
                raw[3].toInt() and 0xff,
            )
        }
        if (raw.size == 16) {
            val b0 = raw[0].toInt() and 0xff
            val b1 = raw[1].toInt() and 0xff
            // fc00::/7 Unique Local Address (ULA) or fe80::/10 Link-Local or ff00::/8 Multicast
            if ((b0 and 0xfe) == 0xfc || (b0 == 0xfe && (b1 and 0xc0) == 0x80) || b0 == 0xff) {
                return true
            }
            // IPv4-mapped (::ffff:a.b.c.d), IPv4-compatible (::a.b.c.d), or NAT64 (64:ff9b::a.b.c.d)
            val isV4Mapped = (0 until 10).all { raw[it].toInt() == 0 } &&
                ((raw[10].toInt() == 0 && raw[11].toInt() == 0) ||
                    ((raw[10].toInt() and 0xff) == 0xff && (raw[11].toInt() and 0xff) == 0xff))
            val isNat64 = (raw[0].toInt() and 0xff) == 0x00 && (raw[1].toInt() and 0xff) == 0x64 &&
                (raw[2].toInt() and 0xff) == 0xff && (raw[3].toInt() and 0xff) == 0x9b &&
                (4 until 12).all { raw[it].toInt() == 0 }
            if (isV4Mapped || isNat64) {
                return isBlockedIpv4Bytes(
                    raw[12].toInt() and 0xff,
                    raw[13].toInt() and 0xff,
                    raw[14].toInt() and 0xff,
                    raw[15].toInt() and 0xff,
                )
            }
        }
        return false
    }

    internal fun validateProxyTargetUrl(rawUrl: String, resolveDns: Boolean = true): java.net.URI {
        val trimmed = rawUrl.trim()
        require(trimmed.isNotEmpty()) { "Proxy target URL cannot be empty" }
        val uri = java.net.URI(trimmed)
        val scheme = uri.scheme?.lowercase().orEmpty()
        require(scheme == "http" || scheme == "https") { "Unsupported proxy protocol: $scheme" }
        require(uri.rawUserInfo.isNullOrEmpty() && uri.userInfo.isNullOrEmpty()) {
            "Embedded credentials in proxy URL are forbidden"
        }
        val rawHost = uri.host?.trim()?.lowercase()?.trimEnd('.')?.removePrefix("[")?.removeSuffix("]").orEmpty()
        require(rawHost.isNotEmpty()) { "Proxy target URL is missing host" }
        require(
            rawHost != "localhost" &&
                !rawHost.endsWith(".localhost") &&
                rawHost != "local" &&
                !rawHost.endsWith(".local") &&
                !rawHost.endsWith(".internal") &&
                rawHost != "metadata" &&
                rawHost != "metadata.google.internal" &&
                rawHost != "instance-data"
        ) {
            "Proxy target host is forbidden: $rawHost"
        }
        if (Regex("""^(?:0x[0-9a-f]+|\d+)(?:\.(?:0x[0-9a-f]+|\d+))*$""", RegexOption.IGNORE_CASE).matches(rawHost)) {
            val parts = rawHost.split('.')
            require(parts.size == 4 && parts.none { it.startsWith("0x", ignoreCase = true) || (it.length > 1 && it.startsWith("0")) }) {
                "Non-standard IPv4 literal encoding is forbidden: $rawHost"
            }
            val nums = parts.map { it.toIntOrNull() ?: -1 }
            require(nums.all { it in 0..255 } && !isBlockedIpv4Bytes(nums[0], nums[1], nums[2], nums[3])) {
                "Private, loopback, or reserved IPv4 address is forbidden: $rawHost"
            }
        }
        if (resolveDns) {
            val addresses = java.net.InetAddress.getAllByName(rawHost)
            require(addresses.isNotEmpty()) { "Unable to resolve proxy target host: $rawHost" }
            for (addr in addresses) {
                require(!isBlockedProxyInetAddress(addr)) {
                    "Proxy target resolved to forbidden private/loopback/link-local address: $rawHost"
                }
            }
        }
        return uri
    }

    private fun readBoundedProxyBytes(stream: java.io.InputStream?, maxBytes: Int = MAX_PROXY_RESPONSE_BYTES): ByteArray {
        if (stream == null) return ByteArray(0)
        stream.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) {
                    throw IllegalArgumentException("Proxy response exceeds maximum allowed size ($maxBytes bytes)")
                }
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }

    internal fun abortProxyHttpRequest(reqId: String) {
        activeProxyHttpJobs.remove(reqId)?.cancel()
        runCatching { activeProxyHttpCalls.remove(reqId)?.disconnect() }
    }

    internal fun dispatchProxyHttpRequestAsync(
        reqId: String,
        method: String,
        targetUrl: String,
        headersJson: String,
        body: String,
    ) {
        val settled = java.util.concurrent.atomic.AtomicBoolean(false)
        fun emitProxyCallbackOnce(payloadJson: String) {
            if (settled.compareAndSet(false, true)) {
                eval(
                    "window.__rikkaProxyHttpCallback && window.__rikkaProxyHttpCallback(" +
                        JSONObject.quote(reqId) + "," +
                        JSONObject.quote(payloadJson) + ");",
                )
            }
        }

        val job = runtimeScope.launch(Dispatchers.IO) {
            var conn: java.net.HttpURLConnection? = null
            try {
                var currentUri = validateProxyTargetUrl(targetUrl, resolveDns = true)
                var currentMethod = method.uppercase().ifBlank { "GET" }
                var currentBody = body
                val initialHeaders = linkedMapOf<String, String>()
                runCatching {
                    val hdrs = JSONObject(headersJson.ifBlank { "{}" })
                    val keys = hdrs.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val lower = k.lowercase()
                        if (lower == "host" || lower == "origin" || lower == "referer" || lower.startsWith("x-csrf")) continue
                        initialHeaders[k] = hdrs.optString(k, "")
                    }
                }
                var activeHeaders = initialHeaders.toMutableMap()
                var redirects = 0

                while (true) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    conn?.disconnect()
                    val opened = (currentUri.toURL().openConnection() as java.net.HttpURLConnection).apply {
                        requestMethod = currentMethod
                        connectTimeout = 20_000
                        readTimeout = 90_000
                        instanceFollowRedirects = false
                    }
                    conn = opened
                    activeProxyHttpCalls[reqId] = opened
                    for ((k, v) in activeHeaders) {
                        opened.setRequestProperty(k, v)
                    }
                    if (currentMethod == "POST" || currentMethod == "PUT" || currentMethod == "PATCH") {
                        opened.doOutput = true
                        opened.outputStream.use { os ->
                            os.write(currentBody.toByteArray(Charsets.UTF_8))
                        }
                    }
                    val status = opened.responseCode
                    if (status in listOf(301, 302, 303, 307, 308)) {
                        val location = opened.getHeaderField("Location")?.trim().orEmpty()
                        if (location.isEmpty()) break
                        redirects++
                        require(redirects <= MAX_PROXY_REDIRECTS) {
                            "Proxy target exceeded maximum redirects ($MAX_PROXY_REDIRECTS)"
                        }
                        val nextResolved = currentUri.resolve(location).toString()
                        val nextUri = validateProxyTargetUrl(nextResolved, resolveDns = true)
                        val sameOrigin = nextUri.scheme.equals(currentUri.scheme, ignoreCase = true) &&
                            nextUri.host.equals(currentUri.host, ignoreCase = true) &&
                            nextUri.port == currentUri.port
                        if (!sameOrigin) {
                            val iter = activeHeaders.keys.iterator()
                            while (iter.hasNext()) {
                                if (iter.next().lowercase() in SENSITIVE_REDIRECT_HEADERS) {
                                    iter.remove()
                                }
                            }
                        }
                        if (status == 303 || ((status == 301 || status == 302) && currentMethod == "POST")) {
                            currentMethod = "GET"
                            currentBody = ""
                        }
                        currentUri = nextUri
                        continue
                    }

                    val declaredLen = opened.contentLengthLong
                    require(declaredLen <= MAX_PROXY_RESPONSE_BYTES) {
                        "Proxy response Content-Length ($declaredLen) exceeds maximum allowed size ($MAX_PROXY_RESPONSE_BYTES bytes)"
                    }
                    val stream = if (status in 200..299) opened.inputStream else (opened.errorStream ?: opened.inputStream)
                    val bytes = readBoundedProxyBytes(stream, MAX_PROXY_RESPONSE_BYTES)
                    val contentType = opened.contentType ?: "application/octet-stream"
                    val respHeaders = JSONObject().apply {
                        put("Content-Type", contentType)
                    }
                    val b64 = java.util.Base64.getEncoder().encodeToString(bytes)
                    val respJson = JSONObject().apply {
                        put("status", status)
                        put("headers", respHeaders)
                        put("bodyBase64", b64)
                    }.toString()
                    emitProxyCallbackOnce(respJson)
                    break
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                val respJson = JSONObject().put("aborted", true).toString()
                emitProxyCallbackOnce(respJson)
                throw e
            } catch (e: Throwable) {
                val safeMsg = me.rerere.rikkahub.ui.pages.imggen.classifyImageGenerationError(e)
                appendLog("warn", "[proxy] request failed reqId=$reqId error=$safeMsg")
                val respJson = JSONObject().apply {
                    put("networkError", true)
                    put("error", safeMsg)
                }.toString()
                emitProxyCallbackOnce(respJson)
            } finally {
                activeProxyHttpJobs.remove(reqId)
                activeProxyHttpCalls.remove(reqId)
                runCatching { conn?.disconnect() }
            }
        }
        activeProxyHttpJobs[reqId] = job
    }

    internal fun queryImageGenerationStatusJson(): String {
        imageGenerationStatusSupplier?.invoke()?.takeIf { it.isNotBlank() }?.let { return it }
        return runCatching {
            val settingsStore = org.koin.java.KoinJavaComponent.get<me.rerere.rikkahub.data.datastore.SettingsStore>(
                me.rerere.rikkahub.data.datastore.SettingsStore::class.java
            )
            val settings = settingsStore.settingsFlow.value
            val enabledProviders = settings.providers.filter { it.enabled }
            val imgModels = enabledProviders.flatMap { it.models }
                .filter { it.type == me.rerere.ai.provider.ModelType.IMAGE || it.modelId.contains("image", ignoreCase = true) || it.modelId.contains("dall-e", ignoreCase = true) || it.modelId.contains("flux", ignoreCase = true) }
            val selected = enabledProviders.flatMap { it.models }.firstOrNull { it.id == settings.imageGenerationModelId }
                ?: imgModels.firstOrNull()
            val provider = selected?.let { m -> enabledProviders.firstOrNull { p -> m in p.models } }
            val hasValidAuth = when (provider) {
                is me.rerere.ai.provider.ProviderSetting.ApiKey -> provider.apiKey.isNotBlank()
                is me.rerere.ai.provider.ProviderSetting.Account -> provider.credential != null
                null -> false
            }
            JSONObject().apply {
                put("configured", selected != null && hasValidAuth)
                put("modelId", selected?.modelId ?: "gpt-image-1")
                put("providerName", provider?.name ?: "")
                val arr = org.json.JSONArray()
                (imgModels.map { it.modelId } + listOfNotNull(selected?.modelId)).distinct().forEach { arr.put(it) }
                put("models", arr)
            }.toString()
        }.getOrElse {
            JSONObject().put("configured", false).put("modelId", "gpt-image-1").toString()
        }
    }

    internal fun cancelJsImageGeneration(reqId: String) {
        activeJsImageGenJobs.remove(reqId)?.cancel()
    }

    internal fun dispatchJsImageGenerationAsync(reqId: String, bodyJson: String) {
        val job = runtimeScope.launch(Dispatchers.IO) {
            try {
                val customHook = imageGenerationHook
                if (customHook != null) {
                    val b64 = me.rerere.rikkahub.ui.pages.imggen.extractValidImageBase64(customHook(bodyJson))
                    val respJson = JSONObject().apply {
                        put("ok", true)
                        put("status", 200)
                        put("b64_json", b64)
                        put("format", "png")
                    }.toString()
                    eval(
                        "window.__rikkaImgGenCallback && window.__rikkaImgGenCallback(" +
                            JSONObject.quote(reqId) + "," +
                            JSONObject.quote(respJson) + ");",
                    )
                    return@launch
                }

                val bodyObj = JSONObject(bodyJson.ifBlank { "{}" })
                val prompt = bodyObj.optString("prompt", "").trim()
                if (prompt.isEmpty()) {
                    throw IllegalArgumentException("请先填写生图提示词（prompt 不能为空）")
                }
                val requestedSize = me.rerere.rikkahub.ui.pages.imggen.normalizeImageGenSize(bodyObj.optString("size", "1024x1024"))
                val requestedModelId = bodyObj.optString("model", "").trim()

                val settingsStore = org.koin.java.KoinJavaComponent.get<me.rerere.rikkahub.data.datastore.SettingsStore>(
                    me.rerere.rikkahub.data.datastore.SettingsStore::class.java
                )
                val providerManager = org.koin.java.KoinJavaComponent.get<me.rerere.ai.provider.ProviderManager>(
                    me.rerere.ai.provider.ProviderManager::class.java
                )
                val settings = settingsStore.awaitLoaded()
                val enabledProviders = settings.providers.filter { it.enabled }
                val allModels = enabledProviders.flatMap { p -> p.models.map { it to p } }
                val matchedPair = allModels.firstOrNull { (m, _) ->
                    requestedModelId.isNotEmpty() && (m.modelId.equals(requestedModelId, ignoreCase = true) || m.displayName.equals(requestedModelId, ignoreCase = true))
                } ?: allModels.firstOrNull { (m, _) -> m.id == settings.imageGenerationModelId }
                    ?: allModels.firstOrNull { (m, _) -> m.type == me.rerere.ai.provider.ModelType.IMAGE }
                    ?: throw IllegalStateException("No model selected")

                val (model, provider) = matchedPair
                if (provider is me.rerere.ai.provider.ProviderSetting.ApiKey && provider.apiKey.isBlank()) {
                    throw IllegalStateException("Missing API key")
                }

                val params = me.rerere.ai.provider.ImageGenerationParams(
                    model = model,
                    prompt = prompt,
                    numOfImages = 1,
                    size = requestedSize,
                    customHeaders = model.customHeaders,
                    customBody = model.customBodies,
                )
                var finalB64: String? = null
                providerManager.getProviderByType(provider)
                    .generateImage(provider, params)
                    .collect { item ->
                        if (!item.partial && item.data.isNotBlank()) {
                            finalB64 = me.rerere.rikkahub.ui.pages.imggen.extractValidImageBase64(item.data)
                        }
                    }
                val validB64 = finalB64 ?: throw IllegalArgumentException("Malformed image payload: empty image data")
                val respJson = JSONObject().apply {
                    put("ok", true)
                    put("status", 200)
                    put("b64_json", validB64)
                    put("format", "png")
                }.toString()
                eval(
                    "window.__rikkaImgGenCallback && window.__rikkaImgGenCallback(" +
                        JSONObject.quote(reqId) + "," +
                        JSONObject.quote(respJson) + ");",
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                val respJson = JSONObject().put("aborted", true).toString()
                eval(
                    "window.__rikkaImgGenCallback && window.__rikkaImgGenCallback(" +
                        JSONObject.quote(reqId) + "," +
                        JSONObject.quote(respJson) + ");",
                )
                throw e
            } catch (e: Throwable) {
                val classified = me.rerere.rikkahub.ui.pages.imggen.classifyImageGenerationError(e)
                val status = when {
                    classified.contains("401") -> 401
                    classified.contains("403") -> 403
                    classified.contains("429") -> 429
                    classified.contains("超时") -> 504
                    else -> 400
                }
                appendLog("warn", "[imggen-js] failed reqId=$reqId status=$status msg=$classified")
                val respJson = JSONObject().apply {
                    put("ok", false)
                    put("status", status)
                    put("error", classified)
                }.toString()
                eval(
                    "window.__rikkaImgGenCallback && window.__rikkaImgGenCallback(" +
                        JSONObject.quote(reqId) + "," +
                        JSONObject.quote(respJson) + ");",
                )
            } finally {
                activeJsImageGenJobs.remove(reqId)
            }
        }
        activeJsImageGenJobs[reqId] = job
    }

    // ==================== JS 桥 ====================

    /**
     * JS → Kotlin 同步桥。方法均在 JavaBridge 线程调用（不阻塞主线程），
     * 对内存态变量存储进行同步读写。
     */
    @Keep
    class TavernJsBridge {
        @JavascriptInterface
        fun onWebViewStorageSnapshot(requestId: String, payload: String) {
            pendingWebStorageCaptures.remove(requestId)?.complete(payload)
        }

        @JavascriptInterface
        fun peekPendingWebViewStorageSnapshot(): String {
            val filesDir = appContext?.filesDir ?: return ""
            return me.rerere.rikkahub.data.sync.TavernBackupSupport
                .peekPendingSnapshot(filesDir)
                .orEmpty()
        }

        @JavascriptInterface
        fun confirmWebViewStorageSnapshotRestored(): Boolean {
            val filesDir = appContext?.filesDir ?: return false
            return me.rerere.rikkahub.data.sync.TavernBackupSupport
                .confirmPendingSnapshotRestored(filesDir)
        }

        @JavascriptInterface
        fun consumePendingWebViewStorageSnapshot(): String {
            val filesDir = appContext?.filesDir ?: return ""
            return me.rerere.rikkahub.data.sync.TavernBackupSupport
                .consumePendingSnapshotAtomically(filesDir)
                .orEmpty()
        }

        @JavascriptInterface
        fun getVersion(): String = TAVERN_ST_COMPAT_VERSION

        @JavascriptInterface
        fun getActiveConversationId(): String = activeConversationId ?: ""

        /** JSR `getChatMessages` 的底层数据：消息数组 [ {name, is_user, is_system, mes, variables, swipe_id} ]。 */
        @JavascriptInterface
        fun getChatJson(): String = chatJsonSupplier?.invoke() ?: "[]"

        /** 当前助手卡内 tavern_helper（scripts / variables），JSR 卡脚本语义。 */
        @JavascriptInterface
        fun getTavernScriptsJson(): String = runCatching { tavernScriptsSupplier?.invoke() ?: "{}" }.getOrDefault("{}")

        /**
         * [v246] JSR `getPreset()` / `getPreset('in_use')` 的数据源。
         * 返回当前生效预设的原始 root JSON；无生效预设时返回 `"null"`（不是 `"{}"`），
         * 因为脚本用 `getPreset(...)?.prompts` 判空，`{}` 会让 `.prompts` 变 undefined 再 .find 抛错。
         */
        @JavascriptInterface
        fun getTavernPresetJson(): String = runCatching {
            val raw = tavernPresetSupplier?.invoke().orEmpty()
            raw.ifBlank { "null" }
        }.getOrDefault("null")

        /**
         * [v246] JSR 音频指令单一入口。
         *
         * op: play / pause / resume / list / replaceList / appendList / settings / seek
         * 返回 JSON。任何异常都在 Kotlin 侧吞掉并转成 `{"ok":false}`，
         * 绝不把异常抛回 JS（否则卡片脚本整段崩）。
         */
        @JavascriptInterface
        fun tavernAudioDispatch(op: String, payloadJson: String): String {
            val scope = activeConversationId ?: "global"
            return me.rerere.rikkahub.data.st.audio.TavernAudioBridge.dispatch(scope, op, payloadJson)
        }

        /** [v246] 读音频状态（列表 / 设置 / 当前曲目）。 */
        @JavascriptInterface
        fun tavernAudioState(type: String): String {
            val scope = activeConversationId ?: "global"
            return me.rerere.rikkahub.data.st.audio.TavernAudioBridge.stateJson(scope, type)
        }

        /** [v246] 恢复持久化的音频状态（会话切换时调用）。 */
        @JavascriptInterface
        fun tavernAudioRestore(rawJson: String) {
            val scope = activeConversationId ?: "global"
            me.rerere.rikkahub.data.st.audio.TavernAudioBridge.restore(scope, rawJson)
        }

        /** [v246] 序列化当前音频状态供持久化。 */
        @JavascriptInterface
        fun tavernAudioSnapshot(): String {
            val scope = activeConversationId ?: "global"
            return me.rerere.rikkahub.data.st.audio.TavernAudioBridge.snapshot(scope)
        }

        /**
         * [v246] JSR `getProxyPresetNames()` 的数据源。
         *
         * ST 语义：`proxies` 是 `[{name, url, password}]` 列表，用于**第三方中转 API**
         * （社区大量用户走 `api.example.com/v1` 这类中转站，而不是官方 OpenAI）。
         * 上游实现 `src/function/generate/index.ts:39` 就是 `proxies.map(p => p.name)`。
         *
         * 我们的对应物是 `ProviderSetting`：
         *   ST `name`     → `provider.name`
         *   ST `url`      → `provider.baseUrl`（OpenAI 兼容类才有）
         *   ST `password` → `provider.apiKey`
         *
         * 返回 `string[]`（JSON 数组）。**没有对应概念时返回 `[]` 而不是 null**，
         * 因为上游 `getProxyPresetNames()` 返回类型是 `string[]`，脚本会直接 `.map()`。
         */
        @JavascriptInterface
        fun getProxyPresetNamesJson(): String {
            val supplier = proxyPresetNamesSupplier ?: return "[]"
            return runCatching { supplier() }.getOrElse { "[]" }
        }

        /**
         * [v246] JSR `getModelList(custom_api)` 的简化版：返回当前可用模型 id 列表。
         * 上游需要发 HTTP 探测，我们直接读已配置的模型列表（更快且离线可用）。
         */
        @JavascriptInterface
        fun getModelListJson(): String {
            val supplier = modelListSupplier ?: return "[]"
            return runCatching { supplier() }.getOrElse { "[]" }
        }

        /**
         * [今晚 P0] ST `ConnectionProfile[]`（`ConnectionManagerRequestService` 数据源）。
         *
         * 返回 `[{id,name,api,model,"api-url","secret-id",instruct}, ...]`。
         * `getSupportedProfiles()` / `getProfile()` / `validateProfile()` 全靠它。
         * 无注入或未配置供应商时返回 `[]`（合法空态，不是错误）。
         */
        @JavascriptInterface
        fun getConnectionProfilesJson(): String {
            val supplier = connectionProfilesSupplier ?: return "[]"
            return runCatching { supplier() }.getOrElse { "[]" }
        }

        /**
         * [v247] ST `power_user.request_token_probabilities` 的宿主落点。
         *
         * ST openai.js:2856 用它在请求里加 `logprobs: 5`（仅支持的源）。
         * 这里只记录开关，实际下发由 GenerationLoop 读 [requestTokenProbabilities] 完成。
         */
        @JavascriptInterface
        fun setRequestTokenProbabilities(enabled: Boolean): Boolean {
            TavernRuntimeManager.requestTokenProbabilities = enabled
            return true
        }

        /** 读取当前开关（脚本侧自检用）。 */
        @JavascriptInterface
        fun getRequestTokenProbabilities(): Boolean = TavernRuntimeManager.requestTokenProbabilities

        /**
         * [v247] JSR 画廊桥（ST `extensions/gallery/index.js:getGalleryItems` 的落点）。
         *
         * ST 从 `user/images/<folder>/` 目录列文件（POST `/api/images/list`）。
         * 我们对应的是沙箱 `st-user-files/images/<folder>/`，由 [TavernFileBridge.list] 提供。
         *
         * 为什么必须真做：`st-compat/extensions/gallery/index.js` 里
         * `if (!b || typeof b.galleryListJson !== 'function') return []` ——
         * 桥缺失时它**静默返回空数组**，调用方完全看不出问题（假完成）。
         *
         * @param folder 画廊子目录名（空 = 根目录）
         * @return `[{"url":..,"src":..,"srct":..,"title":..,"name":..}]`，失败返回 `[]`
         */
        /**
         * [v248] 向量库桥（ST `extensions/vectors/index.js` 的 `/api/vector/` 系列 落点）。
         *
         * ST 原版把这 5 个操作 POST 到酒馆后端，由后端调 embedding 服务。我们没有
         * 那个后端（用户明确不做 provider 请求 API），但宿主**有** embedding 能力：
         * `ProviderManager.generateEmbedding` + `Settings.embeddingModelId`。
         *
         * 集合数据存进沙箱 `st-user-files/vectors/<collectionId>.json`，
         * 结构与 ST 的 `{hash, text, index}` 一致，所以 ST 导出的索引可以直接用。
         *
         * op:
         *  - `list`        → number[]（集合里所有 hash）
         *  - `insert`      → 写入 {hash,text,index}，顺带算 embedding
         *  - `delete`      → 按 hash 删除
         *  - `query`       → {hashes, metadata}
         *  - `query-multi` → {[collectionId]: {hashes, metadata}}
         *  - `purge`       → 清空集合
         *
         * ⚠️ 运行在 JavaBridge 线程：禁止 runBlocking，网络调用放 IO 协程 + 超时。
         *
         * @return `{"ok":true,"data":...}` 或 `{"ok":false,"error":"..."}`
         */
        /**
         * [v248] ActionLoader 状态同步（ST `action-loader.js` 的 `loader.show/hide`）。
         *
         * ST 用 jQuery 往 DOM 里插遮罩 + toast；宿主是 Compose，没有那些节点。
         * 但**状态必须是真的**：扩展写 `const h = loader.show({blocking:true})` 之后
         * 会读 `loader.isBlocking()` 判断要不要拦截输入。空实现会让这个判断永远错。
         *
         * 这里只记录状态，展示交给 Compose（后续可在 ChatPage 读这个值显示遮罩）。
         *
         * @param count 当前活跃 handle 数
         * @param blocking 是否存在阻塞式 handle
         */
        @JavascriptInterface
        fun setActionLoaderState(count: Int, blocking: Boolean): Boolean {
            actionLoaderCount = count
            actionLoaderBlocking = blocking
            return true
        }

        @JavascriptInterface
        fun getActionLoaderStateJson(): String =
            """{"count":$actionLoaderCount,"blocking":$actionLoaderBlocking}"""

        /**
         * [Dim 7] 非阻塞异步向量桥：在 Dispatchers.IO 执行，结果经严格转义后异步回推 `window.__rikkaVectorCallback`，
         * 彻底避免阻塞 WebView JavaBridge 线程。
         */
        @JavascriptInterface
        fun vectorOpAsync(reqId: String?, op: String?, payloadJson: String?): Boolean {
            return dispatchVectorOpAsync(reqId, op, payloadJson)
        }

        /**
         * 兼容旧版同步调用；同步等待上限收紧至 5 秒，新调用请一律走 [vectorOpAsync]。
         */
        @JavascriptInterface
        fun vectorOp(op: String, payloadJson: String): String {
            val result = java.util.concurrent.CompletableFuture<String>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            scope.launch {
                runCatching { TavernVectorStore.execute(op, payloadJson) }
                    .onSuccess { result.complete(it) }
                    .onFailure { e ->
                        appendLog("warn", "[vector] ${op} failed: ${e.message}")
                        result.complete(vectorErrorJson(e.message ?: "vector op failed"))
                    }
            }
            return runCatching { result.get(5, java.util.concurrent.TimeUnit.SECONDS) }
                .getOrElse {
                    scope.cancel()
                    appendLog("warn", "[vector] ${op} timeout (5s sync cap)")
                    vectorErrorJson("vector op timeout")
                }
        }

        @JavascriptInterface
        fun galleryListJson(folder: String): String {
            return runCatching {
                val raw = me.rerere.rikkahub.data.st.runtime.TavernFileBridge.list(
                    if (folder.isBlank()) "images" else "images/$folder"
                )
                val obj = kotlinx.serialization.json.Json
                    .parseToJsonElement(raw) as? kotlinx.serialization.json.JsonObject
                    ?: return "[]"
                val okFlag = (obj["ok"] as? kotlinx.serialization.json.JsonPrimitive)
                    ?.contentOrNull?.toBooleanStrictOrNull() ?: false
                if (!okFlag) return "[]"
                val files = obj["files"] as? kotlinx.serialization.json.JsonArray ?: return "[]"
                val prefix = if (folder.isBlank()) "user/images" else "user/images/$folder"
                kotlinx.serialization.json.JsonArray(
                    files.mapNotNull { el ->
                        val o = el as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
                        val name = (o["name"] as? kotlinx.serialization.json.JsonPrimitive)
                            ?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                        val isDir = (o["dir"] as? kotlinx.serialization.json.JsonPrimitive)
                            ?.contentOrNull?.toBooleanStrictOrNull() ?: false
                        if (isDir) return@mapNotNull null
                        val url = "$prefix/$name"
                        kotlinx.serialization.json.buildJsonObject {
                            put("url", kotlinx.serialization.json.JsonPrimitive(url))
                            put("src", kotlinx.serialization.json.JsonPrimitive(url))
                            put("srct", kotlinx.serialization.json.JsonPrimitive(url))
                            put("title", kotlinx.serialization.json.JsonPrimitive(""))
                            put("name", kotlinx.serialization.json.JsonPrimitive(name))
                        }
                    }
                ).toString()
            }.getOrElse { "[]" }
        }

        /**
         * [v247] 下载落点桥（ST `utils.js:download` 的落点）。
         *
         * 上游用 `a.download` + blob URL；WebView 里 blob 下载不可靠，
         * 所以 `st-compat/utils.js` 优先调本方法。宿主把它写进应用外部下载目录，
         * 失败时返回 false，JS 侧再回退到 blob（行为与上游一致）。
         */
        @JavascriptInterface
        fun downloadFile(fileName: String, mimeType: String, content: String): Boolean {
            val app = TavernRuntimeManager.appContext ?: return false
            return runCatching {
                val safeName = fileName.substringAfterLast('/').substringAfterLast('\\')
                    .ifBlank { "download" }
                val dir = app.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS)
                    ?: app.filesDir
                if (!dir.exists()) dir.mkdirs()
                java.io.File(dir, safeName).writeText(content)
                true
            }.getOrDefault(false)
        }

        /**
         * [v246] JSR 文件读写桥。
         *
         * op: read / write / delete / list
         * 上游走 ST 后端 HTTP（`/api/files/upload` 等），我们改为直接读写沙箱目录
         * `filesDir/st-user-files/`，带路径穿越防护与 32MB 上限。
         */
        @JavascriptInterface
        fun tavernFileOp(op: String, path: String, base64: String): String {
            return runCatching {
                when (op.lowercase()) {
                    "read" -> me.rerere.rikkahub.data.st.runtime.TavernFileBridge.read(path)
                    "write" -> me.rerere.rikkahub.data.st.runtime.TavernFileBridge.write(path, base64)
                    "delete" -> me.rerere.rikkahub.data.st.runtime.TavernFileBridge.delete(path)
                    "list" -> me.rerere.rikkahub.data.st.runtime.TavernFileBridge.list(path)
                    else -> """{"ok":false,"error":"unknown file op: $op"}"""
                }
            }.getOrElse { e ->
                """{"ok":false,"error":"${e.message ?: "file op failed"}"}"""
            }
        }

        /**
         * [Dim 6] 群聊单入口持久化桥（op ∈ {list, createChat, edit, delete}）。
         * 白名单校验、成员 ID 校验与异常兜底均在 Kotlin 侧完成，绝不向 WebView 抛出未捕获异常。
         */
        @JavascriptInterface
        fun groupChatOp(op: String?, payloadJson: String?): String {
            val handler = TavernRuntimeManager.groupChatHandler
                ?: return """{"ok":false,"error":"group chat handler not wired"}"""
            return try {
                handler(op, payloadJson)
            } catch (e: Exception) {
                kotlinx.serialization.json.buildJsonObject {
                    put("ok", kotlinx.serialization.json.JsonPrimitive(false))
                    put("error", kotlinx.serialization.json.JsonPrimitive(e.message ?: "group chat op failed"))
                }.toString()
            }
        }

        /** [v246] JSR `replacePreset(name, preset)` 的落点。 */
        @JavascriptInterface
        fun saveTavernPreset(name: String, rawJson: String): Boolean {
            val updater = tavernPresetUpdater ?: return false
            return runCatching { updater(name, rawJson) }.getOrDefault(false)
        }

        /**
         * [v247] 创建聊天分支（ST `bookmarks.js:452 branchChat` 的落点）。
         *
         * ST 分支 = 在文件系统写新 `.jsonl` 并打开；我们是 Room 里的 Conversation，
         * 所以返回新会话 id 当作 ST 的 fileName。
         */
        @JavascriptInterface
        fun branchConversation(messageIndex: Int, swipeId: Int, title: String): String {
            if (messageIndex < 0) return buildJsonObject {
                put("ok", false)
                put("error", "invalid message index")
            }.toString()
            val brancher = conversationBrancher ?: return """{"ok":false,"error":"brancher not wired"}"""
            return runCatching { brancher(messageIndex, swipeId, title) }
                .getOrElse { e ->
                    appendLog("warn", "[branch] failed: ${e.message}")
                    buildJsonObject {
                        put("ok", false)
                        put("error", e.message ?: "branch failed")
                    }.toString()
                }
        }

        /**
         * [Dim 3] 创建书签/检查点（保留父子链接与状态克隆）。
         */
        @JavascriptInterface
        fun createCheckpoint(messageIndex: Int, title: String): String {
            if (messageIndex < 0) return buildJsonObject {
                put("ok", false)
                put("error", "invalid message index")
            }.toString()
            val creator = checkpointCreator ?: return """{"ok":false,"error":"checkpointCreator not wired"}"""
            return runCatching { creator(messageIndex, title) }
                .getOrElse { e ->
                    appendLog("warn", "[checkpoint] failed: ${e.message}")
                    buildJsonObject {
                        put("ok", false)
                        put("error", e.message ?: "checkpoint failed")
                    }.toString()
                }
        }

        /**
         * [Dim 3] 切换指定楼层的 Swipe 变体并直达 Kotlin `MessageNode.selectIndex` 持久化。
         */
        @JavascriptInterface
        fun selectMessageSwipe(messageIndex: Int, swipeIndex: Int): Boolean {
            if (messageIndex < 0 || swipeIndex < 0) return false
            val selector = messageSwipeSelector ?: return false
            return runCatching { selector(messageIndex, swipeIndex) }
                .getOrElse { e ->
                    appendLog("warn", "[swipe] selectMessageSwipe failed: ${e.message}")
                    false
                }
        }

        /** [v247] Instruct 序列模板（ST `power_user.instruct`）。 */
        @JavascriptInterface
        fun getInstructTemplateJson(): String {
            val supplier = instructTemplateSupplier ?: return "{}"
            return runCatching { supplier() }.getOrElse { "{}" }
        }

        /**
         * [v247] 图片描述（ST `extensions/caption` 语义）。
         *
         * ST 真源走 `/api/backends/chat-completions/generate` 的多模态分支；
         * 我们复用宿主的 OCR 管线（OcrTransformer.kt），它已经接了
         * OpenAI / Google / Anthropic 三条多模态通道。
         */
        @JavascriptInterface
        fun captionImage(image: String, prompt: String): String {
            val captioner = imageCaptioner ?: return ""
            return runCatching { captioner(image, prompt) }.getOrElse { e ->
                appendLog("warn", "[caption] failed: ${e.message}")
                ""
            }
        }

        /**
         * [v248] 文本翻译桥（ST `extensions/translate/index.js:translate()` 的落点）。
         *
         * ST 原版按 provider 分支：libre / google / lingva / deepl / deeplx /
         * oneringtranslator / bing / yandex —— 全部 POST 到酒馆后端的
         * `/api/translate/` 系列。我们没有那个后端（用户明确不做 provider 请求 API），
         * 但宿主**有**翻译能力：`TranslationHandler` + `Settings.translateModeId`。
         *
         * 语义对齐点：
         *  - ST 的 `lang` 是目标语言码（'zh-CN' / 'en' 等），这里原样透传；
         *  - ST 失败时 `console.log` + `toastr.error` 并返回 undefined，
         *    我们返回空串，让 JS 侧统一走 `|| text` 回退，避免 undefined 传染。
         *
         * @param text 待翻译文本
         * @param targetLang 目标语言（空 = 用宿主默认）
         * @return 译文；未接线/失败返回空串
         */
        @JavascriptInterface
        fun translateText(text: String, targetLang: String): String {
            if (text.isEmpty()) return ""
            val translator = textTranslator ?: return ""
            return runCatching { translator(text, targetLang) }.getOrElse { e ->
                appendLog("warn", "[translate] failed: ${e.message}")
                ""
            }
        }

        /** [v247] 切换会话（ST `openCharacterChat` 语义）。 */
        @JavascriptInterface
        fun openConversation(conversationId: String): Boolean {
            val opener = conversationOpener ?: return false
            return runCatching { opener(conversationId) }.getOrDefault(false)
        }

        /** 卡内嵌世界书读取（JSR `loadWorldInfo` 语义）。 */
        @JavascriptInterface
        fun getLorebookJson(name: String): String = runCatching { tavernLorebookSupplier?.invoke(name) ?: "{}" }.getOrDefault("{}")

        /** 当前角色卡最小信息（JSR `characters[i].data.extensions.world` 语义）。 */
        @JavascriptInterface
        fun getCharacterJson(): String = runCatching { tavernCharacterSupplier?.invoke() ?: "{}" }.getOrDefault("{}")

        /** [v208] 可用世界书名列表（ST world_names / selected_world_info / world_info）。 */
        @JavascriptInterface
        fun getWorldNamesJson(): String = runCatching { worldNamesSupplier?.invoke() ?: "{}" }.getOrDefault("{}")

        /**
         * [v247 B 组] 全部角色卡（ST `characters[]` 形状）。
         *
         * 返回 `[]` 而不是 `{}`：JSR 侧直接 `characters.map(...)` / `characters.findIndex(...)`，
         * 对象会让 `.map is not a function` 立刻炸。
         */
        @JavascriptInterface
        fun getCharactersJson(): String {
            val supplier = charactersSupplier ?: return "[]"
            return runCatching { supplier() }.getOrElse { "[]" }
        }

        /**
         * [v247 B 组] 人设双表（ST `power_user.personas` + `persona_descriptions`）。
         *
         * 必须始终返回完整骨架：JSR `toPersona()` 直接
         * `{ ...getDefaultDescriptor(), ...power_user.persona_descriptions[avatar_id] }`，
         * 缺 `persona_descriptions` 会 `Cannot convert undefined or null to object`。
         */
        @JavascriptInterface
        fun getPersonasJson(): String {
            val supplier = personasSupplier ?: return EMPTY_PERSONAS_JSON
            return runCatching { supplier() }.getOrElse { EMPTY_PERSONAS_JSON }
        }

        /**
         * [v247 D 组] 当前生效的正则脚本（ST `RegexScriptData[]` 形状）。
         *
         * 返回 `[]` 而不是 `{}`：`getRegexedString()` 会 `for (const script of allRegex)`。
         */
        @JavascriptInterface
        fun getRegexScriptsJson(): String {
            val supplier = regexScriptsSupplier
            val baseJson = if (supplier != null) runCatching { supplier() }.getOrElse { "[]" } else "[]"
            return TavernRuntimeManager.mergeWithManagedRegexScripts(baseJson)
        }

        /** 同步插件注册的托管正则（如 ST-BaiBai-Image / ST-Prompt-Template 写入 extension_settings.regex 的条目）。 */
        @JavascriptInterface
        fun syncManagedRegexScripts(json: String) {
            TavernRuntimeManager.updateManagedRegexScripts(json)
        }

        /**
         * [v247 G 组] 用**宿主同一份**正则引擎处理文本（JSR `formatAsTavernRegexedString` 的落点）。
         *
         * 为什么必须走宿主：JS 侧 `st-compat/regex-engine.js` 是我们自己写的复刻版，
         * 而消息气泡里真正渲染用的是 Kotlin `RegexScriptEngine`（StRegexedText.kt:575）。
         * 两边实现一旦漂移，脚本算出来的文本就和用户看到的不一样 ——
         * 这正是「脚本判定 A、界面上显示 B」这类诡异 bug 的来源。
         *
         * 入参用 ST 的语义命名，内部转成 Kotlin 引擎的参数：
         *  - `placement`：1=USER_INPUT / 2=AI_OUTPUT / 3=SLASH_COMMAND / 5=WORLD_INFO / 6=REASONING
         *  - `destination`：'display' → isMarkdown=true（对齐 engine.js:350）；'prompt' → isPrompt=true
         *  - `depth`：-1 表示不限（ST 用 undefined 表示，JSON 里传 -1）
         *
         * 任何异常都返回原文（脚本拿到原文好过拿到异常）。
         */
        @JavascriptInterface
        fun regexFormatText(
            rawText: String,
            placement: Int,
            destination: String,
            depth: Int,
        ): String {
            val supplier = regexScriptsSupplier ?: return rawText
            return runCatching {
                val scripts = me.rerere.rikkahub.data.st.regex.parseRegexScriptArray(supplier())
                val isDisplay = destination.equals("display", ignoreCase = true)
                val isPrompt = destination.equals("prompt", ignoreCase = true)
                me.rerere.rikkahub.data.st.regex.RegexScriptEngine.getRegexedString(
                    rawString = rawText,
                    scripts = scripts,
                    placement = placement,
                    isMarkdown = isDisplay,
                    isPrompt = isPrompt,
                    depth = depth.takeIf { it >= 0 },
                )
            }.getOrElse { e ->
                appendLog("warn", "[regex] regexFormatText failed: ${e.message}")
                rawText
            }
        }

        /** ST `chat_metadata`（含 variables 与扩展持久化键如 sheets / selected_sheets / sttts_vn_wear）。 */
        @JavascriptInterface
        fun getChatMetadataJson(): String {
            val id = activeConversationId ?: return "{}"
            val base = buildJsonObject {
                put("variables", TavernVariableStore.getChat(id))
            }.toMutableMap()
            val extra = loadConversationPluginState(id).optJSONObject("metadataExtra")
            if (extra != null) {
                val keys = extra.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (k == "variables") continue
                    runCatching {
                        base[k] = kotlinx.serialization.json.Json.parseToJsonElement(
                            org.json.JSONObject.wrap(extra.opt(k))?.let {
                                when (it) {
                                    is org.json.JSONObject -> it.toString()
                                    is org.json.JSONArray -> it.toString()
                                    is String -> org.json.JSONObject.quote(it)
                                    org.json.JSONObject.NULL -> "null"
                                    else -> it.toString()
                                }
                            } ?: "null"
                        )
                    }
                }
            }
            return kotlinx.serialization.json.JsonObject(base).toString()
        }

        @JavascriptInterface
        fun saveChatMetadataExtraJson(extraJson: String): Boolean {
            val id = activeConversationId ?: return false
            return saveChatMetadataExtraForConversationJson(id, extraJson)
        }

        @JavascriptInterface
        fun saveChatMetadataExtraForConversationJson(conversationId: String, extraJson: String): Boolean {
            val targetId = conversationId.trim().ifEmpty { return false }
            val active = activeConversationId
            if (active != null && targetId != active) {
                appendLog("warn", "[plugin-state] rejected stale metadataExtra write for conv=$targetId (active=$active)")
                return false
            }
            return runCatching {
                val parsed = JSONObject(extraJson.ifBlank { "{}" })
                parsed.remove("variables")
                updateConversationPluginState(targetId) { root ->
                    root.put("metadataExtra", parsed)
                }
            }.getOrDefault(false)
        }

        @JavascriptInterface
        fun getMessageExtrasJson(): String {
            val id = activeConversationId ?: return "[]"
            return runCatching {
                loadConversationPluginState(id).optJSONArray("messageExtras")?.toString() ?: "[]"
            }.getOrDefault("[]")
        }

        @JavascriptInterface
        fun saveMessageExtrasJson(extrasArrayJson: String): Boolean {
            val id = activeConversationId ?: return false
            return saveMessageExtrasForConversationJson(id, extrasArrayJson)
        }

        @JavascriptInterface
        fun saveMessageExtrasForConversationJson(conversationId: String, extrasArrayJson: String): Boolean {
            val targetId = conversationId.trim().ifEmpty { return false }
            val active = activeConversationId
            if (active != null && targetId != active) {
                appendLog("warn", "[plugin-state] rejected stale messageExtras write for conv=$targetId (active=$active)")
                return false
            }
            return runCatching {
                val arr = org.json.JSONArray(extrasArrayJson.ifBlank { "[]" })
                updateConversationPluginState(targetId) { root ->
                    root.put("messageExtras", arr)
                }
            }.getOrDefault(false)
        }

        @JavascriptInterface
        fun setStPromptTemplateLoaded(loaded: Boolean) {
            stPromptTemplateLoaded = loaded
            appendLog("info", "[ejs] ST-Prompt-Template active=$loaded (kotlin EjsInputTransformer ${if (loaded) "yields" else "fallback"})")
        }

        /**
         * [v250] ST `oai_settings` / `context.chatCompletionSettings` 的宿主真实值。
         *
         * 返回 ST 形状的 Chat Completion 设置（至少 `chat_completion_source` 与全套
         * `<source>_model` 字段），供运行时 `chatCompletionSettingsStub` 合并覆盖。
         * 未接线时返回 `"{}"`（运行时保持 stub 默认值）。
         */
        @JavascriptInterface
        fun getChatCompletionSettingsJson(): String = runCatching {
            chatCompletionSettingsSupplier?.invoke()?.takeIf { it.isNotBlank() } ?: "{}"
        }.getOrDefault("{}")

        /**
         * [v251] 脚本库面板逐条启停（JS → 宿主）。
         *
         * 写入成功后由宿主侧触发运行时重载，JS 侧无需自己 reload。
         */
        @JavascriptInterface
        fun setTavernScriptEnabled(scriptId: String, enabled: Boolean): Boolean {
            val supplier = tavernScriptToggleSupplier ?: return false
            return runCatching { supplier(scriptId, enabled) }.getOrDefault(false)
        }

        /** ST `extension_settings`（含 variables.global）。 */
        @JavascriptInterface
        fun getSettingsJson(): String {
            return buildJsonObject {
                put(
                    "variables",
                    buildJsonObject {
                        put("global", TavernVariableStore.getGlobal())
                    },
                )
            }.toString()
        }

        /** 消息级变量（JSR `chat[i].variables[swipe]`）：数组套数组，索引对齐消息数组。 */
        @JavascriptInterface
        fun getMessageVariablesJson(): String {
            val id = activeConversationId ?: return "[]"
            return TavernVariableStore.getMessageVars(id).toString()
        }

        @JavascriptInterface
        fun replaceMessageVariables(data: String): Boolean {
            val id = activeConversationId ?: return false
            return runCatching {
                TavernVariableStore.replaceMessageVars(id, json.parseToJsonElement(data))
                true
            }.getOrDefault(false)
        }

        /** JSR `replaceVariables(..., {type:'chat'})` 的持久化落点。 */
        @JavascriptInterface
        fun replaceChatVariables(data: String): Boolean {
            val id = activeConversationId ?: return false
            return runCatching {
                val obj = json.decodeFromString(JsonObject.serializer(), data)
                TavernVariableStore.replaceChat(id, obj)
                true
            }.getOrDefault(false)
        }

        /** JSR `replaceVariables(..., {type:'global'})` 的持久化落点。 */
        @JavascriptInterface
        fun replaceGlobalVariables(data: String): Boolean {
            return runCatching {
                val obj = json.decodeFromString(JsonObject.serializer(), data)
                TavernVariableStore.replaceGlobal(obj)
                true
            }.getOrDefault(false)
        }

        /**
         * JSR `triggerSlash` 语义：在宿主执行一行 STscript，返回管道值。
         * 同步桥（JS 侧自行包装为 Promise）；宿主未接线时返回提示文本。
         */
        @JavascriptInterface
        fun triggerSlash(script: String): String {
            // [v244 BUGFIX D2] 旧实现用 `slashRunner?.invoke(script) ?: "(slash runner not ready)"`，
            // slashRunner 为空时**静默**返回一个字符串。而 JS 侧 st-compat/slash-commands.js 的
            // toExecutionResult 把 "(slash runner not ready)" 判成 isError=true →
            // 第三方扩展（JSR）的 triggerSlash 会 `throw Error(...)` → 卡片 `await triggerSlash('/trigger')`
            // 整条开局链路断掉，日志里却一条都不打。这里必须留痕，否则真机无法定位。
            val runner = slashRunner
            if (runner == null) {
                appendLog(
                    "error",
                    // [v245] 措辞订正：ChatPage 的 onDispose 已经**不再**置空 slashRunner（见 ChatPage.kt 的 E1），
                    // 所以这里的可能原因只剩「本次进程里还没有任何 ChatPage 绑定过」。
                    "[slash] triggerSlash: slashRunner 未接线（本进程内还没有 ChatPage 绑定过 / 从未接线）script='" +
                        script.take(80) + "'",
                )
                return "(slash runner not ready)"
            }
            val prevInBridge = inJavaBridgeCall.get() == true
            inJavaBridgeCall.set(true)
            activeJavaBridgeBlockingCalls.incrementAndGet()
            return try {
                runner.invoke(script)
            } catch (e: Exception) {
                appendLog("error", "[slash] triggerSlash failed: ${e.message}")
                "(slash error: ${e.message})"
            } finally {
                activeJavaBridgeBlockingCalls.decrementAndGet()
                inJavaBridgeCall.set(prevInBridge)
            }
        }

        /**
         * 静默生成专用桥：直接传递 prompt、raw（是否不含聊天历史）与可选 systemPrompt，
         * 避免通过 `triggerSlash('/gen ' + prompt)` 拼接导致 prompt 含 `|` 时被误切分为多段命令。
         */
        @JavascriptInterface
        fun generateQuiet(prompt: String, raw: Boolean, systemPrompt: String): String {
            if (prompt.isBlank()) return ""
            val qg = quietGenerator
            if (qg != null) {
                val prevInBridge = inJavaBridgeCall.get() == true
                inJavaBridgeCall.set(true)
                activeJavaBridgeBlockingCalls.incrementAndGet()
                return try {
                    runCatching { qg.invoke(prompt, raw, systemPrompt) }.getOrDefault("")
                } finally {
                    activeJavaBridgeBlockingCalls.decrementAndGet()
                    inJavaBridgeCall.set(prevInBridge)
                }
            }
            val escapedPrompt = prompt.replace("\\", "\\\\").replace("\"", "\\\"")
            val cmd = if (raw) {
                val sysPart = if (systemPrompt.isNotBlank()) {
                    val escapedSys = systemPrompt.replace("\\", "\\\\").replace("\"", "\\\"")
                    "system=\"$escapedSys\" "
                } else ""
                "/genraw ${sysPart}\"$escapedPrompt\""
            } else {
                "/gen \"$escapedPrompt\""
            }
            return triggerSlash(cmd)
        }

        /** 读取 `character` / `preset` / `script` 等独立作用域变量 JSON。 */
        @JavascriptInterface
        fun getScopedVariablesJson(scopeKey: String): String {
            if (scopeKey.isBlank()) return "{}"
            return TavernVariableStore.getScoped(scopeKey).toString()
        }

        /** 写入 `character` / `preset` / `script` 等独立作用域变量 JSON。 */
        @JavascriptInterface
        fun replaceScopedVariables(scopeKey: String, data: String): Boolean {
            if (scopeKey.isBlank()) return false
            return runCatching {
                val obj = json.decodeFromString(JsonObject.serializer(), data)
                TavernVariableStore.replaceScoped(scopeKey, obj)
                true
            }.getOrDefault(false)
        }

        /** JSR `createOrReplaceWorldbook(name, entries)` 宿主桥。 */
        @JavascriptInterface
        fun createOrReplaceLorebook(bookName: String, entriesJson: String): Boolean =
            dispatchLorebookCreate(bookName, entriesJson, replaceIfExists = true)

        /** JSR `createWorldbook(name, entries)` / `createLorebook(name, entries)` 宿主桥。 */
        @JavascriptInterface
        fun createLorebook(bookName: String, entriesJson: String): Boolean =
            dispatchLorebookCreate(bookName, entriesJson, replaceIfExists = false)

        /** JSR `deleteWorldbook(name)` / `deleteLorebook(name)` 宿主桥。 */
        @JavascriptInterface
        fun deleteLorebook(bookName: String): Boolean =
            dispatchLorebookDelete(bookName)

        /** JSR `setChatLorebook` / `rebindCharWorldbooks` / `rebindGlobalWorldbooks` 宿主桥。 */
        @JavascriptInterface
        fun rebindLorebooks(scope: String, namesJson: String): Boolean =
            dispatchLorebookRebind(scope, namesJson)

        /** JS `SlashCommandParser` 自定义命令执行结果回传（JS → Kotlin）。 */
        @JavascriptInterface
        fun onSlashResult(seq: Long, jsonRes: String) {
            try {
                pendingSlash.remove(seq)?.complete(jsonRes)
            } catch (e: Exception) {
                appendLog("error", "[slash-js] onSlashResult failed: ${e.message}")
            }
        }

        /** JS `registerFunctionTool` 函数工具执行结果回传（JS → Kotlin）。 */
        @JavascriptInterface
        fun onFunctionToolResult(seq: Long, jsonRes: String) {
            try {
                pendingFunctionTools.remove(seq)?.complete(jsonRes)
            } catch (e: Exception) {
                appendLog("error", "[tools-js] onFunctionToolResult failed: ${e.message}")
            }
        }

        /**
         * [v241] JSR `injectPrompts(prompts, { once })`：登记注入提示词（会话作用域）。
         *
         * 载荷 = JSR `InjectionPrompt[]` 的 JSON；字段：id / position('in_chat'|'none') / depth /
         * role / content / should_scan / once。解析失败返回 false（不把异常抛进 JS）。
         */
        @JavascriptInterface
        fun injectPrompts(jsonText: String): Boolean {
            val conversationId = activeConversationId ?: return false
            return runCatching {
                val arr = json.parseToJsonElement(jsonText) as? JsonArray ?: return false
                val prompts = arr.mapNotNull { element ->
                    val obj = element as? JsonObject ?: return@mapNotNull null
                    val id = obj["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    if (id.isEmpty()) return@mapNotNull null
                    InjectedPromptStore.InjectedPrompt(
                        id = id,
                        position = obj["position"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
                            ?.takeIf { it == "none" } ?: "in_chat",
                        depth = obj["depth"]?.jsonPrimitive?.contentOrNull?.trim()?.toIntOrNull()
                            ?.coerceAtLeast(0) ?: 0,
                        role = obj["role"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase() ?: "system",
                        content = obj["content"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        shouldScan = obj["shouldScan"]?.jsonPrimitive?.contentOrNull?.trim()
                            ?.equals("true", ignoreCase = true) == true,
                        once = obj["once"]?.jsonPrimitive?.contentOrNull?.trim()
                            ?.equals("true", ignoreCase = true) == true,
                        hasFilter = obj["hasFilter"]?.jsonPrimitive?.contentOrNull?.trim()
                            ?.equals("true", ignoreCase = true) == true,
                        filterPassed = obj["filterPassed"]?.jsonPrimitive?.contentOrNull?.trim()
                            ?.let { !it.equals("false", ignoreCase = true) } ?: true,
                    )
                }
                InjectedPromptStore.inject(conversationId, prompts)
                appendLog("info", "[jsr] injectPrompts n=${prompts.size}")
                true
            }.getOrDefault(false)
        }

        /**
         * JSR `injectPrompts` 动态 `filter` 回调求值结果同步：`{"id1": true, "id2": false}`。
         */
        @JavascriptInterface
        fun updateInjectFilterResults(resultsJson: String): Boolean {
            val conversationId = activeConversationId ?: return false
            return runCatching {
                val obj = json.parseToJsonElement(resultsJson) as? JsonObject ?: return false
                val map = mutableMapOf<String, Boolean>()
                obj.forEach { (k, v) ->
                    val b = (v as? JsonPrimitive)?.contentOrNull?.trim()?.equals("true", ignoreCase = true) == true
                    map[k] = b
                }
                InjectedPromptStore.updateFilterResults(conversationId, map)
                true
            }.getOrDefault(false)
        }

        /** [v241] JSR `uninjectPrompts(ids)`：按 id 移除注入（载荷 = id 字符串数组 JSON）。 */
        @JavascriptInterface
        fun uninjectPrompts(idsJson: String): Boolean {
            val conversationId = activeConversationId ?: return false
            return runCatching {
                val arr = json.parseToJsonElement(idsJson) as? JsonArray ?: return false
                val ids = arr.mapNotNull {
                    (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { id -> id.isNotEmpty() }
                }
                InjectedPromptStore.uninject(conversationId, ids)
                true
            }.getOrDefault(false)
        }

        @JavascriptInterface
        fun saveChat() {
            // 变量写入已自带去抖持久化；此处为 JSR 语义兼容。
        }

        /**
         * JSR `setChatMessages` / MVU `saveChat` 写路径：
         * JS 侧聊天记录内容变更（swipes / swipe_id / mes / is_system / name）回写宿主。
         */
        @JavascriptInterface
        fun updateChatMessages(jsonText: String): Boolean {
            return try {
                val updater = chatUpdater
                if (updater == null) {
                    appendLog("warn", "[chat] updateChatMessages: chatUpdater not wired")
                    false
                } else {
                    updater.invoke(jsonText)
                    true
                }
            } catch (e: Exception) {
                appendLog("error", "[chat] updateChatMessages failed: ${e.message}")
                false
            }
        }

        @JavascriptInterface
        fun closeFloatingWindow(target: String, hideForChat: Boolean): Boolean {
            return closeFloatingWindowFromJs(target, hideForChat)
        }

        /** JS 浮窗校验结果回执：ok=false 时 UI 显示明确错误，不再把 compatDom 兜底当成目标。 */
        @JavascriptInterface
        fun onFloatingTargetResult(target: String, ok: Boolean, reason: String) {
            reportFloatingTargetResult(target, ok, reason)
        }

        /** 面板 → 宿主命令的统一入口（发送 / slash / 事件 / 停止生成等），结果经广播回 panel。 */
        @JavascriptInterface
        fun panelCommand(payloadJson: String): Boolean {
            return dispatchPanelCommand(payloadJson)
        }

        /** 面板事件转发到主运行时（避免 panel 独立 eventSource realm 丢失事件）。 */
        @JavascriptInterface
        fun emitHostEvent(name: String, payloadJson: String) {
            fireEvent(name, payloadJson)
        }

        /** [v214] JSR/面板世界书写回：entriesJson = [{uid,disable},...] 整本书补丁。 */
        @JavascriptInterface
        fun updateLorebookEntries(bookName: String, entriesJson: String): Boolean =
            dispatchLorebookUpdate(bookName, entriesJson)

        /** [v214] 面板表单发送：把文本作为普通用户消息发送。 */
        @JavascriptInterface
        fun sendUserMessage(text: String): Boolean = dispatchUserMessage(text)

        /** JS `SillyTavern.getContext().stopGeneration()` / `stopGeneration()` 宿主桥。 */
        @JavascriptInterface
        fun stopGeneration(): Boolean = dispatchStopGeneration()

        /**
         * [v243 BUGFIX A2] JS `createChatMessages` 的宿主桥：把楼层**插入**当前会话（不触发生成）。
         *
         * 真机取证（tavern-runtime.log 2026-10-13 10:00:59）：
         *   [error] [百合花期] opening submit failed ReferenceError: createChatMessages is not defined
         * 卡脚本 `createChatMessages([{role:'user',name,message}])` 是 JSR 裸全局 API；
         * rikkaST 从来没提供过它 —— 这一步抛异常后整条开局链路（含随后的 /trigger）中断。
         */
        @JavascriptInterface
        fun insertChatMessages(jsonText: String): Boolean {
            val inserter = chatInserter ?: run {
                appendLog("warn", "[chat] insertChatMessages: inserter not wired")
                return false
            }
            return try {
                inserter(jsonText)
            } catch (e: Exception) {
                appendLog("error", "[chat] insertChatMessages failed: ${e.message}")
                false
            }
        }

        /** JSR `deleteChatMessages(messageIds)` 的宿主桥：按 0 基楼层下标数组同步删除。 */
        @JavascriptInterface
        fun deleteChatMessages(idsJson: String): Boolean {
            val deleter = chatDeleter ?: run {
                appendLog("warn", "[chat] deleteChatMessages: deleter not wired")
                return false
            }
            return try {
                deleter(idsJson)
            } catch (e: Exception) {
                appendLog("error", "[chat] deleteChatMessages failed: ${e.message}")
                false
            }
        }

        /**
         * [v243 BUGFIX A3] JS `createWorldbookEntries` 等 JSR 世界书写入 API 的宿主桥。
         *
         * 真机取证（tavern-runtime.log 2026-10-13 10:00:59）：
         *   toast "用户设定未能写入世界书：当前酒馆助手不支持世界书接口"
         * 该卡的能力探测要求 `createWorldbookEntries` 存在 —— 此前缺失 → 探测直接失败。
         */
        @JavascriptInterface
        fun upsertLorebookEntries(bookName: String, payloadJson: String): Boolean {
            val upserter = lorebookUpserter ?: run {
                appendLog("warn", "[lorebook] upsertLorebookEntries: upserter not wired (name='$bookName')")
                return false
            }
            val ok = try {
                upserter(bookName, payloadJson)
            } catch (e: Exception) {
                appendLog("error", "[lorebook] upsertLorebookEntries failed: ${e.message}")
                false
            }
            appendLog("info", "[lorebook] upsertLorebookEntries name='$bookName' ok=$ok")
            return ok
        }

        @JavascriptInterface
        fun saveMetadataDebounced() = saveChat()

        @JavascriptInterface
        fun saveSettingsDebounced() {
            TavernVariableStore.flushNow()
        }

                /** 第三方扩展装载列表（runtime 启动时注入 script/link 用；supplier 未挂载时直接扫描磁盘目录兜底）。 */
        @JavascriptInterface
        fun getThirdPartyExtensionsJson(): String {
            thirdPartyExtensionsSupplier?.invoke()?.takeIf { it.isNotBlank() && it != "[]" }?.let { return it }
            val ctx = appContext ?: return thirdPartyExtensionsSupplier?.invoke() ?: "[]"
            return runCatching {
                val list = me.rerere.rikkahub.data.st.extensions.listExtensions(ctx)
                me.rerere.rikkahub.data.st.extensions.buildRuntimeExtensionsJson(list, emptySet())
            }.getOrDefault("[]")
        }

        /** 专供扩展设置页（extension-settings.html?ext=...）使用：直接从磁盘扫描全部已安装扩展，不受启停过滤或页面切换竞态影响。 */
        @JavascriptInterface
        fun getAllThirdPartyExtensionsJson(): String {
            val ctx = appContext ?: return getThirdPartyExtensionsJson()
            val now = System.currentTimeMillis()
            val cached = cachedAllThirdPartyExtJson
            if (cached != null && now - cachedAllThirdPartyExtAtMs in 0L..2000L) {
                return cached
            }
            return runCatching {
                val list = me.rerere.rikkahub.data.st.extensions.listExtensions(ctx)
                val built = me.rerere.rikkahub.data.st.extensions.buildRuntimeExtensionsJson(list, emptySet())
                cachedAllThirdPartyExtJson = built
                cachedAllThirdPartyExtAtMs = now
                built
            }.getOrDefault(cached ?: getThirdPartyExtensionsJson())
        }

        /** 第三方扩展设置（extension_settings 非 variables 部分）。 */
        @JavascriptInterface
        fun getThirdPartySettingsJson(): String = runCatching { thirdPartySettingsSupplier?.invoke() ?: "{}" }.getOrDefault("{}")

        /** 第三方扩展设置回写（JS 侧 saveSettingsDebounced 调用时携带全量 JSON）。 */
        @JavascriptInterface
        fun saveThirdPartySettings(jsonText: String) {
            try {
                thirdPartySettingsSaver?.invoke(jsonText)
            } catch (e: Exception) {
                appendLog("error", "[ext] saveThirdPartySettings failed: ${e.message}")
            }
        }

        @JavascriptInterface
        fun log(level: String, message: String) {
            appendLog(level, message)
        }

        /** JS 侧事件上抛（script_ready / variable_updated / mvu_ready…）。 */
        @JavascriptInterface
        fun emitEvent(name: String, payloadJson: String) {
            if (name == "macros_updated") {
                try {
                    val obj = org.json.JSONObject(payloadJson)
                    val out = LinkedHashMap<String, Pair<String, String>>()
                    for (key in obj.keys()) {
                        val e = obj.optJSONObject(key) ?: continue
                        out[key] = Pair(e.optString("type"), e.optString("value"))
                    }
                    macrosRegistry.set(out)
                } catch (e: Exception) {
                    appendLog("error", "[macros] snapshot parse failed: ${e.message}")
                }
            } else if (name == "js_slash_commands_updated") {
                try {
                    val arr = org.json.JSONArray(payloadJson)
                    val names = mutableListOf<String>()
                    for (i in 0 until arr.length()) {
                        val cmdName = arr.optString(i, "").trim().lowercase()
                        if (cmdName.isNotEmpty()) names.add(cmdName)
                    }
                    updateRegisteredJsSlashCommands(names)
                } catch (e: Exception) {
                    appendLog("error", "[slash] js_slash_commands_updated parse failed: ${e.message}")
                }
            } else if (name == "js_function_tools_updated") {
                try {
                    val arr = org.json.JSONArray(payloadJson)
                    val specs = mutableListOf<JsFunctionToolSpec>()
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val toolName = o.optString("name", "").trim()
                        if (toolName.isEmpty()) continue
                        specs += JsFunctionToolSpec(
                            name = toolName,
                            displayName = o.optString("displayName", toolName).ifBlank { toolName },
                            description = o.optString("description", ""),
                            parametersJson = o.optJSONObject("parameters")?.toString()
                                ?: o.optString("parameters", "{}").ifBlank { "{}" },
                            stealth = o.optBoolean("stealth", false),
                        )
                    }
                    updateRegisteredJsFunctionTools(specs)
                } catch (e: Exception) {
                    appendLog("error", "[tools] js_function_tools_updated parse failed: ${e.message}")
                }
            }
            appendLog("js-event", "$name $payloadJson")
            handleJsLifecycleEvent(name, payloadJson)
            if (name == "js_result") publishJsResult(payloadJson)
            onJsEvent?.invoke(name, payloadJson)
        }

        /** 轻量变量宏（getvar/getglobalvar/setvar）——第一版在 JS 侧做，Kotlin 提供数据。 */
        @JavascriptInterface
        fun getLocalVariableJson(): String {
            val id = activeConversationId ?: return "{}"
            return TavernVariableStore.getChat(id).toString()
        }

        @JavascriptInterface
        fun getGlobalVariableJson(): String {
            return TavernVariableStore.getGlobal().toString()
        }
        /** 脚本按钮上报（JSR 语义）：JS 侧按钮集/可见性变更时推送。 */
        @JavascriptInterface
        fun onScriptButtons(json: String) {
            try {
                val arr = org.json.JSONArray(json)
                val list = ArrayList<TavernScriptButton>(arr.length())
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val name = obj.optString("name", "")
                    if (name.isEmpty()) continue
                    list.add(
                        TavernScriptButton(
                            scriptId = obj.optString("scriptId", ""),
                            scriptName = obj.optString("scriptName", ""),
                            name = name,
                            event = obj.optString("event", ""),
                        )
                    )
                }
                scriptButtonsFlow.value = list
                appendLog("debug", "[buttons] onScriptButtons ok: n=${list.size} [${list.joinToString(",") { it.scriptId + ":" + it.name }}]")
            } catch (e: Exception) {
                appendLog("error", "[buttons] onScriptButtons parse failed: ${e.message}")
            }
        }

        /** EJS 批量渲染结果回传（JS → Kotlin；完成对应 seq 的挂起等待）。 */
        @JavascriptInterface
        fun onEjsResult(seq: Long, jsonRes: String) {
            try {
                pendingEjs.remove(seq)?.complete(jsonRes)
            } catch (e: Exception) {
                appendLog("error", "[ejs] onEjsResult failed: ${e.message}")
            }
        }

        /** [v234 S2] 函数宏批量执行结果回传（JS → Kotlin）。 */
        @JavascriptInterface
        fun onMacrosResult(seq: Long, jsonRes: String) {
            try {
                pendingMacros.remove(seq)?.complete(jsonRes)
            } catch (e: Exception) {
                appendLog("error", "[macros] onMacrosResult failed: ${e.message}")
            }
        }

        /** [v211] 生成管线钩子结果回传（JS → Kotlin；完成对应 seq 的挂起等待）。 */
        @JavascriptInterface
        fun onGenerationHooksResult(seq: Long, jsonRes: String) {
            try {
                pendingGenHooks.remove(seq)?.complete(jsonRes)
            } catch (e: Exception) {
                appendLog("error", "[gen-hooks] onGenerationHooksResult failed: ${e.message}")
            }
        }

        /** SPreset FinalRequestProcessing 执行完成回调（JS → Kotlin）。 */
        @JavascriptInterface
        fun onSpresetFinalRequestResult(seq: Long, jsonRes: String) {
            try {
                pendingSpresetFrp.remove(seq)?.complete(jsonRes)
            } catch (e: Exception) {
                appendLog("error", "[spreset-frp] onSpresetFinalRequestResult failed: ${e.message}")
            }
        }

        /** 动态注入提示词异步 filter 求值完成回调（JS → Kotlin）。 */
        @JavascriptInterface
        fun onInjectFiltersEvaluated(seq: Long) {
            try {
                pendingFilterEvals.remove(seq)?.complete(Unit)
            } catch (_: Exception) {
            }
        }

        // ==================== [v229 A1] JSR 生成兼容桥 ====================

        /** 同步：可用模型列表 + 当前模型（JSR `getModelList`）。 */
        @JavascriptInterface
        fun chatCompletionStatus(): String = TavernRuntimeManager.chatCompletionStatus()

        /** 同步：带请求体的模型探测（兼容 ST-BaiBai-Image 等传 reverse_proxy/custom_url/proxy_password）。 */
        @JavascriptInterface
        fun chatCompletionStatusWithBody(bodyJson: String): String =
            TavernRuntimeManager.chatCompletionStatus(bodyJson)

        /** 起一条流（JS 侧立即返回；结果经 `__rikkaApiChunk` / `__rikkaApiFinish` 回推）。 */
        @JavascriptInterface
        fun chatCompletionStart(reqId: String?, bodyJson: String) {
            TavernRuntimeManager.startChatCompletionStream(reqId, bodyJson)
        }

        /** SSE 流结束或主动取消（真正取消底层协程 Job 并释放连接）。 */
        @JavascriptInterface
        fun chatCompletionCancel(reqId: String?) {
            TavernRuntimeManager.cancelChatCompletionStream(reqId)
        }

        /** 通道自检（真机取证用）。 */
        @JavascriptInterface
        fun chatCompletionProbe(): String = TavernRuntimeManager.chatCompletionError("probe")

        // ==================== [ST 1.19.0] MessageFormatter & 用户文件/图片 & 共享 Node.js 桥 ====================

        @JavascriptInterface
        fun onMessageFormatterHooksChanged(active: Boolean) {
            updateMessageFormatterHooksState(active)
        }

        @JavascriptInterface
        fun onMessageFormatterStageResult(seq: Long, resultText: String) {
            try {
                pendingFormatterStages.remove(seq)?.complete(resultText)
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        fun writeUserFileBase64(name: String, base64Data: String): String {
            val ctx = appContext ?: return ""
            val safeName = name.trim().replace(Regex("[^a-zA-Z0-9._\u4e00-\u9fa5-]"), "_").takeIf { it.isNotEmpty() && it != "." && it != ".." } ?: return ""
            return runCatching {
                val dir = File(ctx.filesDir, "tavern-user/files").apply { mkdirs() }
                val file = File(dir, safeName)
                val cleanB64 = base64Data.substringAfter("base64,", base64Data)
                val bytes = java.util.Base64.getMimeDecoder().decode(cleanB64)
                file.writeBytes(bytes)
                "/user/files/$safeName"
            }.getOrDefault("")
        }

        @JavascriptInterface
        fun readUserFileJson(name: String): String {
            val ctx = appContext ?: return JSONObject().put("exists", false).toString()
            val safeName = name.trim().replace(Regex("[^a-zA-Z0-9._\u4e00-\u9fa5-]"), "_").takeIf { it.isNotEmpty() && it != "." && it != ".." }
                ?: return JSONObject().put("exists", false).toString()
            val file = File(ctx.filesDir, "tavern-user/files/$safeName")
            if (!file.isFile) return JSONObject().put("exists", false).toString()
            return runCatching {
                val b64 = java.util.Base64.getEncoder().encodeToString(file.readBytes())
                JSONObject().apply {
                    put("exists", true)
                    put("name", safeName)
                    put("mime", mimeOf(safeName))
                    put("base64", b64)
                }.toString()
            }.getOrElse { JSONObject().put("exists", false).toString() }
        }

        @JavascriptInterface
        fun deleteUserFile(name: String): Boolean {
            val ctx = appContext ?: return false
            val safeName = name.trim().replace(Regex("[^a-zA-Z0-9._\u4e00-\u9fa5-]"), "_").takeIf { it.isNotEmpty() && it != "." && it != ".." } ?: return false
            val file = File(ctx.filesDir, "tavern-user/files/$safeName")
            return runCatching { file.delete() }.getOrDefault(false)
        }

        @JavascriptInterface
        fun writeUserImageBase64(folder: String, filename: String, base64Data: String): String {
            val ctx = appContext ?: return ""
            val safeFolder = folder.trim().replace(Regex("[^a-zA-Z0-9._\u4e00-\u9fa5-]"), "_").ifBlank { "default" }
            val safeFile = filename.trim().replace(Regex("[^a-zA-Z0-9._\u4e00-\u9fa5-]"), "_").takeIf { it.isNotEmpty() && it != "." && it != ".." } ?: return ""
            return runCatching {
                val dir = File(ctx.filesDir, "tavern-user/images/$safeFolder").apply { mkdirs() }
                val file = File(dir, safeFile)
                val cleanB64 = base64Data.substringAfter("base64,", base64Data)
                val bytes = java.util.Base64.getMimeDecoder().decode(cleanB64)
                file.writeBytes(bytes)
                "/user/images/$safeFolder/$safeFile"
            }.getOrDefault("")
        }

        @JavascriptInterface
        fun listUserImageFoldersJson(): String = runCatching {
            val ctx = appContext ?: return@runCatching "[]"
            val root = File(ctx.filesDir, "tavern-user/images")
            if (!root.isDirectory) return@runCatching "[]"
            val arr = org.json.JSONArray()
            root.listFiles()
                ?.filter { it.isDirectory && !it.name.startsWith(".") }
                ?.sortedBy { it.name.lowercase(Locale.ROOT) }
                ?.forEach { d -> arr.put(d.name) }
            arr.toString()
        }.getOrDefault("[]")

        @JavascriptInterface
        fun listUserImageNamesJson(folder: String, sortField: String, sortOrder: String): String = runCatching {
            val ctx = appContext ?: return@runCatching "[]"
            val safeFolder = folder.trim().replace(Regex("[^a-zA-Z0-9._\u4e00-\u9fa5-]"), "_").ifBlank { "default" }
            val dir = File(ctx.filesDir, "tavern-user/images/$safeFolder")
            if (!dir.isDirectory) return@runCatching "[]"
            val files = dir.listFiles()?.filter { it.isFile }.orEmpty()
            val ascending = sortOrder.equals("asc", ignoreCase = true)
            val sorted = when (sortField.lowercase(Locale.ROOT)) {
                "name" -> if (ascending) files.sortedBy { it.name.lowercase(Locale.ROOT) } else files.sortedByDescending { it.name.lowercase(Locale.ROOT) }
                else -> if (ascending) files.sortedBy { it.lastModified() } else files.sortedByDescending { it.lastModified() }
            }
            val arr = org.json.JSONArray()
            sorted.forEach { f -> arr.put(f.name) }
            arr.toString()
        }.getOrDefault("[]")

        @JavascriptInterface
        fun listUserImagesJson(folder: String): String = runCatching {
            val ctx = appContext ?: return@runCatching "[]"
            val safeFolder = folder.trim().replace(Regex("[^a-zA-Z0-9._\u4e00-\u9fa5-]"), "_").ifBlank { "default" }
            val dir = File(ctx.filesDir, "tavern-user/images/$safeFolder")
            if (!dir.isDirectory) return@runCatching "[]"
            val arr = org.json.JSONArray()
            dir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() }?.forEach { f ->
                arr.put("/user/images/$safeFolder/${f.name}")
            }
            arr.toString()
        }.getOrDefault("[]")

        @JavascriptInterface
        fun deleteUserImage(relPath: String): Boolean {
            val ctx = appContext ?: return false
            val allowedRoot = runCatching { File(ctx.filesDir, "tavern-user/images").canonicalFile }.getOrNull() ?: return false
            val target = runCatching { File(allowedRoot, relPath.removePrefix("/")).canonicalFile }.getOrNull() ?: return false
            if (!target.path.startsWith(allowedRoot.path + File.separator)) return false
            return runCatching { target.delete() }.getOrDefault(false)
        }

        @JavascriptInterface
        fun nodePluginHttpRequestAsync(
            reqId: String,
            method: String,
            pathWithQuery: String,
            headersJson: String,
            body: String,
        ) {
            TavernNodeServiceManager.dispatchPluginHttpRequestAsync(
                context = appContext,
                reqId = reqId,
                method = method,
                pathWithQuery = pathWithQuery,
                headersJson = headersJson,
                body = body,
                assistantId = activeAssistantId,
                conversationId = activeConversationId,
            ) { respJson ->
                eval(
                    "window.__rikkaNodeHttpCallback && window.__rikkaNodeHttpCallback(" +
                        JSONObject.quote(reqId) + "," +
                        JSONObject.quote(respJson) + ");",
                )
            }
        }

        @JavascriptInterface
        fun nodePluginHttpAbort(reqId: String) {
            TavernNodeServiceManager.abortPluginHttpRequest(reqId)
        }

        @JavascriptInterface
        fun proxyHttpRequestAsync(
            reqId: String,
            method: String,
            targetUrl: String,
            headersJson: String,
            body: String,
        ) {
            dispatchProxyHttpRequestAsync(reqId, method, targetUrl, headersJson, body)
        }

        @JavascriptInterface
        fun proxyHttpAbort(reqId: String) {
            abortProxyHttpRequest(reqId)
        }

        @JavascriptInterface
        fun getImageGenerationStatusJson(): String {
            return queryImageGenerationStatusJson()
        }

        @JavascriptInterface
        fun generateImageFromJsAsync(reqId: String, bodyJson: String) {
            dispatchJsImageGenerationAsync(reqId, bodyJson)
        }

        @JavascriptInterface
        fun cancelImageGenerationFromJs(reqId: String) {
            cancelJsImageGeneration(reqId)
        }

        /**
         * [ST 1.19 P0] JS `substituteParams` / `substituteParamsExtended` 同步宏桥：
         * 直接调用 Kotlin 原生 `MacroEngine.evaluate`，支持全部 82+ 具名宏与 `TavernVariableStore` 读写。
         */
        @JvmOverloads
        @JavascriptInterface
        fun substituteParams(text: String, contextJson: String = "{}"): String {
            return evaluateMacrosFromJs(text, contextJson)
        }

        /**
         * [ST 1.19 P0] JS `getWorldInfoPrompt` 同步世界书扫描桥（只读，不修改粘性/冷却状态）。
         */
        @JavascriptInterface
        fun getWorldInfoPrompt(
            chatJson: String,
            maxContext: Int,
            isDryRun: Boolean,
            globalScanDataJson: String,
        ): String {
            return evaluateWorldInfoFromJs(
                chatJson = chatJson,
                maxContext = maxContext,
                isDryRun = isDryRun,
                globalScanDataJson = globalScanDataJson,
            )
        }

        /**
         * [ST 1.19 P0] JS `checkWorldInfo` 同步世界书激活检查桥（返回完整 8 键 + found + allActivatedEntries JSON）。
         */
        @JavascriptInterface
        fun checkWorldInfo(
            chatJson: String,
            maxContext: Int,
            isDryRun: Boolean,
            globalScanDataJson: String,
        ): String {
            return evaluateWorldInfoFromJs(
                chatJson = chatJson,
                maxContext = maxContext,
                isDryRun = isDryRun,
                globalScanDataJson = globalScanDataJson,
            )
        }
    }

    /**
     * 供 JS 桥与单元测试直接调用的同步宏展开实现。
     */
    internal fun evaluateMacrosFromJs(text: String, contextJson: String = "{}"): String {
        if (text.isEmpty() || (!text.contains("{{") && !text.contains("<USER>", ignoreCase = true) && !text.contains("<CHAR>", ignoreCase = true) && !text.contains("<BOT>", ignoreCase = true))) {
            return text
        }
        return runCatching {
            me.rerere.rikkahub.data.st.macro.MacroDefinitions.registerAll()
            // [v247] 用 kotlinx.serialization 而不是 org.json.JSONObject：
            // org.json 在 JVM 单元测试里是 Android stub（optString 恒返回 null），
            // 会导致 {{user}}/{{char}} 在测试里永远是 User/Assistant —— 这是测试环境假阳性，
            // 但换成 kotlinx 后 JVM 与 Android 行为一致，测试才真正有效。
            val ctxObj: kotlinx.serialization.json.JsonObject? = runCatching {
                kotlinx.serialization.json.Json.parseToJsonElement(contextJson.ifBlank { "{}" })
                    as? kotlinx.serialization.json.JsonObject
            }.getOrNull()
            fun ctxStr(key: String): String? =
                (ctxObj?.get(key) as? kotlinx.serialization.json.JsonPrimitive)
                    ?.takeIf { it !is kotlinx.serialization.json.JsonNull }
                    ?.contentOrNull
                    ?.takeIf { it.isNotEmpty() }
            val ast = activeAssistant
            val tav = ast?.tavernData
            val userName = ctxStr("name1") ?: "User"
            val charName = ctxStr("name2")
                ?: tav?.nickname?.takeIf { it.isNotBlank() }
                ?: ast?.name?.takeIf { it.isNotBlank() }
                ?: "Assistant"
            val groupName = ctxStr("group") ?: ""
            val originalText = ctxStr("original") ?: ""
            val convId = activeConversationId
            val localStore = object : me.rerere.rikkahub.data.st.macro.MacroVariableStore {
                private val key = convId ?: "__st_js_local__"
                override fun get(name: String): String? = TavernVariableStore.macroGet(key, name)
                override fun has(name: String): Boolean = TavernVariableStore.macroHas(key, name)
                override fun set(name: String, value: String) = TavernVariableStore.macroSet(key, name, value)
                override fun del(name: String) = TavernVariableStore.macroDelete(key, name)
                override fun inc(name: String): String = TavernVariableStore.macroInc(key, name)
                override fun dec(name: String): String = TavernVariableStore.macroDec(key, name)
                override fun add(name: String, value: String) { TavernVariableStore.macroAdd(key, name, value) }
                override fun getAtKey(name: String, key: String): String? =
                    me.rerere.rikkahub.data.st.macro.MacroVarKeyOps.getAtKey(TavernVariableStore.macroGet(this.key, name), key)
                override fun setAtKey(name: String, key: String, value: String) {
                    val next = me.rerere.rikkahub.data.st.macro.MacroVarKeyOps.setAtKey(TavernVariableStore.macroGet(this.key, name), key, value)
                    TavernVariableStore.macroSet(this.key, name, next)
                }
            }
            val globalStore = object : me.rerere.rikkahub.data.st.macro.MacroVariableStore {
                override fun get(name: String): String? = TavernVariableStore.macroGet(null, name)
                override fun has(name: String): Boolean = TavernVariableStore.macroHas(null, name)
                override fun set(name: String, value: String) = TavernVariableStore.macroSet(null, name, value)
                override fun del(name: String) = TavernVariableStore.macroDelete(null, name)
                override fun inc(name: String): String = TavernVariableStore.macroInc(null, name)
                override fun dec(name: String): String = TavernVariableStore.macroDec(null, name)
                override fun add(name: String, value: String) { TavernVariableStore.macroAdd(null, name, value) }
                override fun getAtKey(name: String, key: String): String? =
                    me.rerere.rikkahub.data.st.macro.MacroVarKeyOps.getAtKey(TavernVariableStore.macroGet(null, name), key)
                override fun setAtKey(name: String, key: String, value: String) {
                    val next = me.rerere.rikkahub.data.st.macro.MacroVarKeyOps.setAtKey(TavernVariableStore.macroGet(null, name), key, value)
                    TavernVariableStore.macroSet(null, name, next)
                }
            }
            val dynMacros = LinkedHashMap<String, me.rerere.rikkahub.data.st.macro.DynamicMacro>()
            for ((mName, entry) in macrosRegistry.get()) {
                val lower = mName.lowercase()
                if (me.rerere.rikkahub.data.st.macro.MacroRegistry.hasMacro(lower)) continue
                if (entry.first != "function") {
                    dynMacros[lower] = me.rerere.rikkahub.data.st.macro.DynamicMacro.Value(entry.second)
                }
            }
            val chatMessages = runCatching {
                val rawChat = chatJsonSupplier?.invoke().orEmpty()
                if (rawChat.isBlank() || rawChat == "[]") emptyList()
                else {
                    val arr = org.json.JSONArray(rawChat)
                    (0 until arr.length()).mapNotNull { idx ->
                        val o = arr.optJSONObject(idx) ?: return@mapNotNull null
                        me.rerere.rikkahub.data.st.macro.MacroChatMessage(
                            text = o.optString("mes", ""),
                            isUser = o.optBoolean("is_user", false),
                            isSystem = o.optBoolean("is_system", false),
                            currentSwipeId = o.optInt("swipe_id", 0) + 1,
                        )
                    }
                }
            }.getOrDefault(emptyList())
            val env = me.rerere.rikkahub.data.st.macro.MacroEnv(
                names = me.rerere.rikkahub.data.st.macro.MacroEnv.Names(
                    user = userName,
                    char = charName,
                    group = groupName,
                    groupNotMuted = groupName,
                    notChar = userName,
                ),
                character = me.rerere.rikkahub.data.st.macro.MacroEnv.CharacterInfo(
                    charPrompt = tav?.systemPrompt.orEmpty(),
                    charInstruction = tav?.postHistoryInstructions.orEmpty(),
                    description = tav?.description.orEmpty(),
                    personality = tav?.personality.orEmpty(),
                    scenario = tav?.scenario.orEmpty(),
                    mesExamplesRaw = tav?.mesExample.orEmpty(),
                    version = tav?.characterVersion.orEmpty(),
                    charDepthPrompt = tav?.depthPrompt.orEmpty(),
                    creatorNotes = tav?.creatorNotes.orEmpty(),
                    firstMessage = tav?.firstMessage.orEmpty(),
                    alternateGreetings = tav?.alternateGreetings.orEmpty(),
                ),
                system = me.rerere.rikkahub.data.st.macro.MacroEnv.SystemInfo(
                    model = currentModelIdSupplier?.invoke().orEmpty(),
                    chatIdHash = convId?.let { me.rerere.rikkahub.data.st.macro.MacroHash.getStringHash(it) },
                    maxContextTokens = 32768,
                    maxResponseTokens = ast?.maxTokens ?: 2048,
                    syspromptEnabled = ast?.systemPrompt?.isNotBlank() == true,
                    syspromptContent = ast?.systemPrompt.orEmpty(),
                ),
                variables = me.rerere.rikkahub.data.st.macro.VariableStores(
                    local = localStore,
                    global = globalStore,
                ),
                chat = chatMessages,
                dynamicMacros = dynMacros,
                outlets = me.rerere.rikkahub.data.ai.transformers.WorldInfoOutlets.snapshot(convId),
                originalFn = originalText?.let { orig -> { orig } },
            )
            me.rerere.rikkahub.data.st.macro.MacroEngine.evaluate(text, env)
        }.getOrDefault(text)
    }

    /**
     * 供 JS `getWorldInfoPrompt` / `checkWorldInfo` 调用的只读世界书扫描桥。
     */
    /**
     * [v248] 世界书求值的空结果常量。
     *
     * 必须是编译期字符串字面量，不能在失败路径里临时 `JSONObject().toString()`：
     * JVM 单测下 `org.json` 是桩，`toString()` 返回 null，会让「兜底」本身再抛 NPE，
     * 把真正的异常原因吞掉（这个坑实际踩过一次）。
     */
    private const val EMPTY_WORLD_INFO_RESULT =
        """{"found":false,"worldInfoString":"","worldInfoBefore":"","worldInfoAfter":"","worldInfoExamples":[],"worldInfoDepth":[],"anBefore":"","anAfter":"","outletEntries":[],"allActivatedEntries":[],"budget":0,"budgetRemaining":0}"""

    internal fun evaluateWorldInfoFromJs(
        chatJson: String,
        maxContext: Int,
        isDryRun: Boolean,
        globalScanDataJson: String,
    ): String {
        voidIsDryRun(isDryRun)
        return runCatching {
            val chatLines = mutableListOf<String>()
            runCatching {
                val arr = org.json.JSONArray(chatJson.ifBlank { "[]" })
                for (i in 0 until arr.length()) {
                    when (val el = arr.opt(i)) {
                        is String -> if (el.isNotBlank()) chatLines += el
                        is JSONObject -> {
                            val mes = el.optString("mes", el.optString("content", ""))
                            if (mes.isNotBlank()) chatLines += mes
                        }
                    }
                }
            }
            if (chatLines.isEmpty()) {
                runCatching {
                    val fallbackChat = chatJsonSupplier?.invoke().orEmpty()
                    val arr = org.json.JSONArray(fallbackChat.ifBlank { "[]" })
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val mes = o.optString("mes", "")
                        if (mes.isNotBlank()) chatLines += mes
                    }
                }
            }
            val scanCorpus = chatLines.asReversed().joinToString("\n")
            val beforeParts = mutableListOf<String>()
            val afterParts = mutableListOf<String>()
            val anBeforeParts = mutableListOf<String>()
            val anAfterParts = mutableListOf<String>()
            val emParts = org.json.JSONArray()
            val depthParts = org.json.JSONArray()
            val outletParts = org.json.JSONArray()
            val activatedEntries = org.json.JSONArray()

            // Collect candidate entries from embedded book and active lorebooks via tavernLorebookSupplier
            val bookJsons = mutableListOf<JSONObject>()
            val namesRaw = worldNamesSupplier?.invoke().orEmpty()
            val worldNamesToScan = linkedSetOf<String>()
            runCatching {
                val wnObj = JSONObject(namesRaw.ifBlank { "{}" })
                val sel = wnObj.optJSONArray("selected_world_info")
                if (sel != null) {
                    for (i in 0 until sel.length()) {
                        sel.optString(i, "").takeIf { it.isNotBlank() }?.let { worldNamesToScan += it }
                    }
                }
            }
            for (wName in worldNamesToScan) {
                val rawBook = tavernLorebookSupplier?.invoke(wName).orEmpty()
                runCatching {
                    val obj = JSONObject(rawBook)
                    if (obj.has("entries")) bookJsons += obj
                }
            }
            // Fallback to default lorebook supplier ("")
            if (bookJsons.isEmpty()) {
                val rawDefault = tavernLorebookSupplier?.invoke("").orEmpty()
                runCatching {
                    val obj = JSONObject(rawDefault)
                    if (obj.has("entries")) bookJsons += obj
                }
            }

            fun matchSingleKey(k: String, corpus: String, caseSensitive: Boolean): Boolean {
                return if (k.startsWith("/") && k.lastIndexOf('/') > 0) {
                    val lastSlash = k.lastIndexOf('/')
                    val pat = k.substring(1, lastSlash)
                    val flags = k.substring(lastSlash + 1)
                    val opts = mutableSetOf<RegexOption>()
                    // Per ST world-info.js:339-342, explicit /regex/flags overrides entry caseSensitive
                    if ('i' in flags) opts += RegexOption.IGNORE_CASE
                    if ('m' in flags) opts += RegexOption.MULTILINE
                    if ('s' in flags) opts += RegexOption.DOT_MATCHES_ALL
                    runCatching { Regex(pat, opts).containsMatchIn(corpus) }.getOrDefault(false)
                } else {
                    corpus.contains(k, ignoreCase = !caseSensitive)
                }
            }

            fun matchesEntry(entryObj: JSONObject, corpus: String): Boolean {
                if (entryObj.optBoolean("disable", false) || !entryObj.optBoolean("enabled", true)) return false
                if (entryObj.optBoolean("constant", false)) return true
                val keysArr = entryObj.optJSONArray("key") ?: entryObj.optJSONArray("keys") ?: return false
                val caseSensitive = entryObj.optBoolean("caseSensitive", false)
                val primaryHits = (0 until keysArr.length()).mapNotNull { keysArr.optString(it, "").takeIf { k -> k.isNotBlank() } }
                if (primaryHits.isEmpty()) return false
                if (!primaryHits.any { k -> matchSingleKey(k, corpus, caseSensitive) }) return false
                val secArr = entryObj.optJSONArray("keysecondary") ?: entryObj.optJSONArray("secondary_keys")
                val secKeys = if (secArr != null) {
                    (0 until secArr.length()).mapNotNull { secArr.optString(it, "").takeIf { k -> k.isNotBlank() } }
                } else emptyList()
                if (!entryObj.optBoolean("selective", true) || secKeys.isEmpty()) return true
                val logic = entryObj.optInt("selectiveLogic", entryObj.optInt("selective_logic", 0))
                return when (logic) {
                    1 -> !secKeys.all { k -> matchSingleKey(k, corpus, caseSensitive) } // NOT_ALL
                    2 -> secKeys.none { k -> matchSingleKey(k, corpus, caseSensitive) } // NOT_ANY
                    3 -> secKeys.all { k -> matchSingleKey(k, corpus, caseSensitive) }  // AND_ALL
                    else -> secKeys.any { k -> matchSingleKey(k, corpus, caseSensitive) } // AND_ANY (0)
                }
            }

            data class MatchedWiItem(
                val order: Int,
                val position: Int,
                val depth: Int,
                val role: Int,
                val outletName: String,
                val content: String,
                val json: JSONObject,
            )

            val matchedItems = mutableListOf<MatchedWiItem>()
            val loadedBookNames = bookJsons.mapNotNull {
                it.optString("name", "").ifBlank { it.optString("world", "") }.takeIf { n -> n.isNotBlank() }
            }.toSet()

            // Only scan embeddedBook if not already included in bookJsons (avoid duplicate activations)
            val curAssistant = activeAssistant
            val embeddedBookName = curAssistant?.tavernData?.embeddedBook?.name?.ifBlank { curAssistant.name }.orEmpty()
            if (embeddedBookName !in loadedBookNames) {
                val embeddedEntries = curAssistant?.tavernData?.embeddedBook?.entries.orEmpty()
                for (eb in embeddedEntries) {
                    if (eb.disable || eb.content.isBlank()) continue
                    val roleNum = roleToStNumber(eb.role)
                    val entryJson = JSONObject().apply {
                        put("uid", eb.id)
                        put("comment", eb.comment)
                        put("content", eb.content)
                        put("constant", eb.constant)
                        put("selective", eb.selective)
                        put("selectiveLogic", eb.selectiveLogic)
                        put("position", eb.position)
                        put("order", eb.priority)
                        put("depth", eb.depth)
                        put("role", roleNum)
                        put("outletName", eb.outletName)
                        put("caseSensitive", eb.caseSensitive)
                        put("world", embeddedBookName)
                        put("key", org.json.JSONArray(eb.keys))
                        put("keysecondary", org.json.JSONArray(eb.secondaryKeys))
                    }
                    if (matchesEntry(entryJson, scanCorpus)) {
                        matchedItems += MatchedWiItem(eb.priority, eb.position, eb.depth, roleNum, eb.outletName, eb.content, entryJson)
                    }
                }
            }

            for (bookObj in bookJsons) {
                val bookName = bookObj.optString("name", "").ifBlank { bookObj.optString("world", "") }
                val entriesNode = bookObj.opt("entries")
                val entryList = mutableListOf<JSONObject>()
                when (entriesNode) {
                    is JSONObject -> {
                        val keys = entriesNode.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            entriesNode.optJSONObject(k)?.let { entryList += it }
                        }
                    }
                    is org.json.JSONArray -> {
                        for (i in 0 until entriesNode.length()) {
                            entriesNode.optJSONObject(i)?.let { entryList += it }
                        }
                    }
                }
                for (eObj in entryList) {
                    if (matchesEntry(eObj, scanCorpus)) {
                        val content = eObj.optString("content", "")
                        if (content.isBlank()) continue
                        if (eObj.optString("world", "").isBlank() && bookName.isNotEmpty()) {
                            eObj.put("world", bookName)
                        }
                        val roleNum = roleToStNumber(eObj.opt("role")?.toString())
                        val pos = eObj.optInt("position", 0)
                        val depth = eObj.optInt("depth", 4)
                        val order = eObj.optInt("order", eObj.optInt("insertion_order", 100))
                        matchedItems += MatchedWiItem(order, pos, depth, roleNum, eObj.optString("outletName", ""), content, eObj)
                    }
                }
            }

            val depthGrouped = linkedMapOf<Pair<Int, Int>, MutableList<String>>()
            fun addDepth(depth: Int, role: Int, content: String) {
                val key = depth to role
                depthGrouped.getOrPut(key) { mutableListOf() }.add(content)
            }
            // Sort by ST order ascending (consistent deterministic order)
            for (item in matchedItems.sortedBy { it.order }) {
                activatedEntries.put(item.json)
                when (item.position) {
                    0 -> beforeParts += item.content
                    1 -> afterParts += item.content
                    2 -> anBeforeParts += item.content
                    3 -> anAfterParts += item.content
                    4 -> addDepth(item.depth, item.role, item.content)
                    5 -> emParts.put(JSONObject().put("position", 0).put("content", item.content))
                    6 -> emParts.put(JSONObject().put("position", 1).put("content", item.content))
                    7 -> outletParts.put(JSONObject().put("outletName", item.outletName).put("content", item.content))
                    else -> beforeParts += item.content
                }
            }
            for ((depthRole, list) in depthGrouped) {
                depthParts.put(
                    JSONObject()
                        .put("depth", depthRole.first)
                        .put("role", depthRole.second)
                        .put("entries", org.json.JSONArray(list))
                )
            }

            val beforeStr = beforeParts.joinToString("\n")
            val afterStr = afterParts.joinToString("\n")
            val combined = listOf(beforeStr, afterStr).filter { it.isNotBlank() }.joinToString("\n")
            val budget = if (maxContext > 0) (maxContext / 4).coerceAtLeast(256) else 1024
            JSONObject().apply {
                put("found", activatedEntries.length() > 0)
                put("worldInfoString", combined)
                put("worldInfoBefore", beforeStr)
                put("worldInfoAfter", afterStr)
                put("worldInfoExamples", emParts)
                put("worldInfoDepth", depthParts)
                put("anBefore", anBeforeParts.joinToString("\n"))
                put("anAfter", anAfterParts.joinToString("\n"))
                put("outletEntries", outletParts)
                put("allActivatedEntries", activatedEntries)
                put("budget", budget)
                put("budgetRemaining", (budget - combined.length / 4).coerceAtLeast(0))
            }.toString()
        }.getOrElse { e ->
            // ⚠️ 这里**不能**再构造 JSONObject().toString()。
            //
            // 原来的写法是 `JSONObject().apply { ... }.toString()`，看起来是在给失败兜底，
            // 实际有两个问题：
            //  1) 一旦主路径抛异常，兜底分支自己也可能返回 null（JVM 单测里
            //     org.json 是桩，toString() 返回 null），于是 `getOrElse` 直接
            //     抛 `NullPointerException: getOrElse(...) must not be null`，
            //     **把真正的异常原因彻底吞掉**，日志里只剩一个莫名其妙的 NPE。
            //  2) 返回 null 违反函数签名 `: String`，Kotlin 的 null 检查会炸在调用点，
            //     堆栈指向调用方，排查方向完全跑偏。
            //
            // 改成硬编码的字符串常量：不依赖任何可能被桩掉的 API，
            // 且把原始异常记进日志，下次再挂能直接看到根因。
            appendLog("warn", "[worldinfo] evaluateWorldInfoFromJs failed: ${e.message}")
            EMPTY_WORLD_INFO_RESULT
        }
    }

    private fun voidIsDryRun(@Suppress("UNUSED_PARAMETER") isDryRun: Boolean) = Unit

    @Volatile
    private var managedRegexScriptsJson: String = "[]"

    /** 插件（ST-BaiBai-Image / ST-Prompt-Template 等）通过 extension_settings.regex 注册的托管正则。 */
    fun updateManagedRegexScripts(rawJson: String) {
        val cleaned = rawJson.trim()
        if (!cleaned.startsWith("[")) return
        managedRegexScriptsJson = cleaned
    }

    fun getManagedRegexScriptsJson(): String = managedRegexScriptsJson

    /** 按 id 去重合并宿主正则与插件托管正则（宿主优先覆盖同 id，未在宿主出现的插件条目完整保留）。 */
    fun mergeWithManagedRegexScripts(baseJson: String): String {
        val managedRaw = managedRegexScriptsJson
        if (managedRaw.isBlank() || managedRaw == "[]") return baseJson
        return runCatching {
            val baseArr = org.json.JSONArray(if (baseJson.isBlank()) "[]" else baseJson)
            val managedArr = org.json.JSONArray(managedRaw)
            if (managedArr.length() == 0) return@runCatching baseJson
            val seenIds = HashSet<String>()
            val out = org.json.JSONArray()
            for (i in 0 until baseArr.length()) {
                val obj = baseArr.optJSONObject(i) ?: continue
                val id = obj.optString("id").trim()
                if (id.isNotEmpty()) seenIds.add(id)
                out.put(obj)
            }
            for (i in 0 until managedArr.length()) {
                val obj = managedArr.optJSONObject(i) ?: continue
                val id = obj.optString("id").trim()
                if (id.isEmpty() || id !in seenIds) {
                    if (id.isNotEmpty()) seenIds.add(id)
                    out.put(obj)
                }
            }
            out.toString()
        }.getOrDefault(baseJson)
    }

    // ==================== [v229 A1] /api/backends/chat-completions/{status,generate} ====================

    private fun resolveOpenAiBaseUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim().trimEnd('/')
        return when {
            trimmed.endsWith("/chat/completions", ignoreCase = true) -> trimmed.removeSuffix("/chat/completions").trimEnd('/')
            trimmed.endsWith("/v1", ignoreCase = true) -> trimmed
            else -> "$trimmed/v1"
        }
    }

    private fun resolveOpenAiChatCompletionsUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim().trimEnd('/')
        return if (trimmed.endsWith("/chat/completions", ignoreCase = true)) {
            trimmed
        } else {
            "${resolveOpenAiBaseUrl(trimmed)}/chat/completions"
        }
    }

    /**
     * `/status`：JS 侧同步调用（JSR `getModelList` 只探可用模型；`ST-BaiBai-Image` 传 `reverse_proxy`/`proxy_password`）。
     */
    fun chatCompletionStatus(bodyJson: String? = null): String {
        if (!bodyJson.isNullOrBlank()) {
            val reqObj = runCatching { JSONObject(bodyJson) }.getOrNull()
            val rawBase = reqObj?.optString("reverse_proxy")?.trim().orEmpty()
                .ifBlank { reqObj?.optString("custom_url")?.trim().orEmpty() }
                .ifBlank { reqObj?.optString("apiurl")?.trim().orEmpty() }
            val apiKey = reqObj?.optString("proxy_password").orEmpty()
                .ifBlank { reqObj?.optString("key").orEmpty() }
            if (rawBase.startsWith("http://", ignoreCase = true) || rawBase.startsWith("https://", ignoreCase = true)) {
                return runCatching {
                    val modelsUrl = "${resolveOpenAiBaseUrl(rawBase)}/models"
                    val conn = (java.net.URI(modelsUrl).toURL().openConnection() as java.net.HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 8_000
                        readTimeout = 12_000
                        setRequestProperty("Accept", "application/json")
                        if (apiKey.isNotBlank()) setRequestProperty("Authorization", "Bearer $apiKey")
                    }
                    try {
                        val code = conn.responseCode
                        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                        val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                        val wrapped = runCatching { JSONObject(text) }.getOrNull()
                        if (wrapped != null) {
                            if (code !in 200..299) wrapped.put("__rikkaHttpStatus", code)
                            wrapped.toString()
                        } else {
                            JSONObject()
                                .put("__rikkaHttpStatus", code)
                                .put("error", JSONObject().put("message", text.ifBlank { "HTTP $code" }))
                                .toString()
                        }
                    } finally {
                        conn.disconnect()
                    }
                }.getOrElse { e ->
                    JSONObject()
                        .put("__rikkaHttpStatus", 502)
                        .put("error", JSONObject().put("message", e.message ?: "status probe failed"))
                        .toString()
                }
            }
        }
        val hook = textGenerationHook
        if (hook == null) {
            appendLog("warn", "[a1] /status 未接线（textGenerationHook == null）")
            return TavernChatCompletionsApi.statusResponse(emptyList(), null)
        }
        val ids = generationModelIdsSupplier?.invoke().orEmpty()
        val current = currentModelIdSupplier?.invoke()
        appendLog("debug", "[a1] /status models=${ids.size} current=${current ?: "-"}")
        return TavernChatCompletionsApi.statusResponse(ids, current)
    }

    /**
     * `/generate`：JS 侧 fire-and-forget 起流，宿主逐块 `eval` 回推。
     * 支持两种通道：
     * 1) 请求显式携带 `reverse_proxy` / `custom_url` → 直连 OpenAI 兼容端点，透传 headers/body/reasoning/usage 与真实 HTTP 状态码；
     * 2) 默认通道 → 走宿主 `textGenerationHook`，透传 TextDelta / ReasoningDelta / Usage 与真实 HTTP 状态码。
     */
    fun startChatCompletionStream(reqId: String?, bodyJson: String) {
        val id = reqId?.takeIf { it.isNotBlank() } ?: java.util.UUID.randomUUID().toString()
        val req = TavernChatCompletionsApi.parseGenerateRequest(bodyJson)
        if (req == null) {
            appendLog("warn", "[a1] /generate 请求体非法（缺 messages / 非 JSON）")
            emitChatSse(id, TavernChatCompletionsApi.errorBody("invalid request body: messages is required"))
            finishChatCompletion(id, ok = false, httpStatus = 400)
            return
        }

        val customEndpointRaw = req.reverseProxy.ifBlank { req.customUrl }
        if (customEndpointRaw.startsWith("http://", ignoreCase = true) ||
            customEndpointRaw.startsWith("https://", ignoreCase = true)
        ) {
            val job = runtimeScope.launch(Dispatchers.IO) {
                startDirectOpenAiChatCompletion(id, bodyJson, req, customEndpointRaw)
            }
            chatCompletionJobs[id] = job
            return
        }

        val hook = textGenerationHook
        if (hook == null) {
            appendLog("error", "[a1] /generate 未接线：宿主生成管线不可用")
            emitChatSse(id, TavernChatCompletionsApi.errorBody("host generation pipeline is not wired"))
            finishChatCompletion(id, ok = false, httpStatus = 503)
            return
        }

        val model = req.modelId.ifBlank { currentModelIdSupplier?.invoke().orEmpty() }
        val streamId = "chatcmpl-" + id
        val isStreaming = req.stream
        appendLog(
            "debug",
            "[a1] /generate start id=$id stream=$isStreaming model=${model.ifBlank { "-" }} msgs=${req.messages.size}",
        )

        val job = runtimeScope.launch {
            val buffer = StringBuilder()
            val reasoningBuffer = StringBuilder()
            var latestUsage: kotlinx.serialization.json.JsonObject? = null
            var failed = false
            var failureStatus = 500
            try {
                hook(bodyJson)
                    .catch { error ->
                        failed = true
                        failureStatus = (error as? me.rerere.ai.util.HttpException)?.statusCode ?: 500
                        appendLog("error", "[a1] /generate stream failed ($failureStatus): ${error.message}")
                        emitChatSse(id, TavernChatCompletionsApi.errorBody(error.message ?: "generation failed", "api_error"))
                        emptyFlow<StreamChunk>()
                    }
                    .collect { chunk ->
                        when (chunk) {
                            is StreamChunk.TextDelta -> {
                                buffer.append(chunk.text)
                                if (isStreaming) {
                                    emitChatSse(
                                        id,
                                        TavernChatCompletionsApi.streamChunk(streamId, model, chunk.text),
                                    )
                                }
                            }
                            is StreamChunk.ReasoningDelta -> {
                                reasoningBuffer.append(chunk.text)
                                if (isStreaming) {
                                    emitChatSse(
                                        id,
                                        TavernChatCompletionsApi.streamChunk(
                                            id = streamId,
                                            model = model,
                                            deltaText = null,
                                            reasoningContent = chunk.text,
                                        ),
                                    )
                                }
                            }
                            is StreamChunk.Usage -> {
                                val u = chunk.usage
                                latestUsage = kotlinx.serialization.json.buildJsonObject {
                                    put("prompt_tokens", kotlinx.serialization.json.JsonPrimitive(u.promptTokens))
                                    put("completion_tokens", kotlinx.serialization.json.JsonPrimitive(u.completionTokens))
                                    put("total_tokens", kotlinx.serialization.json.JsonPrimitive(u.totalTokens))
                                }
                            }
                            else -> Unit
                        }
                    }
            } catch (t: Throwable) {
                failed = true
                failureStatus = (t as? me.rerere.ai.util.HttpException)?.statusCode ?: 500
                appendLog("error", "[a1] /generate crashed ($failureStatus): ${t.message}")
                emitChatSse(id, TavernChatCompletionsApi.errorBody(t.message ?: "generation crashed", "api_error"))
            }
            if (isStreaming && !failed && latestUsage != null) {
                emitChatSse(
                    id,
                    TavernChatCompletionsApi.streamChunk(
                        id = streamId,
                        model = model,
                        deltaText = null,
                        finishReason = "stop",
                        usage = latestUsage,
                    ),
                )
            }
            if (!isStreaming && !failed) {
                emitChatSse(
                    id,
                    TavernChatCompletionsApi.fullCompletion(
                        id = streamId,
                        model = model,
                        text = buffer.toString(),
                        reasoningContent = reasoningBuffer.toString().takeIf { it.isNotEmpty() },
                        usage = latestUsage,
                    ),
                )
            }
            chatCompletionJobs.remove(id)
            finishChatCompletion(id, ok = !failed, httpStatus = if (failed) failureStatus else 200)
            appendLog("debug", "[a1] /generate done id=$id chars=${buffer.length} ok=${!failed} status=${if (failed) failureStatus else 200}")
        }
        chatCompletionJobs[id] = job
    }

    private fun startDirectOpenAiChatCompletion(
        reqId: String,
        rawBodyJson: String,
        req: TavernChatCompletionsApi.GenerateRequest,
        rawBaseUrl: String,
    ) {
        var conn: java.net.HttpURLConnection? = null
        var ok = false
        var httpStatus = 502
        try {
            val targetUrl = resolveOpenAiChatCompletionsUrl(rawBaseUrl)
            val srcObj = runCatching { JSONObject(rawBodyJson) }.getOrElse { JSONObject() }
            val excluded = req.customExcludeBody.map { it.lowercase() }.toSet()
            val payloadObj = JSONObject()
            val passKeys = listOf(
                "model", "messages", "stream", "temperature", "top_p", "max_tokens",
                "frequency_penalty", "presence_penalty", "top_k", "tool_choice", "tools", "stop", "seed",
            )
            for (k in passKeys) {
                if (k.lowercase() in excluded) continue
                if (!srcObj.has(k) || srcObj.isNull(k)) continue
                val v = srcObj.get(k)
                if (v is String && v == "unset") continue
                payloadObj.put(k, v)
            }
            req.customIncludeBody?.let { extra ->
                val extraJson = runCatching { JSONObject(extra.toString()) }.getOrNull()
                if (extraJson != null) {
                    val keys = extraJson.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        if (k.lowercase() !in excluded) payloadObj.put(k, extraJson.get(k))
                    }
                }
            }
            val opened = (java.net.URI(targetUrl).toURL().openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 20_000
                readTimeout = 120_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                if (req.proxyPassword.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer ${req.proxyPassword}")
                }
                req.customIncludeHeaders.forEach { (k, v) ->
                    if (!k.equals("host", ignoreCase = true) && !k.equals("content-length", ignoreCase = true)) {
                        setRequestProperty(k, v)
                    }
                }
            }
            conn = opened
            opened.outputStream.use { it.write(payloadObj.toString().toByteArray(Charsets.UTF_8)) }
            httpStatus = opened.responseCode
            val input = if (httpStatus in 200..299) opened.inputStream else opened.errorStream
            if (req.stream && httpStatus in 200..299) {
                input?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (!line.startsWith("data:")) continue
                        val data = line.removePrefix("data:").trim()
                        if (data == "[DONE]") break
                        if (data.isNotEmpty()) emitChatSse(reqId, data)
                    }
                }
                ok = true
            } else {
                val text = input?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (text.isNotEmpty()) {
                    emitChatSse(reqId, text)
                } else if (httpStatus !in 200..299) {
                    emitChatSse(reqId, TavernChatCompletionsApi.errorBody("HTTP $httpStatus", "api_error"))
                }
                ok = httpStatus in 200..299
            }
        } catch (t: Throwable) {
            appendLog("error", "[a1] direct /generate failed: ${t.message}")
            emitChatSse(reqId, TavernChatCompletionsApi.errorBody(t.message ?: "direct request failed", "api_error"))
            ok = false
            httpStatus = 502
        } finally {
            conn?.disconnect()
            chatCompletionJobs.remove(reqId)
            finishChatCompletion(reqId, ok = ok, httpStatus = httpStatus)
        }
    }

    private val chatCompletionJobs = ConcurrentHashMap<String, kotlinx.coroutines.Job>()

    fun cancelChatCompletionStream(reqId: String?) {
        val id = reqId?.trim().orEmpty()
        if (id.isEmpty()) return
        val job = chatCompletionJobs.remove(id)
        if (job != null) {
            job.cancel()
            finishChatCompletion(id, ok = false, httpStatus = 499)
            appendLog("info", "[a1] cancelled active chatCompletion job reqId=$id")
        } else {
            appendLog("debug", "[a1] client cancelled completed/unknown reqId=$id")
        }
    }

    fun cancelAllChatCompletions() {
        val ids = chatCompletionJobs.keys.toList()
        for (id in ids) {
            cancelChatCompletionStream(id)
        }
    }

    /** 逐块回推（`data:` 载荷），走 `__rikkaApiChunk`。 */
    private fun emitChatSse(reqId: String, payload: String) {
        eval(
            "window.__rikkaApiChunk && window.__rikkaApiChunk(" +
                JSONObject.quote(reqId) + "," +
                JSONObject.quote(payload) + ");",
        )
    }

    /** 收尾。SSE 只发 `[DONE]`；非 SSE 只关闭流，并回传真实 HTTP 状态码。 */
    private fun finishChatCompletion(reqId: String, ok: Boolean, httpStatus: Int = if (ok) 200 else 500) {
        eval(
            "window.__rikkaApiFinish && window.__rikkaApiFinish(" +
                JSONObject.quote(reqId) + "," +
                JSONObject.quote(if (ok) "DONE" else "ERR") + "," +
                httpStatus + ");",
        )
    }

    /** JSON 错误体响应（给 JSR 的任务体路径用；HTTP 层由 runtime.js 保证 2xx + body）。 */
    fun chatCompletionError(message: String): String =
        TavernChatCompletionsApi.errorBody(message)

}


/**
 * ST 模块 URL → assets 内 shim 路径的纯映射（顶层函数，便于单元测试）。
 *
 * 返回 null 表示该路径不属于兼容层，应放行给后续资产链路。
 *
 * ## 为什么需要「层级归一化」
 *
 * 第三方插件位于 `/scripts/extensions/third-party/<folder>/`，入口可能在子目录
 * （如 `dist/index.js`）。它们用相对路径导入 ST 核心模块，上溯层数随入口深度变化，
 * 同一个模块会得到多种 URL 形态：
 *
 * | 插件入口 | 写法 | 归一化 URL |
 * |---|---|---|
 * | `index.js` | `../../../script.js` | `/scripts/script.js` |
 * | `dist/index.js` | `../../../script.js` | `/script.js` |
 * | `index.js` | `../../../lib/yaml.esm.js` | `/scripts/lib/yaml.esm.js` |
 * | `dist/index.js` | `../../../../lib/x.js` | `/scripts/extensions/lib/x.js` |
 *
 * 实测（dev-scripts/plugin_compat_lab.mjs，38 个真实社区插件）：
 * 不做归一化时有 7 个插件因落错层级而整模块加载失败；归一化后全部通过。
 */
internal fun resolveStCompatShimPathPure(
    path: String,
    exists: (String) -> Boolean = { false },
): String? {
    // 根级文件名特判。
    //
    // `script.js` / `lib.js` 在 ST 里位于 public/ 根。插件上溯层数随入口深度变化，
    // 同一个文件会得到 /script.js、/scripts/script.js、/scripts/extensions/script.js
    // 等多种形态，全部映射回根级 shim（保持同一模块实例）。
    //
    // 注意：不能把「折叠 extensions/」当成通用规则——`/scripts/extensions/regex/engine.js`
    // 是 ST 的真实路径（public/scripts/extensions/regex/engine.js），折叠会破坏它。
    // 这里只对这两个根级文件名做后缀匹配。
    if (path == "/script.js" || path.endsWith("/script.js") && path.startsWith("/scripts/")) {
        return "st-runtime/st-compat/script.js"
    }
    if (path == "/lib.js" || path.endsWith("/lib.js") && path.startsWith("/scripts/")) {
        return "st-runtime/st-compat/lib.js"
    }
    val collapsed = path

    // public/lib 运行时库（yaml / zod / dompurify / eventemitter / dialog-polyfill …）
    //
    // 插件上溯层数不同会得到多种形态，全部要命中 vendor/lib：
    //   /lib/yaml.esm.js
    //   /scripts/lib/yaml.esm.js
    //   /scripts/extensions/lib/yaml.esm.js
    //   /scripts/extensions/third-party/x/lib/yaml.esm.js
    Regex("^/(?:[A-Za-z0-9_.-]+/)*lib/([A-Za-z0-9_.-]+)$").find(collapsed)?.let { m ->
        val rel = m.groupValues[1]
        if (!isPlausibleStModulePathPure(rel)) return null
        return "st-runtime/vendor/lib/$rel"
    }

    // 顶层 scripts 模块。
    //
    // 上溯过深时会多出一层 `extensions/`（如 /scripts/extensions/extensions.js）。
    // 判断依据是「去掉这层之后是否对应一个真实存在的 st-compat 模块」——
    // 这样既不会破坏 /scripts/extensions/regex/engine.js 这类真实子目录，
    // 也不需要维护一份永远会漏的目录白名单。
    if (collapsed.startsWith("/scripts/extensions/")) {
        val inner = collapsed.removePrefix("/scripts/extensions/")
        if (isPlausibleStModulePathPure(inner) && exists(inner)) {
            return "st-runtime/st-compat/$inner"
        }
        val withoutExt = collapsed.removePrefix("/scripts/")
        if (!isPlausibleStModulePathPure(withoutExt)) return null
        return "st-runtime/st-compat/$withoutExt"
    }
    return when {
        collapsed == "/scripts/events.js" -> "st-runtime/vendor/st/events.js"
        collapsed == "/scripts/eventemitter.js" -> "st-runtime/vendor/st/eventemitter.js"
        collapsed.startsWith("/shims/") -> {
            val rel = collapsed.removePrefix("/shims/")
            if (!isPlausibleStModulePathPure(rel)) return null
            "st-runtime/shims/$rel"
        }
        collapsed.startsWith("/vendor/") -> {
            val rel = collapsed.removePrefix("/vendor/")
            if (!isPlausibleStModulePathPure(rel)) return null
            "st-runtime/vendor/$rel"
        }
        collapsed.startsWith("/st-compat/") -> {
            val rel = collapsed.removePrefix("/st-compat/")
            if (!isPlausibleStModulePathPure(rel)) return null
            "st-runtime/st-compat/$rel"
        }
        collapsed.startsWith("/scripts/") -> {
            val rel = collapsed.removePrefix("/scripts/")
            if (!isPlausibleStModulePathPure(rel)) return null
            "st-runtime/st-compat/$rel"
        }
        // Root sibling imports resolved from /script.js or /lib.js (e.g. /message-formatter.js)
        collapsed.startsWith("/") && collapsed.indexOf('/', 1) < 0 -> {
            val rel = collapsed.removePrefix("/")
            if (!isPlausibleStModulePathPure(rel) || !exists(rel)) return null
            "st-runtime/st-compat/$rel"
        }
        else -> null
    }
}

/** 兼容层路径形态校验：`xxx.js` 或 `a/b.js`（段字符白名单，防目录穿越）。 */
internal fun isPlausibleStModulePathPure(rel: String): Boolean {
    if (!(rel.endsWith(".js") || rel.endsWith(".mjs"))) return false
    val segs = rel.split('/')
    if (segs.isEmpty()) return false
    return segs.all { seg ->
        seg.isNotEmpty() && seg != "." && seg != ".." && seg.none { c ->
            !(c.isLetterOrDigit() || c == '_' || c == '-' || c == '.')
        }
    }
}
