package me.rerere.rikkahub.ui.pages.log

import android.content.ClipData
import android.content.Intent
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.compose.material3.TextButton
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.ClipEntry
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.rikkahub.data.st.runtime.TavernRuntimeManager
import androidx.compose.foundation.clickable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Switch
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.common.android.LogEntry
import me.rerere.common.android.Logging
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.JsonTree
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import me.rerere.rikkahub.utils.JsonInstantPretty
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.runtime.mutableIntStateOf
import java.io.File

@Composable
fun LogPage() {
    var selectedTab by remember { mutableIntStateOf(0) }
    var logs by remember { mutableStateOf(Logging.getRecentLogs()) }
    var requestLoggingEnabled by remember { mutableStateOf(Logging.isRequestLoggingEnabled()) }
    var refreshToken by remember { mutableIntStateOf(0) }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text("诊断与运行日志") },
                navigationIcon = { BackButton() },
                actions = {
                    TextButton(onClick = {
                        logs = Logging.getRecentLogs()
                        refreshToken++
                    }) { Text("刷新") }
                    IconButton(
                        onClick = {
                            Logging.clear()
                            logs = Logging.getRecentLogs()
                            refreshToken++
                        }
                    ) {
                        Icon(HugeIcons.Delete01, contentDescription = "清空 HTTP 日志")
                    }
                },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { contentPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding),
        ) {
            PrimaryTabRow(selectedTabIndex = selectedTab) {
                Tab(selected = selectedTab == 0, onClick = { selectedTab = 0 }, text = { Text("运行日志") })
                Tab(selected = selectedTab == 1, onClick = { selectedTab = 1 }, text = { Text("加载耗时") })
                Tab(selected = selectedTab == 2, onClick = { selectedTab = 2 }, text = { Text("请求与异常") })
            }
            when (selectedTab) {
                0 -> RuntimeLogTab(refreshToken = refreshToken, modifier = Modifier.fillMaxSize())
                1 -> BootTimelineTab(refreshToken = refreshToken, modifier = Modifier.fillMaxSize())
                else -> UnifiedLogList(
                    logs = logs,
                    requestLoggingEnabled = requestLoggingEnabled,
                    onRequestLoggingChange = {
                        requestLoggingEnabled = it
                        Logging.setRequestLoggingEnabled(it)
                    },
                    refreshToken = refreshToken,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

@Composable
private fun RuntimeLogTab(refreshToken: Int, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var status by remember {
        mutableStateOf(
            TavernRuntimeManager.RuntimeLogStatus(
                file = null,
                path = "加载中…",
                sizeBytes = 0L,
                usedFallback = false,
                error = null,
            )
        )
    }
    var rawLines by remember { mutableStateOf<List<String>>(emptyList()) }
    var search by remember { mutableStateOf("") }
    var levelFilter by remember { mutableStateOf("ALL") }

    suspend fun reload() {
        val loaded = withContext(Dispatchers.IO) {
            TavernRuntimeManager.flushLogsSync()
            val st = TavernRuntimeManager.getRuntimeLogStatus(context)
            val lines = st.file?.takeIf { it.isFile }?.let { f ->
                runCatching { f.readText(Charsets.UTF_8).takeLast(120_000).lines().filter { it.isNotBlank() } }.getOrDefault(emptyList())
            } ?: emptyList()
            st to lines
        }
        status = loaded.first
        rawLines = loaded.second.asReversed()
    }

    LaunchedEffect(context, refreshToken) { reload() }

    val filtered = remember(rawLines, search, levelFilter) {
        val q = search.trim()
        rawLines.filter { line ->
            val levelOk = when (levelFilter) {
                "ERROR" -> line.contains("[error]", ignoreCase = true) || line.contains("ERROR")
                "WARN" -> line.contains("[warn]", ignoreCase = true) || line.contains("WARN")
                "PERF" -> line.contains("[perf]") || line.contains("[webview-boot]") || line.contains("[ext-settings]") || line.contains("[route3]")
                "PANEL" -> line.contains("[panel")
                else -> true
            }
            levelOk && (q.isEmpty() || line.contains(q, ignoreCase = true))
        }
    }

    LazyColumn(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(16.dp),
    ) {
        item {
            TavernRuntimeLogCard(
                status = status,
                onRefresh = { scope.launch { reload() } },
                onClear = {
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            status.file?.takeIf { it.isFile }?.writeText("", Charsets.UTF_8)
                        }
                        reload()
                    }
                },
                onCopyFiltered = {
                    scope.launch {
                        val txt = filtered.asReversed().joinToString("\n").takeLast(64_000)
                        if (txt.isNotEmpty()) {
                            runCatching {
                                clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("tavern-runtime.log", txt)))
                                Toast.makeText(context, "已复制筛选后日志（${filtered.size} 行）", Toast.LENGTH_SHORT).show()
                            }.onFailure {
                                Toast.makeText(context, "复制失败，请使用分享/导出", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                },
            )
        }
        item {
            OutlinedTextField(
                value = search,
                onValueChange = { search = it },
                placeholder = { Text("搜索关键词（如 [panel] / [ext-settings] / error）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        item {
            val chips = listOf("ALL" to "全部", "ERROR" to "错误", "WARN" to "警告", "PERF" to "耗时/路线③", "PANEL" to "面板")
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(chips) { (key, label) ->
                    FilterChip(
                        selected = levelFilter == key,
                        onClick = { levelFilter = key },
                        label = { Text(label) },
                    )
                }
            }
        }
        if (filtered.isEmpty()) {
            item {
                Text(
                    text = "暂无匹配日志",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(12.dp),
                )
            }
        } else {
            items(filtered.take(400)) { line ->
                val color = when {
                    line.contains("[error]", ignoreCase = true) -> MaterialTheme.colorScheme.error
                    line.contains("[warn]", ignoreCase = true) -> MaterialTheme.colorScheme.tertiary
                    line.contains("[webview-boot]") || line.contains("[perf]") -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurface
                }
                SelectionContainer {
                    Text(
                        text = line,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = JetbrainsMono,
                        color = color,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

@Composable
private fun BootTimelineTab(refreshToken: Int, modifier: Modifier = Modifier) {
    val records = remember(refreshToken) { TavernRuntimeManager.bootTimeline() }
    val grouped = remember(records) {
        records.groupBy { "${it.hostType}:${it.hostId}" }.entries.toList().asReversed()
    }
    val fmt = remember { SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault()) }

    LazyColumn(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = PaddingValues(16.dp),
    ) {
        if (grouped.isEmpty()) {
            item {
                Card(modifier = Modifier.fillMaxWidth(), colors = CustomColors.cardColorsOnSurfaceContainer) {
                    Text(
                        text = "暂无 WebView 启动耗时记录；打开聊天页、面板、扩展设置或外部网页预览后点右上角「刷新」。",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        } else {
            items(grouped, key = { it.key }) { (groupKey, items) ->
                val sorted = items.sortedBy { it.seq }
                val firstTs = sorted.firstOrNull()?.timestampMs ?: 0L
                val totalMs = ((sorted.lastOrNull()?.timestampMs ?: firstTs) - firstTs).coerceAtLeast(0L)
                Card(modifier = Modifier.fillMaxWidth(), colors = CustomColors.cardColorsOnSurfaceContainer) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(groupKey, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                            Text("总跨度 ${totalMs}ms", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                        }
                        HorizontalDivider()
                        var prevTs = firstTs
                        sorted.forEach { rec ->
                            val delta = (rec.timestampMs - prevTs).coerceAtLeast(0L)
                            prevTs = rec.timestampMs
                            SelectionContainer {
                                Text(
                                    text = "${fmt.format(Date(rec.timestampMs))} (+${delta}ms) [${rec.stage}] ${rec.detail}",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = JetbrainsMono,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun UnifiedLogList(
    logs: List<LogEntry>,
    requestLoggingEnabled: Boolean,
    onRequestLoggingChange: (Boolean) -> Unit,
    refreshToken: Int,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var selectedLog by remember { mutableStateOf<LogEntry.RequestLog?>(null) }
    val sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
    val scope = rememberCoroutineScope()
    val sortedLogs = remember(logs) { logs.sortedByDescending { it.timestamp } }
    var crashFiles by remember { mutableStateOf<List<File>>(emptyList()) }

    LaunchedEffect(context, refreshToken) {
        crashFiles = withContext(Dispatchers.IO) {
            val dir = File(context.filesDir, "crash_logs")
            dir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() }?.take(10) ?: emptyList()
        }
    }

    LazyColumn(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(16.dp)
    ) {
        item {
            RequestLoggingSwitchCard(
                enabled = requestLoggingEnabled,
                onEnabledChange = onRequestLoggingChange
            )
        }

        if (crashFiles.isNotEmpty()) {
            item {
                Card(modifier = Modifier.fillMaxWidth(), colors = CustomColors.cardColorsOnSurfaceContainer) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("最近异常/强杀记录（crash_logs）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        crashFiles.forEach { f ->
                            Text(
                                text = "${f.name} (${f.length()} B)",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = JetbrainsMono,
                                modifier = Modifier.clickable {
                                    runCatching {
                                        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
                                        val intent = Intent(Intent.ACTION_SEND).apply {
                                            type = "text/plain"
                                            putExtra(Intent.EXTRA_STREAM, uri)
                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        }
                                        context.startActivity(Intent.createChooser(intent, f.name))
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }

        items(sortedLogs, key = { it.id }, contentType = { it.javaClass.simpleName }) { log ->
            when (log) {
                is LogEntry.RequestLog -> RequestLogCard(
                    log = log,
                    onClick = {
                        selectedLog = log
                        scope.launch { sheetState.show() }
                    }
                )

                is LogEntry.TextLog -> TextLogCard(log = log)
            }
        }
        if (sortedLogs.isEmpty()) {
            item {
                Box(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                    Text("暂无 HTTP 请求或文本日志", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }

    selectedLog?.let { log ->
        ModalBottomSheet(
            onDismissRequest = { selectedLog = null },
            sheetState = sheetState
        ) {
            RequestLogDetail(log)
        }
    }
}

@Composable
private fun TavernRuntimeLogCard(
    status: TavernRuntimeManager.RuntimeLogStatus,
    onRefresh: () -> Unit,
    onClear: () -> Unit,
    onCopyFiltered: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CustomColors.cardColorsOnSurfaceContainer,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = "tavern-runtime.log",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
            )
            val sizeLabel = if (status.file != null) {
                "${status.sizeBytes / 1024} KB (${status.sizeBytes} B)"
            } else {
                "尚未生成日志文件"
            }
            val storageLabel = if (status.usedFallback) "（已回退至内部存储）" else ""
            Text(
                text = "$sizeLabel$storageLabel",
                style = MaterialTheme.typography.bodySmall,
                color = if (status.usedFallback) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = status.path,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = JetbrainsMono,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            status.error?.takeIf { it.isNotBlank() }?.let { err ->
                Text(
                    text = err,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Spacer(modifier = Modifier.height(2.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onRefresh) { Text("刷新") }
                TextButton(
                    enabled = status.file != null,
                    onClick = {
                        scope.launch {
                            val file = status.file
                            if (file == null || !file.isFile) {
                                Toast.makeText(context, "日志文件不存在", Toast.LENGTH_SHORT).show()
                                return@launch
                            }
                            withContext(Dispatchers.IO) { TavernRuntimeManager.flushLogsSync() }
                            runCatching {
                                val uri = FileProvider.getUriForFile(
                                    context,
                                    "${context.packageName}.fileprovider",
                                    file,
                                )
                                val intent = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_STREAM, uri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(Intent.createChooser(intent, "导出 tavern-runtime.log"))
                            }.onFailure { e ->
                                Toast.makeText(context, "导出失败: ${e.message}", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                ) { Text("分享/导出") }
                TextButton(enabled = status.file != null, onClick = onCopyFiltered) { Text("复制筛选") }
                TextButton(enabled = status.file != null, onClick = onClear) { Text("清空") }
            }
        }
    }
}

@Composable
private fun RequestLoggingSwitchCard(
    enabled: Boolean,
    onEnabledChange: (Boolean) -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CustomColors.cardColorsOnSurfaceContainer,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.log_page_record_requests),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = stringResource(R.string.log_page_record_requests_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = enabled,
                onCheckedChange = onEnabledChange
            )
        }
    }
}

@Composable
private fun RequestLogCard(log: LogEntry.RequestLog, onClick: () -> Unit) {
    val dateFormat = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        colors = CustomColors.cardColorsOnSurfaceContainer,
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = log.method,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = dateFormat.format(Date(log.timestamp)),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Text(
                text = log.url,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = JetbrainsMono,
                maxLines = 2
            )

            Row(
                horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                log.responseCode?.let { code ->
                    Text(
                        text = "Status: $code",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (code in 200..299) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.error
                        }
                    )
                }
                log.durationMs?.let { duration ->
                    Text(
                        text = "${duration}ms",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            log.error?.let { error ->
                Text(
                    text = "Error: $error",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

@Composable
private fun RequestLogDetail(log: LogEntry.RequestLog) {
    val dateFormat = remember { SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault()) }
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    SelectionContainer {
        LazyColumn(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Text(
                    text = "Request Details",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
            }

            item {
                DetailSection("Time", dateFormat.format(Date(log.timestamp)))
            }

            item {
                DetailSection("URL", log.url)
            }

            item {
                DetailSection("Method", log.method)
            }

            log.responseCode?.let { code ->
                item {
                    DetailSection("Status Code", code.toString())
                }
            }

            log.durationMs?.let { duration ->
                item {
                    DetailSection("Duration", "${duration}ms")
                }
            }

            log.error?.let { error ->
                item {
                    DetailSection("Error", error)
                }
            }

            if (log.requestHeaders.isNotEmpty()) {
                item {
                    HorizontalDivider()
                    Text(
                        text = "Request Headers",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
                log.requestHeaders.forEach { (key, value) ->
                    item {
                        HeaderItem(key, value)
                    }
                }
            }

            log.requestBody?.let { body ->
                item {
                    HorizontalDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Request Body",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(top = 8.dp)
                        )
                        IconButton(
                            onClick = {
                                scope.launch {
                                    try {
                                        clipboard.setClipEntry(
                                            ClipEntry(ClipData.newPlainText("Request Body", body))
                                        )
                                    } catch (e: RuntimeException) {
                                        // 内容过大时 Binder 会抛出 TransactionTooLargeException (被包装为 RuntimeException)
                                        Toast.makeText(
                                            context,
                                            "Copy failed: content too large for clipboard",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                }
                            }
                        ) {
                            Icon(
                                imageVector = HugeIcons.Copy01,
                                contentDescription = stringResource(R.string.copy)
                            )
                        }
                    }
                    val jsonElement = remember(body) {
                        runCatching { JsonInstantPretty.parseToJsonElement(body) }.getOrNull()
                    }
                    if (jsonElement != null) {
                        JsonTree(
                            json = jsonElement,
                            modifier = Modifier.padding(top = 4.dp),
                            initialExpandLevel = 2
                        )
                    } else {
                        Text(
                            text = body,
                            fontFamily = JetbrainsMono,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                }
            }

            if (log.responseHeaders.isNotEmpty()) {
                item {
                    HorizontalDivider()
                    Text(
                        text = "Response Headers",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
                log.responseHeaders.forEach { (key, value) ->
                    item {
                        HeaderItem(key, value)
                    }
                }
            }
        }
    }
}

@Composable
private fun DetailSection(label: String, value: String) {
    Column {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = JetbrainsMono
        )
    }
}

@Composable
private fun HeaderItem(key: String, value: String) {
    Column(modifier = Modifier.padding(vertical = 2.dp)) {
        Text(
            text = key,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = JetbrainsMono
        )
    }
}

@Composable
private fun TextLogCard(log: LogEntry.TextLog) {
    val dateFormat = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CustomColors.cardColorsOnSurfaceContainer,
    ) {
        SelectionContainer {
            Column(modifier = Modifier.padding(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = log.tag,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = dateFormat.format(Date(log.timestamp)),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    text = log.message,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = JetbrainsMono
                )
            }
        }
    }
}
