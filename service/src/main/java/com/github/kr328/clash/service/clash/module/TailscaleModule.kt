package com.github.kr328.clash.service.clash.module

import android.app.Service
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import com.catclub.tailscale.IVpnProtector
import com.catclub.tailscale.TailscaleClashBridgeConfig
import com.catclub.tailscale.TailscaleClient
import com.catclub.tailscale.TailscaleJson
import com.catclub.tailscale.TailscaleStartParams
import com.catclub.tailscale.TailscaleStatus
import com.catclub.tailscale.TailscaleUpdateConfigParams
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.service.store.ServiceStore
import com.github.kr328.clash.service.util.sendTailscaleRoutingChanged
import com.github.kr328.clash.service.util.sendTailscaleStateChanged
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URI

class TailscaleModule(
    service: Service,
    private val vpn: VpnService?,
) : Module<Unit>(service) {
    private val store = ServiceStore(service)
    private val client = TailscaleClient(service)

    private data class RoutingFingerprint(
        val enabled: Boolean,
        val socksPort: Int,
        val socksUsername: String,
        val socksPassword: String,
        val dnsPort: Int,
        val acceptDns: Boolean,
        val acceptRoutes: Boolean,
        val magicDnsSuffix: String,
        val splitDnsDomains: List<String>,
        val subnetRoutes: List<String>,
        val peerHosts: Map<String, String>,
        val exitNodeGlobal: Boolean,
        val exitNodeAllowLan: Boolean,
        val controlHost: String,
    )

    private val protector = object : IVpnProtector.Stub() {
        override fun protect(fd: ParcelFileDescriptor?): Boolean {
            if (fd == null) return false
            return try {
                vpn?.protect(fd.fd) ?: true
            } finally {
                runCatching { fd.close() }
            }
        }
    }

    private var engineRunning = false
    private var lastRoutingFingerprint: RoutingFingerprint? = null
    private var lastUiSummary: String? = null
    private var lastUiConnected: Boolean? = null

    override suspend fun run() = coroutineScope {
        val broadcasts = receiveBroadcast {
            addAction(Intents.ACTION_TAILSCALE_CONFIG_CHANGED)
        }

        val collectorJob = launch {
            client.status.collectLatest { st ->
                if (st != null) {
                    handleStatusUpdate(st)
                }
            }
        }

        try {
            reconcile(forceApply = false)

            for (ignored in broadcasts) {
                reconcile(forceApply = true)
            }
        } finally {
            collectorJob.cancel()
            withContext(NonCancellable) {
                teardownBridgeAndEngine()
            }
        }
    }

    private suspend fun reconcile(forceApply: Boolean) {
        if (!store.tailscaleEnabled) {
            if (engineRunning) {
                runCatching { client.stopEngine() }
                client.setVpnProtector(null)
                client.unbind()
                engineRunning = false
            }
            applyBridgeIfChanged(null)
            publishUiState(connected = false, summary = "")
            return
        }

        val exitNodeId = store.tailscaleExitNodeId.trim()
        val exitNodeGlobal = store.tailscaleExitNodeGlobal && exitNodeId.isNotEmpty()
        val effectiveBypassVpn = if (exitNodeGlobal) true else store.tailscaleBypassVpn
        val hostname = store.tailscaleHostname.trim().ifEmpty { Build.MODEL ?: "android" }
        val controlUrl = store.tailscaleControlUrl.trim()

        try {
            client.setVpnProtector(if (vpn != null) protector else null)
            client.bind(important = true)

            val status = if (!engineRunning) {
                val stateDir = service.filesDir.resolve("tailscale").apply { mkdirs() }.absolutePath
                val started = client.startEngine(
                    TailscaleStartParams(
                        stateDir = stateDir,
                        hostname = hostname,
                        deviceModel = Build.MODEL.orEmpty(),
                        osVersion = Build.VERSION.RELEASE.orEmpty(),
                        controlURL = controlUrl,
                        acceptRoutes = store.tailscaleAcceptRoutes,
                        acceptDns = store.tailscaleAcceptDns,
                        shieldsUp = store.tailscaleShieldsUp,
                        exitNodeID = exitNodeId,
                        exitNodeAllowLan = store.tailscaleExitNodeAllowLan,
                        bypassVpn = effectiveBypassVpn,
                    )
                )
                engineRunning = true
                started
            } else if (forceApply) {
                client.applyConfig(
                    TailscaleUpdateConfigParams(
                        hostname = hostname,
                        controlURL = controlUrl,
                        acceptRoutes = store.tailscaleAcceptRoutes,
                        acceptDns = store.tailscaleAcceptDns,
                        shieldsUp = store.tailscaleShieldsUp,
                        exitNodeID = exitNodeId,
                        exitNodeAllowLan = store.tailscaleExitNodeAllowLan,
                        bypassVpn = effectiveBypassVpn,
                        wantRunning = true,
                    )
                )
            } else {
                return
            }

            handleStatusUpdate(status)
        } catch (e: Exception) {
            Log.w("TailscaleModule reconcile failed: ${e.message}", e)
            publishUiState(connected = false, summary = e.message.orEmpty())
        }
    }

    private fun handleStatusUpdate(status: TailscaleStatus) {
        if (!store.tailscaleEnabled || !status.running) {
            applyBridgeIfChanged(null)
            publishUiState(connected = false, summary = "")
            return
        }

        val exitNodeId = store.tailscaleExitNodeId.trim()
        val exitNodeGlobal = store.tailscaleExitNodeGlobal && exitNodeId.isNotEmpty()
        val controlHost = extractHost(store.tailscaleControlUrl)

        val fp = if (status.socksPort > 0) {
            RoutingFingerprint(
                enabled = true,
                socksPort = status.socksPort,
                socksUsername = status.socksUsername,
                socksPassword = status.socksPassword,
                dnsPort = status.dnsPort,
                acceptDns = store.tailscaleAcceptDns,
                acceptRoutes = store.tailscaleAcceptRoutes,
                magicDnsSuffix = status.magicDNSSuffix,
                splitDnsDomains = status.splitDnsDomains,
                subnetRoutes = status.subnetRoutes,
                peerHosts = status.peerHosts,
                exitNodeGlobal = exitNodeGlobal,
                exitNodeAllowLan = store.tailscaleExitNodeAllowLan,
                controlHost = controlHost,
            )
        } else {
            null
        }

        applyBridgeIfChanged(fp)

        val summary = when {
            status.isConnected && status.primarySelfIp.isNotEmpty() -> status.primarySelfIp
            status.needsLogin -> "NeedsLogin"
            else -> status.backendState
        }
        publishUiState(connected = status.isConnected, summary = summary)
    }

    private fun applyBridgeIfChanged(fp: RoutingFingerprint?) {
        if (fp == lastRoutingFingerprint) return
        val wasActive = lastRoutingFingerprint != null
        lastRoutingFingerprint = fp

        if (fp == null) {
            Clash.setTailscaleConfig(null)
            if (wasActive) {
                service.sendTailscaleRoutingChanged()
            }
            return
        }

        store.tailscaleCachedMagicDnsSuffix = fp.magicDnsSuffix
        store.tailscaleCachedSubnets = fp.subnetRoutes.toSet()

        val bridge = TailscaleClashBridgeConfig(
            enabled = true,
            socksPort = fp.socksPort,
            socksUsername = fp.socksUsername,
            socksPassword = fp.socksPassword,
            dnsPort = fp.dnsPort,
            acceptDns = fp.acceptDns,
            acceptRoutes = fp.acceptRoutes,
            magicDnsSuffix = fp.magicDnsSuffix,
            splitDnsDomains = fp.splitDnsDomains,
            subnetRoutes = fp.subnetRoutes,
            peerHosts = fp.peerHosts,
            exitNodeGlobal = fp.exitNodeGlobal,
            exitNodeAllowLan = fp.exitNodeAllowLan,
            controlHost = fp.controlHost,
        )
        val json = TailscaleJson.codec.encodeToString(TailscaleClashBridgeConfig.serializer(), bridge)
        Clash.setTailscaleConfig(json)
        service.sendTailscaleRoutingChanged()
    }

    private fun publishUiState(connected: Boolean, summary: String) {
        if (lastUiConnected == connected && lastUiSummary == summary) return
        lastUiConnected = connected
        lastUiSummary = summary
        service.sendTailscaleStateChanged(connected, summary)
    }

    private suspend fun teardownBridgeAndEngine() {
        Clash.setTailscaleConfig(null)
        lastRoutingFingerprint = null
        if (engineRunning) {
            runCatching { client.stopEngine() }
            engineRunning = false
        }
        client.setVpnProtector(null)
        client.unbind()
        publishUiState(connected = false, summary = "")
    }

    private fun extractHost(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return ""
        return runCatching { URI(trimmed).host.orEmpty() }.getOrDefault("")
    }
}
