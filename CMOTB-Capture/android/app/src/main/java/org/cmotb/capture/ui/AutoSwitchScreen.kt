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
import androidx.compose.foundation.layout.width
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.cmotb.capture.camera.CameraController
import org.cmotb.capture.modality.AutoPlanConfig
import org.cmotb.capture.modality.AutoPlanner
import org.cmotb.capture.modality.AutoPreset
import org.cmotb.capture.modality.Modality
import org.cmotb.capture.settings.SettingsRepository

/**
 * AUTO switching plan editor. The plan is validated and persisted, but it can NEVER be executed on
 * this device: [CameraController.capability] is UNAVAILABLE, so "启动 AUTO 录像" is disabled and no
 * fake switching is performed. Manual recording on the preview screen is unaffected.
 */
@Composable
fun AutoSwitchScreen(settingsRepo: SettingsRepository, controller: CameraController) {
    val settings by settingsRepo.state.collectAsState()
    var config by remember(settings.autoPreset, settings.autoInitialModality, settings.autoDwellS, settings.autoTotalS, settings.autoSwitchCount) {
        mutableStateOf(settings.autoConfig())
    }
    val validation = AutoPlanner.validate(config)
    val plan = AutoPlanner.buildPlan(config)
    val capability = controller.capability()

    fun persist(next: AutoPlanConfig) {
        config = next
        settingsRepo.update { it.withAutoConfig(next) }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("自动切换设置（AUTO 计划）", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)

        WarningBanner(
            title = "⚠ 当前 CameraController 能力：${capability.capability} — 不能启动 AUTO 录像",
            body = buildString {
                append(capability.reason.ifBlank { "当前相机没有已验证的程序化 IR-CUT 控制通道。" })
                append(" 因此“启动 AUTO 录像”已禁用：本设备不会执行任何模态切换，不会伪造切换成功；", )
                append("计划仅用于实时校验与 preview（auto_plan 预留）。手动录像请回预览页。")
            },
        )

        SectionCard("预设 A–E") {
            AutoPreset.entries.forEach { preset ->
                val selected = config.preset == preset
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SelectChip(
                        text = "${preset.id} · ${preset.title}",
                        selected = selected,
                        onClick = { persist(AutoPlanner.choosePreset(config, preset)) },
                        modifier = Modifier.weight(1f),
                    )
                }
                Text(
                    preset.summary,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 12.dp, bottom = 4.dp),
                )
            }
        }

        SectionCard("初始模态与时长") {
            Text("初始模态", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            ChipRow {
                listOf(Modality.RGB, Modality.NIR).forEach { m ->
                    SelectChip(
                        text = m.label,
                        selected = config.initialModality == m || (config.preset != AutoPreset.E && validation.sequence.firstOrNull() == m),
                        enabled = config.preset == AutoPreset.E,
                        onClick = {
                            val next = AutoPlanner.refitForSequence(config.copy(initialModality = m))
                            persist(next)
                        },
                    )
                }
            }
            Text(
                if (config.preset == AutoPreset.E) "预设 E：从所选初始模态开始交替，切换次数可调。"
                else "预设 A–D 的初始模态由固定序列决定（不可改）；只有预设 E 可自由选择。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                var dwellText by remember(config.dwellS) { mutableStateOf(config.dwellS.toString()) }
                LabeledField(
                    label = "单模态时长 (s，≥5)",
                    value = dwellText,
                    onChange = { text ->
                        dwellText = text.filter { it.isDigit() }.take(3)
                        val v = dwellText.toIntOrNull()
                        if (v != null) {
                            val n = AutoPlanner.sequenceFor(config).size
                            persist(config.copy(dwellS = v, totalS = v * n))
                        }
                    },
                    numeric = true,
                    modifier = Modifier.weight(1f),
                )
                var totalText by remember(config.totalS) { mutableStateOf(config.totalS.toString()) }
                LabeledField(
                    label = "总时长 (s，30–120)",
                    value = totalText,
                    onChange = { text ->
                        totalText = text.filter { it.isDigit() }.take(3)
                        val v = totalText.toIntOrNull()
                        if (v != null) {
                            val n = AutoPlanner.sequenceFor(config).size.coerceAtLeast(1)
                            val fitted = AutoPlanner.fitTotal(v.coerceIn(AutoPlanner.MIN_TOTAL_S, AutoPlanner.MAX_TOTAL_S), n)
                            persist(config.copy(totalS = fitted, dwellS = fitted / n))
                        }
                    },
                    numeric = true,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                ActionButton(
                    text = "按总时长自动配平",
                    onClick = {
                        val n = AutoPlanner.sequenceFor(config).size.coerceAtLeast(1)
                        val total = AutoPlanner.fitTotal(config.totalS, n)
                        persist(config.copy(totalS = total, dwellS = total / n))
                    },
                    modifier = Modifier.weight(1f),
                )
            }
            if (config.preset == AutoPreset.E) {
                Spacer(Modifier.height(6.dp))
                Text("切换次数（预设 E）", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                ChipRow {
                    (1..AutoPlanner.MAX_SWITCHES).forEach { n ->
                        SelectChip(
                            text = "$n 次",
                            selected = validation.switchCount == n,
                            onClick = {
                                val next = config.copy(switchCount = n)
                                persist(AutoPlanner.refitForSequence(next))
                            },
                        )
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            InfoRow("段数 / 切换次数", "${validation.sequence.size} 段 / ${validation.switchCount} 次（dwell × 段数 = ${validation.computedTotalS}s；总时长 ${config.totalS}s）")
        }

        SectionCard("实时校验与时间轴（仅为计划，未执行）") {
            if (validation.valid) {
                Text("✓ 计划有效：${validation.sequence.joinToString(" → ") { it.label }}，共 ${config.totalS}s，${validation.switchCount} 次切换", color = Color(0xFF7EE08A), style = MaterialTheme.typography.bodySmall)
            } else {
                validation.errors.forEach { ErrorBanner(it) }
            }
            Spacer(Modifier.height(6.dp))
            plan?.timeline()?.forEach { seg ->
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 2.dp).clip(RoundedCornerShape(6.dp))
                        .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.5f)).padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StateBadge(seg.modality.label, if (seg.modality == Modality.RGB) Color(0xFF7CC7FF) else Color(0xFFB9D6A0))
                    Spacer(Modifier.width(8.dp))
                    Text("段 ${seg.index + 1} · ${seg.startS}–${seg.endS} s", style = MaterialTheme.typography.bodySmall)
                }
            }
            plan?.let {
                Spacer(Modifier.height(4.dp))
                Text(
                    "auto_plan: preset=${it.preset} sequence=${it.sequence} dwell=${it.modalityDurationS}s total=${it.totalDurationS}s switches=${it.switchCount} min_cmd_interval=${it.minCommandIntervalS}s",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        SectionCard("执行") {
            ActionButton(
                text = "启动 AUTO 录像（不可用）",
                onClick = {},
                enabled = false,
                modifier = Modifier.fillMaxWidth(),
                containerColor = MaterialTheme.colorScheme.outline,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "已禁用：controller=${capability.capability}（${capability.mechanism}, verified=${capability.verified}）。" +
                    "没有任何已验证的 IR-CUT 程序化通道，无法确认切换结果；本版本不会执行自动切换，也不会写入伪造的 verified 事件。" +
                    "请使用预览页的“开始录像”进行手动采集（切换按钮只会记录 NOT_SENT_UNSUPPORTED 事件）。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
        Spacer(Modifier.height(12.dp))
    }
}
