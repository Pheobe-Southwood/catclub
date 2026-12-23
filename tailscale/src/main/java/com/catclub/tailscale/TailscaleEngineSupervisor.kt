package com.catclub.tailscale

import com.github.kr328.clash.common.log.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class TailscaleEngineState {
    Stopped,
    Starting,
    Running,
    Recovering,
    Failed,
}

/**
 * Owns the lifecycle of the Tailscale engine. It deliberately relies on
 * binder-death/status events instead of periodic polling to keep background
 * power usage low.
 */
class TailscaleEngineSupervisor(
    private val client: TailscaleClient,
    private val scope: CoroutineScope,
    private val startParamsProvider: suspend () -> TailscaleStartParams,
    private val updateParamsProvider: suspend () -> TailscaleUpdateConfigParams,
    private val enabledProvider: suspend () -> Boolean,
) {
    private companion object {
        const val MAX_ATTEMPTS = 5
        const val VERIFY_DELAY_MS = 10_000L
    }

    private val _state = MutableStateFlow(TailscaleEngineState.Stopped)
    val state: StateFlow<TailscaleEngineState> = _state.asStateFlow()

    private val backoff = RestartBackoff()

    @Volatile
    private var started = false

    private var startJob: Job? = null
    private var verifyJob: Job? = null
    private var updateJob: Job? = null
    private var statusJob: Job? = null
    private var connectedJob: Job? = null

    @Volatile
    private var attempt = 0

    @Volatile
    private var lastReason = ""

    init {
        startObservation()
    }

    private fun startObservation() {
        stopObservation()
        statusJob = scope.launch {
            client.status.collectLatest { status ->
                if (started && status != null && !status.running) {
                    requestRestart("status_stopped")
                }
            }
        }
        connectedJob = scope.launch {
            client.connected.collectLatest { connected ->
                if (!started) return@collectLatest
                if (!connected) {
                    requestRestart("disconnected")
                } else if (client.status.value?.running != true) {
                    requestRestart("reconnected")
                }
            }
        }
    }

    private fun stopObservation() {
        statusJob?.cancel()
        statusJob = null
        connectedJob?.cancel()
        connectedJob = null
    }

    fun start() {
        synchronized(this) {
            if (started) return
            started = true
            attempt = 0
            lastReason = "initial"
            launchRestartLoop(resetAttempt = true)
            if (statusJob?.isActive != true || connectedJob?.isActive != true) {
                startObservation()
            }
        }
    }

    fun refresh() {
        synchronized(this) {
            if (!started) {
                start()
                return
            }
            if (_state.value == TailscaleEngineState.Running) {
                updateJob?.cancel()
                updateJob = scope.launch {
                    try {
                        client.applyConfig(updateParamsProvider(), managed = true)
                        Log.i("Tailscale config refreshed")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w("Tailscale config refresh failed: ${e.message}", e)
                        requestRestart("apply_failed")
                    }
                }
            } else if (startJob?.isActive != true) {
                launchRestartLoop(resetAttempt = true)
            }
        }
    }

    fun requestRestart(reason: String) {
        synchronized(this) {
            if (!started) return
            if (startJob?.isActive == true) {
                lastReason = reason
                return
            }
            updateJob?.cancel()
            launchRestartLoop(resetAttempt = true, reason = reason)
        }
    }

    suspend fun stop(reason: String) {
        synchronized(this) {
            stopObservation()
            if (!started) return
            started = false
            startJob?.cancel()
            startJob = null
            verifyJob?.cancel()
            verifyJob = null
            updateJob?.cancel()
            updateJob = null
            _state.value = TailscaleEngineState.Stopped
            lastReason = reason
        }

        withContext(NonCancellable) {
            runCatching { client.stopEngine(reason, managed = true) }
                .onFailure { Log.w("Tailscale supervisor stop failed: ${it.message}", it) }
            client.unbind()
        }
        Log.i("Tailscale supervisor stopped: $reason")
    }

    private fun launchRestartLoop(resetAttempt: Boolean, reason: String = lastReason) {
        if (resetAttempt) {
            attempt = 0
        }
        lastReason = reason
        startJob = scope.launch {
            restartLoop(reason)
        }
    }

    private suspend fun restartLoop(reason: String) {
        while (true) {
            if (!started) return
            if (!enabledProvider()) {
                _state.value = TailscaleEngineState.Stopped
                return
            }

            if (attempt > 0) {
                delay(backoff.delayForAttempt(attempt))
            }

            _state.value = if (attempt == 0) {
                TailscaleEngineState.Starting
            } else {
                TailscaleEngineState.Recovering
            }

            try {
                client.bind(important = true)
                val status = client.startEngine(startParamsProvider(), managed = true)
                if (!started) {
                    runCatching { client.stopEngine("stopped_during_start", managed = true) }
                    return
                }
                if (!status.running) {
                    throw IllegalStateException("Tailscale engine did not start")
                }

                _state.value = TailscaleEngineState.Running
                attempt = 0
                Log.i("Tailscale engine is running (reason=$reason)")

                try {
                    client.applyConfig(updateParamsProvider(), managed = true)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("Tailscale initial config apply failed: ${e.message}", e)
                }

                scheduleVerify()
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                attempt += 1
                lastReason = e.message ?: e.javaClass.simpleName
                val failed = attempt >= MAX_ATTEMPTS
                _state.value = if (failed) TailscaleEngineState.Failed else TailscaleEngineState.Recovering
                Log.w(
                    "Tailscale engine start failed (attempt=$attempt, reason=$reason): ${e.message}",
                    e
                )
                if (failed) {
                    return
                }
            }
        }
    }

    private fun scheduleVerify() {
        verifyJob?.cancel()
        verifyJob = scope.launch {
            delay(VERIFY_DELAY_MS)
            if (!started || _state.value != TailscaleEngineState.Running) return@launch
            val status = try {
                client.refreshStatus(includePeers = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Tailscale post-start verification failed: ${e.message}", e)
                null
            }
            if (status?.running != true) {
                requestRestart("verify_failed")
            }
        }
    }
}
