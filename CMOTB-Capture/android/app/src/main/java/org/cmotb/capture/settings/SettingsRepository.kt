package org.cmotb.capture.settings

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.cmotb.capture.BuildConfig
import org.cmotb.capture.connection.TestTransportPolicy

/**
 * Persists [AppSettings] in app-private SharedPreferences (password via [PasswordStore] only) and
 * applies the debug-only transport policy. Every edit is saved immediately.
 */
class SettingsRepository(
    context: Context,
    private val passwordStore: PasswordStore,
    private val onWarning: (String) -> Unit = {},
) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("cmotb_settings", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(load())
    val state: StateFlow<AppSettings> = _state
    private var lastSavedPassword: String = _state.value.password

    init {
        applyTransportPolicy(_state.value)
    }

    fun load(): AppSettings {
        val d = AppSettings.DEFAULT
        return AppSettings(
            cameraIp = prefs.getString("camera_ip", d.cameraIp) ?: d.cameraIp,
            rtspPort = prefs.getInt("rtsp_port", d.rtspPort),
            username = prefs.getString("username", d.username) ?: d.username,
            password = runCatching { passwordStore.loadPassword() }.getOrDefault(""),
            streamField = prefs.getString("stream_field", d.streamField) ?: d.streamField,
            streamProfile = prefs.getString("stream_profile", d.streamProfile) ?: d.streamProfile,
            expectedResolution = prefs.getString("expected_resolution", d.expectedResolution) ?: d.expectedResolution,
            targetFps = prefs.getFloat("target_fps", d.targetFps.toFloat()).toDouble(),
            codecPreference = prefs.getString("codec_preference", d.codecPreference) ?: d.codecPreference,
            cameraModel = prefs.getString("camera_model", d.cameraModel) ?: d.cameraModel,
            firmwareVersion = prefs.getString("firmware_version", d.firmwareVersion) ?: d.firmwareVersion,
            targetCategory = prefs.getString("target_category", d.targetCategory) ?: d.targetCategory,
            sceneType = prefs.getString("scene_type", d.sceneType) ?: d.sceneType,
            operatorId = prefs.getString("operator_id", d.operatorId) ?: d.operatorId,
            lightingEnvironment = prefs.getString("lighting_environment", d.lightingEnvironment) ?: d.lightingEnvironment,
            autoPreset = prefs.getString("auto_preset", d.autoPreset) ?: d.autoPreset,
            autoInitialModality = prefs.getString("auto_initial_modality", d.autoInitialModality) ?: d.autoInitialModality,
            autoDwellS = prefs.getInt("auto_dwell_s", d.autoDwellS),
            autoTotalS = prefs.getInt("auto_total_s", d.autoTotalS),
            autoSwitchCount = prefs.getInt("auto_switch_count", d.autoSwitchCount),
            allowTestTransport = prefs.getBoolean("allow_test_transport", false),
        )
    }

    @Synchronized
    fun save(settings: AppSettings) {
        prefs.edit()
            .putString("camera_ip", settings.cameraIp)
            .putInt("rtsp_port", settings.rtspPort)
            .putString("username", settings.username)
            .putString("stream_field", settings.streamField)
            .putString("stream_profile", settings.streamProfile)
            .putString("expected_resolution", settings.expectedResolution)
            .putFloat("target_fps", settings.targetFps.toFloat())
            .putString("codec_preference", settings.codecPreference)
            .putString("camera_model", settings.cameraModel)
            .putString("firmware_version", settings.firmwareVersion)
            .putString("target_category", settings.targetCategory)
            .putString("scene_type", settings.sceneType)
            .putString("operator_id", settings.operatorId)
            .putString("lighting_environment", settings.lightingEnvironment)
            .putString("auto_preset", settings.autoPreset)
            .putString("auto_initial_modality", settings.autoInitialModality)
            .putInt("auto_dwell_s", settings.autoDwellS)
            .putInt("auto_total_s", settings.autoTotalS)
            .putInt("auto_switch_count", settings.autoSwitchCount)
            .putBoolean("allow_test_transport", settings.allowTestTransport)
            .apply()
        if (settings.password != lastSavedPassword) {
            val ok = runCatching { passwordStore.savePassword(settings.password) }.getOrDefault(false)
            if (!ok) onWarning("RTSP 密码未能加密保存（仅本次运行有效，未写入明文）")
            lastSavedPassword = settings.password
        }
        applyTransportPolicy(settings)
        _state.value = settings
    }

    fun update(transform: (AppSettings) -> AppSettings) {
        save(transform(_state.value))
    }

    private fun applyTransportPolicy(settings: AppSettings) {
        // Effective only in debug builds (ALLOW_TEST_TRANSPORT=false in release).
        TestTransportPolicy.allowNonEthernet = BuildConfig.ALLOW_TEST_TRANSPORT && settings.allowTestTransport
    }
}
