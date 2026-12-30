package org.cmotb.capture.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.cmotb.capture.BuildConfig
import org.cmotb.capture.core.Fmt
import org.cmotb.capture.settings.AppSettings
import org.cmotb.capture.settings.SettingsRepository
import org.cmotb.capture.streaming.CaptureUiState

/**
 * All operator-editable settings, persisted immediately on "保存设置". The password is write-only
 * here: it is never shown back (the field starts empty; leaving it empty keeps the stored secret).
 */
@Composable
fun SettingsScreen(
    settingsRepo: SettingsRepository,
    state: CaptureUiState,
    onOpenDiscovery: () -> Unit,
) {
    val settings by settingsRepo.state.collectAsState()
    var draft by remember(settings) { mutableStateOf(settings) }
    var passwordInput by remember { mutableStateOf("") }
    var status by remember { mutableStateOf<String?>(null) }
    val portError = draft.rtspPort !in 1..65535
    val ipError = draft.cameraIp.isBlank()
    val fpsError = draft.targetFps <= 0.0 || draft.targetFps > 120.0
    val fieldError = draft.streamField.isBlank()
    val valid = !portError && !ipError && !fpsError && !fieldError

    fun update(next: AppSettings) {
        draft = next
        status = null
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("设置", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            ActionButton("自动发现设备", onClick = onOpenDiscovery)
        }

        SectionCard("RTSP 连接（手动）") {
            LabeledField(
                label = "摄像机 IP", value = draft.cameraIp,
                onChange = { update(draft.copy(cameraIp = it.trim())) },
                isError = ipError, supporting = if (ipError) "IP 不能为空" else "直连相机常见为 169.254.x.x（USB 以太网链路本地地址）",
            )
            LabeledField(
                label = "RTSP 端口", value = draft.rtspPort.toString(),
                onChange = { text -> text.filter { it.isDigit() }.take(5).toIntOrNull()?.let { update(draft.copy(rtspPort = it)) } },
                numeric = true, isError = portError, supporting = if (portError) "端口必须在 1–65535" else "默认 554",
            )
            LabeledField(
                label = "用户名", value = draft.username, onChange = { update(draft.copy(username = it.trim())) },
            )
            LabeledField(
                label = "RTSP 密码（不回显）", value = passwordInput,
                onChange = { passwordInput = it; status = null },
                password = true,
                placeholder = if (settings.password.isNotEmpty()) "已保存（留空保持不变）" else "未设置",
                supporting = "仅经 Android Keystore AES-GCM 加密后存于应用私有存储；不写入日志 / metadata / 任何 URL。",
            )
            if (settings.password.isNotEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("已保存密码：••••••••（不回显）", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                    ActionButton("清除已保存密码", onClick = {
                        passwordInput = ""
                        settingsRepo.update { it.copy(password = "") }
                        status = "已清除保存的密码"
                    })
                }
            }
            LabeledField(
                label = "流地址 / 路径", value = draft.streamField,
                onChange = { update(draft.copy(streamField = it.trim())) },
                isError = fieldError,
                supporting = "默认 /h264_stream；可填完整 rtsp://user:pass@host:port/path（保存时凭据仅用于本次解析，不回显）。",
            )
            Text("流类型", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            ChipRow {
                AppSettings.STREAM_PROFILES.forEach { p ->
                    SelectChip(p, draft.streamProfile == p, { update(draft.copy(streamProfile = p)) })
                }
            }
        }

        SectionCard("期望画面与编码") {
            Text("期望分辨率", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            ChipRow {
                AppSettings.RESOLUTION_PRESETS.forEach { r ->
                    SelectChip(r, draft.expectedResolution == r, { update(draft.copy(expectedResolution = r)) })
                }
            }
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LabeledField(
                    label = "期望分辨率（可编辑）", value = draft.expectedResolution,
                    onChange = { update(draft.copy(expectedResolution = it.trim())) }, modifier = Modifier.weight(1f),
                )
                LabeledField(
                    label = "目标帧率 (fps)", value = draft.targetFps.toString(),
                    onChange = { text -> text.toDoubleOrNull()?.let { update(draft.copy(targetFps = it)) } ?: run { if (text.isEmpty()) update(draft.copy(targetFps = 0.0)) } },
                    numeric = true, isError = fpsError,
                    supporting = if (fpsError) "需在 0–120 之间" else "仅用于时间戳异常判定，不改变相机码流",
                    modifier = Modifier.weight(1f),
                )
            }
            Text("编码偏好", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            ChipRow {
                AppSettings.CODEC_PREFERENCES.forEach { c ->
                    SelectChip(c, draft.codecPreference == c, { update(draft.copy(codecPreference = c)) })
                }
            }
            Text(
                "编码偏好只影响 SETUP 时的 SDP 选择（AUTO 接受相机实际通告的 H.264/H.265）；录像永远直通相机原始码流，不重编码。",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionCard("采集上下文（写入 metadata.json）") {
            LabeledField("摄像机型号", draft.cameraModel, { update(draft.copy(cameraModel = it)) })
            LabeledField("固件版本（手工填写）", draft.firmwareVersion, { update(draft.copy(firmwareVersion = it.trim())) }, supporting = "为空时 metadata.firmware_version=null 且 firmware_source=null；填写后 source=operator_provided")
            LabeledField("目标类别 target_category", draft.targetCategory, { update(draft.copy(targetCategory = it)) })
            LabeledField("场景类型 scene_type", draft.sceneType, { update(draft.copy(sceneType = it)) })
            LabeledField("采集人员编号 operator_id", draft.operatorId, { update(draft.copy(operatorId = it.trim())) })
            LabeledField("光照环境 lighting_environment", draft.lightingEnvironment, { update(draft.copy(lightingEnvironment = it)) })
            Text(
                "自动切换规则（A–E / 初始模态 / 单模态时长 / 总时长 30–120s）在“自动切换”页设置；当前设备无已验证的程序化模态控制，AUTO 录像被禁用。",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionCard("存储与保存路径") {
            InfoRow("实际保存路径", state.storage.datasetPath, mono = true)
            InfoRow("剩余空间", if (state.storage.freeBytes >= 0) Fmt.bytes(state.storage.freeBytes) else "…")
            Text(
                "默认使用 app-specific external files 目录（Android/data/org.cmotb.capture/files/CMOTB-Capture/dataset），无需存储权限；" +
                    "序列为 CM_000001 起递增的目录。导出 zip 请到“历史”页，由 SAF CreateDocument 选择目标位置；本应用不申请 MANAGE_EXTERNAL_STORAGE。",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (BuildConfig.ALLOW_TEST_TRANSPORT) {
            SectionCard("联调测试通道（仅 debug 构建 / TEST ONLY）") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("无以太网时允许使用当前网络", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                        Text(
                            "默认关闭。仅当未检测到 TRANSPORT_ETHERNET 时，才回退到系统默认网络（Wi-Fi/移动热点）连接 mock RTSP；" +
                                "界面、transportLabel、metadata.device_connection=TEST_ONLY_DEFAULT_NETWORK 和 notes 均会标记 TEST ONLY。release 构建不包含此开关。",
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = draft.allowTestTransport,
                        onCheckedChange = { update(draft.copy(allowTestTransport = it)) },
                    )
                }
                Text(
                    "当前值：${if (settings.allowTestTransport) "已启用（TEST ONLY）" else "关闭（严格以太网绑定）"}。修改后需点“保存设置”生效。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            ActionButton(
                text = "保存设置",
                onClick = {
                    if (valid) {
                        val next = draft.copy(password = if (passwordInput.isNotEmpty()) passwordInput else settings.password)
                        settingsRepo.save(next)
                        passwordInput = ""
                        status = "已保存设置（字段持久化；密码仅加密存储）"
                    }
                },
                enabled = valid && (draft != settings || passwordInput.isNotEmpty()),
                modifier = Modifier.weight(1f),
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
            )
            ActionButton(
                text = "放弃更改",
                onClick = { draft = settings; passwordInput = ""; status = null },
                enabled = draft != settings || passwordInput.isNotEmpty(),
                modifier = Modifier.weight(1f),
            )
        }
        status?.let { Text(it, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall) }
        if (!valid) {
            val errs = buildList {
                if (ipError) add("IP 不能为空")
                if (portError) add("端口需为 1–65535")
                if (fpsError) add("目标帧率需为 1–120")
                if (fieldError) add("流地址/路径不能为空")
            }
            ErrorBanner("无法保存：" + errs.joinToString("；"))
        }
        HorizontalDivider()
        Text(
            "应用版本 ${BuildConfig.VERSION_NAME}（versionCode ${BuildConfig.VERSION_CODE}）· 包名 ${BuildConfig.APPLICATION_ID} · 构建 ${BuildConfig.BUILD_TYPE}",
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(10.dp))
    }
}
