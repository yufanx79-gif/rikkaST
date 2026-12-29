package me.rerere.rikkahub.ui.components.message

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.webkit.WebView
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.WebViewPerfMode
import me.rerere.rikkahub.data.st.runtime.TavernRuntimeManager
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 方案三（[WebViewPerfMode.HISTORICAL_SNAPSHOT_IMAGE]）历史楼层 WebView 静态图片快照存储：
 * - 使用严格的**等比例缩放因子**（`uniformScale = minOf(1f, maxDimW / w, maxDimH / h)`）绘制快照，
 *   保证 `scaleX == scaleY`，杜绝长图被上下非等比挤压导致人像变形；
 * - 记录精确的 `aspectRatio = width / height`，供 Compose `Image` 通过 `.fillMaxWidth().aspectRatio(aspectRatio)` 1:1 还原。
 */
internal val panelSnapshotCaptureMutex = Mutex()
internal val panelDehydrateScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)

internal object PanelSnapshotStore {
    data class SnapshotEntry(
        val imageBitmap: ImageBitmap,
        val heightDp: Int,
        val aspectRatio: Float = (imageBitmap.width.toFloat() / imageBitmap.height.coerceAtLeast(1).toFloat()).coerceIn(0.05f, 20f),
        /**
         * 该快照是否在「渲染确认完成」(renderReady) 之后捕获。
         *
         * 只有 ready=true 的快照才允许顶替实时渲染。
         * 早期实现不看这个标记，结果把「面板还没画完时截到的空白图」缓存下来，
         * 下次直接顶替渲染 -> 整块面板空白（真机已复现）。
         * 从磁盘读回的旧快照默认按未就绪对待，必须重新渲染一次确认。
         */
        val ready: Boolean = false,
    )

    private const val MAX_MEMORY_ENTRIES = 12
    private const val MAX_MEMORY_BYTES = 24L * 1024L * 1024L
    private const val MAX_SNAPSHOT_WIDTH = 1080
    private const val MAX_SNAPSHOT_HEIGHT = 3072
    private const val MAX_DISK_SNAPSHOT_FILES = 80
    private const val MAX_DISK_SNAPSHOT_BYTES = 48L * 1024L * 1024L
    private const val SNAPSHOT_META_VERSION = 1
    private val memoryMap = java.util.LinkedHashMap<String, SnapshotEntry>(16, 0.75f, true)

    fun clearMemory() {
        synchronized(memoryMap) { memoryMap.clear() }
    }

    fun memoryCount(): Int = synchronized(memoryMap) { memoryMap.size }

    private fun uniqueMemoryBytesLocked(): Long {
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<ImageBitmap, Boolean>())
        var total = 0L
        for (entry in memoryMap.values) {
            if (seen.add(entry.imageBitmap)) {
                total += entry.imageBitmap.width.toLong() * entry.imageBitmap.height.toLong() * 4L
            }
        }
        return total
    }

    fun memoryBytes(): Long = synchronized(memoryMap) { uniqueMemoryBytesLocked() }

    /** 显式失效某条消息关联的内存与磁盘快照（重载/编辑时调用）。 */
    fun invalidateForMessage(messageKey: String?, context: Context? = null) {
        if (messageKey.isNullOrEmpty()) return
        val prefix = "$messageKey#"
        val removedKeys = mutableListOf<String>()
        synchronized(memoryMap) {
            val it = memoryMap.keys.iterator()
            while (it.hasNext()) {
                val k = it.next()
                if (k.startsWith(prefix)) {
                    removedKeys.add(k)
                    it.remove()
                }
            }
        }
        val appCtx = context?.applicationContext ?: return
        snapshotIoScope.launch {
            runCatching {
                val dir = File(appCtx.filesDir, "panel_snapshots")
                if (!dir.isDirectory) return@runCatching
                val sanitizedPrefix = "snap_" + prefix.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(80)
                dir.listFiles()?.forEach { f ->
                    if (f.name.startsWith(sanitizedPrefix)) f.delete()
                }
                removedKeys.forEach { k ->
                    val name = safeFileName(k)
                    File(dir, name).delete()
                    File(dir, "$name.meta").delete()
                }
            }
        }
    }

    private fun pruneDiskIfNeeded(dir: File) {
        runCatching {
            val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".png") } ?: return@runCatching
            var totalBytes = files.sumOf { it.length() }
            if (files.size <= MAX_DISK_SNAPSHOT_FILES && totalBytes <= MAX_DISK_SNAPSHOT_BYTES) return@runCatching
            val sorted = files.sortedBy { it.lastModified() }
            var remaining = files.size
            for (f in sorted) {
                if (remaining <= MAX_DISK_SNAPSHOT_FILES && totalBytes <= MAX_DISK_SNAPSHOT_BYTES) break
                val len = f.length()
                if (f.delete()) {
                    File(dir, "${f.name}.meta").delete()
                    totalBytes -= len
                    remaining--
                }
            }
        }
    }

    private fun writeMeta(pngFile: File, heightDp: Int, aspectRatio: Float, ready: Boolean) {
        runCatching {
            File(pngFile.parentFile, "${pngFile.name}.meta").writeText(
                "v=$SNAPSHOT_META_VERSION\nheightDp=$heightDp\naspectRatio=$aspectRatio\nready=$ready\n",
                Charsets.UTF_8,
            )
        }
    }

    private data class DiskMeta(val heightDp: Int, val aspectRatio: Float, val ready: Boolean)

    private fun readMeta(pngFile: File): DiskMeta? = runCatching {
        val metaFile = File(pngFile.parentFile, "${pngFile.name}.meta")
        if (!metaFile.isFile) return@runCatching null
        val kv = HashMap<String, String>()
        metaFile.readLines(Charsets.UTF_8).forEach { line ->
            val eq = line.indexOf('=')
            if (eq > 0) kv[line.substring(0, eq).trim()] = line.substring(eq + 1).trim()
        }
        if (kv["v"]?.toIntOrNull() != SNAPSHOT_META_VERSION) return@runCatching null
        DiskMeta(
            heightDp = kv["heightDp"]?.toIntOrNull() ?: 0,
            aspectRatio = kv["aspectRatio"]?.toFloatOrNull() ?: 0f,
            ready = kv["ready"] == "true",
        )
    }.getOrNull()

    fun compositeKey(messageKey: String?, contentHash: Int): String? {
        if (messageKey.isNullOrEmpty()) return null
        return "$messageKey#$contentHash"
    }

    fun compositeKey(
        messageKey: String?,
        contentHash: Int,
        isDarkTheme: Boolean,
        widthPx: Int,
        fontScale: Float,
    ): String? {
        if (messageKey.isNullOrEmpty()) return null
        val themeTag = if (isDarkTheme) "dark" else "light"
        val fontBucket = (fontScale * 100f).toInt().coerceIn(50, 300)
        return "$messageKey#$contentHash#$themeTag#w${widthPx.coerceAtLeast(1)}#fs$fontBucket"
    }

    /**
     * **内容级**快照 key（不含 messageKey），仅限纯 STATIC 无状态面板复用。
     */
    fun contentKey(
        contentHash: Int,
        isDarkTheme: Boolean,
        widthPx: Int,
        fontScale: Float,
    ): String {
        val themeTag = if (isDarkTheme) "dark" else "light"
        val fontBucket = (fontScale * 100f).toInt().coerceIn(50, 300)
        return "c$contentHash#$themeTag#w${widthPx.coerceAtLeast(1)}#fs$fontBucket"
    }

    private fun safeFileName(compositeKey: String): String {
        val sanitized = compositeKey.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(80)
        val hashHex = Integer.toHexString(compositeKey.hashCode())
        return "snap_${sanitized}_$hashHex.png"
    }

    private fun ImageBitmap.asAndroidBitmapCompat(): Bitmap? = runCatching {
        val w = this.width
        val h = this.height
        if (w <= 0 || h <= 0) return@runCatching null
        val pixels = IntArray(w * h)
        this.readPixels(pixels, 0, w, 0, 0, w, h)
        Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }.getOrNull()

    fun getMemory(compositeKey: String?): SnapshotEntry? {
        if (compositeKey.isNullOrEmpty()) return null
        return synchronized(memoryMap) { memoryMap[compositeKey] }
    }

    private val snapshotIoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val renderedOnceKeys = java.util.Collections.synchronizedSet(HashSet<String>())
    private val renderedOnceLoadStarted = AtomicBoolean(false)
    private val _renderedOnceVersion = MutableStateFlow(0)
    val renderedOnceVersion: StateFlow<Int> = _renderedOnceVersion.asStateFlow()

    /** 标记该内容已真实渲染完成一次（renderReady 之后调用）。仅首次新增时追加落盘，防止文件无限膨胀。 */
    fun markRenderedOnce(contentKey: String, context: Context?) {
        if (contentKey.isEmpty()) return
        if (!renderedOnceKeys.add(contentKey)) return
        val ctx = context?.applicationContext ?: return
        snapshotIoScope.launch {
            runCatching {
                val dir = File(ctx.filesDir, "panel_snapshots").apply { mkdirs() }
                File(dir, "rendered_once.txt").appendText(contentKey + "\n")
            }
        }
    }

    /** 该内容是否已经真实渲染完成过一次。首次调用异步加载磁盘登记表，杜绝主线程同步 readLines。 */
    fun isRenderedOnce(contentKey: String, context: Context?): Boolean {
        if (contentKey.isEmpty()) return false
        if (renderedOnceLoadStarted.compareAndSet(false, true)) {
            val ctx = context?.applicationContext
            if (ctx != null) {
                snapshotIoScope.launch {
                    runCatching {
                        val f = File(ctx.filesDir, "panel_snapshots/rendered_once.txt")
                        if (f.isFile) {
                            f.readLines(Charsets.UTF_8).forEach { line ->
                                val trimmed = line.trim()
                                if (trimmed.isNotEmpty()) renderedOnceKeys.add(trimmed)
                            }
                            _renderedOnceVersion.value = _renderedOnceVersion.value + 1
                        }
                    }
                }
            }
        }
        return renderedOnceKeys.contains(contentKey)
    }

    /**
     * 写入内容级快照（仅限纯 STATIC 面板跨楼层共享），可选落盘以便下次冷启动复用。
     */
    fun putContentEntry(
        contentKey: String,
        entry: SnapshotEntry,
        context: Context?,
        writeDisk: Boolean = true,
    ) {
        if (contentKey.isEmpty()) return
        putMemory(contentKey, entry)
        if (!writeDisk) return
        val ctx = context?.applicationContext ?: return
        snapshotIoScope.launch {
            runCatching {
                val dir = File(ctx.filesDir, "panel_snapshots").apply { mkdirs() }
                val outFile = File(dir, safeFileName(contentKey))
                if (!outFile.isFile) {
                    val bmp = entry.imageBitmap.asAndroidBitmapCompat()
                    if (bmp != null) {
                        FileOutputStream(outFile).use { fos ->
                            bmp.compress(Bitmap.CompressFormat.PNG, 92, fos)
                        }
                        writeMeta(outFile, entry.heightDp, entry.aspectRatio, entry.ready)
                        pruneDiskIfNeeded(dir)
                    }
                }
            }
        }
    }

    private fun putMemory(compositeKey: String, entry: SnapshotEntry) {
        synchronized(memoryMap) {
            memoryMap[compositeKey] = entry
            while (memoryMap.size > MAX_MEMORY_ENTRIES || uniqueMemoryBytesLocked() > MAX_MEMORY_BYTES) {
                val it = memoryMap.keys.iterator()
                if (!it.hasNext()) break
                val oldest = it.next()
                if (oldest == compositeKey && memoryMap.size == 1) break
                it.remove()
            }
        }
    }

    suspend fun loadFromDiskIfNeeded(
        context: Context,
        compositeKey: String?,
        fallbackHeightDp: Int,
        density: Float,
    ): SnapshotEntry? {
        if (compositeKey.isNullOrEmpty()) return null
        getMemory(compositeKey)?.let { return it }
        return withContext(Dispatchers.IO) {
            runCatching {
                val dir = File(context.filesDir, "panel_snapshots")
                val file = File(dir, safeFileName(compositeKey))
                if (!file.isFile || file.length() <= 0L) return@withContext null
                val meta = readMeta(file)
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, bounds)
                var sample = 1
                while (bounds.outWidth / sample > MAX_SNAPSHOT_WIDTH ||
                    bounds.outHeight / sample > MAX_SNAPSHOT_HEIGHT
                ) {
                    sample *= 2
                }
                val bmp = BitmapFactory.decodeFile(
                    file.absolutePath,
                    BitmapFactory.Options().apply { inSampleSize = sample },
                ) ?: return@withContext null
                val resolvedHeightDp = when {
                    meta != null && meta.heightDp > 0 -> meta.heightDp
                    fallbackHeightDp > 0 -> fallbackHeightDp
                    else -> (bmp.height / density.coerceAtLeast(1f)).toInt().coerceAtLeast(48)
                }
                val ratio = if (meta != null && meta.aspectRatio in 0.05f..20f) {
                    meta.aspectRatio
                } else {
                    (bmp.width.toFloat() / bmp.height.coerceAtLeast(1).toFloat()).coerceIn(0.05f, 20f)
                }
                val entry = SnapshotEntry(
                    imageBitmap = bmp.asImageBitmap(),
                    heightDp = resolvedHeightDp,
                    aspectRatio = ratio,
                    // 仅当 .meta sidecar 明确记录 ready=true（且版本匹配）才允许冷启动直接显示，
                    // 无 .meta 的旧图仍保守按未就绪处理，避免把早期空白帧固化上屏。
                    ready = meta?.ready == true,
                )
                file.setLastModified(System.currentTimeMillis())
                putMemory(compositeKey, entry)
                entry
            }.getOrNull()
        }
    }

    /**
     * 判断位图是否「几乎空白」：抽样统计不同颜色数量，过少则认为是未渲染完成的帧。
     */
    private fun isLikelyBlankBitmap(bmp: Bitmap): Boolean = runCatching {
        val w = bmp.width
        val h = bmp.height
        if (w < 8 || h < 8) return@runCatching true
        val sampleCols = 12
        val sampleRows = 16
        val distinct = HashSet<Int>()
        for (row in 0 until sampleRows) {
            val y = (row * (h - 1) / (sampleRows - 1).coerceAtLeast(1))
            for (col in 0 until sampleCols) {
                val x = (col * (w - 1) / (sampleCols - 1).coerceAtLeast(1))
                distinct.add(bmp.getPixel(x, y))
                if (distinct.size > 4) return@runCatching false
            }
        }
        // 采样点只有 <=4 种颜色 -> 视为空白/纯色帧
        distinct.size <= 4
    }.getOrDefault(true)

    fun captureFromWebView(
        context: Context,
        compositeKey: String?,
        webView: WebView?,
        heightDp: Int,
        /** 是否在渲染确认完成(renderReady)之后捕获；false 表示可能是空白帧。 */
        renderReadyAtCapture: Boolean = false,
        contentKey: String? = null,
    ): SnapshotEntry? {
        if (compositeKey.isNullOrEmpty() || webView == null || heightDp <= 0) return null
        val w = webView.width
        val h = webView.height
        if (w < 16 || h < 16) return null
        if (h > MAX_TILE_CAPTURE_HEIGHT_PX) {
            runCatching {
                TavernRuntimeManager.appendLog(
                    "warn",
                    "[panel-snapshot] skipped extremely tall panel key=$compositeKey h=${h}px > $MAX_TILE_CAPTURE_HEIGHT_PX (keep alive)",
                )
            }
            return null
        }
        return runCatching {
            val maxDimW = MAX_SNAPSHOT_WIDTH.toFloat()
            val maxDimH = MAX_SNAPSHOT_HEIGHT.toFloat()
            // 强制使用单一等比例缩放因子 uniformScale，保证水平与垂直缩放率 100% 相同，绝不压扁长图！
            val uniformScale = minOf(1f, maxDimW / w.toFloat(), maxDimH / h.toFloat()).coerceAtLeast(0.1f)
            val targetW = (w * uniformScale).toInt().coerceAtLeast(16)
            val targetH = (h * uniformScale).toInt().coerceAtLeast(16)
            val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            if (h > 4096) {
                val tileHeightPx = 2048
                var offsetY = 0
                while (offsetY < h) {
                    val sliceH = minOf(tileHeightPx, h - offsetY)
                    canvas.save()
                    canvas.scale(uniformScale, uniformScale)
                    canvas.clipRect(0, offsetY, w, offsetY + sliceH)
                    webView.draw(canvas)
                    canvas.restore()
                    offsetY += sliceH
                }
            } else {
                if (uniformScale != 1f) {
                    canvas.scale(uniformScale, uniformScale)
                }
                webView.draw(canvas)
            }
            val ratio = (targetW.toFloat() / targetH.toFloat()).coerceIn(0.05f, 20f)
            if (isLikelyBlankBitmap(bmp)) {
                runCatching {
                    TavernRuntimeManager.appendLog(
                        "warn",
                        "[panel-snapshot] blank frame rejected key=$compositeKey (${targetW}x${targetH})",
                    )
                }
                return@runCatching null
            }
            val entry = SnapshotEntry(
                imageBitmap = bmp.asImageBitmap(),
                heightDp = heightDp,
                aspectRatio = ratio,
                ready = renderReadyAtCapture,
            )
            putMemory(compositeKey, entry)
            val appCtx = context.applicationContext
            snapshotIoScope.launch {
                runCatching {
                    val dir = File(appCtx.filesDir, "panel_snapshots").apply { mkdirs() }
                    val outFile = File(dir, safeFileName(compositeKey))
                    val baos = java.io.ByteArrayOutputStream()
                    bmp.compress(Bitmap.CompressFormat.PNG, 92, baos)
                    val pngBytes = baos.toByteArray()
                    outFile.writeBytes(pngBytes)
                    writeMeta(outFile, heightDp, ratio, renderReadyAtCapture)
                    if (!contentKey.isNullOrEmpty() && contentKey != compositeKey) {
                        val contentFile = File(dir, safeFileName(contentKey))
                        if (!contentFile.isFile) {
                            contentFile.writeBytes(pngBytes)
                            writeMeta(contentFile, heightDp, ratio, renderReadyAtCapture)
                        }
                    }
                    pruneDiskIfNeeded(dir)
                }
            }
            entry
        }.getOrNull()
    }
}

/**
 * 阶段 4：冻结面板状态存储（表单值 / details[open] / 滚动位置 / active 标记 JSON + 导出 HTML）。
 * 存盘路径：`filesDir/panel_states/state_<safeKey>.json` 与 `.html`。
 */
internal object PanelFrozenStateStore {
    data class FrozenState(
        val stateJson: String,
        val exportedHtml: String,
        val savedAtMs: Long = System.currentTimeMillis(),
    )

    private const val MAX_MEMORY_ENTRIES = 32
    private val map = java.util.LinkedHashMap<String, FrozenState>(32, 0.75f, true)
    private val frozenStateIoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun safeBaseName(compositeKey: String): String {
        val sanitized = compositeKey.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(80)
        val hashHex = Integer.toHexString(compositeKey.hashCode())
        return "state_${sanitized}_$hashHex"
    }

    fun getMemory(compositeKey: String?): FrozenState? {
        if (compositeKey.isNullOrEmpty()) return null
        return synchronized(map) { map[compositeKey] }
    }

    fun save(context: Context, compositeKey: String?, stateJson: String, exportedHtml: String) {
        if (compositeKey.isNullOrEmpty()) return
        val entry = FrozenState(stateJson = stateJson, exportedHtml = exportedHtml)
        synchronized(map) {
            map[compositeKey] = entry
            while (map.size > MAX_MEMORY_ENTRIES) {
                val it = map.keys.iterator()
                if (!it.hasNext()) break
                it.next()
                it.remove()
            }
        }
        val appCtx = context.applicationContext
        val base = safeBaseName(compositeKey)
        frozenStateIoScope.launch {
            runCatching {
                val dir = File(appCtx.filesDir, "panel_states").apply { mkdirs() }
                File(dir, "$base.json").writeText(stateJson, Charsets.UTF_8)
                if (exportedHtml.isNotEmpty()) {
                    File(dir, "$base.html").writeText(exportedHtml, Charsets.UTF_8)
                }
            }
        }
    }

    suspend fun loadIfNeeded(context: Context, compositeKey: String?): FrozenState? {
        if (compositeKey.isNullOrEmpty()) return null
        getMemory(compositeKey)?.let { return it }
        return withContext(Dispatchers.IO) {
            runCatching {
                val dir = File(context.filesDir, "panel_states")
                val base = safeBaseName(compositeKey)
                val jsonFile = File(dir, "$base.json")
                if (!jsonFile.isFile) return@withContext null
                val stateJson = jsonFile.readText(Charsets.UTF_8)
                val htmlFile = File(dir, "$base.html")
                val exportedHtml = if (htmlFile.isFile) htmlFile.readText(Charsets.UTF_8) else ""
                val entry = FrozenState(stateJson = stateJson, exportedHtml = exportedHtml)
                synchronized(map) { map[compositeKey] = entry }
                entry
            }.getOrNull()
        }
    }

    fun parseDehydratePayload(evalResult: String?): Pair<String, String>? {
        if (evalResult.isNullOrBlank() || evalResult == "null" || evalResult == "\"\"") return null
        return runCatching {
            val unquoted = if (evalResult.startsWith("\"") && evalResult.endsWith("\"")) {
                JSONObject("{\"v\":$evalResult}").getString("v")
            } else {
                evalResult
            }
            if (unquoted.isBlank()) return null
            val obj = JSONObject(unquoted)
            val stateObj = obj.optJSONObject("state") ?: return null
            val htmlStr = obj.optString("html", "")
            stateObj.toString() to htmlStr
        }.getOrNull()
    }
}

/**
 * 面板已测高度缓存（按 `messageKey + contentHash` 复合键存储，避免消息编辑或切换 swipe 分支后命中旧高度）。
 */
internal object PanelHeightCache {
    private const val MAX_ENTRIES = 64
    private val map = java.util.LinkedHashMap<String, Int>(16, 0.75f, true)

    private fun compositeKey(key: String?, contentHash: Int): String? {
        if (key.isNullOrEmpty()) return null
        return "$key#$contentHash"
    }

    fun get(key: String?, contentHash: Int = 0): Int {
        val ck = compositeKey(key, contentHash) ?: return 0
        return synchronized(map) { map[ck] ?: 0 }
    }

    fun put(key: String?, contentHash: Int = 0, height: Int) {
        val ck = compositeKey(key, contentHash) ?: return
        if (height <= 0) return
        synchronized(map) {
            map[ck] = height
            while (map.size > MAX_ENTRIES) {
                val it = map.keys.iterator()
                if (!it.hasNext()) break
                it.next()
                it.remove()
            }
        }
    }

    fun invalidateForMessage(key: String?) {
        if (key.isNullOrEmpty()) return
        val prefix = "$key#"
        synchronized(map) {
            val toRemove = map.keys.filter { it == key || it.startsWith(prefix) }
            toRemove.forEach { map.remove(it) }
        }
    }
}

