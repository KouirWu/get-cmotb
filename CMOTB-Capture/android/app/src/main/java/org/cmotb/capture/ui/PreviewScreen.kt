package org.cmotb.capture.ui

import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import org.cmotb.capture.core.Fmt
import org.cmotb.capture.modality.Modality
import org.cmotb.capture.settings.AppSettings
import org.cmotb.capture.streaming.CaptureEngine
import org.cmotb.capture.streaming.CaptureUiState
import org.cmotb.capture.streaming.ConnectionPhase

private val GoodGreen = Color(0xFF7EE08A)
private val WarnAmber = Color(0xFFFFC857)
private val BadRed = Color(0xFFFF7B72)
private val RecRed = Color(0xFFFF4D4F)

/** Which of the three preview layouts to use for the available content area (dp). */
internal enum class PreviewLayoutMode { PORTRAIT, LANDSCAPE, LANDSCAPE_SHORT }

/**
 * Pure layout decision, unit-tested so the phone-rotation regression stays covered:
 * - realme RMX3560 portrait: 360 x ~700dp -> PORTRAIT (single scroll column);
 * - realme RMX3560 landscape (`user-rotation lock 1`): 804 x ~236dp -> LANDSCAPE_SHORT
 *   (left column = status strip + video only; modality strip moves to the right scroll column);
 * - MuMu 1280x720 @240dpi: 853 x ~376dp -> LANDSCAPE (unchanged tall-landscape layout).
 */
internal fun previewLayoutMode(widthDp: Float, heightDp: Float): PreviewLayoutMode {
    val landscape = widthDp > heightDp && widthDp > 640f
    return when {
        !landscape -> PreviewLayoutMode.PORTRAIT
        heightDp < 340f -> PreviewLayoutMode.LANDSCAPE_SHORT
        else -> PreviewLayoutMode.LANDSCAPE
    }
}

/** AndroidView + SurfaceView preview. Frames are fed by PreviewDecoder only; recording never waits on it. */
@Composable
fun PreviewSurface(engine: CaptureEngine, modifier: Modifier = Modifier) {
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            SurfaceView(ctx).apply {
                holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) {
                        engine.setPreviewSurface(holder.surface)
                    }

                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

                    override fun surfaceDestroyed(holder: SurfaceHolder) {
                        engine.setPreviewSurface(null)
                    }
                })
            }
        },
    )
}

@Composable
fun PreviewScreen(
    state: CaptureUiState,
    engine: CaptureEngine,
    settings: AppSettings,
    onOpenAuto: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onOpenDiscovery: () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val mode = previewLayoutMode(maxWidth.value, maxHeight.value)
        val landscape = mode != PreviewLayoutMode.PORTRAIT
        // Short landscape (phone rotated: realme RMX3560 leaves ~236dp after system bars + tabs) can
        // not fit top strip + preview + modality strip stacked in the left column. In that case the
        // left column keeps only the adaptive status strip and the video; the modality strip moves
        // to the top of the right scroll column so the preview always gets real height.
        // MuMu 1280x720 (density 240 -> ~376dp of content height) stays on the "tall landscape"
        // path, i.e. its layout is unchanged.
        val shortLandscape = mode == PreviewLayoutMode.LANDSCAPE_SHORT
        if (landscape) {
            Row(
                Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(Modifier.weight(1.35f).fillMaxHeight()) {
                    TopStatusStrip(state, settings, dense = shortLandscape)
                    Spacer(Modifier.height(6.dp))
                    Box(Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Color.Black)) {
                        PreviewVideoLayer(state, engine)
                    }
                    if (!shortLandscape) {
                        Spacer(Modifier.height(6.dp))
                        ModalityStrip(state, engine, compact = true)
                    }
                }
                Column(
                    Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (shortLandscape) {
                        // Buttons first so the operator can act without scrolling; the modality
                        // strip itself carries the "control unavailable" warning headline.
                        // `tight = true` trims two lines of helper copy so RGB/NIR/AUTO *and* the
                        // start/stop recording button both fit the first screen of a ~236dp-tall
                        // rotated phone (realme RMX3560). Verified by uiautomator: "开始录像" visible.
                        ModalityStrip(state, engine, compact = true, tight = true)
                        RecordingControls(state, engine, tight = true)
                        Warnings(state, compact = true)
                    } else {
                        Warnings(state)
                        RecordingControls(state, engine)
                    }
                    LastResultCard(state)
                    SequenceAndCounters(state)
                    ConnectionControls(state, engine, onOpenDiagnostics, onOpenDiscovery, onOpenAuto, onOpenSettings)
                }
            }
        } else {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TopStatusStrip(state, settings, dense = false)
                Warnings(state, compact = false)
                Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(10.dp)).background(Color.Black)) {
                    PreviewVideoLayer(state, engine)
                }
                ModalityStrip(state, engine, compact = false)
                RecordingControls(state, engine)
                LastResultCard(state)
                SequenceAndCounters(state)
                ConnectionControls(state, engine, onOpenDiagnostics, onOpenDiscovery, onOpenAuto, onOpenSettings)
            }
        }
    }
}

/**
 * Adaptive status strip. On phone widths (both 360dp portrait and the ~420dp left column of the
 * rotated phone) a single row of 7 weighted cells ellipsized every value to "1…" / "未…" / "EZVI…".
 * We therefore lay the metrics out on two rows and let long values (camera model, ethernet
 * interface+IPv4, bitrate) wrap onto a second line instead of truncating. In the short-landscape
 * "dense" variant the explanatory footnote is dropped so the video keeps as much height as possible.
 */
@Composable
private fun TopStatusStrip(state: CaptureUiState, settings: AppSettings, dense: Boolean = false) {
    val eth = state.ethernet
    val ethText = when {
        state.testTransportActive -> "TEST ONLY（默认网络）"
        eth.ethernetAvailable -> buildString {
            append(eth.interfaceName ?: "eth")
            append(" ")
            append(eth.ipv4 ?: "?")
            append("/")
            append(eth.prefixLength ?: "?")
        }
        else -> "未连接"
    }
    val ethColor = when {
        state.testTransportActive -> WarnAmber
        eth.ethernetAvailable -> GoodGreen
        else -> BadRed
    }
    val res = if (state.effectiveWidth != null && state.effectiveHeight != null) {
        "${state.effectiveWidth}x${state.effectiveHeight}"
    } else "未获取"
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = if (dense) 1.dp else 3.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                StatCell("摄像机型号", settings.cameraModel.ifBlank { "未填写" }, Modifier.weight(1.7f), compact = true)
                StatCell("IP", settings.cameraIp, Modifier.weight(1.1f), compact = true)
                StatCell(
                    "分辨率", res, Modifier.weight(0.9f), compact = true,
                    accent = if (state.effectiveWidth != null) GoodGreen else WarnAmber,
                )
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                StatCell("以太网", ethText, Modifier.weight(1.6f), accent = ethColor, compact = true)
                StatCell("接收 FPS", Fmt.oneDecimal(state.stream.receivedFps), Modifier.weight(0.9f), compact = true)
                StatCell("码率", "${Fmt.oneDecimal(state.stream.bitrateKbps)} kbps", Modifier.weight(0.95f), compact = true)
                StatCell(
                    "剩余存储",
                    if (state.storage.freeBytes >= 0) Fmt.bytes(state.storage.freeBytes) else "…",
                    Modifier.weight(0.95f),
                    accent = if (state.storage.freeBytes in 0..(300L * 1024 * 1024)) WarnAmber else Color.Unspecified,
                    compact = true,
                )
            }
        }
        if (!dense) {
            Text(
                text = "接收 FPS / 码率为手机端 2 秒滚动窗口实测值（收到的完整 access unit，非相机标注）；型号/固件等由操作者填写。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 8.dp, end = 8.dp, bottom = 4.dp),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun Warnings(state: CaptureUiState, compact: Boolean = false) {
    val cap = state.modality.capability
    WarningBanner(
        title = "⚠ 程序化模态控制未验证/不可用（当前设备）",
        body = buildString {
            if (compact) {
                append("当前设备没有已验证的程序化 IR-CUT 控制通道（仅萤石工作室 GUI 可切换）。")
            } else {
                append(cap.reason.ifBlank { "当前相机没有已验证的程序化 IR-CUT 通道。" })
                append(" ")
            }
            append("点击 RGB/NIR/AUTO 只会记录“未发送”的切换请求（NOT_SENT_UNSUPPORTED），不会改变实际模态，也不会中断录像。")
        },
    )
    if (state.testTransportActive) {
        Spacer(Modifier.height(6.dp))
        WarningBanner(
            title = "TEST ONLY 联调通道已启用（仅 debug 构建）",
            body = "当前未检测到以太网，正在使用系统默认网络连接 mock RTSP。正式采集必须绑定 TRANSPORT_ETHERNET；此模式下的序列会在 metadata 中标记 TEST_ONLY_DEFAULT_NETWORK。",
            color = Color(0xFF64B5F6),
        )
    }
    val p = state.preview
    if (p.unrecoverableErrors > 0 || (!p.decoderAvailable && p.lastError != null)) {
        Spacer(Modifier.height(6.dp))
        ErrorBanner(
            "预览解码不可用：${p.lastError ?: "解码器初始化失败"}。录像（MediaMuxer 直通，不重编码）不受影响，仍可继续；请查看诊断日志。",
        )
    } else if (p.lastError != null) {
        Spacer(Modifier.height(6.dp))
        Text(
            "预览解码告警：${p.lastError}（已自动重建解码器；录像不依赖预览）",
            style = MaterialTheme.typography.labelSmall,
            color = WarnAmber,
        )
    }
}

@Composable
private fun PreviewVideoLayer(state: CaptureUiState, engine: CaptureEngine) {
    Box(Modifier.fillMaxSize()) {
        PreviewSurface(engine, Modifier.fillMaxSize())
        val rec = state.recording
        if (rec.active) {
            Row(
                Modifier.align(Alignment.TopStart).padding(8.dp)
                    .clip(RoundedCornerShape(6.dp)).background(Color(0xCC000000)).padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.width(10.dp).height(10.dp).clip(RoundedCornerShape(5.dp)).background(RecRed))
                Spacer(Modifier.width(6.dp))
                Text(
                    text = if (rec.waitingForIdr) "WAIT IDR ${rec.sequenceId ?: ""}" else "REC ${Fmt.clock(rec.elapsedS)} · ${rec.sequenceId ?: ""}",
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
        if (state.connection.phase != ConnectionPhase.CONNECTED) {
            val color = if (state.connection.phase == ConnectionPhase.FAILED) BadRed else Color(0xFFB0BEC5)
            Text(
                text = state.connection.error ?: state.connection.statusMessage,
                color = color,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
                modifier = Modifier.align(Alignment.Center).padding(horizontal = 28.dp),
            )
        } else if (!state.preview.surfaceAttached) {
            Text(
                "预览画面未附着（录像不受影响）",
                color = Color(0xFFB0BEC5),
                fontSize = 12.sp,
                modifier = Modifier.align(Alignment.BottomCenter).padding(8.dp),
            )
        }
        val p = state.preview
        if (state.connection.phase == ConnectionPhase.CONNECTED && p.decoderConfigured && p.renderedFrames == 0L && p.decodeErrors == 0) {
            Text(
                "等待可解码的 IDR 关键帧…",
                color = Color(0xFFB0BEC5),
                fontSize = 12.sp,
                modifier = Modifier.align(Alignment.Center),
            )
        }
    }
}

@Composable
private fun ModalityStrip(state: CaptureUiState, engine: CaptureEngine, compact: Boolean, tight: Boolean = false) {
    val m = state.modality
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 10.dp, vertical = if (tight) 4.dp else if (compact) 6.dp else 8.dp),
        verticalArrangement = Arrangement.spacedBy(if (tight) 2.dp else 4.dp),
    ) {
        if (compact && !m.available) {
            // Short landscape: this strip is the first card of the right column, so it carries the
            // prominent "control unavailable" headline itself (the detailed banner scrolls below).
            Text(
                "⚠ 程序化模态控制未验证/不可用（当前设备）",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                color = WarnAmber,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("模态请求（人工按钮）", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.weight(1f))
                Text("实际确认模态：未确认", style = MaterialTheme.typography.labelMedium, color = WarnAmber, fontWeight = FontWeight.Bold)
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("模态请求（人工按钮）", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.weight(1f))
                Text("实际确认模态：未确认", style = MaterialTheme.typography.labelMedium, color = WarnAmber, fontWeight = FontWeight.Bold)
            }
        }
        Text(
            if (compact) {
                "请求模态：${m.lastRequested?.label ?: "—"} · 未验证请求事件 ${m.eventCount} 次 · 已验证切换 ${m.verifiedSwitchCount} 次"
            } else {
                "请求模态：${m.lastRequested?.label ?: "—（尚未请求）"} · 未验证请求事件 ${m.eventCount} 次 · 已验证切换 ${m.verifiedSwitchCount} 次（仅 verified 计数）"
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Modality.entries.forEach { modality ->
                val selected = m.lastRequested == modality
                SelectChip(
                    text = modality.label,
                    selected = selected,
                    onClick = { engine.onModalityButton(modality) },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                )
            }
        }
        // The hint now lives on its own line (it used to share the chip row in portrait and squeezed
        // RGB/AUTO into two-line labels); chips are single-line and always tappable.
        Text(
            when {
                tight -> "仅记录未发送请求；不改变实际模态，录像继续。"
                compact -> "RGB / NIR / AUTO 仅记录未发送请求，不改变实际模态，录像继续。"
                else -> "RGB / NIR / AUTO 仅记录未发送的请求；命令不会下发，实际模态保持“未确认”，录像继续。"
            },
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun RecordingControls(state: CaptureUiState, engine: CaptureEngine, tight: Boolean = false) {
    val rec = state.recording
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (tight) "录像（直通原始码流，不重编码）" else "录像（MediaMuxer 直通原始压缩码流，不重编码）",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.weight(1f),
            )
            if (rec.active) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.width(8.dp).height(8.dp).clip(RoundedCornerShape(4.dp)).background(RecRed))
                    Spacer(Modifier.width(4.dp))
                    Text(
                        if (rec.waitingForIdr) "等待 IDR ${Fmt.oneDecimal(rec.elapsedS)}s" else "REC ${Fmt.clock(rec.elapsedS)}",
                        color = RecRed,
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (rec.active) {
                ActionButton(
                    text = "停止并保存",
                    onClick = { engine.stopRecording() },
                    modifier = Modifier.weight(1f),
                    containerColor = Color(0xFFD32F2F),
                    contentColor = Color.White,
                )
            } else {
                ActionButton(
                    text = "开始录像",
                    onClick = { engine.startRecording() },
                    modifier = Modifier.weight(1f),
                    enabled = state.connection.phase == ConnectionPhase.CONNECTED && state.connection.codec != null,
                    containerColor = Color(0xFFB71C1C),
                    contentColor = Color.White,
                )
            }
        }
        Text(
            text = rec.hint ?: if (state.connection.phase == ConnectionPhase.CONNECTED) {
                "将等待下一个 IDR 关键帧开始写入（最长 15 秒，超时按无帧/不完整保存）。"
            } else {
                "需先连接 RTSP 并收到 H.264/H.265 码流后才能开始录像。"
            },
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun LastResultCard(state: CaptureUiState) {
    val r = state.recording.lastResult ?: return
    val color = when (r.integrity) {
        "complete" -> GoodGreen
        "incomplete" -> BadRed
        else -> WarnAmber
    }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("上次保存结果", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = color)
            Spacer(Modifier.weight(1f))
            StateBadge("${r.integrity} / ${r.dataQualityStatus}", color)
        }
        Text(
            "${r.sequenceId} · ${r.totalFrames} 帧 · ${Fmt.oneDecimal(r.durationS)}s · ${r.message}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        if (r.notes.isNotEmpty()) {
            Text(
                r.notes.joinToString("；").take(360),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SequenceAndCounters(state: CaptureUiState) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        InfoRow("序列编号", if (state.recording.active) "${state.recording.sequenceId ?: "…"}（当前）" else "下一序列 ${state.nextSequenceId}")
        InfoRow("已发生切换次数", "已验证切换 ${state.modality.verifiedSwitchCount} 次；未验证请求事件 ${state.modality.eventCount} 次（不计入 verified_switch_count）")
        InfoRow("保存目录", state.storage.datasetPath, mono = true)
        InfoRow("已写帧数", "${state.recording.framesWritten} 帧（当前/最近会话）")
    }
}

@Composable
private fun ConnectionControls(
    state: CaptureUiState,
    engine: CaptureEngine,
    onOpenDiagnostics: () -> Unit,
    onOpenDiscovery: () -> Unit,
    onOpenAuto: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val phase = state.connection.phase
    val busy = phase == ConnectionPhase.CONNECTING || phase == ConnectionPhase.DISCONNECTING
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (phase == ConnectionPhase.CONNECTED || phase == ConnectionPhase.CONNECTING) {
                ActionButton(
                    text = if (phase == ConnectionPhase.CONNECTING) "连接中…" else "断开",
                    onClick = { engine.disconnect() },
                    modifier = Modifier.weight(1f),
                    enabled = phase == ConnectionPhase.CONNECTED,
                )
            } else {
                ActionButton(
                    text = if (phase == ConnectionPhase.FAILED) "重新连接" else "连接相机",
                    onClick = { engine.connect() },
                    modifier = Modifier.weight(1f),
                    enabled = !busy && !state.recording.active,
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                )
            }
            ActionButton("自动切换", onClick = onOpenAuto, modifier = Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ActionButton("诊断", onClick = onOpenDiagnostics, modifier = Modifier.weight(1f))
            ActionButton("自动发现", onClick = onOpenDiscovery, modifier = Modifier.weight(1f))
            ActionButton("设置", onClick = onOpenSettings, modifier = Modifier.weight(1f))
        }
        state.connection.error?.takeIf { phase == ConnectionPhase.FAILED }?.let { ErrorBanner("连接失败：$it") }
        if (phase == ConnectionPhase.CONNECTED) {
            Text(
                text = "已连接 ${state.connection.endpoint ?: ""} · ${state.connection.codec?.label ?: "?"} · 传输 ${state.connection.transportLabel ?: "?"} · 鉴权 ${state.connection.authScheme ?: "none"} · 保活 OK/Fail ${state.connection.keepAliveOk}/${state.connection.keepAliveFailures}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Text(
                text = "状态：${state.connection.statusMessage} · ${state.connection.endpoint ?: "未连接"}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
