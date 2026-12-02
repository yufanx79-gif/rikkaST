package me.rerere.rikkahub.data.knowledge.local

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.Closeable
import java.io.File
import kotlin.math.sqrt

/**
 * 本地 ONNX 向量推理封装，支持 Android 与 JVM 单测共用。
 * - 自动适配模型声明的输入张量名（支持 2 输入 `input_ids`+`attention_mask` 与 3 输入 `+token_type_ids`）；
 * - 自动适配 2D (`[batch, hidden]`) 与 3D (`[batch, seq, hidden]`) 输出；
 * - 支持 CLS 池化与 Attention-Mask 加权 Mean 池化，以及 L2 归一化。
 */
class LocalOnnxEmbedder(
    val manifest: LocalModelManifest,
    private val modelFile: File,
    private val tokenizer: WordPieceTokenizer,
    private val numThreads: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 4),
) : Closeable {

    private val lock = Any()
    private var env: OrtEnvironment? = null
    private var session: OrtSession? = null

    private fun ensureSession(): Pair<OrtEnvironment, OrtSession> {
        synchronized(lock) {
            val existingEnv = env
            val existingSession = session
            if (existingEnv != null && existingSession != null) {
                return existingEnv to existingSession
            }
            require(modelFile.exists() && modelFile.length() > 0L) {
                "本地模型文件不存在或为空: ${modelFile.absolutePath}"
            }
            val ortEnv = OrtEnvironment.getEnvironment()
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(numThreads)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            val ortSession = ortEnv.createSession(modelFile.absolutePath, opts)
            opts.close()
            env = ortEnv
            session = ortSession
            return ortEnv to ortSession
        }
    }

    /**
     * 批量计算文本语义向量。内部按小批次运行以控制峰值内存。
     */
    fun embed(texts: List<String>, isQuery: Boolean = false, batchSize: Int = 8): List<List<Float>> {
        if (texts.isEmpty()) return emptyList()
        val results = ArrayList<List<Float>>(texts.size)
        val prefix = if (isQuery && manifest.queryPrefix.isNotEmpty()) manifest.queryPrefix else ""
        for (chunk in texts.chunked(batchSize.coerceAtLeast(1))) {
            val prepared = if (prefix.isNotEmpty()) chunk.map { prefix + it } else chunk
            results.addAll(runBatch(prepared))
        }
        return results
    }

    private fun runBatch(texts: List<String>): List<List<Float>> {
        val (ortEnv, ortSession) = ensureSession()
        val encoded = tokenizer.encodeBatch(texts, maxLength = manifest.maxLength)
        val inputNames = ortSession.inputNames

        val tensors = LinkedHashMap<String, OnnxTensor>(3)
        try {
            if ("input_ids" in inputNames) {
                tensors["input_ids"] = OnnxTensor.createTensor(ortEnv, encoded.inputIds)
            }
            if ("attention_mask" in inputNames) {
                tensors["attention_mask"] = OnnxTensor.createTensor(ortEnv, encoded.attentionMask)
            }
            if ("token_type_ids" in inputNames) {
                tensors["token_type_ids"] = OnnxTensor.createTensor(ortEnv, encoded.tokenTypeIds)
            }
            require(tensors.isNotEmpty()) {
                "ONNX 模型输入张量名不兼容（期望包含 input_ids，实际: $inputNames）"
            }

            synchronized(lock) {
                ortSession.run(tensors).use { output ->
                    val rawVal = output[0].value
                    return extractEmbeddings(rawVal, encoded.attentionMask)
                }
            }
        } finally {
            tensors.values.forEach { runCatching { it.close() } }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun extractEmbeddings(
        rawValue: Any?,
        attentionMask: Array<LongArray>,
    ): List<List<Float>> {
        val useMean = manifest.pooling.equals("mean", ignoreCase = true)
        return when (rawValue) {
            is Array<*> -> {
                val first = rawValue.firstOrNull()
                when (first) {
                    is FloatArray -> {
                        // 2D: [batch, hidden]
                        (rawValue as Array<FloatArray>).map { vec ->
                            finalizeVector(vec.copyOf())
                        }
                    }
                    is Array<*> -> {
                        // 3D: [batch, seq_len, hidden]
                        val batch3d = rawValue as Array<Array<FloatArray>>
                        batch3d.mapIndexed { b, seq ->
                            val pooled = if (useMean) {
                                meanPool(seq, attentionMask[b])
                            } else {
                                seq[0].copyOf()
                            }
                            finalizeVector(pooled)
                        }
                    }
                    else -> throw IllegalStateException("不支持的 ONNX 输出张量结构: ${first?.javaClass?.name}")
                }
            }
            else -> throw IllegalStateException("不支持的 ONNX 输出类型: ${rawValue?.javaClass?.name}")
        }
    }

    private fun meanPool(seq: Array<FloatArray>, mask: LongArray): FloatArray {
        val hidden = seq.firstOrNull()?.size ?: return FloatArray(0)
        val sum = FloatArray(hidden)
        var count = 0f
        val len = minOf(seq.size, mask.size)
        for (t in 0 until len) {
            if (mask[t] != 0L) {
                val tokenVec = seq[t]
                for (d in 0 until hidden) {
                    sum[d] += tokenVec[d]
                }
                count += 1f
            }
        }
        if (count > 0f) {
            for (d in 0 until hidden) {
                sum[d] /= count
            }
        }
        return sum
    }

    private fun finalizeVector(vec: FloatArray): List<Float> {
        if (manifest.normalize && vec.isNotEmpty()) {
            var normSq = 0.0
            for (v in vec) normSq += v.toDouble() * v.toDouble()
            val norm = sqrt(normSq).toFloat()
            if (norm > 1e-12f) {
                for (i in vec.indices) {
                    vec[i] = vec[i] / norm
                }
            }
        }
        return vec.toList()
    }

    override fun close() {
        synchronized(lock) {
            runCatching { session?.close() }
            session = null
            env = null
        }
    }
}
