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

    @Test fun asyncStartDoesNotFinishBeforeAttemptBecomesActive() {
        val tracker = AttemptLivenessTracker(initiallyStarted = false)
        repeat(5) { assertFalse(tracker.update(active = false)) }
        assertFalse(tracker.update(active = true))
        assertFalse(tracker.update(active = true))
        assertFalse(tracker.update(active = false)) // single idle poll may be a flag hand-off
        assertTrue(tracker.update(active = false))
    }

    @Test fun syncStartFinishesWhenAlreadyIdle() {
        val tracker = AttemptLivenessTracker(initiallyStarted = true)
        assertFalse(tracker.update(active = false))
        assertTrue(tracker.update(active = false))
    }

    @Test fun syncStartStaysWhileActiveAndFinishesAfterIdle() {
        val tracker = AttemptLivenessTracker(initiallyStarted = true)
        repeat(3) { assertFalse(tracker.update(active = true)) }
        assertFalse(tracker.update(active = false))
        assertFalse(tracker.update(active = true)) // brief gap between state flags resets the count
        assertFalse(tracker.update(active = false))
        assertTrue(tracker.update(active = false))
    }

    @Test fun asyncStartFinishesQuicklyWhenStartFailedBeforeFirstPoll() {
        val gate = RecoveryCommandGate()
        val loop = gate.beginLoop()!!
        val req = gate.nextAttempt(loop)!!
        val tracker = AttemptLivenessTracker(initiallyStarted = false)

        // START_SAVED дошёл до startTunnel(), и тот сразу провалился (например, пустой пароль)
        // до первого 1-секундного опроса: active уже false, но started = true.
        gate.markAttemptStarted(req)
        assertFalse(tracker.update(active = false, started = gate.isAttemptStarted(req), failedBeforeStart = gate.isAttemptFailed(req)))
        assertTrue(tracker.update(active = false, started = gate.isAttemptStarted(req), failedBeforeStart = gate.isAttemptFailed(req)))
    }

    @Test fun asyncStartFinishesImmediatelyOnErrorBeforeStartTunnel() {
        val gate = RecoveryCommandGate()
        val loop = gate.beginLoop()!!
        val req = gate.nextAttempt(loop)!!
        val tracker = AttemptLivenessTracker(initiallyStarted = false)

        // Пока команда грузит настройки — не завершаем преждевременно.
        assertFalse(tracker.update(active = false, started = gate.isAttemptStarted(req), failedBeforeStart = gate.isAttemptFailed(req)))
        // Исключение при чтении настроек до startTunnel() сразу отдаёт сигнал failedBeforeStart.
        gate.markAttemptFailed(req)
        assertTrue(tracker.update(active = false, started = gate.isAttemptStarted(req), failedBeforeStart = gate.isAttemptFailed(req)))
    }

    @Test fun staleRequestCannotMarkNextAttemptStartedOrFailed() {
        val gate = RecoveryCommandGate()
        val loop = gate.beginLoop()!!
        val req1 = gate.nextAttempt(loop)!!
        val req2 = gate.nextAttempt(loop)!!

        gate.markAttemptStarted(req1)
        gate.markAttemptFailed(req1)
        assertFalse(gate.isAttemptStarted(req2))
        assertFalse(gate.isAttemptFailed(req2))
    }
}
