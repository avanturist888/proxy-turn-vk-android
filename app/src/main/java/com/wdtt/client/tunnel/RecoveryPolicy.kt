package com.wdtt.client

/** A successful statistics timer is not proof of a working data path. */
class RecoveryPolicy {
    private var failures = 0
    private var lastAttempt = Long.MIN_VALUE / 2

    fun record(reachable: Boolean, nowMs: Long): Boolean {
        if (reachable) { failures = 0; return false }
        failures++
        if (failures < 2 || nowMs - lastAttempt < 15_000L) return false
        failures = 0
        lastAttempt = nowMs
        return true
    }
}

/** Progressive cooldown between failed automatic recovery cycles: 5s -> 15s -> 60s. */
fun recoveryCycleCooldownMs(consecutiveFailures: Int): Long = when {
    consecutiveFailures <= 1 -> 5_000L
    consecutiveFailures == 2 -> 15_000L
    else -> 60_000L
}

/** Tracks consecutive failed recovery cycles and resets on connection, offline, or network change. */
class RecoveryCycleBackoff {
    var consecutiveFailures: Int = 0
        private set

    fun nextCooldownMs(): Long {
        consecutiveFailures++
        return recoveryCycleCooldownMs(consecutiveFailures)
    }

    fun reset() {
        consecutiveFailures = 0
    }
}
