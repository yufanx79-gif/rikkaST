package me.rerere.rikkahub.ui.pages.chat

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import com.dokar.sonner.ToastType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.splitAssistantSegments
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.isHidden
import me.rerere.rikkahub.data.st.regex.RegexPlacement
import me.rerere.rikkahub.data.st.regex.mergeActiveRegexScripts
import me.rerere.rikkahub.data.st.runtime.RikkaWebChromeClient
import me.rerere.rikkahub.data.st.runtime.TavernRuntimeManager
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.ui.components.message.ChatMessageActionsSheet
import me.rerere.rikkahub.ui.components.message.ChatMessageCopySheet
import me.rerere.rikkahub.ui.components.message.LanguageSelectionDialog
import me.rerere.rikkahub.ui.components.message.computeStRegexedTextAsync
import me.rerere.rikkahub.ui.components.message.shouldRenderAsHtmlPanel
import me.rerere.rikkahub.ui.components.richtext.buildMarkdownPreviewHtml
import me.rerere.rikkahub.ui.components.ui.RikkaConfirmDialog
import me.rerere.rikkahub.ui.components.webview.WebViewContentCache
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalTTSState
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.utils.copyMessageToClipboard
import me.rerere.rikkahub.utils.toCssHex
import java.io.File
import java.util.Locale
import kotlin.uuid.Uuid

private const val CHAT_STREAM_URL = "https://appassets.androidplatform.net/st-runtime/chat-stream.html"
private val HAS_SCRIPT_RE = Regex("""<\s*script\b""", RegexOption.IGNORE_CASE)

@Stable
class ChatStreamController {
    private val _canScrollBackward = MutableStateFlow(false)
    val canScrollBackward: StateFlow<Boolean> = _canScrollBackward.asStateFlow()

    @Volatile
    internal var webView: WebView? = null
    @Volatile
    internal var ready: Boolean = false
    @Volatile
    private var pendingScrollIndex: Int? = null
    @Volatile
    private var pendingScrollToBottom: Boolean = false

    private val mainHandler = Handler(Looper.getMainLooper())

    internal fun updateScrollState(canBack: Boolean) {
        _canScrollBackward.value = canBack
    }

    internal fun markReadyAndFlush() {
        ready = true
        val idx = pendingScrollIndex
        val toBottom = pendingScrollToBottom
        pendingScrollIndex = null
        pendingScrollToBottom = false
        if (idx != null) {
            scrollToIndex(idx)
        } else if (toBottom) {
            scrollToBottom()
        }
    }

    fun scrollToBottom() {
        if (!ready || webView == null) {
            pendingScrollToBottom = true
            pendingScrollIndex = null
            return
        }
        eval("try{window.__rikkaChatStreamScroll&&window.__rikkaChatStreamScroll.toBottom();}catch(e){}")
    }

    fun scrollToTop() {
        eval("try{window.__rikkaChatStreamScroll&&window.__rikkaChatStreamScroll.toTop();}catch(e){}")
    }

    fun scrollToIndex(index: Int) {
        if (!ready || webView == null) {
            pendingScrollIndex = index
            pendingScrollToBottom = false
            return
        }
        eval("try{window.__rikkaChatStreamScroll&&window.__rikkaChatStreamScroll.toIndex($index);}catch(e){}")
    }

    fun scrollBy(deltaPx: Int) {
        eval("try{window.__rikkaChatStreamScroll&&window.__rikkaChatStreamScroll.by($deltaPx);}catch(e){}")
    }

    private fun eval(js: String) {
        val wv = webView ?: return
        mainHandler.post {
            runCatching { wv.evaluateJavascript(js, null) }
        }
    }
}

private class ChatStreamJsBridge(
    private val onScrollCallback: (atBottom: Boolean, canBack: Boolean, canFwd: Boolean) -> Unit,
    private val onActionCallback: (String) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    @JavascriptInterface
    fun onScrollState(atBottom: Boolean, canBack: Boolean, canFwd: Boolean) {
        mainHandler.post { onScrollCallback(atBottom, canBack, canFwd) }
    }

    @JavascriptInterface
    fun onAction(json: String) {
        mainHandler.post { onActionCallback(json) }
    }

    @JavascriptInterface
    fun log(level: String, message: String) {
        TavernRuntimeManager.appendLog(level, message)
    }
}

/**
 * 路线 ③：全聊天流单 WebView 模式。
 * 整条对话流在单一 WebView（`chat-stream.html`）内渲染，彻底消除 Compose × WebView 跨层合成边界；
 * 外围顶栏、输入栏、抽屉及各类操作 BottomSheet 继续复用现有原生 Compose 组件。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun SingleWebViewChatStream(
    innerPadding: PaddingValues,
    conversation: Conversation,
    loading: Boolean,
    processingStatus: String? = null,
    settings: Settings,
    controller: ChatStreamController,
    errors: List<ChatError> = emptyList(),
    onDismissError: (Uuid) -> Unit = {},
    onRegenerate: (UIMessage) -> Unit = {},
    onEdit: (UIMessage) -> Unit = {},
    onForkMessage: (UIMessage) -> Unit = {},
    onCreateCheckpointMessage: ((UIMessage) -> Unit)? = null,
    onDelete: (UIMessage) -> Unit = {},
    onDeleteSwipe: ((MessageNode) -> Unit)? = null,
    onUpdateMessage: (MessageNode) -> Unit = {},
    onToggleHidden: ((MessageNode) -> Unit)? = null,
    onClickSuggestion: (String) -> Unit = {},
    onTranslate: ((UIMessage, Locale) -> Unit)? = null,
    onClearTranslation: (UIMessage) -> Unit = {},
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String) -> Unit)? = null,
    onToggleFavorite: ((MessageNode) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val colorScheme = MaterialTheme.colorScheme
    val isDark = LocalDarkMode.current
    val toaster = LocalToaster.current
    val navController = LocalNavController.current
    val tts = LocalTTSState.current

    var pageReady by remember { mutableStateOf(false) }
    var activeWebView by remember { mutableStateOf<WebView?>(null) }
    var actionsSheetNode by remember { mutableStateOf<MessageNode?>(null) }
    var copySheetMessage by remember { mutableStateOf<UIMessage?>(null) }
    var translateMessage by remember { mutableStateOf<UIMessage?>(null) }
    var confirmRegenMessage by remember { mutableStateOf<UIMessage?>(null) }

    val latestConv by rememberUpdatedState(conversation)
    val latestSettings by rememberUpdatedState(settings)
    val latestErrors by rememberUpdatedState(errors)

    val assistant = remember(settings.assistants, conversation.assistantId) {
        settings.getAssistantById(conversation.assistantId)
    }
    val stRegexScripts = remember(
        settings.regexScripts,
        settings.modeInjections,
        settings.tavernPresets,
        assistant,
        conversation.modeInjectionIds,
    ) {
        mergeActiveRegexScripts(settings, assistant, conversation.modeInjectionIds)
    }
    val userName = remember(settings.personas, settings.activePersonaId, settings.displaySetting.userNickname) {
        settings.personas.firstOrNull { it.id == settings.activePersonaId }?.name
            ?.takeIf { it.isNotBlank() }
            ?: settings.displaySetting.userNickname.ifBlank { "User" }
    }
    val assistantName = assistant?.name?.takeIf { it.isNotBlank() } ?: "Assistant"

    val handleAction: (String) -> Unit = { rawJson ->
        runCatching {
            val obj = Json.parseToJsonElement(rawJson) as? JsonObject ?: return@runCatching
            val type = obj["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val nodeIdStr = obj["nodeId"]?.jsonPrimitive?.contentOrNull
            val node = nodeIdStr?.let { idStr ->
                latestConv.messageNodes.firstOrNull { it.id.toString() == idStr }
            }
            val msg = node?.currentMessage
            TavernRuntimeManager.appendLog("debug", "[route3] action type=$type node=${nodeIdStr.orEmpty()}")
            when (type) {
                "copy" -> if (msg != null) {
                    context.copyMessageToClipboard(msg)
                    toaster.show("已复制", type = ToastType.Success)
                }
                "copy_text" -> {
                    val txt = obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("code", txt))
                    toaster.show("已复制代码", type = ToastType.Success)
                }
                "regenerate" -> if (msg != null) {
                    if (msg.role == MessageRole.USER) {
                        confirmRegenMessage = msg
                    } else {
                        onRegenerate(msg)
                    }
                }
                "edit" -> if (msg != null) onEdit(msg)
                "translate" -> if (msg != null) translateMessage = msg
                "more" -> if (node != null) actionsSheetNode = node
                "swipe_prev" -> if (node != null && node.selectIndex > 0) {
                    onUpdateMessage(node.copy(selectIndex = node.selectIndex - 1))
                }
                "swipe_next" -> if (node != null && node.selectIndex < node.messages.lastIndex) {
                    onUpdateMessage(node.copy(selectIndex = node.selectIndex + 1))
                }
                "tts_toggle" -> if (msg != null) {
                    if (tts.isSpeaking.value) tts.stop() else tts.speak(msg.toText())
                }
                "suggestion" -> {
                    val text = obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (text.isNotBlank()) onClickSuggestion(text)
                }
                "dismiss_error" -> {
                    val errIdStr = obj["errorId"]?.jsonPrimitive?.contentOrNull
                    val errId = errIdStr?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                    if (errId != null) onDismissError(errId)
                }
                "tool_approve" -> {
                    val callId = obj["toolCallId"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (callId.isNotBlank()) onToolApproval?.invoke(callId, true, "")
                }
                "tool_deny" -> {
                    val callId = obj["toolCallId"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (callId.isNotBlank()) onToolApproval?.invoke(callId, false, "用户拒绝")
                }
                "open_url" -> {
                    val url = obj["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (url.startsWith("http://") || url.startsWith("https://")) {
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                    }
                }
                "open_image", "open_attachment" -> {
                    val url = obj["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val mime = obj["mime"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                        ?: if (type == "open_image") "image/*" else "*/*"
                    if (url.isNotBlank()) {
                        runCatching {
                            val parsed = Uri.parse(url)
                            val uri = if (parsed.scheme == "file" && parsed.path != null) {
                                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", File(parsed.path!!))
                            } else {
                                parsed
                            }
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                            )
                        }
                    }
                }
                else -> Unit
            }
        }
    }

    val topPadPx = with(density) { innerPadding.calculateTopPadding().toPx().toInt() }
    val bottomPadPx = with(density) { innerPadding.calculateBottomPadding().toPx().toInt() }

    LaunchedEffect(
        pageReady,
        activeWebView,
        conversation,
        loading,
        processingStatus,
        errors,
        isDark,
        colorScheme,
        settings.displaySetting.fontSizeRatio,
        settings.displaySetting.showAssistantBubble,
        settings.displaySetting.enableAutoScroll,
        topPadPx,
        bottomPadPx,
    ) {
        val wv = activeWebView ?: return@LaunchedEffect
        if (!pageReady) return@LaunchedEffect
        val payloadJson = withContext(Dispatchers.Default) {
            val nodesArr = buildJsonArray {
                val total = conversation.messageNodes.size
                conversation.messageNodes.forEachIndexed { index, node ->
                    val msg = node.currentMessage
                    val isUser = msg.role == MessageRole.USER
                    val roleStr = when (msg.role) {
                        MessageRole.USER -> "user"
                        MessageRole.ASSISTANT -> "assistant"
                        MessageRole.SYSTEM -> "system"
                        MessageRole.TOOL -> "tool"
                    }
                    val scopeEnum = if (isUser) AssistantAffectScope.USER else AssistantAffectScope.ASSISTANT
                    val placement = if (isUser) RegexPlacement.USER_INPUT else RegexPlacement.AI_OUTPUT
                    val depth = (total - 1 - index).coerceAtLeast(0)
                    val modelName = msg.modelId?.let { latestSettings.findModelById(it)?.displayName }
                        ?: msg.modelSnapshot?.displayName
                        ?: ""
                    val usageSummary = msg.usage?.let { u ->
                        if (u.totalTokens > 0) "${u.totalTokens} tok" else ""
                    }.orEmpty()
                    val blocksJson = buildJsonArray {
                        for (part in msg.parts) {
                            when (part) {
                                is UIMessagePart.Reasoning -> {
                                    add(
                                        buildJsonObject {
                                            put("type", "reasoning")
                                            put("title", "思考过程")
                                            put("text", part.reasoning)
                                            put("open", !settings.displaySetting.autoCloseThinking && loading && index == total - 1)
                                        },
                                    )
                                }
                                is UIMessagePart.Text -> {
                                    val segments = if (!isUser) splitAssistantSegments(part.text) else listOf(part.text)
                                    for (seg in segments) {
                                        val rendered = if (stRegexScripts.isNotEmpty()) {
                                            computeStRegexedTextAsync(
                                                text = seg,
                                                scripts = stRegexScripts,
                                                assistant = assistant,
                                                scope = scopeEnum,
                                                placement = placement,
                                                depth = depth,
                                                userName = userName,
                                                conversationId = conversation.id.toString(),
                                            )
                                        } else {
                                            seg
                                        }
                                        val isHtml = shouldRenderAsHtmlPanel(rendered)
                                        add(
                                            buildJsonObject {
                                                put("type", "text")
                                                put("isHtmlPanel", isHtml)
                                                put("hasScript", isHtml && HAS_SCRIPT_RE.containsMatchIn(rendered))
                                                if (isHtml) put("html", rendered) else put("raw", rendered)
                                            },
                                        )
                                    }
                                }
                                is UIMessagePart.Tool -> {
                                    val outText = part.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
                                    add(
                                        buildJsonObject {
                                            put("type", "tool")
                                            put("toolCallId", part.toolCallId)
                                            put("toolName", part.toolName)
                                            put("input", part.input.take(1200))
                                            put("output", outText.take(1200))
                                            put("status", if (part.isExecuted) "已完成" else if (part.isPending) "待确认" else "执行中")
                                            put("needsApproval", part.isPending)
                                        },
                                    )
                                }
                                is UIMessagePart.ServerTool -> {
                                    add(
                                        buildJsonObject {
                                            put("type", "server_tool")
                                            put("toolCallId", part.toolCallId)
                                            put("toolName", part.toolName)
                                            put("input", part.input?.toString()?.take(1200).orEmpty())
                                            put("output", part.output?.toString()?.take(1200).orEmpty())
                                            put("status", part.status.name)
                                            put("needsApproval", false)
                                        },
                                    )
                                }
                                is UIMessagePart.Image -> {
                                    if (part.url.startsWith("http") || part.url.startsWith("data:")) {
                                        add(
                                            buildJsonObject {
                                                put("type", "image")
                                                put("url", part.url)
                                            },
                                        )
                                    }
                                }
                                is UIMessagePart.Video -> {
                                    add(buildJsonObject { put("type", "video"); put("url", part.url); put("fileName", "视频附件") })
                                }
                                is UIMessagePart.Audio -> {
                                    add(buildJsonObject { put("type", "audio"); put("url", part.url); put("fileName", "音频附件") })
                                }
                                is UIMessagePart.Document -> {
                                    add(
                                        buildJsonObject {
                                            put("type", "document")
                                            put("url", part.url)
                                            put("fileName", part.fileName)
                                            put("mime", part.mime)
                                        },
                                    )
                                }
                                else -> Unit
                            }
                        }
                    }
                    val nodeHash = "${msg.id}|${node.selectIndex}|${node.messages.size}|${node.isFavorite}|${msg.isHidden}|${msg.translation}|$blocksJson|$modelName|$usageSummary".hashCode()
                    add(
                        buildJsonObject {
                            put("nodeId", node.id.toString())
                            put("messageId", msg.id.toString())
                            put("index", index)
                            put("hash", nodeHash.toString())
                            put("role", roleStr)
                            put("name", msg.name ?: if (isUser) userName else assistantName)
                            put("avatarUrl", "")
                            put("modelName", modelName)
                            put("timestamp", String.format(Locale.getDefault(), "%02d:%02d", msg.createdAt.hour, msg.createdAt.minute))
                            put("usageSummary", usageSummary)
                            put("isHidden", msg.isHidden)
                            put("isFavorite", node.isFavorite)
                            put("selectIndex", node.selectIndex)
                            put("swipeCount", node.messages.size)
                            put("translation", msg.translation.orEmpty())
                            put("isEditLocked", false)
                            put("blocks", blocksJson)
                        },
                    )
                }
            }
            buildJsonObject {
                put(
                    "theme",
                    buildJsonObject {
                        put("dark", isDark)
                        put("fg", colorScheme.onSurface.toCssHex())
                        put("muted", colorScheme.onSurfaceVariant.toCssHex())
                        put("primary", colorScheme.primary.toCssHex())
                        put("onPrimary", colorScheme.onPrimary.toCssHex())
                        put("surface", colorScheme.surfaceContainerHigh.copy(alpha = settings.displaySetting.bubbleOpacity.coerceIn(0.4f, 1f)).toCssHex())
                        put("surfaceUser", colorScheme.primaryContainer.copy(alpha = 0.72f).toCssHex())
                        put("surfaceElevated", colorScheme.surfaceContainerHighest.copy(alpha = 0.85f).toCssHex())
                        put("border", colorScheme.outlineVariant.copy(alpha = 0.45f).toCssHex())
                        put("padTopPx", topPadPx)
                        put("padBottomPx", bottomPadPx)
                        put("fontScale", settings.displaySetting.fontSizeRatio.toDouble())
                        put("showAssistantBubble", settings.displaySetting.showAssistantBubble)
                    },
                )
                put("nodes", nodesArr)
                put(
                    "errors",
                    buildJsonArray {
                        latestErrors.forEach { e ->
                            add(
                                buildJsonObject {
                                    put("id", e.id.toString())
                                    put("message", e.title ?: e.error.message ?: e.error.javaClass.simpleName)
                                },
                            )
                        }
                    },
                )
                put(
                    "suggestions",
                    buildJsonArray {
                        conversation.chatSuggestions.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
                    },
                )
                put("loading", loading)
                put("processingStatus", processingStatus.orEmpty())
                put("autoScroll", settings.displaySetting.enableAutoScroll)
            }.toString()
        }
        wv.evaluateJavascript("try{window.__rikkaChatStreamSync&&window.__rikkaChatStreamSync($payloadJson);}catch(e){}", null)
        if (conversation.messageNodes.isNotEmpty()) {
            controller.markReadyAndFlush()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            activeWebView?.let { wv ->
                TavernRuntimeManager.unregisterAuxWebView(wv)
                controller.ready = false
                controller.webView = null
                runCatching { wv.destroy() }
            }
            activeWebView = null
        }
    }

    AndroidView(
        modifier = modifier.fillMaxSize(),
        factory = { ctx ->
            TavernRuntimeManager.ensureContext(ctx)
            TavernRuntimeManager.ensureStarted(ctx)
            TavernRuntimeManager.appendLog("info", "[route3] creating single-WebView chat stream")
            WebView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                setBackgroundColor(AndroidColor.TRANSPARENT)
                overScrollMode = View.OVER_SCROLL_NEVER
                this.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    allowFileAccess = false
                    allowContentAccess = false
                    mediaPlaybackRequiresUserGesture = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                }
                webChromeClient = RikkaWebChromeClient(context = ctx, sourceTag = "route3-chat-stream")
                webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?,
                    ): WebResourceResponse? {
                        val url = request?.url ?: return null
                        return TavernRuntimeManager.interceptAsset(url, request.requestHeaders)
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        pageReady = true
                        TavernRuntimeManager.appendLog("info", "[route3] chat-stream.html loaded")
                    }
                }
                addJavascriptInterface(TavernRuntimeManager.TavernJsBridge(), "RikkaBridge")
                addJavascriptInterface(
                    ChatStreamJsBridge(
                        onScrollCallback = { _, canBack, _ -> controller.updateScrollState(canBack) },
                        onActionCallback = handleAction,
                    ),
                    "RikkaChatStream",
                )
                TavernRuntimeManager.registerAuxWebView(this, "chat-stream")
                controller.webView = this
                activeWebView = this
                loadUrl(CHAT_STREAM_URL)
            }
        },
    )

    actionsSheetNode?.let { node ->
        val msg = node.currentMessage
        val model = msg.modelId?.let { settings.findModelById(it) }
        ChatMessageActionsSheet(
            message = msg,
            model = model,
            onDelete = { onDelete(msg) },
            onDeleteSwipe = if (node.messages.size > 1 && onDeleteSwipe != null) {
                { onDeleteSwipe(node) }
            } else {
                null
            },
            onEdit = { onEdit(msg) },
            onShare = {
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, msg.toText())
                }
                runCatching { context.startActivity(Intent.createChooser(shareIntent, null)) }
            },
            onFork = { onForkMessage(msg) },
            onCreateCheckpoint = onCreateCheckpointMessage?.let { cb -> { cb(msg) } },
            onSelectAndCopy = { copySheetMessage = msg },
            isFavorite = node.isFavorite,
            onToggleFavorite = onToggleFavorite?.let { cb -> { cb(node) } },
            onToggleHidden = onToggleHidden?.let { cb -> { cb(node) } },
            onWebViewPreview = {
                val textContent = msg.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n\n") { it.text }.trim()
                if (textContent.isNotBlank()) {
                    val html = buildMarkdownPreviewHtml(context = context, markdown = textContent, colorScheme = colorScheme)
                    val cid = WebViewContentCache.store(context.cacheDir, html)
                    navController.navigate(Screen.WebView(contentId = cid))
                }
            },
            onDismissRequest = { actionsSheetNode = null },
        )
    }

    copySheetMessage?.let { msg ->
        ChatMessageCopySheet(message = msg, onDismissRequest = { copySheetMessage = null })
    }

    translateMessage?.let { msg ->
        LanguageSelectionDialog(
            onLanguageSelected = { locale ->
                translateMessage = null
                onTranslate?.invoke(msg, locale)
            },
            onClearTranslation = {
                translateMessage = null
                onClearTranslation(msg)
            },
            onDismissRequest = { translateMessage = null },
        )
    }

    confirmRegenMessage?.let { msg ->
        RikkaConfirmDialog(
            show = true,
            title = "重新生成回复",
            confirmText = "确定",
            dismissText = "取消",
            onConfirm = {
                confirmRegenMessage = null
                onRegenerate(msg)
            },
            onDismiss = { confirmRegenMessage = null },
            text = { androidx.compose.material3.Text("确定要从这条用户消息重新生成吗？") },
        )
    }
}
