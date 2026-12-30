package org.cmotb.capture.protocol

import java.util.Base64

data class RtpMap(
    val payloadType: Int,
    val encoding: String,
    val clockRate: Int,
    val channels: Int? = null,
)

data class SdpVideoTrack(
    val payloadType: Int,
    val codec: VideoCodec,
    val clockRate: Int,
    val controlUrl: String,
    val sps: List<ByteArray> = emptyList(),
    val pps: List<ByteArray> = emptyList(),
    val vps: List<ByteArray> = emptyList(),
    val packetizationMode: Int? = null,
    val framerate: Double? = null,
    val profileLevelId: String? = null,
)

data class SdpDescription(
    val sessionControl: String?,
    val sessionName: String,
    val mediaTypes: List<String>,
    val videoTracks: List<SdpVideoTrack>,
) {
    val availableCodecs: List<VideoCodec>
        get() = videoTracks.map { it.codec }.distinct()

    /**
     * Selects the first video track matching [preferred]. With null preference H.264 is preferred
     * (widest decoder support), then H.265.
     */
    fun pickVideoTrack(preferred: VideoCodec?): SdpVideoTrack? {
        if (preferred != null) return videoTracks.firstOrNull { it.codec == preferred }
        return videoTracks.firstOrNull { it.codec == VideoCodec.H264 } ?: videoTracks.firstOrNull()
    }
}

object SdpParser {
    private val RTPMAP = Regex("^(\\d+)\\s+([^/\\s]+)/(\\d+)(?:/(\\d+))?\\s*$")

    fun parse(sdp: String, baseUrl: String, contentBase: String? = null): SdpDescription {
        var sessionName = ""
        var sessionControl: String? = null
        val builders = ArrayList<MediaBuilder>()
        var current: MediaBuilder? = null

        for (raw in sdp.split('\n')) {
            val line = raw.trimEnd('\r')
            if (line.length < 2 || line[1] != '=') continue
            val type = line[0]
            val value = line.substring(2)
            when (type) {
                's' -> if (current == null) sessionName = value.trim()
                'm' -> {
                    val parts = value.trim().split(Regex("\\s+"))
                    if (parts.isEmpty() || parts[0].isEmpty()) continue
                    val b = MediaBuilder(
                        type = parts[0].lowercase(),
                        port = parts.getOrNull(1)?.toIntOrNull() ?: 0,
                        proto = parts.getOrNull(2) ?: "",
                        formats = parts.drop(3).mapNotNull { it.toIntOrNull() },
                    )
                    builders.add(b)
                    current = b
                }
                'a' -> {
                    when {
                        value.startsWith("control:") -> {
                            val c = value.substring("control:".length).trim()
                            if (current == null) sessionControl = c else current.control = c
                        }
                        value.startsWith("rtpmap:") && current != null -> {
                            RTPMAP.matchEntire(value.substring("rtpmap:".length).trim())?.let { m ->
                                val pt = m.groupValues[1].toIntOrNull() ?: return@let
                                current.rtpmap[pt] = RtpMap(
                                    payloadType = pt,
                                    encoding = m.groupValues[2],
                                    clockRate = m.groupValues[3].toIntOrNull() ?: 90000,
                                    channels = m.groupValues[4].toIntOrNull(),
                                )
                            }
                        }
                        value.startsWith("fmtp:") && current != null -> {
                            val rest = value.substring("fmtp:".length).trim()
                            val sp = rest.indexOf(' ')
                            if (sp > 0) {
                                val pt = rest.substring(0, sp).toIntOrNull()
                                if (pt != null) {
                                    val params = current.fmtp.getOrPut(pt) { LinkedHashMap() }
                                    for (kv in rest.substring(sp + 1).split(';')) {
                                        val eq = kv.indexOf('=')
                                        if (eq > 0) {
                                            params[kv.substring(0, eq).trim().lowercase()] = kv.substring(eq + 1).trim()
                                        }
                                    }
                                }
                            }
                        }
                        value.startsWith("framerate:") && current != null -> {
                            current.framerate = value.substring("framerate:".length).trim().toDoubleOrNull()
                        }
                    }
                }
            }
        }

        val base = contentBase?.takeIf { it.isNotBlank() } ?: baseUrl
        val tracks = ArrayList<SdpVideoTrack>()
        for (b in builders) {
            if (b.type != "video") continue
            val mediaControl = b.control ?: sessionControl
            val controlUrl = resolveControl(base, mediaControl)
            for (pt in b.formats) {
                val map = b.rtpmap[pt] ?: continue
                val codec = codecOf(map.encoding) ?: continue
                val fmtp = b.fmtp[pt] ?: emptyMap()
                val sps = ArrayList<ByteArray>()
                val pps = ArrayList<ByteArray>()
                val vps = ArrayList<ByteArray>()
                if (codec == VideoCodec.H265) {
                    sps.addAll(decodeSprop(fmtp["sprop-sps"]))
                    pps.addAll(decodeSprop(fmtp["sprop-pps"]))
                    vps.addAll(decodeSprop(fmtp["sprop-vps"]))
                }
                for (nal in decodeSprop(fmtp["sprop-parameter-sets"])) {
                    when (codec) {
                        VideoCodec.H264 -> when (nal.firstOrNull()?.toInt()?.and(0x1F)) {
                            7 -> sps.add(nal)
                            8 -> pps.add(nal)
                        }
                        VideoCodec.H265 -> when (H265Nal.type(nal)) {
                            32 -> vps.add(nal)
                            33 -> sps.add(nal)
                            34 -> pps.add(nal)
                        }
                    }
                }
                tracks.add(
                    SdpVideoTrack(
                        payloadType = pt,
                        codec = codec,
                        clockRate = map.clockRate,
                        controlUrl = controlUrl,
                        sps = sps.distinctBy { it.contentHashCode() },
                        pps = pps.distinctBy { it.contentHashCode() },
                        vps = vps.distinctBy { it.contentHashCode() },
                        packetizationMode = fmtp["packetization-mode"]?.toIntOrNull(),
                        framerate = b.framerate,
                        profileLevelId = fmtp["profile-level-id"],
                    )
                )
            }
        }
        return SdpDescription(
            sessionControl = sessionControl,
            sessionName = sessionName,
            mediaTypes = builders.map { it.type },
            videoTracks = tracks,
        )
    }

    fun codecOf(encoding: String): VideoCodec? = when (encoding.trim().uppercase().replace(".", "").replace("-", "")) {
        "H264", "AVC" -> VideoCodec.H264
        "H265", "HEVC" -> VideoCodec.H265
        else -> null
    }

    /**
     * Resolves an SDP `a=control` value against the DESCRIBE URL / Content-Base.
     * RTSP servers commonly expose `trackID=1` relative to the stream URL
     * (e.g. rtsp://host:554/h264_stream/trackID=1).
     */
    fun resolveControl(base: String, control: String?): String {
        if (control.isNullOrBlank() || control == "*") return base
        val c = control.trim()
        if (c.startsWith("rtsp://", ignoreCase = true) || c.startsWith("rtsps://", ignoreCase = true)) return c
        // RFC 3986 network-path reference: an absolute-path control ("/trackID=1") replaces the
        // whole path of the base and keeps only scheme + authority.
        if (c.startsWith("/")) {
            val schemeEnd = base.indexOf("://")
            if (schemeEnd > 0) {
                val authority = base.substring(schemeEnd + 3).substringBefore('/').substringBefore('?')
                return base.substring(0, schemeEnd + 3) + authority + c
            }
        }
        val withoutQuery = base.substringBefore('?')
        val b = if (withoutQuery.endsWith("/")) withoutQuery else "$withoutQuery/"
        return b + c.trimStart('/')
    }

    /** Decodes comma-separated base64 NAL units (sprop-parameter-sets / sprop-sps / ...). */
    fun decodeSprop(value: String?): List<ByteArray> {
        if (value.isNullOrBlank()) return emptyList()
        val out = ArrayList<ByteArray>()
        for (part in value.split(',')) {
            val s = part.trim()
            if (s.isEmpty()) continue
            runCatching { Base64.getDecoder().decode(s) }.getOrNull()?.let { out.add(it) }
        }
        return out
    }

    private class MediaBuilder(
        val type: String,
        val port: Int,
        val proto: String,
        val formats: List<Int>,
    ) {
        val rtpmap = LinkedHashMap<Int, RtpMap>()
        val fmtp = LinkedHashMap<Int, MutableMap<String, String>>()
        var control: String? = null
        var framerate: Double? = null
    }
}
