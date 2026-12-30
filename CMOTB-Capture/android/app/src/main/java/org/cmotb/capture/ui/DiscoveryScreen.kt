package org.cmotb.capture.ui

import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.cmotb.capture.AppContainer
import org.cmotb.capture.connection.DeviceDiscovery
import org.cmotb.capture.connection.DiscoveryReport
import org.cmotb.capture.connection.DiscoveredDevice
import org.cmotb.capture.streaming.CaptureUiState

/**
 * Real device discovery: /24 TCP 554 probing (connect + RTSP OPTIONS) plus best-effort SADP and
 * ONVIF WS-Discovery UDP probes. Only responses actually received are shown; no device is invented.
 */
@Composable
fun DiscoveryScreen(container: AppContainer, state: CaptureUiState, onApply: (String) -> Unit, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    var scanTcp by remember { mutableStateOf(true) }
    var scanSadp by remember { mutableStateOf(true) }
    var scanWs by remember { mutableStateOf(true) }
    var running by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf("") }
    var report by remember { mutableStateOf<DiscoveryReport?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val eth = state.ethernet
    val settings by container.settingsRepo.state.collectAsState()

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("自动发现", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            ActionButton("返回", onClick = onBack)
        }
        SectionCard("探测前提（真实绑定）") {
            Text(
                "以太网：${if (eth.ethernetAvailable) "已连接 ${eth.interfaceName ?: ""} ${eth.ipv4Cidr ?: ""}" else "未检测到 TRANSPORT_ETHERNET"}",
                style = MaterialTheme.typography.bodySmall,
                color = if (eth.ethernetAvailable) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
            )
            Text(
                "当前连接：${state.connection.endpoint ?: "未连接"} · 设置中的目标：${settings.cameraIp}:${settings.rtspPort}${settings.streamField}",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "探测 socket 与实际录像使用同一 TransportSelector：正式构建只允许绑定 TRANSPORT_ETHERNET（169.254.x.x 直连相机场景不会回退 WiFi/移动数据）。Debug 联调模式下若已开启“无以太网时允许使用当前网络（TEST ONLY）”，则使用默认网络。",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!eth.ethernetAvailable) {
                Text(
                    "当前没有以太网。扫描 /24 需要本机 IPv4 前缀；无 IPv4 时只能尝试 SADP / WS-Discovery 组播探测（可能无响应）。",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.tertiary,
                )
            }
        }
        SectionCard("扫描选项") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SelectChip("TCP 554 精确探测（/24）", scanTcp, { scanTcp = !scanTcp }, enabled = !running, modifier = Modifier.weight(1f))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                SelectChip("SADP（UDP 37020）", scanSadp, { scanSadp = !scanSadp }, enabled = !running, modifier = Modifier.weight(1f))
                Spacer(Modifier.width(6.dp))
                SelectChip("WS-Discovery（UDP 3702）", scanWs, { scanWs = !scanWs }, enabled = !running, modifier = Modifier.weight(1f))
            }
            Text(
                "TCP 探测：对网段内 254 个地址逐个真实 TCP 连接并发送 RTSP OPTIONS，仅列出真正连通的地址并标注是否 RTSP 响应。SADP / WS-Discovery 为尽力而为的 UDP 探测，未针对参考相机验证，未响应不代表设备不支持。",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionButton(
                    text = if (running) "探测中…" else "开始真实探测",
                    onClick = {
                        if (running) return@ActionButton
                        running = true
                        error = null
                        report = null
                        progress = "准备探测…"
                        scope.launch {
                            val result = runCatching {
                                withContext(Dispatchers.IO) {
                                    DeviceDiscovery.discover(
                                        ethernet = container.ethernet.state.value,
                                        defaultNetwork = container.ethernet.currentDefault(),
                                        log = container.log,
                                        scanTcp = scanTcp,
                                        scanSadp = scanSadp,
                                        scanWs = scanWs,
                                        port = container.settingsRepo.state.value.rtspPort,
                                        onProgress = { msg -> mainHandler.post { progress = msg } },
                                    )
                                }
                            }
                            result.onSuccess { report = it; progress = "" }
                            result.onFailure { error = it.message ?: it.javaClass.simpleName; progress = "" }
                            running = false
                        }
                    },
                    enabled = !running && (scanTcp || scanSadp || scanWs),
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.weight(1f),
                )
            }
            if (progress.isNotEmpty()) Text(progress, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            error?.let { ErrorBanner("发现失败：$it") }
        }
        report?.let { r ->
            SectionCard("探测结果（${r.elapsedMs} ms）") {
                Text(
                    "网段：${r.prefix ?: "未知"} · TCP 探测主机数：${r.hostsProbed} · 命中：${r.allDevices.size}",
                    style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold,
                )
                if (r.allDevices.isEmpty()) {
                    Text("未发现设备（探测真实执行，未收到任何响应）。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                r.allDevices.forEach { d -> DeviceCard(d, r, onApply) }
                r.notes.forEach { note ->
                    Text("· $note", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(
                    "提示：命中只代表该地址在当时有响应；将 host 填入设置后请回到预览页点“连接”，以 RTSP 实际握手结果为准。WS-Discovery 返回的是 ONVIF 端口，通常不是 RTSP 端口。",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun DeviceCard(d: DiscoveredDevice, report: DiscoveryReport, onApply: (String) -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${d.host}:${d.port}", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            StateBadge(d.method, if (d.rtspConfirmed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.tertiary)
        }
        Text("${d.label} · ${d.detail}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        ActionButton("用此 IP 填入设置", onClick = { onApply(d.host) })
    }
}
