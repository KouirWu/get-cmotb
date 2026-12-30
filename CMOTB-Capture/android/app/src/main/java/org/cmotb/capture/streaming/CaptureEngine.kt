package org.cmotb.capture.streaming

import android.net.Network
import android.view.Surface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.cmotb.capture.camera.CameraController
import org.cmotb.capture.camera.ModalityRequestOutcome
import org.cmotb.capture.connection.EthernetMonitor
import org.cmotb.capture.connection.EthernetSnapshot
import org.cmotb.capture.connection.SocketConnector
import org.cmotb.capture.connection.TransportRoute
import org.cmotb.capture.connection.TransportSelector
import org.cmotb.capture.connection.TransportUnavailableException
import org.cmotb.capture.core.Clock
import org.cmotb.capture.core.EventLog
import org.cmotb.capture.dataset.DatasetStore
import org.cmotb.capture.dataset.OperatorNetwork
import org.cmotb.capture.dataset.SequenceCounter
import org.cmotb.capture.modality.Modality
import org.cmotb.capture.protocol.AccessUnit
import org.cmotb.capture.protocol.AccessUnitAssembler
import org.cmotb.capture.protocol.ParameterSets
import org.cmotb.capture.protocol.ReadLoopExit
import org.cmotb.capture.protocol.RtspClient
import org.cmotb.capture.protocol.RtspConnectOptions
import org.cmotb.capture.protocol.RtspException
import org.cmotb.capture.protocol.RtspSessionInfo
import org.cmotb.capture.protocol.RtspUrl
import org.cmotb.capture.protocol.VideoCodec
import org.cmotb.capture.recording.RecordingContext
import org.cmotb.capture.recording.RecordingResult
import org.cmotb.capture.recording.RecordingSession
import org.cmotb.capture.recording.RecordingSnapshot
import org.cmotb.capture.recording.StorageProbe
import org.cmotb.capture.recording.operatorAnnotation
import org.cmotb.capture.settings.SettingsRepository
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * The single owner of one RTSP session: connect (bound to the Ethernet Network), read RTP, assemble
 * access units, feed the preview decoder AND the recorder from the same stream, record switch
 * events, and finalize honestly.
 *
 * Threading model:
 *  - [connect] starts one IO coroutine that owns the socket / [RtspClient]. The same coroutine reads
 *    RTP in a blocking loop and is the only caller of [RecordingSession.onAccessUnit].
 *  - A ticker on the engine scope (Main by default) refreshes UI metrics and lets the recorder
 *    finalize a WAITING_FOR_IDR session that never saw a keyframe.
 *  - [disconnect] may be called from the UI thread: it asks the recorder to finalize (idempotent,
 *    synchronized), then closes the socket to unblock the reader.
 *  - A preview decoder failure can never stop the recorder: [PreviewDecoder] only drops its own
 *    frames and the recording path does not depend on it.
 */
class CaptureEngine(
    private val scope: CoroutineScope,
    private val clock: Clock,
    private val log: EventLog,
    private val settingsRepo: SettingsRepository,
    val ethernet: EthernetMonitor,
    private val store: DatasetStore,
    private val sequenceCounter: SequenceCounter,
    val controller: CameraController,
    private val previewDecoder: PreviewDecoder,
) {
    private val lock = Any()

    private val _state = MutableStateFlow(initialState())
    val state: StateFlow<CaptureUiState> = _state

    @Volatile private var connectionState: ConnectionUiState = ConnectionUiState()
    @Volatile private var session: RecordingSession? = null
    @Volatile private var lastResult: RecordingResult? = null
    @Volatile private var modalityLastRequested: Modality? = null
    @Volatile private var modalityEventCount: Int = 0

    // Guarded by [lock].
    private var connectionJob: Job? = null
    private var attemptCounter: Int = 0
    private var disconnectRequested: Boolean = false
    private var activeSocket: Socket? = null
    private var activeClient: RtspClient? = null
    private var activeRoute: TransportRoute? = null
    private var activeUrl: RtspUrl? = null
    private var sessionInfo: RtspSessionInfo? = null
    private var connectedAtMs: Long? = null
    private var ethernetWasAvailable: Boolean = false
    private var streamEnding: Boolean = false

    // Written by the RTSP reader thread, read by the ticker.
    @Volatile private var activeClientRef: RtspClient? = null
    @Volatile private var receivedAus: Long = 0
    @Volatile private var rtpPackets: Long = 0
    @Volatile private var rtpLostPackets: Long = 0
    @Volatile private var droppedIncomplete: Int = 0
    @Volatile private var streamWidth: Int? = null
    @Volatile private var streamHeight: Int? = null
    private val rateWindow = RateWindow(2000L)
    private var tickCount: Long = 0

    init {
        // UI refresh ticker (metrics, REC timer, storage probe).
        scope.launch {
            while (isActive) {
                delay(200L)
                tick()
            }
        }
        // Ethernet unplug detection while a session is live.
        scope.launch {
            ethernet.state.collect { eth -> onEthernetChanged(eth) }
        }
    }

    private fun initialState(): CaptureUiState {
        val eth = ethernet.state.value
        val free = runCatching { StorageProbe.availableBytes(store.datasetDir.absolutePath) }.getOrDefault(-1L)
        val next = runCatching { sequenceCounter.peekNext() }.getOrDefault("CM_000001")
        return CaptureUiState(
            modality = ModalityUiState(
                capability = controller.capability(),
                lastRequested = modalityLastRequested,
                eventCount = modalityEventCount,
                verifiedSwitchCount = 0,
            ),
            storage = StorageUiState(datasetPath = store.datasetDir.absolutePath, freeBytes = free),
            ethernet = eth,
            nextSequenceId = next,
        )
    }

    // ------------------------------------------------------------------ public controls

    /** Starts a connection attempt. Safe to call from the UI thread. No-op when already connecting/connected. */
    fun connect() {
        val attempt: Int
        synchronized(lock) {
            val phase = connectionState.phase
            if (phase == ConnectionPhase.CONNECTING || phase == ConnectionPhase.CONNECTED || phase == ConnectionPhase.DISCONNECTING) return
            disconnectRequested = false
            attempt = ++attemptCounter
        }
        log.info("engine", "connect requested (attempt=$attempt)")
        setNotice(null)
        connectionState = ConnectionUiState(phase = ConnectionPhase.CONNECTING, statusMessage = "正在准备连接…")
        _state.update { it.copy(connection = connectionState) }
        val job = scope.launch(Dispatchers.IO) { runConnection(attempt) }
        synchronized(lock) {
            if (attempt == attemptCounter) connectionJob = job
        }
    }

    /**
     * Operator requested disconnect. If a recording is active it is first stopped and saved
     * (cleanStop → may be complete), then the RTSP session is torn down. Never discards frames.
     */
    fun disconnect() {
        val phase = connectionState.phase
        if (phase == ConnectionPhase.DISCONNECTED || phase == ConnectionPhase.FAILED) return
        synchronized(lock) {
            disconnectRequested = true
        }
        log.info("rtsp", "DISCONNECT requested (phase=${phase.name})")
        connectionState = connectionState.copy(phase = ConnectionPhase.DISCONNECTING, statusMessage = "正在断开并保存…")
        _state.update { it.copy(connection = connectionState) }
        val s = session
        if (s != null && !s.isFinalized()) {
            log.info("recording", "operator stop+save before disconnect seq=${s.ctx.sequenceId}")
            runCatching { s.requestStop() }
        }
        val c = activeClientRef
        if (c != null) {
            runCatching { c.shutdown(true) }
        } else {
            runCatching { activeSocketRef()?.close() }
        }
    }

    private fun activeSocketRef(): Socket? = synchronized(lock) { activeSocket }

    /** Starts a manual recording. The first frame written is the next IDR; waiting is bounded. */
    fun startRecording() {
        if (connectionState.phase != ConnectionPhase.CONNECTED) {
            setNotice("无法开始录像：RTSP 尚未连接", true)
            return
        }
        if (session != null) {
            setNotice("录像已在进行中", true)
            return
        }
        val inf = sessionInfo
        if (inf == null) {
            setNotice("无法开始录像：RTSP 会话信息缺失", true)
            return
        }
        val u = activeUrl
        if (u == null) {
            setNotice("无法开始录像：RTSP 地址信息缺失", true)
            return
        }
        val settings = settingsRepo.state.value
        val eth = ethernet.state.value
        val route = synchronized(lock) { activeRoute }
        val seqId = sequenceCounter.allocateNext()
        val nowMs = clock.wallTimeMs()
        val pstats = runCatching { previewDecoder.stats() }.getOrNull()
        val width = pstats?.width ?: streamWidth ?: inf.width
        val height = pstats?.height ?: streamHeight ?: inf.height
        val free = StorageProbe.availableBytes(store.datasetDir.absolutePath).let {
            if (it >= 0) it else StorageProbe.availableBytes(store.datasetDir.parentFile?.absolutePath ?: store.datasetDir.absolutePath)
        }
        val testTransport = route?.isTestFallback == true
        val ctx = RecordingContext(
            sequenceId = seqId,
            codec = inf.codec,
            cameraModel = settings.cameraModel.trim().ifEmpty { null },
            firmwareVersion = settings.firmwareVersion.trim().ifEmpty { null },
            operatorId = settings.operatorId,
            cameraIp = u.host,
            rtspPort = u.port,
            streamProfile = settings.streamProfile,
            streamPath = u.path,
            deviceConnection = if (testTransport) "TEST_ONLY_DEFAULT_NETWORK" else "USB_ETHERNET_DIRECT",
            operatorNetwork = OperatorNetwork(
                `interface` = route?.interfaceName ?: eth.interfaceName,
                localIpv4 = route?.localIpv4 ?: eth.ipv4,
                prefixLength = eth.prefixLength,
            ),
            width = width,
            height = height,
            targetFps = settings.targetFps.takeIf { it > 0.0 },
            // Schema 1.0: these operator-annotation fields are strings; a blank setting is written as "".
            targetCategory = operatorAnnotation(settings.targetCategory),
            sceneType = operatorAnnotation(settings.sceneType),
            lightingEnvironment = operatorAnnotation(settings.lightingEnvironment),
            recordStartRequestedAtMs = nowMs,
            storageFreeAtStart = if (free >= 0) free else null,
            testTransport = testTransport,
            lastRequestedModalityAtStart = modalityLastRequested?.label,
            previewDecodeErrors = { previewDecoder.decodeErrorsForReport() },
        )
        val sess = RecordingSession(store, ctx, clock, log) { result -> onRecordingFinished(result) }
        val err = try {
            sess.prepare()
        } catch (t: Throwable) {
            "start recording exception: ${t.javaClass.simpleName}: ${t.message}"
        }
        if (err != null) {
            log.error("recording", "START failed seq=$seqId: $err")
            setNotice("无法开始录像：$err", true)
            return
        }
        synchronized(lock) {
            session = sess
            modalityEventCount = 0
            lastResult = null
        }
        log.info("recording", "START accepted seq=$seqId codec=${inf.codec.label} target_fps=${settings.targetFps} free_bytes=$free")
        setNotice("已开始录像 $seqId：等待下一个 IDR 关键帧（最长 ${WAIT_FOR_IDR_TIMEOUT_MS / 1000} 秒）")
        _state.update { cur ->
            cur.copy(
                recording = buildRecordingState(sess.snapshot()),
                modality = buildModalityState(0),
                notice = "已开始录像 $seqId：等待下一个 IDR 关键帧（最长 ${WAIT_FOR_IDR_TIMEOUT_MS / 1000} 秒）",
                noticeIsError = false,
            )
        }
    }

    /** Operator requested stop: finalize, write all artifacts, keep the RTSP session connected. */
    fun stopRecording() {
        val s = session
        if (s == null || s.isFinalized()) {
            setNotice("当前没有正在进行的录像", true)
            return
        }
        log.info("recording", "STOP requested by operator seq=${s.ctx.sequenceId}")
        runCatching { s.requestStop() }
    }

    /**
     * Preview / modality button handler. Never pauses the recording, never reconnects RTSP, never
     * pretends a switch happened. With [CameraController] UNAVAILABLE the recorded event has
     * command_timestamp=null and response_status=NOT_SENT_UNSUPPORTED; the verified modality is
     * still unknown and only verified_switch_count is ever shown as "verified switches".
     */
    fun onModalityButton(modality: Modality) {
        scope.launch {
            val clickWall = clock.wallTimeMs()
            val clickMono = clock.elapsedRealtimeNanosMs()
            val outcome: ModalityRequestOutcome = try {
                controller.requestModality(modality)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                ModalityRequestOutcome(
                    responseStatus = "ERROR",
                    responseTimestamp = clock.wallTimeMs(),
                    responseMonotonicMs = clock.elapsedRealtimeNanosMs(),
                    notes = "controller threw ${t.javaClass.simpleName}; no command was sent",
                )
            }
            modalityLastRequested = modality
            val s = session
            var notice: String
            if (s != null && !s.isFinalized()) {
                val ev = runCatching { s.addSwitchEvent(modality, clickWall, clickMono, outcome) }.getOrNull()
                if (ev != null) modalityEventCount = s.lastEventCount()
                log.info(
                    "modality",
                    "request ${modality.label} while recording: event=${ev?.eventId ?: "none"} status=${outcome.responseStatus} command_sent=false verified=false recording_continues=true",
                )
                notice = "已记录请求 ${modality.label}（${ev?.eventId ?: "未写入"}）：${outcome.responseStatus}，未向相机发送命令；实际模态未确认，录像继续。"
            } else {
                log.info("modality", "request ${modality.label} while not recording: status=${outcome.responseStatus} NOT_SENT_NOT_RECORDING (no switch event written)")
                notice = "未在录像：${modality.label} 请求未发送（${outcome.responseStatus}），未写入 switch_events.json。录像中点击才会记录切换事件。"
            }
            _state.update { cur ->
                cur.copy(
                    modality = buildModalityState(synchronized(lock) { session }?.takeIf { !it.isFinalized() }?.snapshot()?.eventCount ?: 0),
                    notice = notice,
                    noticeIsError = outcome.responseStatus != "NOT_SENT_UNSUPPORTED" && outcome.responseStatus != "NOT_SENT_NOT_RECORDING",
                )
            }
        }
    }

    fun clearNotice() {
        setNotice(null)
    }

    /** SurfaceHolder callback bridge; the decoder thread owns the MediaCodec. */
    fun setPreviewSurface(surface: Surface?) {
        runCatching { previewDecoder.setSurface(surface) }
    }

    /** Refreshes the cached "next sequence id" (called after history edits/deletes). */
    fun refreshSequenceHint() {
        val next = runCatching { sequenceCounter.peekNext() }.getOrNull() ?: return
        _state.update { it.copy(nextSequenceId = next) }
    }

    // ------------------------------------------------------------------ ticker

    /** Periodic UI refresh; safe to call from any thread. */
    fun tick() {
        tickCount++
        val now = clock.elapsedRealtimeNanosMs()
        val s = session
        if (s != null && !s.isFinalized()) runCatching { s.tick() }
        val liveSess = session?.takeIf { !it.isFinalized() }
        val snap = liveSess?.let { runCatching { it.snapshot() }.getOrNull() }
        val recState = buildRecordingState(snap)
        val c = activeClientRef
        val pStats = previewDecoder.stats()
        val shouldProbe = tickCount % 5 == 0L
        val free = if (shouldProbe) StorageProbe.availableBytes(store.datasetDir.absolutePath) else -1L
        val nextSeq = if (shouldProbe) runCatching { sequenceCounter.peekNext() }.getOrNull() else null
        val eth = ethernet.state.value
        val cap = controller.capability()
        _state.update { cur ->
            val connected = cur.connection.phase == ConnectionPhase.CONNECTED
            val conn = if (connected && c != null) {
                cur.connection.copy(keepAliveOk = c.keepAliveOk, keepAliveFailures = c.keepAliveFailures)
            } else {
                cur.connection
            }
            val stream = if (connected) {
                StreamMetrics(
                    receivedAccessUnits = receivedAus,
                    receivedFps = rateWindow.fps(now),
                    bitrateKbps = rateWindow.kbps(now),
                    rtpPackets = rtpPackets,
                    rtpLostPackets = rtpLostPackets,
                    droppedIncomplete = droppedIncomplete,
                    width = streamWidth,
                    height = streamHeight,
                )
            } else {
                StreamMetrics()
            }
            cur.copy(
                connection = conn,
                stream = stream,
                preview = pStats,
                recording = recState,
                modality = ModalityUiState(
                    capability = cap,
                    lastRequested = modalityLastRequested,
                    eventCount = maxOf(modalityEventCount, snap?.eventCount ?: 0),
                    verifiedSwitchCount = 0,
                ),
                storage = cur.storage.copy(
                    datasetPath = store.datasetDir.absolutePath,
                    freeBytes = if (free >= 0) free else cur.storage.freeBytes,
                ),
                ethernet = eth,
                nextSequenceId = nextSeq ?: cur.nextSequenceId,
                testTransportActive = cur.connection.isTestTransport,
            )
        }
    }

    // ------------------------------------------------------------------ connection IO

    private fun cancelled(attempt: Int): Boolean = synchronized(lock) {
        disconnectRequested || attempt != attemptCounter || !scope.isActive
    }

    private fun rtspLog(level: String, message: String) {
        when (level.uppercase()) {
            "ERROR" -> log.error("rtsp", message)
            "WARN" -> log.warn("rtsp", message)
            "DEBUG" -> log.debug("rtsp", message)
            else -> log.info("rtsp", message)
        }
    }

    private suspend fun runConnection(attempt: Int) {
        var socket: Socket? = null
        var client: RtspClient? = null
        var failure: Exception? = null
        var wasConnected = false
        var exit: ReadLoopExit? = null
        try {
            val settings = settingsRepo.state.value
            val url = RtspUrl.fromFields(
                host = settings.cameraIp,
                port = settings.rtspPort,
                streamField = settings.streamField,
                username = settings.username,
                password = settings.password,
            ) ?: throw RtspException("RTSP 地址无效：请检查摄像机 IP、端口与流路径设置", kind = "CONFIG")
            val eth = ethernet.state.value
            val route = TransportSelector.resolve(eth, runCatching { ethernet.currentDefault() }.getOrNull())
            if (cancelled(attempt)) return
            synchronized(lock) {
                activeRoute = route
                activeUrl = url
            }
            val endpoint = url.requestUri
            val transportText = if (route.isTestFallback) {
                "TEST-ONLY default network (${eth.defaultTransport})"
            } else {
                "ethernet ${route.interfaceName ?: "?"} local=${route.localIpv4 ?: "?"}"
            }
            log.info("engine", "CONNECT $endpoint via $transportText")
            setConnection(
                ConnectionUiState(
                    phase = ConnectionPhase.CONNECTING,
                    statusMessage = "正在连接 $endpoint …",
                    endpoint = endpoint,
                    transportLabel = route.label,
                    isTestTransport = route.isTestFallback,
                ),
            )

            val sock = SocketConnector.tcp(route, url.host, url.port, 5000)
            socket = sock
            synchronized(lock) { if (attempt == attemptCounter) activeSocket = sock }
            if (cancelled(attempt)) return

            val codecPref = when (settings.codecPreference.trim().uppercase()) {
                "H.264", "H264" -> VideoCodec.H264
                "H.265", "H265", "HEVC" -> VideoCodec.H265
                else -> null
            }
            val options = RtspConnectOptions(preferredCodec = codecPref)
            val c = RtspClient(
                url = url,
                credentials = url.credentials(),
                socket = sock,
                options = options,
                logger = ::rtspLog,
                wallMs = { clock.wallTimeMs() },
                monoMs = { clock.elapsedRealtimeNanosMs() },
            )
            client = c
            synchronized(lock) { if (attempt == attemptCounter) activeClient = c }
            activeClientRef = c

            val info = c.handshake()
            log.info(
                "rtsp",
                "SDP: codec=${info.codec.label} ${info.width ?: "?"}x${info.height ?: "?"} pt=${info.payloadType} clock=${info.clockRate} framerate=${info.framerate ?: "?"} sdp_bytes=${info.sdpBytes} transport=${info.transportHeader ?: "?"}",
            )
            log.info("rtsp", "CONNECTED session=${info.sessionId} auth=${info.authScheme ?: "none"} server=${info.serverHeader ?: "?"} options=${info.optionsStatus ?: "?"} describe=${info.describeStatus ?: "?"}")
            if (cancelled(attempt)) return

            val connectedAt = clock.wallTimeMs()
            val sets = ParameterSets(sps = info.track.sps, pps = info.track.pps, vps = info.track.vps)
            synchronized(lock) {
                sessionInfo = info
                connectedAtMs = connectedAt
                ethernetWasAvailable = ethernet.state.value.ethernetAvailable
            }
            streamWidth = info.width
            streamHeight = info.height
            setConnection(
                ConnectionUiState(
                    phase = ConnectionPhase.CONNECTED,
                    statusMessage = "已连接 · ${info.codec.label} ${info.width ?: "?"}×${info.height ?: "?"} · ${info.authScheme ?: "无认证"}",
                    endpoint = endpoint,
                    transportLabel = route.label,
                    isTestTransport = route.isTestFallback,
                    codec = info.codec,
                    authScheme = info.authScheme,
                    serverHeader = info.serverHeader,
                    sdpWidth = info.width,
                    sdpHeight = info.height,
                    transportHeader = info.transportHeader,
                    connectedAtMs = connectedAt,
                ),
            )
            wasConnected = true
            previewDecoder.updateStreamInfo(info.codec, sets, info.width, info.height)
            _state.update { cur ->
                cur.copy(
                    recording = buildRecordingState(null),
                    stream = StreamMetrics(width = info.width, height = info.height),
                )
            }

            val assembler = AccessUnitAssembler(info.codec, sets, info.payloadType)
            val readExit = c.readLoop(
                onRtp = { packet ->
                    if (!synchronized(lock) { streamEnding }) {
                        try {
                            rtpPackets++
                            val aus = assembler.onPacket(packet)
                            if (aus.isNotEmpty()) handleAccessUnits(aus, assembler)
                            rtpLostPackets = assembler.lostPackets.toLong()
                        } catch (t: Throwable) {
                            if (t is InterruptedException) throw t
                            log.error("engine", "RTP handling error: ${t.javaClass.simpleName}: ${t.message}")
                            droppedIncomplete++
                        }
                    }
                },
            )
            exit = readExit
            // Flush a trailing unmarked access unit (complete ones still go to recorder / preview).
            val pending = runCatching { assembler.flush() }.getOrDefault(emptyList())
            if (pending.isNotEmpty() && !cancelled(attempt)) handleAccessUnits(pending, assembler)

            if (!cancelled(attempt)) {
                val msg = when (readExit) {
                    ReadLoopExit.EOF -> "RTSP 服务器关闭了连接（EOF）"
                    ReadLoopExit.STREAM_TIMEOUT -> "RTSP 断流：${STREAM_IDLE_TIMEOUT_MS / 1000} 秒内未收到 RTP 数据"
                    ReadLoopExit.CLOSED -> "RTSP 连接已关闭"
                }
                log.warn("engine", "read loop ended: $readExit ($msg)")
                failure = RtspException(msg, kind = "STREAM")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: TransportUnavailableException) {
            failure = e
            log.error("engine", "CONNECT blocked: ${e.message}")
        } catch (e: RtspException) {
            failure = e
            log.error("rtsp", "RTSP failure: ${e.message}")
        } catch (e: SocketTimeoutException) {
            failure = e
            log.error("engine", "CONNECT timeout: ${e.message}")
        } catch (e: IOException) {
            failure = e
            log.error("engine", "CONNECT IO failure: ${e.javaClass.simpleName}: ${e.message}")
        } catch (e: Exception) {
            failure = e
            log.error("engine", "CONNECT unexpected failure: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            val requested: Boolean
            val attemptStillCurrent: Boolean
            synchronized(lock) {
                attemptStillCurrent = attempt == attemptCounter
                requested = disconnectRequested || !attemptStillCurrent || !scope.isActive
            }
            val wasTx = wasConnected
            val failureMsg: String? = when {
                failure != null && !requested -> friendlyErrorMessage(failure)
                wasTx && !requested && failure == null -> "RTSP 连接已关闭"
                else -> null
            }

            // 1) Preserve frames: any still-active recording is finalized BEFORE the socket goes away.
            val sess = session
            if (sess != null && !sess.isFinalized()) {
                synchronized(lock) { streamEnding = true }
                try {
                    if (wasTx && !requested && failure != null) {
                        val reason = "RTSP 流中断：${friendlyErrorMessage(failure)}"
                        val net = failure is RtspException && (failure.kind == "STREAM" || failure.kind == "SOCKET" || failure.kind == "IO")
                        log.warn("recording", "aborting active recording because the stream ended: $reason")
                        sess.abort(reason, networkLost = net)
                    } else {
                        log.warn("recording", "aborting active recording because the RTSP session ended (requested=$requested)")
                        sess.abort("RTSP 连接被断开（录像未正常停止）", networkLost = false)
                    }
                } catch (t: Throwable) {
                    log.error("recording", "abort recording failed: ${t.javaClass.simpleName}: ${t.message}")
                } finally {
                    synchronized(lock) { streamEnding = false }
                }
            }

            // 2) Tear down the client/socket (TEARDOWN is best effort; the read loop is already done).
            val c = client
            if (c != null) {
                runCatching { c.shutdown(sendTeardown = true) }
                runCatching { c.closeSilently() }
            }
            runCatching { socket?.close() }
            runCatching { client?.closeSilently() }

            // 3) Reset per-session state.
            synchronized(lock) {
                if (attempt == attemptCounter) {
                    activeClient = null
                    activeSocket = null
                    activeRoute = null
                    activeUrl = null
                    sessionInfo = null
                    connectedAtMs = null
                    ethernetWasAvailable = false
                }
            }
            activeClientRef = null
            previewDecoder.resetStream()
            rateWindow.clear()
            rtpPackets = 0
            rtpLostPackets = 0
            receivedAus = 0
            droppedIncomplete = 0
            streamWidth = null
            streamHeight = null

            // 4) Final connection state + UI snapshot.
            val prev = connectionState
            val finalConn: ConnectionUiState = when {
                requested -> ConnectionUiState(
                    phase = ConnectionPhase.DISCONNECTED,
                    statusMessage = if (wasTx) "已断开连接" else "已取消连接",
                    endpoint = prev.endpoint,
                    transportLabel = prev.transportLabel,
                    isTestTransport = false,
                    lastDisconnectReason = if (wasTx) "operator" else "cancelled",
                )
                failureMsg != null -> ConnectionUiState(
                    phase = ConnectionPhase.FAILED,
                    statusMessage = "连接失败",
                    error = failureMsg,
                    endpoint = prev.endpoint,
                    transportLabel = prev.transportLabel,
                    isTestTransport = prev.isTestTransport,
                    lastDisconnectReason = failureMsg,
                )
                else -> ConnectionUiState(phase = ConnectionPhase.DISCONNECTED, statusMessage = "未连接")
            }
            connectionState = finalConn
            if (failureMsg != null && !requested) log.error("engine", "CONNECTION FAILED: $failureMsg")
            log.info("engine", "DISCONNECTED was_connected=$wasTx requested=$requested failure=${failureMsg ?: "none"}")
            val freshRec = buildRecordingState(null)
            _state.update { cur ->
                cur.copy(
                    connection = finalConn,
                    stream = StreamMetrics(),
                    preview = previewDecoder.stats(),
                    recording = freshRec,
                    modality = buildModalityState(0),
                    nextSequenceId = runCatching { sequenceCounter.peekNext() }.getOrDefault(cur.nextSequenceId),
                    testTransportActive = false,
                    storage = cur.storage.copy(
                        freeBytes = StorageProbe.availableBytes(store.datasetDir.absolutePath).takeIf { it >= 0 } ?: cur.storage.freeBytes,
                    ),
                )
            }
            synchronized(lock) {
                if (attempt == attemptCounter) connectionJob = null
            }
        }
    }

    /** Called on the RTSP reader thread for each complete access unit. Must stay fast and non-blocking. */
    private fun handleAccessUnits(aus: List<AccessUnit>, assembler: AccessUnitAssembler) {
        for (au in aus) {
            if (!au.complete) {
                droppedIncomplete++
                log.warn("stream", "dropped incomplete access unit pts=${au.pts90k} err=${au.error ?: "unknown"}; not written to timestamps.csv/mp4")
                continue
            }
            receivedAus++
            rateWindow.onAccessUnit(au.receiveMonotonicMs, au.annexb.size)
            val info = au.streamInfo
            if (info.width != null && info.width > 0) streamWidth = info.width
            if (info.height != null && info.height > 0) streamHeight = info.height
            val sets = au.parameterSets ?: assembler.parameterSets
            previewDecoder.updateStreamInfo(assembler.codec, sets, streamWidth, streamHeight)
            previewDecoder.onAccessUnit(au)
            val s = session
            if (s != null && !s.isFinalized()) {
                try {
                    s.onAccessUnit(au)
                } catch (t: Throwable) {
                    log.error("recording", "onAccessUnit threw ${t.javaClass.simpleName}: ${t.message}; stopping recording safely")
                    runCatching { s.abort("录像写入异常：${t.javaClass.simpleName}: ${t.message}", storage = true) }
                }
            }
        }
    }

    // ------------------------------------------------------------------ recording callbacks

    private fun onRecordingFinished(result: RecordingResult) {
        val cleanStop = result.notes.any { it == "Recording stopped by operator." }
        synchronized(lock) {
            lastResult = result
            val cur = session
            if (cur != null && cur.ctx.sequenceId == result.sequenceId) session = null
            modalityEventCount = maxOf(modalityEventCount, 0)
        }
        val msg = if (result.integrity == "complete") {
            if (result.dataQualityStatus == "needs_check") {
                "录像 $${result.sequenceId} 已保存（完整性 complete，但质量状态 needs_check，请检查 quality_report.json）"
            } else {
                "录像 ${result.sequenceId} 已保存并正常完成（complete，${result.totalFrames} 帧）"
            }
        } else {
            "录像 ${result.sequenceId} 已结束：${result.integrity} / ${result.dataQualityStatus} — ${result.message}"
        }
        setNotice(msg, isError = result.integrity != "complete" || result.dataQualityStatus == "needs_check")
        _state.update { cur ->
            cur.copy(
                recording = RecordingUiState(
                    active = false,
                    sequenceId = result.sequenceId,
                    phase = "FINISHED",
                    eventCount = modalityEventCount,
                    lastResult = result,
                    hint = null,
                ),
                modality = buildModalityState(0),
                nextSequenceId = runCatching { sequenceCounter.peekNext() }.getOrDefault(cur.nextSequenceId),
                storage = cur.storage.copy(
                    freeBytes = StorageProbe.availableBytes(store.datasetDir.absolutePath).takeIf { it >= 0 } ?: cur.storage.freeBytes,
                ),
                notice = msg,
                noticeIsError = result.integrity != "complete" || result.dataQualityStatus == "needs_check",
            )
        }
        log.info("engine", "RECORDING FINISHED seq=${result.sequenceId} integrity=${result.integrity} data_quality=${result.dataQualityStatus} clean_stop=$cleanStop")
        if (!cleanStop) scheduleStopAfterStreamFault(result.sequenceId)
    }

    private fun scheduleStopAfterStreamFault(seqId: String) {
        scope.launch(Dispatchers.IO) {
            delay(300)
            if (connectionState.phase == ConnectionPhase.CONNECTED) {
                log.warn("engine", "auto disconnect after abnormal recording end seq=$seqId")
                disconnect()
            }
        }
    }

    // ------------------------------------------------------------------ ethernet unplug

    private fun onEthernetChanged(eth: EthernetSnapshot) {
        _state.update { it.copy(ethernet = eth) }
        var act = false
        var sess: RecordingSession? = null
        synchronized(lock) {
            if (connectionState.phase == ConnectionPhase.CONNECTED) {
                val was = ethernetWasAvailable
                if (was && !eth.ethernetAvailable) {
                    act = true
                    sess = session
                }
                ethernetWasAvailable = eth.ethernetAvailable
            }
        }
        if (!act) return
        val reason = "以太网连接已断开（网线拔出或 USB 网卡断开），已停止采集并保存已收帧"
        log.error("ethernet", "ETHERNET LOST while recording/connected; aborting session. reason=$reason")
        val s = sess
        if (s != null && !s.isFinalized()) {
            synchronized(lock) { streamEnding = true }
            try {
                runCatching { s.abort(reason, networkLost = true) }
            } finally {
                synchronized(lock) { streamEnding = false }
            }
        }
        if (connectionState.phase == ConnectionPhase.CONNECTED || connectionState.phase == ConnectionPhase.CONNECTING) {
            disconnect()
        }
    }

    // ------------------------------------------------------------------ state builders

    private fun buildRecordingState(snap: RecordingSnapshot?): RecordingUiState {
        if (snap != null) {
            return RecordingUiState(
                active = true,
                sequenceId = snap.sequenceId,
                phase = snap.phase.name,
                framesWritten = snap.framesWritten,
                elapsedS = snap.elapsedS,
                waitingForIdr = snap.waitingForIdr,
                eventCount = snap.eventCount,
                lastResult = null,
                hint = if (snap.waitingForIdr) {
                    "等待下一个 IDR 关键帧（最长 ${WAIT_FOR_IDR_TIMEOUT_MS / 1000} 秒）…"
                } else {
                    "录像中：仅直通封装摄像头原始压缩码流，不重编码"
                },
            )
        }
        val lr = lastResult
        return RecordingUiState(
            active = false,
            sequenceId = lr?.sequenceId,
            phase = if (lr != null) "FINISHED" else "IDLE",
            eventCount = modalityEventCount,
            lastResult = lr,
            hint = if (lr == null) "尚未录像" else null,
        )
    }

    private fun buildModalityState(snapEventCount: Int): ModalityUiState = ModalityUiState(
        capability = controller.capability(),
        lastRequested = modalityLastRequested,
        eventCount = maxOf(modalityEventCount, snapEventCount),
        verifiedSwitchCount = 0,
    )

    private fun setConnection(next: ConnectionUiState) {
        connectionState = next
        _state.update { it.copy(connection = next) }
    }

    private fun setNotice(text: String?, isError: Boolean = false) {
        _state.update { it.copy(notice = text, noticeIsError = isError) }
    }

    private fun friendlyErrorMessage(e: Throwable): String = when (e) {
        is TransportUnavailableException -> e.message ?: "无可用的以太网传输"
        is RtspException -> e.message ?: "RTSP 错误"
        is SocketTimeoutException -> "连接/握手超时（${e.message ?: "timeout"}）"
        is ConnectException -> "无法连接 RTSP 服务：连接被拒绝或不可达（${e.message ?: "connect failed"}）"
        is NoRouteToHostException -> "无法到达摄像机（无路由）：${e.message ?: ""}"
        is UnknownHostException -> "无法解析主机名：${e.message ?: ""}"
        is SocketException -> "网络套接字错误：${e.message ?: e.javaClass.simpleName}"
        is IOException -> "网络 I/O 错误：${e.javaClass.simpleName}: ${e.message ?: ""}"
        else -> "${e.javaClass.simpleName}: ${e.message ?: "未知错误"}"
    }

    /** Releases the preview decoder and stops the engine's tickers. For process teardown only. */
    fun release() {
        runCatching { previewDecoder.release() }
        runCatching { scope.cancel() }
    }

    companion object {
        const val WAIT_FOR_IDR_TIMEOUT_MS: Long = 15_000L
        const val STREAM_IDLE_TIMEOUT_MS: Long = 10_000L
    }
}
