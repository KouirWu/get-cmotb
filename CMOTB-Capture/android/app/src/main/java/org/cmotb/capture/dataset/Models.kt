package org.cmotb.capture.dataset

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.cmotb.capture.modality.AutoSwitchPlan

const val SCHEMA_VERSION = "1.0"
const val APP_VERSION = "0.1.0"
const val GENERATOR = "cmotb-capture-android"

@OptIn(ExperimentalSerializationApi::class)
object JsonCodec {
    val json: Json = Json {
        prettyPrint = true
        prettyPrintIndent = "  "
        encodeDefaults = true
        explicitNulls = true
        ignoreUnknownKeys = true
        // Legacy metadata.json files (<= build 40AE) wrote target_category/scene_type/lighting_environment
        // as JSON null. Those fields are now non-null strings with default "", so coerce null -> default
        // instead of failing to decode existing datasets.
        coerceInputValues = true
    }

    val compact: Json = Json {
        encodeDefaults = true
        explicitNulls = true
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    inline fun <reified T> encode(value: T): String = json.encodeToString(value)
    inline fun <reified T> decode(text: String): T = json.decodeFromString(text)
}

@Serializable
data class OperatorNetwork(
    @SerialName("interface") val `interface`: String? = null,
    @SerialName("local_ipv4") val localIpv4: String? = null,
    @SerialName("prefix_length") val prefixLength: Int? = null,
)

/** metadata.json (schema §2). Field order mirrors the contract; every field is always emitted. */
@Serializable
data class CaptureMetadata(
    @SerialName("schema_version") val schemaVersion: String = SCHEMA_VERSION,
    @SerialName("sequence_id") val sequenceId: String,
    @SerialName("application_version") val applicationVersion: String = APP_VERSION,
    @SerialName("camera_model") val cameraModel: String? = null,
    @SerialName("firmware_version") val firmwareVersion: String? = null,
    @SerialName("firmware_source") val firmwareSource: String? = null,
    @SerialName("captured_at_utc") val capturedAtUtc: String? = null,
    @SerialName("captured_at_local") val capturedAtLocal: String? = null,
    @SerialName("capture_date") val captureDate: String? = null,
    @SerialName("timezone") val timezone: String? = null,
    @SerialName("operator_id") val operatorId: String? = null,
    @SerialName("camera_ip") val cameraIp: String? = null,
    @SerialName("rtsp_port") val rtspPort: Int? = null,
    @SerialName("stream_profile") val streamProfile: String? = null,
    @SerialName("stream_path") val streamPath: String? = null,
    @SerialName("device_connection") val deviceConnection: String? = null,
    @SerialName("operator_network") val operatorNetwork: OperatorNetwork? = null,
    @SerialName("video_file") val videoFile: String? = "video.mp4",
    @SerialName("width") val width: Int? = null,
    @SerialName("height") val height: Int? = null,
    @SerialName("resolution") val resolution: String? = null,
    @SerialName("video_codec") val videoCodec: String? = null,
    @SerialName("video_codec_mime") val videoCodecMime: String? = null,
    @SerialName("time_base") val timeBase: String? = "1/90000",
    @SerialName("target_fps") val targetFps: Double? = null,
    @SerialName("actual_average_fps") val actualAverageFps: Double? = null,
    @SerialName("total_frames") val totalFrames: Int = 0,
    @SerialName("duration_s") val durationS: Double? = null,
    @SerialName("frame_interval_median_ms") val frameIntervalMedianMs: Double? = null,
    @SerialName("record_start_requested_at_utc") val recordStartRequestedAtUtc: String? = null,
    @SerialName("first_frame_received_at_utc") val firstFrameReceivedAtUtc: String? = null,
    @SerialName("recording_stop_requested_at_utc") val recordingStopRequestedAtUtc: String? = null,
    @SerialName("initial_modality") val initialModality: String? = null,
    @SerialName("initial_modality_source") val initialModalitySource: String? = "unconfirmed",
    @SerialName("last_requested_modality") val lastRequestedModality: String? = null,
    @SerialName("switch_count") val switchCount: Int = 0,
    @SerialName("verified_switch_count") val verifiedSwitchCount: Int = 0,
    @SerialName("modality_verification_status") val modalityVerificationStatus: String = "unverified",
    // Operator-annotation fields are always JSON strings; blank means "not provided" (""), never null.
    // data-format.md §2: allowed to be an empty string, must not be fabricated.
    @SerialName("target_category") val targetCategory: String = "",
    @SerialName("scene_type") val sceneType: String = "",
    @SerialName("lighting_environment") val lightingEnvironment: String = "",
    @SerialName("capture_method") val captureMethod: String = "MANUAL",
    @SerialName("switching_mode") val switchingMode: String = "MANUAL",
    @SerialName("auto_plan") val autoPlan: AutoSwitchPlan? = null,
    @SerialName("storage_free_bytes_at_start") val storageFreeBytesAtStart: Long? = null,
    @SerialName("storage_free_bytes_at_end") val storageFreeBytesAtEnd: Long? = null,
    @SerialName("video_size_bytes") val videoSizeBytes: Long? = null,
    @SerialName("data_quality_status") val dataQualityStatus: String = "needs_check",
    @SerialName("recording_integrity") val recordingIntegrity: String = "incomplete",
    @SerialName("quality_report_file") val qualityReportFile: String? = "quality_report.json",
    @SerialName("switch_events_file") val switchEventsFile: String? = "switch_events.json",
    @SerialName("timestamps_file") val timestampsFile: String? = "timestamps.csv",
    @SerialName("capture_log_file") val captureLogFile: String? = "capture.log",
    @SerialName("notes") val notes: List<String> = emptyList(),
)

@Serializable
data class SwitchEventsFile(
    @SerialName("schema_version") val schemaVersion: String = SCHEMA_VERSION,
    @SerialName("sequence_id") val sequenceId: String,
    @SerialName("events") val events: List<SwitchEvent> = emptyList(),
)

/**
 * One modality request event (schema §3). For this device no command is ever sent:
 * command/response timestamps stay null and response_status is NOT_SENT_UNSUPPORTED.
 */
@Serializable
data class SwitchEvent(
    @SerialName("event_id") val eventId: String,
    @SerialName("source") val source: String = "MANUAL",
    @SerialName("from_modality") val fromModality: String? = null,
    @SerialName("requested_modality") val requestedModality: String,
    @SerialName("user_click_timestamp") val userClickTimestamp: String? = null,
    @SerialName("user_click_monotonic_ms") val userClickMonotonicMs: Long? = null,
    @SerialName("command_timestamp") val commandTimestamp: String? = null,
    @SerialName("command_monotonic_ms") val commandMonotonicMs: Long? = null,
    @SerialName("response_timestamp") val responseTimestamp: String? = null,
    @SerialName("response_monotonic_ms") val responseMonotonicMs: Long? = null,
    @SerialName("response_status") val responseStatus: String,
    @SerialName("response_latency_ms") val responseLatencyMs: Double? = null,
    @SerialName("video_frame_at_command") val videoFrameAtCommand: Int? = null,
    @SerialName("video_relative_command_s") val videoRelativeCommandS: Double? = null,
    @SerialName("estimated_transition_start") val estimatedTransitionStart: Double? = null,
    @SerialName("estimated_transition_end") val estimatedTransitionEnd: Double? = null,
    @SerialName("actual_transition_start_frame") val actualTransitionStartFrame: Int? = null,
    @SerialName("actual_transition_end_frame") val actualTransitionEndFrame: Int? = null,
    @SerialName("verification_status") val verificationStatus: String = "unverified",
    @SerialName("notes") val notes: String? = null,
)

@Serializable
data class TimestampAnomalyDetails(
    @SerialName("pts_gap") val ptsGap: Int = 0,
    @SerialName("pts_non_monotonic") val ptsNonMonotonic: Int = 0,
    @SerialName("pts_duplicate") val ptsDuplicate: Int = 0,
    @SerialName("receive_gap") val receiveGap: Int = 0,
    @SerialName("payload_duplicate") val payloadDuplicate: Int = 0,
    @SerialName("rtp_sequence_gap") val rtpSequenceGap: Int = 0,
    @SerialName("rtp_lost_packet") val rtpLostPacket: Int = 0,
    @SerialName("stream_discontinuity") val streamDiscontinuity: Int = 0,
    @SerialName("missing_keyframe") val missingKeyframe: Int = 0,
    @SerialName("config_changed") val configChanged: Int = 0,
)

@Serializable
data class VideoTimestampGap(
    @SerialName("from_frame") val fromFrame: Int,
    @SerialName("to_frame") val toFrame: Int,
    @SerialName("gap_ms") val gapMs: Double,
    @SerialName("expected_ms") val expectedMs: Double,
)

@Serializable
data class RecordingIntegrityDetails(
    @SerialName("clean_stop") val cleanStop: Boolean = false,
    @SerialName("muxer_errors") val muxerErrors: Int = 0,
    @SerialName("network_lost") val networkLost: Boolean = false,
    @SerialName("storage_error") val storageError: Boolean = false,
    @SerialName("truncated") val truncated: Boolean = false,
    @SerialName("recovered_from_partial") val recoveredFromPartial: Boolean = false,
)

@Serializable
data class ModalitySwitchDetails(
    @SerialName("events") val events: Int = 0,
    @SerialName("commands_sent") val commandsSent: Int = 0,
    @SerialName("commands_ok") val commandsOk: Int = 0,
    @SerialName("verified_switches") val verifiedSwitches: Int = 0,
    @SerialName("failed_or_unsent") val failedOrUnsent: Int = 0,
)

/** quality_report.json (schema §5). Unknown / not measured values are null, never guessed. */
@Serializable
data class QualityReport(
    @SerialName("schema_version") val schemaVersion: String = SCHEMA_VERSION,
    @SerialName("sequence_id") val sequenceId: String,
    @SerialName("generated_at_utc") val generatedAtUtc: String,
    @SerialName("generator") val generator: String = GENERATOR,
    @SerialName("generator_version") val generatorVersion: String = APP_VERSION,
    @SerialName("verification_level") val verificationLevel: String = "on_device_stream_metrics",
    @SerialName("total_frames") val totalFrames: Int = 0,
    @SerialName("actual_average_fps") val actualAverageFps: Double? = null,
    @SerialName("duration_s") val durationS: Double? = null,
    @SerialName("rgb_phase_fps") val rgbPhaseFps: Double? = null,
    @SerialName("nir_phase_fps") val nirPhaseFps: Double? = null,
    @SerialName("transition_phase_fps") val transitionPhaseFps: Double? = null,
    @SerialName("timestamp_anomalies") val timestampAnomalies: Int = 0,
    @SerialName("timestamp_anomaly_details") val timestampAnomalyDetails: TimestampAnomalyDetails = TimestampAnomalyDetails(),
    @SerialName("decode_errors") val decodeErrors: Int? = null,
    @SerialName("frozen_frames") val frozenFrames: Int? = null,
    @SerialName("suspected_duplicate_frames") val suspectedDuplicateFrames: Int = 0,
    @SerialName("stream_interruptions") val streamInterruptions: Int = 0,
    @SerialName("video_timestamp_gaps") val videoTimestampGaps: List<VideoTimestampGap> = emptyList(),
    @SerialName("recording_integrity") val recordingIntegrity: String = "incomplete",
    @SerialName("recording_integrity_details") val recordingIntegrityDetails: RecordingIntegrityDetails = RecordingIntegrityDetails(),
    @SerialName("modality_switch_command_success_rate") val modalitySwitchCommandSuccessRate: Double? = null,
    @SerialName("modality_switch_verification") val modalitySwitchVerification: String = "unverified",
    @SerialName("modality_switch_details") val modalitySwitchDetails: ModalitySwitchDetails = ModalitySwitchDetails(),
    @SerialName("notes") val notes: List<String> = emptyList(),
)

/** One row of dataset_index.csv (all values are derived from metadata.json). */
data class DatasetIndexRow(
    val sequenceId: String,
    val capturedAtUtc: String?,
    val cameraModel: String?,
    val resolution: String?,
    val videoCodec: String?,
    val durationS: Double?,
    val actualAverageFps: Double?,
    val totalFrames: Int,
    val switchCount: Int,
    val verifiedSwitchCount: Int,
    val targetCategory: String?,
    val sceneType: String?,
    val captureMethod: String?,
    val dataQualityStatus: String?,
) {
    fun toValues(): List<String?> = listOf(
        sequenceId, capturedAtUtc, cameraModel, resolution, videoCodec,
        durationS?.let { Csv.number(it) }, actualAverageFps?.let { Csv.number(it) }, totalFrames.toString(),
        switchCount.toString(), verifiedSwitchCount.toString(),
        targetCategory, sceneType, captureMethod, dataQualityStatus,
    )

    companion object {
        fun fromMetadata(m: CaptureMetadata): DatasetIndexRow = DatasetIndexRow(
            sequenceId = m.sequenceId,
            capturedAtUtc = m.capturedAtUtc,
            cameraModel = m.cameraModel,
            resolution = m.resolution,
            videoCodec = m.videoCodec,
            durationS = m.durationS,
            actualAverageFps = m.actualAverageFps,
            totalFrames = m.totalFrames,
            switchCount = m.switchCount,
            verifiedSwitchCount = m.verifiedSwitchCount,
            targetCategory = m.targetCategory,
            sceneType = m.sceneType,
            captureMethod = m.captureMethod,
            dataQualityStatus = m.dataQualityStatus,
        )
    }
}

/** In-progress recording journal; deleted on clean completion, used for crash recovery. */
@Serializable
data class RecordingJournal(
    @SerialName("schema_version") val schemaVersion: String = SCHEMA_VERSION,
    @SerialName("sequence_id") val sequenceId: String,
    @SerialName("started_at_utc") val startedAtUtc: String,
    @SerialName("updated_at_utc") val updatedAtUtc: String = startedAtUtc,
    @SerialName("state") val state: String = "WAITING_FOR_IDR",
    @SerialName("codec") val codec: String? = null,
    @SerialName("mime") val mime: String? = null,
    @SerialName("width") val width: Int? = null,
    @SerialName("height") val height: Int? = null,
    @SerialName("vps_b64") val vpsB64: List<String> = emptyList(),
    @SerialName("sps_b64") val spsB64: List<String> = emptyList(),
    @SerialName("pps_b64") val ppsB64: List<String> = emptyList(),
    @SerialName("raw_file") val rawFile: String? = null,
    @SerialName("first_source_pts") val firstSourcePts: Long? = null,
    @SerialName("last_source_pts") val lastSourcePts: Long? = null,
    @SerialName("frames") val frames: Int = 0,
    @SerialName("camera_ip") val cameraIp: String? = null,
    @SerialName("rtsp_port") val rtspPort: Int? = null,
)
