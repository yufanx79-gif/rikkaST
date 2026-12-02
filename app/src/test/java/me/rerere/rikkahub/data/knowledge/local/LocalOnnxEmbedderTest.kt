package me.rerere.rikkahub.data.knowledge.local

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

class LocalOnnxEmbedderTest {

    private val modelDir = File("/working_dir/c_7f9bdf692dd050ce/artifacts/file_generation/ttl=63d/intermediate/bge-small-zh-v1.5")

    private fun cosine(a: List<Float>, b: List<Float>): Float {
        assertEquals(a.size, b.size)
        var dot = 0f
        var na = 0f
        var nb = 0f
        for (i in a.indices) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        return dot / (sqrt(na) * sqrt(nb))
    }

    @Test
    fun wordPieceTokenizer_handlesChineseEnglishAndTruncation() {
        val vocabFile = File(modelDir, "vocab.txt")
        assumeTrue("vocab.txt not staged in sandbox", vocabFile.exists())

        val tok = WordPieceTokenizer.fromFile(vocabFile, lowercaseOverride = false)
        assertTrue("vocab size should be 21128", tok.vocabSize == 21128)

        val encoded = tok.encode("你好，ONNX 向量模型!", maxLength = 16)
        assertEquals(tok.clsTokenId.toLong(), encoded.inputIds.first())
        assertEquals(tok.sepTokenId.toLong(), encoded.inputIds.last())
        assertTrue(encoded.inputIds.size <= 16)
        assertEquals(encoded.inputIds.size, encoded.attentionMask.size)
        assertEquals(encoded.inputIds.size, encoded.tokenTypeIds.size)

        // Truncation check
        val longText = "人工智能知识库语义检索测试 ".repeat(80)
        val truncated = tok.encode(longText, maxLength = 32)
        assertEquals(32, truncated.inputIds.size)
        assertEquals(tok.clsTokenId.toLong(), truncated.inputIds.first())
        assertEquals(tok.sepTokenId.toLong(), truncated.inputIds.last())
    }

    @Test
    fun wordPieceTokenizer_supportsHuggingFaceTokenizerJson() {
        val jsonFile = File(modelDir, "tokenizer.json")
        val vocabFile = File(modelDir, "vocab.txt")
        assumeTrue("tokenizer.json not staged in sandbox", jsonFile.exists() && vocabFile.exists())

        val fromTxt = WordPieceTokenizer.fromFile(vocabFile, lowercaseOverride = false)
        val fromJson = WordPieceTokenizer.fromFile(jsonFile, lowercaseOverride = false)
        val sample = "知识库本地离线向量检索 2026"
        assertEquals(
            fromTxt.encode(sample).inputIds.toList(),
            fromJson.encode(sample).inputIds.toList(),
        )
    }

    @Test
    fun localOnnxEmbedder_realBgeSmallZhInferenceAndSemanticRanking() {
        val execTmp = File("/working_dir/shared-env/tmp")
        if (execTmp.exists() && execTmp.isDirectory) {
            System.setProperty("java.io.tmpdir", execTmp.absolutePath)
        }
        val modelFile = File(modelDir, "model.onnx")
        val vocabFile = File(modelDir, "vocab.txt")
        val manifestFile = File(modelDir, "manifest.json")
        assumeTrue("Real bge-small-zh model not staged", modelFile.exists() && vocabFile.exists() && manifestFile.exists())

        val manifest = Json { ignoreUnknownKeys = true }
            .decodeFromString<LocalModelManifest>(manifestFile.readText(Charsets.UTF_8))
        val tokenizer = WordPieceTokenizer.fromFile(vocabFile, lowercaseOverride = manifest.lowercase)

        LocalOnnxEmbedder(manifest, modelFile, tokenizer, numThreads = 2).use { embedder ->
            val q = "如何重置知识库的本地向量模型？"
            val relevant = "本地离线 ONNX 向量模型如何重新向量化知识库"
            val unrelated = "今天中午吃番茄炒蛋配米饭"

            val batchVecs = embedder.embed(listOf(q, relevant, unrelated), isQuery = true)
            assertEquals(3, batchVecs.size)

            batchVecs.forEach { vec ->
                assertEquals("Expected 512-dim BGE-small-zh vector", 512, vec.size)
                val norm = sqrt(vec.sumOf { (it * it).toDouble() }).toFloat()
                assertTrue("Expected L2-normalized vector, got norm=$norm", abs(norm - 1f) < 1e-3f)
            }

            val simRelevant = cosine(batchVecs[0], batchVecs[1])
            val simUnrelated = cosine(batchVecs[0], batchVecs[2])
            println("[LocalOnnxEmbedderTest] simRelevant=$simRelevant, simUnrelated=$simUnrelated")

            assertTrue("Relevant pair should be semantically close (got $simRelevant)", simRelevant > 0.65f)
            assertTrue("Relevant ($simRelevant) should strongly beat unrelated ($simUnrelated)", simRelevant - simUnrelated > 0.25f)

            // Verify single-item inference matches batch inference closely
            val singleQ = embedder.embed(listOf(q), isQuery = true).first()
            val selfSim = cosine(batchVecs[0], singleQ)
            assertTrue("Single vs batch self-similarity should be ~1.0 (got $selfSim)", selfSim > 0.98f)
        }
    }
}
