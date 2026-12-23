package com.catclub.tailscale

internal class RestartBackoff(
    private val delaysMs: LongArray = longArrayOf(1_000L, 2_000L, 5_000L, 15_000L, 30_000L),
) {
    init {
        require(delaysMs.isNotEmpty()) { "delaysMs must not be empty" }
        require(delaysMs.all { it >= 0L }) { "delaysMs must not contain negative values" }
    }

    fun delayForAttempt(attempt: Int): Long {
        if (attempt <= 0) return 0L
        return delaysMs[minOf(attempt - 1, delaysMs.lastIndex)]
    }
}
