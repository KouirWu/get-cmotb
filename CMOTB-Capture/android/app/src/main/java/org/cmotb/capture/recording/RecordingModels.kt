package org.cmotb.capture.recording

import org.cmotb.capture.core.IsoTime
import org.cmotb.capture.dataset.APP_VERSION
import org.cmotb.capture.dataset.OperatorNetwork
import org.cmotb.capture.protocol.VideoCodec

enum class RecordingPhase { WAITING_FOR_IDR, RECORDING, FINISHED }

/**
 * Maps a settings operator-annotation field (target_category / scene_type / lighting_environment)
 * to the string written to metadata.json. Blank input becomes "" (schema 1.0: allowed empty string,
 * never null, never fabricated). Kept as a pure function so the recording context mapping is testable.
 */
fun operatorAnnotation(raw: String): String = raw.trim()

/** Everything the recorder needs to know about the capture context at "start recording" time. */
data class RecordingContext(
    val sequenceId: String,
    val codec: VideoCodec,
    val cameraModel: String?,
    val firmwareVersion: String?,
    val operatorId: String?,
    val cameraIp: String?,
    val rtspPort: Int?,
    val streamProfile: String?,
    val streamPath: String?,
    val deviceConnection: String = "USB_ETHERNET_DIRECT",
    val operatorNetwork: OperatorNetwork? = null,
    val width: Int? = null,
    val height: Int? = null,
    val targetFps: Double? = null,
    /** Operator annotations: trimmed text, "" when the setting is blank (never serialized as null). */
    val targetCategory: String = "",
    val sceneType: String = "",
    val lightingEnvironment: String = "",
    val recordStartRequestedAtMs: Long,
    val storageFreeAtStart: Long? = null,
    val appVersion: String = APP_VERSION,
    val testTransport: Boolean = false,
    val minFreeBytes: Long = 200L * 1024 * 1024,
    val minWriteFreeBytes: Long = 64L * 1024 * 1024,
    val waitForIdrTimeoutMs: Long = 15_000L,
    val lastRequestedModalityAtStart: String? = null,
    /** Preview decoder unrecoverable error count at stop time; null when preview never ran. */
    val previewDecodeErrors: () -> Int? = { null },
) {
    val recordStartRequestedAtUtc: String get() = IsoTime.utc(recordStartRequestedAtMs)
}

data class RecordingResult(
    val sequenceId: String,
    val dirPath: String,
    val videoPath: String?,
    val totalFrames: Int,
    val durationS: Double?,
    val integrity: String,
    val dataQualityStatus: String,
    val message: String,
    val notes: List<String>,
) {
    val isComplete: Boolean get() = integrity == "complete"
}

data class RecordingSnapshot(
    val sequenceId: String,
    val phase: RecordingPhase,
    val framesWritten: Int,
    val elapsedS: Double,
    val eventCount: Int,
    val waitingForIdr: Boolean,
)
