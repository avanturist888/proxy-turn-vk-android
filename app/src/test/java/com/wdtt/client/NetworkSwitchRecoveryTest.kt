package com.wdtt.client

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class NetworkSwitchRecoveryTest {
    @Test fun notifiedAndRecoveredDoesNotEscalate() = runBlocking {
        val recovery = NetworkSwitchRecovery(
            scope = this,
            coalesceDelayMs = 10L,
            escalationDelayMs = 40L,
        )
        val notified = CompletableDeferred<Unit>()
        val escalated = AtomicInteger(0)

        recovery.onNetworkSwitched(
            isEligible = { true },
            notifyNetworkChanged = { true },
            isRecovered = { true },
            onNotified = { notified.complete(Unit) },
            escalate = { escalated.incrementAndGet() },
        )

        withTimeout(1_000) { notified.await() }
        delay(80L)
        assertEquals(0, escalated.get())
    }

    @Test fun notifiedAndNotRecoveredEscalatesAfterTimeout() = runBlocking {
        val recovery = NetworkSwitchRecovery(
            scope = this,
            coalesceDelayMs = 10L,
            escalationDelayMs = 40L,
        )
        val notified = AtomicInteger(0)
        val escalated = CompletableDeferred<Unit>()

        recovery.onNetworkSwitched(
            isEligible = { true },
            notifyNetworkChanged = { notified.incrementAndGet(); true },
            isRecovered = { false },
            escalate = { escalated.complete(Unit) },
        )

        withTimeout(1_000) { escalated.await() }
        assertEquals(1, notified.get())
    }

    @Test fun failedNotifyEscalatesWithoutWaitingForTimeout() = runBlocking {
        val recovery = NetworkSwitchRecovery(
            scope = this,
            coalesceDelayMs = 10L,
            escalationDelayMs = 60_000L,
        )
        val escalated = CompletableDeferred<Unit>()

        recovery.onNetworkSwitched(
            isEligible = { true },
            notifyNetworkChanged = { false },
            isRecovered = { false },
            escalate = { escalated.complete(Unit) },
        )

        withTimeout(1_000) { escalated.await() }
    }

    @Test fun newNetworkEventCancelsPreviousEscalationTimer() = runBlocking {
        val recovery = NetworkSwitchRecovery(
            scope = this,
            coalesceDelayMs = 20L,
            escalationDelayMs = 80L,
        )
        val firstEscalated = AtomicInteger(0)
        val secondNotified = CompletableDeferred<Unit>()
        val secondEscalated = AtomicInteger(0)

        recovery.onNetworkSwitched(
            isEligible = { true },
            notifyNetworkChanged = { true },
            isRecovered = { false },
            escalate = { firstEscalated.incrementAndGet() },
        )
        delay(35L)
        recovery.onNetworkSwitched(
            isEligible = { true },
            notifyNetworkChanged = { true },
            isRecovered = { true },
            onNotified = { secondNotified.complete(Unit) },
            escalate = { secondEscalated.incrementAndGet() },
        )

        withTimeout(1_000) { secondNotified.await() }
        delay(120L)
        assertEquals(0, firstEscalated.get())
        assertEquals(0, secondEscalated.get())
    }

    @Test fun cancelStopsPendingEscalation() = runBlocking {
        val recovery = NetworkSwitchRecovery(
            scope = this,
            coalesceDelayMs = 10L,
            escalationDelayMs = 60L,
        )
        val notified = CompletableDeferred<Unit>()
        val escalated = AtomicInteger(0)

        recovery.onNetworkSwitched(
            isEligible = { true },
            notifyNetworkChanged = { true },
            isRecovered = { false },
            onNotified = { notified.complete(Unit) },
            escalate = { escalated.incrementAndGet() },
        )

        withTimeout(1_000) { notified.await() }
        recovery.cancel()
        delay(100L)
        assertEquals(0, escalated.get())
    }

    @Test fun generationChangeSuppressesStaleEscalation() = runBlocking {
        val session = SessionGeneration()
        val expected = session.incrementAndGet()
        val recovery = NetworkSwitchRecovery(
            scope = this,
            coalesceDelayMs = 10L,
            escalationDelayMs = 50L,
        )
        val notified = CompletableDeferred<Unit>()
        val escalated = AtomicInteger(0)

        recovery.onNetworkSwitched(
            isEligible = { session.get() == expected },
            notifyNetworkChanged = { true },
            isRecovered = { false },
            onNotified = { notified.complete(Unit) },
            escalate = { escalated.incrementAndGet() },
        )

        withTimeout(1_000) { notified.await() }
        session.incrementAndGet()
        delay(90L)
        assertEquals(0, escalated.get())
    }
}
