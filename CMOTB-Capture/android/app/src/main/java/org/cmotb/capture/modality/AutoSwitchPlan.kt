package org.cmotb.capture.modality

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Requested / observed illumination modality. Actual confirmed modality is always "unconfirmed". */
enum class Modality(val label: String) {
    RGB("RGB"),
    NIR("NIR"),
    AUTO("AUTO");

    companion object {
        fun fromLabel(label: String?): Modality? =
            entries.firstOrNull { it.label.equals(label?.trim(), ignoreCase = true) }
    }
}

/** AUTO switching plan, serialized verbatim into metadata.json `auto_plan` (schema §7). */
@Serializable
data class AutoSwitchPlan(
    @SerialName("preset") val preset: String,
    @SerialName("sequence") val sequence: List<String>,
    @SerialName("initial_modality") val initialModality: String? = null,
    @SerialName("modality_duration_s") val modalityDurationS: Int,
    @SerialName("total_duration_s") val totalDurationS: Int,
    @SerialName("switch_count") val switchCount: Int,
    @SerialName("dwell_s") val dwellS: Int,
    @SerialName("min_command_interval_s") val minCommandIntervalS: Int = MIN_COMMAND_INTERVAL_S,
) {
    fun timeline(): List<PlanSegment> {
        var t = 0
        return sequence.mapIndexed { i, label ->
            val seg = PlanSegment(i, Modality.fromLabel(label) ?: Modality.RGB, t, t + modalityDurationS)
            t += modalityDurationS
            seg
        }
    }

    companion object {
        const val MIN_COMMAND_INTERVAL_S = 5
    }
}

data class PlanSegment(val index: Int, val modality: Modality, val startS: Int, val endS: Int)

enum class AutoPreset(val id: String, val title: String, val summary: String) {
    A("A", "单次切换 RGB → NIR", "RGB 段后切换到 NIR，共 2 段"),
    B("B", "单次切换 NIR → RGB", "NIR 段后切换到 RGB，共 2 段"),
    C("C", "往返切换 RGB → NIR → RGB", "RGB → NIR → RGB，共 3 段"),
    D("D", "往返切换 NIR → RGB → NIR", "NIR → RGB → NIR，共 3 段"),
    E("E", "自定义多次交替", "从初始模态开始，多次 RGB/NIR 交替"),
    ;

    companion object {
        fun fromId(id: String?): AutoPreset =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: C
    }
}

/** Editable AUTO configuration (persisted in settings; the plan is validated live). */
data class AutoPlanConfig(
    val preset: AutoPreset = AutoPreset.C,
    val initialModality: Modality = Modality.RGB,
    val dwellS: Int = 20,
    val totalS: Int = 60,
    val switchCount: Int = 2,
)

data class AutoPlanValidation(
    val valid: Boolean,
    val errors: List<String>,
    val sequence: List<Modality>,
    val computedTotalS: Int,
    val switchCount: Int,
)

/**
 * Pure AUTO plan rules. A–D have fixed sequences; E alternates from the chosen initial modality
 * [AutoPlanConfig.switchCount] times. A plan is valid only if total is 30–120 s, the dwell is at
 * least the minimum command interval (5 s), and `dwell * segments == total`.
 */
object AutoPlanner {
    const val MIN_TOTAL_S = 30
    const val MAX_TOTAL_S = 120
    const val MIN_DWELL_S = AutoSwitchPlan.MIN_COMMAND_INTERVAL_S
    const val MAX_SWITCHES = 8

    fun fixedSequence(preset: AutoPreset): List<Modality>? = when (preset) {
        AutoPreset.A -> listOf(Modality.RGB, Modality.NIR)
        AutoPreset.B -> listOf(Modality.NIR, Modality.RGB)
        AutoPreset.C -> listOf(Modality.RGB, Modality.NIR, Modality.RGB)
        AutoPreset.D -> listOf(Modality.NIR, Modality.RGB, Modality.NIR)
        AutoPreset.E -> null
    }

    fun sequenceFor(config: AutoPlanConfig): List<Modality> {
        fixedSequence(config.preset)?.let { return it }
        val first = if (config.initialModality == Modality.NIR) Modality.NIR else Modality.RGB
        val second = if (first == Modality.RGB) Modality.NIR else Modality.RGB
        val n = config.switchCount.coerceIn(1, MAX_SWITCHES) + 1
        return List(n) { i -> if (i % 2 == 0) first else second }
    }

    fun defaultsFor(preset: AutoPreset): AutoPlanConfig = when (preset) {
        AutoPreset.A -> AutoPlanConfig(AutoPreset.A, Modality.RGB, dwellS = 30, totalS = 60, switchCount = 1)
        AutoPreset.B -> AutoPlanConfig(AutoPreset.B, Modality.NIR, dwellS = 30, totalS = 60, switchCount = 1)
        AutoPreset.C -> AutoPlanConfig(AutoPreset.C, Modality.RGB, dwellS = 20, totalS = 60, switchCount = 2)
        AutoPreset.D -> AutoPlanConfig(AutoPreset.D, Modality.NIR, dwellS = 20, totalS = 60, switchCount = 2)
        AutoPreset.E -> AutoPlanConfig(AutoPreset.E, Modality.RGB, dwellS = 10, totalS = 60, switchCount = 5)
    }

    /** Picks the multiple of [segments] closest to [target] inside [MIN_TOTAL_S, MAX_TOTAL_S]. */
    fun fitTotal(target: Int, segments: Int): Int {
        if (segments <= 0) return target.coerceIn(MIN_TOTAL_S, MAX_TOTAL_S)
        val lo = ((MIN_TOTAL_S + segments - 1) / segments) * segments
        val hi = (MAX_TOTAL_S / segments) * segments
        if (lo > hi) return target
        val best = ((target + segments / 2) / segments) * segments
        return best.coerceIn(lo, hi)
    }

    fun validate(config: AutoPlanConfig): AutoPlanValidation {
        val sequence = sequenceFor(config)
        val n = sequence.size
        val errors = ArrayList<String>()
        if (config.totalS < MIN_TOTAL_S || config.totalS > MAX_TOTAL_S) {
            errors.add("总时长必须在 ${MIN_TOTAL_S}–${MAX_TOTAL_S} 秒之间（当前 ${config.totalS} s）")
        }
        if (config.dwellS < MIN_DWELL_S) {
            errors.add("单模态时长不能小于 ${MIN_DWELL_S} 秒（最小指令间隔 ${MIN_DWELL_S} s；当前 ${config.dwellS} s）")
        }
        if (config.dwellS > 0 && n > 0 && config.dwellS * n != config.totalS) {
            errors.add("单模态时长 × 段数 = ${config.dwellS} × $n = ${config.dwellS * n} s，与总时长 ${config.totalS} s 不一致")
        }
        if (config.preset == AutoPreset.E && (config.switchCount < 1 || config.switchCount > MAX_SWITCHES)) {
            errors.add("预设 E 的切换次数必须在 1–${MAX_SWITCHES} 之间（当前 ${config.switchCount}）")
        }
        if (n < 2) errors.add("计划至少需要 2 段（1 次切换）")
        return AutoPlanValidation(
            valid = errors.isEmpty(),
            errors = errors,
            sequence = sequence,
            computedTotalS = config.dwellS * n,
            switchCount = (n - 1).coerceAtLeast(0),
        )
    }

    /** Returns the schema-conformant plan, or null when [config] is invalid. */
    fun buildPlan(config: AutoPlanConfig): AutoSwitchPlan? {
        val v = validate(config)
        if (!v.valid) return null
        return AutoSwitchPlan(
            preset = config.preset.id,
            sequence = v.sequence.map { it.label },
            initialModality = v.sequence.first().label,
            modalityDurationS = config.dwellS,
            totalDurationS = config.totalS,
            switchCount = v.switchCount,
            dwellS = config.dwellS,
            minCommandIntervalS = AutoSwitchPlan.MIN_COMMAND_INTERVAL_S,
        )
    }

    /** Switching a preset resets the sequence-dependent defaults. */
    fun choosePreset(previous: AutoPlanConfig, preset: AutoPreset): AutoPlanConfig =
        defaultsFor(preset).copy(initialModality = if (preset == AutoPreset.E) previous.initialModality else defaultsFor(preset).initialModality)

    /** Dwell edited by the user: total follows `dwell * segments`. */
    fun withDwell(config: AutoPlanConfig, dwellS: Int): AutoPlanConfig {
        val n = sequenceFor(config).size
        return config.copy(dwellS = dwellS, totalS = dwellS * n)
    }

    /** Total edited by the user: dwell is derived when exactly divisible. */
    fun withTotal(config: AutoPlanConfig, totalS: Int): AutoPlanConfig = config.copy(totalS = totalS)

    /** Preset E initial modality / switch count change: refit total to a valid multiple. */
    fun refitForSequence(config: AutoPlanConfig): AutoPlanConfig {
        val n = sequenceFor(config).size
        val total = fitTotal(60, n)
        return config.copy(totalS = total, dwellS = total / n)
    }
}
