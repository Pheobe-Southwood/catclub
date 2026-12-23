package com.catclub.tailscale

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BindFlagsTest {
    @Test
    fun importantBindingUsesAboveClientOnApi28() {
        val flags = tailscaleBindFlags(important = true, sdkInt = 28)

        assertTrue(flags and Context.BIND_AUTO_CREATE != 0)
        assertTrue(flags and Context.BIND_IMPORTANT != 0)
        assertTrue(flags and Context.BIND_ABOVE_CLIENT != 0)
    }

    @Test
    fun importantBindingDoesNotUseAboveClientBeforeApi28() {
        val flags = tailscaleBindFlags(important = true, sdkInt = 27)

        assertTrue(flags and Context.BIND_IMPORTANT != 0)
        assertEquals(0, flags and Context.BIND_ABOVE_CLIENT)
    }

    @Test
    fun uiBindingDoesNotRaisePriority() {
        val flags = tailscaleBindFlags(important = false, sdkInt = 34)

        assertEquals(Context.BIND_AUTO_CREATE, flags)
    }
}
