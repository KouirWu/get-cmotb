package com.pocketstream.app

import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.WindowManager
import android.view.animation.AlphaAnimation
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import com.pocketstream.app.databinding.ActivityFullscreenVideoBinding
import com.pocketstream.app.ezviz.EzvizLegacyProtocol
import com.pocketstream.app.ezviz.EzvizPtzSession
import com.pocketstream.app.ezviz.ImagingModality
import com.pocketstream.app.ezviz.PtzDirection
import com.pocketstream.app.media.MediaSaver
import com.pocketstream.app.stream.StreamSource
import com.pocketstream.app.util.TimeUtils
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Hardware-decoded fullscreen preview + recording.
 *
 * Preview: Media3/ExoPlayer -> MediaCodec hardware decoder.
 * Recording (default): RTP tap on the same local RTSP connection, stream-copied
 *   into MP4 via MediaMuxer (no second camera session, no LibVLC).
 * Recording (fallback setting): headless LibVLC stream-copy on a second RTSP
 *   connection; preview stays on Media3 hardware decode.
 */
class HardwareFullscreenActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "HardwareFullscreen"
        private const val RTSP_RECONNECT_DELAY_MS = 2000L
        private const val PTZ_MAX_PRESS_MS = 5000L
        private val saveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    private lateinit var binding: ActivityFullscreenVideoBinding
    private val mediaSaver by lazy { MediaSaver(applicationContext) }
    private var streamUrl: String? = null
    private var proxy: RtspSdpProxy? = null
    private var exoPlayer: ExoPlayer? = null

    private var firstFrameRendered = false
    private var hasAttemptedReconnect = false
    private var videoWidth = 1920
    private var videoHeight = 1080

    private lateinit var preferencesManager: PreferencesManager
    private var cameraHost: String? = null
    private var modalityBusy = false
    private var latencyHudJob: Job? = null

    // PTZ press-and-hold state. Each press owns one sequential IO coroutine so START and STOP
    // can never interleave; release/auto-stop/lifecycle only complete a signal.
    private val ptzScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ptzActivePresses = ConcurrentHashMap.newKeySet<PtzPress>()
    @Volatile private var ptzHeldDirection: PtzDirection? = null
    private var ptzSession: EzvizPtzSession? = null
    private val ptzSessionLock = Any()

    private class PtzPress(
        val direction: PtzDirection,
        val speed: Int,
        val label: String,
    ) {
        val releaseSignal = CompletableDeferred<Unit>()
        @Volatile var stopReason: String? = null
        @Volatile var motorStarted: Boolean = false
        var session: EzvizPtzSession? = null
        var lifecycleJob: Job? = null
    }

    private var isRecording = false
    private var recordingUsingVlc = false
    private var recordingStartTime = 0L
    private var recordingFile: File? = null
    private var timerJob: Job? = null
    private var vlcRecorder: VlcStreamRecorder? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityFullscreenVideoBinding.inflate(layoutInflater)
        setContentView(binding.root)

        streamUrl = intent.getStringExtra(MainActivity.EXTRA_STREAM_URL)
        if (streamUrl.isNullOrBlank()) {
            Toast.makeText(this, "未提供视频流地址", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        setupFullscreenMode()

        preferencesManager = PreferencesManager(this)
        cameraHost = runCatching { Uri.parse(streamUrl).host }.getOrNull()

        binding.backButton.setOnClickListener { finish() }
        binding.screenshotButton.setOnClickListener { takeScreenshot() }
        binding.recordButton.setOnClickListener { toggleRecording() }
        binding.modalityRgbButton.setOnClickListener { requestModality(ImagingModality.RGB) }
        binding.modalityNirButton.setOnClickListener { requestModality(ImagingModality.NIR) }
        binding.modalityAutoButton.setOnClickListener { requestModality(ImagingModality.AUTO) }
        setupPtzPad()
        binding.modalityStatus.setOnLongClickListener {
            toggleLatencyHud()
            true
        }

        // Start the local SDP-rewriting proxy once; reconnects reuse it.
        val proxyPort = startProxy()
        if (proxyPort == null) {
            binding.loadingText.text = "本地 SDP 代理启动失败"
            binding.loadingText.visibility = View.VISIBLE
            return
        }
        startPlayer(proxyPort)
    }

    private fun startProxy(): Int? {
        val existing = proxy
        if (existing != null && existing.port > 0) return existing.port
        return runCatching {
            val original = Uri.parse(streamUrl)
            val host = original.host ?: error("missing host")
            val port = if (original.port > 0) original.port else 554
            val path = original.path ?: "/"
            val p = RtspSdpProxy(host, port, original.userInfo, path)
            p.start()
            proxy = p
            p.port
        }.onFailure { Log.e(TAG, "proxy start failed", it) }.getOrNull()
    }

    private fun buildLocalUrl(proxyPort: Int): String {
        val original = Uri.parse(streamUrl)
        return Uri.Builder()
            .scheme("rtsp")
            .encodedAuthority((original.userInfo?.let { "$it@" } ?: "") + "127.0.0.1:$proxyPort")
            .encodedPath(original.path ?: "/h264_stream")
            .build().toString()
    }

    private fun startPlayer(proxyPort: Int) {
        binding.loadingText.text = "正在连接视频流…"
        binding.loadingText.visibility = View.VISIBLE
        firstFrameRendered = false

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(200, 1000, 100, 100)
            .build()
        val renderersFactory = DefaultRenderersFactory(this).setEnableDecoderFallback(true)
        val trackSelector = DefaultTrackSelector(this).apply {
            // Video-only monitoring: avoid audio renderer/clock adding latency.
            setParameters(buildUponParameters().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build())
        }
        val exo = ExoPlayer.Builder(this, renderersFactory)
            .setLoadControl(loadControl)
            .setTrackSelector(trackSelector)
            .build()
        exoPlayer = exo

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_BUFFERING -> if (!firstFrameRendered) {
                        binding.loadingText.text = "正在缓冲…"
                        binding.loadingText.visibility = View.VISIBLE
                    }
                    Player.STATE_READY -> if (firstFrameRendered) {
                        binding.loadingText.visibility = View.GONE
                        hasAttemptedReconnect = false
                    }
                    Player.STATE_ENDED -> {
                        binding.loadingText.text = "视频流已结束"
                        binding.loadingText.visibility = View.VISIBLE
                    }
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                videoWidth = videoSize.width
                videoHeight = videoSize.height
                fitSurface(videoSize.width, videoSize.height)
            }

            override fun onRenderedFirstFrame() {
                firstFrameRendered = true
                binding.loadingText.visibility = View.GONE
                Log.i(TAG, "first frame rendered")
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.e(TAG, "playback error code=${error.errorCodeName} msg=${error.message}", error)
                binding.loadingText.text = "视频流错误：${error.errorCodeName}"
                binding.loadingText.visibility = View.VISIBLE
                if (!hasAttemptedReconnect) {
                    hasAttemptedReconnect = true
                    lifecycleScope.launch {
                        delay(RTSP_RECONNECT_DELAY_MS)
                        val port = proxy?.port
                        if (port != null && port > 0 && !isDestroyed) {
                            Log.i(TAG, "reconnecting player")
                            exoPlayer?.release()
                            exoPlayer = null
                            startPlayer(port)
                        }
                    }
                } else {
                    Toast.makeText(this@HardwareFullscreenActivity, "视频流错误", Toast.LENGTH_LONG).show()
                }
            }
        })
        exo.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                Log.i(TAG, "video decoder initialized: $decoderName")
            }
        })

        exo.setVideoSurfaceView(binding.fullscreenPlayerView)
        val mediaSource = RtspMediaSource.Factory()
            .setForceUseRtpTcp(true)
            .createMediaSource(MediaItem.fromUri(buildLocalUrl(proxyPort)))
        exo.setMediaSource(mediaSource)
        exo.prepare()
        exo.play()
        Log.i(TAG, "player started via local proxy port=$proxyPort host=${cameraHost ?: "?"}")
    }

    private fun fitSurface(videoW: Int, videoH: Int) {
        if (videoW <= 0 || videoH <= 0) return
        binding.fullscreenPlayerView.post {
            val pw = binding.root.width.toFloat()
            val ph = binding.root.height.toFloat()
            if (pw <= 0f || ph <= 0f) return@post
            val scale = minOf(pw / videoW, ph / videoH)
            val lp = binding.fullscreenPlayerView.layoutParams
            lp.width = (videoW * scale).toInt()
            lp.height = (videoH * scale).toInt()
            binding.fullscreenPlayerView.layoutParams = lp
        }
    }

    private fun setupFullscreenMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView)?.apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    // ========== Recording ==========

    private fun toggleRecording() {
        if (isRecording) stopRecording() else startRecording()
    }

    private fun startRecording() {
        val useVlc = preferencesManager.useVlcRecording()
        val dir = File(cacheDir, "recordings").apply { mkdirs() }
        val filename = "PS_Recording_${TimeUtils.generateTimestamp()}.mp4"
        val file = File(dir, filename)
        var ok = false
        if (useVlc) {
            val recorder = VlcStreamRecorder(applicationContext)
            ok = recorder.start(streamUrl!!, file.absolutePath)
            if (ok) vlcRecorder = recorder else recorder.stop()
        } else {
            val p = proxy
            ok = p != null && p.startRecording(file, videoWidth, videoHeight)
        }
        if (!ok) {
            runCatching { file.delete() }
            Toast.makeText(this, "开始录制失败", Toast.LENGTH_LONG).show()
            Log.e(TAG, "start recording failed (vlc=$useVlc)")
            return
        }
        recordingFile = file
        recordingUsingVlc = useVlc
        isRecording = true
        recordingStartTime = System.currentTimeMillis()
        updateRecordingUI(true)
        startRecordingTimer()
        val engine = if (useVlc) "VLC 兼容" else "硬解直录"
        Toast.makeText(this, "开始录制（$engine）", Toast.LENGTH_SHORT).show()
        Log.i(TAG, "recording started engine=$engine file=$filename")
    }

    private fun stopRecording() {
        if (!isRecording) return
        isRecording = false
        stopRecordingTimer()
        updateRecordingUI(false)
        val tempFile = recordingFile
        recordingFile = null
        val useVlc = recordingUsingVlc
        val vlcRef = vlcRecorder
        vlcRecorder = null
        val proxyRef = proxy
        val appContext = applicationContext
        Log.i(TAG, "recording stopping engine=${if (useVlc) "vlc" else "hardware"}")
        saveScope.launch {
            val finalized: File? = withContext(Dispatchers.IO) {
                if (useVlc) {
                    vlcRef?.stop()
                    tempFile?.takeIf { it.exists() && it.length() > 0 }
                } else {
                    proxyRef?.stopRecording()
                }
            }
            if (finalized == null || !finalized.exists() || finalized.length() == 0L) {
                runCatching { tempFile?.delete() }
                withContext(Dispatchers.Main) {
                    Toast.makeText(appContext, "录像失败：未写入视频帧", Toast.LENGTH_LONG).show()
                }
                return@launch
            }
            val result = mediaSaver.saveRecording(finalized, finalized.name)
            withContext(Dispatchers.Main) {
                result.onSuccess { path ->
                    Toast.makeText(appContext, "录像已保存到 $path", Toast.LENGTH_LONG).show()
                }.onFailure { e ->
                    Toast.makeText(appContext, "保存录像失败：${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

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

    private fun stopRecordingTimer() {
        timerJob?.cancel()
        timerJob = null
    }

    private fun updateRecordingUI(recording: Boolean) {
        if (recording) {
            binding.recordingIndicator.visibility = View.VISIBLE
            binding.recordButton.text = getString(R.string.record_stop)
            binding.recordButton.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.recording_button_active)
            )
            val animation = AlphaAnimation(1.0f, 0.3f).apply {
                duration = 500
                repeatMode = android.view.animation.Animation.REVERSE
                repeatCount = android.view.animation.Animation.INFINITE
            }
            binding.recordingDot.startAnimation(animation)
        } else {
            binding.recordingIndicator.visibility = View.GONE
            binding.recordButton.text = getString(R.string.record_start)
            binding.recordButton.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.recording_button_inactive)
            )
            binding.recordingTimer.text = "00:00"
            binding.recordingDot.clearAnimation()
        }
    }

    // ========== Screenshot ==========

    private fun takeScreenshot() {
        val surfaceView = binding.fullscreenPlayerView
        if (!surfaceView.holder.surface.isValid) {
            Toast.makeText(this, "视频画面尚未就绪", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val bitmap = Bitmap.createBitmap(surfaceView.width, surfaceView.height, Bitmap.Config.ARGB_8888)
            val srcRect = Rect(0, 0, surfaceView.width, surfaceView.height)
            PixelCopy.request(surfaceView, srcRect, bitmap, { result ->
                if (result == PixelCopy.SUCCESS) {
                    lifecycleScope.launch {
                        val filename = "PS_Screenshot_${TimeUtils.generateTimestamp()}.jpg"
                        val save = mediaSaver.saveScreenshot(bitmap, filename)
                        bitmap.recycle()
                        save.onSuccess { path ->
                            Toast.makeText(this@HardwareFullscreenActivity, "截图已保存到 $path", Toast.LENGTH_LONG).show()
                        }.onFailure { e ->
                            Toast.makeText(this@HardwareFullscreenActivity, "保存截图失败：${e.message}", Toast.LENGTH_SHORT).show()
                        }
                    }
                } else {
                    bitmap.recycle()
                    Toast.makeText(this, "截图失败（$result）", Toast.LENGTH_SHORT).show()
                }
            }, Handler(Looper.getMainLooper()))
        } catch (e: Exception) {
            Log.e(TAG, "screenshot failed", e)
            Toast.makeText(this, "截图失败：${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    // ========== EZVIZ day/night modality ==========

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
                    this@HardwareFullscreenActivity,
                    "相机模式：${actual?.label ?: readback}（已回读校验）",
                    Toast.LENGTH_SHORT
                ).show()
            }.onFailure { e ->
                binding.modalityStatus.text = "萤石模式：切换失败 — ${e.message}"
                Log.e(TAG, "EZVIZ modality ${modality.label} failed", e)
                Toast.makeText(this@HardwareFullscreenActivity, "模式切换失败：${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun setModalityButtonsEnabled(enabled: Boolean) {
        binding.modalityRgbButton.isEnabled = enabled
        binding.modalityNirButton.isEnabled = enabled
        binding.modalityAutoButton.isEnabled = enabled
    }

    // ========== Latency HUD (long-press status line) ==========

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

    // ========== EZVIZ PTZ cross pad ==========

    private fun ptzDirectionLabel(direction: PtzDirection): String = getString(
        when (direction) {
            PtzDirection.UP -> R.string.ptz_dir_up
            PtzDirection.DOWN -> R.string.ptz_dir_down
            PtzDirection.LEFT -> R.string.ptz_dir_left
            PtzDirection.RIGHT -> R.string.ptz_dir_right
        }
    )

    private fun setupPtzPad() {
        fun refreshSpeedLabel() {
            binding.ptzSpeedButton.text = getString(R.string.ptz_speed_format, preferencesManager.getPtzSpeed())
        }
        refreshSpeedLabel()
        binding.ptzSpeedButton.setOnClickListener {
            val next = preferencesManager.getPtzSpeed() % 7 + 1
            preferencesManager.savePtzSpeed(next)
            refreshSpeedLabel()
            Toast.makeText(this, "云台速度：$next / 7", Toast.LENGTH_SHORT).show()
        }

        val entries = listOf(
            binding.ptzUpButton to PtzDirection.UP,
            binding.ptzDownButton to PtzDirection.DOWN,
            binding.ptzLeftButton to PtzDirection.LEFT,
            binding.ptzRightButton to PtzDirection.RIGHT,
        )
        for ((btn, direction) in entries) {
            btn.setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                        btn.alpha = 0.55f
                        beginPtzHold(direction)
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                        btn.alpha = 1.0f
                        endPtzHold(getString(R.string.ptz_reason_release))
                        true
                    }
                    else -> false
                }
            }
        }
    }

    private fun resetPtzButtonAlphas() {
        for (b in listOf(binding.ptzUpButton, binding.ptzDownButton, binding.ptzLeftButton, binding.ptzRightButton)) {
            b.alpha = 1.0f
        }
    }

    private fun obtainPtzSession(host: String, code: String, port: Int): EzvizPtzSession {
        synchronized(ptzSessionLock) {
            val existing = ptzSession
            if (existing != null) return existing
            val localIp = EzvizLegacyProtocol.resolveLocalIp(host, port)
            return EzvizLegacyProtocol.openPtzSession(host, localIp, code, port = port).also { ptzSession = it }
        }
    }

    private fun invalidatePtzSession() {
        synchronized(ptzSessionLock) { ptzSession = null }
    }

    private fun beginPtzHold(direction: PtzDirection) {
        if (isFinishing || isDestroyed) return
        if (ptzHeldDirection != null) return // one direction at a time (single-finger control)
        val host = cameraHost
        if (host.isNullOrBlank()) {
            resetPtzButtonAlphas()
            Toast.makeText(this, "无相机地址", Toast.LENGTH_SHORT).show()
            return
        }
        val code = preferencesManager.getEzvizVerificationCode()
        if (code.isBlank()) {
            resetPtzButtonAlphas()
            Toast.makeText(this, getString(R.string.ezviz_code_required), Toast.LENGTH_LONG).show()
            return
        }
        val port = preferencesManager.getEzvizCommandPort()
        val speed = preferencesManager.getPtzSpeed()
        val press = PtzPress(direction, speed, ptzDirectionLabel(direction))
        ptzHeldDirection = direction
        ptzActivePresses.add(press)
        binding.ptzStatusText.text = getString(R.string.ptz_starting, press.label)

        val job = ptzScope.launch {
            runCatching {
                val sess = try {
                    obtainPtzSession(host, code, port)
                } catch (e: Exception) {
                    invalidatePtzSession()
                    throw e
                }
                press.session = sess
                // Start unless finger was already released while logging in.
                if (!press.releaseSignal.isCompleted) {
                    sess.start(direction, speed)
                    press.motorStarted = true
                    Log.i(TAG, "PTZ START verified dir=${direction.name} code=${direction.code} speed=$speed host=$host")
                }
            }.onFailure { e ->
                invalidatePtzSession()
                Log.e(TAG, "PTZ start failed dir=${direction.name}", e)
                // Safety: never leave the motor turning after a partially failed START.
                press.session?.let { s -> runCatching { s.stop(direction, speed) } }
                withContext(Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) {
                        val msg = e.message ?: e.javaClass.simpleName
                        binding.ptzStatusText.setText(R.string.ptz_failed_short)
                        Toast.makeText(this@HardwareFullscreenActivity, getString(R.string.ptz_failed, msg), Toast.LENGTH_SHORT).show()
                    }
                }
                ptzActivePresses.remove(press)
                if (ptzHeldDirection == direction) ptzHeldDirection = null
                return@launch
            }

            if (!press.motorStarted) {
                // Finger lifted before START was sent: nothing is running.
                ptzActivePresses.remove(press)
                withContext(Dispatchers.Main) {
                    if (ptzHeldDirection == direction) ptzHeldDirection = null
                    resetPtzButtonAlphas()
                    if (!isFinishing && !isDestroyed) {
                        binding.ptzStatusText.text = getString(R.string.ptz_stopped, getString(R.string.ptz_reason_release))
                    }
                }
                return@launch
            }

            withContext(Dispatchers.Main) {
                if (!press.releaseSignal.isCompleted && !isFinishing && !isDestroyed) {
                    binding.ptzStatusText.text = getString(R.string.ptz_moving, press.label)
                }
            }

            // Wait for finger release (signal) or auto-stop after 5 seconds.
            val releasedBySignal = withTimeoutOrNull(PTZ_MAX_PRESS_MS) {
                press.releaseSignal.await()
                true
            } ?: false
            val reason = if (releasedBySignal) {
                press.stopReason ?: getString(R.string.ptz_reason_release)
            } else {
                getString(R.string.ptz_reason_timeout)
            }

            var stopError: String? = null
            try {
                press.session?.stop(direction, speed) ?: throw IllegalStateException("PTZ session missing")
                Log.i(TAG, "PTZ STOP verified dir=${direction.name} reason=$reason")
            } catch (e: Exception) {
                stopError = e.message ?: e.javaClass.simpleName
                Log.e(TAG, "PTZ STOP failed, trying stopAll", e)
                invalidatePtzSession()
                press.session?.stopAllBestEffort(speed)
            } finally {
                ptzActivePresses.remove(press)
                withContext(Dispatchers.Main) {
                    if (ptzHeldDirection == direction) ptzHeldDirection = null
                    resetPtzButtonAlphas()
                    if (!isFinishing && !isDestroyed) {
                        if (stopError == null) {
                            binding.ptzStatusText.text = getString(R.string.ptz_stopped, reason)
                        } else {
                            binding.ptzStatusText.setText(R.string.ptz_failed_short)
                            Toast.makeText(this@HardwareFullscreenActivity, getString(R.string.ptz_failed, stopError), Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }
        press.lifecycleJob = job
    }

    /** Non-blocking: signals release; the press's own IO coroutine sends STOP. */
    private fun endPtzHold(reason: String) {
        val dir = ptzHeldDirection ?: return
        for (press in ptzActivePresses) {
            if (press.direction == dir && !press.releaseSignal.isCompleted) {
                press.stopReason = reason
                press.releaseSignal.complete(Unit)
            }
        }
        // Keep ptzHeldDirection set until the coroutine confirms STOP, so no new START can
        // overlap an in-flight STOP and the final status label gets updated by that coroutine.
        binding.ptzStatusText.text = getString(R.string.ptz_stopping_short) + "…"
    }

    /** Emergency stop for onStop/onDestroy: signals all presses and waits briefly for STOPs to land. */
    private fun stopAllPtzNow(reason: String) {
        val active = ptzActivePresses.toList()
        resetPtzButtonAlphas()
        ptzHeldDirection = null
        if (active.isEmpty()) return
        for (p in active) {
            p.stopReason = reason
            p.releaseSignal.complete(Unit)
        }
        runBlocking {
            withTimeoutOrNull(2000L) {
                active.mapNotNull { it.lifecycleJob }.joinAll()
            }
        }
        // Backstop on process-level scope in case a START was still blocked on a socket.
        val leftovers = ptzActivePresses.toList()
        if (leftovers.isNotEmpty()) {
            for (p in leftovers) {
                val s = p.session ?: continue
                saveScope.launch { s.stopAllBestEffort(p.speed) }
            }
        }
    }

    // ========== Lifecycle ==========

    override fun onStart() {
        super.onStart()
        exoPlayer?.play()
    }

    override fun onStop() {
        stopAllPtzNow(getString(R.string.ptz_reason_leave))
        super.onStop()
        if (!isRecording) exoPlayer?.pause()
    }

    override fun onDestroy() {
        stopAllPtzNow(getString(R.string.ptz_reason_leave))
        ptzScope.cancel()
        if (isRecording) {
            isRecording = false
            stopRecordingTimer()
            val tempFile = recordingFile
            recordingFile = null
            val useVlc = recordingUsingVlc
            val vlcRef = vlcRecorder
            vlcRecorder = null
            val proxyRef = proxy
            val appContext = applicationContext
            saveScope.launch {
                val finalized: File? = withContext(Dispatchers.IO) {
                    if (useVlc) {
                        vlcRef?.stop()
                        tempFile?.takeIf { it.exists() && it.length() > 0 }
                    } else proxyRef?.stopRecording()
                }
                if (finalized != null && finalized.exists() && finalized.length() > 0) {
                    mediaSaver.saveRecording(finalized, finalized.name)
                }
            }
        }
        latencyHudJob?.cancel()
        exoPlayer?.release()
        exoPlayer = null
        proxy?.stop()
        proxy = null
        super.onDestroy()
    }
}
