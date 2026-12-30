package org.cmotb.capture.camera

import org.cmotb.capture.modality.Modality

enum class ModalityCapability { AVAILABLE, UNAVAILABLE }

data class ModalityCapabilityInfo(
    val capability: ModalityCapability,
    /** Human-readable reason (Chinese, shown in UI / diagnostics). */
    val reason: String,
    /** Short machine label of the mechanism, e.g. "NONE", "ONVIF", "ISAPI". */
    val mechanism: String = "NONE",
    /** True only when this channel has been verified on the real device. */
    val verified: Boolean = false,
    /** True when the camera is currently known to be connected. */
    val connected: Boolean = false,
)

data class ModalityRequestOutcome(
    /** One of OK | ERROR | TIMEOUT | NOT_SENT_UNSUPPORTED | NOT_SENT_NOT_CONNECTED | NOT_SENT_NOT_RECORDING | NOT_SENT_BUSY. */
    val responseStatus: String,
    val commandTimestamp: Long? = null,
    val commandMonotonicMs: Long? = null,
    val responseTimestamp: Long? = null,
    val responseMonotonicMs: Long? = null,
    val responseLatencyMs: Double? = null,
    val notes: String,
)

/**
 * Unified modality-control interface so other camera drivers can be added without touching the
 * recording/UI layers. Implementations must be honest: never report OK unless a command was
 * actually written to a verified control channel, and never block the RTSP/recording path.
 */
interface CameraController {
    val id: String
    val displayName: String

    fun capability(): ModalityCapabilityInfo

    /** Request [requested]. Must be non-blocking for recording and return promptly. */
    suspend fun requestModality(requested: Modality): ModalityRequestOutcome

    /** Video/operator verification hook; null = unverified. */
    suspend fun verifyModality(): Boolean? = null
}

/**
 * Controller for the current target camera (EZVIZ CS-C6CN-3B2WFR): no programmatically verified
 * IR-CUT channel exists. Field evidence (phase1): only the vendor GUI's "Day Night Switch" works;
 * ONVIF/ISAPI/SDK command paths were not available. Therefore every request is recorded as
 * NOT_SENT_UNSUPPORTED with no command timestamp and no state change.
 */
class UnavailableModalityController : CameraController {
    override val id: String = "ezviz-cs-c6cn-unavailable"
    override val displayName: String = "当前相机（程序化模态控制不可用）"

    override fun capability(): ModalityCapabilityInfo = ModalityCapabilityInfo(
        capability = ModalityCapability.UNAVAILABLE,
        reason = "程序化模态控制未验证/不可用（当前设备）：该相机目前没有已验证的程序化 IR-CUT 控制通道。" +
            "阶段一真机结论：仅萤石工作室 GUI 的日夜开关可切换，ONVIF/ISAPI/SDK 命令通道均未取得可用响应。",
        mechanism = "NONE",
        verified = false,
    )

    override suspend fun requestModality(requested: Modality): ModalityRequestOutcome =
        ModalityRequestOutcome(
            responseStatus = "NOT_SENT_UNSUPPORTED",
            notes = "No verified programmatic modality-control channel for this camera; request was recorded as failed and no command was sent.",
        )

    override suspend fun verifyModality(): Boolean? = null
}
