package org.cmotb.capture.protocol

data class VideoStreamInfo(
    val codec: VideoCodec,
    val width: Int? = null,
    val height: Int? = null,
)

/**
 * One access unit assembled from RTP packets, in Annex-B byte-stream form (4-byte start codes).
 * [receiveMonotonicMs] is the arrival time of the LAST RTP packet of the AU, as required by
 * timestamps.csv (`receive_monotonic_timestamp`).
 */
data class AccessUnit(
    val pts90k: Long,
    val annexb: ByteArray,
    val nals: List<ByteArray>,
    val keyframe: Boolean,
    val isIdr: Boolean,
    val complete: Boolean,
    val receiveMonotonicMs: Long,
    val receiveUtcMs: Long,
    val rtpSeqGap: Boolean,
    val rtpLostPackets: Int,
    val parameterSets: ParameterSets?,
    val hasConfigNal: Boolean,
    val streamInfo: VideoStreamInfo,
    val error: String? = null,
)

/**
 * Groups RTP packets into access units by timestamp and marker bit, in sequence order, and
 * depacketizes them for H.264 or H.265. Not thread-safe: call from a single reader coroutine.
 *
 * Complete AUs are delivered to the caller; incomplete AUs (missing FU fragments, sequence gaps
 * that break a frame) are reported with [AccessUnit.complete] = false and must NOT be written to
 * timestamps.csv or the muxer.
 */
class AccessUnitAssembler(
    val codec: VideoCodec,
    initialParameterSets: ParameterSets? = null,
    private val payloadType: Int? = null,
) {
    private val unwrapper = RtpTimestampUnwrapper()
    private val seqTracker = RtpSequenceTracker()
    private val pending = ArrayList<RtpPacket>()
    private var pendingPts: Long? = null
    private var pendingGap = false
    private var pendingLost = 0
    private var fuOpen = false
    private var gapBrokeFu = false
    private val h264 = H264Depacketizer()
    private val h265 = H265Depacketizer()

    private var sets: ParameterSets = initialParameterSets?.copyDeep() ?: ParameterSets()
    var streamInfo: VideoStreamInfo = VideoStreamInfo(codec, null, null)
        private set
    var droppedIncomplete = 0
        private set
    var droppedForeignPayload = 0
        private set
    var configChanges = 0
        private set
    var gapEvents = 0
        private set
    var lostPackets = 0
        private set

    /** Latest known parameter sets (from SDP, in-band NALs, or both). */
    val parameterSets: ParameterSets get() = sets

    fun onPacket(packet: RtpPacket): List<AccessUnit> {
        if (payloadType != null && packet.payloadType != payloadType) {
            droppedForeignPayload++
            return emptyList()
        }
        val pts = unwrapper.unwrap(packet.timestamp)
        val out = ArrayList<AccessUnit>(1)
        val prevPts = pendingPts
        if (prevPts != null && pts != prevPts) {
            finalizePending()?.let { out.add(it) }
        }
        if (pending.isEmpty()) {
            pendingPts = pts
            pendingGap = false
            pendingLost = 0
            fuOpen = false
            gapBrokeFu = false
        }
        pending.add(packet)
        val seq = seqTracker.onPacket(packet.sequenceNumber)
        if (seq.gap) {
            pendingGap = true
            pendingLost += seq.lost
            gapEvents++
            lostPackets += seq.lost
            // A sequence gap inside an FU means a fragment is missing. The depacketizer cannot
            // see the gap and would glue the remaining start/end fragments into a corrupt NAL.
            if (fuOpen) gapBrokeFu = true
        }
        fuOpen = fuOpenAfter(codec, packet.payload, fuOpen)
        if (packet.marker) {
            finalizePending()?.let { out.add(it) }
        }
        return out
    }

    /** Flushes any pending (unmarked) access unit; call at end of stream. */
    fun flush(): List<AccessUnit> {
        val au = finalizePending() ?: return emptyList()
        return listOf(au)
    }

    /** Drops any pending packets without emitting (used after fatal errors). */
    fun reset() {
        pending.clear()
        pendingPts = null
        pendingGap = false
        pendingLost = 0
        fuOpen = false
        gapBrokeFu = false
        unwrapper.reset()
        seqTracker.reset()
    }

    private fun finalizePending(): AccessUnit? {
        val pts = pendingPts
        if (pending.isEmpty() || pts == null) {
            pending.clear()
            pendingPts = null
            pendingGap = false
            pendingLost = 0
            fuOpen = false
            gapBrokeFu = false
            return null
        }
        val firstSeq = pending[0].sequenceNumber
        val sorted = pending.sortedBy { seqDelta(it.sequenceNumber, firstSeq) }
        val lastPacket = sorted.last()
        val gap = pendingGap
        val lost = pendingLost
        val brokeFu = gapBrokeFu
        pending.clear()
        pendingPts = null
        pendingGap = false
        pendingLost = 0
        fuOpen = false
        gapBrokeFu = false

        val depkt = when (codec) {
            VideoCodec.H264 -> h264.depacketize(sorted.map { it.payload })
            VideoCodec.H265 -> h265.depacketize(sorted.map { it.payload })
        }
        if (!depkt.complete || brokeFu) {
            droppedIncomplete++
            return AccessUnit(
                pts90k = pts,
                annexb = ByteArray(0),
                nals = emptyList(),
                keyframe = depkt.keyframe,
                isIdr = depkt.isIdr,
                complete = false,
                receiveMonotonicMs = lastPacket.arrivalMonotonicMs,
                receiveUtcMs = lastPacket.arrivalUtcMs,
                rtpSeqGap = gap,
                rtpLostPackets = lost,
                parameterSets = sets.copyDeep(),
                hasConfigNal = false,
                streamInfo = streamInfo,
                error = depkt.error ?: "RTP sequence gap broke a fragmented NAL unit",
            )
        }

        // Update stored parameter sets from in-band configuration NALs.
        val h264Sps = depkt.nals.filter { H264Nal.type(it) == H264Nal.TYPE_SPS }
        val h264Pps = depkt.nals.filter { H264Nal.type(it) == H264Nal.TYPE_PPS }
        val h265Vps = depkt.nals.filter { H265Nal.type(it) == H265Nal.TYPE_VPS }
        val h265Sps = depkt.nals.filter { H265Nal.type(it) == H265Nal.TYPE_SPS }
        val h265Pps = depkt.nals.filter { H265Nal.type(it) == H265Nal.TYPE_PPS }
        val newSps = if (codec == VideoCodec.H264) h264Sps else h265Sps
        val newPps = if (codec == VideoCodec.H264) h264Pps else h265Pps
        val newVps = if (codec == VideoCodec.H264) emptyList() else h265Vps
        var changedConfig = false
        if (newSps.isNotEmpty() || newPps.isNotEmpty() || newVps.isNotEmpty()) {
            val merged = ParameterSets(
                sps = if (newSps.isNotEmpty()) newSps else sets.sps,
                pps = if (newPps.isNotEmpty()) newPps else sets.pps,
                vps = if (newVps.isNotEmpty()) newVps else sets.vps,
            )
            if (!merged.sameAs(sets)) {
                changedConfig = true
                configChanges++
            }
            sets = merged
        }
        // Refresh stream dimensions from the most recent SPS (parsed in-band or from SDP).
        if (newSps.isNotEmpty() || streamInfo.width == null) {
            val info = SpsResolver.parse(codec, if (newSps.isNotEmpty()) newSps else sets.sps)
            if (info != null) {
                streamInfo = VideoStreamInfo(codec, info.width, info.height)
            }
        }

        return AccessUnit(
            pts90k = pts,
            annexb = AnnexB.join(depkt.nals),
            nals = depkt.nals,
            keyframe = depkt.keyframe,
            isIdr = depkt.isIdr,
            complete = true,
            receiveMonotonicMs = lastPacket.arrivalMonotonicMs,
            receiveUtcMs = lastPacket.arrivalUtcMs,
            rtpSeqGap = gap,
            rtpLostPackets = lost,
            parameterSets = sets.copyDeep(),
            hasConfigNal = newSps.isNotEmpty() || newPps.isNotEmpty() || newVps.isNotEmpty(),
            streamInfo = streamInfo,
            error = null,
        )
    }

    companion object {
        /** Signed 16-bit forward distance between two RTP sequence numbers. */
        fun seqDelta(seq: Int, base: Int): Int = ((seq - base + 32768) and 0xFFFF) - 32768

        /** Tracks whether a fragmented NAL unit is open after [payload] (H.264 FU-A / H.265 FU). */
        private fun fuOpenAfter(codec: VideoCodec, payload: ByteArray, previous: Boolean): Boolean {
            if (payload.isEmpty()) return previous
            return when (codec) {
                VideoCodec.H264 -> when (payload[0].toInt() and 0x1F) {
                    28 -> if (payload.size < 2) false else {
                        val h = payload[1].toInt() and 0xFF
                        val start = (h and 0x80) != 0
                        val end = (h and 0x40) != 0
                        when {
                            start && end -> false
                            start -> true
                            end -> false
                            else -> previous
                        }
                    }
                    else -> false
                }
                VideoCodec.H265 -> when ((payload[0].toInt() and 0x7E) shr 1) {
                    49 -> if (payload.size < 3) false else {
                        val h = payload[2].toInt() and 0xFF
                        val start = (h and 0x80) != 0
                        val end = (h and 0x40) != 0
                        when {
                            start && end -> false
                            start -> true
                            end -> false
                            else -> previous
                        }
                    }
                    else -> false
                }
            }
        }
    }
}
