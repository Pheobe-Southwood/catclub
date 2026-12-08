package com.catclub.tailscale

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.RemoteCallbackList
import com.github.kr328.clash.common.log.Log
import java.util.concurrent.Executors

internal class TailscaleEngineController(private val context: Context) {
    private val callbacks = RemoteCallbackList<ITailscaleCallback>()
    private val networkMonitor = TailscaleNetworkMonitor(context.applicationContext)
    private val callbackExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "catts-events").apply { isDaemon = true }
    }

    @Volatile
    private var vpnProtector: IVpnProtector? = null

    init {
        TailscaleNative.protectSocketDelegate = { fd -> protectSocket(fd) }
        TailscaleNative.bindSocketDelegate = { fd -> networkMonitor.bindSocketToActiveNetwork(fd) }
        TailscaleNative.nativeEventDelegate = { json -> dispatchStatusJson(json) }
        TailscaleNative.getInterfacesDelegate = { networkMonitor.getInterfacesAsJson() }
    }

    @Synchronized
    fun startEngine(startParamsJson: String): String {
        networkMonitor.start()
        return TailscaleNative.nativeStart(startParamsJson)
    }

    @Synchronized
    fun stopEngine() {
        runCatching { TailscaleNative.nativeStop() }
            .onFailure { Log.w("nativeStop failed", it) }
        networkMonitor.stop()
        dispatchStatusJson(
            TailscaleJson.codec.encodeToString(
                TailscaleStatus.serializer(),
                TailscaleStatus(running = false, backendState = "Stopped", version = getVersion())
            )
        )
    }

    @Synchronized
    fun applyConfig(updateParamsJson: String): String {
        return TailscaleNative.nativeApplyConfig(updateParamsJson)
    }

    @Synchronized
    fun startLoginInteractive(): String {
        return TailscaleNative.nativeStartLoginInteractive()
    }

    @Synchronized
    fun loginWithAuthKey(authKey: String, controlUrl: String): String {
        return TailscaleNative.nativeLoginWithAuthKey(authKey, controlUrl)
    }

    @Synchronized
    fun logout(): String {
        return TailscaleNative.nativeLogout()
    }

    fun getStatusJson(includePeers: Boolean): String {
        return TailscaleNative.nativeGetStatus(includePeers)
    }

    fun setVpnProtector(protector: IVpnProtector?) {
        vpnProtector = protector
    }

    fun registerCallback(callback: ITailscaleCallback?) {
        if (callback != null) {
            callbacks.register(callback)
        }
    }

    fun unregisterCallback(callback: ITailscaleCallback?) {
        if (callback != null) {
            callbacks.unregister(callback)
        }
    }

    fun rebind() {
        runCatching { TailscaleNative.nativeRebind() }
    }

    fun trimMemory() {
        runCatching { TailscaleNative.nativeFreeMemory() }
    }

    fun getVersion(): String {
        return runCatching { TailscaleNative.nativeVersion() }.getOrDefault("")
    }

    fun destroy() {
        stopEngine()
        callbacks.kill()
        TailscaleNative.protectSocketDelegate = null
        TailscaleNative.bindSocketDelegate = null
        TailscaleNative.nativeEventDelegate = null
    }

    private fun protectSocket(fd: Int): Boolean {
        val protector = vpnProtector ?: return true
        return try {
            ParcelFileDescriptor.fromFd(fd).use { pfd ->
                protector.protect(pfd)
            }
        } catch (e: Exception) {
            Log.w("IVpnProtector.protect($fd) failed: ${e.message}")
            false
        }
    }

    private fun dispatchStatusJson(statusJson: String) {
        callbackExecutor.execute {
            synchronized(callbacks) {
                val n = callbacks.beginBroadcast()
                try {
                    for (i in 0 until n) {
                        runCatching {
                            callbacks.getBroadcastItem(i).onStatusChanged(statusJson)
                        }
                    }
                } finally {
                    callbacks.finishBroadcast()
                }
            }
        }
    }
}
