package org.cmotb.capture.connection

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

/** Local /24 TCP discovery math + honest SADP / WS-Discovery packet & response parsing. */
class DiscoveryTest {

    @Test
    fun prefix24ExtractsFirstThreeOctets() {
        assertEquals("169.254.31", NetMath.prefix24("169.254.31.179"))
        assertEquals("192.168.1", NetMath.prefix24(" 192.168.1.64 "))
        assertEquals("10.0.0", NetMath.prefix24("10.0.0.1"))
        assertNull(NetMath.prefix24("169.254.31"))
        assertNull(NetMath.prefix24("169.254.31.179.1"))
        assertNull(NetMath.prefix24("169.254.31.256"))
        assertNull(NetMath.prefix24("a.b.c.d"))
        assertNull(NetMath.prefix24(""))
    }

    @Test
    fun hostsIn24CoversOneTo254AndExcludesLocalAddresses() {
        val all = NetMath.hostsIn24("169.254.31")
        assertEquals(254, all.size)
        assertEquals("169.254.31.1", all.first())
        assertEquals("169.254.31.254", all.last())
        val without = NetMath.hostsIn24("169.254.31", setOf("169.254.31.1", "169.254.31.178", "10.0.0.1"))
        assertEquals(252, without.size)
        assertFalse(without.contains("169.254.31.178"))
        assertTrue(without.contains("169.254.31.179"))
        // Never probes network (.0) or broadcast (.255).
        assertTrue(all.none { it.endsWith(".0") || it.endsWith(".255") })
    }

    @Test
    fun ipv4LiteralValidation() {
        assertTrue(NetMath.isIpv4Literal("169.254.31.179"))
        assertTrue(NetMath.isIpv4Literal("0.0.0.0"))
        assertTrue(NetMath.isIpv4Literal("255.255.255.255"))
        assertFalse(NetMath.isIpv4Literal("256.1.1.1"))
        assertFalse(NetMath.isIpv4Literal("1.2.3"))
        assertFalse(NetMath.isIpv4Literal("1.2.3.4.5"))
        assertFalse(NetMath.isIpv4Literal("1.2.3.x"))
        assertFalse(NetMath.isIpv4Literal("1.2.3."))
    }

    @Test
    fun sadpProbeCarriesUuidAndInquiryType() {
        val bytes = DiscoveryPackets.sadpProbe("11111111-2222-3333-4444-555555555555")
        val text = String(bytes, StandardCharsets.UTF_8)
        assertTrue(text.contains("<Uuid>11111111-2222-3333-4444-555555555555</Uuid>"))
        assertTrue(text.contains("<Types>inquiry</Types>"))
        assertTrue(text.startsWith("<?xml"))
    }

    @Test
    fun wsDiscoveryProbeIsAValidProbeForNetworkVideoTransmitter() {
        val text = String(DiscoveryPackets.wsDiscoveryProbe("urn:uuid:test-id"), StandardCharsets.UTF_8)
        assertTrue(text.contains("urn:uuid:test-id"))
        assertTrue(text.contains("NetworkVideoTransmitter"))
        assertTrue(text.contains("discovery/Probe"))
        assertTrue(text.contains("http://schemas.xmlsoap.org/ws/2005/04/discovery"))
        assertTrue(text.contains("<d:Probe>"))
        assertTrue(text.contains("</d:Probe>"))
        assertTrue(text.contains("soap-envelope"))
        assertTrue(text.contains("urn:schemas-xmlsoap-org:ws:2005:04:discovery"))
    }

    @Test
    fun parseSadpExtractsIpSnAndFirmware() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <ProbeMatch>
              <Uuid>abc</Uuid>
              <DeviceIP>169.254.31.179</DeviceIP>
              <DeviceDescription>CS-C6CN-3B2WFR</DeviceDescription>
              <DeviceSN>DS-123456</DeviceSN>
              <SoftwareVersion>V5.2.7 build 200109</SoftwareVersion>
            </ProbeMatch>
        """.trimIndent()
        val dev = DiscoveryPackets.parseSadp(xml)
        assertNotNull(dev)
        assertEquals("169.254.31.179", dev!!.host)
        assertEquals(554, dev.port)
        assertEquals("SADP", dev.method)
        assertEquals("CS-C6CN-3B2WFR", dev.label)
        assertTrue(dev.detail.contains("DS-123456"))
        assertTrue(dev.detail.contains("V5.2.7"))
        assertFalse(dev.rtspConfirmed)
    }

    @Test
    fun parseSadpFallsBackToSnAndRejectsMissingOrInvalidIp() {
        val xml = "<ProbeMatch><DeviceIP>10.0.0.5</DeviceIP><DeviceSN>SN-9</DeviceSN></ProbeMatch>"
        val dev = DiscoveryPackets.parseSadp(xml)!!
        assertEquals("SN-9", dev.label)
        assertNull(DiscoveryPackets.parseSadp("<ProbeMatch><DeviceSN>SN-9</DeviceSN></ProbeMatch>"))
        assertNull(DiscoveryPackets.parseSadp("<ProbeMatch><DeviceIP>not-an-ip</DeviceIP></ProbeMatch>"))
        assertNull(DiscoveryPackets.parseSadp("garbage"))
    }

    @Test
    fun parseWsDiscoveryExtractsHostPortAndName() {
        val xml = """
            <s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope">
              <s:Body><d:ProbeMatches xmlns:d="http://schemas.xmlsoap.org/ws/2005/04/discovery">
                <d:ProbeMatch>
                  <a:EndpointReference xmlns:a="http://schemas.xmlsoap.org/ws/2004/08/addressing">
                    <a:Address>urn:uuid:abc</a:Address>
                  </a:EndpointReference>
                  <d:Types>dn:NetworkVideoTransmitter</d:Types>
                  <d:Scopes>onvif://www.onvif.org/type/video_encoder onvif://www.onvif.org/name/EZVIZ-CAM onvif://www.onvif.org/hardware/CS-C6CN</d:Scopes>
                  <d:XAddrs>http://169.254.31.179:8000/onvif/device_service http://169.254.31.179:80/onvif/device_service</d:XAddrs>
                </d:ProbeMatch>
              </d:ProbeMatches></s:Body>
            </s:Envelope>
        """.trimIndent()
        val dev = DiscoveryPackets.parseWsDiscovery(xml)
        assertNotNull(dev)
        assertEquals("169.254.31.179", dev!!.host)
        assertEquals(8000, dev.port)
        assertEquals("WS-DISCOVERY", dev.method)
        assertEquals("EZVIZ-CAM", dev.label)
        assertFalse(dev.rtspConfirmed)
        assertTrue(dev.detail.contains("非 RTSP 端口"))
    }

    @Test
    fun parseWsDiscoveryRejectsMissingOrNonHttpXAddr() {
        assertNull(DiscoveryPackets.parseWsDiscovery("<XAddrs>soap.udp://169.254.31.179:3702</XAddrs>"))
        assertNull(DiscoveryPackets.parseWsDiscovery("<ProbeMatch><Scopes>x</Scopes></ProbeMatch>"))
        val port80 = DiscoveryPackets.parseWsDiscovery("<XAddrs>http://192.168.1.10/onvif/device_service</XAddrs>")
        assertEquals("192.168.1.10", port80!!.host)
        assertEquals(80, port80.port)
        assertNull(DiscoveryPackets.parseWsDiscovery("<XAddrs>http://not-ip:8000/x</XAddrs>"))
    }

    @Test
    fun discoveryReportDeduplicatesDevicesByHostAcrossMethods() {
        val tcp = DiscoveredDevice("169.254.31.179", 554, "TCP554 + OPTIONS", "RTSP endpoint", "Server: H264DVR", true)
        val sadp = DiscoveredDevice("169.254.31.179", 554, "SADP", "CS-C6CN-3B2WFR")
        val ws = DiscoveredDevice("169.254.31.180", 8000, "WS-DISCOVERY", "ONVIF device")
        val report = DiscoveryReport(
            prefix = "169.254.31",
            hostsProbed = 254,
            openDevices = listOf(tcp),
            sadpDevices = listOf(sadp),
            wsDiscoveryDevices = listOf(ws),
            notes = listOf("note"),
            elapsedMs = 1200,
        )
        assertEquals(2, report.allDevices.size)
        assertEquals("169.254.31.179", report.allDevices[0].host)
        assertEquals("169.254.31.180", report.allDevices[1].host)
    }
}
