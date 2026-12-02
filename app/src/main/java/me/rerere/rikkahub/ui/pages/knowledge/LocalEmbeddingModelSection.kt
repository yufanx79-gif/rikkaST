package me.rerere.rikkahub.ui.pages.knowledge

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.EmbeddingEngineMode
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.knowledge.KnowledgeBaseService
import me.rerere.rikkahub.data.knowledge.local.LocalEmbeddingModelManager
import me.rerere.rikkahub.data.knowledge.local.LocalModelDownloadState
import org.koin.compose.koinInject

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LocalEmbeddingModelSection(
    settings: Settings,
    settingsStore: SettingsStore,
    kbService: KnowledgeBaseService,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val modelManager: LocalEmbeddingModelManager = koinInject()

    val installedModels by modelManager.installedModels.collectAsStateWithLifecycle()
    val downloadState by modelManager.downloadState.collectAsStateWithLifecycle()

    val ds = settings.displaySetting
    val activeModel = remember(installedModels, ds.activeLocalEmbeddingModelId) {
        modelManager.resolveActiveModel(ds.activeLocalEmbeddingModelId)
    }

    var isTesting by remember { mutableStateOf(false) }
    var isRebuilding by remember { mutableStateOf(false) }
    var showCustomUrlDialog by remember { mutableStateOf(false) }
    var showCustomOnnxDialog by remember { mutableStateOf(false) }

    // 导入 .zip 模型包
    val zipImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val res = modelManager.importFromZipUri(uri)
                res.onSuccess { installed ->
                    settingsStore.update { s ->
                        s.copy(
                            displaySetting = s.displaySetting.copy(
                                activeLocalEmbeddingModelId = installed.manifest.id,
                            )
                        )
                    }
                    Toast.makeText(
                        context,
                        "已导入模型：${installed.manifest.name}（${installed.manifest.dim} 维）",
                        Toast.LENGTH_LONG,
                    ).show()
                }.onFailure { err ->
                    Toast.makeText(context, "导入失败：${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "本地离线向量模型 (ONNX)",
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = "支持按需从 GitHub Releases 下载默认中文模型，或导入你自行下载的 ONNX 模型（.zip 或 .onnx + 词表）离线计算语义向量。",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // 引擎模式切换
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val modes = listOf(
                EmbeddingEngineMode.AUTO to "自动优先本地",
                EmbeddingEngineMode.LOCAL_ONLY to "仅本地离线",
                EmbeddingEngineMode.REMOTE_ONLY to "仅云端 API",
            )
            modes.forEach { (mode, label) ->
                FilterChip(
                    selected = ds.embeddingEngineMode == mode,
                    onClick = {
                        scope.launch {
                            settingsStore.update { s ->
                                s.copy(displaySetting = s.displaySetting.copy(embeddingEngineMode = mode))
                            }
                        }
                    },
                    label = { Text(label, style = MaterialTheme.typography.labelMedium) },
                )
            }
        }

        // 下载 / 安装状态展示
        when (val st = downloadState) {
            is LocalModelDownloadState.Downloading -> {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val mbDone = st.bytesDownloaded / (1024f * 1024f)
                            val sizeLabel = if (st.totalBytes > 0L) {
                                val mbTotal = st.totalBytes / (1024f * 1024f)
                                "%.1f / %.1f MB".format(mbDone, mbTotal)
                            } else {
                                "%.1f MB".format(mbDone)
                            }
                            Text(
                                text = "${st.statusText} $sizeLabel",
                                style = MaterialTheme.typography.labelMedium,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { modelManager.cancelDownload() }) {
                                Text("取消")
                            }
                        }
                        if (st.totalBytes > 0L) {
                            LinearProgressIndicator(
                                progress = { st.progress },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }

            is LocalModelDownloadState.Installing -> {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text(st.statusText, style = MaterialTheme.typography.labelMedium)
                }
            }

            is LocalModelDownloadState.Error -> {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = st.message,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { modelManager.clearError() }) {
                            Text("关闭")
                        }
                    }
                }
            }

            LocalModelDownloadState.Idle -> Unit
        }

        // 已安装模型列表
        if (installedModels.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                installedModels.forEach { item ->
                    val isSelected = activeModel?.manifest?.id == item.manifest.id
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
                        },
                        onClick = {
                            scope.launch {
                                settingsStore.update { s ->
                                    s.copy(
                                        displaySetting = s.displaySetting.copy(
                                            activeLocalEmbeddingModelId = item.manifest.id,
                                        )
                                    )
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = item.manifest.name,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val sizeMb = item.totalSizeBytes / (1024f * 1024f)
                                    Text(
                                        text = "${if (isSelected) "当前使用 · " else ""}${item.manifest.dim} 维 · %.1f MB · ${item.manifest.pooling.uppercase()}".format(sizeMb),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                TextButton(
                                    enabled = !isTesting,
                                    onClick = {
                                        isTesting = true
                                        scope.launch {
                                            val res = modelManager.smokeTest(item.manifest.id)
                                            isTesting = false
                                            res.onSuccess { r ->
                                                Toast.makeText(
                                                    context,
                                                    "推理正常：${r.modelName}（${r.dim} 维，耗时 ${r.elapsedMs} ms）",
                                                    Toast.LENGTH_LONG,
                                                ).show()
                                            }.onFailure { err ->
                                                Toast.makeText(context, "测试失败：${err.message}", Toast.LENGTH_LONG).show()
                                            }
                                        }
                                    },
                                ) {
                                    Text("测试", style = MaterialTheme.typography.labelSmall)
                                }
                                TextButton(
                                    onClick = {
                                        scope.launch {
                                            modelManager.deleteModel(item.manifest.id)
                                            Toast.makeText(context, "已删除模型 ${item.manifest.name}", Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                ) {
                                    Text(
                                        "删除",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        } else {
            Text(
                text = "当前未安装本地模型（${if (ds.embeddingEngineMode == EmbeddingEngineMode.AUTO) "将自动回退到云端 Embedding API" else "请先下载或导入模型"}）",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // 操作按钮组
        val busy = downloadState is LocalModelDownloadState.Downloading ||
            downloadState is LocalModelDownloadState.Installing
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Button(
                enabled = !busy,
                onClick = {
                    scope.launch {
                        val res = modelManager.downloadDefaultModel(ds.localEmbeddingCustomUrl)
                        res.onSuccess { installed ->
                            settingsStore.update { s ->
                                s.copy(
                                    displaySetting = s.displaySetting.copy(
                                        activeLocalEmbeddingModelId = installed.manifest.id,
                                    )
                                )
                            }
                            Toast.makeText(
                                context,
                                "本地模型已就绪：${installed.manifest.name}",
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                    }
                },
            ) {
                Text("下载默认模型", style = MaterialTheme.typography.labelMedium)
            }

            OutlinedButton(
                enabled = !busy,
                onClick = {
                    zipImportLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
                },
            ) {
                Text("导入模型包 (.zip)", style = MaterialTheme.typography.labelMedium)
            }

            OutlinedButton(
                enabled = !busy,
                onClick = { showCustomOnnxDialog = true },
            ) {
                Text("导入自定义 .onnx", style = MaterialTheme.typography.labelMedium)
            }

            OutlinedButton(
                onClick = {
                    runCatching {
                        val intent = Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse(LocalEmbeddingModelManager.GITHUB_RELEASES_PAGE_URL),
                        )
                        context.startActivity(intent)
                    }.onFailure {
                        Toast.makeText(context, "无法打开浏览器", Toast.LENGTH_SHORT).show()
                    }
                },
            ) {
                Text("GitHub 附件页", style = MaterialTheme.typography.labelMedium)
            }

            TextButton(onClick = { showCustomUrlDialog = true }) {
                Text(
                    if (ds.localEmbeddingCustomUrl.isBlank()) "自定义下载链接" else "已设自定义链接",
                    style = MaterialTheme.typography.labelMedium,
                )
            }

            if (installedModels.isNotEmpty()) {
                TextButton(
                    enabled = !isRebuilding,
                    onClick = {
                        isRebuilding = true
                        scope.launch {
                            val err = kbService.rebuildAllEmbeddings(settings)
                            isRebuilding = false
                            val msg = err ?: "已使用当前模型重建全部知识库向量"
                            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                        }
                    },
                ) {
                    Text(
                        if (isRebuilding) "重建中…" else "重建全部向量",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
    }

    if (showCustomUrlDialog) {
        var urlInput by remember { mutableStateOf(ds.localEmbeddingCustomUrl) }
        AlertDialog(
            onDismissRequest = { showCustomUrlDialog = false },
            title = { Text("自定义模型下载链接") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "留空则默认使用 GitHub Releases 官方地址；国内网络可填写镜像加速直链或你自己的 .zip 模型包直链。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = urlInput,
                        onValueChange = { urlInput = it },
                        label = { Text("下载 URL（.zip 直链）") },
                        placeholder = { Text(LocalEmbeddingModelManager.DEFAULT_GITHUB_RELEASE_URL) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        scope.launch {
                            settingsStore.update { s ->
                                s.copy(
                                    displaySetting = s.displaySetting.copy(
                                        localEmbeddingCustomUrl = urlInput.trim(),
                                    )
                                )
                            }
                        }
                        showCustomUrlDialog = false
                    },
                ) {
                    Text("保存")
                }
            },
            dismissButton = {
                TextButton(onClick = { showCustomUrlDialog = false }) {
                    Text("取消")
                }
            },
        )
    }

    if (showCustomOnnxDialog) {
        CustomOnnxImportDialog(
            modelManager = modelManager,
            onDismiss = { showCustomOnnxDialog = false },
            onImported = { installed ->
                scope.launch {
                    settingsStore.update { s ->
                        s.copy(
                            displaySetting = s.displaySetting.copy(
                                activeLocalEmbeddingModelId = installed.manifest.id,
                            )
                        )
                    }
                }
                Toast.makeText(
                    context,
                    "已导入自定义模型：${installed.manifest.name}（${installed.manifest.dim} 维）",
                    Toast.LENGTH_LONG,
                ).show()
                showCustomOnnxDialog = false
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CustomOnnxImportDialog(
    modelManager: LocalEmbeddingModelManager,
    onDismiss: () -> Unit,
    onImported: (me.rerere.rikkahub.data.knowledge.local.InstalledLocalModel) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var onnxUri by remember { mutableStateOf<Uri?>(null) }
    var vocabUri by remember { mutableStateOf<Uri?>(null) }
    var displayName by remember { mutableStateOf("") }
    var pooling by remember { mutableStateOf("auto") }
    var isImporting by remember { mutableStateOf(false) }

    val pickOnnx = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onnxUri = uri
    }
    val pickVocab = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vocabUri = uri
    }

    AlertDialog(
        onDismissRequest = { if (!isImporting) onDismiss() },
        title = { Text("导入自定义 ONNX 模型") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "适用于 BERT / BGE / MiniLM / E5 等 WordPiece 结构的 ONNX 向量模型，导入时会自动试跑推理并探测维度。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = displayName,
                    onValueChange = { displayName = it },
                    label = { Text("模型名称（可选）") },
                    placeholder = { Text("例如：bge-small-zh / all-MiniLM-L6-v2") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        enabled = !isImporting,
                        onClick = { pickOnnx.launch(arrayOf("*/*")) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            if (onnxUri == null) "选择 .onnx 文件" else "已选 .onnx ✓",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    OutlinedButton(
                        enabled = !isImporting,
                        onClick = { pickVocab.launch(arrayOf("text/plain", "application/json", "*/*")) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            if (vocabUri == null) "选择 vocab/tokenizer" else "已选词表 ✓",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("池化方式", style = MaterialTheme.typography.labelMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("auto" to "自动识别", "cls" to "CLS (BGE)", "mean" to "Mean (MiniLM/E5)").forEach { (k, label) ->
                            FilterChip(
                                selected = pooling == k,
                                onClick = { pooling = k },
                                label = { Text(label, style = MaterialTheme.typography.labelSmall) },
                            )
                        }
                    }
                }
                if (isImporting) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text("正在复制并验证模型推理…", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = !isImporting && onnxUri != null && vocabUri != null,
                onClick = {
                    val mUri = onnxUri ?: return@Button
                    val vUri = vocabUri ?: return@Button
                    isImporting = true
                    scope.launch {
                        val res = modelManager.importFromOnnxAndVocabUris(
                            onnxUri = mUri,
                            vocabUri = vUri,
                            customName = displayName.ifBlank { null },
                            pooling = pooling,
                        )
                        isImporting = false
                        res.onSuccess { onImported(it) }
                            .onFailure { err ->
                                Toast.makeText(context, "导入失败：${err.message}", Toast.LENGTH_LONG).show()
                            }
                    }
                },
            ) {
                Text("导入并验证")
            }
        },
        dismissButton = {
            TextButton(enabled = !isImporting, onClick = onDismiss) {
                Text("取消")
            }
        },
    )
}
