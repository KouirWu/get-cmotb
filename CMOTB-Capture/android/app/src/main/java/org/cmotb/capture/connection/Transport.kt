package org.cmotb.capture.connection

import android.net.Network
import org.cmotb.capture.BuildConfig
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException

/** The chosen local transport for one connection attempt. */
data class TransportRoute(
    val network: Network?,
    val interfaceName: String?,
    val localIpv4: String?,
    val label: String,
    val isTestFallback: Boolean,
)

class TransportUnavailableException(message: String, val reasonCode: String = "NO_ETHERNET") : Exception(message)

object TransportSelector {
    /**
     * Production: must use the TRANSPORT_ETHERNET network, never WiFi/cellular.
     * Debug-only: if TestTransportPolicy.allowNonEthernet is explicitly enabled in Settings,
     * fall back to the system default network for mock-RTSP smoke tests (clearly labelled).
     */
    fun resolve(state: EthernetSnapshot, defaultNetwork: Network?): TransportRoute {
        val eth = state.ethernetNetwork
        if (state.ethernetAvailable && eth != null) {
            val label = buildString {
                append(state.interfaceName ?: "eth0")
                state.ipv4Cidr?.let { append(' ').append(it) }
            }
            return TransportRoute(
                network = eth,
                interfaceName = state.interfaceName,
                localIpv4 = state.ipv4,
                label = label,
                isTestFallback = false,
            )
        }
        if (BuildConfig.ALLOW_TEST_TRANSPORT && TestTransportPolicy.allowNonEthernet) {
            val net = defaultNetwork
            if (net != null) {
                return TransportRoute(
                    network = net,
                    interfaceName = state.defaultInterfaceName ?: "default",
                    localIpv4 = null,
                    label = "TEST ONLY · 当前默认网络 ${state.defaultTransport}${state.defaultInterfaceName?.let { " ($it)" } ?: ""}",
                    isTestFallback = true,
                )
            }
            throw TransportUnavailableException(
                "已开启联调测试通道，但系统没有可用的默认网络。",
                "NO_TEST_NETWORK",
            )
        }
        val hint = if (BuildConfig.ALLOW_TEST_TRANSPORT && !TestTransportPolicy.allowNonEthernet) {
            "（联调提示：Debug 构建可在“设置 → 联调测试通道”开启“无以太网时允许使用当前网络（TEST ONLY）”后重试。）"
        } else ""
        throw TransportUnavailableException(
            "未检测到可用的以太网连接（TRANSPORT_ETHERNET）。请检查 USB 转以太网适配器与网线。" +
                "为安全起见，RTSP 不会回退到 WiFi 或移动数据。$hint",
            "NO_ETHERNET",
        )
    }
}

object SocketConnector {
    /** Creates a TCP socket, binds it to [route]'s Network and connects with a timeout. */
    fun tcp(route: TransportRoute, host: String, port: Int, connectTimeoutMs: Int = 5000): Socket {
        val socket = Socket()
        try {
            bind(socket, route)
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw TransportUnavailableException(
                "无法将 socket 绑定到 ${route.isTestFallbackLabel()}: ${e.javaClass.simpleName}: ${e.message}",
                "BIND_FAILED",
            )
        }
        try {
            socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
            socket.tcpNoDelay = true
            socket.keepAlive = true
            return socket
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
    }

    fun bind(socket: Socket, route: TransportRoute) {
        val net = route.network
        if (net != null) {
            net.bindSocket(socket)
        } else if (route.isTestFallback) {
            // loopback/mock via emulator default route does not need an explicit binding
        } else {
            throw SocketException("no Network to bind")
        }
    }

    /** UDP socket bound to [route]; used by SADP / WS-Discovery probes. */
    fun udp(route: TransportRoute): DatagramSocket {
        val socket = DatagramSocket(null)
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(0))
        val net = route.network
        if (net != null) net.bindSocket(socket)
        socket.soTimeout = 1000
        return socket
    }

    private fun TransportRoute.isTestFallbackLabel(): String =
        if (isTestFallback) "TEST ONLY 默认网络" else "以太网 ${label}"
}

fun closeQuietly(closeable: java.io.Closeable?) {
    runCatching { closeable?.close() }
}
