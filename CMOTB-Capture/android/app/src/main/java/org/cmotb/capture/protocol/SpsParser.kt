package org.cmotb.capture.protocol

import java.io.ByteArrayOutputStream

data class SpsInfo(val width: Int, val height: Int, val profileIdc: Int? = null, val levelIdc: Int? = null)

/** Exp-Golomb bit reader over an RBSP. */
internal class BitReader(private val data: ByteArray) {
    private var bit = 0
    private val totalBits = data.size * 8

    fun u(n: Int): Int {
        if (n == 0) return 0
        if (n > 31) throw IllegalArgumentException("u(n) too wide")
        if (bit + n > totalBits) throw IllegalArgumentException("bitstream overrun")
        var v = 0
        repeat(n) {
            val byteIndex = bit ushr 3
            val b = (data[byteIndex].toInt() ushr (7 - (bit and 7))) and 1
            v = (v shl 1) or b
            bit++
        }
        return v
    }

    fun skip(n: Int) {
        if (bit + n > totalBits) throw IllegalArgumentException("bitstream overrun")
        bit += n
    }

    fun ue(): Int {
        var leadingZeros = 0
        while (u(1) == 0) {
            leadingZeros++
            if (leadingZeros > 31) throw IllegalArgumentException("exp-golomb too long")
        }
        if (leadingZeros == 0) return 0
        return ((1 shl leadingZeros) - 1) + u(leadingZeros)
    }

    fun se(): Int {
        val k = ue()
        return if (k % 2 == 0) -(k / 2) else (k + 1) / 2
    }
}

internal fun rbspFromNal(nal: ByteArray, headerBytes: Int): ByteArray {
    val out = ByteArrayOutputStream()
    var zeros = 0
    for (i in headerBytes until nal.size) {
        val b = nal[i].toInt() and 0xFF
        if (zeros >= 2 && b == 3) {
            zeros = 0
            continue
        }
        out.write(b)
        zeros = if (b == 0) zeros + 1 else 0
    }
    return out.toByteArray()
}

/** Minimal H.264 SPS parser: extracts cropped frame width/height (and profile/level). */
object H264SpsParser {
    private val HIGH_PROFILES = setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)

    fun parse(spsNal: ByteArray): SpsInfo? {
        if (spsNal.size < 4) return null
        val nalType = spsNal[0].toInt() and 0x1F
        if (nalType != H264Nal.TYPE_SPS) return null
        return try {
            val r = BitReader(rbspFromNal(spsNal, 1))
            val profileIdc = r.u(8)
            r.skip(8) // constraint flags + reserved
            val levelIdc = r.u(8)
            r.ue() // seq_parameter_set_id
            var chromaFormatIdc = 1
            if (profileIdc in HIGH_PROFILES) {
                chromaFormatIdc = r.ue()
                if (chromaFormatIdc == 3) r.skip(1) // separate_colour_plane_flag
                r.ue() // bit_depth_luma_minus8
                r.ue() // bit_depth_chroma_minus8
                r.skip(1) // qpprime_y_zero_transform_bypass_flag
                if (r.u(1) == 1) { // seq_scaling_matrix_present_flag
                    val count = if (chromaFormatIdc != 3) 8 else 12
                    for (i in 0 until count) {
                        if (r.u(1) == 1) skipScalingList(r, if (i < 6) 16 else 64)
                    }
                }
            }
            r.ue() // log2_max_frame_num_minus4
            val pocType = r.ue()
            if (pocType == 0) {
                r.ue()
            } else if (pocType == 1) {
                r.skip(1)
                r.se()
                r.se()
                val n = r.ue()
                if (n > 255) throw IllegalArgumentException("poc cycle too long")
                repeat(n) { r.se() }
            }
            r.ue() // max_num_ref_frames
            r.skip(1) // gaps_in_frame_num_value_allowed_flag
            val picWidthInMbs = r.ue() + 1
            val picHeightInMapUnits = r.ue() + 1
            val frameMbsOnly = r.u(1)
            if (frameMbsOnly == 0) r.skip(1) // mb_adaptive_frame_field_flag
            r.skip(1) // direct_8x8_inference_flag
            var cropLeft = 0
            var cropRight = 0
            var cropTop = 0
            var cropBottom = 0
            if (r.u(1) == 1) {
                cropLeft = r.ue()
                cropRight = r.ue()
                cropTop = r.ue()
                cropBottom = r.ue()
            }
            val subWidthC = if (chromaFormatIdc == 1 || chromaFormatIdc == 2) 2 else 1
            val subHeightC = if (chromaFormatIdc == 1) 2 else 1
            val cropUnitX = subWidthC
            val cropUnitY = subHeightC * (2 - frameMbsOnly)
            val width = picWidthInMbs * 16 - (cropLeft + cropRight) * cropUnitX
            val height = (2 - frameMbsOnly) * picHeightInMapUnits * 16 - (cropTop + cropBottom) * cropUnitY
            if (width <= 0 || height <= 0 || width > 16384 || height > 16384) null
            else SpsInfo(width, height, profileIdc, levelIdc)
        } catch (e: Exception) {
            null
        }
    }

    private fun skipScalingList(r: BitReader, size: Int) {
        var lastScale = 8
        var nextScale = 8
        for (j in 0 until size) {
            if (nextScale != 0) {
                val delta = r.se()
                nextScale = (lastScale + delta + 256) % 256
            }
            lastScale = if (nextScale == 0) lastScale else nextScale
        }
    }
}

/** Minimal H.265 SPS parser: skips profile_tier_level and extracts cropped width/height. */
object H265SpsParser {
    fun parse(spsNal: ByteArray): SpsInfo? {
        if (spsNal.size < 6) return null
        if (H265Nal.type(spsNal) != H265Nal.TYPE_SPS) return null
        return try {
            val r = BitReader(rbspFromNal(spsNal, 2))
            r.skip(4) // sps_video_parameter_set_id(4)
            val maxSubLayersMinus1 = r.u(3)
            r.skip(1) // sps_temporal_id_nesting_flag
            val profileIdc = parseProfileTierLevel(r, maxSubLayersMinus1)
            r.ue() // sps_seq_parameter_set_id
            val chromaFormatIdc = r.ue()
            if (chromaFormatIdc == 3) r.skip(1) // separate_colour_plane_flag
            val width = r.ue()
            val height = r.ue()
            val cropLeft: Int
            val cropRight: Int
            val cropTop: Int
            val cropBottom: Int
            if (r.u(1) == 1) {
                cropLeft = r.ue()
                cropRight = r.ue()
                cropTop = r.ue()
                cropBottom = r.ue()
            } else {
                cropLeft = 0; cropRight = 0; cropTop = 0; cropBottom = 0
            }
            val subWidthC = if (chromaFormatIdc == 1 || chromaFormatIdc == 2) 2 else 1
            val subHeightC = if (chromaFormatIdc == 1) 2 else 1
            val outW = width - (cropLeft + cropRight) * subWidthC
            val outH = height - (cropTop + cropBottom) * subHeightC
            if (outW <= 0 || outH <= 0 || outW > 16384 || outH > 16384) null
            else SpsInfo(outW, outH, profileIdc, null)
        } catch (e: Exception) {
            null
        }
    }

    /** Parses general profile_tier_level, returning general_profile_idc (or null). */
    private fun parseProfileTierLevel(r: BitReader, maxSubLayersMinus1: Int): Int? {
        r.skip(2) // general_profile_space
        r.skip(1) // general_tier_flag
        val profileIdc = r.u(5)
        r.skip(32) // general_profile_compatibility_flag[32]
        r.skip(48) // general constraint flags (4 source + 44 constraint)
        r.skip(8) // general_level_idc
        val profilePresent = BooleanArray(maxSubLayersMinus1)
        val levelPresent = BooleanArray(maxSubLayersMinus1)
        for (i in 0 until maxSubLayersMinus1) {
            profilePresent[i] = r.u(1) == 1
            levelPresent[i] = r.u(1) == 1
        }
        if (maxSubLayersMinus1 > 0) {
            for (i in maxSubLayersMinus1 until 8) r.skip(2)
        }
        for (i in 0 until maxSubLayersMinus1) {
            if (profilePresent[i]) {
                r.skip(2 + 1 + 5 + 32 + 48)
            }
            if (levelPresent[i]) r.skip(8)
        }
        return profileIdc
    }
}

object SpsResolver {
    /** Parses the first SPS in [nals] for the given codec. */
    fun parse(codec: VideoCodec, nals: List<ByteArray>): SpsInfo? = when (codec) {
        VideoCodec.H264 -> nals.firstNotNullOfOrNull { H264SpsParser.parse(it) }
        VideoCodec.H265 -> nals.firstNotNullOfOrNull { H265SpsParser.parse(it) }
    }
}

/** Parameters required to build MediaFormat CSD for H.264 / H.265. */
data class ParameterSets(
    val sps: List<ByteArray> = emptyList(),
    val pps: List<ByteArray> = emptyList(),
    val vps: List<ByteArray> = emptyList(),
) {
    fun sameAs(other: ParameterSets?): Boolean =
        other != null && nalsEqual(sps, other.sps) && nalsEqual(pps, other.pps) && nalsEqual(vps, other.vps)

    fun isCompleteFor(codec: VideoCodec): Boolean = when (codec) {
        VideoCodec.H264 -> sps.isNotEmpty() && pps.isNotEmpty()
        VideoCodec.H265 -> vps.isNotEmpty() && sps.isNotEmpty() && pps.isNotEmpty()
    }

    fun copyDeep(): ParameterSets = ParameterSets(
        sps = sps.map { it.copyOf() },
        pps = pps.map { it.copyOf() },
        vps = vps.map { it.copyOf() },
    )

    companion object {
        fun fromTrack(track: SdpVideoTrack): ParameterSets =
            ParameterSets(sps = track.sps, pps = track.pps, vps = track.vps)
    }
}

fun nalsEqual(a: List<ByteArray>, b: List<ByteArray>): Boolean =
    a.size == b.size && a.indices.all { a[it].contentEquals(b[it]) }
