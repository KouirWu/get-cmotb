package org.cmotb.capture.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Video codecs supported by the raw-stream recorder. Serial names are the public JSON labels. */
@Serializable
enum class VideoCodec(val mime: String, val label: String) {
    @SerialName("H.264")
    H264("video/avc", "H.264"),

    @SerialName("H.265")
    H265("video/hevc", "H.265");

    companion object {
        fun fromLabel(label: String?): VideoCodec? = when (label?.trim()?.uppercase()) {
            "H.264", "H264", "AVC" -> H264
            "H.265", "H265", "HEVC" -> H265
            else -> null
        }

        fun fromMime(mime: String?): VideoCodec? = when (mime?.trim()?.lowercase()) {
            "video/avc" -> H264
            "video/hevc" -> H265
            else -> null
        }
    }
}
