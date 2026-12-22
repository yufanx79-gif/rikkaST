package me.rerere.rikkahub.ui.components.message

import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastAll
import androidx.compose.ui.util.fastForEach
import androidx.compose.ui.util.fastForEachIndexed
import androidx.core.content.FileProvider
import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isEmptyUIMessage
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Bookmark01
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.MusicNote03
import me.rerere.hugeicons.stroke.Video01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.isHidden
import me.rerere.rikkahub.data.model.replaceRegexes
import me.rerere.rikkahub.data.st.regex.RegexPlacement
import me.rerere.rikkahub.data.st.regex.getStRegexed
import me.rerere.rikkahub.data.st.regex.mergeActiveRegexScripts
import me.rerere.rikkahub.data.st.regex.mergeRegexScripts
import me.rerere.rikkahub.data.st.runtime.enabledPresetGroups
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.components.richtext.ZoomableAsyncImage
import me.rerere.rikkahub.ui.components.richtext.buildMarkdownPreviewHtml
import me.rerere.rikkahub.ui.components.webview.WebViewContentCache
import me.rerere.rikkahub.ui.components.ui.ChainOfThought
import me.rerere.rikkahub.ui.components.charts.ChartCard
import me.rerere.rikkahub.ui.components.charts.ChartSpec
import me.rerere.rikkahub.ui.components.ui.Favicon
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.modifier.shimmer
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.theme.LocalChatFontFamily
import me.rerere.rikkahub.ui.theme.rememberChatFontFamily
import me.rerere.rikkahub.ui.theme.extendColors
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.data.datastore.MessageBubbleStyle
import me.rerere.rikkahub.data.datastore.splitAssistantSegments
import me.rerere.rikkahub.ui.components.frosted.MessageBubbleContainer
import me.rerere.rikkahub.data.st.runtime.TavernRuntimeManager
import me.rerere.rikkahub.utils.navigateToChatPage
import me.rerere.rikkahub.utils.openUrl
import me.rerere.rikkahub.utils.toMessageTimeString
import me.rerere.rikkahub.utils.urlDecode
import kotlinx.datetime.toJavaLocalDateTime
import java.util.Locale
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid

/**
 * [v245 DIAG A0] 「中间格式标签」清单（用户实测里泄漏到正文的那批）。
 * 只用于诊断日志，**不参与任何渲染/裁剪决策** —— 是否该剥离由卡自己的显示正则决定。
 */
private val INTERMEDIATE_TAG_RE = Regex(
    "<(TASK_CHECK_PASS|TASK_FINAL|Interleaving|thinking|SUOT|UpdateVariable|Analysis|JSONPatch|scene|details)\\b",
    RegexOption.IGNORE_CASE,
)

@Composable
fun ChatMessage(
    node: MessageNode,
    modifier: Modifier = Modifier,
    loading: Boolean = false,
    model: Model? = null,
    assistant: Assistant? = null,
    extraModeInjectionIds: Set<Uuid> = emptySet(),
    lastMessage: Boolean = false,
    isHistoricalFloor: Boolean? = null,
    messageDepth: Int? = null,
    messageIndex: Int = 0,
    onFork: () -> Unit,
    onRegenerate: () -> Unit,
    onImpersonate: (() -> Unit)? = null,
    onEdit: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
    onDeleteSwipe: (() -> Unit)? = null,
    onUpdate: (MessageNode) -> Unit,
    isFavorite: Boolean = false,
    onToggleFavorite: (() -> Unit)? = null,
    onToggleHidden: (() -> Unit)? = null,
    onCreateCheckpoint: (() -> Unit)? = null,
    onTranslate: ((UIMessage, Locale) -> Unit)? = null,
    onClearTranslation: (UIMessage) -> Unit = {},
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
) {
    val message = node.messages[node.selectIndex]
    val settings = LocalSettings.current.displaySetting
    val chatFontFamily = LocalChatFontFamily.current ?: rememberChatFontFamily(settings)
    val textStyle = LocalTextStyle.current.copy(
        fontSize = LocalTextStyle.current.fontSize * settings.fontSizeRatio,
        lineHeight = LocalTextStyle.current.lineHeight * settings.fontSizeRatio,
        fontFamily = chatFontFamily
    )
    var showActionsSheet by remember { mutableStateOf(false) }
    var showSelectCopySheet by remember { mutableStateOf(false) }
    val navController = LocalNavController.current
    val context = LocalContext.current
    val colorScheme = MaterialTheme.colorScheme
    Column(
        modifier = modifier
            .fillMaxWidth()
            // ST /hide：隐藏消息淡化显示（仍保留在会话/UI 中，仅从提示词排除）
            .alpha(if (message.isHidden) 0.55f else 1f),
        horizontalAlignment = if (message.role == MessageRole.USER) Alignment.End else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (!message.parts.isEmptyUIMessage()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                ChatMessageAssistantAvatar(
                    message = message,
                    model = model,
                    assistant = assistant,
                    loading = loading,
                    modifier = Modifier.weight(1f)
                )
                ChatMessageUserAvatar(
                    message = message,
                    avatar = settings.userAvatar,
                    nickname = settings.userNickname,
                    modifier = Modifier.weight(1f)
                )
            }
        }
        ProvideTextStyle(textStyle) {
            MessagePartsBlock(
                messageKey = node.id.toString(),
                assistant = assistant,
                extraModeInjectionIds = extraModeInjectionIds,
                role = message.role,
                parts = message.parts,
                annotations = message.annotations,
                loading = shouldTreatMessageAsLoading(message.role, loading),
                model = model,
                onToolApproval = onToolApproval,
                onToolAnswer = onToolAnswer,
                onUserMessageClick = if (message.role == MessageRole.USER) onEdit else null,
                messageDepth = messageDepth ?: if (lastMessage) 0 else null,
                isHistoricalFloor = isHistoricalFloor ?: !lastMessage,
            )

            message.translation?.let { translation ->
                CollapsibleTranslationText(
                    content = translation,
                    onClickCitation = {}
                )
            }
        }

        val showActions = if (lastMessage) {
            !loading
        } else {
            message.parts.isEmptyUIMessage().not()
        }

        AnimatedVisibility(
            visible = showActions,
            enter = slideInVertically { it / 2 } + fadeIn(),
            exit = slideOutVertically { it / 2 } + fadeOut()
        ) {
            Column(
                modifier = Modifier.animateContentSize()
            ) {
                ChatMessageActionButtons(
                    message = message,
                    onRegenerate = onRegenerate,
                    onImpersonate = onImpersonate,
                    node = node,
                    onUpdate = onUpdate,
                    isLastMessage = lastMessage,
                    messageIndex = messageIndex,
                    onOpenActionSheet = {
                        showActionsSheet = true
                    },
                    onTranslate = onTranslate,
                    onClearTranslation = onClearTranslation
                )
            }
        }

        EditedFilesList(
            parts = message.parts,
            assistant = assistant,
        )

        if (settings.showDateTimeInMessage && !message.parts.isEmptyUIMessage()) {
            Text(
                text = message.createdAt.toJavaLocalDateTime().toMessageTimeString(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.secondary.copy(alpha = 0.5f),
                maxLines = 1,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }

        ProvideTextStyle(textStyle) {
            ChatMessageNerdLine(message = message)
        }

    }
    if (showActionsSheet) {
        ChatMessageActionsSheet(
            message = message,
            onEdit = onEdit,
            onDelete = onDelete,
            onDeleteSwipe = onDeleteSwipe,
            onShare = onShare,
            onFork = onFork,
            onCreateCheckpoint = onCreateCheckpoint,
            model = model,
            onSelectAndCopy = {
                showSelectCopySheet = true
            },
            isFavorite = isFavorite,
            onToggleFavorite = onToggleFavorite,
            onToggleHidden = onToggleHidden,
            onWebViewPreview = {
                val textContent = message.parts
                    .filterIsInstance<UIMessagePart.Text>()
                    .joinToString("\n\n") { it.text }
                    .trim()
                if (textContent.isNotBlank()) {
                    val htmlContent = buildMarkdownPreviewHtml(
                        context = context,
                        markdown = textContent,
                        colorScheme = colorScheme
                    )
                    val contentId = WebViewContentCache.store(context.cacheDir, htmlContent)
                    navController.navigate(Screen.WebView(contentId = contentId))
                }
            },
            onDismissRequest = {
                showActionsSheet = false
            }
        )
    }

    if (showSelectCopySheet) {
        ChatMessageCopySheet(
            message = message,
            onDismissRequest = {
                showSelectCopySheet = false
            }
        )
    }
}

@OptIn(FlowPreview::class)
@Composable
private fun MessagePartsBlock(
    assistant: Assistant?,
    extraModeInjectionIds: Set<Uuid> = emptySet(),
    role: MessageRole,
    model: Model?,
    parts: List<UIMessagePart>,
    annotations: List<UIMessageAnnotation>,
    loading: Boolean,
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onUserMessageClick: (() -> Unit)? = null,
    messageKey: String,
    messageDepth: Int? = null,
    isHistoricalFloor: Boolean = false,
) {
    val context = LocalContext.current
    val contentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)

    // 消息输出HapticFeedback
    val hapticFeedback = LocalHapticFeedback.current
    val settings = LocalSettings.current
    val stRegexScripts = remember(settings.regexScripts, settings.modeInjections, settings.tavernPresets, assistant, extraModeInjectionIds) { mergeActiveRegexScripts(settings, assistant, extraModeInjectionIds) }
    val partsState by rememberUpdatedState(parts)

    val handleClickCitation: (String) -> Unit = remember {
        handler@{ citationId ->
            partsState.forEach { part ->
                if (part is UIMessagePart.Tool && part.toolName == "search_web" && part.isExecuted) {
                    val outputText = part.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
                    val items =
                        runCatching { JsonInstant.parseToJsonElement(outputText).jsonObject["items"]?.jsonArray }.getOrNull()
                            ?: return@forEach
                    items.forEach { item ->
                        val id = item.jsonObject["id"]?.jsonPrimitive?.content ?: return@forEach
                        val url = item.jsonObject["url"]?.jsonPrimitive?.content ?: return@forEach
                        if (citationId == id) {
                            context.openUrl(url)
                            return@handler
                        }
                    }
                }
            }
        }
    }
    LaunchedEffect(settings.displaySetting) {
        snapshotFlow { partsState }
            .debounce(50.milliseconds)
            .collect { parts ->
                if (parts.isNotEmpty() && loading && settings.displaySetting.enableMessageGenerationHapticEffect) {
                    hapticFeedback.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                }
            }
    }

    // Render parts in original order (group thinking/tool as chain-of-thought)
    val groupedParts = remember(parts) { parts.groupMessageParts() }
    // [P0 修复] 崩溃：IllegalStateException: Asking for intrinsic measurements of SubcomposeLayout
    //
    // 工具卡片（BuiltinToolUIs 的 LazyColumn / FlowRow / ChatMessageTools 的 LazyRow、FlowRow）
    // 全部建立在 SubcomposeLayout 之上，而「助手气泡贴合内容」开关会走
    // Modifier.width(IntrinsicSize.Max)，Compose 在测宽度时会递归查询子级内在高度 ——
    // 一旦子级是 SubcomposeLayout 就直接抛异常整页崩溃。
    //
    // 真机复现：测试 A 调用 memory_* 工具后崩溃两次，栈顶是
    // ColumnMeasurePolicy.maxIntrinsicHeight -> NoIntrinsicsMeasurePolicy。
    //
    // 修法：只要这条消息含工具调用/思考链（这些块必然渲染工具卡片），就不做贴合内容，
    // 退化为满宽气泡 —— 与面板 HTML 的处理方式一致。纯文本消息行为完全不变。
    val hasToolOrThinkingBlock = remember(groupedParts) {
        groupedParts.any { it is MessagePartBlock.ThinkingBlock || it is MessagePartBlock.ChartBlock }
    }
    groupedParts.fastForEach { block ->
        when (block) {
            is MessagePartBlock.ThinkingBlock -> {
                if (block.steps.isNotEmpty()) {
                    val isReasoningOnlyBlock = block.steps.fastAll { it is ThinkingStep.ReasoningStep }
                    ChainOfThought(
                        modifier = Modifier.animateContentSize(),
                        steps = block.steps,
                        collapsedAdaptiveWidth = isReasoningOnlyBlock,
                        cardColors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = settings.displaySetting.bubbleOpacity),
                        ),
                    ) { step ->
                        when (step) {
                            is ThinkingStep.ReasoningStep -> {
                                key(step.reasoning.createdAt) {
                                    ChatMessageReasoningStep(
                                        reasoning = step.reasoning,
                                        model = model,
                                        assistant = assistant,
                                        collapsedAdaptiveWidth = isReasoningOnlyBlock,
                                        depth = messageDepth,
                                        extraModeInjectionIds = extraModeInjectionIds,
                                    )
                                }
                            }

                            is ThinkingStep.ToolStep -> {
                                key(step.tool.toolCallId.ifBlank { step.hashCode().toString() }) {
                                    ChatMessageToolStep(
                                        tool = step.tool,
                                        loading = loading && !step.tool.isExecuted,
                                        onToolApproval = onToolApproval,
                                        onToolAnswer = onToolAnswer,
                                    )
                                }
                            }

                            is ThinkingStep.ServerToolStep -> {
                                key(step.tool.toolCallId.ifBlank { step.hashCode().toString() }) {
                                    ChatMessageServerToolStep(tool = step.tool)
                                }
                            }
                        }
                    }
                }
            }

            is MessagePartBlock.ChartBlock -> key(block.index) {
                val spec = remember(block.tool.input) { ChartSpec.fromJson(block.tool.inputAsJson()) }
                spec?.let { ChartCard(spec = it) }
            }

            is MessagePartBlock.ContentBlock -> key(block.index) {
                when (val part = block.part) {
                    is UIMessagePart.Text -> if (shouldBufferAssistantStreaming(role, loading)) {
                        StreamingReceiveContainerCard(rawText = part.text)
                    } else {
                        // [v222 R4/R6] 只改「气泡容器层」：样式三选一（默认/毛玻璃/纯色）+ 磨砂玻璃 +
                        // 助手气泡贴合内容 + 分段多气泡。
                        // 红线：不碰 StTextContent / MessageHtmlBlock 内部渲染、尺寸换算与滚动行为
                        // （1 CSS px == 1 dp、--rikka-fg、PanelScrollBridge 全部原样）。
                        // [v233] 助手级消息样式覆盖：assistant.messageStyleOverride 非 null 时覆盖分块字段
                        val msgStyle = me.rerere.rikkahub.data.datastore.resolveMessageStyle(
                            settings.messageStyle,
                            assistant?.messageStyleOverride,
                        )
                        // [v227 D5] 容器分支判据统一走 MessageBubbleContainer.bubbleContainerKind，
                        // 本文件不再自行算 useStyledBubble（两处判据曾不一致 -> 真机缺陷）。
                        // R6-②：分段显示为多个气泡。只在「数据 -> 气泡」边界拆，
                        // 且**面板消息（HTML）永不参与拆分**（用与 StTextContent 同一个判据）。
                        val partIsRawHtmlPanel = remember(part.text) {
                            shouldRenderAsHtmlPanel(part.text)
                        }
                        val segments = if (
                            !loading &&
                            role == MessageRole.ASSISTANT &&
                            msgStyle.splitSegmentsAsBubbles &&
                            !partIsRawHtmlPanel
                        ) {
                            splitAssistantSegments(part.text)
                        } else {
                            listOf(part.text)
                        }
                        // [v226 D1] 分段渲染：N 段必须**垂直排列**。
                        // 旧实现把 N 段直接铺进 SelectionContainer —— SelectionContainer 内部是
                        // 「所有子级叠放在同一位置」的布局（它只为单条文本设计），于是多段互相叠画
                        // （真机：后段压前段，「我是2」盖在「我是1」上）。这里显式用 Column 串起来。
                        // 单段（用户消息 / 未开分段开关）仍走原路径，零行为变化。
                        val emitSegments: @Composable () -> Unit = {
                            segments.forEachIndexed { segIndex, segText ->
                                val segKey = if (segIndex == 0) messageKey else messageKey + "#" + segIndex
                                key(segKey) {
                                    // [v226 D2] 判定面板 HTML 必须用「渲染后」的文本：
                                    // StTextContent 是按 regex 替换**之后**的文本决定走 WebView 面板还是
                                    // Markdown，旧实现却用原始 part.text 判定 wrapContent，两者不一致 ——
                                    // 当显示正则把预设开场白替换成 HTML 面板时，气泡仍走收缩路径，而面板是
                                    // AndroidView（intrinsics 恒为 0）→ width(IntrinsicSize.Max) 把气泡压成
                                    // 0 宽，面板又是「整高渲染」→ 真机表现为「很细很长的一条竖线」。
                                    val activeUserName = remember(settings.personas, settings.activePersonaId, settings.displaySetting.userNickname) {
                                        settings.personas.firstOrNull { it.id == settings.activePersonaId }?.name
                                            ?: settings.displaySetting.userNickname.ifBlank { "User" }
                                    }
                                    val regexResult = rememberStRegexedTextWithStatus(
                                        text = segText,
                                        scripts = stRegexScripts,
                                        assistant = assistant,
                                        scope = if (role == MessageRole.USER) AssistantAffectScope.USER else AssistantAffectScope.ASSISTANT,
                                        placement = if (role == MessageRole.USER) RegexPlacement.USER_INPUT else RegexPlacement.AI_OUTPUT,
                                        depth = messageDepth,
                                        userName = activeUserName,
                                        conversationId = TavernRuntimeManager.activeConversationId,
                                        loading = loading,
                                    )
                                    val segRendered = regexResult.text
                                    val segIsPanelHtml = remember(segRendered) {
                                        shouldRenderAsHtmlPanel(segRendered)
                                    }
                                    // [v245 DIAG A0] 中间格式标签泄漏取证（用户反馈：「大小姐」卡
                                    // 「助手输出的消息有大量代码内容」）。
                                    //
                                    // 关键区分：这段文本是**显示正则已经应用过**的结果
                                    //（rememberStRegexedText → RegexPlacement.AI_OUTPUT）。
                                    //   · 这里**还有**标签 ⇒ 卡的 15 条显示正则里根本没有针对这些标签的规则
                                    //     （实测：卡只覆盖 UpdateVariable / Analysis / 对白美化 / 状态栏 / 世界风云）；
                                    //   · 这里**没有**标签 ⇒ 泄漏发生在渲染之前（流式中间态 / 分段），是另一条链路。
                                    // 下一轮真机日志一次可判，不再靠猜。
                                    LaunchedEffect(segKey, segRendered) {
                                        if (segRendered.length < 24) return@LaunchedEffect
                                        val hit = INTERMEDIATE_TAG_RE.find(segRendered)?.value
                                        if (hit != null) {
                                            TavernRuntimeManager.appendLog(
                                                "warn",
                                                "[render] 渲染文本仍含中间格式标签 tag=$hit key=$segKey " +
                                                    "isPanel=$segIsPanelHtml len=${segRendered.length} " +
                                                    "head=" + segRendered.take(120).replace('\n', ' '),
                                            )
                                        }
                                    }
                                    // [v229b 主人反馈] 有时多出一条「空白的小气泡」：显示正则把某段内容清空，
                                    // 或分段切出了纯空白段 —— 渲染后为 blank 的段仍然画了带背景的气泡。
                                    // 修复 = 渲染后为 blank 的段（多段时）不再包气泡壳，只渲染空内容
                                    //（MarkdownBlock 对空文本高度为 0，视觉上等于该段不存在）；
                                    // 单段全空保持原样，避免整楼被正则清空后楼层彻底消失。
                                    val segIsEmpty = segRendered.isBlank() && segments.size > 1
                                    // [v229 P0-1] 渲染/面板气泡恢复「正常气泡模式」：
                                    //   满宽 + **零测量 + 零宽度反馈**。主人已拍板放弃「渲染气泡贴合内容」
                                    //   （v229 开场提示词 §1.2 A / §35.1）：面板消息走 AndroidView（intrinsics 恒为 0），
                                    //   任何「测量 -> Modifier.width -> 再测量」都是闭环反馈，结构上不可能稳定。
                                    val segBubble: @Composable () -> Unit = {
                                        Column(modifier = Modifier.padding(8.dp)) {
                                            if (regexResult.isComputing) {
                                                Row(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .padding(bottom = 6.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                ) {
                                                    CircularProgressIndicator(
                                                        modifier = Modifier.size(12.dp),
                                                        strokeWidth = 1.5.dp,
                                                    )
                                                    Text(
                                                        text = "正在应用显示正则与预设排版规则…",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    )
                                                }
                                            }
                                            StTextContent(
                                                messageKey = segKey,
                                                content = segRendered,
                                                loading = loading,
                                                onClickCitation = handleClickCitation,
                                                isHistoricalFloor = isHistoricalFloor,
                                            )
                                        }
                                    }
                                    val bubbleModifier = Modifier
                                    if (!segIsEmpty) MessageBubbleContainer(
                                        setting = msgStyle,
                                        isUser = role == MessageRole.USER,
                                        bubbleOpacity = settings.displaySetting.bubbleOpacity,
                                        showAssistantBubble = settings.displaySetting.showAssistantBubble,
                                        modifier = if (segIsPanelHtml || !loading) bubbleModifier else bubbleModifier.animateContentSize(),
                                        // 含工具/思考链时禁止贴合内容：工具卡片内部是 SubcomposeLayout，
                                        // 与 width(IntrinsicSize.Max) 冲突会直接崩溃（见 hasToolOrThinkingBlock）
                                        wrapContent = msgStyle.assistantBubbleWrapContent &&
                                            !segIsPanelHtml && !hasToolOrThinkingBlock,
                                        onClick = if (role == MessageRole.USER) {
                                            { onUserMessageClick?.invoke() }
                                        } else {
                                            null
                                        },
                                        bubbleContent = segBubble,
                                        bareContent = {
                                            // 尺寸动画统一由 MessageBubbleContainer 的 BARE 外层
                                            // Box 应用；内容层不再重复挂 animateContentSize，
                                            // 避免同一内容产生两个互相牵制的动画测量节点。
                                            Column {
                                                if (regexResult.isComputing) {
                                                    Row(
                                                        modifier = Modifier
                                                            .fillMaxWidth()
                                                            .padding(bottom = 6.dp),
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                    ) {
                                                        CircularProgressIndicator(
                                                            modifier = Modifier.size(12.dp),
                                                            strokeWidth = 1.5.dp,
                                                        )
                                                        Text(
                                                            text = "正在应用显示正则与预设排版规则…",
                                                            style = MaterialTheme.typography.labelSmall,
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        )
                                                    }
                                                }
                                                StTextContent(
                                                    messageKey = segKey,
                                                    content = segRendered,
                                                    loading = loading,
                                                    onClickCitation = handleClickCitation,
                                                    isHistoricalFloor = isHistoricalFloor,
                                                )
                                            }
                                        },
                                    )
                                } // key(segKey)
                            } // forEachIndexed
                        } // emitSegments
                        val textContent = @Composable {
                            if (segments.size > 1) {
                                // 每段一个独立气泡，段间距 8dp（v226 P1 建议形态 A）。
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    emitSegments()
                                }
                            } else {
                                emitSegments()
                            }
                        }

                        // 流式生成期间不启用 SelectionContainer（原注释保留，见 git 历史）。
                        if (loading) {
                            textContent()
                        } else {
                            SelectionContainer {
                                textContent()
                            }
                        }
                    }

                    is UIMessagePart.Video -> {
                        Surface(
                            tonalElevation = 2.dp,
                            onClick = {
                                val intent = Intent(Intent.ACTION_VIEW)
                                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                intent.data = FileProvider.getUriForFile(
                                    context,
                                    "${context.packageName}.fileprovider",
                                    part.url.toUri().toFile()
                                )
                                val chooserIndent = Intent.createChooser(intent, null)
                                context.startActivity(chooserIndent)
                            },
                            modifier = Modifier,
                            shape = RoundedCornerShape(8.dp),
                        ) {
                            Box(modifier = Modifier.size(72.dp), contentAlignment = Alignment.Center) {
                                Icon(HugeIcons.Video01, null)
                            }
                        }
                    }

                    is UIMessagePart.Audio -> {
                        Surface(
                            tonalElevation = 2.dp,
                            onClick = {
                                val intent = Intent(Intent.ACTION_VIEW)
                                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                intent.data = FileProvider.getUriForFile(
                                    context,
                                    "${context.packageName}.fileprovider",
                                    part.url.toUri().toFile()
                                )
                                val chooserIndent = Intent.createChooser(intent, null)
                                context.startActivity(chooserIndent)
                            },
                            modifier = Modifier,
                            shape = RoundedCornerShape(50),
                            color = MaterialTheme.colorScheme.secondaryContainer
                        ) {
                            ProvideTextStyle(MaterialTheme.typography.labelSmall) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = HugeIcons.MusicNote03,
                                        contentDescription = null,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                    }

                    is UIMessagePart.Image -> {
                        val isImageLoading =
                            part.url.isBlank() || part.url.matches(Regex("^data:image/[^;]*;base64,\\s*$"))
                        if (isImageLoading) {
                            Box(
                                modifier = Modifier
                                    .size(72.dp)
                                    .clip(MaterialTheme.shapes.medium)
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                    .shimmer(isLoading = true)
                            )
                        } else {
                            ZoomableAsyncImage(
                                model = part.url,
                                contentDescription = null,
                                modifier = Modifier
                                    .clip(MaterialTheme.shapes.medium)
                                    .height(72.dp)
                            )
                        }
                    }

                    is UIMessagePart.Document -> {
                        Surface(
                            tonalElevation = 2.dp,
                            onClick = {
                                val intent = Intent(Intent.ACTION_VIEW)
                                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                intent.data = FileProvider.getUriForFile(
                                    context,
                                    "${context.packageName}.fileprovider",
                                    part.url.toUri().toFile()
                                )
                                val chooserIndent = Intent.createChooser(intent, null)
                                context.startActivity(chooserIndent)
                            },
                            modifier = Modifier,
                            shape = RoundedCornerShape(50),
                            color = MaterialTheme.colorScheme.tertiaryContainer
                        ) {
                            ProvideTextStyle(MaterialTheme.typography.labelSmall) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    when (part.mime) {
                                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> {
                                            Icon(
                                                painter = painterResource(R.drawable.docx),
                                                contentDescription = null,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }

                                        "application/pdf" -> {
                                            Icon(
                                                painter = painterResource(R.drawable.pdf),
                                                contentDescription = null,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }

                                        else -> {
                                            Icon(
                                                imageVector = HugeIcons.File02,
                                                contentDescription = null,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                    }

                                    Text(
                                        text = part.fileName,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.widthIn(max = 200.dp)
                                    )
                                }
                            }
                        }
                    }

                    else -> {
                        // Skip unknown part types (e.g., deprecated ToolCall, ToolResult, Search)
                    }
                }
            }
        }
    }

    // Annotations (always rendered at the end)
    if (annotations.isNotEmpty()) {
        Column(
            modifier = Modifier.animateContentSize(),
        ) {
            var expand by remember { mutableStateOf(false) }
            if (expand) {
                ProvideTextStyle(
                    MaterialTheme.typography.labelMedium.copy(
                        color = MaterialTheme.extendColors.gray8.copy(alpha = 0.65f)
                    )
                ) {
                    Column(
                        modifier = Modifier
                            .drawWithContent {
                                drawContent()
                                drawRoundRect(
                                    color = contentColor.copy(alpha = 0.2f),
                                    size = Size(width = 10f, height = size.height),
                                )
                            }
                            .padding(start = 16.dp)
                            .padding(4.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        annotations.fastForEachIndexed { index, annotation ->
                            when (annotation) {
                                is UIMessageAnnotation.UrlCitation -> {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Favicon(annotation.url, modifier = Modifier.size(20.dp))
                                        Text(
                                            text = buildAnnotatedString {
                                                append("${index + 1}. ")
                                                withLink(LinkAnnotation.Url(annotation.url)) {
                                                    append(annotation.title.urlDecode())
                                                }
                                            }
                                        )
                                    }
                                }

                                is UIMessageAnnotation.CharacterCardData -> Unit
                                is UIMessageAnnotation.ExampleMessage -> Unit
                                is UIMessageAnnotation.PresetSlot -> Unit
                                is UIMessageAnnotation.Hidden -> {
                                    Text(
                                        text = stringResource(R.string.st_message_hidden_marker),
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                }

                                is UIMessageAnnotation.StCheckpointLink -> {
                                    val navController = LocalNavController.current
                                    TextButton(
                                        onClick = {
                                            runCatching { Uuid.parse(annotation.conversationId) }
                                                .getOrNull()
                                                ?.let { checkpointId ->
                                                    navigateToChatPage(navController, chatId = checkpointId)
                                                }
                                        },
                                    ) {
                                        Icon(
                                            imageVector = HugeIcons.Bookmark01,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Text(
                                            text = stringResource(
                                                R.string.st_message_checkpoint_marker,
                                                annotation.name,
                                            ),
                                            style = MaterialTheme.typography.labelMedium,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            TextButton(
                onClick = {
                    expand = !expand
                }
            ) {
                Text(stringResource(R.string.citations_count, annotations.size))
            }
        }
    }
}


internal fun shouldTreatMessageAsLoading(role: MessageRole, loading: Boolean): Boolean =
    loading && role != MessageRole.USER

internal fun shouldBufferAssistantStreaming(role: MessageRole, loading: Boolean): Boolean =
    role == MessageRole.ASSISTANT && loading

internal fun formatStreamingBufferPreview(rawText: String, maxPreviewChars: Int = 4000): String {
    if (rawText.length <= maxPreviewChars) return rawText
    return "…（前略 ${rawText.length - maxPreviewChars} 字）\n" + rawText.takeLast(maxPreviewChars)
}

@Composable
private fun StreamingReceiveContainerCard(
    rawText: String,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    val statusText = if (rawText.isEmpty()) {
        "正在等待回复进入容器…"
    } else {
        "正在接收回复到容器中…（已接收 ${rawText.length} 字）"
    }
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 1.8.dp,
                )
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (rawText.isNotEmpty()) {
                    TextButton(
                        onClick = { expanded = !expanded },
                    ) {
                        Text(
                            text = if (expanded) "收起原文" else "查看原文",
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }
            if (expanded && rawText.isNotEmpty()) {
                val preview = remember(rawText) { formatStreamingBufferPreview(rawText) }
                Text(
                    text = preview,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 2.dp),
                )
            }
        }
    }
}
