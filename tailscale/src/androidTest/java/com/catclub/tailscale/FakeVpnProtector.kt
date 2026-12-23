package com.catclub.tailscale

import android.os.ParcelFileDescriptor
import java.util.concurrent.atomic.AtomicInteger

internal class FakeVpnProtector : IVpnProtector.Stub() {
    val calls = AtomicInteger()

    override fun protect(fd: ParcelFileDescriptor?): Boolean {
        calls.incrementAndGet()
        runCatching { fd?.close() }
        return true
    }
}
