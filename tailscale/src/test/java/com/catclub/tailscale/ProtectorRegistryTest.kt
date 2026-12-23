package com.catclub.tailscale

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtectorRegistryTest {
    @Test
    fun nonOwnerCannotClear() {
        val registry = ProtectorRegistry<String> { it }
        registry.set("protector-a", 100)

        assertFalse(registry.clearIfOwner("protector-b"))
        assertEquals("protector-a", registry.current())
        assertEquals(100, registry.ownerPid())
    }

    @Test
    fun ownerCanClear() {
        val registry = ProtectorRegistry<String> { it }
        registry.set("protector-a", 100)

        assertTrue(registry.clearIfOwner("protector-a"))
        assertNull(registry.current())
    }

    @Test
    fun deadBinderIsTreatedAsDetached() {
        val registry = ProtectorRegistry<String> { it }
        registry.set("protector-a", 100)

        assertFalse(registry.isAttached { false })
        assertNull(registry.current())
    }

    @Test
    fun clearAllRemovesEntry() {
        val registry = ProtectorRegistry<String> { it }
        registry.set("protector-a", 100)

        registry.clearAll()

        assertNull(registry.current())
        assertEquals(0, registry.ownerPid())
    }
}
