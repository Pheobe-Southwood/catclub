package com.catclub.tailscale

/**
 * Tracks the single VpnProtector registered with the Tailscale engine.
 *
 * The registry is deliberately independent of Android's Binder classes so its
 * ownership rules can be unit tested on the JVM.
 */
internal class ProtectorRegistry<T>(private val tokenOf: (T) -> Any) {
    private data class Entry<T>(val value: T, val ownerPid: Int, val token: Any)

    private var entry: Entry<T>? = null

    @Synchronized
    fun set(value: T, ownerPid: Int) {
        entry = Entry(value, ownerPid, tokenOf(value))
    }

    @Synchronized
    fun clearIfOwner(value: T): Boolean {
        val current = entry ?: return false
        if (current.token !== tokenOf(value)) {
            return false
        }
        entry = null
        return true
    }

    @Synchronized
    fun clearAll() {
        entry = null
    }

    @Synchronized
    fun current(alive: (T) -> Boolean = { true }): T? {
        val current = entry ?: return null
        if (!alive(current.value)) {
            entry = null
            return null
        }
        return current.value
    }

    @Synchronized
    fun ownerPid(): Int = entry?.ownerPid ?: 0

    @Synchronized
    fun isAttached(alive: (T) -> Boolean = { true }): Boolean = current(alive) != null
}
