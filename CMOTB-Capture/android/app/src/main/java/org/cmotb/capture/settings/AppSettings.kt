package org.cmotb.capture.settings

import org.cmotb.capture.modality.AutoPlanConfig
import org.cmotb.capture.modality.AutoPlanner
import org.cmotb.capture.modality.AutoPreset
import org.cmotb.capture.modality.Modality

/**
 * All operator-editable settings. [password] is held in memory for the RTSP client but persisted
 * only through [PasswordStore] (Android Keystore AES-GCM) — never in the settings XML/prefs.
 */
data class AppSettings(
    // ---- connection ----
    val cameraIp: String = "169.254.31.179",
    val rtspPort: Int = 554,
    val username: String = "admin",
    val password: String = "",
    /** Either a path like `/h264_stream` or a full `rtsp://user:pass@host:port/path` URL. */
    val streamField: String = "/h264_stream",
    val streamProfile: String = "MAIN",
    val expectedResolution: String = "1920x1080",
    val targetFps: Double = 15.0,
    /** H.264 / H.265 / AUTO */
    val codecPreference: String = "AUTO",
    // ---- camera / capture context ----
    val cameraModel: String = "EZVIZ CS-C6CN-3B2WFR",
    val firmwareVersion: String = "",
    val targetCategory: String = "",
    val sceneType: String = "",
    val operatorId: String = "",
    val lightingEnvironment: String = "",
    // ---- AUTO switching plan (never executed on this device; validated/previewed only) ----
    val autoPreset: String = "C",
    val autoInitialModality: String = "RGB",
    val autoDwellS: Int = 20,
    val autoTotalS: Int = 60,
    val autoSwitchCount: Int = 2,
    // ---- debug-only joint-debug transport fallback (never available in release) ----
    val allowTestTransport: Boolean = false,
) {
    fun autoConfig(): AutoPlanConfig = AutoPlanConfig(
        preset = AutoPreset.fromId(autoPreset),
        initialModality = Modality.fromLabel(autoInitialModality) ?: Modality.RGB,
        dwellS = autoDwellS,
        totalS = autoTotalS,
        switchCount = autoSwitchCount,
    )

    fun withAutoConfig(config: AutoPlanConfig): AppSettings = copy(
        autoPreset = config.preset.id,
        autoInitialModality = config.initialModality.label,
        autoDwellS = config.dwellS,
        autoTotalS = config.totalS,
        autoSwitchCount = config.switchCount,
    )

    companion object {
        val DEFAULT: AppSettings = AppSettings()
        val AUTO_PRESET_IDS: List<String> = AutoPreset.entries.map { it.id }
        val CODEC_PREFERENCES: List<String> = listOf("AUTO", "H.264", "H.265")
        val STREAM_PROFILES: List<String> = listOf("MAIN", "SUB")
        val RESOLUTION_PRESETS: List<String> = listOf("1920x1080", "1280x720", "640x480", "AUTO")
        val SWITCH_OPTIONS: List<Int> = AutoPlanner.MAX_SWITCHES.let { (1..it).toList() }
    }
}
