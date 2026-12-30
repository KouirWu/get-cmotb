package org.cmotb.capture.connection

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.cmotb.capture.core.EventLog
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** One discovery hit. [method] tells the operator exactly how it was found. */
data class DiscoveredDevice(
    val host: String,
    val port: Int,
    val method: String,
    val label: String,
    val detail: String = "",
    val rtspConfirmed: Boolean = false,
)

data class DiscoveryReport(
    val prefix: String?,
    val hostsProbed: Int,
    val openDevices: List<DiscoveredDevice>,
    val sadpDevices: List<DiscoveredDevice>,
    val wsDiscoveryDevices: List<DiscoveredDevice>,
    val notes: List<String>,
    val elapsedMs: Long,
) {
    val allDevices: List<DiscoveredDevice>
        get() = (openDevices + sadpDevices + wsDiscoveryDevices).distinctBy { it.host }
}

object NetMath {
    /** "169.254.31.179" -> "169.254.31" (the /24 prefix); null when not a valid IPv4 literal. */
    fun prefix24(ipv4: String): String? {
        val parts = ipv4.trim().split('.')
        if (parts.size != 4) return null
        val nums = ArrayList<Int>(4)
        for (p in parts) {
            val n = p.toIntOrNull() ?: return null
            if (n !in 0..255) return null
            nums.add(n)
        }
        return "${nums[0]}.${nums[1]}.${nums[2]}"
    }

    /** All hosts .1-.254 in the /24, excluding the local address (and optional extras). */
    fun hostsIn24(prefix: String, exclude: Set<String> = emptySet()): List<String> =
        (1..254).map { "$prefix.$it" }.filter { it !in exclude }

    fun isIpv4Literal(value: String): Boolean {
        val parts = value.trim().split('.')
        if (parts.size != 4) return false
        return parts.all { p -> p.isNotEmpty() && p.all { it.isDigit() } && (p.toIntOrNull() ?: -1) in 0..255 }
    }
}

/**
 * Real UDP probes for SADP (Hikvision/EZVIZ discovery, UDP 37020) and ONVIF WS-Discovery (UDP 3702).
 *
 * These are best-effort: on the reference camera the SADP port was reported open by a scanner and
 * ONVIF did not answer during phase 1, so neither protocol has been verified against the device.
 * Only responses that actually arrive are reported, and the UI labels them as experimental.
 */
object DiscoveryPackets {
    const val SADP_ADDRESS = "239.255.255.250"
    const val SADP_PORT = 37020
    const val WS_DISCOVERY_ADDRESS = "239.255.255.250"
    const val WS_DISCOVERY_PORT = 3702

    fun sadpProbe(uuid: String = UUID.randomUUID().toString().uppercase()): ByteArray =
        ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
            "<Probe><Uuid>$uuid</Uuid><Types>inquiry</Types></Probe>").toByteArray(Charsets.UTF_8)

    fun wsDiscoveryProbe(messageId: String = "urn:uuid:${UUID.randomUUID()}"): ByteArray =
        ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
            "<e:Envelope xmlns:e=\"http://www.w3.org/2003/05/soap-envelope\" " +
            "xmlns:w=\"http://schemas.xmlsoap.org/ws/2004/08/addressing\" " +
            "xmlns:d=\"http://schemas.xmlsoap.org/ws/2005/04/discovery\" " +
            "xmlns:dn=\"http://www.onvif.org/ver10/network/wsdl\">" +
            "<e:Header><w:MessageID>$messageId</w:MessageID>" +
            "<w:To e:mustUnderstand=\"true\">urn:schemas-xmlsoap-org:ws:2005:04:discovery</w:To>" +
            "<w:Action e:mustUnderstand=\"true\">http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe</w:Action>" +
            "</e:Header><e:Body><d:Probe><d:Types>dn:NetworkVideoTransmitter</d:Types></d:Probe></e:Body></e:Envelope>")
            .toByteArray(Charsets.UTF_8)

    private fun tag(xml: String, name: String): String? =
        Regex("<(?:[A-Za-z0-9_]+:)?$name(?:\\s[^>]*)?>([^<]+)</(?:[A-Za-z0-9_]+:)?$name>")
            .find(xml)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }

    /** Parses a SADP ProbeMatch response; null if no device IP is present. */
    fun parseSadp(text: String): DiscoveredDevice? {
        val ip = tag(text, "DeviceIP") ?: return null
        if (!NetMath.isIpv4Literal(ip)) return null
        val desc = tag(text, "DeviceDescription") ?: tag(text, "DeviceSN") ?: "SADP device"
        val sn = tag(text, "DeviceSN")
        val fw = tag(text, "SoftwareVersion") ?: tag(text, "FirmwareVersion")
        val detail = buildString {
            if (sn != null) append("SN=$sn ")
            if (fw != null) append("fw=$fw")
        }.trim()
        return DiscoveredDevice(
            host = ip,
            port = 554,
            method = "SADP",
            label = desc,
            detail = detail,
            rtspConfirmed = false,
        )
    }

    /** Parses a WS-Discovery ProbeMatch; returns the host of the first XAddr (usually ONVIF port 8000). */
    fun parseWsDiscovery(text: String): DiscoveredDevice? {
        val xaddrs = tag(text, "XAddrs") ?: return null
        val first = xaddrs.split(Regex("\\s+")).firstOrNull { it.startsWith("http://") || it.startsWith("https://") }
            ?: return null
        val hostPort = first.substringAfter("://").substringBefore("/")
        val host = hostPort.substringBefore(":")
        val port = hostPort.substringAfter(":", "80").toIntOrNull() ?: 80
        if (!NetMath.isIpv4Literal(host)) return null
        val scopes = tag(text, "Scopes").orEmpty()
        val name = Regex("onvif://www\\.onvif\\.org/name/([^\\s]+)").find(scopes)?.groupValues?.getOrNull(1)
        return DiscoveredDevice(
            host = host,
            port = port,
            method = "WS-DISCOVERY",
            label = name ?: "ONVIF device",
            detail = "XAddrs=$first（ONVIF 端口，非 RTSP 端口；本机未验证 ONVIF 可用性）",
            rtspConfirmed = false,
        )
    }
}

object SubnetScanner {
    /**
     * Probes every host in [prefix]/24 on TCP [port] (default 554). Each socket is bound to
     * [route]. On connect it sends a plain RTSP OPTIONS and reads the first status line, so a hit
     * is either "TCP open, RTSP confirmed" or "TCP open, not RTSP".
     */
    suspend fun scan24(
        route: TransportRoute,
        prefix: String,
        port: Int = 554,
        connectTimeoutMs: Int = 450,
        concurrency: Int = 48,
        exclude: Set<String> = emptySet(),
        onProgress: (Int) -> Unit = {},
    ): List<DiscoveredDevice> = coroutineScope {
        val hosts = NetMath.hostsIn24(prefix, exclude)
        val sem = Semaphore(concurrency)
        val done = AtomicInteger(0)
        hosts.map { host ->
            async(Dispatchers.IO) {
                sem.withPermit {
                    val hit = probeTcp(route, host, port, connectTimeoutMs)
                    val n = done.incrementAndGet()
                    onProgress(n)
                    hit
                }
            }
        }.awaitAll().filterNotNull().sortedBy { it.host }
    }

    private fun probeTcp(route: TransportRoute, host: String, port: Int, timeoutMs: Int): DiscoveredDevice? {
        var socket: Socket? = null
        return try {
            socket = SocketConnector.tcp(route, host, port, connectTimeoutMs = timeoutMs)
            socket.soTimeout = 500
            val request = "OPTIONS rtsp://$host:$port/ RTSP/1.0\r\nCSeq: 1\r\nUser-Agent: CMOTB-Capture/0.1.0\r\n\r\n"
            socket.getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
            socket.getOutputStream().flush()
            val line = readLine(socket)
            if (line.startsWith("RTSP/")) {
                DiscoveredDevice(
                    host = host,
                    port = port,
                    method = "TCP$port + OPTIONS",
                    label = "RTSP endpoint",
                    detail = line.take(120),
                    rtspConfirmed = true,
                )
            } else {
                DiscoveredDevice(
                    host = host,
                    port = port,
                    method = "TCP$port",
                    label = "TCP open (not RTSP)",
                    detail = line.take(80),
                    rtspConfirmed = false,
                )
            }
        } catch (e: Exception) {
            null
        } finally {
            runCatching { socket?.close() }
        }
    }

    private fun readLine(socket: Socket): String {
        val buffer = ByteArray(256)
        val out = StringBuilder()
        var total = 0
        while (total < 3) {
            val n = socket.getInputStream().read(buffer)
            if (n <= 0) break
            out.append(String(buffer, 0, n, Charsets.US_ASCII))
            total++
            if (out.contains("\r\n")) break
        }
        return out.toString().substringBefore("\r\n").trim()
    }
}

object DeviceDiscovery {
    private const val MAX_UDP_SECONDS = 2

    /**
     * Full discovery run: /24 TCP probe (always, real connect + RTSP OPTIONS) plus best-effort
     * SADP and WS-Discovery UDP probes. Throws [TransportUnavailableException] when no bound
     * transport is available (production requires Ethernet).
     */
    suspend fun discover(
        ethernet: EthernetSnapshot,
        defaultNetwork: android.net.Network?,
        log: EventLog,
        scanTcp: Boolean = true,
        scanSadp: Boolean = true,
        scanWs: Boolean = true,
        port: Int = 554,
        onProgress: (String) -> Unit = {},
    ): DiscoveryReport = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        val route = TransportSelector.resolve(ethernet, defaultNetwork)
        val localIpv4 = route.localIpv4 ?: ethernet.ipv4
        val prefix = NetMath.prefix24(localIpv4 ?: "")
        val notes = ArrayList<String>()
        val open = ArrayList<DiscoveredDevice>()
        val sadp = ArrayList<DiscoveredDevice>()
        val ws = ArrayList<DiscoveredDevice>()
        var probed = 0
        notes += "传输路径：${route.label}" + if (route.isTestFallback) "（TEST ONLY，仅 Debug 联调）" else "（绑定 TRANSPORT_ETHERNET）"
        if (prefix == null) {
            notes += "未取得本机 IPv4 地址，无法确定 /24 网段；跳过 TCP 554 扫描。请确认以太网已连接并分配了 169.254.x.x 或局域网地址。"
        } else if (scanTcp) {
            onProgress("正在扫描 $prefix.0/24 TCP $port（真实连接 + RTSP OPTIONS）…")
            val hosts = SubnetScanner.scan24(
                route = route,
                prefix = prefix,
                port = port,
                exclude = setOfNotNull(localIpv4),
                onProgress = { done -> if (done % 32 == 0) onProgress("TCP $port 扫描：$done/254") },
            )
            probed = 254 - (if (localIpv4 != null && localIpv4.startsWith("$prefix.")) 1 else 0)
            open += hosts
            notes += "TCP $port：探测 $probed 个地址，命中 ${hosts.size} 个（RTSP 确认 ${hosts.count { it.rtspConfirmed }} 个）。仅 TCP 连通且 OPTIONS 有响应的主机被列出。"
        }
        if (scanSadp) {
            onProgress("正在发送 SADP 探测（UDP 37020）…")
            val r = udpProbe(route, "SADP", DiscoveryPackets.SADP_PORT, DiscoveryPackets.sadpProbe(), log) { text ->
                DiscoveryPackets.parseSadp(text)
            }
            sadp += r.first
            notes += r.second
        }
        if (scanWs) {
            onProgress("正在发送 WS-Discovery 探测（UDP 3702）…")
            val r = udpProbe(route, "WS-DISCOVERY", DiscoveryPackets.WS_DISCOVERY_PORT, DiscoveryPackets.wsDiscoveryProbe(), log) { text ->
                DiscoveryPackets.parseWsDiscovery(text)
            }
            ws += r.first
            notes += r.second
        }
        notes += "SADP / WS-Discovery 为尽力而为的 UDP 探测，本机未针对参考相机验证；未收到响应不代表设备不支持。"
        val report = DiscoveryReport(
            prefix = prefix,
            hostsProbed = probed,
            openDevices = open,
            sadpDevices = sadp,
            wsDiscoveryDevices = ws,
            notes = notes,
            elapsedMs = System.currentTimeMillis() - started,
        )
        log.info(
            "discovery",
            "scan prefix=${prefix ?: "-"} tcpOpen=${open.size} sadp=${sadp.size} ws=${ws.size} elapsed=${report.elapsedMs}ms",
        )
        report
    }

    private fun udpProbe(
        route: TransportRoute,
        name: String,
        port: Int,
        payload: ByteArray,
        log: EventLog,
        parse: (String) -> DiscoveredDevice?,
    ): Pair<List<DiscoveredDevice>, String> {
        val found = LinkedHashMap<String, DiscoveredDevice>()
        var socket: DatagramSocket? = null
        try {
            socket = SocketConnector.udp(route)
            socket.soTimeout = 350
            val group = InetAddress.getByName(DiscoveryPackets.SADP_ADDRESS)
            socket.send(DatagramPacket(payload, payload.size, InetSocketAddress(group, port)))
            val deadline = System.currentTimeMillis() + MAX_UDP_SECONDS * 1000L
            val buf = ByteArray(8192)
            while (System.currentTimeMillis() < deadline) {
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    socket.receive(packet)
                    val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                    val dev = parse(text)
                    if (dev != null) found.putIfAbsent(dev.host, dev)
                } catch (e: SocketTimeoutException) {
                    // keep listening until the deadline
                } catch (e: IOException) {
                    break
                }
            }
            val summary = if (found.isEmpty()) {
                "$name：已发送探测到 ${DiscoveryPackets.SADP_ADDRESS}:$port，${MAX_UDP_SECONDS}s 内未收到响应（本机未验证该协议）。"
            } else {
                "$name：收到 ${found.size} 个真实响应。"
            }
            return found.values.toList() to summary
        } catch (e: Exception) {
            runCatching { log.warn("discovery", "$name probe failed: ${e.javaClass.simpleName}: ${e.message}") }
            return emptyList<DiscoveredDevice>() to "$name：探测未能发送（${e.javaClass.simpleName}: ${e.message}）。"
        } finally {
            runCatching { socket?.close() }
        }
    }
}
