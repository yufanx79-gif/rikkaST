package me.rerere.ai.provider

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.ImageGenSize
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import kotlin.uuid.Uuid

// 提供商实现
// 采用无状态设计，使用时除了需要传入需要的参数外，还需要传入provider setting作为参数
interface Provider<T : ProviderSetting> {
    suspend fun listModels(providerSetting: T): List<Model>

    /** 查询额度，见 [ProviderQuota]。不支持或没有开启时返回 null */
    suspend fun getQuota(providerSetting: T): ProviderQuota? = null

    suspend fun getBalance(providerSetting: T): String {
        return (getQuota(providerSetting) as? ProviderQuota.Balance)?.value ?: "TODO"
    }

    suspend fun generateText(
        providerSetting: T,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult

    suspend fun streamText(
        providerSetting: T,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk>

    suspend fun generateEmbedding(
        providerSetting: T,
        params: EmbeddingGenerationParams,
    ): EmbeddingGenerationResult {
        error("Embedding generation is not supported")
    }

    suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams,
    ): Flow<ImageGenerationItem> {
        error("Image generation is not supported")
    }

    suspend fun editImage(
        providerSetting: ProviderSetting,
        params: ImageEditParams,
    ): Flow<ImageGenerationItem> {
        error("Image edit is not supported")
    }
}

@Serializable
data class TextGenerationResult(
    val id: String,
    val model: String,
    val message: UIMessage,
    val finishReason: String? = null,
    val usage: TokenUsage? = null,
)

@Serializable
enum class ToolChoice {
    AUTO,
    REQUIRED,
}

@Serializable
data class TextGenerationParams(
    val model: Model,
    val temperature: Float? = null,
    val topP: Float? = null,
    val maxTokens: Int? = null,
    val tools: List<Tool> = emptyList(),
    val toolChoice: ToolChoice = ToolChoice.AUTO,
    val reasoningLevel: ReasoningLevel = ReasoningLevel.OFF,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBody: List<CustomBody> = emptyList(),
    val sessionId: String? = Uuid.random().toString(),
    /**
     * [v247] 请求 top-N logprobs（ST `logprobs.js` 需要）。
     *
     * 0 = 不下发该字段（默认，与改动前完全一致）。
     * >0 时在请求体里加 `logprobs: N` 与 `top_logprobs: N`，并把响应里的
     * `choices[].logprobs.content[]` 挂到消息 metadata 上，供 JS 读取。
     *
     * 为什么要加：ST 的 logprobs 面板/导出脚本依赖逐 token 概率。
     * 之前宿主请求从不带这个参数，JS 层永远拿不到数据（假完成）。
     */
    val logprobs: Int = 0,
    /**
     * SillyTavern 高级采样器参数（DRY / XTC / Mirostat / Dynatemp / Smoothing）。
     * 默认 null = 不下发任何扩展字段，保证商用严格校验 API 零回归。
     */
    val advancedSamplers: AdvancedSamplers? = null,
    /** 指定必须调用的单一函数名（仅在 toolChoice == REQUIRED 时生效），对齐 OpenAI/Gemini allowedFunctionNames。 */
    val forcedToolName: String? = null,
    /** 对齐 ST use_sysprompt / use_makersuite_sysprompt：true=前导 system 入 systemInstruction；false=全部转为 user；null=保持默认兼容。 */
    val useSystemInstruction: Boolean? = null,
    /** 预设 show_thoughts 提示（仅在未显式关闭思考时生效）。 */
    val includeThoughtsOverride: Boolean? = null,
)

@Serializable
data class AdvancedSamplers(
    val dryMultiplier: Float = 0f,
    val dryBase: Float = 1.75f,
    val dryAllowedLength: Int = 2,
    val dryPenaltyLastN: Int = 0,
    val drySequenceBreakers: List<String> = emptyList(),
    val xtcThreshold: Float = 0.1f,
    val xtcProbability: Float = 0f,
    val mirostatMode: Int = 0,
    val mirostatTau: Float = 5.0f,
    val mirostatEta: Float = 0.1f,
    val dynatemp: Boolean = false,
    val minTemp: Float = 0f,
    val maxTemp: Float = 2.0f,
    val dynatempExponent: Float = 1.0f,
    val smoothingFactor: Float = 0f,
    val smoothingCurve: Float = 1.0f,
) {
    /**
     * 纯函数：清洗非有限浮点（NaN/Infinity）、钳位越界采样器参数并归一倒挂的 minTemp/maxTemp 区间。
     */
    fun sanitized(): AdvancedSamplers {
        fun cleanNonNeg(v: Float, fallback: Float): Float =
            if (!v.isFinite()) fallback else v.coerceAtLeast(0f)
        fun cleanPos(v: Float, fallback: Float): Float =
            if (!v.isFinite() || v <= 0f) fallback else v
        val rawMin = cleanNonNeg(minTemp, 0f)
        val rawMax = cleanNonNeg(maxTemp, 2.0f)
        return copy(
            dryMultiplier = if (!dryMultiplier.isFinite() || dryMultiplier <= 0f) 0f else dryMultiplier,
            dryBase = cleanPos(dryBase, 1.75f),
            dryAllowedLength = dryAllowedLength.coerceAtLeast(0),
            dryPenaltyLastN = if (dryPenaltyLastN < -1) -1 else dryPenaltyLastN,
            xtcThreshold = if (!xtcThreshold.isFinite()) 0.1f else xtcThreshold.coerceIn(0f, 1f),
            xtcProbability = if (!xtcProbability.isFinite() || xtcProbability <= 0f) 0f else xtcProbability.coerceIn(0f, 1f),
            mirostatMode = if (mirostatMode in 1..2) mirostatMode else 0,
            mirostatTau = cleanNonNeg(mirostatTau, 5.0f),
            mirostatEta = cleanNonNeg(mirostatEta, 0.1f),
            minTemp = minOf(rawMin, rawMax),
            maxTemp = maxOf(rawMin, rawMax),
            dynatempExponent = cleanPos(dynatempExponent, 1.0f),
            smoothingFactor = if (!smoothingFactor.isFinite() || smoothingFactor <= 0f) 0f else smoothingFactor,
            smoothingCurve = cleanPos(smoothingCurve, 1.0f),
        )
    }

    fun hasAnyActive(): Boolean =
        (dryMultiplier.isFinite() && dryMultiplier > 0f) ||
            (xtcProbability.isFinite() && xtcProbability > 0f) ||
            mirostatMode in 1..2 ||
            dynatemp ||
            (smoothingFactor.isFinite() && smoothingFactor > 0f)
}

@Serializable
data class ImageGenerationParams(
    val model: Model,
    val prompt: String,
    val numOfImages: Int = 1,
    val size: String = ImageGenSize.AUTO.value,
    val partialImages: Int = 2,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBody: List<CustomBody> = emptyList(),
)

@Serializable
data class ImageEditParams(
    val model: Model,
    val prompt: String,
    val images: List<String>,
    val numOfImages: Int = 1,
    val size: String = ImageGenSize.AUTO.value,
    val partialImages: Int = 2,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBody: List<CustomBody> = emptyList(),
)

@Serializable
data class EmbeddingGenerationParams(
    val model: Model,
    val input: List<String>,
    val dimensions: Int? = null,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBody: List<CustomBody> = emptyList(),
)

@Serializable
data class EmbeddingGenerationResult(
    val model: String,
    val embeddings: List<List<Float>>,
)

@Serializable
data class CustomHeader(
    val name: String,
    val value: String
)

@Serializable
data class CustomBody(
    val key: String,
    val value: JsonElement
)
