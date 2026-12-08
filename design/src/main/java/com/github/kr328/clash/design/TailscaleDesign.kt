package com.github.kr328.clash.design

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.View
import androidx.core.content.getSystemService
import com.catclub.tailscale.TailscaleStatus
import com.github.kr328.clash.design.databinding.DesignSettingsCommonBinding
import com.github.kr328.clash.design.dialog.requestModelTextInput
import com.github.kr328.clash.design.preference.*
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.design.util.applyFrom
import com.github.kr328.clash.design.util.bindAppBarElevation
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.root
import com.github.kr328.clash.service.store.ServiceStore
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

class TailscaleDesign(
    context: Context,
    private val srvStore: ServiceStore,
) : Design<TailscaleDesign.Request>(context) {
    sealed class Request {
        object ConfigChanged : Request()
        object LoginBrowser : Request()
        data class LoginAuthKey(val key: String) : Request()
        object Logout : Request()
        object ShowPeers : Request()
        object ChooseExitNode : Request()
    }

    private val binding = DesignSettingsCommonBinding
        .inflate(context.layoutInflater, context.root, false)

    override val root: View
        get() = binding.root

    private lateinit var enableSwitch: SwitchPreference
    private lateinit var statusItem: ClickablePreference
    private lateinit var ipItem: ClickablePreference
    private lateinit var dnsItem: ClickablePreference
    private lateinit var accountItem: ClickablePreference
    private lateinit var peersItem: ClickablePreference
    private lateinit var versionItem: ClickablePreference
    private lateinit var loginBrowserItem: ClickablePreference
    private lateinit var loginAuthKeyItem: ClickablePreference
    private lateinit var logoutItem: ClickablePreference
    private lateinit var exitNodeItem: ClickablePreference
    private lateinit var exitNodeGlobalSwitch: SwitchPreference
    private lateinit var exitNodeAllowLanSwitch: SwitchPreference
    private lateinit var acceptRoutesSwitch: SwitchPreference
    private lateinit var acceptDnsSwitch: SwitchPreference
    private lateinit var controlUrlItem: ClickablePreference
    private lateinit var hostnameItem: ClickablePreference
    private lateinit var shieldsUpSwitch: SwitchPreference
    private lateinit var bypassVpnSwitch: SwitchPreference

    private var latestStatus: TailscaleStatus? = null

    init {
        binding.surface = surface
        binding.activityBarLayout.applyFrom(context)
        binding.scrollRoot.bindAppBarElevation(binding.activityBarLayout)

        val screen = preferenceScreen(context) {
            enableSwitch = switch(
                value = srvStore::tailscaleEnabled,
                icon = R.drawable.ic_baseline_tailscale,
                title = R.string.tailscale_enable,
                summary = R.string.tailscale_enable_summary,
            ) {
                listener = OnChangedListener {
                    requests.trySend(Request.ConfigChanged)
                }
            }

            category(R.string.tailscale_status_category)

            statusItem = clickable(title = R.string.tailscale_status) {
                summary = context.getString(R.string.tailscale_state_stopped)
            }

            ipItem = clickable(title = R.string.tailscale_ip) {
                summary = context.getString(R.string.unavailable)
                clicked {
                    val ip = latestStatus?.primarySelfIp.orEmpty()
                    if (ip.isNotEmpty()) {
                        copyToClipboard("Tailscale IP", ip)
                    }
                }
            }

            dnsItem = clickable(title = R.string.tailscale_magic_dns_name) {
                summary = context.getString(R.string.unavailable)
                clicked {
                    val dns = latestStatus?.selfDNSName.orEmpty()
                    if (dns.isNotEmpty()) {
                        copyToClipboard("MagicDNS", dns)
                    }
                }
            }

            accountItem = clickable(title = R.string.tailscale_account) {
                summary = context.getString(R.string.unavailable)
            }

            peersItem = clickable(title = R.string.tailscale_peers) {
                summary = context.getString(R.string.unavailable)
                clicked {
                    requests.trySend(Request.ShowPeers)
                }
            }

            versionItem = clickable(title = R.string.tailscale_core_version) {
                summary = context.getString(R.string.unavailable)
            }

            category(R.string.tailscale_auth_category)

            loginBrowserItem = clickable(
                title = R.string.tailscale_login_browser,
                summary = R.string.tailscale_login_browser_summary,
            ) {
                clicked {
                    requests.trySend(Request.LoginBrowser)
                }
            }

            loginAuthKeyItem = clickable(
                title = R.string.tailscale_login_authkey,
                summary = R.string.tailscale_login_authkey_summary,
            ) {
                clicked {
                    launch(Dispatchers.Main) {
                        val key = context.requestModelTextInput(
                            initial = "",
                            title = context.getString(R.string.tailscale_login_authkey),
                            hint = context.getString(R.string.tailscale_authkey_hint),
                        ).trim()
                        if (key.isNotEmpty()) {
                            requests.trySend(Request.LoginAuthKey(key))
                        }
                    }
                }
            }

            logoutItem = clickable(
                title = R.string.tailscale_logout,
                summary = R.string.tailscale_logout_summary,
            ) {
                clicked {
                    launch(Dispatchers.Main) {
                        if (confirmLogout()) {
                            requests.trySend(Request.Logout)
                        }
                    }
                }
            }

            category(R.string.tailscale_routing_category)

            exitNodeItem = clickable(title = R.string.tailscale_exit_node) {
                summary = context.getString(R.string.tailscale_exit_node_none)
                clicked {
                    requests.trySend(Request.ChooseExitNode)
                }
            }

            exitNodeGlobalSwitch = switch(
                value = srvStore::tailscaleExitNodeGlobal,
                title = R.string.tailscale_exit_node_global,
                summary = R.string.tailscale_exit_node_global_summary,
            ) {
                listener = OnChangedListener {
                    requests.trySend(Request.ConfigChanged)
                }
            }

            exitNodeAllowLanSwitch = switch(
                value = srvStore::tailscaleExitNodeAllowLan,
                title = R.string.tailscale_exit_node_allow_lan,
                summary = R.string.tailscale_exit_node_allow_lan_summary,
            ) {
                listener = OnChangedListener {
                    requests.trySend(Request.ConfigChanged)
                }
            }

            acceptRoutesSwitch = switch(
                value = srvStore::tailscaleAcceptRoutes,
                title = R.string.tailscale_accept_routes,
                summary = R.string.tailscale_accept_routes_summary,
            ) {
                listener = OnChangedListener {
                    requests.trySend(Request.ConfigChanged)
                }
            }

            acceptDnsSwitch = switch(
                value = srvStore::tailscaleAcceptDns,
                title = R.string.tailscale_accept_dns,
                summary = R.string.tailscale_accept_dns_summary,
            ) {
                listener = OnChangedListener {
                    requests.trySend(Request.ConfigChanged)
                }
            }

            category(R.string.tailscale_advanced_category)

            controlUrlItem = clickable(title = R.string.tailscale_control_url) {
                clicked {
                    launch(Dispatchers.Main) {
                        val current = withContext(Dispatchers.IO) { srvStore.tailscaleControlUrl }
                        val updated = context.requestModelTextInput(
                            initial = current,
                            title = context.getString(R.string.tailscale_control_url),
                            reset = context.getString(R.string.reset),
                            hint = context.getString(R.string.tailscale_control_url_default),
                        )
                        val normalized = updated?.trim().orEmpty()
                        withContext(Dispatchers.IO) {
                            srvStore.tailscaleControlUrl = normalized
                        }
                        refreshLocalPrefs()
                        requests.trySend(Request.ConfigChanged)
                    }
                }
            }

            hostnameItem = clickable(title = R.string.tailscale_hostname) {
                clicked {
                    launch(Dispatchers.Main) {
                        val current = withContext(Dispatchers.IO) { srvStore.tailscaleHostname }
                        val updated = context.requestModelTextInput(
                            initial = current,
                            title = context.getString(R.string.tailscale_hostname),
                            reset = context.getString(R.string.reset),
                            hint = context.getString(R.string.tailscale_hostname_default),
                        )
                        val normalized = updated?.trim().orEmpty()
                        withContext(Dispatchers.IO) {
                            srvStore.tailscaleHostname = normalized
                        }
                        refreshLocalPrefs()
                        requests.trySend(Request.ConfigChanged)
                    }
                }
            }

            shieldsUpSwitch = switch(
                value = srvStore::tailscaleShieldsUp,
                title = R.string.tailscale_shields_up,
                summary = R.string.tailscale_shields_up_summary,
            ) {
                listener = OnChangedListener {
                    requests.trySend(Request.ConfigChanged)
                }
            }

            bypassVpnSwitch = switch(
                value = srvStore::tailscaleBypassVpn,
                title = R.string.tailscale_bypass_vpn,
                summary = R.string.tailscale_bypass_vpn_summary,
            ) {
                listener = OnChangedListener {
                    requests.trySend(Request.ConfigChanged)
                }
            }

            tips(R.string.tailscale_tips)
        }

        binding.content.addView(screen.root)
        refreshLocalPrefs()
    }

    private data class LocalPrefsSnapshot(
        val enabled: Boolean,
        val controlUrl: String,
        val hostname: String,
        val exitNodeId: String,
        val exitNodeGlobal: Boolean,
    )

    fun refreshLocalPrefs() {
        launch(Dispatchers.Main) {
            val snap = withContext(Dispatchers.IO) {
                LocalPrefsSnapshot(
                    enabled = srvStore.tailscaleEnabled,
                    controlUrl = srvStore.tailscaleControlUrl,
                    hostname = srvStore.tailscaleHostname,
                    exitNodeId = srvStore.tailscaleExitNodeId,
                    exitNodeGlobal = srvStore.tailscaleExitNodeGlobal,
                )
            }

            enableSwitch.view.findViewById<SwitchMaterial>(R.id.switch_view)?.isChecked = snap.enabled
            exitNodeGlobalSwitch.view.findViewById<SwitchMaterial>(R.id.switch_view)?.isChecked = snap.exitNodeGlobal

            controlUrlItem.summary = snap.controlUrl.ifBlank {
                context.getString(R.string.tailscale_control_url_default)
            }
            hostnameItem.summary = snap.hostname.ifBlank {
                context.getString(R.string.tailscale_hostname_default)
            }
            if (snap.exitNodeId.isBlank()) {
                exitNodeItem.summary = context.getString(R.string.tailscale_exit_node_none)
                exitNodeGlobalSwitch.enabled = false
                exitNodeAllowLanSwitch.enabled = false
            } else {
                val peerName = latestStatus?.peers?.firstOrNull { it.id == snap.exitNodeId }?.hostName
                exitNodeItem.summary = peerName?.takeIf { it.isNotBlank() } ?: snap.exitNodeId
                exitNodeGlobalSwitch.enabled = true
                exitNodeAllowLanSwitch.enabled = true
            }
        }
    }

    suspend fun renderStatus(status: TailscaleStatus?, fallbackVersion: String = "") {
        latestStatus = status
        withContext(Dispatchers.Main) {
            if (status == null || !status.running) {
                statusItem.summary = context.getString(R.string.tailscale_state_stopped)
                ipItem.summary = context.getString(R.string.unavailable)
                dnsItem.summary = context.getString(R.string.unavailable)
                accountItem.summary = context.getString(R.string.unavailable)
                peersItem.summary = context.getString(R.string.unavailable)
                versionItem.summary = fallbackVersion.ifBlank { context.getString(R.string.unavailable) }
                refreshLocalPrefs()
                return@withContext
            }

            statusItem.summary = when (status.backendState) {
                "Running" -> context.getString(R.string.tailscale_state_running)
                "Starting" -> context.getString(R.string.tailscale_state_starting)
                "NeedsLogin" -> context.getString(R.string.tailscale_state_needs_login)
                "NeedsMachineAuth" -> context.getString(R.string.tailscale_state_needs_auth)
                else -> status.backendState.ifBlank { context.getString(R.string.tailscale_state_stopped) }
            }

            ipItem.summary = status.selfIPs.takeIf { it.isNotEmpty() }?.joinToString(" · ")
                ?: context.getString(R.string.unavailable)

            dnsItem.summary = status.selfDNSName.ifBlank {
                context.getString(R.string.unavailable)
            }

            val acctParts = listOf(status.loginName, status.tailnetName).filter { it.isNotBlank() }
            accountItem.summary = acctParts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
                ?: context.getString(R.string.unavailable)

            val hasPq = status.peers.any { it.isPostQuantum }
            peersItem.summary = if (hasPq) {
                context.getString(
                    R.string.tailscale_peers_summary_pq,
                    status.onlinePeerCount,
                    status.peerCount
                )
            } else {
                context.getString(
                    R.string.tailscale_peers_summary,
                    status.onlinePeerCount,
                    status.peerCount
                )
            }

            versionItem.summary = status.version.ifBlank {
                fallbackVersion.ifBlank { context.getString(R.string.unavailable) }
            }

            refreshLocalPrefs()
        }
    }

    suspend fun showLoginUrlDialog(url: String, openBrowser: (String) -> Unit) {
        withContext(Dispatchers.Main) {
            MaterialAlertDialogBuilder(context)
                .setTitle(R.string.tailscale_login_url_ready)
                .setMessage(url)
                .setPositiveButton(R.string.tailscale_open_browser) { _, _ ->
                    openBrowser(url)
                }
                .setNeutralButton(R.string.tailscale_copy_url) { _, _ ->
                    copyToClipboard("Tailscale Login URL", url)
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    suspend fun showPeersDialog(status: TailscaleStatus) {
        withContext(Dispatchers.Main) {
            if (status.peers.isEmpty()) {
                MaterialAlertDialogBuilder(context)
                    .setTitle(R.string.tailscale_peers)
                    .setMessage(R.string.tailscale_peers_empty)
                    .setPositiveButton(R.string.ok, null)
                    .show()
                return@withContext
            }

            val items = status.peers.map { p ->
                val stateLabel = if (p.online) {
                    context.getString(R.string.tailscale_peer_online)
                } else {
                    context.getString(R.string.tailscale_peer_offline)
                }
                val link = when {
                    p.curAddr.isNotBlank() -> context.getString(R.string.tailscale_peer_direct, p.curAddr)
                    p.relay.isNotBlank() -> context.getString(R.string.tailscale_peer_derp, p.relay)
                    else -> "-"
                }
                val pqTag = if (p.isPostQuantum) " · PQ ML-KEM-768" else ""
                val routes = if (p.primaryRoutes.isNotEmpty()) {
                    "\n  Subnets: ${p.primaryRoutes.joinToString(", ")}"
                } else {
                    ""
                }
                val exitTag = when {
                    p.exitNode -> " [Exit Active]"
                    p.exitNodeOption -> " [Exit Option]"
                    else -> ""
                }
                "${p.hostName.ifBlank { p.dnsName }}$exitTag ($stateLabel)\n  ${p.primaryIp} · $link$pqTag$routes"
            }.toTypedArray()

            MaterialAlertDialogBuilder(context)
                .setTitle(R.string.tailscale_peers)
                .setItems(items) { _, which ->
                    val ip = status.peers.getOrNull(which)?.primaryIp.orEmpty()
                    if (ip.isNotEmpty()) {
                        copyToClipboard("Tailscale Peer IP", ip)
                    }
                }
                .setPositiveButton(R.string.ok, null)
                .show()
        }
    }

    suspend fun chooseExitNode(status: TailscaleStatus, currentId: String): String? {
        return withContext(Dispatchers.Main) {
            val candidates = status.peers.filter { it.exitNodeOption }
            val ids = listOf("") + candidates.map { it.id }
            val labels = listOf(context.getString(R.string.tailscale_exit_node_none)) +
                candidates.map { p ->
                    val state = if (p.online) {
                        context.getString(R.string.tailscale_peer_online)
                    } else {
                        context.getString(R.string.tailscale_peer_offline)
                    }
                    "${p.hostName.ifBlank { p.dnsName }} (${p.primaryIp}, $state)"
                }
            val checked = ids.indexOf(currentId).coerceAtLeast(0)

            suspendCancellableCoroutine { cont ->
                val dialog = MaterialAlertDialogBuilder(context)
                    .setTitle(R.string.tailscale_exit_node)
                    .setSingleChoiceItems(labels.toTypedArray(), checked) { d, which ->
                        d.dismiss()
                        if (!cont.isCompleted) {
                            cont.resume(ids[which])
                        }
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .setOnDismissListener {
                        if (!cont.isCompleted) {
                            cont.resume(null)
                        }
                    }
                    .show()

                cont.invokeOnCancellation {
                    dialog.dismiss()
                }
            }
        }
    }

    private suspend fun confirmLogout(): Boolean {
        return suspendCancellableCoroutine { cont ->
            val dialog = MaterialAlertDialogBuilder(context)
                .setTitle(R.string.tailscale_logout)
                .setMessage(R.string.tailscale_logout_confirm)
                .setPositiveButton(R.string.ok) { _, _ ->
                    if (!cont.isCompleted) cont.resume(true)
                }
                .setNegativeButton(R.string.cancel, null)
                .setOnDismissListener {
                    if (!cont.isCompleted) cont.resume(false)
                }
                .show()

            cont.invokeOnCancellation { dialog.dismiss() }
        }
    }

    private fun copyToClipboard(label: String, value: String) {
        val cm = context.getSystemService<ClipboardManager>() ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, value))
        launch {
            showToast(R.string.copied, ToastDuration.Short)
        }
    }
}
