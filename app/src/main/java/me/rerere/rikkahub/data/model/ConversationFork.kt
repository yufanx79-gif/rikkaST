package me.rerere.rikkahub.data.model

import kotlin.uuid.Uuid

private val forkTitleSuffixRegex = Regex("""\((\d+)\)$""")

internal fun forkConversationTitle(sourceTitle: String, existingTitles: Set<String>): String {
    // 源标题已带 (N) 后缀时递增序号，避免多次 fork 后叠加成 xxx(1)(1)(1)
    val suffix = forkTitleSuffixRegex.find(sourceTitle)
    val baseTitle = suffix?.let { sourceTitle.removeRange(it.range) } ?: sourceTitle
    val start = suffix?.groupValues?.get(1)?.toIntOrNull()?.plus(1) ?: 1
    return generateSequence(start) { it + 1 }
        .map { "$baseTitle($it)" }
        .first { it !in existingTitles }
}

/**
 * 从开头复制到 [messageId] 所在的节点（含），得到一个新会话；没有这条消息时返回 null。
 *
 * 继承助手、系统提示词、提示词注入、世界书、会话配置、工作目录、文件夹以及重映射后的群聊 `speakerMap`，
 * 标题在 [existingTitles] 中顺延编号。节点换新 id；本地附件经 [copyFile] 复制一份，互不影响。
 * 若传入合法的 [targetSwipeIndex]，最后一个复制节点的 `selectIndex` 将切换到该 swipe。
 */
internal fun Conversation.fork(
    messageId: Uuid,
    existingTitles: Set<String>,
    targetSwipeIndex: Int? = null,
    copyFile: (url: String) -> String,
): Conversation? {
    val nodeIndex = messageNodes.indexOfFirst { node -> node.messages.any { it.id == messageId } }
    if (nodeIndex == -1) return null
    val remappedSpeakerMap = linkedMapOf<Uuid, Uuid>()
    val copiedNodes = messageNodes.take(nodeIndex + 1).mapIndexed { idx, node ->
        val newNodeId = Uuid.random()
        speakerMap[node.id]?.let { speakerId ->
            remappedSpeakerMap[newNodeId] = speakerId
        }
        val effectiveSelectIndex = if (
            idx == nodeIndex &&
            targetSwipeIndex != null &&
            targetSwipeIndex in node.messages.indices
        ) {
            targetSwipeIndex
        } else {
            node.selectIndex
        }
        node.copy(
            id = newNodeId,
            messages = node.messages.map { message ->
                message.copy(parts = message.parts.map { it.mapLocalFileUrls(copyFile) })
            },
            selectIndex = effectiveSelectIndex,
        )
    }
    return Conversation(
        id = Uuid.random(),
        assistantId = assistantId,
        title = forkConversationTitle(title, existingTitles),
        messageNodes = copiedNodes,
        speakerMap = remappedSpeakerMap,
        customSystemPrompt = customSystemPrompt,
        modeInjectionIds = modeInjectionIds,
        lorebookIds = lorebookIds,
        config = config,
        workspaceCwd = workspaceCwd,
        folderId = folderId,
    )
}
