package me.rerere.rikkahub.data.knowledge

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DocumentChunkerTest {

    private val chunker = DocumentChunker()

    @Test
    fun chunkDocument_singleSplitLargerThanOverlap_doesNotInfiniteLoopOrOom() {
        // 复现根因：单条句子超过 overlap(50 token ≈ 67 字)，但小于 chunkSize(256 token)
        val longSentence = "这是一段没有任何逗号和句号的较长对话内容用来测试单条分片超过重叠阈值时不会发生原地回退死循环进而耗尽堆内存导致闪退的场景测试文本。"
        val doc = buildString {
            repeat(25) { idx ->
                append("AI: 第${idx + 1}条消息 ")
                append(longSentence)
                append('\n')
            }
        }

        val parent = chunker.chunkDocument(doc, chunkSize = 1024, overlap = 200)
        val child = chunker.chunkDocument(doc, chunkSize = 256, overlap = 50)

        assertTrue("parent chunks should be non-empty", parent.chunks.isNotEmpty())
        assertTrue("child chunks should be non-empty", child.chunks.isNotEmpty())
        assertTrue("child chunks count should stay bounded", child.chunks.size < 200)
    }

    @Test
    fun chunkDocument_longUnpunctuatedBlock_slicesSafelyWithoutCharExplosion() {
        val giantBlob = "A".repeat(30_000)
        val result = chunker.chunkDocument(giantBlob, chunkSize = 256, overlap = 50)

        assertTrue(result.chunks.isNotEmpty())
        assertTrue("chunks should be bounded around ~90 pieces", result.chunks.size in 50..180)
    }

    @Test
    fun stripHtmlForKnowledge_removesStyleScriptAndTagsWhileKeepingReadableText() {
        val raw = """
            <style>.nvn-dialogue { color: red; background: url(data:image/png;base64,AAAA); }</style>
            <div class="nvn-dialogue"><p>你好，今天去哪里玩？</p></div>
            <script>console.log('ignored');</script>
            普通正文内容
        """.trimIndent()

        val cleaned = KnowledgeBaseService.stripHtmlForKnowledge(raw)
        assertTrue(cleaned.contains("你好，今天去哪里玩？"))
        assertTrue(cleaned.contains("普通正文内容"))
        assertFalse(cleaned.contains(".nvn-dialogue"))
        assertFalse(cleaned.contains("console.log"))
        assertFalse(cleaned.contains("<div"))
    }
}
