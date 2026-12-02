package me.rerere.rikkahub.ui.pages.backup.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.data.sync.UpstreamBackupCompat

private data class PreviewRow(
    val label: String,
    val value: String,
    val stacked: Boolean = false,
)

/**
 * 方案 B3：导出「上游 RikkaHub 可直接导入的备份包」前的结构化预览弹窗。
 * - 短统计项使用左右对齐排布并留足间距；
 * - 长列表/长说明项自动采用上下结构，避免左侧标题被挤成单字竖排或文字重叠。
 */
@Composable
fun UpstreamExportPreviewDialog(
    preview: UpstreamBackupCompat.UpstreamExportPreview,
    onDismiss: () -> Unit,
    onConfirmExport: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "导出上游 RikkaHub 兼容备份包",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "目标结构：RikkaHub v3.3.1（DB v${preview.targetSchemaVersion}，包名路径重写为 ${UpstreamBackupCompat.UPSTREAM_PACKAGE_NAME}）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                PreviewSectionCard(
                    title = "将完整保留并导出",
                    rows = listOf(
                        PreviewRow("会话数量", "${preview.conversationCount} 个"),
                        PreviewRow("消息节点", "${preview.messageNodeCount} 条"),
                        PreviewRow("助手配置", "${preview.assistantCount} 个"),
                        PreviewRow("标准附件文件", "${preview.attachmentCount} 个"),
                    ),
                )

                PreviewSectionCard(
                    title = "将自动剥离的酒馆专属项（不影响本机数据）",
                    rows = listOf(
                        PreviewRow(
                            label = "酒馆扩展数据表（${preview.strippedStTables.size} 张）",
                            value = preview.strippedStTables.joinToString("、").ifEmpty { "无" },
                            stacked = true,
                        ),
                        PreviewRow(
                            label = "酒馆扩展列",
                            value = preview.strippedStColumns.joinToString("、").ifEmpty { "无" },
                            stacked = true,
                        ),
                        PreviewRow("酒馆专属工具", "${preview.strippedStToolsCount} 项"),
                        PreviewRow("酒馆专属消息注解", "${preview.strippedStAnnotationsCount} 处"),
                    ),
                )

                PreviewSectionCard(
                    title = "将自动兼容降级",
                    rows = listOf(
                        PreviewRow("ST 注入位置降级", "${preview.downgradedInjectionsCount} 项"),
                        PreviewRow("正则 scanDepth 空值兜底（→ 4）", "${preview.fixedScanDepthCount} 项"),
                        PreviewRow(
                            label = "第三方插件与脚本",
                            value = "不写入上游包（原生全量备份仍完整保留）",
                            stacked = true,
                        ),
                    ),
                )
            }
        },
        confirmButton = {
            Button(onClick = onConfirmExport) {
                Text("确认导出兼容包")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        },
    )
}

@Composable
private fun PreviewSectionCard(
    title: String,
    rows: List<PreviewRow>,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Medium,
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            rows.forEach { row ->
                val useStacked = row.stacked || row.value.length > 14
                if (useStacked) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = row.label,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = FontWeight.Medium,
                        )
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = 0.7f),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = row.value,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                            )
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = row.label,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(
                            text = row.value,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            textAlign = TextAlign.End,
                        )
                    }
                }
            }
        }
    }
}
