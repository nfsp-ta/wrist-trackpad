package io.github.nfsp_ta.wristtrackpad

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import java.io.Closeable
import java.io.IOException
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket

enum class Route(val label: String, val transport: Int) {
    WIFI("Direct Wi-Fi", NetworkCapabilities.TRANSPORT_WIFI),
    PHONE("Via phone", NetworkCapabilities.TRANSPORT_BLUETOOTH),
}

/** Holds a request for one kind of network; Wear OS otherwise prefers the phone's. */
class RouteNetwork(context: Context, val route: Route, private val onChange: (Network?) -> Unit) : Closeable {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val wifiLock = context.getSystemService(WifiManager::class.java)
        .createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "wrist-trackpad")
        .apply { setReferenceCounted(false) }

    @Volatile var network: Network? = null
        private set

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(n: Network) {
            network = n
            onChange(n)
        }

        override fun onLost(n: Network) {
            if (network == n) {
                network = null
                onChange(null)
            }
        }
    }

    init {
        cm.requestNetwork(NetworkRequest.Builder().addTransportType(route.transport).build(), callback)
        if (route == Route.WIFI) wifiLock.acquire()
    }

    /** UDP on Wi-Fi. TCP via the phone, since its proxy may not carry UDP. */
    fun open(host: String): Transport {
        val n = network ?: throw IOException("network not ready")
        val address = InetSocketAddress(host, Protocol.PORT)
        return if (route == Route.WIFI) {
            val socket = DatagramSocket()
            closingOnError(socket) { n.bindSocket(socket); UdpTransport(socket, address) }
        } else {
            val socket = Socket()
            closingOnError(socket) { n.bindSocket(socket); TcpTransport(socket, address) }
        }
    }

    override fun close() {
        cm.unregisterNetworkCallback(callback)
        if (wifiLock.isHeld) wifiLock.release()
    }

    private inline fun <T> closingOnError(socket: Closeable, block: () -> T): T = try {
        block()
    } catch (e: Exception) {
        socket.close()
        throw e as? IOException ?: IOException(e)
    }
}

/** Finds daemons announced over mDNS. onFound runs on the main thread. */
class Discovery(
    private val context: Context,
    network: Network,
    private val onFound: (name: String, host: String) -> Unit,
) : Closeable {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val multicast = context.getSystemService(WifiManager::class.java)
        .createMulticastLock("wrist-trackpad").apply { acquire() }
    private var closed = false

    private val listener = object : NsdManager.DiscoveryListener {
        override fun onServiceFound(info: NsdServiceInfo) = resolve(info)
        override fun onServiceLost(info: NsdServiceInfo) = Unit
        override fun onDiscoveryStarted(type: String) = Unit
        override fun onDiscoveryStopped(type: String) = Unit
        override fun onStartDiscoveryFailed(type: String, error: Int) = Unit
        override fun onStopDiscoveryFailed(type: String, error: Int) = Unit
    }

    init {
        nsd.discoverServices("_wristtrackpad._udp", NsdManager.PROTOCOL_DNS_SD, network, context.mainExecutor, listener)
    }

    @Suppress("DEPRECATION") // Its replacement keeps watching; one answer is enough here.
    private fun resolve(info: NsdServiceInfo) {
        nsd.resolveService(info, context.mainExecutor, object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, error: Int) = Unit
            override fun onServiceResolved(info: NsdServiceInfo) {
                val addresses = if (Build.VERSION.SDK_INT >= 34) info.hostAddresses else listOfNotNull(info.host)
                val host = addresses.firstOrNull { it is Inet4Address }?.hostAddress
                if (!closed && host != null) onFound(info.serviceName, host)
            }
        })
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { nsd.stopServiceDiscovery(listener) }
        multicast.release()
    }
}
