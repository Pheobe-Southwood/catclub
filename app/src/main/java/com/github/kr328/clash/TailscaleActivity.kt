package com.github.kr328.clash

import android.content.Intent
import android.net.Uri
import android.os.Build
import com.catclub.tailscale.TailscaleClient
import com.catclub.tailscale.TailscaleStartParams
import com.catclub.tailscale.TailscaleStatus
import com.catclub.tailscale.TailscaleUpdateConfigParams
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.design.TailscaleDesign
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.service.store.ServiceStore
import com.github.kr328.clash.service.util.sendBroadcastSelf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import com.github.kr328.clash.design.R as DesignR

class TailscaleActivity : BaseActivity<TailscaleDesign>() {
    private val client by lazy { TailscaleClient(this) }
    private var ownedTemporaryEngine = false
    private var lastPromptedBrowseUrl = ""

    override suspend fun main() {
        val store = ServiceStore(this)
        val design = TailscaleDesign(this, store)

        setContentDesign(design)

        val fallbackVer = Regex("-ts([0-9A-Za-z._-]+)")
            .find(packageManager.getPackageInfo(packageName, 0).versionName.orEmpty())
            ?.groupValues?.get(1)
            ?.let { "v$it" }
            .orEmpty()

        val statusCollector = launch {
            client.status.collectLatest { status ->
                design.renderStatus(status, fallbackVer)
                val url = status?.browseToURL.orEmpty()
                if (url.isNotEmpty() && url != lastPromptedBrowseUrl) {
                    lastPromptedBrowseUrl = url
                    openBrowserWithFallback(design, url)
                }
            }
        }

        try {
            syncInitialConnection(store, design, fallbackVer)

            while (isActive) {
                select<Unit> {
                    events.onReceive { ev ->
                        when (ev) {
                            Event.ActivityStart,
                            Event.ClashStart,
                            Event.ClashStop,
                            Event.ServiceRecreated -> {
                                syncInitialConnection(store, design, fallbackVer)
                            }
                            else -> Unit
                        }
                    }
                    design.requests.onReceive { req ->
                        handleDesignRequest(req, store, design, fallbackVer)
                    }
                }
            }
        } finally {
            statusCollector.cancel()
            if (ownedTemporaryEngine) {
                withContext(NonCancellable) {
                    runCatching { client.stopEngine("activity_destroyed") }
                }
                ownedTemporaryEngine = false
            }
        }
    }

    override fun onDestroy() {
        client.unbind()
        super.onDestroy()
    }

    private suspend fun syncInitialConnection(
        store: ServiceStore,
        design: TailscaleDesign,
        fallbackVer: String,
    ) {
        val enabled = withContext(Dispatchers.IO) { store.tailscaleEnabled }
        if (!enabled) {
            if (ownedTemporaryEngine) {
                runCatching { client.stopEngine() }
                ownedTemporaryEngine = false
            }
            client.unbind()
            design.renderStatus(null, fallbackVer)
            return
        }

        try {
            client.bind(important = false)
            if (clashRunning) {
                ownedTemporaryEngine = false
                val st = client.refreshStatus(includePeers = true)
                design.renderStatus(st, fallbackVer)
            } else {
                val st = ensureTemporaryEngineStarted(store)
                design.renderStatus(st, fallbackVer)
            }
        } catch (e: Exception) {
            design.showToast(e.message ?: e.toString(), ToastDuration.Long)
        }
    }

    private suspend fun handleDesignRequest(
        req: TailscaleDesign.Request,
        store: ServiceStore,
        design: TailscaleDesign,
        fallbackVer: String,
    ) {
        try {
            when (req) {
                TailscaleDesign.Request.ConfigChanged -> {
                    val enabled = withContext(Dispatchers.IO) { store.tailscaleEnabled }
                    if (clashRunning) {
                        sendBroadcastSelf(Intent(Intents.ACTION_TAILSCALE_CONFIG_CHANGED))
                        if (enabled) {
                            client.bind(important = false)
                            delay(250)
                            runCatching {
                                design.renderStatus(client.refreshStatus(includePeers = true), fallbackVer)
                            }
                        } else {
                            client.unbind()
                            design.renderStatus(null, fallbackVer)
                        }
                    } else if (enabled) {
                        val st = applyOrStartTemporaryEngine(store)
                        design.renderStatus(st, fallbackVer)
                    } else {
                        if (ownedTemporaryEngine) {
                            runCatching { client.stopEngine() }
                            ownedTemporaryEngine = false
                        }
                        client.unbind()
                        design.renderStatus(null, fallbackVer)
                    }
                    design.refreshLocalPrefs()
                }

                TailscaleDesign.Request.LoginBrowser -> {
                    lastPromptedBrowseUrl = ""
                    ensureActiveForAction(store)
                    design.refreshLocalPrefs()
                    val st = client.startLoginInteractive()
                    design.renderStatus(st, fallbackVer)

                    var url = st.browseToURL
                    if (url.isEmpty()) {
                        repeat(15) {
                            delay(200)
                            val polled = client.refreshStatus(includePeers = false)
                            if (polled.browseToURL.isNotEmpty() || polled.isConnected) {
                                url = polled.browseToURL
                                design.renderStatus(polled, fallbackVer)
                                return@repeat
                            }
                        }
                    }
                    if (url.isNotEmpty() && url != lastPromptedBrowseUrl) {
                        lastPromptedBrowseUrl = url
                        openBrowserWithFallback(design, url)
                    }
                }

                is TailscaleDesign.Request.LoginAuthKey -> {
                    lastPromptedBrowseUrl = ""
                    ensureActiveForAction(store)
                    design.refreshLocalPrefs()
                    val controlUrl = withContext(Dispatchers.IO) { store.tailscaleControlUrl.trim() }
                    val st = client.loginWithAuthKey(req.key, controlUrl)
                    design.renderStatus(st, fallbackVer)
                }

                TailscaleDesign.Request.Logout -> {
                    ensureActiveForAction(store)
                    val st = client.logout()
                    design.renderStatus(st, fallbackVer)
                }

                TailscaleDesign.Request.ShowPeers -> {
                    val enabled = withContext(Dispatchers.IO) { store.tailscaleEnabled }
                    if (!enabled && !ownedTemporaryEngine) {
                        design.showToast(DesignR.string.tailscale_summary_disabled, ToastDuration.Short)
                        return
                    }
                    client.bind(important = false)
                    val st = client.refreshStatus(includePeers = true)
                    design.renderStatus(st, fallbackVer)
                    design.showPeersDialog(st)
                }

                TailscaleDesign.Request.ChooseExitNode -> {
                    val enabled = withContext(Dispatchers.IO) { store.tailscaleEnabled }
                    if (!enabled && !ownedTemporaryEngine) {
                        design.showToast(DesignR.string.tailscale_summary_disabled, ToastDuration.Short)
                        return
                    }
                    client.bind(important = false)
                    val st = client.refreshStatus(includePeers = true)
                    val curId = withContext(Dispatchers.IO) { store.tailscaleExitNodeId }
                    val picked = design.chooseExitNode(st, curId) ?: return
                    withContext(Dispatchers.IO) {
                        store.tailscaleExitNodeId = picked
                        if (picked.isBlank()) {
                            store.tailscaleExitNodeGlobal = false
                        }
                    }
                    design.refreshLocalPrefs()
                    handleDesignRequest(TailscaleDesign.Request.ConfigChanged, store, design, fallbackVer)
                }
            }
        } catch (e: Exception) {
            design.showToast(e.message ?: e.toString(), ToastDuration.Long)
        }
    }

    private suspend fun ensureActiveForAction(store: ServiceStore) {
        val wasEnabled = withContext(Dispatchers.IO) { store.tailscaleEnabled }
        if (!wasEnabled) {
            withContext(Dispatchers.IO) { store.tailscaleEnabled = true }
            if (clashRunning) {
                sendBroadcastSelf(Intent(Intents.ACTION_TAILSCALE_CONFIG_CHANGED))
                client.bind(important = false)
                delay(300)
                return
            }
        }
        client.bind(important = false)
        if (!clashRunning) {
            ensureTemporaryEngineStarted(store)
        }
    }

    private suspend fun ensureTemporaryEngineStarted(store: ServiceStore): TailscaleStatus {
        client.bind(important = false)
        if (clashRunning) {
            ownedTemporaryEngine = false
            return client.refreshStatus(includePeers = true)
        }
        val cur = runCatching { client.refreshStatus(includePeers = false) }.getOrNull()
        if (cur != null && cur.running) {
            return client.refreshStatus(includePeers = true)
        }
        val params = withContext(Dispatchers.IO) {
            TailscaleStartParams(
                stateDir = filesDir.resolve("tailscale").apply { mkdirs() }.absolutePath,
                hostname = store.tailscaleHostname.trim().ifEmpty { Build.MODEL ?: "android" },
                deviceModel = Build.MODEL.orEmpty(),
                osVersion = Build.VERSION.RELEASE.orEmpty(),
                controlURL = store.tailscaleControlUrl.trim(),
                acceptRoutes = store.tailscaleAcceptRoutes,
                acceptDns = store.tailscaleAcceptDns,
                shieldsUp = store.tailscaleShieldsUp,
                exitNodeID = store.tailscaleExitNodeId.trim(),
                exitNodeAllowLan = store.tailscaleExitNodeAllowLan,
                bypassVpn = false,
            )
        }
        ownedTemporaryEngine = true
        return client.startEngine(params)
    }

    private suspend fun applyOrStartTemporaryEngine(store: ServiceStore): TailscaleStatus {
        client.bind(important = false)
        if (clashRunning) {
            ownedTemporaryEngine = false
            return client.refreshStatus(includePeers = true)
        }
        val cur = runCatching { client.refreshStatus(includePeers = false) }.getOrNull()
        if (cur == null || !cur.running) {
            return ensureTemporaryEngineStarted(store)
        }
        val params = withContext(Dispatchers.IO) {
            TailscaleUpdateConfigParams(
                hostname = store.tailscaleHostname.trim().ifEmpty { Build.MODEL ?: "android" },
                controlURL = store.tailscaleControlUrl.trim(),
                acceptRoutes = store.tailscaleAcceptRoutes,
                acceptDns = store.tailscaleAcceptDns,
                shieldsUp = store.tailscaleShieldsUp,
                exitNodeID = store.tailscaleExitNodeId.trim(),
                exitNodeAllowLan = store.tailscaleExitNodeAllowLan,
                bypassVpn = false,
                wantRunning = true,
            )
        }
        return client.applyConfig(params)
    }

    private suspend fun openBrowserWithFallback(design: TailscaleDesign, url: String) {
        val launched = runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            startActivity(intent)
        }.isSuccess
        if (!launched) {
            design.showLoginUrlDialog(url) { target ->
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target)))
                }
            }
        }
    }
}
