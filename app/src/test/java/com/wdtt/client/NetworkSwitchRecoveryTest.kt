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

    @Test fun oneWayUplinkTrafficWithoutDownlinkGrowthEscalates() = runBlocking {
        var now = 10_000L
        var rxBytes = 50_000L
        var txBytes = 20_000L
        var lastStatsAt = 9_500L
        var baseline: TunnelTrafficBaseline? = null

        val recovery = NetworkSwitchRecovery(
            scope = this,
            coalesceDelayMs = 10L,
            escalationDelayMs = 60L,
            nowMs = { now },
        )
        val escalated = CompletableDeferred<Unit>()

        recovery.onNetworkSwitched(
            isEligible = { true },
            onBeforeNotify = { kickedAt ->
                baseline = TunnelTrafficBaseline(kickedAtMs = kickedAt, rxBytes = rxBytes, txBytes = txBytes)
            },
            notifyNetworkChanged = { true },
            isRecovered = { kickedAt ->
                val b = baseline ?: TunnelTrafficBaseline(kickedAt, rxBytes, txBytes)
                isTunnelRecoveredAfterNetworkSwitch(
                    baseline = b,
                    current = TunnelTrafficSnapshot(
                        running = true,
                        activeWorkers = 9,
                        lastActiveAtMs = lastStatsAt,
                        lastStatsReceivedAtMs = lastStatsAt,
                        rxBytes = rxBytes,
                        txBytes = txBytes,
                    ),
                )
            },
            escalate = { escalated.complete(Unit) },
        )

        // Simulate uplink growing every 3s while rxBytes never advances (one-way dead path).
        delay(20L)
        now = 13_000L; txBytes += 4_096L; lastStatsAt = now
        delay(15L)
        now = 16_000L; txBytes += 4_096L; lastStatsAt = now
        delay(15L)
        now = 19_000L; txBytes += 4_096L; lastStatsAt = now

        withTimeout(1_000) { escalated.await() }
    }

    @Test fun trafficRecoveryDecisionHandlesBidirectionalIdleAndDeadPaths() {
        val baseline = TunnelTrafficBaseline(kickedAtMs = 10_000L, rxBytes = 1_000L, txBytes = 500L)

        // Bidirectional traffic (both tx and rx grew) -> recovered.
        assertTrue(
            isTunnelRecoveredAfterNetworkSwitch(
                baseline = baseline,
                current = TunnelTrafficSnapshot(
                    running = true,
                    activeWorkers = 9,
                    lastActiveAtMs = 20_000L,
                    lastStatsReceivedAtMs = 20_000L,
                    rxBytes = 2_000L,
                    txBytes = 1_500L,
                ),
            )
        )

        // Idle tunnel (no new tx since kick, live workers + fresh stats) -> recovered.
        assertTrue(
            isTunnelRecoveredAfterNetworkSwitch(
                baseline = baseline,
                current = TunnelTrafficSnapshot(
                    running = true,
                    activeWorkers = 9,
                    lastActiveAtMs = 20_000L,
                    lastStatsReceivedAtMs = 20_000L,
                    rxBytes = 1_000L,
                    txBytes = 500L,
                ),
            )
        )

        // One-way dead path (tx grew, rx unchanged) -> NOT recovered.
        assertFalse(
            isTunnelRecoveredAfterNetworkSwitch(
                baseline = baseline,
                current = TunnelTrafficSnapshot(
                    running = true,
                    activeWorkers = 9,
                    lastActiveAtMs = 20_000L,
                    lastStatsReceivedAtMs = 20_000L,
                    rxBytes = 1_000L,
                    txBytes = 900L,
                ),
            )
        )

        // Stale stats before kickedAtMs + 2000ms -> NOT recovered.
        assertFalse(
            isTunnelRecoveredAfterNetworkSwitch(
                baseline = baseline,
                current = TunnelTrafficSnapshot(
                    running = true,
                    activeWorkers = 9,
                    lastActiveAtMs = 11_000L,
                    lastStatsReceivedAtMs = 11_000L,
                    rxBytes = 2_000L,
                    txBytes = 500L,
                ),
            )
        )

        // Zero active workers -> NOT recovered even if idle.
        assertFalse(
            isTunnelRecoveredAfterNetworkSwitch(
                baseline = baseline,
                current = TunnelTrafficSnapshot(
                    running = true,
                    activeWorkers = 0,
                    lastActiveAtMs = 20_000L,
                    lastStatsReceivedAtMs = 20_000L,
                    rxBytes = 1_000L,
                    txBytes = 500L,
                ),
            )
        )
    }

    @Test fun generationRaceBetweenEligibilityAndNotifyOrEscalateIsBlocked() = runBlocking {
        val session = SessionGeneration()
        val expected = session.incrementAndGet()
        val recovery = NetworkSwitchRecovery(
            scope = this,
            coalesceDelayMs = 10L,
            escalationDelayMs = 30L,
        )
        val notifyFailedLogged = AtomicInteger(0)
        val escalated = AtomicInteger(0)

        // Race #1: generation advances right after isEligible() passes and before notifyNetworkChanged() runs.
        recovery.onNetworkSwitched(
            isEligible = { session.get() == expected },
            onBeforeNotify = { session.incrementAndGet() },
            notifyNetworkChanged = {
                if (session.get() != expected) false else true
            },
            isRecovered = { false },
            onNotifyFailed = { notifyFailedLogged.incrementAndGet() },
            escalate = { escalated.incrementAndGet() },
        )

        delay(80L)
        assertEquals(0, notifyFailedLogged.get())
        assertEquals(0, escalated.get())

        // Race #2: generation advances right inside TunnelManager stale-generation guards.
        val staleGen = TunnelManager.currentGeneration() + 999L
        assertFalse(TunnelManager.notifyNetworkChanged(staleGen))
        TunnelManager.reconnectAll("stale-race-test", preserveVpn = true, expectedGeneration = staleGen)
        assertFalse(TunnelManager.isReconnecting.value)
    }
}
