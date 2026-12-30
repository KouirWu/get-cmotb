package org.cmotb.capture

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.view.WindowCompat
import org.cmotb.capture.ui.CmotbRoot
import org.cmotb.capture.ui.theme.CmotbTheme

/**
 * Single-activity entry point. The capture engine lives in [CmotbApp]'s container, so rotating the
 * device (portrait <-> landscape) never interrupts an RTSP session or an active recording.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val container = (application as CmotbApp).container
        setContent {
            CmotbTheme {
                CmotbRoot(container)
            }
        }
    }
}
