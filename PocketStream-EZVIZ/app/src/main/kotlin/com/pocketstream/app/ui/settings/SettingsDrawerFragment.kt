package com.pocketstream.app.ui.settings

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.drawerlayout.widget.DrawerLayout
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.pocketstream.app.PreferencesManager
import com.pocketstream.app.R
import com.pocketstream.app.ezviz.EzvizLegacyProtocol
import com.pocketstream.app.util.bindAfterTextChanged
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings drawer hosted inside the activity's [androidx.drawerlayout.widget.DrawerLayout].
 *
 * Owns all settings UI: camera input protocol selection, RTSP/UDP input fields,
 * RTSP server enable/port/token, and the About tab. Persists changes via
 * [PreferencesManager] on each interaction (the existing per-keystroke
 * persistence behavior is preserved). When a setting changes that affects the
 * main content area, [Callbacks.onSettingsChanged] is fired so the host
 * activity can re-render the video stream URL and RTSP card state.
 */
class SettingsDrawerFragment : Fragment(R.layout.nav_drawer_settings) {

    /** Implemented by the host activity to react to setting changes that affect main UI. */
    interface Callbacks {
        fun onSettingsChanged()

        /** Camera IPv4 currently discovered by the home-page scan, if any. */
        fun getDetectedCameraIp(): String? = null
    }

    companion object {
        private const val TAG = "SettingsDrawerFragment"

        // Common IP-camera RTSP paths. Same set as PocketStream-Desktop's dropdown so
        // users see the same options across platforms. Pair format: (display label, path value).
        private val CAMERA_PATH_PRESETS: List<Pair<String, String>> = listOf(
            "/z3-1.sdp (Z3 Technology)" to "/z3-1.sdp",
            "/z3-2.sdp (Z3 Technology)" to "/z3-2.sdp",
            "/live (Sony / ONVIF)" to "/live",
            "/Streaming/Channels/101 (Hikvision main)" to "/Streaming/Channels/101",
            "/Streaming/Channels/102 (Hikvision sub)" to "/Streaming/Channels/102",
            "/cam/realmonitor?channel=1&subtype=0 (Dahua)" to "/cam/realmonitor?channel=1&subtype=0",
            "/axis-media/media.amp (Axis)" to "/axis-media/media.amp",
        )
    }

    private lateinit var preferencesManager: PreferencesManager
    private var callbacks: Callbacks? = null

    private var watermarkBusy = false
    private var suppressWatermarkCallback = false
    private var watermarkJob: Job? = null
    private var lastTimestampVisible = false
    private var lastLogoVisible = false
    private var drawerListener: DrawerLayout.SimpleDrawerListener? = null
    private var hostDrawerLayout: DrawerLayout? = null

    override fun onAttach(context: Context) {
        super.onAttach(context)
        callbacks = context as? Callbacks
            ?: error("Host activity must implement SettingsDrawerFragment.Callbacks")
        preferencesManager = PreferencesManager(context)
    }

    override fun onDetach() {
        callbacks = null
        super.onDetach()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setupTabs(view)
        setupCameraInputSection(view)
        setupWatermarkSection(view)
        setupRtspServerSection(view)
        setupAboutSection(view)
    }

    override fun onDestroyView() {
        watermarkJob?.cancel()
        watermarkJob = null
        watermarkBusy = false
        drawerListener?.let { listener -> hostDrawerLayout?.removeDrawerListener(listener) }
        drawerListener = null
        hostDrawerLayout = null
        super.onDestroyView()
    }

    // ========== Tab navigation ==========

    private fun setupTabs(view: View) {
        val tabSettings = view.findViewById<TextView>(R.id.tabSettings)
        val tabAbout = view.findViewById<TextView>(R.id.tabAbout)
        val settingsScrollView = view.findViewById<ScrollView>(R.id.settingsScrollView)
        val aboutScrollView = view.findViewById<ScrollView>(R.id.aboutScrollView)
        val tabIndicator = view.findViewById<View>(R.id.tabIndicator)

        fun selectTab(isSettings: Boolean) {
            settingsScrollView.visibility = if (isSettings) View.VISIBLE else View.GONE
            aboutScrollView.visibility = if (isSettings) View.GONE else View.VISIBLE
            tabSettings.setTextColor(
                resources.getColor(
                    if (isSettings) R.color.text_primary else R.color.text_tertiary,
                    requireContext().theme,
                )
            )
            tabAbout.setTextColor(
                resources.getColor(
                    if (isSettings) R.color.text_tertiary else R.color.text_primary,
                    requireContext().theme,
                )
            )
            tabIndicator.post {
                val parentWidth = (tabIndicator.parent as View).width
                val halfWidth = parentWidth / 2
                val params = tabIndicator.layoutParams
                params.width = halfWidth
                tabIndicator.layoutParams = params
                tabIndicator.translationX = if (isSettings) 0f else halfWidth.toFloat()
            }
        }

        tabSettings.setOnClickListener { selectTab(true) }
        tabAbout.setOnClickListener { selectTab(false) }
        selectTab(true)
    }

    // ========== Camera input (RTSP/UDP toggle + fields) ==========

    private fun setupCameraInputSection(view: View) {
        val btnProtocolRtsp = view.findViewById<MaterialButton>(R.id.btnProtocolRtsp)
        val btnProtocolUdp = view.findViewById<MaterialButton>(R.id.btnProtocolUdp)
        val rtspInputSection = view.findViewById<LinearLayout>(R.id.rtspInputSection)
        val udpInputSection = view.findViewById<LinearLayout>(R.id.udpInputSection)
        val cameraRtspPortInput = view.findViewById<TextInputEditText>(R.id.cameraRtspPortInput)
        val cameraRtspPathDropdown = view.findViewById<MaterialAutoCompleteTextView>(R.id.cameraRtspPathDropdown)
        val cameraRtspPathCustomLayout = view.findViewById<TextInputLayout>(R.id.cameraRtspPathCustomLayout)
        val cameraRtspPathCustomInput = view.findViewById<TextInputEditText>(R.id.cameraRtspPathCustomInput)
        val cameraUsernameInput = view.findViewById<TextInputEditText>(R.id.cameraUsernameInput)
        val cameraPasswordInput = view.findViewById<TextInputEditText>(R.id.cameraPasswordInput)
        val ezvizCodeInput = view.findViewById<TextInputEditText>(R.id.ezvizCodeInput)
        val ezvizPortInput = view.findViewById<TextInputEditText>(R.id.ezvizPortInput)
        val vlcRecordingSwitch = view.findViewById<SwitchMaterial>(R.id.vlcRecordingSwitch)
        val streamPortInput = view.findViewById<TextInputEditText>(R.id.streamPortInput)

        val accentFill = ColorStateList.valueOf(
            resources.getColor(R.color.accent_faint, requireContext().theme)
        )
        val clearFill = ColorStateList.valueOf(Color.TRANSPARENT)
        val accentColor = resources.getColor(R.color.accent, requireContext().theme)
        val tertiaryColor = resources.getColor(R.color.text_tertiary, requireContext().theme)

        fun selectProtocol(isRtsp: Boolean) {
            val (active, inactive) = if (isRtsp) btnProtocolRtsp to btnProtocolUdp
            else btnProtocolUdp to btnProtocolRtsp
            active.setTextColor(accentColor)
            active.strokeColor = ColorStateList.valueOf(accentColor)
            active.backgroundTintList = accentFill
            inactive.setTextColor(tertiaryColor)
            inactive.strokeColor = ColorStateList.valueOf(tertiaryColor)
            inactive.backgroundTintList = clearFill
            rtspInputSection.visibility = if (isRtsp) View.VISIBLE else View.GONE
            udpInputSection.visibility = if (isRtsp) View.GONE else View.VISIBLE
        }

        // Initialize from preferences
        val isRtsp = preferencesManager.getInputProtocol() == PreferencesManager.InputProtocol.RTSP
        selectProtocol(isRtsp)
        cameraRtspPortInput.setText(preferencesManager.getCameraRtspPort().toString())
        setupCameraRtspPathDropdown(cameraRtspPathDropdown, cameraRtspPathCustomLayout, cameraRtspPathCustomInput)
        cameraUsernameInput.setText(preferencesManager.getCameraUsername())
        cameraPasswordInput.setText(preferencesManager.getCameraPassword())
        ezvizCodeInput.setText(preferencesManager.getEzvizVerificationCode())
        ezvizPortInput.setText(preferencesManager.getEzvizCommandPort().toString())
        vlcRecordingSwitch.isChecked = preferencesManager.useVlcRecording()
        streamPortInput.setText(preferencesManager.getStreamPort().toString())

        // Loud failure mode: if the device can't provide encrypted storage,
        // disable credential entry instead of silently storing plaintext.
        if (!preferencesManager.isSecureStorageAvailable) {
            cameraUsernameInput.isEnabled = false
            cameraPasswordInput.isEnabled = false
            ezvizCodeInput.isEnabled = false
            Toast.makeText(
                requireContext(),
                getString(R.string.secure_storage_unavailable),
                Toast.LENGTH_LONG,
            ).show()
        }

        // Listeners
        btnProtocolRtsp.setOnClickListener {
            preferencesManager.setInputProtocol(PreferencesManager.InputProtocol.RTSP)
            selectProtocol(true)
            Log.d(TAG, "Input protocol set to: RTSP")
            callbacks?.onSettingsChanged()
        }
        btnProtocolUdp.setOnClickListener {
            preferencesManager.setInputProtocol(PreferencesManager.InputProtocol.UDP)
            selectProtocol(false)
            Log.d(TAG, "Input protocol set to: UDP")
            callbacks?.onSettingsChanged()
        }

        cameraRtspPortInput.bindAfterTextChanged { value ->
            val port = value.toIntOrNull()
            if (port != null && port in 1..65535) {
                preferencesManager.saveCameraRtspPort(port)
                Log.d(TAG, "Camera RTSP port saved: $port")
                callbacks?.onSettingsChanged()
            }
        }

        cameraUsernameInput.bindAfterTextChanged { value ->
            preferencesManager.saveCameraUsername(value)
        }

        cameraPasswordInput.bindAfterTextChanged { value ->
            preferencesManager.saveCameraPassword(value)
        }

        ezvizCodeInput.bindAfterTextChanged { value ->
            preferencesManager.saveEzvizVerificationCode(value)
        }

        ezvizPortInput.bindAfterTextChanged { value ->
            val port = value.toIntOrNull()
            if (port != null && port in 1..65535) {
                preferencesManager.saveEzvizCommandPort(port)
            }
        }

        vlcRecordingSwitch.setOnCheckedChangeListener { _, isChecked ->
            preferencesManager.saveUseVlcRecording(isChecked)
            Log.d(TAG, "VLC fallback recording: $isChecked")
        }

        streamPortInput.bindAfterTextChanged { value ->
            val port = value.toIntOrNull()
            if (port != null && port in 1..65535) {
                preferencesManager.saveStreamPort(port)
                Log.d(TAG, "Stream port saved: $port")
                callbacks?.onSettingsChanged()
            }
        }
    }

    // ========== Camera watermarks (PICCFG timestamp + LOGO_OVERLAYCFG logo) ==========

    private fun isValidIpv4(text: String): Boolean {
        val parts = text.trim().split(".")
        if (parts.size != 4) return false
        return parts.all { part ->
            part.isNotEmpty() && part.length <= 3 && part.all { it.isDigit() } &&
                (part.toIntOrNull() ?: -1) in 0..255
        }
    }

    private fun setupWatermarkSection(view: View) {
        val tsSwitch = view.findViewById<SwitchMaterial>(R.id.timestampWatermarkSwitch)
        val logoSwitch = view.findViewById<SwitchMaterial>(R.id.logoWatermarkSwitch)
        val ipInput = view.findViewById<TextInputEditText>(R.id.watermarkCameraIpInput)
        val refreshBtn = view.findViewById<MaterialButton>(R.id.watermarkRefreshButton)
        val statusText = view.findViewById<TextView>(R.id.watermarkStatusText)
        val codeInput = view.findViewById<TextInputEditText>(R.id.ezvizCodeInput)

        val initialIp = callbacks?.getDetectedCameraIp()?.takeIf { it.isNotBlank() }
            ?: preferencesManager.getEzvizLastHost()
        ipInput.setText(initialIp)
        lastTimestampVisible = tsSwitch.isChecked
        lastLogoVisible = logoSwitch.isChecked

        fun applySwitchState(enabled: Boolean, ts: Boolean? = null, logo: Boolean? = null) {
            suppressWatermarkCallback = true
            try {
                ts?.let { tsSwitch.isChecked = it }
                logo?.let { logoSwitch.isChecked = it }
                tsSwitch.isEnabled = enabled
                logoSwitch.isEnabled = enabled
                refreshBtn.isEnabled = !watermarkBusy
            } finally {
                suppressWatermarkCallback = false
            }
        }

        fun revertSwitches() {
            applySwitchState(tsSwitch.isEnabled && !watermarkBusy, lastTimestampVisible, lastLogoVisible)
        }

        fun targetOrNull(notify: Boolean): Pair<String, String>? {
            val code = codeInput.text?.toString()?.trim().orEmpty()
            if (code.isEmpty()) {
                if (notify) {
                    statusText.setText(R.string.watermark_need_code)
                    Toast.makeText(requireContext(), R.string.ezviz_code_required, Toast.LENGTH_SHORT).show()
                }
                return null
            }
            val host = ipInput.text?.toString()?.trim().orEmpty()
            if (!isValidIpv4(host)) {
                if (notify) {
                    statusText.setText(R.string.watermark_need_ip)
                    Toast.makeText(requireContext(), R.string.watermark_need_ip, Toast.LENGTH_SHORT).show()
                }
                return null
            }
            return host to code
        }

        fun refreshState(notifyUser: Boolean) {
            if (watermarkBusy) return
            val target = targetOrNull(notifyUser)
            if (target == null) {
                applySwitchState(false)
                return
            }
            val (host, code) = target
            preferencesManager.saveEzvizLastHost(host)
            watermarkBusy = true
            applySwitchState(false)
            statusText.setText(R.string.watermark_reading)
            watermarkJob = viewLifecycleOwner.lifecycleScope.launch {
                val port = preferencesManager.getEzvizCommandPort()
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val localIp = EzvizLegacyProtocol.resolveLocalIp(host, port)
                        EzvizLegacyProtocol.readWatermarks(host, localIp, code, port)
                    }
                }
                currentCoroutineContext().ensureActive()
                if (!isAdded) return@launch
                watermarkBusy = false
                result.onSuccess { state ->
                    lastTimestampVisible = state.timestampVisible
                    lastLogoVisible = state.logoVisible
                    applySwitchState(true, state.timestampVisible, state.logoVisible)
                    statusText.setText(R.string.watermark_synced)
                    Log.i(TAG, "Watermarks read: timestamp=${state.timestampVisible} logo=${state.logoVisible} host=$host")
                    if (notifyUser) {
                        Toast.makeText(requireContext(), R.string.watermark_synced_toast, Toast.LENGTH_SHORT).show()
                    }
                }.onFailure { e ->
                    applySwitchState(false, lastTimestampVisible, lastLogoVisible)
                    val msg = e.message ?: e.javaClass.simpleName
                    statusText.text = getString(R.string.watermark_read_failed, msg)
                    Log.w(TAG, "Watermark read failed for $host: $msg")
                    Toast.makeText(requireContext(), getString(R.string.watermark_read_failed, msg), Toast.LENGTH_LONG).show()
                }
            }
        }

        fun changeWatermark(isTimestamp: Boolean, visible: Boolean) {
            if (suppressWatermarkCallback) return
            if (watermarkBusy) {
                revertSwitches()
                return
            }
            val target = targetOrNull(true)
            if (target == null) {
                revertSwitches()
                return
            }
            val (host, code) = target
            preferencesManager.saveEzvizLastHost(host)
            watermarkBusy = true
            applySwitchState(false)
            statusText.setText(R.string.watermark_writing)
            val label = getString(if (isTimestamp) R.string.watermark_name_timestamp else R.string.watermark_name_logo)
            watermarkJob = viewLifecycleOwner.lifecycleScope.launch {
                val port = preferencesManager.getEzvizCommandPort()
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val localIp = EzvizLegacyProtocol.resolveLocalIp(host, port)
                        if (isTimestamp) {
                            EzvizLegacyProtocol.setTimestampWatermark(host, localIp, code, visible, port)
                        } else {
                            EzvizLegacyProtocol.setLogoWatermark(host, localIp, code, visible, port)
                        }
                    }
                }
                currentCoroutineContext().ensureActive()
                if (!isAdded) return@launch
                watermarkBusy = false
                result.onSuccess { actual ->
                    if (isTimestamp) lastTimestampVisible = actual else lastLogoVisible = actual
                    applySwitchState(true, lastTimestampVisible, lastLogoVisible)
                    statusText.setText(R.string.watermark_updated)
                    val stateWord = getString(if (actual) R.string.watermark_state_on else R.string.watermark_state_off)
                    Log.i(TAG, "$label set verified: visible=$actual host=$host")
                    Toast.makeText(
                        requireContext(),
                        getString(R.string.watermark_updated_toast, label, stateWord),
                        Toast.LENGTH_SHORT,
                    ).show()
                }.onFailure { e ->
                    revertSwitches()
                    val msg = e.message ?: e.javaClass.simpleName
                    statusText.text = getString(R.string.watermark_write_failed, msg)
                    Log.e(TAG, "$label write failed for $host", e)
                    Toast.makeText(requireContext(), getString(R.string.watermark_write_failed, msg), Toast.LENGTH_LONG).show()
                }
            }
        }

        tsSwitch.setOnCheckedChangeListener { _, isChecked -> changeWatermark(true, isChecked) }
        logoSwitch.setOnCheckedChangeListener { _, isChecked -> changeWatermark(false, isChecked) }
        refreshBtn.setOnClickListener { refreshState(true) }

        ipInput.bindAfterTextChanged { value ->
            if (isValidIpv4(value)) preferencesManager.saveEzvizLastHost(value.trim())
        }
        ipInput.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus && !watermarkBusy) refreshState(false)
        }
        codeInput.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus && !watermarkBusy && !tsSwitch.isEnabled) refreshState(false)
        }

        // Re-sync whenever the user opens the settings drawer (picks up freshly scanned camera IP).
        var parent = view.parent
        while (parent != null && parent !is DrawerLayout) {
            parent = (parent as? View)?.parent
        }
        val drawer = parent as? DrawerLayout
        hostDrawerLayout = drawer
        val listener = object : DrawerLayout.SimpleDrawerListener() {
            override fun onDrawerOpened(drawerView: View) {
                if (watermarkBusy) return
                val scannedIp = callbacks?.getDetectedCameraIp()
                if (!scannedIp.isNullOrBlank() && !isValidIpv4(ipInput.text?.toString().orEmpty())) {
                    ipInput.setText(scannedIp)
                }
                if (isValidIpv4(ipInput.text?.toString().orEmpty())) refreshState(false)
            }
        }
        drawer?.addDrawerListener(listener)
        drawerListener = listener

        // Initial best-effort read (only when code + IP are already available).
        refreshState(false)
    }

    /**
     * Wires the RTSP path preset dropdown and the custom-path text input that
     * appears when the user picks "Custom…". Mirrors the PocketStream-Desktop
     * UX: picking a preset saves immediately; the custom field persists on
     * each text change (matching the per-keystroke pattern used elsewhere).
     */
    private fun setupCameraRtspPathDropdown(
        dropdown: MaterialAutoCompleteTextView,
        customLayout: TextInputLayout,
        customInput: TextInputEditText,
    ) {
        val customOption = getString(R.string.camera_rtsp_path_custom_option)
        val labels = CAMERA_PATH_PRESETS.map { it.first } + customOption
        dropdown.setAdapter(
            ArrayAdapter(requireContext(), android.R.layout.simple_list_item_1, labels)
        )

        // Reflect the persisted path: a known preset selects its row and hides the
        // custom field; anything else falls back to Custom… with the value populated.
        val currentPath = preferencesManager.getCameraRtspPath()
        val matchingPreset = CAMERA_PATH_PRESETS.firstOrNull { it.second == currentPath }
        if (matchingPreset != null) {
            dropdown.setText(matchingPreset.first, false)
            customLayout.visibility = View.GONE
        } else {
            dropdown.setText(customOption, false)
            customLayout.visibility = View.VISIBLE
            customInput.setText(currentPath)
        }

        dropdown.setOnItemClickListener { _, _, position, _ ->
            val isCustom = position == CAMERA_PATH_PRESETS.size
            if (isCustom) {
                customLayout.visibility = View.VISIBLE
                customInput.requestFocus()
                // Don't save yet — wait for the user to type something.
            } else {
                customLayout.visibility = View.GONE
                val path = CAMERA_PATH_PRESETS[position].second
                preferencesManager.saveCameraRtspPath(path)
                Log.d(TAG, "Camera RTSP path preset selected: $path")
                callbacks?.onSettingsChanged()
            }
        }

        customInput.bindAfterTextChanged { value ->
            if (value.isNotBlank()) {
                preferencesManager.saveCameraRtspPath(value)
                Log.d(TAG, "Camera RTSP path saved: $value")
                callbacks?.onSettingsChanged()
            }
        }
    }

    // ========== RTSP Server (output) ==========

    private fun setupRtspServerSection(view: View) {
        val rtspEnableSwitch = view.findViewById<SwitchMaterial>(R.id.rtspEnableSwitch)
        val rtspPortInput = view.findViewById<TextInputEditText>(R.id.rtspPortInput)
        val rtspTokenValue = view.findViewById<TextView>(R.id.rtspTokenValue)
        val regenerateTokenButton = view.findViewById<MaterialButton>(R.id.regenerateTokenButton)

        rtspEnableSwitch.isChecked = preferencesManager.isRtspEnabled()
        rtspPortInput.setText(preferencesManager.getRtspPort().toString())
        rtspTokenValue.text = "Stream Token: ${preferencesManager.getRtspToken()}"

        rtspEnableSwitch.setOnCheckedChangeListener { _, isChecked ->
            preferencesManager.setRtspEnabled(isChecked)
            Log.d(TAG, "RTSP server enabled: $isChecked")
            callbacks?.onSettingsChanged()
        }

        rtspPortInput.bindAfterTextChanged { value ->
            val port = value.toIntOrNull()
            if (port != null && port in 1..65535) {
                preferencesManager.saveRtspPort(port)
                Log.d(TAG, "RTSP port saved: $port")
            }
        }

        regenerateTokenButton.setOnClickListener {
            val newToken = preferencesManager.regenerateRtspToken()
            rtspTokenValue.text = "Stream Token: $newToken"
            Toast.makeText(
                requireContext(),
                getString(R.string.rtsp_token_regenerated),
                Toast.LENGTH_LONG,
            ).show()
            Log.d(TAG, "RTSP token regenerated")
        }
    }

    // ========== About ==========

    private fun setupAboutSection(view: View) {
        val versionText = view.findViewById<TextView>(R.id.aboutVersionText)
        val versionName = try {
            requireContext().packageManager
                .getPackageInfo(requireContext().packageName, 0)
                .versionName ?: "1.0"
        } catch (e: PackageManager.NameNotFoundException) {
            "1.0"
        }
        versionText.text = getString(R.string.about_app_version, versionName)

        view.findViewById<MaterialButton>(R.id.viewLicensesButton).setOnClickListener {
            showLicensesDialog()
        }
    }

    private fun showLicensesDialog() {
        val licenseText = """
            |PocketStream is open source software licensed under the GPL License.
            |
            |THIRD-PARTY LIBRARIES:
            |
            |LibVLC for Android
            |License: LGPL-2.1+
            |https://www.videolan.org/vlc/libvlc.html
            |
            |AndroidX Libraries
            |License: Apache 2.0
            |
            |Google Material Design
            |License: Apache 2.0
            |
            |Kotlin Coroutines
            |License: Apache 2.0
            |
            |ZXing ("Zebra Crossing") Core
            |License: Apache 2.0
            |https://github.com/zxing/zxing
            |
            |Full license details available at:
            |https://github.com/RustRunner/PocketStream
        """.trimMargin()

        AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.about_view_licenses))
            .setMessage(licenseText)
            .setPositiveButton("OK") { dialog, _ -> dialog.dismiss() }
            .show()
    }
}
