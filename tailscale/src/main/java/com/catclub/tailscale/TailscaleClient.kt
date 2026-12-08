package com.catclub.tailscale

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.DeadObjectException
import android.os.IBinder
import com.github.kr328.clash.common.log.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

class TailscaleClient(private val context: Context) {
    private val appContext = context.applicationContext
    private val bindMutex = Mutex()

    private val _status = MutableStateFlow<TailscaleStatus?>(null)
    val status: StateFlow<TailscaleStatus?> = _status.asStateFlow()

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    @Volatile
    private var shouldBind = false

    @Volatile
    private var bindImportant = false

    @Volatile
    private var boundService: ITailscaleService? = null

    @Volatile
    private var pendingService = CompletableDeferred<ITailscaleService>()

    @Volatile
    private var protector: IVpnProtector? = null

    private val callback = object : ITailscaleCallback.Stub() {
        override fun onStatusChanged(statusJson: String?) {
            TailscaleJson.decodeStatus(statusJson)?.let { parsed ->
                _status.value = parsed
            }
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val stub = ITailscaleService.Stub.asInterface(service) ?: return
            boundService = stub
            _connected.value = true

            runCatching { protector?.let { stub.setVpnProtector(it) } }
            runCatching { stub.registerCallback(callback) }
            runCatching {
                TailscaleJson.decodeStatus(stub.getStatusJson(false))?.let {
                    _status.value = it
                }
            }

            if (!pendingService.isCompleted) {
                pendingService.complete(stub)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            boundService = null
            _connected.value = false
            pendingService = CompletableDeferred()
            Log.w("TailscaleService disconnected")
        }

        override fun onBindingDied(name: ComponentName?) {
            boundService = null
            _connected.value = false
            pendingService = CompletableDeferred()
            if (shouldBind) {
                bindInternal()
            }
        }
    }

    fun bind(important: Boolean = false) {
        shouldBind = true
        bindImportant = important
        bindInternal()
    }

    private fun bindInternal() {
        val intent = Intent(appContext, TailscaleService::class.java)
        val flags = if (bindImportant) {
            Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT
        } else {
            Context.BIND_AUTO_CREATE
        }
        runCatching {
            appContext.bindService(intent, connection, flags)
        }.onFailure {
            Log.w("Bind TailscaleService failed", it)
        }
    }

    fun unbind() {
        shouldBind = false
        val svc = boundService
        if (svc != null) {
            runCatching { svc.unregisterCallback(callback) }
            runCatching { svc.setVpnProtector(null) }
        }
        boundService = null
        _connected.value = false
        pendingService = CompletableDeferred()
        runCatching { appContext.unbindService(connection) }
    }

    fun setVpnProtector(vpnProtector: IVpnProtector?) {
        protector = vpnProtector
        runCatching { boundService?.setVpnProtector(vpnProtector) }
    }

    suspend fun awaitService(timeoutMs: Long = 10_000L): ITailscaleService {
        boundService?.let { return it }
        bindMutex.withLock {
            boundService?.let { return it }
            if (!shouldBind) {
                bind(bindImportant)
            }
            return withTimeout(timeoutMs) {
                pendingService.await()
            }
        }
    }

    suspend fun <T> withService(
        timeoutMs: Long = 10_000L,
        block: (ITailscaleService) -> T,
    ): T = withContext(Dispatchers.IO) {
        var lastErr: Throwable? = null
        repeat(2) {
            val svc = awaitService(timeoutMs)
            try {
                return@withContext block(svc)
            } catch (e: DeadObjectException) {
                lastErr = e
                boundService = null
                _connected.value = false
                pendingService = CompletableDeferred()
                bindInternal()
            }
        }
        throw (lastErr ?: IllegalStateException("TailscaleService unavailable"))
    }

    suspend fun startEngine(params: TailscaleStartParams): TailscaleStatus {
        val json = TailscaleJson.codec.encodeToString(TailscaleStartParams.serializer(), params)
        val resp = withService(15_000L) { it.startEngine(json) }
        return parseAndStore(resp)
    }

    suspend fun stopEngine() {
        val svc = boundService ?: return
        withContext(Dispatchers.IO) {
            runCatching { svc.stopEngine() }
        }
        _status.value = TailscaleStatus(running = false, backendState = "Stopped")
    }

    suspend fun applyConfig(params: TailscaleUpdateConfigParams): TailscaleStatus {
        val json = TailscaleJson.codec.encodeToString(TailscaleUpdateConfigParams.serializer(), params)
        val resp = withService { it.applyConfig(json) }
        return parseAndStore(resp)
    }

    suspend fun startLoginInteractive(): TailscaleStatus {
        val resp = withService(15_000L) { it.startLoginInteractive() }
        return parseAndStore(resp)
    }

    suspend fun loginWithAuthKey(authKey: String, controlUrl: String): TailscaleStatus {
        val resp = withService(15_000L) { it.loginWithAuthKey(authKey, controlUrl) }
        return parseAndStore(resp)
    }

    suspend fun logout(): TailscaleStatus {
        val resp = withService(15_000L) { it.logout() }
        return parseAndStore(resp)
    }

    suspend fun refreshStatus(includePeers: Boolean = true): TailscaleStatus {
        val resp = withService { it.getStatusJson(includePeers) }
        return parseAndStore(resp)
    }

    suspend fun rebind() {
        withService { it.rebind() }
    }

    suspend fun getVersion(): String {
        return runCatching { withService { it.version } }.getOrDefault("")
    }

    private fun parseAndStore(raw: String): TailscaleStatus {
        val parsed = TailscaleJson.decodeStatus(raw)
            ?: TailscaleStatus(errorMessage = "Invalid status payload")
        if (parsed.errorMessage.isNotBlank()) {
            throw IllegalStateException(parsed.errorMessage)
        }
        _status.value = parsed
        return parsed
    }
}
