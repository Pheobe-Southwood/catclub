package com.catclub.tailscale

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket

@RunWith(AndroidJUnit4::class)
class TailscaleE2ETest {
    @Test
    fun tailscaleServiceStartLifecycleAndSocks5Handshake() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val stateDir = File(context.filesDir, "tailscale-e2e-${System.currentTimeMillis()}").apply {
            mkdirs()
        }

        val client = TailscaleClient(context)
        val protector = FakeVpnProtector()
        try {
            client.setVpnProtector(protector)
            client.bind(important = true)

            val started = client.startEngine(
                TailscaleStartParams(
                    stateDir = stateDir.absolutePath,
                    hostname = "catclub-e2e",
                    deviceModel = "AndroidE2E",
                    osVersion = "14",
                    acceptRoutes = true,
                    acceptDns = true,
                    bypassVpn = true,
                )
            )

            assertTrue("Expected Tailscale engine running", started.running)
            assertTrue(
                "Expected valid backendState, got ${started.backendState}",
                started.backendState == "NeedsLogin" || started.backendState == "Starting" || started.backendState == "Running"
            )
            assertEquals("Expected empty errorMessage", "", started.errorMessage)
            assertTrue("Expected positive SOCKS5 port", started.socksPort > 0)
            assertTrue("Expected positive DNS port", started.dnsPort > 0)
            assertTrue("Expected SOCKS5 credentials", started.socksUsername.isNotEmpty() && started.socksPassword.isNotEmpty())

            // Verify real TCP RFC 1928/1929 SOCKS5 auth handshake across processes.
            Socket().use { sock ->
                sock.connect(InetSocketAddress("127.0.0.1", started.socksPort), 3000)
                sock.soTimeout = 3000
                val out = sock.getOutputStream()
                val inp = sock.getInputStream()

                out.write(byteArrayOf(0x05, 0x01, 0x02))
                out.flush()
                val methodResp = ByteArray(2)
                assertEquals(2, inp.read(methodResp))
                assertEquals(0x05.toByte(), methodResp[0])
                assertEquals(0x02.toByte(), methodResp[1])

                val userBytes = started.socksUsername.toByteArray(Charsets.UTF_8)
                val passBytes = started.socksPassword.toByteArray(Charsets.UTF_8)
                val authPayload = ByteArray(3 + userBytes.size + passBytes.size)
                authPayload[0] = 0x01
                authPayload[1] = userBytes.size.toByte()
                System.arraycopy(userBytes, 0, authPayload, 2, userBytes.size)
                authPayload[2 + userBytes.size] = passBytes.size.toByte()
                System.arraycopy(passBytes, 0, authPayload, 3 + userBytes.size, passBytes.size)
                out.write(authPayload)
                out.flush()

                val authResp = ByteArray(2)
                assertEquals(2, inp.read(authResp))
                assertEquals(0x01.toByte(), authResp[0])
                assertEquals(0x00.toByte(), authResp[1])
            }

            val refreshed = client.refreshStatus(includePeers = true)
            assertTrue(refreshed.running)
            assertEquals("", refreshed.errorMessage)

            val updated = client.applyConfig(
                TailscaleUpdateConfigParams(
                    hostname = "catclub-e2e-2",
                    acceptRoutes = true,
                    acceptDns = true,
                    bypassVpn = true,
                    wantRunning = true,
                )
            )
            assertTrue(updated.running)

            client.stopEngine("e2e_done")
        } finally {
            client.clearVpnProtector()
            client.unbind()
            stateDir.deleteRecursively()
        }
    }
}
