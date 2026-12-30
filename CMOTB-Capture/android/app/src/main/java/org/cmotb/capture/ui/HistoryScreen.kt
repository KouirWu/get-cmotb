package org.cmotb.capture.ui

import android.net.Uri
import android.widget.VideoView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.cmotb.capture.AppContainer
import org.cmotb.capture.core.Fmt
import org.cmotb.capture.dataset.SequenceSummary
import org.cmotb.capture.streaming.CaptureUiState
import java.io.File

private fun qualityColor(status: String?): Color = when (status) {
    "ok" -> Color(0xFF7EE08A)
    "needs_check" -> Color(0xFFFFC857)
    else -> Color(0xFFFF7B72)
}

@Composable
private fun VideoPlayer(path: String, modifier: Modifier = Modifier) {
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            VideoView(ctx).apply {
                tag = path
                setVideoPath(path)
                setOnPreparedListener { mp ->
                    mp.isLooping = true
                    start()
                }
                setOnErrorListener { _, _, _ -> true }
            }
        },
        update = { view ->
            if (view.tag != path) {
                view.tag = path
                view.setVideoPath(path)
                view.setOnPreparedListener { mp ->
                    mp.isLooping = true
                    view.start()
                }
            }
        },
    )
}

/**
 * Local dataset history: scans sequence directories, plays video.mp4, edits annotations (metadata +
 * dataset_index.csv), confirms deletes, and exports one or many complete sequence directories as a
 * zip via SAF CreateDocument (directory hierarchy is preserved inside the archive).
 */
@Composable
fun HistoryScreen(container: AppContainer, state: CaptureUiState) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var sequences by remember { mutableStateOf<List<SequenceSummary>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf<String?>(null) }
    var playing by remember { mutableStateOf<SequenceSummary?>(null) }
    var checked by remember { mutableStateOf(setOf<String>()) }
    var editing by remember { mutableStateOf<SequenceSummary?>(null) }
    var pendingDelete by remember { mutableStateOf<SequenceSummary?>(null) }
    var exportIds by remember { mutableStateOf<List<String>>(emptyList()) }

    suspend fun reload() {
        loading = true
        sequences = withContext(Dispatchers.IO) { runCatching { container.store.scan() }.getOrDefault(emptyList()) }
        loading = false
        val existing = sequences.map { it.sequenceId }.toSet()
        checked = checked.intersect(existing)
        if (playing != null && playing?.sequenceId !in existing) playing = null
    }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri: Uri? ->
        if (uri != null && exportIds.isNotEmpty()) {
            val ids = exportIds
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            container.store.exportZip(ids, out)
                        } ?: error("无法打开 SAF 输出流")
                    }
                }
                message = if (result.isSuccess) "已导出 ${ids.size} 个序列到 SAF 目标（保留 CM_xxxxxx/ 目录层级）" else "导出失败：${result.exceptionOrNull()?.message}"
            }
        }
    }

    fun startExport(ids: List<String>) {
        if (ids.isEmpty()) {
            message = "没有可导出的序列"
            return
        }
        exportIds = ids
        runCatching { exportLauncher.launch("CMOTB-Capture_export_${ids.size}.zip") }
            .onFailure { message = "无法打开系统文件选择器：${it.message}" }
    }

    LaunchedEffect(Unit) { reload() }
    LaunchedEffect(state.recording.active) {
        if (!state.recording.active) runCatching { reload() }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("历史序列", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            ActionButton("刷新", onClick = { scope.launch { reload() } })
            Spacer(Modifier.width(6.dp))
            ActionButton(
                text = "导出所选 (${checked.size})",
                onClick = { startExport(checked.toList()) },
                enabled = checked.isNotEmpty(),
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            )
        }
        Text("保存目录：${state.storage.datasetPath}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        message?.let { Text(it, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall) }
        if (loading) Text("扫描中…", style = MaterialTheme.typography.labelSmall)
        val activeSeq = if (state.recording.active) state.recording.sequenceId else null
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth().padding(top = 4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            playing?.let { seq ->
                item("player") {
                    val video = seq.videoFile
                    SectionCard("本地播放 · ${seq.sequenceId}") {
                        if (video != null && video.isFile && video.length() > 0) {
                            Box(
                                Modifier.fillMaxWidth().height(210.dp).clip(RoundedCornerShape(8.dp)).background(Color.Black),
                            ) {
                                VideoPlayer(video.absolutePath, Modifier.fillMaxSize())
                            }
                            Text(
                                "播放：${video.absolutePath}（${Fmt.bytes(video.length())}）",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            ErrorBanner("该序列没有可播放的 video.mp4（可能是异常中断且未能恢复的序列）。")
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ActionButton("关闭播放", onClick = { playing = null }, modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
            if (sequences.isEmpty()) {
                item("empty") {
                    SectionCard("暂无序列") {
                        Text(
                            "还没有已保存的序列。请回预览页连接相机并开始录像；异常中断的序列也会在此显示并标记为 incomplete。",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            items(sequences, key = { it.sequenceId }) { seq ->
                val m = seq.metadata
                val isChecked = seq.sequenceId in checked
                val isActive = activeSeq == seq.sequenceId
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant).padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = isChecked, onCheckedChange = { on ->
                            checked = if (on) checked + seq.sequenceId else checked - seq.sequenceId
                        })
                        Text(seq.sequenceId, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        if (isActive) StateBadge("录像中", Color(0xFFFF4D4F))
                        StateBadge(
                            text = "${m?.recordingIntegrity ?: "missing"} / ${m?.dataQualityStatus ?: "missing"}",
                            color = qualityColor(m?.dataQualityStatus),
                        )
                    }
                    if (m == null) {
                        Text("metadata.json 缺失（异常目录，已标记或待恢复）", style = MaterialTheme.typography.bodySmall, color = Color(0xFFFF7B72))
                    } else {
                        Text(
                            "${m.capturedAtLocal ?: m.capturedAtUtc ?: "时间未知"} · ${m.cameraModel ?: "型号未知"} · ${m.resolution ?: "?"} · ${m.videoCodec ?: "?"}",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            "时长 ${Fmt.oneDecimal(m.durationS)}s · 实际平均 ${Fmt.twoDecimal(m.actualAverageFps)} fps · ${m.totalFrames} 帧 · 切换 ${m.switchCount} 次（verified ${m.verifiedSwitchCount}） · ${m.captureMethod ?: "MANUAL"}",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            "target_category=${m.targetCategory.ifBlank { "（空）" }} · scene_type=${m.sceneType.ifBlank { "（空）" }} · lighting=${m.lightingEnvironment.ifBlank { "（空）" }} · operator=${m.operatorId ?: "（空）"}",
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (m.notes.isNotEmpty()) {
                            Text(
                                "notes: " + m.notes.joinToString("；").take(300),
                                style = MaterialTheme.typography.labelSmall, color = qualityColor(m.dataQualityStatus),
                            )
                        }
                    }
                    Text(
                        "文件：${seq.dir.absolutePath}（${Fmt.bytes(seq.totalBytes)}）",
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 3.dp)) {
                        ActionButton(
                            text = if (playing?.sequenceId == seq.sequenceId) "停止播放" else "播放",
                            onClick = { playing = if (playing?.sequenceId == seq.sequenceId) null else seq },
                            enabled = seq.hasVideo,
                            modifier = Modifier.weight(1f),
                        )
                        ActionButton("编辑标注", onClick = { editing = seq }, enabled = m != null, modifier = Modifier.weight(1f))
                        ActionButton("导出", onClick = { startExport(listOf(seq.sequenceId)) }, modifier = Modifier.weight(0.7f))
                        ActionButton("删除", onClick = { pendingDelete = seq }, modifier = Modifier.weight(0.7f))
                    }
                }
            }
            item("footer") { Spacer(Modifier.height(10.dp)) }
        }
        if (sequences.isNotEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ActionButton(
                    text = if (checked.size == sequences.size) "取消全选" else "全选 (${sequences.size})",
                    onClick = { checked = if (checked.size == sequences.size) emptySet() else sequences.map { it.sequenceId }.toSet() },
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "导出为 zip（保留每序列目录层级；批量导出包含 dataset_index.csv）",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    // ---- edit annotation dialog ----
    editing?.let { seq ->
        val m = seq.metadata
        var category by remember(seq.sequenceId) { mutableStateOf(m?.targetCategory ?: "") }
        var scene by remember(seq.sequenceId) { mutableStateOf(m?.sceneType ?: "") }
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text("编辑标注 · ${seq.sequenceId}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    LabeledField("target_category", category, { category = it })
                    LabeledField("scene_type", scene, { scene = it })
                    Text(
                        "确认后将同时更新该序列的 metadata.json 与 dataset_index.csv（原子重写）；不会修改视频或 timestamps。",
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val target = seq.sequenceId
                    editing = null
                    scope.launch {
                        val res = withContext(Dispatchers.IO) {
                            runCatching { container.store.updateAnnotation(target, category.trim(), scene.trim()) }
                        }
                        message = if (res.isSuccess) "已更新 $target 的 target_category / scene_type（metadata + dataset_index.csv）" else "更新失败：${res.exceptionOrNull()?.message}"
                        reload()
                    }
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { editing = null }) { Text("取消") } },
        )
    }

    // ---- delete confirmation ----
    pendingDelete?.let { seq ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除序列 ${seq.sequenceId}？") },
            text = {
                Text(
                    "将永久删除整个序列目录（video.mp4、metadata.json、timestamps.csv、switch_events.json、quality_report.json、capture.log 等），并重建 dataset_index.csv。此操作不可恢复。\n\n${seq.dir.absolutePath}",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val target = seq.sequenceId
                    pendingDelete = null
                    scope.launch {
                        val ok = withContext(Dispatchers.IO) { runCatching { container.store.delete(target) }.getOrDefault(false) }
                        message = if (ok) "已删除 $target 并重建 dataset_index.csv" else "删除 $target 失败（目录可能不可写）"
                        if (playing?.sequenceId == target) playing = null
                        reload()
                    }
                }) { Text("确认删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("取消") } },
        )
    }
}
