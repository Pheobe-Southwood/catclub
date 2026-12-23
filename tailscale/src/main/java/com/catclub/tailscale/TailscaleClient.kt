package com.catclub.tailscale

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Build
import android.os.DeadObjectException
import android.os.IBinder
import android.os.RemoteException
import com.github.kr328.clash.common.compat.startForegroundServiceCompat
import com.github.kr328.clash.common.log.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicBoolean

internal fun tailscaleBindFlags(important: Boolean, sdkInt: Int = Build.VERSION.SDK_INT): Int {
    var flags = Context.BIND_AUTO_CREATE
    if (important) {
        flags = flags or Context.BIND_IMPORTANT
        if (sdkInt >= Build.VERSION_CODES.P) {
            flags = flags or Context.BIND_ABOVE_CLIENT
        }
    }
    return flags
}

class TailscaleClient(private val context: Context) {
    companion object {
        /**
         * A process-wide token. The service links to its death to detect a
         * client process that disappeared without unbinding.
         */
        internal val processToken: IBinder = Binder()
    }

    private val appContext = context.applicationContext
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bindMutex = Mutex()
    private val reconnectBackoff = RestartBackoff()
    private val binding = AtomicBoolean(false)

    private val _status = MutableStateFlow<TailscaleStatus?>(null)
    val status: StateFlow<TailscaleStatus?> = _status.asStateFlow()

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val _connectionGeneration = MutableStateFlow(0)
    val connectionGeneration: StateFlow<Int> = _connectionGeneration.asStateFlow()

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

    private var reconnectJob: Job? = null

    @Volatile
    private var reconnectAttempt = 0

    private val callback = object : ITailscaleCallback.Stub() {
        override fun onStatusChanged(statusJson: String?) {
            TailscaleJson.decodeStatus(statusJson)?.let { parsed ->
                _status.value = parsed
            }
        }
    }

    private val deathRecipient = IBinder.DeathRecipient {
        onConnectionLost("binder_died", null, rebind = true)
    }

    private val connection: ServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (!shouldBind) {
                runCatching { appContext.unbindService(this) }
                return
            }
            val stub = ITailscaleService.Stub.asInterface(service)
            if (stub == null) {
                onConnectionLost("null_service", null, rebind = true)
                return
            }

            boundService = stub
            binding.set(false)
            reconnectAttempt = 0

            val generation = _connectionGeneration.value + 1
            _connectionGeneration.value = generation
            val deferred = pendingService

            ioScope.launch {
                try {
                    stub.asBinder().linkToDeath(deathRecipient, 0)
                    protector?.let { stub.setVpnProtector(it) }
                    stub.registerCallback(callback)

                    runCatching { stub.getStatusJson(false) }
                        .onSuccess { raw ->
                            TailscaleJson.decodeStatus(raw)?.let { _status.value = it }
                        }
                        .onFailure { Log.w("Initial Tailscale status failed: ${it.message}", it) }

                    if (generation != _connectionGeneration.value || boundService !== stub) {
                        return@launch
                    }
                    if (!shouldBind) {
                        runCatching { appContext.unbindService(connection) }
                        return@launch
                    }
                    _connected.value = true
                    if (!deferred.isCompleted) {
                        deferred.complete(stub)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("TailscaleService registration failed: ${e.message}", e)
                    onConnectionLost("register_failed", e, rebind = true)
                    if (!deferred.isCompleted) {
                        deferred.completeExceptionally(e)
                    }
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            runCatching { appContext.unbindService(this) }
            onConnectionLost("service_disconnected", null, rebind = true)
        }

        override fun onBindingDied(name: ComponentName?) {
            runCatching { appContext.unbindService(this) }
            onConnectionLost("binding_died", null, rebind = true)
        }

        override fun onNullBinding(name: ComponentName?) {
            binding.set(false)
            runCatching { appContext.unbindService(this) }
            onConnectionLost("null_binding", null, rebind = true)
        }
    }

    fun bind(important: Boolean = false) {
        shouldBind = true
        bindImportant = important
        bindInternal()
    }

    private fun bindInternal() {
        if (!shouldBind || boundService != null) return
        if (!binding.compareAndSet(false, true)) return

        val intent = Intent(appContext, TailscaleService::class.java)
        val bound = runCatching {
            appContext.bindService(intent, connection, tailscaleBindFlags(bindImportant))
        }.onFailure {
            Log.w("Bind TailscaleService failed", it)
        }.getOrDefault(false)

        if (!bound) {
            binding.set(false)
            scheduleRebind("bind_failed")
        }
    }

    fun unbind() {
        shouldBind = false
        reconnectJob?.cancel()
        reconnectJob = null
        reconnectAttempt = 0

        val svc = boundService
        if (svc != null) {
            runCatching { svc.asBinder().unlinkToDeath(deathRecipient, 0) }
            runCatching { svc.unregisterCallback(callback) }
        }

        boundService = null
        _connected.value = false
        val old = pendingService
        pendingService = CompletableDeferred()
        if (!old.isCompleted) {
            old.completeExceptionally(IllegalStateException("TailscaleService unbound"))
        }
        binding.set(false)
        runCatching { appContext.unbindService(connection) }
    }

    fun setVpnProtector(vpnProtector: IVpnProtector) {
        protector = vpnProtector
        runCatching { boundService?.setVpnProtector(vpnProtector) }
            .onFailure { Log.w("Set Tailscale protector failed: ${it.message}", it) }
    }

    /**
     * Explicitly removes this client's protector. This is the only operation
     * that may clear it; unbind() intentionally leaves it in place.
     */
    fun clearVpnProtector() {
        val current = protector ?: return
        protector = null
        runCatching { boundService?.clearVpnProtector(current) }
            .onFailure { Log.w("Clear Tailscale protector failed: ${it.message}", it) }
    }

    suspend fun awaitService(timeoutMs: Long = 10_000L): ITailscaleService {
        bindMutex.withLock {
            if (pendingService.isCompleted) {
                return pendingService.await()
            }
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
        repeat(2) { attempt ->
            val service = try {
                awaitService(timeoutMs)
            } catch (e: TimeoutCancellationException) {
                lastErr = e
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastErr = e
                null
            }

            if (service != null) {
                try {
                    return@withContext block(service)
                } catch (e: DeadObjectException) {
                    lastErr = e
                    onConnectionLost("dead_object", e, rebind = true)
                } catch (e: RemoteException) {
                    lastErr = e
                    onConnectionLost("remote_exception", e, rebind = true)
                } catch (e: SecurityException) {
                    throw e
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    throw e
                }
            }

            if (attempt == 0) {
                rebindNow()
            }
        }
        throw (lastErr ?: IllegalStateException("TailscaleService unavailable"))
    }

    private fun rebindNow() {
        shouldBind = true
        reconnectJob?.cancel()
        reconnectJob = null
        runCatching { appContext.unbindService(connection) }
        boundService = null
        _connected.value = false
        val old = pendingService
        pendingService = CompletableDeferred()
        if (!old.isCompleted) {
            old.completeExceptionally(IllegalStateException("Rebinding TailscaleService"))
        }
        binding.set(false)
        bindInternal()
    }

    private fun onConnectionLost(reason: String, error: Throwable?, rebind: Boolean) {
        synchronized(this) {
            val svc = boundService
            if (svc != null) {
                runCatching { svc.asBinder().unlinkToDeath(deathRecipient, 0) }
            }
            boundService = null
            _connected.value = false
            _connectionGeneration.value = _connectionGeneration.value + 1
            val old = pendingService
            pendingService = CompletableDeferred()
            if (!old.isCompleted) {
                old.completeExceptionally(error ?: IllegalStateException("TailscaleService lost: $reason"))
            }
            binding.set(false)
            if (rebind) {
                runCatching { appContext.unbindService(connection) }
            }
            Log.w("TailscaleService connection lost: $reason${error?.message?.let { ": $it" } ?: ""}")

            if (rebind && shouldBind) {
                scheduleRebind(reason)
            }
        }
    }

    private fun scheduleRebind(reason: String) {
        synchronized(this) {
            if (!shouldBind) return
            reconnectJob?.cancel()
            reconnectAttempt += 1
            val attempt = reconnectAttempt
            val delayMs = reconnectBackoff.delayForAttempt(attempt)
            Log.i("Rebinding TailscaleService in ${delayMs}ms ($reason, attempt $attempt)")
            reconnectJob = ioScope.launch {
                delay(delayMs)
                if (shouldBind) {
                    bindInternal()
                }
            }
        }
    }

    private fun ensureForegroundService() {
        runCatching {
            appContext.startForegroundServiceCompat(
                Intent(appContext, TailscaleService::class.java)
            )
        }.onFailure {
            Log.w("startForegroundService for Tailscale failed: ${it.message}", it)
        }
    }

    private fun stopForegroundService() {
        runCatching {
            appContext.stopService(Intent(appContext, TailscaleService::class.java))
        }.onFailure {
            Log.w("stopService for Tailscale failed: ${it.message}", it)
        }
    }

    suspend fun startEngine(
        params: TailscaleStartParams,
        managed: Boolean = false,
    ): TailscaleStatus {
        ensureForegroundService()
        val json = TailscaleJson.codec.encodeToString(TailscaleStartParams.serializer(), params)
        val resp = withService(15_000L) {
            it.startEngine(json, managed, processToken)
        }
        return parseAndStore(resp)
    }

    suspend fun stopEngine(
        reason: String = "client_request",
        managed: Boolean = false,
    ) {
        val stopResult = runCatching {
            withService(5_000L) { it.stopEngine(reason, managed) }
        }

        val failure = stopResult.exceptionOrNull()
        if (failure is SecurityException) {
            throw failure
        }
        if (failure != null) {
            Log.w("stopEngine($reason) failed: ${failure.message}", failure)
            if (failure is CancellationException) {
                throw failure
            }
        }

        if (failure == null) {
            _status.value = TailscaleStatus(running = false, backendState = "Stopped")
            stopForegroundService()
        }
    }

    suspend fun applyConfig(
        params: TailscaleUpdateConfigParams,
        managed: Boolean = false,
    ): TailscaleStatus {
        val json = TailscaleJson.codec.encodeToString(TailscaleUpdateConfigParams.serializer(), params)
        val resp = withService { it.applyConfig(json, managed) }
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
        return try {
            withService { it.version }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ""
        }
    }

    suspend fun getDiagnostics(): TailscaleDiagnostics {
        val raw = withService { it.diagnosticsJson }
        return TailscaleJson.decodeDiagnostics(raw)
            ?: throw IllegalStateException("Invalid Tailscale diagnostics payload")
    }

    fun debugKillServiceProcess() {
        runCatching { boundService?.debugKillProcess() }
            .onFailure { Log.w("debugKillProcess failed: ${it.message}", it) }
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
