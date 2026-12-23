package com.catclub.tailscale

import org.junit.Assert.assertEquals
import org.junit.Test

class RestartBackoffTest {
    @Test
    fun usesIncreasingDelaysAndCapsAtLastValue() {
        val backoff = RestartBackoff()

        assertEquals(0L, backoff.delayForAttempt(0))
        assertEquals(1_000L, backoff.delayForAttempt(1))
        assertEquals(2_000L, backoff.delayForAttempt(2))
        assertEquals(5_000L, backoff.delayForAttempt(3))
        assertEquals(15_000L, backoff.delayForAttempt(4))
        assertEquals(30_000L, backoff.delayForAttempt(5))
        assertEquals(30_000L, backoff.delayForAttempt(20))
    }
}
