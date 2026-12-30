package org.cmotb.capture.protocol

/** Parsed RTP packet (RFC 3550) with arrival metadata filled in by the RTSP client. */
data class RtpPacket(
    val marker: Boolean,
    val payloadType: Int,
    val sequenceNumber: Int,
    val timestamp: Long,
    val ssrc: Long,
    val payload: ByteArray,
    val arrivalMonotonicMs: Long = 0,
    val arrivalUtcMs: Long = 0,
)

object RtpParser {
    /** Returns null for malformed/short/non-v2 packets. */
    fun parse(data: ByteArray): RtpPacket? {
        if (data.size < 12) return null
        val b0 = data[0].toInt() and 0xFF
        val version = b0 ushr 6
        if (version != 2) return null
        val padding = (b0 and 0x20) != 0
        val extension = (b0 and 0x10) != 0
        val csrcCount = b0 and 0x0F
        val b1 = data[1].toInt() and 0xFF
        val marker = (b1 and 0x80) != 0
        val payloadType = b1 and 0x7F
        var offset = 12 + csrcCount * 4
        if (offset > data.size) return null
        if (extension) {
            if (offset + 4 > data.size) return null
            val extWords = ((data[offset + 2].toInt() and 0xFF) shl 8) or (data[offset + 3].toInt() and 0xFF)
            offset += 4 + extWords * 4
            if (offset > data.size) return null
        }
        var end = data.size
        if (padding) {
            if (end <= offset) return null
            val pad = data[end - 1].toInt() and 0xFF
            if (pad == 0 || end - pad < offset) return null
            end -= pad
        }
        if (end < offset) return null

        fun u16(i: Int): Int = ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
        fun u32(i: Int): Long =
            ((data[i].toLong() and 0xFF) shl 24) or ((data[i + 1].toLong() and 0xFF) shl 16) or
                ((data[i + 2].toLong() and 0xFF) shl 8) or (data[i + 3].toLong() and 0xFF)

        return RtpPacket(
            marker = marker,
            payloadType = payloadType,
            sequenceNumber = u16(2),
            timestamp = u32(4),
            ssrc = u32(8),
            payload = data.copyOfRange(offset, end),
        )
    }
}

/**
 * Unwraps 32-bit RTP timestamps (90 kHz) into a signed 64-bit timeline that survives wrap-around
 * and small backward jumps.
 */
class RtpTimestampUnwrapper {
    private var haveLast = false
    private var last32 = 0L
    private var absolute = 0L

    fun unwrap(timestamp32: Long): Long {
        val t = timestamp32 and 0xFFFFFFFFL
        if (!haveLast) {
            haveLast = true
            last32 = t
            absolute = t
            return absolute
        }
        var delta = t - last32
        if (delta > 0x80000000L) delta -= 0x100000000L
        if (delta < -0x80000000L) delta += 0x100000000L
        absolute += delta
        last32 = t
        return absolute
    }

    fun reset() {
        haveLast = false
        last32 = 0L
        absolute = 0L
    }
}

/**
 * Tracks 16-bit RTP sequence numbers per access unit, flagging gaps and out-of-order packets.
 * [onPacket] must be called in arrival order.
 */
class RtpSequenceTracker {
    private var expected: Int? = null
    var lostTotal: Long = 0
        private set
    var gapEvents: Int = 0
        private set

    data class Result(val gap: Boolean, val lost: Int)

    fun onPacket(sequence: Int): Result {
        val seq = sequence and 0xFFFF
        val exp = expected
        if (exp == null) {
            expected = (seq + 1) and 0xFFFF
            return Result(false, 0)
        }
        val forward = (seq - exp) and 0xFFFF
        return when {
            forward == 0 -> {
                expected = (seq + 1) and 0xFFFF
                Result(false, 0)
            }
            forward in 1..32767 -> {
                expected = (seq + 1) and 0xFFFF
                lostTotal += forward
                gapEvents += 1
                Result(true, forward)
            }
            else -> {
                // Duplicate or late/out-of-order packet: flag the access unit but do not rewind.
                gapEvents += 1
                Result(true, 0)
            }
        }
    }

    fun reset() {
        expected = null
        lostTotal = 0
        gapEvents = 0
    }
}
