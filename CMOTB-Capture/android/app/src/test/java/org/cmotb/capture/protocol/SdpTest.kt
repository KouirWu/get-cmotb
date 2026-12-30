package org.cmotb.capture.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** SDP parsing (RFC 4566/6184): control URLs, rtpmap/fmtp, sprop-parameter-sets, H.264/H.265. */
class SdpTest {

    // Synthetic SDP modelled on a typical 1080p H.264 camera; sprop values are arbitrary base64 NAL bytes.
    private val h264Sdp = listOf(
        "v=0",
        "o=- 1451996392474786 1 IN IP4 169.254.31.179",
        "s=Media Server",
        "c=IN IP4 0.0.0.0",
        "t=0 0",
        "a=control:*",
        "a=range:npt=0-",
        "m=video 0 RTP/AVP 96",
        "a=rtpmap:96 H264/90000",
        "a=fmtp:96 packetization-mode=1;profile-level-id=4D0028;sprop-parameter-sets=Z00AKJWFBQHixA==,aO4PyA==",
        "a=control:trackID=1",
        "a=framerate:15.0",
        "",
    ).joinToString("\r\n")

    private val h265Sdp = listOf(
        "v=0",
        "o=- 1 1 IN IP4 192.168.1.64",
        "s=H265 stream",
        "t=0 0",
        "a=control:*",
        "m=video 0 RTP/AVP 98",
        "a=rtpmap:98 H265/90000",
        "a=fmtp:98 MIME-type=video/H265;packetization-mode=1;sprop-vps=QAAAAAAAAA==;sprop-sps=QgEBAWAAAwAAAA==;sprop-pps=ROAAAA==",
        "a=control:trackID=2",
        "",
    ).joinToString("\r\n")

    @Test
    fun parsesH264VideoTrackAndSpropParameterSets() {
        val desc = SdpParser.parse(h264Sdp, "rtsp://169.254.31.179:554/h264_stream")
        assertEquals("Media Server", desc.sessionName)
        assertEquals(listOf("video"), desc.mediaTypes)
        assertEquals(1, desc.videoTracks.size)
        val t = desc.videoTracks[0]
        assertEquals(96, t.payloadType)
        assertEquals(VideoCodec.H264, t.codec)
        assertEquals(90000, t.clockRate)
        assertEquals("rtsp://169.254.31.179:554/h264_stream/trackID=1", t.controlUrl)
        assertEquals(96, desc.pickVideoTrack(null)!!.payloadType)
    }

    @Test
    fun decodesSpropAndFmtpFields() {
        val t = SdpParser.parse(h264Sdp, "rtsp://h:554/h264_stream").videoTracks[0]
        assertNotNull(t.sps)
        assertNotNull(t.pps)
        assertTrue(t.vps.isEmpty())
        assertEquals(1, t.sps!!.size)
        assertEquals(1, t.pps!!.size)
        assertEquals(0x67, t.sps!![0][0].toInt() and 0xff)
        assertEquals(0x4d, t.sps!![0][1].toInt() and 0xff)
        assertEquals(0x68, t.pps!![0][0].toInt() and 0xff)
        assertEquals(1, t.packetizationMode)
        assertEquals("4D0028", t.profileLevelId)
        assertEquals(15.0, t.framerate!!, 0.001)
    }

    @Test
    fun parsesH265TrackWithVpsSpsPps() {
        val desc = SdpParser.parse(h265Sdp, "rtsp://h:554/h265_stream")
        val t = desc.pickVideoTrack(VideoCodec.H265)!!
        assertEquals(VideoCodec.H265, t.codec)
        assertEquals(98, t.payloadType)
        assertNotNull(t.vps)
        assertNotNull(t.sps)
        assertNotNull(t.pps)
        assertEquals(0x40, t.vps!![0][0].toInt() and 0xff)
        assertEquals(0x42, t.sps!![0][0].toInt() and 0xff)
        assertEquals(0x44, t.pps!![0][0].toInt() and 0xff)
        assertEquals("rtsp://h:554/h265_stream/trackID=2", t.controlUrl)
    }

    @Test
    fun prefersRequestedCodecWhenBothTracksPresent() {
        val sdp = listOf(
            "v=0",
            "s=dual",
            "t=0 0",
            "a=control:*",
            "m=video 0 RTP/AVP 96",
            "a=rtpmap:96 H264/90000",
            "a=control:trackID=1",
            "m=video 0 RTP/AVP 97",
            "a=rtpmap:97 H265/90000",
            "a=control:trackID=2",
            "",
        ).joinToString("\r\n")
        val desc = SdpParser.parse(sdp, "rtsp://h/stream")
        assertEquals(2, desc.videoTracks.size)
        assertEquals(VideoCodec.H265, desc.pickVideoTrack(VideoCodec.H265)!!.codec)
        assertEquals(VideoCodec.H264, desc.pickVideoTrack(VideoCodec.H264)!!.codec)
        // AUTO falls back to the first track in SDP order.
        assertEquals(VideoCodec.H264, desc.pickVideoTrack(null)!!.codec)
        assertEquals(listOf(VideoCodec.H264, VideoCodec.H265), desc.availableCodecs)
    }

    @Test
    fun resolvesRelativeAbsoluteAndWildcardControls() {
        assertEquals("rtsp://h:554/base/stream/stream/trackID=1", SdpParser.resolveControl("rtsp://h:554/base/stream/", "stream/trackID=1"))
        // Absolute control wins over base.
        assertEquals("rtsp://h:554/other/track", SdpParser.resolveControl("rtsp://h:554/base/stream", "rtsp://h:554/other/track"))
        // "control:*" keeps the base URL.
        assertEquals("rtsp://h:554/base/stream/", SdpParser.resolveControl("rtsp://h:554/base/stream/", "*"))
        assertEquals("rtsp://h:554/base/stream/", SdpParser.resolveControl("rtsp://h:554/base/stream/", ""))
        // Leading slash is appended to the base authority.
        assertEquals("rtsp://h:554/trackID=1", SdpParser.resolveControl("rtsp://h:554/base/stream/", "/trackID=1"))
    }

    @Test
    fun usesContentBaseForRelativeControl() {
        val sdp = h264Sdp.replace("a=control:trackID=1", "a=control:track1")
        val desc = SdpParser.parse(sdp, "rtsp://h:554/live", contentBase = "rtsp://h:554/a/b/")
        assertEquals("rtsp://h:554/a/b/track1", desc.videoTracks[0].controlUrl)
    }

    @Test
    fun handlesSessionLevelControlFallback() {
        val sdp = listOf(
            "v=0",
            "s=no-media-control",
            "t=0 0",
            "a=control:rtsp://h:554/whole/session",
            "m=video 0 RTP/AVP 96",
            "a=rtpmap:96 H264/90000",
            "",
        ).joinToString("\r\n")
        val desc = SdpParser.parse(sdp, "rtsp://h:554/h264_stream")
        assertEquals("rtsp://h:554/whole/session", desc.videoTracks[0].controlUrl)
    }

    @Test
    fun codecNameMappingIsCaseInsensitive() {
        assertEquals(VideoCodec.H264, SdpParser.codecOf("H264"))
        assertEquals(VideoCodec.H264, SdpParser.codecOf("h264"))
        assertEquals(VideoCodec.H265, SdpParser.codecOf("H265"))
        assertEquals(VideoCodec.H265, SdpParser.codecOf("HEVC"))
        assertNull(SdpParser.codecOf("MP4V-ES"))
    }

    @Test
    fun unsupportedCodecTrackIsIgnoredAndYieldsNullPick() {
        val sdp = listOf(
            "v=0",
            "s=audio-only",
            "t=0 0",
            "m=audio 0 RTP/AVP 0",
            "a=rtpmap:0 PCMU/8000",
            "a=control:trackID=1",
            "m=video 0 RTP/AVP 96",
            "a=rtpmap:96 MP4V-ES/90000",
            "a=control:trackID=2",
            "",
        ).joinToString("\r\n")
        val desc = SdpParser.parse(sdp, "rtsp://h/stream")
        assertTrue(desc.videoTracks.isEmpty())
        assertNull(desc.pickVideoTrack(null))
    }

    @Test
    fun decodesCommaSeparatedSpropParameterSets() {
        val sets = SdpParser.decodeSprop("Z0IAH5WoFAFuQA==,aM48gA==")
        assertEquals(2, sets.size)
        assertEquals(0x67, sets[0][0].toInt() and 0xff)
        assertEquals(0x68, sets[1][0].toInt() and 0xff)
        assertTrue(SdpParser.decodeSprop("").isEmpty())
        assertTrue(SdpParser.decodeSprop("not-base64!!!").isEmpty())
    }

    @Test
    fun missingControlFallsBackToBaseUrl() {
        val sdp = listOf(
            "v=0",
            "s=no-control",
            "t=0 0",
            "m=video 0 RTP/AVP 96",
            "a=rtpmap:96 H264/90000",
            "",
        ).joinToString("\r\n")
        val t = SdpParser.parse(sdp, "rtsp://h:554/h264_stream").videoTracks[0]
        assertEquals("rtsp://h:554/h264_stream", t.controlUrl)
        assertFalse(t.controlUrl.contains("@"))
    }
}
