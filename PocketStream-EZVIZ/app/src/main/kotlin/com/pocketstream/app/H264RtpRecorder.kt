package com.pocketstream.app

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer

/**
 * Taps H.264 RTP packets (RFC 6184) from the local RTSP proxy and muxes the
 * original compressed access units into an MP4 with [MediaMuxer].
 *
 * No video decode or re-encode happens here: hardware decoding is only used by
 * the Media3 preview. Recording therefore keeps the camera's real frames
 * (including day/night transitions) bit-for-bit, without a second RTSP session.
 *
 * The EZVIZ stream is H.264 Main profile with no B-frames (verified with
 * ffprobe), so RTP timestamps map directly to presentation timestamps.
 *
 * Recording starts at the next IDR after Record is pressed (no pre-roll cache).
 */
class H264RtpRecorder {

    companion object {
        private const val TAG = "H264RtpRecorder"
        private const val PAYLOAD_TYPE_H264 = 96
    }

    private val lock = Any()
    private var active = false
    private var waitingKeyframe = true
    private var outputFile: File? = null
    private var width = 1920
    private var height = 1080

    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var muxer: MediaMuxer? = null
    private var trackIndex = -1
    private var muxerStarted = false

    private val pendingVcl = ArrayList<ByteArray>()
    private var fuBuffer: ByteArrayOutputStream? = null

    private var lastRawTimestamp: Int? = null
    private var unwrappedTicks: Long = 0
    private var baseTicks: Long = 0
    private var lastPtsUs: Long = -1
    private var samplesWritten = 0
    private var droppedBeforeKey = 0

    fun start(file: File, width: Int, height: Int): Boolean = synchronized(lock) {
        closeMuxerLocked()
        try {
            if (file.exists()) file.delete()
            outputFile = file
            this.width = width
            this.height = height
            waitingKeyframe = true
            active = true
            pendingVcl.clear()
            fuBuffer = null
            lastRawTimestamp = null
            unwrappedTicks = 0
            baseTicks = 0
            lastPtsUs = -1
            samplesWritten = 0
            droppedBeforeKey = 0
            Log.i(TAG, "recording armed: sps=${sps?.size}, pps=${pps?.size}, ${width}x$height -> ${file.name}")
            true
        } catch (e: Exception) {
            Log.e(TAG, "start failed", e)
            active = false
            false
        }
    }

    fun stop(): File? = synchronized(lock) {
        active = false
        closeMuxerLocked()
        pendingVcl.clear()
        fuBuffer = null
        val file = outputFile
        outputFile = null
        val ok = file != null && file.exists() && samplesWritten > 0 && file.length() > 0
        Log.i(TAG, "recording stopped: samples=$samplesWritten, droppedBeforeKey=$droppedBeforeKey, ok=$ok, size=${file?.length() ?: 0}")
        if (ok) file else {
            runCatching { file?.delete() }
            null
        }
    }

    fun isActive(): Boolean = synchronized(lock) { active }

    fun samplesWritten(): Int = synchronized(lock) { samplesWritten }

    fun onRtpPacket(channel: Int, packet: ByteArray) = synchronized(lock) {
        if (packet.size < 12) return
        val b0 = packet[0].toInt() and 0xFF
        if ((b0 ushr 6) != 2) return
        val b1 = packet[1].toInt() and 0xFF
        val pt = b1 and 0x7F
        if (pt != PAYLOAD_TYPE_H264) return
        val marker = (b1 and 0x80) != 0
        val csrcCount = b0 and 0x0F
        var offset = 12 + 4 * csrcCount
        if ((b0 and 0x10) != 0) {
            if (packet.size < offset + 4) return
            val extWords = readU16(packet, offset + 2)
            offset += 4 + extWords * 4
        }
        if (offset >= packet.size) return
        val timestamp = readU32(packet, 4).toInt()
        handleH264(packet, offset, packet.size - offset)
        if (marker) {
            endAccessUnit(timestamp)
        }
    }

    private fun handleH264(packet: ByteArray, offset: Int, length: Int) {
        if (length <= 0) return
        val nalType = packet[offset].toInt() and 0x1F
        when (nalType) {
            1, 2, 3, 4, 5 -> addVcl(packet.copyOfRange(offset, offset + length))
            7 -> sps = packet.copyOfRange(offset, offset + length)
            8 -> pps = packet.copyOfRange(offset, offset + length)
            24 -> { // STAP-A
                var i = offset + 1
                val end = offset + length
                while (i + 2 <= end) {
                    val size = readU16(packet, i)
                    i += 2
                    if (size <= 0 || i + size > end) break
                    handleSingleNal(packet.copyOfRange(i, i + size))
                    i += size
                }
            }
            28 -> { // FU-A
                if (length < 2) return
                val fuHeader = packet[offset + 1].toInt() and 0xFF
                val start = (fuHeader and 0x80) != 0
                val end = (fuHeader and 0x40) != 0
                val type = fuHeader and 0x1F
                if (start) {
                    val buf = ByteArrayOutputStream()
                    buf.write((packet[offset].toInt() and 0xE0) or type)
                    buf.write(packet, offset + 2, length - 2)
                    fuBuffer = buf
                    if (end) {
                        val nal = buf.toByteArray()
                        fuBuffer = null
                        handleSingleNal(nal)
                    }
                } else {
                    val buf = fuBuffer ?: return
                    buf.write(packet, offset + 2, length - 2)
                    if (end) {
                        val nal = buf.toByteArray()
                        fuBuffer = null
                        handleSingleNal(nal)
                    }
                }
            }
            else -> Unit
        }
    }

    private fun handleSingleNal(nal: ByteArray) {
        if (nal.isEmpty()) return
        when (val type = nal[0].toInt() and 0x1F) {
            7 -> sps = nal
            8 -> pps = nal
            1, 2, 3, 4, 5 -> addVcl(nal)
            else -> Unit
        }
    }

    private fun addVcl(nal: ByteArray) {
        if (!active) return
        // Keep the AU grouping: every VCL NAL until the RTP marker bit.
        pendingVcl.add(nal)
    }

    private fun endAccessUnit(rtpTimestamp: Int) {
        // Unwrap the 32-bit 90 kHz RTP timestamp.
        val last = lastRawTimestamp
        if (last == null) {
            lastRawTimestamp = rtpTimestamp
            unwrappedTicks = 0
        } else {
            unwrappedTicks += (rtpTimestamp - last).toInt()
            lastRawTimestamp = rtpTimestamp
        }
        if (pendingVcl.isEmpty()) return
        if (!active) {
            pendingVcl.clear()
            return
        }
        val hasIdr = pendingVcl.any { (it[0].toInt() and 0x1F) == 5 }
        if (waitingKeyframe) {
            if (!hasIdr || sps == null || pps == null) {
                droppedBeforeKey++
                pendingVcl.clear()
                return
            }
            if (!ensureMuxerLocked()) {
                pendingVcl.clear()
                return
            }
            waitingKeyframe = false
            baseTicks = unwrappedTicks
        }
        val target = muxer ?: run { pendingVcl.clear(); return }

        var ptsUs = ((unwrappedTicks - baseTicks) * 100L) / 9L
        if (ptsUs <= lastPtsUs) ptsUs = lastPtsUs + 1
        lastPtsUs = ptsUs

        var total = 0
        for (nal in pendingVcl) total += 4 + nal.size
        // MediaMuxer expects AVC sample data in Annex B (start-code separated) and
        // builds the AVCC length-prefixed samples / avcC itself. Feeding length
        // prefixes here would get wrapped again and break decoding.
        val buffer = ByteBuffer.allocate(total)
        for (nal in pendingVcl) {
            buffer.putInt(1) // 00 00 00 01 start code
            buffer.put(nal)
        }
        buffer.flip()
        val info = MediaCodec.BufferInfo().apply {
            set(0, buffer.remaining(), ptsUs, if (hasIdr) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
        }
        try {
            target.writeSampleData(trackIndex, buffer, info)
            samplesWritten++
        } catch (e: Exception) {
            Log.e(TAG, "writeSampleData failed at samples=$samplesWritten pts=$ptsUs", e)
        }
        pendingVcl.clear()
    }

    private fun ensureMuxerLocked(): Boolean {
        if (muxerStarted) return true
        val file = outputFile ?: return false
        val spsBytes = sps ?: return false
        val ppsBytes = pps ?: return false
        return try {
            val m = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            format.setByteBuffer("csd-0", ByteBuffer.wrap(nalWithStartCode(spsBytes)))
            format.setByteBuffer("csd-1", ByteBuffer.wrap(nalWithStartCode(ppsBytes)))
            format.setInteger(MediaFormat.KEY_FRAME_RATE, 15)
            trackIndex = m.addTrack(format)
            m.start()
            muxer = m
            muxerStarted = true
            Log.i(TAG, "muxer started: track=$trackIndex sps=${spsBytes.size}B pps=${ppsBytes.size}B")
            true
        } catch (e: Exception) {
            Log.e(TAG, "muxer start failed", e)
            false
        }
    }

    private fun closeMuxerLocked() {
        val m = muxer
        muxer = null
        trackIndex = -1
        muxerStarted = false
        if (m != null) {
            try {
                m.stop()
            } catch (e: Exception) {
                Log.w(TAG, "muxer stop: ${e.message}")
            }
            try {
                m.release()
            } catch (e: Exception) {
                Log.w(TAG, "muxer release: ${e.message}")
            }
        }
    }

    private fun nalWithStartCode(nal: ByteArray): ByteArray {
        val out = ByteArray(4 + nal.size)
        out[0] = 0; out[1] = 0; out[2] = 0; out[3] = 1
        System.arraycopy(nal, 0, out, 4, nal.size)
        return out
    }

    private fun readU16(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    private fun readU32(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFF) shl 24) or ((b[off + 1].toLong() and 0xFF) shl 16) or
            ((b[off + 2].toLong() and 0xFF) shl 8) or (b[off + 3].toLong() and 0xFF)
}
