package me.rerere.rikkahub.ui.pages.chat

import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import me.rerere.rikkahub.ui.components.ai.ChatBlurPolicy

import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.ArrowDownDouble
import me.rerere.hugeicons.stroke.ArrowUpDouble
import me.rerere.hugeicons.stroke.CursorPointer01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Cancel01
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.surfaceColorAtElevation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalScrollCaptureInProgress
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastCoerceAtLeast
import androidx.compose.ui.zIndex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.withConversation
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.ui.components.message.ChatMessage
import me.rerere.rikkahub.ui.components.ui.ErrorCardsDisplay
import me.rerere.rikkahub.ui.hooks.ImeLazyListAutoScroller
import me.rerere.rikkahub.ui.theme.ChatFontProvider
import me.rerere.rikkahub.utils.plus
import me.rerere.ui.components.ListSelectableItem
import me.rerere.ui.components.Tooltip
import kotlin.math.roundToInt
import kotlin.uuid.Uuid

private const val TAG = "ChatList"
private const val LoadingIndicatorKey = "LoadingIndicator"
private const val ScrollBottomKey = "ScrollBottomKey"

@Composable
fun ChatList(
    innerPadding: PaddingValues,
    conversation: Conversation,
    state: LazyListState,
    loading: Boolean,
    processingStatus: String? = null,
    previewMode: Boolean,
    settings: Settings,
    hazeState: HazeState? = null,
    isMemoryCritical: Boolean = false,
    errors: List<ChatError> = emptyList(),
    onDismissError: (Uuid) -> Unit = {},
    onClearAllErrors: () -> Unit = {},
    onRegenerate: (UIMessage) -> Unit = {},
    onImpersonate: ((UIMessage) -> Unit)? = null,
    onEdit: (UIMessage) -> Unit = {},
    onForkMessage: (UIMessage) -> Unit = {},
    onCreateCheckpointMessage: ((UIMessage) -> Unit)? = null,
    onDelete: (UIMessage) -> Unit = {},
    onDeleteSwipe: ((MessageNode) -> Unit)? = null,
    onUpdateMessage: (MessageNode) -> Unit = {},
    onToggleHidden: ((MessageNode) -> Unit)? = null,
    onClickSuggestion: (String) -> Unit = {},
    onTranslate: ((UIMessage, java.util.Locale) -> Unit)? = null,
    onClearTranslation: (UIMessage) -> Unit = {},
    onJumpToMessage: (Int) -> Unit = {},
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onToggleFavorite: ((MessageNode) -> Unit)? = null,
    onConversationSystemPromptChange: ((String?) -> Unit)? = null,
    scrollAnchor: ChatScrollAnchorState? = null,
    chatStreamController: ChatStreamController? = null,
) {
    AnimatedContent(
        targetState = previewMode,
        label = "ChatListMode",
        transitionSpec = {
            (fadeIn() + scaleIn(initialScale = 0.8f) togetherWith fadeOut() + scaleOut(targetScale = 0.8f))
        }
    ) { target ->
        if (target) {
            ChatListPreview(
                innerPadding = innerPadding,
                conversation = conversation,
                settings = settings,
                hazeState = hazeState,
                isMemoryCritical = isMemoryCritical,
                onJumpToMessage = onJumpToMessage,
                animatedVisibilityScope = this@AnimatedContent,
            )
        } else if (settings.displaySetting.enableSingleWebViewChatStream) {
            val activeController = chatStreamController ?: remember { ChatStreamController() }
            SingleWebViewChatStream(
                innerPadding = innerPadding,
                conversation = conversation,
                loading = loading,
                processingStatus = processingStatus,
                settings = settings,
                controller = activeController,
                errors = errors,
                onDismissError = onDismissError,
                onRegenerate = onRegenerate,
                onEdit = onEdit,
                onForkMessage = onForkMessage,
                onCreateCheckpointMessage = onCreateCheckpointMessage,
                onDelete = onDelete,
                onDeleteSwipe = onDeleteSwipe,
                onUpdateMessage = onUpdateMessage,
                onToggleHidden = onToggleHidden,
                onClickSuggestion = onClickSuggestion,
                onTranslate = onTranslate,
                onClearTranslation = onClearTranslation,
                onToolApproval = onToolApproval,
                onToggleFavorite = onToggleFavorite,
            )
        } else {
            ChatListNormal(
                innerPadding = innerPadding,
                conversation = conversation,
                state = state,
                loading = loading,
                processingStatus = processingStatus,
                settings = settings,
                hazeState = hazeState,
                isMemoryCritical = isMemoryCritical,
                errors = errors,
                onDismissError = onDismissError,
                onClearAllErrors = onClearAllErrors,
                onRegenerate = onRegenerate,
                onImpersonate = onImpersonate,
                onEdit = onEdit,
                onForkMessage = onForkMessage,
                onCreateCheckpointMessage = onCreateCheckpointMessage,
                onDelete = onDelete,
                onDeleteSwipe = onDeleteSwipe,
                onUpdateMessage = onUpdateMessage,
                onToggleHidden = onToggleHidden,
                onClickSuggestion = onClickSuggestion,
                onTranslate = onTranslate,
                onClearTranslation = onClearTranslation,
                animatedVisibilityScope = this@AnimatedContent,
                onToolApproval = onToolApproval,
                onToolAnswer = onToolAnswer,
                onToggleFavorite = onToggleFavorite,
                onConversationSystemPromptChange = onConversationSystemPromptChange,
                scrollAnchor = scrollAnchor,
            )
        }
    }
}

// 顶部渐隐：消息滚到标题栏下面时逐渐透明，从状态栏一直淡出到标题栏下沿之外，保证标题可读。
// 纯色背景走轻量前景渐变遮罩（零 Offscreen FBO），自定义背景图/渐变背景才走 DstIn 离屏合成，
// 既避免背景被盖住，又避免纯色模式下每帧全屏 Offscreen FBO 与 WebView 瓦片争抢显存。
internal fun Modifier.topFadingEdge(
    height: Dp,
    solidBackgroundColor: Color? = null,
    allowOffscreenMask: Boolean = true,
): Modifier = if (solidBackgroundColor != null) {
    this.drawWithCache {
        val fadeHeight = height.toPx()
        val scrim = Brush.verticalGradient(
            0f to solidBackgroundColor,
            0.6f to solidBackgroundColor.copy(alpha = 0.85f),
            1f to Color.Transparent,
            startY = 0f,
            endY = fadeHeight,
        )
        onDrawWithContent {
            drawContent()
            drawRect(scrim, size = Size(size.width, fadeHeight))
        }
    }
} else if (!allowOffscreenMask) {
    // 路线 ①：自定义背景 + 含 WebView 面板的防闪烁安全模式下，跳过全屏 Offscreen FBO + DstIn。
    this
} else {
    this
        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        .drawWithCache {
            val fadeHeight = height.toPx()
            val brush = Brush.verticalGradient(
                0f to Color.Transparent,
                0.6f to Color.Black.copy(alpha = 0.15f),
                1f to Color.Black,
                startY = 0f,
                endY = fadeHeight,
            )
            onDrawWithContent {
                drawContent()
                drawRect(brush, size = Size(size.width, fadeHeight), blendMode = BlendMode.DstIn)
            }
        }
}

@Composable
private fun BoxScope.ChatScrollStateObserverAndJumper(
    state: LazyListState,
    showMessageJumper: Boolean,
    messageJumperOnLeft: Boolean,
    captureProgress: Boolean,
    scope: CoroutineScope,
) {
    var isRecentScroll by remember { mutableStateOf(false) }
    LaunchedEffect(state.isScrollInProgress) {
        me.rerere.rikkahub.ui.components.message.TavernPanelLoadScheduler.setListScrolling(state.isScrollInProgress)
        if (state.isScrollInProgress) {
            isRecentScroll = true
            delay(1500)
            isRecentScroll = false
        } else {
            delay(1500)
            isRecentScroll = false
        }
    }
    MessageJumper(
        show = isRecentScroll && !state.isScrollInProgress && showMessageJumper && !captureProgress,
        onLeft = messageJumperOnLeft,
        scope = scope,
        state = state,
    )
}

@Composable
private fun ChatListNormal(
    innerPadding: PaddingValues,
    conversation: Conversation,
    state: LazyListState,
    loading: Boolean,
    processingStatus: String? = null,
    settings: Settings,
    hazeState: HazeState? = null,
    isMemoryCritical: Boolean = false,
    errors: List<ChatError>,
    onDismissError: (Uuid) -> Unit,
    onClearAllErrors: () -> Unit,
    onRegenerate: (UIMessage) -> Unit,
    onImpersonate: ((UIMessage) -> Unit)?,
    onEdit: (UIMessage) -> Unit,
    onForkMessage: (UIMessage) -> Unit,
    onCreateCheckpointMessage: ((UIMessage) -> Unit)?,
    onDelete: (UIMessage) -> Unit,
    onDeleteSwipe: ((MessageNode) -> Unit)?,
    onUpdateMessage: (MessageNode) -> Unit,
    onToggleHidden: ((MessageNode) -> Unit)?,
    onClickSuggestion: (String) -> Unit,
    onTranslate: ((UIMessage, java.util.Locale) -> Unit)?,
    onClearTranslation: (UIMessage) -> Unit,
    animatedVisibilityScope: AnimatedVisibilityScope,
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onToggleFavorite: ((MessageNode) -> Unit)? = null,
    onConversationSystemPromptChange: ((String?) -> Unit)? = null,
    scrollAnchor: ChatScrollAnchorState? = null,
) {
    val scope = rememberCoroutineScope()
    val loadingState by rememberUpdatedState(loading)
    val conversationUpdated by rememberUpdatedState(conversation)
    val density = LocalDensity.current
    val activity = LocalContext.current as? me.rerere.rikkahub.RouteActivity

    DisposableEffect(Unit) {
        val listener: (Boolean) -> Boolean = { isVolumeUp ->
            if (settings.displaySetting.enableVolumeKeyScroll) {
                // 列表视口包含标题栏和输入区遮住的部分，翻页时只按可见区域计算
                val coveredPx = with(density) {
                    (innerPadding.calculateTopPadding() + 32.dp + innerPadding.calculateBottomPadding()).toPx()
                }
                val scrollAmount = (state.layoutInfo.viewportSize.height - coveredPx) *
                    settings.displaySetting.volumeKeyScrollRatio
                scope.launch { state.scrollBy(if (isVolumeUp) -scrollAmount else scrollAmount) }
                true
            } else false
        }
        activity?.volumeKeyListeners?.add(listener)
        onDispose {
            activity?.volumeKeyListeners?.remove(listener)
        }
    }

    /**
     * 判断列表当前是否「已经贴到底部」。
     *
     * [P0 修复] 旧实现只判断 `lastPos <= inputPos - 8`，在**内容不足一屏**时
     * （例如只有开场白、或只有一两条消息）恒为 true。于是每次
     * `visibleItemsInfo` 变化都会触发 `requestScrollToItem(lastIndex)`，
     * 而该 API 会把目标 item 对齐到视口**顶部** —— 用户看到的就是
     * 「输入消息点发送，列表跳到最上面」。
     *
     * 正确语义（对齐聊天类 App 的通行做法）：
     *  - 内容不足一屏：整个列表本来就全部可见，**不需要任何滚动**；
     *  - 内容超过一屏：只有当最后一项的底边已经进入视口底部附近时，
     *    才认为「用户正停在底部」，此时新消息才应自动跟随。
     */
    fun List<LazyListItemInfo>.isAtBottom(): Boolean {
        // [P0 修复 · 2026-11-19] 这里原来用 `lastOrNull()` —— 那是
        // **视口内最后一个可见项**，不是列表的最后一项！
        //
        // 后果（用户实测反馈）：共 10 层楼，用户停在第 5 层，
        // visibleItemsInfo.lastOrNull() 是第 6 层，它的底边当然在视口内 →
        // isAtBottom() 恒为 true → 只要 loadingState 为真就每帧把他拽到底部。
        // 用户观感就是「我在第 2 层发消息，它自己跳到第 1 层 / 开场白」。
        //
        // 正确语义：必须是**列表真正的最后一项**（index == totalItemsCount - 1）
        // 落在视口内，才算「贴底」。
        val layout = state.layoutInfo
        val total = layout.totalItemsCount
        if (total <= 0) return false
        // 没有任何可滚动空间 = 内容不足一屏，全部可见，不需要滚动
        if (!state.canScrollForward && !state.canScrollBackward) return true
        // 只有「真正的最后一项」出现在视口里，才可能贴底。
        val trueLast = firstOrNull { it.index == total - 1 } ?: return false
        val inputBarHeight = with(density) { innerPadding.calculateBottomPadding().toPx() }
        val lastPos = trueLast.offset + trueLast.size
        val inputPos = (layout.viewportEndOffset - inputBarHeight.roundToInt())
        // 容差放宽到 24px：流式输出时最后一项高度每帧都在涨，
        // 8px 容差会让它在「刚好差一点」时反复判定 false→true→false，形成抖动。
        return lastPos <= inputPos - 24
    }

    /**
     * [P0 新增 · 2026-11-19] 「用户是否停在底部附近」—— 用于**自动跟随**判定。
     *
     * 与 [isAtBottom] 的区别：
     *  - [isAtBottom]：最后一项**贴到**底部（严格），用于「要不要显示回到底部按钮」；
     *  - [isCloseToBottom]：最后一项**在视口内可见**（宽松），用于「新消息来了要不要跟随」。
     *
     * 为什么要宽松：流式输出时最后一项高度每帧都在涨，严格的「贴底」判定会在
     * 阈值附近反复 true/false 抖动，导致列表一抽一抽。只要用户还能看到最后一项，
     * 就认为他在跟随，滚动是符合预期的。
     */
    fun LazyListState.isCloseToBottom(): Boolean {
        val info = layoutInfo
        val total = info.totalItemsCount
        if (total <= 0) return true
        // 内容不足一屏：本来全部可见
        if (!canScrollForward && !canScrollBackward) return true
        // 列表真正的最后一项出现在可见项里 → 用户在底部附近
        return info.visibleItemsInfo.any { it.index == total - 1 }
    }

    /**
     * 内容不足一屏时无需滚动；否则把最后一项滚到「底部对齐」。
     *
     * 直接用 `requestScrollToItem` 有一个陷阱：它把目标对齐到**顶部**。
     * 对聊天列表来说这会让最后一条消息跳到屏幕最上方，观感就是「跳顶」。
     * 这里用 `scrollToItem(index, scrollOffset)` 让目标贴底：
     * offset = 视口高度（正向偏移 = 目标顶部在视口底部之外，即贴底）。
     */
    suspend fun LazyListState.scrollToBottomSafely(lastIndex: Int) =
        scrollToBottomAligned(lastIndex)

    // 聊天选择
    val selectedItems = remember { mutableStateListOf<Uuid>() }
    var selecting by remember { mutableStateOf(false) }
    var showExportSheet by remember { mutableStateOf(false) }

    val pinMode = scrollAnchor != null && !scrollAnchor.followReply
    val lastNodeMinHeight = scrollAnchor?.rememberLastNodeMinHeight(
        listState = state,
        nodes = conversation.messageNodes,
        bottomKey = ScrollBottomKey,
    )

    // 自动跟随键盘滚动
    ImeLazyListAutoScroller(
        lazyListState = state,
        allowScroll = { delta -> scrollAnchor?.allowsImeScroll(delta) ?: true },
    )

    val assistant = remember(
        settings.assistants,
        conversation.assistantId,
        conversation.config,
        conversation.modeInjectionIds,
        conversation.lorebookIds,
    ) {
        // 工作区等配置在会话开始后以会话上固定的为准
        settings.getAssistantById(conversation.assistantId)?.withConversation(conversation)
    }
    val modelById = remember(settings.providers) {
        settings.providers
            .flatMap { it.models }
            .associateBy { it.id }
    }
    val lastMessageIndex = conversation.messageNodes.lastIndex

    Box(
        modifier = Modifier
            .fillMaxSize(),
    ) {
        // 自动滚动到底部（流式输出跟随）
        //
        // [P0 修复 · 2026-11-19] 原实现是：
        //   LaunchedEffect(state) { snapshotFlow { visibleItemsInfo }.collect { ... 滚到底 ... } }
        // 三个问题叠加，正是用户说的「我在第 2 层发消息，它自己跳到第 1 层 / 开场白」：
        //
        // 1. `snapshotFlow { visibleItemsInfo }` 在**滚动过程中每一帧**都发射。
        //    而滚到底本身又会改变 visibleItemsInfo → 再次发射 → 再滚 —— 回弹抖动。
        // 2. 判断用的是 `visibleItemsInfo.isAtBottom()`，
        //    旧 isAtBottom 拿的是「视口内最后可见项」而非列表最后一项（已单独修）。
        // 3. 只要 `loadingState` 为真（流式输出期间一直为真），任何一帧判定成立就强制滚到底，
        //    用户根本无法在生成过程中向上翻看历史 —— 一翻就被拽回去。
        //
        // 新语义（对齐微信/Telegram 的通行做法）：
        //  - 只在**消息条数增加**时考虑跟随，不再订阅滚动帧；
        //  - 跟随的前提是「用户本来就停在底部」（用户手动上滑则不跟）；
        //  - 用户手动上滑后设置 sticky 标志，本次生成期间不再打扰，直到他滚回底部。
        var userDisengagedFollow by remember(conversationUpdated.id) { mutableStateOf(false) }
        LaunchedEffect(state.isScrollInProgress) {
            if (!state.isScrollInProgress) {
                userDisengagedFollow = state.canScrollForward && !state.isCloseToBottom()
            }
        }
        val streamingTailSignature = remember(conversationUpdated.messageNodes, loadingState) {
            if (!loadingState) 0
            else conversationUpdated.messageNodes.lastOrNull()?.currentMessage?.parts?.sumOf { part ->
                when (part) {
                    is UIMessagePart.Text -> part.text.length
                    is UIMessagePart.Reasoning -> part.reasoning.length
                    else -> 1
                }
            } ?: 0
        }
        if (settings.displaySetting.enableAutoScroll && !pinMode) {
            LaunchedEffect(conversationUpdated.messageNodes.size, streamingTailSignature) {
                userDisengagedFollow = ChatAutoScrollPolicy.resolveDisengagedAfterStateCheck(
                    wasDisengaged = userDisengagedFollow,
                    isScrollInProgress = state.isScrollInProgress,
                    canScrollForward = state.canScrollForward,
                    isCloseToBottom = state.isCloseToBottom(),
                )
                if (!ChatAutoScrollPolicy.shouldFollowStreaming(
                        enableAutoScroll = settings.displaySetting.enableAutoScroll,
                        isLoading = loadingState,
                        userDisengagedFollow = userDisengagedFollow,
                    )
                ) return@LaunchedEffect
                delay(80L)
                if (!userDisengagedFollow && !state.isScrollInProgress) {
                    state.scrollToBottomAligned(conversationUpdated.messageNodes.lastIndex.coerceAtLeast(0))
                }
            }
        }

        // 判断最近是否滚动，并同步至面板加载调度器（阶段 6.2：快速滑动期间延后挂载 WebView）
        DisposableEffect(Unit) {
            onDispose {
                me.rerere.rikkahub.ui.components.message.TavernPanelLoadScheduler.setListScrolling(false)
            }
        }
        val currentAssistant = settings.getCurrentAssistant()
        val hasCustomBackground = assistant?.useGradientBackground == true ||
            assistant?.background != null ||
            currentAssistant.useGradientBackground ||
            currentAssistant.background != null
        val backgroundColor = MaterialTheme.colorScheme.background

        val assistantRecencyRanks = remember(conversation.messageNodes) {
            me.rerere.rikkahub.ui.components.message.PanelKeepAlivePolicy.computeAssistantRecencyRanks(
                conversation.messageNodes.map { it.currentMessage.role },
            )
        }

        val activePanelKeys by me.rerere.rikkahub.ui.components.message.ActivePanelWebViewPool.activeKeysFlow.collectAsState()
        val hasWebViewPanels = activePanelKeys.isNotEmpty() || remember(conversation.messageNodes) {
            conversation.messageNodes.any { node ->
                node.currentMessage.parts.any { p ->
                    p is me.rerere.ai.ui.UIMessagePart.Text &&
                        me.rerere.rikkahub.ui.components.message.shouldRenderAsHtmlPanel(p.text)
                }
            }
        }
        val antiFlickerSafeMode = settings.displaySetting.enableWebViewAntiFlickerSafeMode
        val allowOffscreenFade = ChatBlurPolicy.shouldAllowOffscreenFadingEdge(
            hasWebViewPanels = hasWebViewPanels,
            antiFlickerSafeMode = antiFlickerSafeMode,
        )
        val attachListHaze = hazeState != null && ChatBlurPolicy.shouldAttachListHazeSource(
            enableBlurEffect = settings.displaySetting.enableBlurEffect,
            isMemoryCritical = isMemoryCritical,
            hasWebViewPanels = hasWebViewPanels,
            antiFlickerSafeMode = antiFlickerSafeMode,
        )

        ChatFontProvider(displaySetting = settings.displaySetting) {
            LazyColumn(
                state = state,
                // 顶部留白放进 contentPadding，让消息可以滚动到透明标题栏下面
                contentPadding = PaddingValues(16.dp) + PaddingValues(
                    top = innerPadding.calculateTopPadding(),
                    bottom = 32.dp + innerPadding.calculateBottomPadding(),
                ),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier
                    .fillMaxSize()
                    .topFadingEdge(
                        height = innerPadding.calculateTopPadding() + 24.dp,
                        solidBackgroundColor = if (hasCustomBackground) null else backgroundColor,
                        allowOffscreenMask = allowOffscreenFade,
                    )
                    .then(
                        if (attachListHaze && hazeState != null) {
                            Modifier.hazeSource(state = hazeState, zIndex = 1f)
                        } else {
                            Modifier
                        }
                    ),
            ) {
            itemsIndexed(
                items = conversation.messageNodes,
                key = { index, item -> item.id },
                contentType = { _, item -> item.currentMessage.role.name },
            ) { index, node ->
                val isLast = index == lastMessageIndex
                val isAnchor = pinMode && node.id == scrollAnchor.nodeId
                val columnModifier = if (pinMode && isLast && lastNodeMinHeight != null) {
                    Modifier.chatAnchorMinHeight(lastNodeMinHeight)
                } else {
                    Modifier
                }
                Column(modifier = columnModifier) {
                    Box(
                        modifier = if (isAnchor) Modifier.chatAnchorMessage(scrollAnchor) else Modifier,
                    ) {
                        ListSelectableItem(
                            key = node.id,
                            onSelectChange = {
                                if (!selectedItems.contains(node.id)) {
                                    selectedItems.add(node.id)
                                } else {
                                    selectedItems.remove(node.id)
                                }
                            },
                            selectedKeys = selectedItems,
                            enabled = selecting,
                        ) {
                            ChatMessage(
                                node = node,
                                model = node.currentMessage.modelId?.let(modelById::get)
                                    ?: node.currentMessage.snapshotModel(),
                                assistant = assistant,
                                extraModeInjectionIds = conversation.modeInjectionIds,
                                loading = loading && isLast,
                                onRegenerate = {
                                    onRegenerate(node.currentMessage)
                                },
                                onImpersonate = onImpersonate?.let { callback -> { callback(node.currentMessage) } },
                                onEdit = {
                                    onEdit(node.currentMessage)
                                },
                                onFork = {
                                    onForkMessage(node.currentMessage)
                                },
                                onDelete = {
                                    onDelete(node.currentMessage)
                                },
                                onDeleteSwipe = onDeleteSwipe?.let { callback -> { callback(node) } },
                                onCreateCheckpoint = onCreateCheckpointMessage?.let { callback -> { callback(node.currentMessage) } },
                                onToggleHidden = onToggleHidden?.let { callback -> { callback(node) } },
                                onShare = {
                                    selecting = true
                                    selectedItems.clear()
                                    val currentNodes = conversationUpdated.messageNodes
                                    val idx = currentNodes.indexOfFirst { it.id == node.id }
                                    if (idx >= 0) {
                                        selectedItems.addAll(currentNodes.subList(0, idx + 1).map { it.id })
                                    }
                                },
                                onUpdate = {
                                    onUpdateMessage(it)
                                },
                                isFavorite = node.isFavorite,
                                onToggleFavorite = {
                                    onToggleFavorite?.invoke(node)
                                },
                                onTranslate = onTranslate,
                                onClearTranslation = onClearTranslation,
                                onToolApproval = onToolApproval,
                                onToolAnswer = onToolAnswer,
                                lastMessage = isLast,
                                isHistoricalFloor = !me.rerere.rikkahub.ui.components.message.PanelKeepAlivePolicy.isWithinAssistantKeepAliveWindow(
                                    assistantRecencyRanks.getOrElse(index) { -1 },
                                ),
                                messageDepth = (lastMessageIndex - index).coerceAtLeast(0),
                                messageIndex = index,
                            )
                        }
                    }
                    if (pinMode && loading && isLast) {
                        Row(
                            modifier = Modifier.padding(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            ContainedLoadingIndicator(
                                modifier = Modifier.size(28.dp)
                            )
                            AnimatedVisibility(
                                visible = processingStatus != null,
                            ) {
                                Text(
                                    text = processingStatus ?: "",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            if (!loading && assistant?.allowConversationSystemPrompt == true && onConversationSystemPromptChange != null) {
                item(key = "ConversationSystemPrompt") {
                    ConversationSystemPromptButton(
                        customSystemPrompt = conversation.customSystemPrompt,
                        onSystemPromptChange = onConversationSystemPromptChange,
                    )
                }
            }

            if (loading && (!pinMode || conversation.messageNodes.isEmpty())) {
                item(LoadingIndicatorKey) {
                    Row(
                        modifier = Modifier.padding(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        ContainedLoadingIndicator(
                            modifier = Modifier.size(28.dp)
                        )
                        AnimatedVisibility(
                            visible = processingStatus != null,
                        ) {
                            Text(
                                text = processingStatus ?: "",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            // 为了能正确滚动到这
            item(ScrollBottomKey) {
                Spacer(
                    Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                )
            }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            // 错误消息卡片
            ErrorCardsDisplay(
                errors = errors,
                onDismissError = onDismissError,
                onClearAllErrors = onClearAllErrors,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .zIndex(5f)
            )

            // 完成选择
            AnimatedVisibility(
                visible = selecting,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .offset(y = -(48).dp),
                enter = slideInVertically(
                    initialOffsetY = { it * 2 },
                ),
                exit = slideOutVertically(
                    targetOffsetY = { it * 2 },
                ),
            ) {
                HorizontalFloatingToolbar(
                    expanded = true,
                ) {
                    Tooltip(
                        tooltip = {
                            Text("Clear selection")
                        }
                    ) {
                        IconButton(
                            onClick = {
                                selecting = false
                                selectedItems.clear()
                            }
                        ) {
                            Icon(HugeIcons.Cancel01, null)
                        }
                    }
                    Tooltip(
                        tooltip = {
                            Text("Select all")
                        }
                    ) {
                        IconButton(
                            onClick = {
                                if (selectedItems.isNotEmpty()) {
                                    selectedItems.clear()
                                } else {
                                    selectedItems.addAll(conversation.messageNodes.map { it.id })
                                }
                            }
                        ) {
                            Icon(HugeIcons.CursorPointer01, null)
                        }
                    }
                    Tooltip(
                        tooltip = {
                            Text("Confirm")
                        }
                    ) {
                        FilledIconButton(
                            onClick = {
                                selecting = false
                                val messages = conversation.messageNodes.filter { it.id in selectedItems }
                                if (messages.isNotEmpty()) {
                                    showExportSheet = true
                                }
                            }
                        ) {
                            Icon(HugeIcons.Tick01, null)
                        }
                    }
                }
            }

            // 导出对话框
            ChatExportSheet(
                visible = showExportSheet,
                onDismissRequest = {
                    showExportSheet = false
                    selectedItems.clear()
                },
                conversation = conversation,
                selectedMessages = if (showExportSheet) {
                    conversation.messageNodes.filter { it.id in selectedItems }.map { it.currentMessage }
                } else {
                    emptyList()
                }
            )

            val captureProgress = LocalScrollCaptureInProgress.current

            // 隔离滚动状态读取，避免开始/停止滚动触发整个 ChatListNormal 重组
            ChatScrollStateObserverAndJumper(
                state = state,
                showMessageJumper = settings.displaySetting.showMessageJumper,
                messageJumperOnLeft = settings.displaySetting.messageJumperOnLeft,
                captureProgress = captureProgress,
                scope = scope,
            )

            // Suggestion
            if (conversation.chatSuggestions.isNotEmpty() && !captureProgress) {
                ChatSuggestionsRow(
                    conversation = conversation,
                    onClickSuggestion = onClickSuggestion,
                    modifier = Modifier.align(Alignment.BottomCenter)
                )
            }
        }
    }
}

/**
 * 提取包含搜索词的文本片段，确保匹配词在开头可见
 */
private fun extractMatchingSnippet(
    text: String,
    query: String
): String {
    if (query.isBlank()) {
        return text
    }

    val matchIndex = text.indexOf(query, ignoreCase = true)
    if (matchIndex == -1) {
        return text
    }

    // 直接从匹配词开始显示，确保匹配词在最前面
    val snippet = text.substring(matchIndex)

    // 只在前面有内容时添加省略号
    return if (matchIndex > 0) {
        "...$snippet"
    } else {
        snippet
    }
}

private fun buildHighlightedText(
    text: String,
    query: String,
    highlightColor: Color
): AnnotatedString {
    if (query.isBlank()) {
        return AnnotatedString(text)
    }

    return buildAnnotatedString {
        var startIndex = 0
        var index = text.indexOf(query, startIndex, ignoreCase = true)

        while (index >= 0) {
            // 添加高亮前的文本
            append(text.substring(startIndex, index))

            // 添加高亮文本
            withStyle(
                style = SpanStyle(
                    background = highlightColor,
                    color = Color.Black
                )
            ) {
                append(text.substring(index, index + query.length))
            }

            startIndex = index + query.length
            index = text.indexOf(query, startIndex, ignoreCase = true)
        }

        // 添加剩余文本
        if (startIndex < text.length) {
            append(text.substring(startIndex))
        }
    }
}

@Composable
private fun ChatListPreview(
    innerPadding: PaddingValues,
    conversation: Conversation,
    settings: Settings,
    hazeState: HazeState? = null,
    isMemoryCritical: Boolean = false,
    animatedVisibilityScope: AnimatedVisibilityScope,
    onJumpToMessage: (Int) -> Unit
) {
    var searchQuery by remember { mutableStateOf("") }

    // 过滤消息，同时保留原始 index 避免后续 O(n) indexOf 查找
    val filteredMessages = remember(conversation.messageNodes, searchQuery) {
        if (searchQuery.isBlank()) {
            conversation.messageNodes.mapIndexed { index, node -> index to node }
        } else {
            conversation.messageNodes.mapIndexed { index, node -> index to node }
                .filter { (_, node) -> node.currentMessage.toText().contains(searchQuery, ignoreCase = true) }
        }
    }

    Column(
        modifier = Modifier
            .padding(top = innerPadding.calculateTopPadding())
            .fillMaxSize()
            .then(
                if (hazeState != null && ChatBlurPolicy.shouldAttachDualHazeSources(settings.displaySetting.enableBlurEffect, isMemoryCritical)) {
                    Modifier.hazeSource(state = hazeState, zIndex = 1f)
                } else {
                    Modifier
                }
            ),
    ) {
        // 搜索框
        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            placeholder = { Text(stringResource(R.string.history_page_search)) },
            leadingIcon = {
                Icon(
                    imageVector = HugeIcons.Search01,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
            },
            trailingIcon = {
                if (searchQuery.isNotEmpty()) {
                    IconButton(onClick = { searchQuery = "" }) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = "Clear",
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            },
            singleLine = true,
            shape = CircleShape,
            maxLines = 1,
        )

        // 消息预览
        LazyColumn(
            contentPadding = PaddingValues(16.dp) + PaddingValues(bottom = 32.dp + innerPadding.calculateBottomPadding()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            itemsIndexed(
                items = filteredMessages,
                key = { index, item -> item.second.id },
            ) { _, (originalIndex, node) ->
                val message = node.currentMessage
                val isUser = message.role == me.rerere.ai.core.MessageRole.USER
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(
                            if (!isUser) Modifier.padding(end = 24.dp) else Modifier
                        ),
                    horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
                ) {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = if (isUser) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Row(
                            modifier = Modifier
                                .clickable {
                                    onJumpToMessage(originalIndex)
                                }
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val highlightColor = MaterialTheme.colorScheme.tertiaryContainer
                            val highlightedText = remember(searchQuery, message) {
                                val fullText = message.toText().trim().ifBlank { "[...]" }
                                val messageText = extractMatchingSnippet(
                                    text = fullText,
                                    query = searchQuery
                                )
                                buildHighlightedText(
                                    text = messageText,
                                    query = searchQuery,
                                    highlightColor = highlightColor
                                )
                            }
                            Text(
                                text = highlightedText,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatSuggestionsRow(
    modifier: Modifier = Modifier,
    conversation: Conversation,
    onClickSuggestion: (String) -> Unit
) {
    LazyRow(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items(conversation.chatSuggestions) { suggestion ->
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .clickable {
                        onClickSuggestion(suggestion)
                    }
                    .background(MaterialTheme.colorScheme.surfaceColorAtElevation(2.dp))
                    .padding(vertical = 4.dp, horizontal = 8.dp),
            ) {
                Text(
                    text = suggestion,
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}

@Composable
private fun BoxScope.MessageJumper(
    show: Boolean,
    onLeft: Boolean,
    scope: CoroutineScope,
    state: LazyListState
) {
    AnimatedVisibility(
        visible = show,
        modifier = Modifier.align(if (onLeft) Alignment.CenterStart else Alignment.CenterEnd),
        enter = slideInHorizontally(
            initialOffsetX = { if (onLeft) -it * 2 else it * 2 },
        ),
        exit = slideOutHorizontally(
            targetOffsetX = { if (onLeft) -it * 2 else it * 2 },
        )
    ) {
        Column(
            modifier = Modifier.padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Surface(
                onClick = {
                    scope.launch {
                        state.scrollToItem(0)
                    }
                },
                shape = CircleShape,
                tonalElevation = 4.dp,
                color = MaterialTheme.colorScheme.surfaceColorAtElevation(
                    4.dp
                ).copy(alpha = 0.65f)
            ) {
                Icon(
                    imageVector = HugeIcons.ArrowUpDouble,
                    contentDescription = null,
                    modifier = Modifier
                        .padding(4.dp)
                )
            }
            Surface(
                onClick = {
                    scope.launch {
                        state.animateScrollToItem(
                            (state.firstVisibleItemIndex - 1).fastCoerceAtLeast(
                                0
                            )
                        )
                    }
                },
                shape = CircleShape,
                tonalElevation = 4.dp,
                color = MaterialTheme.colorScheme.surfaceColorAtElevation(
                    4.dp
                ).copy(alpha = 0.65f)
            ) {
                Icon(
                    imageVector = HugeIcons.ArrowUp01,
                    contentDescription = null,
                    modifier = Modifier
                        .padding(4.dp)
                )
            }
            Surface(
                onClick = {
                    scope.launch {
                        state.animateScrollToItem(state.firstVisibleItemIndex + 1)
                    }
                },
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceColorAtElevation(
                    4.dp
                ).copy(alpha = 0.65f)
            ) {
                Icon(
                    imageVector = HugeIcons.ArrowDown01,
                    contentDescription = null,
                    modifier = Modifier
                        .padding(4.dp)
                )
            }
            Surface(
                onClick = {
                    scope.launch {
                        state.scrollToItem(state.layoutInfo.totalItemsCount - 1)
                    }
                },
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceColorAtElevation(
                    4.dp
                ).copy(alpha = 0.65f),
            ) {
                Icon(
                    imageVector = HugeIcons.ArrowDownDouble,
                    contentDescription = stringResource(R.string.chat_page_scroll_to_bottom),
                    modifier = Modifier
                        .padding(4.dp)
                )
            }
        }
    }
}

/**
 * 把列表滚到「最后一项贴底」的位置。
 *
 * ## 为什么不用 `requestScrollToItem(lastIndex)`
 *
 * `LazyListState.requestScrollToItem(index)` 的语义是把目标 item 对齐到视口**顶部**。
 * 对聊天列表来说，这会让最后一条消息跳到屏幕最上方 —— 用户观感就是
 * 「发送后列表跳到顶」。
 *
 * 正确做法：`scrollToItem(index, scrollOffset)`，`scrollOffset` 为正表示
 * 目标 item 的顶部位于视口起点**之下**这么多像素；给一个视口高度即可让
 * 目标贴底。
 *
 * ## 内容不足一屏时不滚动
 *
 * 此时 `canScrollForward` 与 `canScrollBackward` 都为 false，本来就没有
 * 可滚动空间。强行 scrollToItem 会把内容顶到屏幕上方，形成「只有开场白时
 * 跳到最上面」的现象。
 */
suspend fun LazyListState.scrollToBottomAligned(lastIndex: Int) {
    if (lastIndex < 0) return
    // 等一帧确保新插入消息与尾部 5dp 哨兵 ScrollBottomKey 已完成 Compose 测量，
    // 避免 onPersisted 早于布局测量时误判 !canScrollForward && !canScrollBackward。
    withFrameNanos { }
    val layout = layoutInfo
    if (layout.totalItemsCount <= 0) return
    if (!canScrollForward && !canScrollBackward) return
    val targetIndex = ChatAutoScrollPolicy.resolveBottomTargetIndex(
        totalItemsCount = layout.totalItemsCount,
        fallbackLastIndex = lastIndex,
    )
    try {
        scrollToItem(targetIndex)
        val viewportPx = (layoutInfo.viewportEndOffset - layoutInfo.viewportStartOffset).toFloat()
        if (viewportPx > 0f) {
            var guard = 0
            while (canScrollForward && guard < 8) {
                scrollBy(viewportPx)
                guard++
            }
        }
    } catch (e: CancellationException) {
        // 绝不吞掉协程取消，防止并发滚底被取消后回退为裸 scrollToItem(lastIndex) 强行拉回消息顶部！
        throw e
    } catch (_: Throwable) {
        // 列表布局变更等非取消异常忽略，避免把视图顶回消息开头
    }
}
