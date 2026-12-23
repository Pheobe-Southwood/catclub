package com.github.kr328.clash.service.clash.module

import android.app.Service
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import com.catclub.tailscale.IVpnProtector
import com.catclub.tailscale.TailscaleClashBridgeConfig
import com.catclub.tailscale.TailscaleClient
import com.catclub.tailscale.TailscaleEngineState
import com.catclub.tailscale.TailscaleEngineSupervisor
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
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
    private val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private lateinit var supervisor: TailscaleEngineSupervisor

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
        val exitNodeGlobal: Boolean,
        val exitNodeAllowLan: Boolean,
        val controlHost: String,
    )

    private val protector = object : IVpnProtector.Stub() {
        override fun protect(fd: ParcelFileDescriptor?): Boolean {
            if (fd == null) return false
            return try {
                vpn?.protect(fd.fd) ?: false
            } finally {
                runCatching { fd.close() }
            }
        }
    }

    private var lastRoutingFingerprint: RoutingFingerprint? = null
    private var lastHostsFingerprint: Map<String, String> = emptyMap()
    private var lastUiSummary: String? = null
    private var lastUiConnected: Boolean? = null
    private var hostsReloadJob: Job? = null

    override suspend fun run() = coroutineScope {
        supervisor = TailscaleEngineSupervisor(
            client = client,
            scope = this,
            startParamsProvider = { buildStartParams() },
            updateParamsProvider = { buildUpdateParams() },
            enabledProvider = { store.tailscaleEnabled },
        )

        val broadcasts = receiveBroadcast {
            addAction(Intents.ACTION_TAILSCALE_CONFIG_CHANGED)
        }

        val statusCollector = launch {
            client.status.collectLatest { st ->
                if (st != null) {
                    handleStatusUpdate(st)
                }
            }
        }

        val stateCollector = launch {
            supervisor.state.collectLatest { state ->
                when (state) {
                    TailscaleEngineState.Starting,
                    TailscaleEngineState.Recovering -> publishUiState(connected = false, summary = "Starting")
                    TailscaleEngineState.Failed -> publishUiState(connected = false, summary = "Stopped")
                    else -> Unit
                }
            }
        }

        try {
            reconcile(forceApply = false)

            while (true) {
                broadcasts.receive()
                reconcile(forceApply = true)
            }
        } finally {
            statusCollector.cancel()
            stateCollector.cancel()
            withContext(NonCancellable) {
                teardownBridgeAndEngine()
            }
            bridgeScope.cancel()
        }
    }

    private suspend fun reconcile(forceApply: Boolean) {
        if (!store.tailscaleEnabled) {
            client.clearVpnProtector()
            stopSupervisor("disabled")
            client.unbind()
            applyBridge(null)
            publishUiState(connected = false, summary = "")
            return
        }

        if (vpn != null) {
            client.setVpnProtector(protector)
        }

        supervisor.start()
        if (forceApply) {
            supervisor.refresh()
        }
    }

    private fun handleStatusUpdate(status: TailscaleStatus) {
        if (!store.tailscaleEnabled) {
            applyBridge(null)
            publishUiState(connected = false, summary = "")
            return
        }

        if (!status.running) {
            // A new service process initially reports Stopped while the
            // supervisor is already re-starting the engine. Keep the previous
            // bridge during this window instead of tearing down all routes.
            publishUiState(connected = false, summary = "Starting")
            supervisor.requestRestart("status_stopped")
            return
        }

        applyBridgeIfChanged(status)

        val summary = when {
            status.isConnected && status.primarySelfIp.isNotEmpty() -> status.primarySelfIp
            status.needsLogin -> "NeedsLogin"
            else -> status.backendState
        }
        publishUiState(connected = status.isConnected, summary = summary)
    }

    private fun applyBridgeIfChanged(status: TailscaleStatus) {
        val exitNodeId = store.tailscaleExitNodeId.trim()
        val exitNodeGlobal = store.tailscaleExitNodeGlobal && exitNodeId.isNotEmpty()
        val controlHost = extractHost(store.tailscaleControlUrl)

        val routing = if (status.socksPort > 0) {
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
                exitNodeGlobal = exitNodeGlobal,
                exitNodeAllowLan = store.tailscaleExitNodeAllowLan,
                controlHost = controlHost,
            )
        } else {
            null
        }

        if (routing == null) {
            applyBridge(null)
            return
        }

        val routingChanged = routing != lastRoutingFingerprint
        val hostsChanged = status.peerHosts != lastHostsFingerprint

        if (routingChanged) {
            hostsReloadJob?.cancel()
            hostsReloadJob = null
            lastRoutingFingerprint = routing
            lastHostsFingerprint = status.peerHosts
            store.cacheBridgeMetadata(routing)
            Clash.setTailscaleConfig(encodeBridge(routing, status.peerHosts))
            service.sendTailscaleRoutingChanged()
        } else if (hostsChanged) {
            lastHostsFingerprint = status.peerHosts
            Clash.setTailscaleConfig(encodeBridge(routing, status.peerHosts))
            hostsReloadJob?.cancel()
            hostsReloadJob = bridgeScope.launch {
                delay(HOSTS_RELOAD_DEBOUNCE_MS)
                service.sendTailscaleRoutingChanged()
            }
        }
    }

    private fun applyBridge(routing: RoutingFingerprint?) {
        if (routing == lastRoutingFingerprint) return
        val wasActive = lastRoutingFingerprint != null || lastHostsFingerprint.isNotEmpty()
        lastRoutingFingerprint = routing
        lastHostsFingerprint = emptyMap()
        hostsReloadJob?.cancel()
        hostsReloadJob = null

        if (routing == null) {
            Clash.setTailscaleConfig(null)
            if (wasActive) {
                service.sendTailscaleRoutingChanged()
            }
            return
        }

        store.cacheBridgeMetadata(routing)
        Clash.setTailscaleConfig(encodeBridge(routing, emptyMap()))
        service.sendTailscaleRoutingChanged()
    }

    private fun encodeBridge(
        routing: RoutingFingerprint,
        peerHosts: Map<String, String>,
    ): String {
        val bridge = TailscaleClashBridgeConfig(
            enabled = true,
            socksPort = routing.socksPort,
            socksUsername = routing.socksUsername,
            socksPassword = routing.socksPassword,
            dnsPort = routing.dnsPort,
            acceptDns = routing.acceptDns,
            acceptRoutes = routing.acceptRoutes,
            magicDnsSuffix = routing.magicDnsSuffix,
            splitDnsDomains = routing.splitDnsDomains,
            subnetRoutes = routing.subnetRoutes,
            peerHosts = peerHosts,
            exitNodeGlobal = routing.exitNodeGlobal,
            exitNodeAllowLan = routing.exitNodeAllowLan,
            controlHost = routing.controlHost,
        )
        return TailscaleJson.codec.encodeToString(TailscaleClashBridgeConfig.serializer(), bridge)
    }

    private fun ServiceStore.cacheBridgeMetadata(routing: RoutingFingerprint) {
        tailscaleCachedMagicDnsSuffix = routing.magicDnsSuffix
        tailscaleCachedSubnets = routing.subnetRoutes.toSet()
    }

    private fun publishUiState(connected: Boolean, summary: String) {
        if (lastUiConnected == connected && lastUiSummary == summary) return
        lastUiConnected = connected
        lastUiSummary = summary
        service.sendTailscaleStateChanged(connected, summary)
    }

    private suspend fun teardownBridgeAndEngine() {
        hostsReloadJob?.cancel()
        hostsReloadJob = null
        client.clearVpnProtector()
        stopSupervisor("clash_teardown")
        client.unbind()
        lastRoutingFingerprint = null
        lastHostsFingerprint = emptyMap()
        Clash.setTailscaleConfig(null)
        service.sendTailscaleRoutingChanged()
        publishUiState(connected = false, summary = "")
    }

    private suspend fun stopSupervisor(reason: String) {
        try {
            supervisor.stop(reason)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Tailscale supervisor stop failed: ${e.message}", e)
        }
    }

    private fun buildStartParams(): TailscaleStartParams {
        val exitNodeId = store.tailscaleExitNodeId.trim()
        val exitNodeGlobal = store.tailscaleExitNodeGlobal && exitNodeId.isNotEmpty()
        return TailscaleStartParams(
            stateDir = service.filesDir.resolve("tailscale").apply { mkdirs() }.absolutePath,
            hostname = store.tailscaleHostname.trim().ifEmpty { Build.MODEL ?: "android" },
            deviceModel = Build.MODEL.orEmpty(),
            osVersion = Build.VERSION.RELEASE.orEmpty(),
            controlURL = store.tailscaleControlUrl.trim(),
            acceptRoutes = store.tailscaleAcceptRoutes,
            acceptDns = store.tailscaleAcceptDns,
            shieldsUp = store.tailscaleShieldsUp,
            exitNodeID = exitNodeId,
            exitNodeAllowLan = store.tailscaleExitNodeAllowLan,
            bypassVpn = effectiveBypassVpn(exitNodeGlobal),
        )
    }

    private fun buildUpdateParams(): TailscaleUpdateConfigParams {
        val exitNodeId = store.tailscaleExitNodeId.trim()
        val exitNodeGlobal = store.tailscaleExitNodeGlobal && exitNodeId.isNotEmpty()
        return TailscaleUpdateConfigParams(
            hostname = store.tailscaleHostname.trim().ifEmpty { Build.MODEL ?: "android" },
            controlURL = store.tailscaleControlUrl.trim(),
            acceptRoutes = store.tailscaleAcceptRoutes,
            acceptDns = store.tailscaleAcceptDns,
            shieldsUp = store.tailscaleShieldsUp,
            exitNodeID = exitNodeId,
            exitNodeAllowLan = store.tailscaleExitNodeAllowLan,
            bypassVpn = effectiveBypassVpn(exitNodeGlobal),
            wantRunning = true,
        )
    }

    private fun effectiveBypassVpn(exitNodeGlobal: Boolean): Boolean {
        if (vpn == null) return false
        return exitNodeGlobal || store.tailscaleBypassVpn
    }

    private fun extractHost(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return ""
        return runCatching { URI(trimmed).host.orEmpty() }.getOrDefault("")
    }

    private companion object {
        const val HOSTS_RELOAD_DEBOUNCE_MS = 2_500L
    }
}
