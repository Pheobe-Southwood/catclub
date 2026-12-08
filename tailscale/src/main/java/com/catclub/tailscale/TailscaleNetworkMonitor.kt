package com.catclub.tailscale

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.content.getSystemService
import com.github.kr328.clash.common.log.Log
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

internal class TailscaleNetworkMonitor(private val context: Context) {
    private data class NetworkEntry(
        val network: Network,
        @Volatile var capabilities: NetworkCapabilities? = null,
        @Volatile var linkProperties: LinkProperties? = null,
    )

    private data class Snapshot(
        val handleKey: String,
        val ifname: String,
        val gateway: String,
        val dnsCsv: String,
    )

    private val connectivity: ConnectivityManager? = context.getSystemService()
    private val entries = ConcurrentHashMap<Network, NetworkEntry>()
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "catts-netmon").apply { isDaemon = true }
    }

    @Volatile
    private var started = false

    @Volatile
    private var activeNetwork: Network? = null

    @Volatile
    private var lastSnapshot: Snapshot? = null

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                worker.execute {
                    runCatching { TailscaleNative.nativeFreeMemory() }
                }
            }
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val cm = connectivity ?: return
            val entry = entries.computeIfAbsent(network) { NetworkEntry(network) }
            runCatching {
                entry.capabilities = cm.getNetworkCapabilities(network)
                entry.linkProperties = cm.getLinkProperties(network)
            }
            schedulePublish()
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val entry = entries.computeIfAbsent(network) { NetworkEntry(network) }
            entry.capabilities = caps
            schedulePublish()
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            val entry = entries.computeIfAbsent(network) { NetworkEntry(network) }
            entry.linkProperties = linkProperties
            schedulePublish()
        }

        override fun onLost(network: Network) {
            entries.remove(network)
            schedulePublish()
        }

        override fun onUnavailable() {
            schedulePublish()
        }
    }

    fun start() {
        if (started) return
        started = true

        val cm = connectivity
        if (cm != null) {
            val req = NetworkRequest.Builder().apply {
                addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    addCapability(NetworkCapabilities.NET_CAPABILITY_FOREGROUND)
                }
                addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            }.build()

            runCatching { cm.registerNetworkCallback(req, networkCallback) }
                .onFailure { Log.w("TailscaleNetworkMonitor register failed", it) }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                runCatching {
                    val active = cm.activeNetwork
                    val caps = active?.let { cm.getNetworkCapabilities(it) }
                    if (active != null && caps != null && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                        entries[active] = NetworkEntry(active, caps, cm.getLinkProperties(active))
                        activeNetwork = active
                    }
                }
            }
        }

        runCatching {
            val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(screenReceiver, filter)
            }
        }

        schedulePublish()
    }

    fun stop() {
        if (!started) return
        started = false
        activeNetwork = null
        lastSnapshot = null
        entries.clear()

        runCatching { connectivity?.unregisterNetworkCallback(networkCallback) }
        runCatching { context.unregisterReceiver(screenReceiver) }
    }

    fun bindSocketToActiveNetwork(fd: Int): Boolean {
        val network = activeNetwork ?: return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return true
        }
        return try {
            ParcelFileDescriptor.fromFd(fd).use { pfd ->
                network.bindSocket(pfd.fileDescriptor)
            }
            true
        } catch (e: Exception) {
            Log.w("bindSocket($fd) failed: ${e.message}")
            false
        }
    }

    private fun schedulePublish() {
        if (!started) return
        worker.execute { publishBestNetwork() }
    }

    private fun publishBestNetwork() {
        if (!started) return

        val best = entries.values.minByOrNull { scoreEntry(it) }
        if (best == null) {
            activeNetwork = null
            val prev = lastSnapshot
            val empty = Snapshot("", "", "", "")
            if (prev != null && prev != empty) {
                lastSnapshot = empty
                TailscaleNative.nativeUpdateNetwork("", "", "", prev.handleKey.isNotEmpty())
            }
            return
        }

        activeNetwork = best.network
        val lp = best.linkProperties
        val handleKey = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            best.network.networkHandle.toString()
        } else {
            best.network.toString()
        }
        val ifname = lp?.interfaceName.orEmpty()
        val gateway = extractDefaultGateway(lp)
        val dnsCsv = lp?.dnsServers
            ?.mapNotNull { it.hostAddress }
            ?.distinct()
            ?.joinToString(",")
            .orEmpty()

        val next = Snapshot(handleKey, ifname, gateway, dnsCsv)
        val prev = lastSnapshot
        if (prev == next) return

        val networkChanged = prev != null && (prev.handleKey != next.handleKey || prev.ifname != next.ifname)
        lastSnapshot = next
        runCatching {
            TailscaleNative.nativeUpdateNetwork(ifname, gateway, dnsCsv, networkChanged)
        }.onFailure {
            Log.w("nativeUpdateNetwork failed", it)
        }
    }

    private fun extractDefaultGateway(lp: LinkProperties?): String {
        val routes = lp?.routes ?: return ""
        val ipv4 = routes.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway?.hostAddress
        if (!ipv4.isNullOrBlank()) return ipv4
        return routes.firstOrNull { it.isDefaultRoute && it.gateway != null }?.gateway?.hostAddress.orEmpty()
    }

    private fun scoreEntry(entry: NetworkEntry): Int {
        val caps = entry.capabilities ?: return 1000
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return 900

        val transportScore = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 0
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 10
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                caps.hasTransport(NetworkCapabilities.TRANSPORT_USB) -> 20
            caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> 30
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 40
            else -> 100
        }
        val validatedBonus = if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        ) 0 else 5
        return transportScore + validatedBonus
    }

    fun getInterfacesAsJson(): String {
        val out = ArrayList<AndroidInterfaceJson>()
        val nifs = runCatching {
            Collections.list(NetworkInterface.getNetworkInterfaces())
        }.getOrNull().orEmpty()

        for (nif in nifs) {
            runCatching {
                val addrs = ArrayList<AndroidAddrJson>()
                for (ia in nif.interfaceAddresses) {
                    val host = ia.address?.hostAddress ?: continue
                    addrs.add(AndroidAddrJson(ip = host, prefixLen = ia.networkPrefixLength.toInt()))
                }
                val supportsMulticast = runCatching { nif.supportsMulticast() }.getOrDefault(false)
                out.add(
                    AndroidInterfaceJson(
                        name = nif.name.orEmpty(),
                        index = nif.index,
                        mtu = runCatching { nif.mtu }.getOrDefault(1500),
                        up = runCatching { nif.isUp }.getOrDefault(false),
                        broadcast = supportsMulticast,
                        loopback = runCatching { nif.isLoopback }.getOrDefault(false),
                        pointToPoint = runCatching { nif.isPointToPoint }.getOrDefault(false),
                        multicast = supportsMulticast,
                        addrs = addrs,
                    )
                )
            }
        }

        if (out.isEmpty()) {
            var syntheticIndex = 1
            for (entry in entries.values) {
                val lp = entry.linkProperties ?: continue
                val ifname = lp.interfaceName?.takeIf { it.isNotBlank() } ?: continue
                val addrs = lp.linkAddresses.mapNotNull { la ->
                    val host = la.address?.hostAddress ?: return@mapNotNull null
                    AndroidAddrJson(ip = host, prefixLen = la.prefixLength)
                }
                out.add(
                    AndroidInterfaceJson(
                        name = ifname,
                        index = syntheticIndex++,
                        mtu = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) lp.mtu.takeIf { it > 0 } ?: 1500 else 1500,
                        up = true,
                        broadcast = true,
                        loopback = false,
                        pointToPoint = false,
                        multicast = true,
                        addrs = addrs,
                    )
                )
            }
        }

        return TailscaleJson.encodeInterfaces(out)
    }
}
