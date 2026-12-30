package org.cmotb.capture.protocol

import java.io.ByteArrayOutputStream

data class DepacketizedAccessUnit(
    val nals: List<ByteArray>,
    val complete: Boolean,
    val keyframe: Boolean,
    val isIdr: Boolean,
    val hasParameterSets: Boolean,
    val error: String? = null,
)

object AnnexB {
    val START_CODE = byteArrayOf(0, 0, 0, 1)

    fun join(nals: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        for (nal in nals) {
            out.write(START_CODE)
            out.write(nal)
        }
        return out.toByteArray()
    }
}

object H264Nal {
    const val TYPE_IDR = 5
    const val TYPE_SPS = 7
    const val TYPE_PPS = 8

    fun type(nal: ByteArray): Int = if (nal.isEmpty()) -1 else nal[0].toInt() and 0x1F
    fun isIdr(nal: ByteArray): Boolean = type(nal) == TYPE_IDR
    fun isParameterSet(nal: ByteArray): Boolean = type(nal) == TYPE_SPS || type(nal) == TYPE_PPS
}

object H265Nal {
    const val TYPE_IDR_W_RADL = 19
    const val TYPE_IDR_N_LP = 20
    const val TYPE_VPS = 32
    const val TYPE_SPS = 33
    const val TYPE_PPS = 34

    fun type(nal: ByteArray): Int = if (nal.size < 2) -1 else (nal[0].toInt() and 0x7E) shr 1
    fun isIdr(nal: ByteArray): Boolean = type(nal) == TYPE_IDR_W_RADL || type(nal) == TYPE_IDR_N_LP
    fun isKeyframeType(type: Int): Boolean = type in 16..21
    fun isParameterSet(nal: ByteArray): Boolean {
        val t = type(nal)
        return t == TYPE_VPS || t == TYPE_SPS || t == TYPE_PPS
    }
}

/**
 * RFC 6184 H.264 RTP payload depacketizer.
 * Supports single NAL unit packets, STAP-A and FU-A. STAP-B / MTAP / FU-B are flagged incomplete
 * (they are not used by the target cameras' packetization-mode=1 streams).
 */
class H264Depacketizer {
    fun depacketize(payloads: List<ByteArray>): DepacketizedAccessUnit {
        val nals = ArrayList<ByteArray>()
        var incomplete = false
        var error: String? = null
        var fu: ByteArrayOutputStream? = null
        var fuType = -1

        fun fail(msg: String) {
            incomplete = true
            if (error == null) error = msg
        }

        for (p in payloads) {
            if (p.isEmpty()) {
                fail("empty RTP payload")
                continue
            }
            val type = p[0].toInt() and 0x1F
            when (type) {
                in 1..23 -> {
                    if (fu != null) {
                        fail("FU-A interrupted by single NAL unit")
                        fu = null
                        fuType = -1
                    }
                    nals.add(p)
                }

                24 -> {
                    if (fu != null) {
                        fail("FU-A interrupted by STAP-A")
                        fu = null
                        fuType = -1
                    }
                    var off = 1
                    var ok = true
                    while (off + 2 <= p.size) {
                        val len = ((p[off].toInt() and 0xFF) shl 8) or (p[off + 1].toInt() and 0xFF)
                        off += 2
                        if (len <= 0 || off + len > p.size) {
                            ok = false
                            break
                        }
                        nals.add(p.copyOfRange(off, off + len))
                        off += len
                    }
                    if (!ok || off != p.size) fail("malformed STAP-A")
                }

                28 -> {
                    if (p.size < 3) {
                        fail("FU-A packet too short")
                        continue
                    }
                    val fuHeader = p[1].toInt() and 0xFF
                    val start = (fuHeader and 0x80) != 0
                    val end = (fuHeader and 0x40) != 0
                    val nalType = fuHeader and 0x1F
                    if (start) {
                        if (fu != null) fail("FU-A start before previous FU-A ended")
                        fu = ByteArrayOutputStream()
                        fuType = nalType
                        fu!!.write((p[0].toInt() and 0xE0) or nalType)
                        fu!!.write(p, 2, p.size - 2)
                        if (end) {
                            nals.add(fu!!.toByteArray())
                            fu = null
                            fuType = -1
                        }
                    } else {
                        val cur = fu
                        if (cur == null) {
                            fail("FU-A continuation without start")
                            continue
                        }
                        if (nalType != fuType) fail("FU-A NAL type changed mid-fragment")
                        cur.write(p, 2, p.size - 2)
                        if (end) {
                            nals.add(cur.toByteArray())
                            fu = null
                            fuType = -1
                        }
                    }
                }

                else -> {
                    fail("unsupported H.264 RTP packetization type $type")
                    if (type == 25 || type == 26 || type == 27 || type == 29) {
                        fu = null
                        fuType = -1
                    }
                }
            }
        }
        if (fu != null) fail("FU-A ended without end bit")

        val isIdr = nals.any { H264Nal.isIdr(it) }
        val hasSets = nals.any { H264Nal.isParameterSet(it) }
        val complete = !incomplete && nals.isNotEmpty()
        return DepacketizedAccessUnit(
            nals = nals,
            complete = complete,
            keyframe = isIdr,
            isIdr = isIdr,
            hasParameterSets = hasSets,
            error = if (complete) null else (error ?: "empty access unit"),
        )
    }
}

/**
 * RFC 7798 H.265/HEVC RTP payload depacketizer: single NAL unit, aggregation packet (AP, 48) and
 * fragmentation unit (FU, 49). PACI (50) is flagged incomplete.
 */
class H265Depacketizer {
    fun depacketize(payloads: List<ByteArray>): DepacketizedAccessUnit {
        val nals = ArrayList<ByteArray>()
        var incomplete = false
        var error: String? = null
        var fu: ByteArrayOutputStream? = null
        var fuType = -1

        fun fail(msg: String) {
            incomplete = true
            if (error == null) error = msg
        }

        for (p in payloads) {
            if (p.size < 2) {
                fail("RTP payload too short for HEVC")
                continue
            }
            val type = H265Nal.type(p)
            when {
                type in 0..47 -> {
                    if (fu != null) {
                        fail("FU interrupted by single NAL unit")
                        fu = null
                        fuType = -1
                    }
                    nals.add(p)
                }

                type == 48 -> {
                    if (fu != null) {
                        fail("FU interrupted by AP")
                        fu = null
                        fuType = -1
                    }
                    var off = 2
                    var ok = true
                    while (off + 2 <= p.size) {
                        val len = ((p[off].toInt() and 0xFF) shl 8) or (p[off + 1].toInt() and 0xFF)
                        off += 2
                        if (len < 2 || off + len > p.size) {
                            ok = false
                            break
                        }
                        nals.add(p.copyOfRange(off, off + len))
                        off += len
                    }
                    if (!ok || off != p.size) fail("malformed HEVC AP")
                }

                type == 49 -> {
                    if (p.size < 4) {
                        fail("FU packet too short")
                        continue
                    }
                    val fuHeader = p[2].toInt() and 0xFF
                    val start = (fuHeader and 0x80) != 0
                    val end = (fuHeader and 0x40) != 0
                    val nalType = fuHeader and 0x3F
                    if (start) {
                        if (fu != null) fail("FU start before previous FU ended")
                        val first = ((p[0].toInt() and 0x81) or (nalType shl 1)).toByte()
                        fu = ByteArrayOutputStream()
                        fuType = nalType
                        fu!!.write(first.toInt())
                        fu!!.write(p[1].toInt())
                        fu!!.write(p, 3, p.size - 3)
                        if (end) {
                            nals.add(fu!!.toByteArray())
                            fu = null
                            fuType = -1
                        }
                    } else {
                        val cur = fu
                        if (cur == null) {
                            fail("FU continuation without start")
                            continue
                        }
                        if (nalType != fuType) fail("FU NAL type changed mid-fragment")
                        cur.write(p, 3, p.size - 3)
                        if (end) {
                            nals.add(cur.toByteArray())
                            fu = null
                            fuType = -1
                        }
                    }
                }

                else -> fail("unsupported HEVC RTP packetization type $type")
            }
        }
        if (fu != null) fail("FU ended without end bit")

        val isIdr = nals.any { H265Nal.isIdr(it) }
        val key = nals.any { H265Nal.isKeyframeType(H265Nal.type(it)) }
        val hasSets = nals.any { H265Nal.isParameterSet(it) }
        val complete = !incomplete && nals.isNotEmpty()
        return DepacketizedAccessUnit(
            nals = nals,
            complete = complete,
            keyframe = key,
            isIdr = isIdr,
            hasParameterSets = hasSets,
            error = if (complete) null else (error ?: "empty access unit"),
        )
    }
}
