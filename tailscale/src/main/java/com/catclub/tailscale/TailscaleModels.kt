package com.catclub.tailscale

import com.github.kr328.clash.common.log.Log
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

@Serializable
data class TailscaleStartParams(
    val stateDir: String,
    val hostname: String = "",
    val deviceModel: String = "",
    val osVersion: String = "",
    val controlURL: String = "",
    val acceptRoutes: Boolean = true,
    val acceptDns: Boolean = true,
    val shieldsUp: Boolean = false,
    val exitNodeID: String = "",
    val exitNodeAllowLan: Boolean = true,
    val bypassVpn: Boolean = true,
    val authKey: String = "",
)

@Serializable
data class TailscaleUpdateConfigParams(
    val hostname: String = "",
    val controlURL: String = "",
    val acceptRoutes: Boolean = true,
    val acceptDns: Boolean = true,
    val shieldsUp: Boolean = false,
    val exitNodeID: String = "",
    val exitNodeAllowLan: Boolean = true,
    val bypassVpn: Boolean = true,
    val wantRunning: Boolean = true,
)

@Serializable
data class TailscalePeer(
    val id: String = "",
    val hostName: String = "",
    val dnsName: String = "",
    val os: String = "",
    val tailscaleIPs: List<String> = emptyList(),
    val online: Boolean = false,
    val active: Boolean = false,
    val curAddr: String = "",
    val relay: String = "",
    val protocol: String = "",
    val exitNode: Boolean = false,
    val exitNodeOption: Boolean = false,
    val primaryRoutes: List<String> = emptyList(),
    val rxBytes: Long = 0L,
    val txBytes: Long = 0L,
) {
    val isPostQuantum: Boolean
        get() = protocol.contains("pq", ignoreCase = true) ||
            protocol.contains("hybrid", ignoreCase = true)

    val primaryIp: String
        get() = tailscaleIPs.firstOrNull { !it.contains(':') } ?: tailscaleIPs.firstOrNull().orEmpty()
}

@Serializable
data class TailscaleStatus(
    val running: Boolean = false,
    val backendState: String = "Stopped",
    val browseToURL: String = "",
    val selfIPs: List<String> = emptyList(),
    val selfHostName: String = "",
    val selfDNSName: String = "",
    val tailnetName: String = "",
    val magicDNSSuffix: String = "",
    val loginName: String = "",
    val version: String = "",
    val socksPort: Int = 0,
    val socksUsername: String = "",
    val socksPassword: String = "",
    val dnsPort: Int = 0,
    val splitDnsDomains: List<String> = emptyList(),
    val subnetRoutes: List<String> = emptyList(),
    val peerHosts: Map<String, String> = emptyMap(),
    val peerCount: Int = 0,
    val onlinePeerCount: Int = 0,
    val exitNodeID: String = "",
    val exitNodeOnline: Boolean = false,
    val health: List<String> = emptyList(),
    val peers: List<TailscalePeer> = emptyList(),
    val errorMessage: String = "",
) {
    val primarySelfIp: String
        get() = selfIPs.firstOrNull { !it.contains(':') } ?: selfIPs.firstOrNull().orEmpty()

    val isConnected: Boolean
        get() = running && backendState == "Running"

    val needsLogin: Boolean
        get() = running && (backendState == "NeedsLogin" || backendState == "NeedsMachineAuth")
}

@Serializable
data class TailscaleDiagnostics(
    val pid: Int = 0,
    val running: Boolean = false,
    val foreground: Boolean = false,
    val managed: Boolean = false,
    val ownerPid: Int = 0,
    val ownerTokenAlive: Boolean = false,
    val engineGeneration: Int = 0,
    val lastStopReason: String = "",
    val protectorAttached: Boolean = false,
    val protectorOwnerPid: Int = 0,
    val protectCalls: Long = 0L,
    val protectFailures: Long = 0L,
    val lastTrimLevel: Int = 0,
)

@Serializable
data class TailscaleClashBridgeConfig(
    val enabled: Boolean = false,
    val socksPort: Int = 0,
    val socksUsername: String = "",
    val socksPassword: String = "",
    val dnsPort: Int = 0,
    val acceptDns: Boolean = true,
    val acceptRoutes: Boolean = true,
    val magicDnsSuffix: String = "",
    val splitDnsDomains: List<String> = emptyList(),
    val subnetRoutes: List<String> = emptyList(),
    val peerHosts: Map<String, String> = emptyMap(),
    val exitNodeGlobal: Boolean = false,
    val exitNodeAllowLan: Boolean = true,
    val controlHost: String = "",
)

object TailscaleJson {
    val codec = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        coerceInputValues = true
        isLenient = true
    }

    fun decodeStatus(raw: String?): TailscaleStatus? {
        if (raw.isNullOrBlank()) return null
        return runCatching { codec.decodeFromString(TailscaleStatus.serializer(), raw) }
            .onFailure { Log.w("TailscaleJson.decodeStatus failed: ${it.message}", it) }
            .getOrNull()
    }

    fun decodeDiagnostics(raw: String?): TailscaleDiagnostics? {
        if (raw.isNullOrBlank()) return null
        return runCatching { codec.decodeFromString(TailscaleDiagnostics.serializer(), raw) }
            .onFailure { Log.w("TailscaleJson.decodeDiagnostics failed: ${it.message}", it) }
            .getOrNull()
    }

    fun encodeInterfaces(interfaces: List<AndroidInterfaceJson>): String {
        return codec.encodeToString(ListSerializer(AndroidInterfaceJson.serializer()), interfaces)
    }
}

@Serializable
data class AndroidAddrJson(
    val ip: String,
    val prefixLen: Int,
)

@Serializable
data class AndroidInterfaceJson(
    val name: String,
    val index: Int,
    val mtu: Int,
    val up: Boolean,
    val broadcast: Boolean,
    val loopback: Boolean,
    val pointToPoint: Boolean,
    val multicast: Boolean,
    val addrs: List<AndroidAddrJson> = emptyList(),
)
