package com.github.kr328.clash.service.store

import android.content.Context
import com.github.kr328.clash.common.store.Store
import com.github.kr328.clash.common.store.asStoreProvider
import com.github.kr328.clash.service.PreferenceProvider
import com.github.kr328.clash.service.model.AccessControlMode
import java.util.*

class ServiceStore(context: Context) {
    private val store = Store(
        PreferenceProvider
            .createSharedPreferencesFromContext(context)
            .asStoreProvider()
    )

    var activeProfile: UUID? by store.typedString(
        key = "active_profile",
        from = { if (it.isBlank()) null else UUID.fromString(it) },
        to = { it?.toString() ?: "" }
    )

    var bypassPrivateNetwork: Boolean by store.boolean(
        key = "bypass_private_network",
        defaultValue = true
    )

    var accessControlMode: AccessControlMode by store.enum(
        key = "access_control_mode",
        defaultValue = AccessControlMode.AcceptAll,
        values = AccessControlMode.values()
    )

    var accessControlPackages by store.stringSet(
        key = "access_control_packages",
        defaultValue = emptySet()
    )

    var dnsHijacking by store.boolean(
        key = "dns_hijacking",
        defaultValue = true
    )

    var systemProxy by store.boolean(
        key = "system_proxy",
        defaultValue = true
    )

    var allowBypass by store.boolean(
        key = "allow_bypass",
        defaultValue = true
    )

    var allowIpv6 by store.boolean(
        key = "allow_ipv6",
        defaultValue = false
    )

    var tunStackMode by store.string(
        key = "tun_stack_mode",
        defaultValue = "mips"
    )

    var dynamicNotification by store.boolean(
        key = "dynamic_notification",
        defaultValue = true
    )

    var tailscaleEnabled by store.boolean(
        key = "tailscale_enabled",
        defaultValue = false
    )

    var tailscaleControlUrl by store.string(
        key = "tailscale_control_url",
        defaultValue = ""
    )

    var tailscaleHostname by store.string(
        key = "tailscale_hostname",
        defaultValue = ""
    )

    var tailscaleAcceptRoutes by store.boolean(
        key = "tailscale_accept_routes",
        defaultValue = true
    )

    var tailscaleAcceptDns by store.boolean(
        key = "tailscale_accept_dns",
        defaultValue = true
    )

    var tailscaleShieldsUp by store.boolean(
        key = "tailscale_shields_up",
        defaultValue = false
    )

    var tailscaleExitNodeId by store.string(
        key = "tailscale_exit_node_id",
        defaultValue = ""
    )

    var tailscaleExitNodeGlobal by store.boolean(
        key = "tailscale_exit_node_global",
        defaultValue = false
    )

    var tailscaleExitNodeAllowLan by store.boolean(
        key = "tailscale_exit_node_allow_lan",
        defaultValue = true
    )

    var tailscaleBypassVpn by store.boolean(
        key = "tailscale_bypass_vpn",
        defaultValue = true
    )

    var tailscaleCachedMagicDnsSuffix by store.string(
        key = "tailscale_cached_magic_dns_suffix",
        defaultValue = ""
    )

    var tailscaleCachedSubnets by store.stringSet(
        key = "tailscale_cached_subnets",
        defaultValue = emptySet()
    )
}