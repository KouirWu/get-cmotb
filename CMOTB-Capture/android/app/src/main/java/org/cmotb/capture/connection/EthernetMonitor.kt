package org.cmotb.capture.connection

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.cmotb.capture.BuildConfig
import org.cmotb.capture.core.EventLog
import java.net.Inet4Address

/**
 * Snapshot of the wired Ethernet transport as reported by ConnectivityManager.
 * [ethernetNetwork] is the Network object every RTSP socket is bound to.
 */
data class EthernetSnapshot(
    val ethernetAvailable: Boolean = false,
    val ethernetNetwork: Network? = null,
    val interfaceName: String? = null,
    val ipv4: String? = null,
    val ipv4All: List<String> = emptyList(),
    val prefixLength: Int? = null,
    val gateway: String? = null,
    val dnsServers: List<String> = emptyList(),
    val linkUp: Boolean = false,
    val defaultTransport: String = "unknown",
    val defaultIsEthernet: Boolean = false,
    val defaultNetwork: Network? = null,
    val defaultInterfaceName: String? = null,
    val lastEvent: String = "",
    val lastEventAtMs: Long = 0L,
    val permissionGranted: Boolean = true,
) {
    val ipv4Cidr: String?
        get() = ipv4?.let { ip -> if (prefixLength != null) "$ip/$prefixLength" else ip }
}

/**
 * Tracks TRANSPORT_ETHERNET networks with NetworkCallback + LinkProperties.
 * The wired camera link (169.254.x.x, local only) has no INTERNET capability, so the callback
 * request only filters on the Ethernet transport and never requires internet validation.
 */
class EthernetMonitor(
    context: Context,
    private val log: EventLog,
) {
    private val cm: ConnectivityManager? =
        runCatching { context.applicationContext.getSystemService(ConnectivityManager::class.java) }.getOrNull()

    private val _state = MutableStateFlow(EthernetSnapshot())
    val state: StateFlow<EthernetSnapshot> = _state

    @Volatile
    private var ethernetNetwork: Network? = null
    @Volatile
    private var defaultNetwork: Network? = null
    private var registered = false

    private val ethernetCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            ethernetNetwork = network
            log.info("ethernet", "Ethernet available: ${describeNetwork(network)}")
            refresh("以太网已连接")
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            if (ethernetNetwork == null || ethernetNetwork == network) {
                ethernetNetwork = network
                refresh("以太网链路属性变化")
            }
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            if (ethernetNetwork == null || ethernetNetwork == network) {
                ethernetNetwork = network
                refresh("以太网能力变化")
            }
        }

        override fun onLost(network: Network) {
            if (ethernetNetwork == network) {
                ethernetNetwork = null
                log.warn("ethernet", "Ethernet lost: ${describeNetwork(network)}")
                refresh("以太网已断开")
            }
        }

        override fun onUnavailable() {
            log.warn("ethernet", "No Ethernet transport available")
            refresh("未检测到以太网")
        }
    }

    private val defaultCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            defaultNetwork = network
            refresh("默认网络变化")
        }

        override fun onLost(network: Network) {
            if (defaultNetwork == network) defaultNetwork = null
            refresh("默认网络断开")
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            if (defaultNetwork == network) refresh("默认网络能力变化")
        }
    }

    fun start() {
        if (registered) return
        val manager = cm
        if (manager == null) {
            _state.value = EthernetSnapshot(permissionGranted = false, lastEvent = "ConnectivityManager 不可用")
            return
        }
        registered = true
        runCatching {
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .build()
            manager.registerNetworkCallback(request, ethernetCallback)
        }.onFailure {
            log.warn("ethernet", "registerNetworkCallback(ETHERNET) failed: ${it.javaClass.simpleName}: ${it.message}")
        }
        runCatching { manager.registerDefaultNetworkCallback(defaultCallback) }
            .onFailure { log.warn("ethernet", "registerDefaultNetworkCallback failed: ${it.javaClass.simpleName}") }
        refresh("以太网监控已启动")
    }

    fun stop() {
        if (!registered) return
        registered = false
        runCatching { cm?.unregisterNetworkCallback(ethernetCallback) }
        runCatching { cm?.unregisterNetworkCallback(defaultCallback) }
    }

    /** Re-reads ConnectivityManager state; safe to call from any thread. */
    fun refresh(reason: String = "") {
        val manager = cm ?: return
        val previous = _state.value
        val foundEthernet = runCatching {
            manager.allNetworks.firstOrNull { net ->
                manager.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
            }
        }.getOrNull() ?: ethernetNetwork
        if (foundEthernet != null) ethernetNetwork = foundEthernet
        val activeDefault = runCatching { manager.activeNetwork }.getOrNull()
        if (activeDefault != null) defaultNetwork = activeDefault

        val snapshot = buildSnapshot(foundEthernet, defaultNetwork)
        val event = when {
            reason.isNotEmpty() -> reason
            previous.ethernetAvailable != snapshot.ethernetAvailable ->
                if (snapshot.ethernetAvailable) "以太网已连接" else "以太网已断开"
            else -> previous.lastEvent
        }
        val withEvent = snapshot.copy(
            lastEvent = event,
            lastEventAtMs = if (reason.isNotEmpty() || event != previous.lastEvent) System.currentTimeMillis() else previous.lastEventAtMs,
        )
        _state.value = withEvent
    }

    private fun buildSnapshot(eth: Network?, default: Network?): EthernetSnapshot {
        val manager = cm ?: return EthernetSnapshot(permissionGranted = false)
        val ethCaps = eth?.let { runCatching { manager.getNetworkCapabilities(it) }.getOrNull() }
        val lp = eth?.let { runCatching { manager.getLinkProperties(it) }.getOrNull() }
        val v4: List<LinkAddress> = lp?.linkAddresses?.filter { it.address is Inet4Address } ?: emptyList()
        val primary = v4.firstOrNull()
        val gateway = lp?.routes?.firstOrNull { it.isDefaultRoute }?.gateway?.hostAddress
        val defaultCaps = default?.let { runCatching { manager.getNetworkCapabilities(it) }.getOrNull() }
        val defaultLp = default?.let { runCatching { manager.getLinkProperties(it) }.getOrNull() }
        val defaultTransport = when {
            defaultCaps == null -> "unknown"
            defaultCaps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETHERNET"
            defaultCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
            defaultCaps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELLULAR"
            defaultCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
            else -> "OTHER"
        }
        return EthernetSnapshot(
            ethernetAvailable = eth != null && ethCaps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true,
            ethernetNetwork = eth,
            interfaceName = lp?.interfaceName,
            ipv4 = primary?.address?.hostAddress,
            ipv4All = v4.mapNotNull { it.address?.hostAddress },
            prefixLength = primary?.prefixLength,
            gateway = gateway,
            dnsServers = lp?.dnsServers?.mapNotNull { it.hostAddress } ?: emptyList(),
            linkUp = lp != null && (v4.isNotEmpty() || lp.linkAddresses.isNotEmpty()),
            defaultTransport = defaultTransport,
            defaultIsEthernet = defaultTransport == "ETHERNET",
            defaultNetwork = default,
            defaultInterfaceName = defaultLp?.interfaceName,
            permissionGranted = true,
            lastEvent = _state.value.lastEvent,
            lastEventAtMs = _state.value.lastEventAtMs,
        )
    }

    private fun describeNetwork(network: Network): String {
        val manager = cm ?: return "net#$network"
        val lp = runCatching { manager.getLinkProperties(network) }.getOrNull()
        val v4 = lp?.linkAddresses?.firstOrNull { it.address is Inet4Address }
        return "${lp?.interfaceName ?: "eth?"} ${v4?.address?.hostAddress ?: "(no ipv4)"}"
    }

    /** Current Ethernet network, if any. */
    fun currentEthernet(): Network? = ethernetNetwork

    /** System default network (used ONLY by the debug-only test transport fallback). */
    fun currentDefault(): Network? = defaultNetwork ?: runCatching { cm?.activeNetwork }.getOrNull()

    fun defaultTransportLabel(): String = _state.value.defaultTransport
}

/**
 * Debug-only transport override for mock-RTSP smoke tests on emulators without Ethernet.
 * Release builds compile with ALLOW_TEST_TRANSPORT=false so this can never weaken production
 * Ethernet pinning. The toggle defaults to OFF and must be enabled explicitly in Settings.
 */
object TestTransportPolicy {
    @Volatile
    var allowNonEthernet: Boolean = false

    fun isAvailable(): Boolean = BuildConfig.ALLOW_TEST_TRANSPORT
}
