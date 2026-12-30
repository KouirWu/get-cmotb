package org.cmotb.capture.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.cmotb.capture.AppContainer
import org.cmotb.capture.BuildConfig
import org.cmotb.capture.camera.ModalityCapability
import org.cmotb.capture.connection.TestTransportPolicy
import org.cmotb.capture.core.IsoTime
import org.cmotb.capture.diagnostics.ProbeResult
import org.cmotb.capture.diagnostics.RtspProbe
import org.cmotb.capture.streaming.CaptureUiState
import org.cmotb.capture.streaming.ConnectionPhase

/**
 * Read-only diagnostics: real Ethernet/transport facts, real current RTSP session state, the
 * controller capability (UNAVAILABLE on this camera), app version, a read-only RTSP probe
 * (OPTIONS + DESCRIBE only) and the recent redacted log.
 */
@Composable
fun DiagnosticsScreen(container: AppContainer, state: CaptureUiState, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val eth = state.ethernet
    val settings by container.settingsRepo.state.collectAsState()
    val recent by container.log.recent.collectAsState()
    var probing by remember { mutableStateOf(false) }
    var probe by remember { mutableStateOf<ProbeResult?>(null) }
    var probeError by remember { mutableStateOf<String?>(null) }
    val capability = state.modality.capability

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("诊断", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            ActionButton("返回", onClick = onBack)
        }

        SectionCard("应用信息") {
            InfoRow("versionName", BuildConfig.VERSION_NAME)
            InfoRow("versionCode", BuildConfig.VERSION_CODE.toString())
            InfoRow("applicationId", BuildConfig.APPLICATION_ID)
            InfoRow("buildType", if (BuildConfig.DEBUG) "debug" else "release")
            InfoRow("BuildConfig.ALLOW_TEST_TRANSPORT", BuildConfig.ALLOW_TEST_TRANSPORT.toString())
            InfoRow("联调测试通道（当前进程）", TestTransportPolicy.allowNonEthernet.toString())
            InfoRow("测试通道说明", "仅 debug 构建可开启；release 恒为 false，只允许绑定 TRANSPORT_ETHERNET")
            InfoRow("设备", "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} · Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})")
        }

        SectionCard("以太网 / 绑定信息") {
            InfoRow("TRANSPORT_ETHERNET", if (eth.ethernetAvailable) "已连接" else "未检测到", valueColor = if (eth.ethernetAvailable) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
            InfoRow("接口", eth.interfaceName ?: "—")
            InfoRow("IPv4", eth.ipv4Cidr ?: "—")
            InfoRow("全部 IPv4", eth.ipv4All.joinToString(", ").ifEmpty { "—" })
            InfoRow("网关", eth.gateway ?: "—")
            InfoRow("DNS", eth.dnsServers.joinToString(", ").ifEmpty { "—" })
            InfoRow("链路 up", eth.linkUp.toString())
            InfoRow("默认网络传输", eth.defaultTransport + (if (eth.defaultIsEthernet) "（以太网）" else ""))
            InfoRow("默认接口", eth.defaultInterfaceName ?: "—")
            InfoRow("Network 对象", if (eth.ethernetNetwork != null) "已获得（所有 RTSP socket 经 network.bindSocket 绑定）" else "无")
            InfoRow("权限", if (eth.permissionGranted) "ACCESS_NETWORK_STATE 正常" else "缺少 ACCESS_NETWORK_STATE 或 ConnectivityManager 不可用")
            InfoRow("最近事件", eth.lastEvent.ifEmpty { "—" } + if (eth.lastEventAtMs > 0) " · ${IsoTime.utc(eth.lastEventAtMs)}" else "")
        }

        SectionCard("当前 RTSP 会话（真实状态）") {
            val c = state.connection
            InfoRow("阶段", c.phase.name + " · " + c.statusMessage, valueColor = when (c.phase) {
                ConnectionPhase.CONNECTED -> MaterialTheme.colorScheme.primary
                ConnectionPhase.FAILED -> MaterialTheme.colorScheme.error
                else -> MaterialTheme.colorScheme.onSurface
            })
            InfoRow("错误 / 失败原因", c.error ?: "—", valueColor = if (c.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
            InfoRow("端点", c.endpoint ?: "—")
            InfoRow("传输 / 绑定", c.transportLabel ?: "—")
            InfoRow("TEST ONLY 回退", c.isTestTransport.toString(), valueColor = if (c.isTestTransport) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurface)
            InfoRow("认证方式", c.authScheme ?: "—")
            InfoRow("Server", c.serverHeader ?: "—")
            InfoRow("编码", c.codec?.label ?: "—")
            InfoRow("SDP 分辨率", if (c.sdpWidth != null && c.sdpHeight != null) "${c.sdpWidth}x${c.sdpHeight}" else "—")
            InfoRow("传输头", c.transportHeader ?: "—")
            InfoRow("GET_PARAMETER 保活", "成功 ${c.keepAliveOk} / 失败 ${c.keepAliveFailures}")
            InfoRow("断开原因", c.lastDisconnectReason ?: "—")
            InfoRow("连接时间", c.connectedAtMs?.let { IsoTime.utc(it) } ?: "—")
            InfoRow("接收 FPS / 码率", "${org.cmotb.capture.core.Fmt.twoDecimal(state.stream.receivedFps)} fps · ${org.cmotb.capture.core.Fmt.oneDecimal(state.stream.bitrateKbps)} kbps")
            InfoRow("RTP 包 / 丢包", "${state.stream.rtpPackets} / ${state.stream.rtpLostPackets}")
            InfoRow("不完整 AU（已丢弃）", state.stream.droppedIncomplete.toString())
        }

        SectionCard("摄像机控制通道能力（关键诚实性）") {
            InfoRow("CameraController", container.controller.id + " · " + container.controller.displayName)
            InfoRow(
                "capability",
                capability.capability.name,
                valueColor = if (capability.capability == ModalityCapability.UNAVAILABLE) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            )
            InfoRow("mechanism", capability.mechanism)
            InfoRow("verified", capability.verified.toString())
            InfoRow("connected", capability.connected.toString())
            InfoRow("原因", capability.reason)
            InfoRow("已验证切换次数", state.modality.verifiedSwitchCount.toString())
            InfoRow("未验证请求事件数", state.modality.eventCount.toString())
            InfoRow("实际确认模态", "未确认（null；不会伪造为 RGB/NIR）")
            Text(
                "本机固件未发现任何已验证的程序化 IR-CUT 通道（仅萤石工作室 GUI 可切换日夜）。RGB/NIR/AUTO 按钮只记录 unverified 的 switch event：command_timestamp=null、response_status=NOT_SENT_UNSUPPORTED，不发送命令、不改变实际模态、不中断录像。",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionCard("只读 RTSP 握手探测（OPTIONS + DESCRIBE）") {
            Text(
                "使用当前设置的 IP/端口/流路径/用户名/密码，经同一 TransportSelector 真实建立 TCP 连接并完成 digest/basic 认证；只发 OPTIONS 与 DESCRIBE，不 SETUP、不 PLAY、不影响正在进行的录像会话。",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "探测目标：${settings.cameraIp}:${settings.rtspPort}${settings.streamField} · 用户 ${settings.username.ifBlank { "（空）" }} · 密码 ${if (settings.password.isNotEmpty()) "已保存（不回显）" else "（空）"}",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ActionButton(
                text = if (probing) "探测中…" else "运行只读握手探测",
                onClick = {
                    if (probing) return@ActionButton
                    probing = true
                    probeError = null
                    probe = null
                    scope.launch {
                        val res = runCatching {
                            withContext(Dispatchers.IO) {
                                RtspProbe.probe(settings, container.ethernet, container.log, container.clock)
                            }
                        }
                        res.onSuccess { probe = it }
                        res.onFailure { probeError = it.message ?: it.javaClass.simpleName }
                        probing = false
                    }
                },
                enabled = !probing,
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.fillMaxWidth(),
            )
            probeError?.let { ErrorBanner("探测异常：$it") }
            probe?.let { p ->
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    StateBadge(if (p.ok) "探测成功" else "探测失败", if (p.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
                    Text(p.summary, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold)
                    if (p.detail.isNotBlank()) Text(p.detail, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    InfoRow("端点", p.endpoint ?: "—")
                    InfoRow("传输", p.transportLabel ?: "—" + if (p.isTestTransport) "（TEST ONLY）" else "")
                    InfoRow("认证方式", p.authScheme ?: "—")
                    InfoRow("编码", p.codec ?: "—")
                    InfoRow("分辨率", p.resolution ?: "—")
                    InfoRow("OPTIONS 状态", p.optionsStatus?.toString() ?: "—")
                    InfoRow("DESCRIBE 状态", p.describeStatus?.toString() ?: "—")
                    InfoRow("耗时", "${p.elapsedMs} ms")
                    p.steps.forEach { step -> Text("· $step", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, fontFamily = FontFamily.Monospace) }
                }
            }
        }

        if (container.recoveryMessages.isNotEmpty()) {
            SectionCard("启动恢复（上一次异常中断）") {
                container.recoveryMessages.forEach { msg ->
                    Text("· $msg", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.tertiary)
                }
            }
        }

        SectionCard("最近日志（已脱敏，最多 60 条）") {
            val lines = recent.takeLast(60)
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.surface)
                    .padding(6.dp),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                if (lines.isEmpty()) Text("暂无日志", style = MaterialTheme.typography.labelSmall)
                lines.forEach { e ->
                    Text(
                        e.line,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = when (e.level) {
                            "ERROR" -> MaterialTheme.colorScheme.error
                            "WARN" -> MaterialTheme.colorScheme.tertiary
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
            Text("日志位于内存环形缓冲（4000 条）与每序列 capture.log；密码、Authorization、带 userinfo 的 URL 在写入前已被 Redactor 清除。", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.height(12.dp))
    }
}
