package com.wdtt.client

import org.junit.Assert.*
import org.junit.Test

class RecoveryPolicyTest {
    @Test fun twoFailuresRestartButASuccessResetsTheStreak() {
        val policy = RecoveryPolicy()
        assertFalse(policy.record(false, 0))
        assertFalse(policy.record(true, 1000))
        assertFalse(policy.record(false, 2000))
        assertTrue(policy.record(false, 3000))
    }

    @Test fun repeatedBadCoverageIsRateLimitedAndRecoversAgain() {
        val policy = RecoveryPolicy()
        assertFalse(policy.record(false, 0))
        assertTrue(policy.record(false, 1000))
        assertFalse(policy.record(false, 2000))
        assertFalse(policy.record(false, 3000))
        assertTrue(policy.record(false, 16000))
        assertFalse(policy.record(true, 17000))
        assertFalse(policy.record(false, 32000))
        assertTrue(policy.record(false, 33000))
    }

    @Test fun recoveryCycleCooldownProgressesFrom5sTo15sTo60s() {
        assertEquals(5_000L, recoveryCycleCooldownMs(0))
        assertEquals(5_000L, recoveryCycleCooldownMs(1))
        assertEquals(15_000L, recoveryCycleCooldownMs(2))
        assertEquals(60_000L, recoveryCycleCooldownMs(3))
        assertEquals(60_000L, recoveryCycleCooldownMs(10))
    }

    @Test fun recoveryCycleBackoffProgressesAndResets() {
        val backoff = RecoveryCycleBackoff()
        assertEquals(0, backoff.consecutiveFailures)
        assertEquals(5_000L, backoff.nextCooldownMs())
        assertEquals(1, backoff.consecutiveFailures)
        assertEquals(15_000L, backoff.nextCooldownMs())
        assertEquals(2, backoff.consecutiveFailures)
        assertEquals(60_000L, backoff.nextCooldownMs())
        assertEquals(3, backoff.consecutiveFailures)
        assertEquals(60_000L, backoff.nextCooldownMs())
        assertEquals(4, backoff.consecutiveFailures)

        backoff.reset()
        assertEquals(0, backoff.consecutiveFailures)
        assertEquals(5_000L, backoff.nextCooldownMs())
        assertEquals(1, backoff.consecutiveFailures)
    }
}
