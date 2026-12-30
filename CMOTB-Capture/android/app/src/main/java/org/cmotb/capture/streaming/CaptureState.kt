package org.cmotb.capture.streaming

import org.cmotb.capture.camera.ModalityCapability
import org.cmotb.capture.camera.ModalityCapabilityInfo
import org.cmotb.capture.connection.EthernetSnapshot
import org.cmotb.capture.modality.Modality
import org.cmotb.capture.protocol.VideoCodec
import org.cmotb.capture.recording.RecordingResult

enum class ConnectionPhase { DISCONNECTED, CONNECTING, CONNECTED, DISCONNECTING, FAILED }

/** Everything the preview / diagnostics screens need to know about the RTSP session. */
data class ConnectionUiState(
    val phase: ConnectionPhase = ConnectionPhase.DISCONNECTED,
    val statusMessage: String = "未连接",
    val error: String? = null,
    val endpoint: String? = null,
    val transportLabel: String? = null,
    val isTestTransport: Boolean = false,
    val codec: VideoCodec? = null,
    val authScheme: String? = null,
    val serverHeader: String? = null,
    val sdpWidth: Int? = null,
    val sdpHeight: Int? = null,
    val transportHeader: String? = null,
    val connectedAtMs: Long? = null,
    val keepAliveOk: Int = 0,
    val keepAliveFailures: Int = 0,
    val lastDisconnectReason: String? = null,
)

/** Live receive-side metrics computed on the phone (not camera-reported values). */
data class StreamMetrics(
    val receivedAccessUnits: Long = 0,
    val receivedFps: Double = 0.0,
    val bitrateKbps: Double = 0.0,
    val rtpPackets: Long = 0,
    val rtpLostPackets: Long = 0,
    val droppedIncomplete: Int = 0,
    val width: Int? = null,
    val height: Int? = null,
)

data class RecordingUiState(
    val active: Boolean = false,
    val sequenceId: String? = null,
    /** IDLE | WAITING_FOR_IDR | RECORDING | FINISHED */
    val phase: String = "IDLE",
    val framesWritten: Int = 0,
    val elapsedS: Double = 0.0,
    val waitingForIdr: Boolean = false,
    val eventCount: Int = 0,
    val lastResult: RecordingResult? = null,
    val hint: String? = null,
)

data class ModalityUiState(
    val capability: ModalityCapabilityInfo,
    val lastRequested: Modality? = null,
    /** Switch-request events recorded for the current/most recent sequence (all unverified). */
    val eventCount: Int = 0,
    /** Only VERIFIED switches count here. Always 0 for the current camera. */
    val verifiedSwitchCount: Int = 0,
) {
    val available: Boolean get() = capability.capability == ModalityCapability.AVAILABLE && capability.verified
}

data class StorageUiState(
    val datasetPath: String = "",
    val freeBytes: Long = -1L,
)

data class CaptureUiState(
    val connection: ConnectionUiState = ConnectionUiState(),
    val stream: StreamMetrics = StreamMetrics(),
    val preview: PreviewStats = PreviewStats(),
    val recording: RecordingUiState = RecordingUiState(),
    val modality: ModalityUiState = ModalityUiState(
        capability = ModalityCapabilityInfo(
            capability = ModalityCapability.UNAVAILABLE,
            reason = "程序化模态控制未验证/不可用（当前设备）",
        ),
    ),
    val storage: StorageUiState = StorageUiState(),
    val ethernet: EthernetSnapshot = EthernetSnapshot(),
    val nextSequenceId: String = "CM_000001",
    val testTransportActive: Boolean = false,
    /** Latest operator-facing action result (switch request recorded, start failed, …). */
    val notice: String? = null,
    val noticeIsError: Boolean = false,
) {
    /** Effective resolution shown to the operator: decoder output if known, else SPS/SDP. */
    val effectiveWidth: Int? get() = preview.width ?: stream.width ?: connection.sdpWidth
    val effectiveHeight: Int? get() = preview.height ?: stream.height ?: connection.sdpHeight
}

/**
 * Rolling 2-second window of access-unit arrivals with byte sizes. Pure logic, unit tested.
 *
 * Thread-safety: [onAccessUnit] is called from the RTSP reader thread while [fps], [kbps],
 * [sampleCount] and [clear] are called from the engine ticker / UI thread. Every access to
 * [samples] therefore happens under the same lock. (A previous unsynchronized ArrayDeque threw
 * ConcurrentModificationException on device during concurrent tick + frame arrival.)
 */
class RateWindow(private val windowMs: Long = 2000L) {
    private val lock = Any()
    private val samples = ArrayDeque<Pair<Long, Int>>()

    fun clear() {
        synchronized(lock) { samples.clear() }
    }

    fun onAccessUnit(monoMs: Long, bytes: Int) {
        synchronized(lock) {
            samples.addLast(monoMs to bytes)
            while (samples.isNotEmpty() && samples.first().first < monoMs - windowMs) samples.removeFirst()
        }
    }

    /** Caller must hold [lock]. */
    private fun pruneLocked(nowMs: Long) {
        while (samples.isNotEmpty() && samples.first().first < nowMs - windowMs) samples.removeFirst()
    }

    fun fps(nowMs: Long): Double = synchronized(lock) {
        pruneLocked(nowMs)
        samples.size * 1000.0 / windowMs
    }

    /** kbit/s over the rolling window (bits per millisecond == kbit/s). */
    fun kbps(nowMs: Long): Double = synchronized(lock) {
        pruneLocked(nowMs)
        if (samples.isEmpty()) {
            0.0
        } else {
            val bits = samples.sumOf { it.second.toLong() } * 8.0
            bits / windowMs
        }
    }

    fun sampleCount(nowMs: Long): Int = synchronized(lock) {
        pruneLocked(nowMs)
        samples.size
    }
}
