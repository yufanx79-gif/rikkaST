package me.rerere.rikkahub.data.knowledge.local

import kotlinx.serialization.Serializable

/**
 * 本地 ONNX 向量模型的清单定义（保存在每个模型目录的 `manifest.json` 中）。
 */
@Serializable
data class LocalModelManifest(
    val id: String,
    val name: String,
    val description: String = "",
    val modelFile: String = "model.onnx",
    val vocabFile: String = "vocab.txt",
    val dim: Int = 512,
    val maxLength: Int = 512,
    /** 池化策略："cls"（BGE 默认）或 "mean"（MiniLM / E5 / 通用 BERT） */
    val pooling: String = "cls",
    val lowercase: Boolean = false,
    val normalize: Boolean = true,
    /** 查询前缀（如 E5 系列为 "query: "，BGE v1.5 默认留空即可） */
    val queryPrefix: String = "",
    val modelSha256: String = "",
    val vocabSha256: String = "",
    val license: String = "",
    val source: String = "",
    val isCustom: Boolean = false,
)

/**
 * 已安装到本地存储的模型概要信息（用于 UI 展示）。
 */
data class InstalledLocalModel(
    val manifest: LocalModelManifest,
    val directoryPath: String,
    val totalSizeBytes: Long,
)

/**
 * 本地模型下载状态。
 */
sealed class LocalModelDownloadState {
    data object Idle : LocalModelDownloadState()
    data class Downloading(
        val modelId: String,
        val bytesDownloaded: Long,
        val totalBytes: Long,
        val statusText: String = "下载中…",
    ) : LocalModelDownloadState() {
        val progress: Float
            get() = if (totalBytes > 0L) (bytesDownloaded.toFloat() / totalBytes).coerceIn(0f, 1f) else 0f
    }

    data class Installing(
        val modelId: String,
        val statusText: String = "校验并解压模型…",
    ) : LocalModelDownloadState()

    data class Error(val message: String) : LocalModelDownloadState()
}
