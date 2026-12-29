package me.rerere.rikkahub.data.knowledge.local

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

private const val TAG = "LocalEmbeddingModelMgr"

/**
 * 本地离线 ONNX 向量模型管理器：
 * - 支持从作者 GitHub Releases 一键按需下载内置中文模型（`bge-small-zh-v1.5-int8.zip`）；
 * - 支持用户填写自定义下载链接 / 国内镜像加速地址；
 * - 支持导入用户自行下载的 `.zip` 模型包或独立的 `.onnx` + `vocab.txt`/`tokenizer.json`；
 * - 管理 `LocalOnnxEmbedder` 生命周期并提供线程安全的批量向量推理。
 */
class LocalEmbeddingModelManager(
    private val context: Context,
) {
    companion object {
        const val DEFAULT_MODEL_ID = "bge-small-zh-v1.5-int8"
        const val DEFAULT_MODEL_NAME = "BGE-Small-ZH v1.5 (INT8)"
        const val DEFAULT_GITHUB_RELEASE_URL =
            "https://github.com/yufanx79-gif/rikkaST/releases/download/models-v1/bge-small-zh-v1.5-int8.zip"
        const val GITHUB_RELEASES_PAGE_URL =
            "https://github.com/yufanx79-gif/rikkaST/releases/tag/models-v1"
        const val DEFAULT_ZIP_SHA256 =
            "065dacab5c1ccca1c9e6222e3a2f39a0a8c507489d500fd4ff931992fdb0ac74"

        private val json = Json {
            ignoreUnknownKeys = true
            prettyPrint = true
            encodeDefaults = true
        }
    }

    data class SmokeTestResult(
        val modelId: String,
        val modelName: String,
        val dim: Int,
        val elapsedMs: Long,
    )

    private val modelsRootDir: File
        get() = File(context.filesDir, "embedding_models").apply { mkdirs() }

    private val downloadClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
    }

    private val _installedModels = MutableStateFlow<List<InstalledLocalModel>>(emptyList())
    val installedModels: StateFlow<List<InstalledLocalModel>> = _installedModels.asStateFlow()

    private val _downloadState = MutableStateFlow<LocalModelDownloadState>(LocalModelDownloadState.Idle)
    val downloadState: StateFlow<LocalModelDownloadState> = _downloadState.asStateFlow()

    private val embedderMutex = Mutex()
    private var activeEmbedder: LocalOnnxEmbedder? = null
    private var activeEmbedderId: String? = null

    @Volatile
    private var activeCall: Call? = null

    init {
        refreshInstalledModels()
    }

    fun refreshInstalledModels(): List<InstalledLocalModel> {
        val list = mutableListOf<InstalledLocalModel>()
        val dirs = modelsRootDir.listFiles()?.filter { it.isDirectory } ?: emptyList()
        for (dir in dirs.sortedBy { it.name }) {
            val manifestFile = File(dir, "manifest.json")
            if (!manifestFile.exists()) continue
            runCatching {
                val manifest = json.decodeFromString<LocalModelManifest>(manifestFile.readText(Charsets.UTF_8))
                val modelFile = File(dir, manifest.modelFile)
                val vocabFile = File(dir, manifest.vocabFile)
                if (modelFile.exists() && modelFile.length() > 0L && vocabFile.exists() && vocabFile.length() > 0L) {
                    val totalSize = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                    list.add(InstalledLocalModel(manifest, dir.absolutePath, totalSize))
                }
            }.onFailure {
                Log.w(TAG, "Skipping invalid local model dir ${dir.name}: ${it.message}")
            }
        }
        _installedModels.value = list
        return list
    }

    fun resolveActiveModel(preferredModelId: String?): InstalledLocalModel? {
        val list = _installedModels.value.ifEmpty { refreshInstalledModels() }
        if (list.isEmpty()) return null
        if (!preferredModelId.isNullOrBlank()) {
            list.firstOrNull { it.manifest.id == preferredModelId }?.let { return it }
        }
        return list.firstOrNull { it.manifest.id == DEFAULT_MODEL_ID } ?: list.first()
    }

    fun hasReadyModel(preferredModelId: String? = null): Boolean = resolveActiveModel(preferredModelId) != null

    /**
     * 使用当前激活的本地 ONNX 模型批量计算向量；未安装模型时返回 null。
     */
    suspend fun embed(
        texts: List<String>,
        preferredModelId: String?,
        isQuery: Boolean = false,
    ): List<List<Float>>? = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext emptyList()
        val installed = resolveActiveModel(preferredModelId) ?: return@withContext null
        embedderMutex.withLock {
            val embedder = getOrCreateEmbedderLocked(installed)
            embedder.embed(texts, isQuery = isQuery)
        }
    }

    suspend fun smokeTest(preferredModelId: String?): Result<SmokeTestResult> = withContext(Dispatchers.IO) {
        runCatching {
            val installed = resolveActiveModel(preferredModelId)
                ?: throw IllegalStateException("尚未安装本地向量模型")
            val t0 = System.currentTimeMillis()
            val vec = embedderMutex.withLock {
                val embedder = getOrCreateEmbedderLocked(installed)
                embedder.embed(listOf("知识库本地向量语义检索测试"), isQuery = true).firstOrNull()
            } ?: throw IllegalStateException("模型推理未返回向量")
            val elapsed = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
            SmokeTestResult(
                modelId = installed.manifest.id,
                modelName = installed.manifest.name,
                dim = vec.size,
                elapsedMs = elapsed,
            )
        }
    }

    private fun getOrCreateEmbedderLocked(installed: InstalledLocalModel): LocalOnnxEmbedder {
        if (activeEmbedder != null && activeEmbedderId == installed.manifest.id) {
            return activeEmbedder!!
        }
        runCatching { activeEmbedder?.close() }
        val dir = File(installed.directoryPath)
        val modelFile = File(dir, installed.manifest.modelFile)
        val vocabFile = File(dir, installed.manifest.vocabFile)
        val tokenizer = WordPieceTokenizer.fromFile(vocabFile, lowercaseOverride = installed.manifest.lowercase)
        val created = LocalOnnxEmbedder(
            manifest = installed.manifest,
            modelFile = modelFile,
            tokenizer = tokenizer,
        )
        activeEmbedder = created
        activeEmbedderId = installed.manifest.id
        return created
    }

    fun cancelDownload() {
        runCatching { activeCall?.cancel() }
        activeCall = null
        _downloadState.value = LocalModelDownloadState.Idle
    }

    fun clearError() {
        if (_downloadState.value is LocalModelDownloadState.Error) {
            _downloadState.value = LocalModelDownloadState.Idle
        }
    }

    /**
     * 从 GitHub Releases（或用户自定义 URL / 镜像链接）下载 `.zip` 模型包并校验安装。
     */
    suspend fun downloadDefaultModel(customUrl: String? = null): Result<InstalledLocalModel> =
        withContext(Dispatchers.IO) {
            val targetUrl = customUrl?.trim().takeUnless { it.isNullOrBlank() } ?: DEFAULT_GITHUB_RELEASE_URL
            val isOfficialUrl = targetUrl == DEFAULT_GITHUB_RELEASE_URL
            val tempZip = File(context.cacheDir, "local_embed_dl_${System.currentTimeMillis()}.zip")
            try {
                _downloadState.value = LocalModelDownloadState.Downloading(
                    modelId = DEFAULT_MODEL_ID,
                    bytesDownloaded = 0L,
                    totalBytes = -1L,
                    statusText = "正在连接服务器…",
                )
                val req = Request.Builder()
                    .url(targetUrl)
                    .header("User-Agent", "rikkaST-Android")
                    .build()
                val call = downloadClient.newCall(req)
                activeCall = call

                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val hint = if (resp.code == 404 && isOfficialUrl) {
                            "GitHub Release 附件尚未上传（HTTP 404），可先使用「导入本地模型」或填写自定义链接"
                        } else {
                            "下载失败（HTTP ${resp.code}）"
                        }
                        throw IllegalStateException(hint)
                    }
                    val body = resp.body ?: throw IllegalStateException("服务器返回空响应体")
                    val totalBytes = body.contentLength()
                    var downloaded = 0L
                    var lastEmitAt = 0L

                    body.byteStream().use { input ->
                        tempZip.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val read = input.read(buf)
                                if (read < 0) break
                                out.write(buf, 0, read)
                                downloaded += read
                                val now = System.currentTimeMillis()
                                if (now - lastEmitAt >= 120L || (totalBytes > 0L && downloaded >= totalBytes)) {
                                    lastEmitAt = now
                                    _downloadState.value = LocalModelDownloadState.Downloading(
                                        modelId = DEFAULT_MODEL_ID,
                                        bytesDownloaded = downloaded,
                                        totalBytes = totalBytes,
                                        statusText = "正在下载模型…",
                                    )
                                }
                            }
                        }
                    }
                }

                _downloadState.value = LocalModelDownloadState.Installing(
                    modelId = DEFAULT_MODEL_ID,
                    statusText = "正在校验并安装模型…",
                )
                if (isOfficialUrl && DEFAULT_ZIP_SHA256.isNotBlank()) {
                    val actualSha = sha256File(tempZip)
                    if (!actualSha.equals(DEFAULT_ZIP_SHA256, ignoreCase = true)) {
                        throw IllegalStateException("模型包 SHA-256 校验失败，请重试或手动导入")
                    }
                }

                val installed = installFromZipFile(tempZip, isCustom = !isOfficialUrl)
                _downloadState.value = LocalModelDownloadState.Idle
                Result.success(installed)
            } catch (ce: CancellationException) {
                _downloadState.value = LocalModelDownloadState.Idle
                throw ce
            } catch (e: Exception) {
                Log.e(TAG, "downloadDefaultModel failed: ${e.message}", e)
                val msg = e.message ?: "下载失败"
                _downloadState.value = LocalModelDownloadState.Error(msg)
                Result.failure(e)
            } finally {
                activeCall = null
                runCatching { tempZip.delete() }
            }
        }

    /**
     * 导入用户本地 `.zip` 模型包（既支持官方发布的 zip，也支持用户自己打包的 `.onnx + vocab.txt/tokenizer.json`）。
     */
    suspend fun importFromZipUri(uri: Uri): Result<InstalledLocalModel> = withContext(Dispatchers.IO) {
        val tempZip = File(context.cacheDir, "local_embed_import_${System.currentTimeMillis()}.zip")
        try {
            _downloadState.value = LocalModelDownloadState.Installing("custom", "正在读取模型压缩包…")
            context.contentResolver.openInputStream(uri)?.use { input ->
                tempZip.outputStream().use { out -> input.copyTo(out, 64 * 1024) }
            } ?: throw IllegalStateException("无法读取所选文件")

            val fallbackName = queryDisplayName(uri)
                ?.removeSuffix(".zip")
                ?.takeIf { it.isNotBlank() }
                ?: "自定义本地模型"
            val installed = installFromZipFile(tempZip, isCustom = true, fallbackDisplayName = fallbackName)
            _downloadState.value = LocalModelDownloadState.Idle
            Result.success(installed)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "importFromZipUri failed: ${e.message}", e)
            _downloadState.value = LocalModelDownloadState.Error(e.message ?: "导入模型包失败")
            Result.failure(e)
        } finally {
            runCatching { tempZip.delete() }
        }
    }

    /**
     * 导入用户单独选择的 `.onnx` 模型文件 + 词表文件（`vocab.txt` 或 `tokenizer.json`）。
     */
    suspend fun importFromOnnxAndVocabUris(
        onnxUri: Uri,
        vocabUri: Uri,
        customName: String? = null,
        pooling: String = "auto",
    ): Result<InstalledLocalModel> = withContext(Dispatchers.IO) {
        val stagingDir = File(context.cacheDir, "local_embed_stage_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            _downloadState.value = LocalModelDownloadState.Installing("custom", "正在复制并验证自定义模型…")
            val onnxName = queryDisplayName(onnxUri) ?: "model.onnx"
            val vocabName = queryDisplayName(vocabUri) ?: "vocab.txt"
            val vocabDestName = if (vocabName.endsWith(".json", ignoreCase = true)) "tokenizer.json" else "vocab.txt"

            val modelFile = File(stagingDir, "model.onnx")
            val vocabFile = File(stagingDir, vocabDestName)
            copyUriToFile(onnxUri, modelFile)
            copyUriToFile(vocabUri, vocabFile)

            val rawName = customName?.trim().takeUnless { it.isNullOrBlank() }
                ?: onnxName.removeSuffix(".onnx").ifBlank { "自定义 ONNX 模型" }
            val resolvedPooling = when {
                pooling.equals("cls", true) -> "cls"
                pooling.equals("mean", true) -> "mean"
                rawName.contains("bge", ignoreCase = true) -> "cls"
                else -> "mean"
            }

            val id = sanitizeModelId("custom_${rawName}_${System.currentTimeMillis() % 10000}")
            val tokenizer = WordPieceTokenizer.fromFile(vocabFile)
            val draftManifest = LocalModelManifest(
                id = id,
                name = rawName,
                description = "用户导入的本地 ONNX 模型（$onnxName）",
                modelFile = "model.onnx",
                vocabFile = vocabDestName,
                dim = 0,
                maxLength = 512,
                pooling = resolvedPooling,
                lowercase = tokenizer.lowercase,
                normalize = true,
                isCustom = true,
            )

            // 冒烟推理：自动探测维度并验证模型可正常运行
            val detectedDim = validateAndDetectDim(draftManifest, modelFile, tokenizer)
            val finalManifest = draftManifest.copy(dim = detectedDim)
            File(stagingDir, "manifest.json").writeText(json.encodeToString(finalManifest), Charsets.UTF_8)

            val installed = commitStagedModel(stagingDir, finalManifest)
            _downloadState.value = LocalModelDownloadState.Idle
            Result.success(installed)
        } catch (e: Exception) {
            Log.e(TAG, "importFromOnnxAndVocabUris failed: ${e.message}", e)
            _downloadState.value = LocalModelDownloadState.Error(e.message ?: "导入自定义模型失败")
            Result.failure(e)
        } finally {
            runCatching { stagingDir.deleteRecursively() }
        }
    }

    suspend fun deleteModel(modelId: String) = withContext(Dispatchers.IO) {
        embedderMutex.withLock {
            if (activeEmbedderId == modelId) {
                runCatching { activeEmbedder?.close() }
                activeEmbedder = null
                activeEmbedderId = null
            }
        }
        val dir = File(modelsRootDir, modelId)
        if (dir.exists()) {
            dir.deleteRecursively()
        }
        refreshInstalledModels()
    }

    private suspend fun installFromZipFile(
        zipFile: File,
        isCustom: Boolean,
        fallbackDisplayName: String = "自定义本地模型",
    ): InstalledLocalModel {
        val stagingDir = File(context.cacheDir, "local_embed_unzip_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            extractZipSafely(zipFile, stagingDir)

            val manifestFile = stagingDir.walkTopDown().firstOrNull { it.isFile && it.name.equals("manifest.json", true) }
            val onnxFile = stagingDir.walkTopDown().firstOrNull { it.isFile && it.name.endsWith(".onnx", true) }
                ?: throw IllegalArgumentException("压缩包内未找到 .onnx 模型文件")
            val vocabFile = stagingDir.walkTopDown().firstOrNull { it.isFile && it.name.equals("vocab.txt", true) }
                ?: stagingDir.walkTopDown().firstOrNull { it.isFile && it.name.equals("tokenizer.json", true) }
                ?: throw IllegalArgumentException("压缩包内未找到 vocab.txt 或 tokenizer.json 词表文件")

            // 归一化到 staging 根目录，避免嵌套子目录导致路径错位
            val normalizedDir = File(context.cacheDir, "local_embed_norm_${System.currentTimeMillis()}").apply { mkdirs() }
            try {
                val destModel = File(normalizedDir, "model.onnx")
                val vocabDestName = if (vocabFile.name.endsWith(".json", true)) "tokenizer.json" else "vocab.txt"
                val destVocab = File(normalizedDir, vocabDestName)
                onnxFile.copyTo(destModel, overwrite = true)
                vocabFile.copyTo(destVocab, overwrite = true)

                val parsedManifest = manifestFile?.let {
                    runCatching { json.decodeFromString<LocalModelManifest>(it.readText(Charsets.UTF_8)) }.getOrNull()
                }
                val tokenizer = WordPieceTokenizer.fromFile(
                    destVocab,
                    lowercaseOverride = parsedManifest?.lowercase,
                )

                val baseManifest = if (parsedManifest != null) {
                    parsedManifest.copy(
                        modelFile = "model.onnx",
                        vocabFile = vocabDestName,
                        isCustom = isCustom && parsedManifest.id != DEFAULT_MODEL_ID,
                    )
                } else {
                    val isBge = fallbackDisplayName.contains("bge", ignoreCase = true) ||
                        onnxFile.name.contains("bge", ignoreCase = true)
                    LocalModelManifest(
                        id = sanitizeModelId("custom_${fallbackDisplayName}_${System.currentTimeMillis() % 10000}"),
                        name = fallbackDisplayName,
                        description = "用户导入的本地 ONNX 压缩包",
                        modelFile = "model.onnx",
                        vocabFile = vocabDestName,
                        dim = 0,
                        maxLength = 512,
                        pooling = if (isBge) "cls" else "mean",
                        lowercase = tokenizer.lowercase,
                        normalize = true,
                        isCustom = true,
                    )
                }

                // 校验内置模型文件 SHA-256（若 manifest 声明）
                if (baseManifest.modelSha256.isNotBlank()) {
                    val actualModelSha = sha256File(destModel)
                    if (!actualModelSha.equals(baseManifest.modelSha256, ignoreCase = true)) {
                        throw IllegalStateException("model.onnx 校验和与清单不匹配")
                    }
                }

                val detectedDim = validateAndDetectDim(baseManifest, destModel, tokenizer)
                val finalManifest = baseManifest.copy(dim = detectedDim)
                File(normalizedDir, "manifest.json").writeText(json.encodeToString(finalManifest), Charsets.UTF_8)

                return commitStagedModel(normalizedDir, finalManifest)
            } finally {
                runCatching { normalizedDir.deleteRecursively() }
            }
        } finally {
            runCatching { stagingDir.deleteRecursively() }
        }
    }

    private fun validateAndDetectDim(
        manifest: LocalModelManifest,
        modelFile: File,
        tokenizer: WordPieceTokenizer,
    ): Int {
        LocalOnnxEmbedder(manifest, modelFile, tokenizer, numThreads = 2).use { embedder ->
            val vec = embedder.embed(listOf("测试"), isQuery = true).firstOrNull()
                ?: throw IllegalStateException("模型推理验证失败：返回空向量")
            if (vec.isEmpty()) throw IllegalStateException("模型推理验证失败：向量维度为 0")
            return vec.size
        }
    }

    private suspend fun commitStagedModel(
        stagedDir: File,
        manifest: LocalModelManifest,
    ): InstalledLocalModel {
        embedderMutex.withLock {
            if (activeEmbedderId == manifest.id) {
                runCatching { activeEmbedder?.close() }
                activeEmbedder = null
                activeEmbedderId = null
            }
        }
        val destDir = File(modelsRootDir, manifest.id)
        if (destDir.exists()) {
            destDir.deleteRecursively()
        }
        destDir.mkdirs()
        stagedDir.listFiles()?.forEach { f ->
            if (f.isFile) {
                f.copyTo(File(destDir, f.name), overwrite = true)
            }
        }
        val refreshed = refreshInstalledModels()
        return refreshed.first { it.manifest.id == manifest.id }
    }

    private fun extractZipSafely(zipFile: File, destDir: File) {
        val destCanonical = destDir.canonicalFile
        ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.isDirectory) {
                    zis.closeEntry()
                    continue
                }
                val outFile = File(destDir, entry.name).canonicalFile
                if (!outFile.path.startsWith(destCanonical.path + File.separator)) {
                    throw SecurityException("检测到非法压缩包路径: ${entry.name}")
                }
                outFile.parentFile?.mkdirs()
                outFile.outputStream().use { out -> zis.copyTo(out, 64 * 1024) }
                zis.closeEntry()
            }
        }
    }

    private fun copyUriToFile(uri: Uri, dest: File) {
        val input: InputStream = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("无法打开文件: $uri")
        input.use { ins ->
            dest.outputStream().use { out -> ins.copyTo(out, 64 * 1024) }
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun sanitizeModelId(raw: String): String {
        val cleaned = raw.lowercase().replace(Regex("[^a-z0-9._-]+"), "_").trim('_')
        return cleaned.ifBlank { "custom_model_${System.currentTimeMillis()}" }.take(64)
    }

    private fun sha256File(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { ins ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
