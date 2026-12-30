package com.pocketstream.app

import com.pocketstream.app.BuildConfig
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.util.Log
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.view.animation.AlphaAnimation
import android.view.animation.Animation
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IVLCVout
import com.pocketstream.app.databinding.ActivityFullscreenVideoBinding
import com.pocketstream.app.ezviz.EzvizLegacyProtocol
import com.pocketstream.app.ezviz.ImagingModality
import com.pocketstream.app.media.MediaSaver
import com.pocketstream.app.stream.StreamSource
import com.pocketstream.app.stream.VlcOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.pocketstream.app.util.TimeUtils

/**
 * Fullscreen landscape video player activity.
 * Displays UDP video stream in immersive fullscreen mode.
 */
class FullscreenVideoActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "FullscreenVideoActivity"
        private const val STALE_THRESHOLD_MS = 3000L
        private const val HEALTH_CHECK_INTERVAL_MS = 500L
        private const val RTSP_RECONNECT_DELAY_MS = 2000L

        // Process-lifetime scope so a recording save started from onDestroy
        // completes even after the activity is gone. Uses only the
        // application context (via MediaSaver) — no activity reference.
        private val saveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    private lateinit var binding: ActivityFullscreenVideoBinding
    private val mediaSaver by lazy { MediaSaver(applicationContext) }
    private var libVLC: LibVLC? = null
    private var mediaPlayer: MediaPlayer? = null
    private var streamUrl: String? = null

    // Recording state
    private var isRecording = false
    private var recordingStartTime: Long = 0
    private var recordingFile: File? = null
    private var timerJob: Job? = null

    // Stream health monitoring
    private var healthCheckJob: Job? = null
    private var lastReadBytes: Long = 0
    private var staleSinceTimestamp: Long = 0

    // RTSP reconnection
    private var hasAttemptedReconnect = false

    // EZVIZ local day/night control (port 8000). These buttons only send control
    // commands on a separate TCP connection; the video player/recording is never touched.
    private lateinit var preferencesManager: PreferencesManager
    private var cameraHost: String? = null
    private var modalityBusy = false
    private var latencyHudJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Force landscape orientation
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE

        // Keep screen on during video playback
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        binding = ActivityFullscreenVideoBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Get stream URL from intent
        streamUrl = intent.getStringExtra(MainActivity.EXTRA_STREAM_URL)

        if (streamUrl == null) {
            Toast.makeText(this, "未提供视频流地址", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        // Setup fullscreen immersive mode
        setupFullscreenMode()

        // Setup back button
        binding.backButton.setOnClickListener {
            finish()
        }

        // Setup screenshot button
        binding.screenshotButton.setOnClickListener {
            takeScreenshot()
        }

        // Setup record button
        binding.recordButton.setOnClickListener {
            toggleRecording()
        }

        // EZVIZ local day/night modality buttons
        preferencesManager = PreferencesManager(this)
        cameraHost = runCatching { Uri.parse(streamUrl).host }.getOrNull()
        binding.modalityRgbButton.setOnClickListener { requestModality(ImagingModality.RGB) }
        binding.modalityNirButton.setOnClickListener { requestModality(ImagingModality.NIR) }
        binding.modalityAutoButton.setOnClickListener { requestModality(ImagingModality.AUTO) }
        // Long-press the status line to toggle the millisecond clock HUD used for
        // measuring real end-to-end preview latency (hold phone facing the camera).
        binding.modalityStatus.setOnLongClickListener {
            toggleLatencyHud()
            true
        }

        // Initialize video player
        initializePlayer()
    }

    /**
     * Requests a real day/night modality change on the camera's local port 8000
     * (NET_DVR_CAMERAPARAMCFG byte 72, written whole-record and verified by read-back).
     *
     * The call runs on a separate TCP connection in [Dispatchers.IO]. It does not stop,
     * pause or restart [mediaPlayer], so an active recording keeps the same RTSP session
     * and retains every real transition frame the camera outputs.
     */
    private fun requestModality(modality: ImagingModality) {
        if (modalityBusy) {
            Toast.makeText(this, "模式切换进行中", Toast.LENGTH_SHORT).show()
            return
        }
        val host = cameraHost
        if (host.isNullOrBlank()) {
            binding.modalityStatus.text = "萤石模式：无相机地址"
            return
        }
        val code = preferencesManager.getEzvizVerificationCode()
        if (code.isBlank()) {
            binding.modalityStatus.text = "萤石模式：请先在设置中填写验证码"
            Toast.makeText(this, getString(R.string.ezviz_code_required), Toast.LENGTH_LONG).show()
            return
        }
        modalityBusy = true
        setModalityButtonsEnabled(false)
        binding.modalityStatus.text = "萤石模式：正在切换到 ${modality.label}…"
        Log.i(TAG, "EZVIZ modality request ${modality.label} (mode=${modality.mode}) host=$host")
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val port = preferencesManager.getEzvizCommandPort()
                    val localIp = EzvizLegacyProtocol.resolveLocalIp(host, port)
                    EzvizLegacyProtocol.setDayNightMode(host, localIp, code, modality.mode, port)
                }
            }
            modalityBusy = false
            setModalityButtonsEnabled(true)
            result.onSuccess { readback ->
                val actual = ImagingModality.values().firstOrNull { it.mode == readback }
                binding.modalityStatus.text = "萤石模式：${actual?.label ?: readback}（回读 $readback）"
                Log.i(TAG, "EZVIZ modality ${modality.label} verified by read-back: mode=$readback")
                Toast.makeText(
                    this@FullscreenVideoActivity,
                    "相机模式：${actual?.label ?: readback}（已回读校验）",
                    Toast.LENGTH_SHORT
                ).show()
            }.onFailure { e ->
                binding.modalityStatus.text = "萤石模式：切换失败 — ${e.message}"
                Log.e(TAG, "EZVIZ modality ${modality.label} failed", e)
                Toast.makeText(
                    this@FullscreenVideoActivity,
                    "模式切换失败：${e.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun toggleLatencyHud() {
        if (latencyHudJob != null) {
            latencyHudJob?.cancel()
            latencyHudJob = null
            binding.latencyHud.visibility = View.GONE
            return
        }
        binding.latencyHud.visibility = View.VISIBLE
        latencyHudJob = lifecycleScope.launch {
            val formatter = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
            while (true) {
                binding.latencyHud.text = "时间 " + formatter.format(Date())
                delay(16)
            }
        }
    }

    private fun setModalityButtonsEnabled(enabled: Boolean) {
        binding.modalityRgbButton.isEnabled = enabled
        binding.modalityNirButton.isEnabled = enabled
        binding.modalityAutoButton.isEnabled = enabled
    }

    /**
     * Takes a screenshot of the current video frame using PixelCopy API.
     * PixelCopy is required for SurfaceView content capture.
     */
    private fun takeScreenshot() {
        try {
            val surfaceView = binding.fullscreenPlayerView

            // Check if surface is valid
            if (!surfaceView.holder.surface.isValid) {
                Toast.makeText(this, "视频画面尚未就绪", Toast.LENGTH_SHORT).show()
                return
            }

            // Create bitmap with SurfaceView dimensions
            val bitmap = Bitmap.createBitmap(
                surfaceView.width,
                surfaceView.height,
                Bitmap.Config.ARGB_8888
            )

            // Define the source rect (entire surface)
            val srcRect = Rect(0, 0, surfaceView.width, surfaceView.height)

            // Use PixelCopy to capture the SurfaceView content
            PixelCopy.request(
                surfaceView,
                srcRect,
                bitmap,
                { copyResult ->
                    if (copyResult == PixelCopy.SUCCESS) {
                        lifecycleScope.launch {
                            saveScreenshot(bitmap)
                        }
                    } else {
                        bitmap.recycle()
                        runOnUiThread {
                            val errorMsg = when (copyResult) {
                                PixelCopy.ERROR_UNKNOWN -> "Unknown error"
                                PixelCopy.ERROR_TIMEOUT -> "Timeout"
                                PixelCopy.ERROR_SOURCE_NO_DATA -> "No video data"
                                PixelCopy.ERROR_SOURCE_INVALID -> "Invalid source"
                                PixelCopy.ERROR_DESTINATION_INVALID -> "Invalid destination"
                                else -> "Error code: $copyResult"
                            }
                            Toast.makeText(this, "截图失败：$errorMsg", Toast.LENGTH_SHORT).show()
                            Log.e(TAG, "PixelCopy failed: $errorMsg")
                        }
                    }
                },
                Handler(Looper.getMainLooper())
            )

        } catch (e: Exception) {
            Log.e(TAG, "Error taking screenshot", e)
            Toast.makeText(this, "截图失败：${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Saves a captured frame via [MediaSaver] and reports the outcome.
     */
    private suspend fun saveScreenshot(bitmap: Bitmap) {
        val filename = "PS_Screenshot_${TimeUtils.generateTimestamp()}.jpg"
        val result = mediaSaver.saveScreenshot(bitmap, filename)
        bitmap.recycle()
        result.onSuccess { path ->
            Toast.makeText(this, "截图已保存到 $path", Toast.LENGTH_LONG).show()
        }.onFailure { e ->
            Toast.makeText(this, "保存截图失败：${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Toggles recording on/off.
     */
    private fun toggleRecording() {
        if (isRecording) {
            stopRecording()
        } else {
            startRecording()
        }
    }

    /**
     * Starts recording the video stream to an MP4 file.
     * Records to app's cache directory first, then copies to MediaStore when done.
     */
    private fun startRecording() {
        if (isRecording) {
            Log.w(TAG, "Already recording")
            return
        }

        try {
            // Use app's cache directory for recording (no permission needed)
            val cacheDir = File(cacheDir, "recordings")
            cacheDir.mkdirs()

            // Generate filename with timestamp
            val timestamp = TimeUtils.generateTimestamp()
            val filename = "PS_Recording_$timestamp.mp4"
            recordingFile = File(cacheDir, filename)

            val outputPath = recordingFile!!.absolutePath
            Log.d(TAG, "Starting recording to: $outputPath")

            // Stop current playback
            mediaPlayer?.stop()

            // Create new media with recording options
            val media = Media(libVLC, Uri.parse(streamUrl!!))

            media.addOption(VlcOptions.Media.soutRecord(outputPath))
            media.addOption(VlcOptions.Media.SOUT_KEEP)
            VlcOptions.Media.addLowLatency(media)

            mediaPlayer?.media = media
            media.release()

            // Start playback (which also starts recording)
            mediaPlayer?.play()

            // Update state
            isRecording = true
            recordingStartTime = System.currentTimeMillis()

            // Update UI
            updateRecordingUI(true)
            startRecordingTimer()

            Toast.makeText(this, "开始录制", Toast.LENGTH_SHORT).show()
            Log.i(TAG, "Recording started: $filename")

        } catch (e: Exception) {
            Log.e(TAG, "Error starting recording", e)
            Toast.makeText(this, "开始录制失败：${e.message}", Toast.LENGTH_LONG).show()
            isRecording = false
        }
    }

    /**
     * Stops recording and saves the file to MediaStore.
     * @param restartPlayback If true, restarts normal playback after stopping recording.
     *                        Pass false when called from onDestroy to avoid playing on a destroyed surface.
     */
    private fun stopRecording(restartPlayback: Boolean = true) {
        if (!isRecording) {
            Log.w(TAG, "Not currently recording")
            return
        }

        try {
            Log.d(TAG, "Stopping recording (restartPlayback=$restartPlayback)")

            // Stop timer
            stopRecordingTimer()

            // Stop playback to finalize recording
            mediaPlayer?.stop()

            // Restart normal playback only if the activity is still alive
            if (restartPlayback) {
                val media = Media(libVLC, Uri.parse(streamUrl!!))
                VlcOptions.Media.addLowLatency(media)
                mediaPlayer?.media = media
                media.release()
                mediaPlayer?.play()
            }

            // Update state
            isRecording = false

            // Update UI
            updateRecordingUI(false)

            // mediaPlayer.stop() above finalized the MP4 muxer, so the copy
            // reads a complete file even if the player is released right
            // after (the onDestroy path). saveScope + application context
            // let the save outlive the activity without leaking it.
            val tempFile = recordingFile
            recordingFile = null
            if (tempFile != null && tempFile.exists()) {
                val appContext = applicationContext
                saveScope.launch {
                    val result = mediaSaver.saveRecording(tempFile, tempFile.name)
                    withContext(Dispatchers.Main) {
                        result.onSuccess { path ->
                            Toast.makeText(appContext, "录像已保存到 $path", Toast.LENGTH_LONG).show()
                        }.onFailure { e ->
                            Toast.makeText(appContext, "保存录像失败：${e.message}", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            } else {
                Toast.makeText(this, "未找到录像文件", Toast.LENGTH_SHORT).show()
            }

        } catch (e: Exception) {
            Log.e(TAG, "Error stopping recording", e)
            Toast.makeText(this, "停止录制出错：${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Starts the recording timer that updates the UI every second.
     */
    private fun startRecordingTimer() {
        timerJob = lifecycleScope.launch {
            while (isRecording) {
                val elapsedSeconds = (System.currentTimeMillis() - recordingStartTime) / 1000

                withContext(Dispatchers.Main) {
                    binding.recordingTimer.text = TimeUtils.formatUptime(elapsedSeconds)
                }

                delay(1000)
            }
        }
    }

    /**
     * Stops the recording timer.
     */
    private fun stopRecordingTimer() {
        timerJob?.cancel()
        timerJob = null
    }

    /**
     * Updates the UI to reflect recording state.
     */
    private fun updateRecordingUI(recording: Boolean) {
        if (recording) {
            binding.recordingIndicator.visibility = View.VISIBLE
            binding.recordButton.text = getString(R.string.record_stop)
            binding.recordButton.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.recording_button_active)
            )

            // Start blinking animation for recording dot
            startRecordingDotAnimation()
        } else {
            binding.recordingIndicator.visibility = View.GONE
            binding.recordButton.text = getString(R.string.record_start)
            binding.recordButton.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.recording_button_inactive)
            )
            binding.recordingTimer.text = "00:00"

            // Stop animation
            stopRecordingDotAnimation()
        }
    }

    /**
     * Starts blinking animation for the recording dot.
     */
    private fun startRecordingDotAnimation() {
        val animation = AlphaAnimation(1.0f, 0.3f).apply {
            duration = 500
            repeatMode = Animation.REVERSE
            repeatCount = Animation.INFINITE
        }
        binding.recordingDot.startAnimation(animation)
    }

    /**
     * Stops the recording dot animation.
     */
    private fun stopRecordingDotAnimation() {
        binding.recordingDot.clearAnimation()
    }

    private fun startStreamHealthMonitor() {
        healthCheckJob?.cancel()
        lastReadBytes = 0
        staleSinceTimestamp = 0
        healthCheckJob = lifecycleScope.launch {
            while (true) {
                val currentBytes = mediaPlayer?.media?.stats?.readBytes?.toLong() ?: 0L
                withContext(Dispatchers.Main) {
                    if (lastReadBytes == 0L && currentBytes == 0L) {
                        // Stats not yet available — skip to avoid false stale at startup
                    } else if (currentBytes > lastReadBytes) {
                        staleSinceTimestamp = 0
                        updateStaleUI(false, 0)
                    } else if (lastReadBytes > 0L) {
                        val now = System.currentTimeMillis()
                        if (staleSinceTimestamp == 0L) {
                            staleSinceTimestamp = now
                        }
                        val staleDurationMs = now - staleSinceTimestamp
                        if (staleDurationMs >= STALE_THRESHOLD_MS) {
                            updateStaleUI(true, staleDurationMs / 1000)
                        }
                    }
                    Unit
                }
                lastReadBytes = currentBytes
                delay(HEALTH_CHECK_INTERVAL_MS)
            }
        }
    }

    private fun stopStreamHealthMonitor() {
        healthCheckJob?.cancel()
        healthCheckJob = null
        lastReadBytes = 0
        staleSinceTimestamp = 0
        updateStaleUI(false, 0)
    }

    private fun updateStaleUI(stale: Boolean, seconds: Long) {
        if (stale) {
            binding.staleIndicator.text = "信号中断 ${seconds}s"
            binding.staleIndicator.visibility = View.VISIBLE
        } else {
            binding.staleIndicator.visibility = View.GONE
        }
    }

    /**
     * Sets up immersive fullscreen mode with hidden system bars.
     */
    private fun setupFullscreenMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val windowInsetsController = WindowCompat.getInsetsController(window, window.decorView)

        windowInsetsController?.apply {
            // Hide both status and navigation bars
            hide(WindowInsetsCompat.Type.systemBars())
            // Set immersive sticky mode so bars reappear on swipe
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    /**
     * Initializes and starts the LibVLC player.
     */
    private fun initializePlayer() {
        Log.d(TAG, "Initializing fullscreen LibVLC player for: ${StreamSource.redactUrl(streamUrl ?: "")}")

        val protocol = StreamSource.protocolOf(streamUrl ?: "")
        val isRtspInput = protocol == StreamSource.Protocol.RTSP

        lifecycleScope.launch {
            try {
                binding.loadingText.text = "正在连接视频流…"
                binding.loadingText.visibility = View.VISIBLE

                // LibVLC construction loads native libraries and can block;
                // keep it off the main thread.
                libVLC = withContext(Dispatchers.IO) {
                    LibVLC(
                        this@FullscreenVideoActivity,
                        VlcOptions.forPlayer(protocol, BuildConfig.DEBUG),
                    )
                }
                Log.d(TAG, "LibVLC initialized")

                // Create MediaPlayer
                mediaPlayer = MediaPlayer(libVLC).apply {
                    val player = this

                    // Set event listener
                    setEventListener { event ->
                        when (event.type) {
                            MediaPlayer.Event.Opening -> {
                                runOnUiThread {
                                    binding.loadingText.visibility = View.VISIBLE
                                    binding.loadingText.text = "正在连接视频流…"
                                    Log.d(TAG, "LibVLC: Opening stream")
                                }
                            }
                            MediaPlayer.Event.Buffering -> {
                                runOnUiThread {
                                    if (event.buffering < 100f) {
                                        binding.loadingText.visibility = View.VISIBLE
                                        binding.loadingText.text = "缓冲中… ${event.buffering.toInt()}%"
                                        Log.d(TAG, "LibVLC: Buffering ${event.buffering}%")
                                    } else {
                                        // Buffering complete, hide the text
                                        binding.loadingText.visibility = View.GONE
                                        staleSinceTimestamp = 0
                                        updateStaleUI(false, 0)
                                        Log.d(TAG, "LibVLC: Buffering complete (100%)")
                                    }
                                }
                            }
                            MediaPlayer.Event.Playing -> {
                                runOnUiThread {
                                    binding.loadingText.visibility = View.GONE
                                    hasAttemptedReconnect = false
                                    startStreamHealthMonitor()
                                    Log.i(TAG, "LibVLC: Fullscreen stream ready")
                                }
                            }
                            MediaPlayer.Event.Stopped -> {
                                runOnUiThread {
                                    binding.loadingText.visibility = View.VISIBLE
                                    binding.loadingText.text = "视频流已结束"
                                    stopStreamHealthMonitor()
                                    Log.d(TAG, "LibVLC: Stream stopped")
                                }
                            }
                            MediaPlayer.Event.EncounteredError -> {
                                runOnUiThread {
                                    Log.e(TAG, "LibVLC: Encountered error")
                                    stopStreamHealthMonitor()

                                    if (isRtspInput && !hasAttemptedReconnect) {
                                        hasAttemptedReconnect = true
                                        binding.loadingText.visibility = View.VISIBLE
                                        binding.loadingText.text = "正在重连…"
                                        Log.i(TAG, "RTSP error - attempting reconnect in ${RTSP_RECONNECT_DELAY_MS}ms")

                                        lifecycleScope.launch {
                                            delay(RTSP_RECONNECT_DELAY_MS)
                                            try {
                                                mediaPlayer?.stop()
                                                val media = Media(libVLC, Uri.parse(streamUrl!!))
                                                VlcOptions.Media.addLowLatency(media)
                                                mediaPlayer?.media = media
                                                media.release()
                                                mediaPlayer?.play()
                                                Log.i(TAG, "RTSP reconnect attempt started")
                                            } catch (e: Exception) {
                                                Log.e(TAG, "RTSP reconnect failed", e)
                                                binding.loadingText.text = "视频流错误"
                                                binding.staleIndicator.text = "信号中断"
                                                binding.staleIndicator.visibility = View.VISIBLE
                                            }
                                        }
                                    } else {
                                        binding.loadingText.visibility = View.VISIBLE
                                        binding.loadingText.text = "视频流错误"
                                        binding.staleIndicator.text = "信号中断"
                                        binding.staleIndicator.visibility = View.VISIBLE

                                        Toast.makeText(
                                            this@FullscreenVideoActivity,
                                            "视频流发生错误",
                                            Toast.LENGTH_LONG
                                        ).show()
                                    }
                                }
                            }
                            MediaPlayer.Event.Vout -> {
                                Log.d(TAG, "LibVLC: Video output event - vout count: ${event.voutCount}")
                            }
                            else -> {
                                Log.d(TAG, "LibVLC event: ${event.type}")
                            }
                        }
                    }

                    // Wait for SurfaceView to be ready before attaching
                    binding.fullscreenPlayerView.holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            Log.d(TAG, "Fullscreen SurfaceView created, attaching LibVLC output")
                            val vout: IVLCVout = player.vlcVout
                            if (!vout.areViewsAttached()) {
                                vout.setVideoView(binding.fullscreenPlayerView)
                                vout.attachViews()
                                Log.d(TAG, "LibVLC: Fullscreen video output attached")
                            }
                        }

                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                            Log.d(TAG, "Fullscreen SurfaceView changed: ${width}x${height}")
                            player.vlcVout.setWindowSize(width, height)
                        }

                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            Log.d(TAG, "Fullscreen SurfaceView destroyed")
                        }
                    })

                    // If surface already exists, attach immediately. The
                    // SurfaceHolder callback above won't fire retroactively
                    // for an already-created surface, so the window size must
                    // be set here too — without it VLC doesn't know the
                    // surface dimensions and anchors the video top-left
                    // instead of centering it.
                    if (binding.fullscreenPlayerView.holder.surface.isValid) {
                        val vout: IVLCVout = vlcVout
                        if (!vout.areViewsAttached()) {
                            Log.d(TAG, "Fullscreen surface already valid, attaching LibVLC output now")
                            vout.setVideoView(binding.fullscreenPlayerView)
                            vout.attachViews()
                            vout.setWindowSize(
                                binding.fullscreenPlayerView.width,
                                binding.fullscreenPlayerView.height,
                            )
                        }
                    }

                    // Create media and start playback
                    val media = Media(libVLC, Uri.parse(streamUrl!!))
                    VlcOptions.Media.addLowLatency(media)
                    this.media = media
                    media.release()

                    play()
                }

                Log.i(TAG, "LibVLC fullscreen player started")

            } catch (e: Exception) {
                Log.e(TAG, "Error initializing fullscreen LibVLC player", e)
                binding.loadingText.visibility = View.VISIBLE
                binding.loadingText.text = "错误：${e.message}"
                Toast.makeText(
                    this@FullscreenVideoActivity,
                    "播放器初始化失败：${e.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    override fun onPause() {
        super.onPause()
        // Don't pause if recording - allow background operation
        if (!isRecording) {
            stopStreamHealthMonitor()
            mediaPlayer?.pause()
        }
    }

    override fun onResume() {
        super.onResume()
        mediaPlayer?.play()
        startStreamHealthMonitor()
    }

    override fun onDestroy() {
        // Stop recording if active before destroying — don't restart playback
        // since the surface and player are about to be released
        if (isRecording) {
            stopRecording(restartPlayback = false)
        }
        stopStreamHealthMonitor()

        super.onDestroy()
        mediaPlayer?.apply {
            vlcVout.detachViews()
            release()
        }
        mediaPlayer = null
        libVLC?.release()
        libVLC = null
        Log.d(TAG, "Fullscreen LibVLC player released")
    }
}
