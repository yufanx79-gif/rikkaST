package me.rerere.rikkahub.data.sync

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Unit 4 方案 C3：rikkaST 原生全量备份支持（第三方插件、用户脚本、酒馆运行数据与 WebView 逻辑快照）。
 *
 * 设计要点：
 * - 版本化清单 `rikka_backup_manifest.json` 明确记录备份包含项、插件数量与排除规则；
 * - 打包时自动排除 `*.map`（sourcemap）、`.git/`、`.DS_Store`、`__MACOSX/`，显著瘦身；
 * - 对已压缩媒体/二进制（mp3/png/jpg/webp/woff2/wasm/ogg/zip/mp4）采用 `ZipEntry.STORED`（预计算 CRC32+size），
 *   避免压缩比极低的大文件白白消耗 CPU；
 * - WebView 状态通过逻辑 JSON 快照 `tavern_webview_storage.json` 导出/恢复（绝不拷贝原始 LevelDB 锁文件）。
 */
object TavernBackupSupport {

    const val MANIFEST_ENTRY = "rikka_backup_manifest.json"
    const val WEBVIEW_STORAGE_SNAPSHOT_ENTRY = "tavern_webview_storage.json"
    const val MAX_RESTORE_ATTEMPTS = 3

    private val snapshotLock = Any()

    /** 酒馆运行态与用户素材目录（位于 filesDir 下） */
    val TAVERN_DATA_FOLDERS: List<String> = listOf(
        "st_runtime",
        "st-user-files",
        "tavern-user",
        "sprites",
        "charx_assets",
        "panel_states",
    )

    /** 第三方插件与用户脚本目录（位于 filesDir 下） */
    val TAVERN_EXTENSION_FOLDERS: List<String> = listOf(
        "tavern-extensions",
    )

    /** 无需二次压缩的已压缩媒体/二进制扩展名（走 ZipEntry.STORED） */
    private val STORED_EXTENSIONS = setOf(
        "mp3", "mp4", "m4a", "ogg", "opus", "webm", "wav",
        "png", "jpg", "jpeg", "webp", "gif", "avif",
        "woff", "woff2", "wasm", "zip", "gz", "br", "7z",
    )

    val manifestJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    @Serializable
    data class RikkaBackupManifest(
        val formatVersion: Int = 2,
        val appVariant: String = "rikkaST",
        val exportedAtIso: String,
        val includedItems: List<String>,
        val pluginDirectories: List<String> = emptyList(),
        val totalFiles: Int = 0,
        val storedFiles: Int = 0,
        val excludedFiles: Int = 0,
        val hasWebViewStorageSnapshot: Boolean = false,
    )

    @Serializable
    data class WebViewStorageSnapshot(
        val version: Int = 1,
        val capturedAtEpochMs: Long = System.currentTimeMillis(),
        val localStorage: Map<String, String> = emptyMap(),
        val indexedDb: Map<String, Map<String, String>> = emptyMap(),
    )

    data class PackStats(
        val addedFiles: Int = 0,
        val storedFiles: Int = 0,
        val excludedFiles: Int = 0,
        val pluginDirectories: List<String> = emptyList(),
    )

    fun shouldExcludeFromBackup(relativePath: String): Boolean {
        val normalized = relativePath.replace('\\', '/')
        val segments = normalized.split('/')
        if (segments.any { it == ".git" || it == "__MACOSX" || it == ".DS_Store" || it == "Thumbs.db" }) {
            return true
        }
        val fileName = segments.lastOrNull().orEmpty().lowercase()
        if (fileName.endsWith(".map") || fileName.endsWith(".tmp") || fileName.endsWith(".lock")) {
            return true
        }
        if (normalized.equals("st_runtime/webview_storage_snapshot.json", ignoreCase = true) ||
            fileName.startsWith("webview_storage_snapshot.json.")
        ) {
            return true
        }
        return false
    }

    fun shouldStoreUncompressed(relativePath: String): Boolean {
        val ext = relativePath.substringAfterLast('/', relativePath)
            .substringAfterLast('.', "")
            .lowercase()
        return ext in STORED_EXTENSIONS
    }

    /**
     * 智能写入单个文件到 ZIP：已压缩媒体/wasm/woff2 使用 STORED（预计算 CRC32），文本/JS/JSON 使用 DEFLATED。
     * @return true 表示使用了 STORED，false 表示使用了 DEFLATED。
     */
    fun addFileSmart(zip: ZipOutputStream, file: File, entryName: String): Boolean {
        val useStored = shouldStoreUncompressed(entryName)
        if (useStored) {
            val crc = CRC32()
            var size = 0L
            val buf = ByteArray(16 * 1024)
            file.inputStream().use { input ->
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    crc.update(buf, 0, read)
                    size += read
                }
            }
            val entry = ZipEntry(entryName).apply {
                method = ZipEntry.STORED
                this.size = size
                compressedSize = size
                this.crc = crc.value
            }
            zip.putNextEntry(entry)
            file.inputStream().use { it.copyTo(zip) }
            zip.closeEntry()
            return true
        } else {
            val entry = ZipEntry(entryName).apply {
                method = ZipEntry.DEFLATED
            }
            zip.putNextEntry(entry)
            file.inputStream().use { it.copyTo(zip) }
            zip.closeEntry()
            return false
        }
    }

    /**
     * 递归打包目录到 ZIP（用于第三方插件、酒馆扩展数据及外部 skills 目录合并）。
     */
    fun packDirectory(
        zip: ZipOutputStream,
        directory: File,
        archivePrefix: String,
        seenEntries: MutableSet<String> = mutableSetOf(),
    ): PackStats {
        if (!directory.isDirectory) return PackStats()
        var added = 0
        var stored = 0
        var excluded = 0
        val plugins = linkedSetOf<String>()

        for (file in directory.walkTopDown().filter { it.isFile }) {
            val relative = file.relativeTo(directory).invariantSeparatorsPath
            val fullEntry = "$archivePrefix/$relative"
            if (shouldExcludeFromBackup(fullEntry)) {
                excluded++
                continue
            }
            if (!seenEntries.add(fullEntry)) continue
            PendingRestore.resolveInside(directory, relative)
            if (archivePrefix == "tavern-extensions") {
                val parts = relative.split('/')
                if (parts.size >= 2 && parts[0] == "third-party") {
                    plugins += parts[1]
                }
            }
            if (addFileSmart(zip, file, fullEntry)) {
                stored++
            }
            added++
        }
        return PackStats(
            addedFiles = added,
            storedFiles = stored,
            excludedFiles = excluded,
            pluginDirectories = plugins.toList().sorted(),
        )
    }

    /**
     * 读取或写入 WebView 逻辑快照 JSON 文件（位于 filesDir/st_runtime/webview_storage_snapshot.json），
     * 供运行时 JS 桥定期同步与恢复后首次启动自动回放。
     */
    fun webViewSnapshotFile(filesDir: File): File =
        File(File(filesDir, "st_runtime"), "webview_storage_snapshot.json")

    internal fun webViewSnapshotAttemptsFile(filesDir: File): File =
        File(File(filesDir, "st_runtime"), "webview_storage_snapshot.json.attempts")

    fun encodeWebViewSnapshot(snapshot: WebViewStorageSnapshot): String =
        manifestJson.encodeToString(WebViewStorageSnapshot.serializer(), snapshot)

    fun decodeWebViewSnapshot(raw: String): WebViewStorageSnapshot? =
        runCatching { manifestJson.decodeFromString(WebViewStorageSnapshot.serializer(), raw) }.getOrNull()

    /**
     * 验证备份 ZIP 中的清单与条目（供单元测试和导入前自检使用）。
     */
    fun readManifest(archive: File): RikkaBackupManifest? = runCatching {
        ZipFile(archive).use { zip ->
            val entry = zip.getEntry(MANIFEST_ENTRY) ?: return@use null
            val text = zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).readText()
            manifestJson.decodeFromString(RikkaBackupManifest.serializer(), text)
        }
    }.getOrNull()

    /**
     * 原子写入 WebView 逻辑快照 JSON 到 filesDir/st_runtime/webview_storage_snapshot.json。
     */
    fun writeSnapshotAtomically(filesDir: File, payload: String): Boolean = synchronized(snapshotLock) { runCatching {
        if (payload.isBlank() || payload.length <= 2) return@runCatching false
        val target = webViewSnapshotFile(filesDir)
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp.${System.nanoTime()}")
        tmp.writeText(payload, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.delete()
            check(tmp.renameTo(target)) { "Failed to commit WebView snapshot" }
        }
        webViewSnapshotAttemptsFile(filesDir).delete()
        true
    }.getOrDefault(false) }

    /**
     * 启动前原子消费一次暂存的 WebView 逻辑快照：先重命名为 .applying 再读出内容并删除，
     * 确保同一份快照只回放一次，绝不会在后续启动中覆盖用户新产生的数据。
     */
    fun consumePendingSnapshotAtomically(filesDir: File): String? = synchronized(snapshotLock) { runCatching {
        val target = webViewSnapshotFile(filesDir)
        if (!target.isFile || target.length() == 0L) return@runCatching null
        val applying = File(target.parentFile, "${target.name}.applying.${System.nanoTime()}")
        if (!target.renameTo(applying)) return@runCatching null
        try {
            applying.readText(Charsets.UTF_8).takeIf { it.isNotBlank() }
        } finally {
            applying.delete()
            webViewSnapshotAttemptsFile(filesDir).delete()
        }
    }.getOrNull() }

    /**
     * 两阶段确认删除（阶段 1）：只读预取暂存的 WebView 逻辑快照 JSON，不提前删除文件；
     * 内置最大连续失败尝试上限（[MAX_RESTORE_ATTEMPTS] = 3）防死循环：若连续 3 次预取均未收到
     * [confirmPendingSnapshotRestored]，第 4 次自动原子清理快照与计数文件并返回 null。
     */
    fun peekPendingSnapshot(
        filesDir: File,
        maxAttempts: Int = MAX_RESTORE_ATTEMPTS,
    ): String? = synchronized(snapshotLock) { runCatching {
        val target = webViewSnapshotFile(filesDir)
        val attemptsFile = webViewSnapshotAttemptsFile(filesDir)
        if (!target.isFile || target.length() == 0L) {
            attemptsFile.delete()
            return@runCatching null
        }
        val prevAttempts = runCatching {
            if (attemptsFile.isFile) attemptsFile.readText(Charsets.UTF_8).trim().toIntOrNull() ?: 0 else 0
        }.getOrDefault(0)
        if (prevAttempts >= maxAttempts.coerceAtLeast(1)) {
            confirmPendingSnapshotRestored(filesDir)
            return@runCatching null
        }
        runCatching {
            attemptsFile.parentFile?.mkdirs()
            attemptsFile.writeText((prevAttempts + 1).toString(), Charsets.UTF_8)
        }
        target.readText(Charsets.UTF_8).takeIf { it.isNotBlank() }
    }.getOrNull() }

    /**
     * 两阶段确认删除（阶段 2）：仅在 JS 侧完成 localStorage + IndexedDB 回放后调用，原子删除暂存快照与重试计数。
     */
    fun confirmPendingSnapshotRestored(filesDir: File): Boolean = synchronized(snapshotLock) { runCatching {
        webViewSnapshotAttemptsFile(filesDir).delete()
        val target = webViewSnapshotFile(filesDir)
        if (!target.exists()) return@runCatching true
        val trash = File(target.parentFile, "${target.name}.done.${System.nanoTime()}")
        if (target.renameTo(trash)) {
            trash.delete()
        } else {
            target.delete()
        }
    }.getOrDefault(false) }
}
