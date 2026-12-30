package org.cmotb.capture.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Build
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import org.cmotb.capture.AppContainer
import org.cmotb.capture.service.CaptureForegroundService

enum class AppTab(val label: String, val glyph: String) {
    PREVIEW("预览", "▶"),
    AUTO("自动切换", "⇄"),
    HISTORY("历史", "▤"),
    SETTINGS("设置", "⚙"),
    DIAGNOSTICS("诊断", "✚"),
}

/**
 * App shell: five bottom tabs (+ Discovery / Diagnostics sub-screens), foreground-service lifecycle
 * that mirrors [org.cmotb.capture.streaming.CaptureEngine]'s recording state, keep-screen-on while
 * recording, and the Android 13+ notification permission request.
 */
@Composable
fun CmotbRoot(container: AppContainer) {
    val state by container.engine.state.collectAsState()
    val settings by container.settingsRepo.state.collectAsState()
    val context = LocalContext.current
    val view = LocalView.current
    var tabName by rememberSaveable { mutableStateOf(AppTab.PREVIEW.name) }
    var sub by rememberSaveable { mutableStateOf("") } // "" | "diagnostics" | "discovery"
    val tab = runCatching { AppTab.valueOf(tabName) }.getOrDefault(AppTab.PREVIEW)
    val recordingActive = state.recording.active

    // Foreground service (dataSync + notification) mirrors the recording state. Starting it when a
    // recording request is accepted keeps the process alive in the background; stopping it on
    // finalize lets the service tear down quietly.
    LaunchedEffect(recordingActive) {
        runCatching {
            if (recordingActive) CaptureForegroundService.start(context) else CaptureForegroundService.stop(context)
        }
    }

    // Keep the screen on only while a recording is active (waiting-for-IDR included).
    DisposableEffect(recordingActive) {
        val window = view.context.findActivity()?.window
        if (window != null) {
            runCatching {
                if (recordingActive) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }
        onDispose {
            if (recordingActive) runCatching { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        }
    }

    // Android 13+ notification permission (needed for the foreground-service notification).
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        container.log.info("ui", "POST_NOTIFICATIONS granted=$granted")
    }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33) {
            val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            if (!granted) runCatching { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
        }
    }

    BackHandler(enabled = sub.isNotEmpty() || tab != AppTab.PREVIEW) {
        if (sub.isNotEmpty()) sub = "" else tabName = AppTab.PREVIEW.name
    }

    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        Box(Modifier.weight(1f)) {
            when {
                sub == "discovery" -> DiscoveryScreen(
                    container = container,
                    state = state,
                    onApply = { host ->
                        val old = container.settingsRepo.state.value.cameraIp
                        container.settingsRepo.update { it.copy(cameraIp = host) }
                        container.log.info("discovery", "operator applied discovered host=$host (was $old)")
                        sub = ""
                    },
                    onBack = { sub = "" },
                )

                sub == "diagnostics" -> DiagnosticsScreen(container = container, state = state, onBack = { sub = "" })

                tab == AppTab.PREVIEW -> PreviewScreen(
                    state = state,
                    engine = container.engine,
                    settings = settings,
                    onOpenAuto = { tabName = AppTab.AUTO.name; sub = "" },
                    onOpenSettings = { tabName = AppTab.SETTINGS.name; sub = "" },
                    onOpenDiagnostics = { sub = "diagnostics" },
                    onOpenDiscovery = { sub = "discovery" },
                )

                tab == AppTab.AUTO -> AutoSwitchScreen(container.settingsRepo, container.controller)

                tab == AppTab.HISTORY -> HistoryScreen(container, state)

                tab == AppTab.SETTINGS -> SettingsScreen(
                    settingsRepo = container.settingsRepo,
                    state = state,
                    onOpenDiscovery = { sub = "discovery" },
                )

                else -> DiagnosticsScreen(container = container, state = state, onBack = { tabName = AppTab.PREVIEW.name })
            }
        }
        NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceVariant) {
            AppTab.entries.forEach { t ->
                NavigationBarItem(
                    selected = tab == t && sub.isEmpty(),
                    onClick = { tabName = t.name; sub = "" },
                    icon = { Text(t.glyph, fontSize = 16.sp, fontWeight = FontWeight.Bold) },
                    label = { Text(t.label, fontSize = 10.sp, maxLines = 1) },
                    alwaysShowLabel = true,
                )
            }
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
