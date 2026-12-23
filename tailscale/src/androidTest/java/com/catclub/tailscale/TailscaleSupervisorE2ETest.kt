package com.catclub.tailscale

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class TailscaleSupervisorE2ETest {
    private fun startParams(stateDir: File): TailscaleStartParams {
        return TailscaleStartParams(
            stateDir = stateDir.absolutePath,
            hostname = "catclub-supervisor-e2e",
            deviceModel = "AndroidE2E",
            osVersion = "14",
            acceptRoutes = true,
            acceptDns = true,
            bypassVpn = true,
        )
    }

    private fun updateParams(): TailscaleUpdateConfigParams {
        return TailscaleUpdateConfigParams(
            hostname = "catclub-supervisor-e2e",
            acceptRoutes = true,
            acceptDns = true,
            bypassVpn = true,
            wantRunning = true,
        )
    }

    private suspend fun waitUntil(timeoutMs: Long, condition: suspend () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            delay(200)
        }
        return false
    }

    private suspend fun waitForDiagnostics(
        client: TailscaleClient,
        timeoutMs: Long = 20_000L,
        condition: (TailscaleDiagnostics) -> Boolean,
    ): TailscaleDiagnostics? {
        var result: TailscaleDiagnostics? = null
        waitUntil(timeoutMs) {
            val diagnostics = runCatching { client.getDiagnostics() }.getOrNull()
            if (diagnostics != null && condition(diagnostics)) {
                result = diagnostics
                true
            } else {
                false
            }
        }
        return result
    }

    @Test(timeout = 120_000L)
    fun foregroundProtectorAndManagedOwnership() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val stateDir = File(context.filesDir, "tailscale-supervisor-${System.currentTimeMillis()}").apply {
            mkdirs()
        }
        val client = TailscaleClient(context)
        val supervisor = TailscaleEngineSupervisor(
            client = client,
            scope = this,
            startParamsProvider = { startParams(stateDir) },
            updateParamsProvider = { updateParams() },
            enabledProvider = { true },
        )
        val protector = FakeVpnProtector()
        client.setVpnProtector(protector)

        try {
            supervisor.start()
            assertTrue(
                "Tailscale engine did not reach Running",
                waitUntil(20_000L) { supervisor.state.value == TailscaleEngineState.Running }
            )

            val diagnostics = waitForDiagnostics(client) {
                it.running && it.foreground && it.protectorAttached
            }
                ?: error("No running diagnostics")
            assertTrue("Expected foreground service", diagnostics.foreground)
            assertTrue("Expected protector attached", diagnostics.protectorAttached)

            val decoy = TailscaleClient(context)
            try {
                decoy.bind(important = false)
                decoy.refreshStatus(includePeers = false)
            } finally {
                decoy.unbind()
            }
            val afterDecoy = client.getDiagnostics()
            assertTrue("UI unbind must not clear protector", afterDecoy.protectorAttached)

            val uiClient = TailscaleClient(context)
            try {
                uiClient.bind(important = false)
                assertTrue(
                    "Unmanaged applyConfig must be rejected",
                    runCatching { uiClient.applyConfig(updateParams()) }.isFailure
                )
                assertTrue(
                    "Unmanaged stopEngine must be rejected",
                    runCatching { uiClient.stopEngine("ui_test") }.isFailure
                )
            } finally {
                uiClient.unbind()
            }
        } finally {
            client.clearVpnProtector()
            supervisor.stop("test_done")
            client.unbind()
            stateDir.deleteRecursively()
        }
    }

    @Test(timeout = 120_000L)
    fun serviceProcessDeathRecovers() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val stateDir = File(context.filesDir, "tailscale-recovery-${System.currentTimeMillis()}").apply {
            mkdirs()
        }
        val client = TailscaleClient(context)
        val supervisor = TailscaleEngineSupervisor(
            client = client,
            scope = this,
            startParamsProvider = { startParams(stateDir) },
            updateParamsProvider = { updateParams() },
            enabledProvider = { true },
        )
        val protector = FakeVpnProtector()
        client.setVpnProtector(protector)

        try {
            supervisor.start()
            assertTrue(
                "Tailscale engine did not reach Running",
                waitUntil(20_000L) { supervisor.state.value == TailscaleEngineState.Running }
            )
            val before = waitForDiagnostics(client) { it.running }
                ?: error("No running diagnostics before kill")
            val oldPid = before.pid

            client.debugKillServiceProcess()

            val recovered = waitForDiagnostics(client, 30_000L) {
                it.pid != oldPid && it.running
            }
            assertTrue("Tailscale service did not recover after process death", recovered != null)
            assertNotEquals(oldPid, recovered!!.pid)
        } finally {
            client.clearVpnProtector()
            supervisor.stop("test_done")
            client.unbind()
            stateDir.deleteRecursively()
        }
    }
}
