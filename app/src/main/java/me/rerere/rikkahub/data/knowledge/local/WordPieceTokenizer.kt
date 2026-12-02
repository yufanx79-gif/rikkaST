package me.rerere.rikkahub.data.knowledge.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.text.Normalizer

/**
 * 纯 Kotlin BERT WordPiece 分词器，零 Android 框架依赖，可在 JVM 单测与 Android 上一致运行。
 * 同时支持标准 `vocab.txt` 以及 HuggingFace `tokenizer.json`（WordPiece 类型）。
 */
class WordPieceTokenizer(
    private val vocab: Map<String, Int>,
    val lowercase: Boolean = false,
    private val maxInputCharsPerWord: Int = 100,
) {
    val padTokenId: Int = vocab["[PAD]"] ?: 0
    val unkTokenId: Int = vocab["[UNK]"] ?: 100
    val clsTokenId: Int = vocab["[CLS]"] ?: 101
    val sepTokenId: Int = vocab["[SEP]"] ?: 102
    val vocabSize: Int get() = vocab.size

    data class TokenizedInput(
        val inputIds: LongArray,
        val attentionMask: LongArray,
        val tokenTypeIds: LongArray,
    )

    fun encode(text: String, maxLength: Int = 512): TokenizedInput {
        val cap = maxLength.coerceAtLeast(2)
        val tokens = tokenize(text)
        val maxContent = cap - 2
        val truncated = if (tokens.size > maxContent) tokens.subList(0, maxContent) else tokens

        val totalLen = truncated.size + 2
        val inputIds = LongArray(totalLen)
        val attentionMask = LongArray(totalLen) { 1L }
        val tokenTypeIds = LongArray(totalLen) { 0L }

        inputIds[0] = clsTokenId.toLong()
        for (i in truncated.indices) {
            inputIds[i + 1] = (vocab[truncated[i]] ?: unkTokenId).toLong()
        }
        inputIds[totalLen - 1] = sepTokenId.toLong()

        return TokenizedInput(
            inputIds = inputIds,
            attentionMask = attentionMask,
            tokenTypeIds = tokenTypeIds,
        )
    }

    fun encodeBatch(texts: List<String>, maxLength: Int = 512): BatchTokenizedInput {
        val items = texts.map { encode(it, maxLength) }
        val seqLen = items.maxOfOrNull { it.inputIds.size } ?: 2
        val batchSize = items.size
        val inputIds = Array(batchSize) { b ->
            val src = items[b].inputIds
            LongArray(seqLen) { idx -> if (idx < src.size) src[idx] else padTokenId.toLong() }
        }
        val attentionMask = Array(batchSize) { b ->
            val src = items[b].attentionMask
            LongArray(seqLen) { idx -> if (idx < src.size) src[idx] else 0L }
        }
        val tokenTypeIds = Array(batchSize) { b ->
            val src = items[b].tokenTypeIds
            LongArray(seqLen) { idx -> if (idx < src.size) src[idx] else 0L }
        }
        return BatchTokenizedInput(inputIds, attentionMask, tokenTypeIds, seqLen)
    }

    data class BatchTokenizedInput(
        val inputIds: Array<LongArray>,
        val attentionMask: Array<LongArray>,
        val tokenTypeIds: Array<LongArray>,
        val seqLen: Int,
    )

    internal fun tokenize(text: String): List<String> {
        val cleaned = cleanText(text)
        val cjkSpaced = tokenizeChineseChars(cleaned)
        val basicTokens = whitespaceTokenize(cjkSpaced)
        val splitTokens = mutableListOf<String>()
        for (token in basicTokens) {
            val processed = if (lowercase) stripAccents(token.lowercase()) else token
            splitTokens.addAll(splitOnPunc(processed))
        }
        val output = mutableListOf<String>()
        for (token in splitTokens) {
            output.addAll(wordPieceTokenize(token))
        }
        return output
    }

    private fun cleanText(text: String): String {
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charCount = Character.charCount(cp)
            i += charCount
            if (cp == 0 || cp == 0xFFFD || isControl(cp)) continue
            if (isWhitespace(cp)) {
                sb.append(' ')
            } else {
                sb.appendCodePoint(cp)
            }
        }
        return sb.toString()
    }

    private fun tokenizeChineseChars(text: String): String {
        val sb = StringBuilder(text.length + 16)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charCount = Character.charCount(cp)
            i += charCount
            if (isChineseChar(cp)) {
                sb.append(' ')
                sb.appendCodePoint(cp)
                sb.append(' ')
            } else {
                sb.appendCodePoint(cp)
            }
        }
        return sb.toString()
    }

    private fun whitespaceTokenize(text: String): List<String> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return emptyList()
        return trimmed.split(WHITESPACE_RE).filter { it.isNotEmpty() }
    }

    private fun stripAccents(text: String): String {
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFD)
        val sb = StringBuilder(normalized.length)
        for (ch in normalized) {
            if (Character.getType(ch) != Character.NON_SPACING_MARK.toInt()) {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun splitOnPunc(text: String): List<String> {
        val result = mutableListOf<String>()
        val current = StringBuilder()
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charCount = Character.charCount(cp)
            i += charCount
            if (isPunctuation(cp)) {
                if (current.isNotEmpty()) {
                    result.add(current.toString())
                    current.setLength(0)
                }
                result.add(String(Character.toChars(cp)))
            } else {
                current.appendCodePoint(cp)
            }
        }
        if (current.isNotEmpty()) {
            result.add(current.toString())
        }
        return result
    }

    private fun wordPieceTokenize(token: String): List<String> {
        if (token.length > maxInputCharsPerWord) {
            return listOf("[UNK]")
        }
        val subTokens = mutableListOf<String>()
        var start = 0
        var isBad = false
        while (start < token.length) {
            var end = token.length
            var curSubstr: String? = null
            while (start < end) {
                var substr = token.substring(start, end)
                if (start > 0) {
                    substr = "##$substr"
                }
                if (vocab.containsKey(substr)) {
                    curSubstr = substr
                    break
                }
                end--
            }
            if (curSubstr == null) {
                isBad = true
                break
            }
            subTokens.add(curSubstr)
            start = end
        }
        return if (isBad) listOf("[UNK]") else subTokens
    }

    companion object {
        private val WHITESPACE_RE = Regex("\\s+")
        private val json = Json { ignoreUnknownKeys = true }

        fun fromFile(file: File, lowercaseOverride: Boolean? = null): WordPieceTokenizer {
            return if (file.name.endsWith(".json", ignoreCase = true)) {
                fromTokenizerJson(file.readText(Charsets.UTF_8), lowercaseOverride)
            } else {
                fromVocabTxt(file.readLines(Charsets.UTF_8), lowercaseOverride)
            }
        }

        fun fromVocabTxt(lines: List<String>, lowercaseOverride: Boolean? = null): WordPieceTokenizer {
            val map = LinkedHashMap<String, Int>(lines.size)
            lines.forEachIndexed { idx, raw ->
                val token = raw.trimEnd('\r', '\n')
                if (token.isNotEmpty() || idx == 0) {
                    map[token] = idx
                }
            }
            val inferredLowercase = lowercaseOverride ?: inferLowercase(map)
            return WordPieceTokenizer(map, lowercase = inferredLowercase)
        }

        fun fromTokenizerJson(rawJson: String, lowercaseOverride: Boolean? = null): WordPieceTokenizer {
            val root = json.parseToJsonElement(rawJson).jsonObject
            val modelObj = root["model"]?.jsonObject
                ?: throw IllegalArgumentException("tokenizer.json 缺少 model 字段")
            val vocabElem = modelObj["vocab"]
                ?: throw IllegalArgumentException("tokenizer.json 缺少 model.vocab 字段（目前仅支持 WordPiece 词表）")
            if (vocabElem !is JsonObject) {
                throw IllegalArgumentException("暂不支持非 WordPiece 格式的 tokenizer.json，请提供 BERT/BGE/MiniLM 类模型")
            }
            val map = LinkedHashMap<String, Int>(vocabElem.size)
            for ((token, idElem) in vocabElem) {
                val id = idElem.jsonPrimitive.intOrNull ?: continue
                map[token] = id
            }
            val normalizerLower = root["normalizer"]?.jsonObject?.get("lowercase")?.jsonPrimitive?.booleanOrNull
            val lowercase = lowercaseOverride ?: normalizerLower ?: inferLowercase(map)
            return WordPieceTokenizer(map, lowercase = lowercase)
        }

        private fun inferLowercase(vocab: Map<String, Int>): Boolean {
            // 如果词表中不含独立大写字母（如 uncased BERT / MiniLM），则应开启 lowercase
            val hasUpperAscii = vocab.containsKey("A") && vocab.containsKey("B") && vocab.containsKey("C")
            return !hasUpperAscii
        }

        private fun isWhitespace(cp: Int): Boolean {
            if (cp == ' '.code || cp == '\t'.code || cp == '\n'.code || cp == '\r'.code) return true
            return Character.getType(cp) == Character.SPACE_SEPARATOR.toInt()
        }

        private fun isControl(cp: Int): Boolean {
            if (cp == '\t'.code || cp == '\n'.code || cp == '\r'.code) return false
            val type = Character.getType(cp)
            return type == Character.CONTROL.toInt() || type == Character.FORMAT.toInt()
        }

        private fun isPunctuation(cp: Int): Boolean {
            if ((cp in 33..47) || (cp in 58..64) || (cp in 91..96) || (cp in 123..126)) {
                return true
            }
            val type = Character.getType(cp)
            return type == Character.CONNECTOR_PUNCTUATION.toInt() ||
                type == Character.DASH_PUNCTUATION.toInt() ||
                type == Character.START_PUNCTUATION.toInt() ||
                type == Character.END_PUNCTUATION.toInt() ||
                type == Character.INITIAL_QUOTE_PUNCTUATION.toInt() ||
                type == Character.FINAL_QUOTE_PUNCTUATION.toInt() ||
                type == Character.OTHER_PUNCTUATION.toInt()
        }

        private fun isChineseChar(cp: Int): Boolean {
            return (cp in 0x4E00..0x9FFF) ||
                (cp in 0x3400..0x4DBF) ||
                (cp in 0x20000..0x2A6DF) ||
                (cp in 0x2A700..0x2B73F) ||
                (cp in 0x2B740..0x2B81F) ||
                (cp in 0x2B820..0x2CEAF) ||
                (cp in 0xF900..0xFAFF) ||
                (cp in 0x2F800..0x2FA1F)
        }
    }
}
