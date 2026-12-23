package com.catclub.tailscale

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteCallbackList
import com.github.kr328.clash.common.log.Log
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

internal class TailscaleEngineController(
    private val context: Context,
    private val foregroundHost: ForegroundHost,
) {
    interface ForegroundHost {
        fun onEngineForegroundChanged(active: Boolean)
        fun onOwnerDied()
    }

    private val callbacks = RemoteCallbackList<ITailscaleCallback>()
    private val networkMonitor = TailscaleNetworkMonitor(context.applicationContext)
    private val callbackExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "catts-events").apply { isDaemon = true }
    }
    private val protectorRegistry = ProtectorRegistry<IVpnProtector> { it.asBinder() }
    private val protectCalls = AtomicLong()
    private val protectFailures = AtomicLong()

    @Volatile
    private var engineRunning = false

    @Volatile
    private var engineManaged = false

    @Volatile
    private var engineOwnerPid = 0

    @Volatile
    private var engineGeneration = 0

    @Volatile
    private var lastStopReason = ""

    @Volatile
    private var foreground = false

    @Volatile
    private var lastTrimLevel = 0

    private var ownerToken: IBinder? = null
    private var ownerDeathRecipient: IBinder.DeathRecipient? = null
    @Volatile
    private var lastProtectFailureLogAt = 0L

    init {
        TailscaleNative.protectSocketDelegate = { fd -> protectSocket(fd) }
        TailscaleNative.bindSocketDelegate = { fd -> networkMonitor.bindSocketToActiveNetwork(fd) }
        TailscaleNative.nativeEventDelegate = { json -> dispatchStatusJson(json) }
        TailscaleNative.getInterfacesDelegate = { networkMonitor.getInterfacesAsJson() }
    }

    @Synchronized
    fun startEngine(startParamsJson: String, managed: Boolean, ownerToken: IBinder?): String {
        val callerPid = Binder.getCallingPid()

        if (engineRunning) {
            if (!engineManaged || managed) {
                if (!takeOwnership(ownerToken, callerPid)) {
                    stopEngineInternal("ownership_lost")
                    return errorStatus("Tailscale owner process is unavailable")
                }
                engineManaged = managed
            }
            foregroundHost.onEngineForegroundChanged(true)
            return TailscaleNative.nativeGetStatus(false)
        }

        networkMonitor.start()
        val response = TailscaleNative.nativeStart(startParamsJson)
        val parsed = TailscaleJson.decodeStatus(response)
        if (parsed == null || !parsed.running) {
            networkMonitor.stop()
            engineRunning = false
            foregroundHost.onEngineForegroundChanged(false)
            return response
        }

        if (!takeOwnership(ownerToken, callerPid)) {
            runCatching { TailscaleNative.nativeStop() }
            networkMonitor.stop()
            engineRunning = false
            foregroundHost.onEngineForegroundChanged(false)
            return errorStatus("Tailscale owner process is unavailable")
        }

        engineRunning = true
        engineManaged = managed
        engineOwnerPid = callerPid
        engineGeneration += 1
        lastStopReason = ""
        foregroundHost.onEngineForegroundChanged(true)
        Log.i("Tailscale engine started: pid=$callerPid managed=$managed generation=$engineGeneration")

        return response
    }

    @Synchronized
    fun stopEngine(reason: String, managed: Boolean) {
        if (engineManaged && !managed) {
            Log.w("Rejecting unmanaged stopEngine($reason); engine is managed by pid $engineOwnerPid")
            throw SecurityException("Tailscale engine is managed by another client")
        }
        stopEngineInternal(reason)
    }

    private fun stopEngineInternal(reason: String) {
        lastStopReason = reason
        runCatching { TailscaleNative.nativeStop() }
            .onFailure { Log.w("nativeStop failed", it) }
        networkMonitor.stop()
        unlinkOwnerToken()
        engineRunning = false
        engineManaged = false
        engineOwnerPid = 0
        foreground = false
        foregroundHost.onEngineForegroundChanged(false)
        dispatchStatusJson(
            TailscaleJson.codec.encodeToString(
                TailscaleStatus.serializer(),
                TailscaleStatus(running = false, backendState = "Stopped", version = getVersion())
            )
        )
        Log.i("Tailscale engine stopped: reason=$reason generation=$engineGeneration")
    }

    @Synchronized
    fun applyConfig(updateParamsJson: String, managed: Boolean): String {
        if (engineManaged && !managed) {
            return errorStatus("Tailscale engine is managed by another client")
        }
        return TailscaleNative.nativeApplyConfig(updateParamsJson)
    }

    @Synchronized
    fun startLoginInteractive(): String = TailscaleNative.nativeStartLoginInteractive()

    @Synchronized
    fun loginWithAuthKey(authKey: String, controlUrl: String): String =
        TailscaleNative.nativeLoginWithAuthKey(authKey, controlUrl)

    @Synchronized
    fun logout(): String = TailscaleNative.nativeLogout()

    fun getStatusJson(includePeers: Boolean): String =
        TailscaleNative.nativeGetStatus(includePeers)

    fun setVpnProtector(protector: IVpnProtector?) {
        if (protector == null) {
            Log.w("Ignoring setVpnProtector(null); use clearVpnProtector() explicitly")
            return
        }
        protectorRegistry.set(protector, Binder.getCallingPid())
        Log.i("Tailscale protector attached: ownerPid=${Binder.getCallingPid()}")
    }

    fun clearVpnProtector(protector: IVpnProtector?) {
        if (protector == null) {
            protectorRegistry.clearAll()
            Log.i("Tailscale protector cleared by explicit request")
            return
        }
        if (protectorRegistry.clearIfOwner(protector)) {
            Log.i("Tailscale protector cleared by owner")
        } else {
            Log.w("Ignoring protector clear from non-owner")
        }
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

    fun trimMemory(level: Int) {
        lastTrimLevel = level
        Log.i("Tailscale trimMemory level=$level; native GC deferred to Go runtime")
    }

    fun setForeground(value: Boolean) {
        foreground = value
    }

    fun getVersion(): String = runCatching { TailscaleNative.nativeVersion() }.getOrDefault("")

    @Synchronized
    fun getDiagnosticsJson(): String {
        val attached = protectorRegistry.isAttached { it.asBinder().isBinderAlive }
        val diagnostics = TailscaleDiagnostics(
            pid = Process.myPid(),
            running = engineRunning,
            foreground = foreground,
            managed = engineManaged,
            ownerPid = engineOwnerPid,
            ownerTokenAlive = ownerToken?.isBinderAlive == true,
            engineGeneration = engineGeneration,
            lastStopReason = lastStopReason,
            protectorAttached = attached,
            protectorOwnerPid = protectorRegistry.ownerPid(),
            protectCalls = protectCalls.get(),
            protectFailures = protectFailures.get(),
            lastTrimLevel = lastTrimLevel,
        )
        return TailscaleJson.codec.encodeToString(TailscaleDiagnostics.serializer(), diagnostics)
    }

    fun debugKillProcess() {
        val debuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable) {
            Log.w("Ignoring debugKillProcess in non-debuggable build")
            return
        }
        Log.w("debugKillProcess requested")
        Process.killProcess(Process.myPid())
    }

    @Synchronized
    fun destroy() {
        stopEngineInternal("service_destroy")
        unlinkOwnerToken()
        callbacks.kill()
        protectorRegistry.clearAll()
        TailscaleNative.protectSocketDelegate = null
        TailscaleNative.bindSocketDelegate = null
        TailscaleNative.nativeEventDelegate = null
        TailscaleNative.getInterfacesDelegate = null
        callbackExecutor.shutdownNow()
        Log.i("TailscaleEngineController destroyed")
    }

    private fun takeOwnership(token: IBinder?, callerPid: Int): Boolean {
        if (token == null) {
            unlinkOwnerToken()
            engineOwnerPid = callerPid
            return true
        }
        if (ownerToken === token) {
            engineOwnerPid = callerPid
            return true
        }
        unlinkOwnerToken()
        return try {
            val recipient = IBinder.DeathRecipient {
                onOwnerDied(token)
            }
            token.linkToDeath(recipient, 0)
            ownerToken = token
            ownerDeathRecipient = recipient
            engineOwnerPid = callerPid
            true
        } catch (e: Exception) {
            Log.w("Unable to monitor Tailscale owner process: ${e.message}", e)
            false
        }
    }

    private fun unlinkOwnerToken() {
        val token = ownerToken
        val recipient = ownerDeathRecipient
        if (token != null && recipient != null) {
            runCatching { token.unlinkToDeath(recipient, 0) }
        }
        ownerToken = null
        ownerDeathRecipient = null
    }

    private fun onOwnerDied(token: IBinder) {
        runCatching {
            callbackExecutor.execute {
                synchronized(this) {
                    if (ownerToken !== token) return@synchronized
                    Log.w("Tailscale owner process died; stopping engine")
                    stopEngineInternal("owner_died")
                    foregroundHost.onOwnerDied()
                }
            }
        }.onFailure { Log.w("Unable to process Tailscale owner death: ${it.message}", it) }
    }

    private fun protectSocket(fd: Int): Boolean {
        protectCalls.incrementAndGet()
        val protector = protectorRegistry.current { it.asBinder().isBinderAlive }
        if (protector == null) {
            protectFailures.incrementAndGet()
            logProtectFailure("no live VpnProtector for fd $fd")
            return false
        }

        return try {
            ParcelFileDescriptor.fromFd(fd).use { pfd ->
                val protected = protector.protect(pfd)
                if (!protected) {
                    protectFailures.incrementAndGet()
                    logProtectFailure("VpnProtector.protect($fd) returned false")
                }
                protected
            }
        } catch (e: Exception) {
            protectFailures.incrementAndGet()
            logProtectFailure("VpnProtector.protect($fd) failed: ${e.message}")
            false
        }
    }

    private fun logProtectFailure(message: String) {
        val now = System.currentTimeMillis()
        val failures = protectFailures.get()
        if (now - lastProtectFailureLogAt >= 5_000L || failures == 1L) {
            lastProtectFailureLogAt = now
            Log.w("Tailscale protect failed ($failures total): $message")
        }
    }

    private fun dispatchStatusJson(statusJson: String) {
        runCatching {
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

    private fun errorStatus(message: String): String {
        return TailscaleJson.codec.encodeToString(
            TailscaleStatus.serializer(),
            TailscaleStatus(errorMessage = message, version = getVersion())
        )
    }
}
