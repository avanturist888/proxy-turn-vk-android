package com.wdtt.client

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class UnderlyingNetworkStateTest {
    @Test fun networkReturnWakesRecoveryWithoutARunningProcess() = runBlocking {
        val state = UnderlyingNetworkState()
        state.update("cell:first")
        val first = state.current
        val waiting = async { state.awaitChange(first.revision, 60_000) }
        yield()
        state.update("")
        assertTrue(waiting.await())
        assertFalse(state.current.available)
        val returning = async { state.awaitAvailable() }
        yield()
        assertFalse(returning.isCompleted)
        state.update("cell:second")
        assertEquals("cell:second", withTimeout(1000) { returning.await() }.fingerprint)
    }

    @Test fun aChangeBeforeCooldownStartsIsNotLost() = runBlocking {
        val state = UnderlyingNetworkState()
        state.update("wifi:first")
        val attempted = state.current.revision
        state.update("cell:second")
        assertTrue(withTimeout(1000) { state.awaitChange(attempted, 60_000) })
        val current = state.current.revision
        state.update("cell:second")
        assertEquals(current, state.current.revision)
        assertFalse(state.awaitChange(current, 10))
    }

    @Test fun repeatedOutagesAndAddressChangesRemainObservable() = runBlocking {
        val state = UnderlyingNetworkState()
        for (fingerprint in listOf("cell:one", "", "cell:two", "wifi:one", "wifi:two", "", "cell:three")) {
            val old = state.current.revision
            state.update(fingerprint)
            assertTrue(state.awaitChange(old, 1000))
            assertEquals(fingerprint.isNotEmpty(), state.current.available)
        }
    }

    @Test fun explicitStopCancelsNetworkWaitAndLaterEventsDoNotResumeIt() = runBlocking {
        val state = UnderlyingNetworkState()
        var started = false
        val loop = launch { state.awaitAvailable(); started = true }
        yield()
        loop.cancelAndJoin()
        state.update("cell:new")
        yield()
        assertFalse(started)
    }

    @Test fun onlineNetworkChurnDoesNotSignalLossOrExtendTheWait() = runBlocking {
        val state = UnderlyingNetworkState()
        state.update("wifi:stable|cell:one")
        val waiting = async { state.awaitUnavailable(100) }
        val changing = launch {
            var revision = 0
            while (isActive) {
                state.update("wifi:stable|cell:${revision++}")
                delay(1)
            }
        }
        try {
            assertFalse(withTimeout(1000) { waiting.await() })
        } finally { changing.cancelAndJoin() }
        val lost = async { state.awaitUnavailable(60_000) }
        yield()
        state.update("")
        assertTrue(withTimeout(1000) { lost.await() })
    }

    @Test fun updateTransitionDistinguishesOnlineSwitchFromLossAndRecovery() {
        val state = UnderlyingNetworkState()
        val initial = state.updateTransition("wifi:one")
        assertTrue(initial.changed)
        assertFalse(initial.switchedOnline)
        assertFalse(initial.lostAll)

        val duplicate = state.updateTransition("wifi:one")
        assertFalse(duplicate.changed)
        assertFalse(duplicate.switchedOnline)

        val switched = state.updateTransition("cell:two")
        assertTrue(switched.changed)
        assertTrue(switched.switchedOnline)
        assertFalse(switched.lostAll)

        val lost = state.updateTransition("")
        assertTrue(lost.changed)
        assertFalse(lost.switchedOnline)
        assertTrue(lost.lostAll)

        val restored = state.updateTransition("wifi:three")
        assertTrue(restored.changed)
        assertFalse(restored.switchedOnline)
        assertFalse(restored.lostAll)
    }

    @Test fun backupNetworkChurnDoesNotTriggerOnlineSwitch() {
        val state = UnderlyingNetworkState()
        val initial = state.updateTransition(
            fingerprint = "net1:wifi:dns=1.1.1.1|net2:cell:dns=8.8.8.8",
            primaryFingerprint = "net1:wifi:dns=1.1.1.1",
        )
        assertTrue(initial.changed)
        assertFalse(initial.switchedOnline)

        // Backup cellular DNS changes while Wi-Fi remains the primary underlying network.
        val backupDnsChange = state.updateTransition(
            fingerprint = "net1:wifi:dns=1.1.1.1|net2:cell:dns=8.8.4.4",
            primaryFingerprint = "net1:wifi:dns=1.1.1.1",
        )
        assertTrue(backupDnsChange.changed)
        assertFalse(backupDnsChange.primaryChanged)
        assertFalse(backupDnsChange.switchedOnline)
        assertFalse(backupDnsChange.lostAll)

        // Backup cellular drops completely while Wi-Fi stays intact.
        val backupLost = state.updateTransition(
            fingerprint = "net1:wifi:dns=1.1.1.1",
            primaryFingerprint = "net1:wifi:dns=1.1.1.1",
        )
        assertTrue(backupLost.changed)
        assertFalse(backupLost.primaryChanged)
        assertFalse(backupLost.switchedOnline)
        assertFalse(backupLost.lostAll)

        // Primary Wi-Fi routing/DNS changes -> must trigger switchedOnline.
        val primaryDnsChange = state.updateTransition(
            fingerprint = "net1:wifi:dns=9.9.9.9",
            primaryFingerprint = "net1:wifi:dns=9.9.9.9",
        )
        assertTrue(primaryDnsChange.changed)
        assertTrue(primaryDnsChange.primaryChanged)
        assertTrue(primaryDnsChange.switchedOnline)

        // Primary switches from Wi-Fi to Cellular -> must trigger switchedOnline.
        val switchedToCell = state.updateTransition(
            fingerprint = "net2:cell:dns=8.8.4.4",
            primaryFingerprint = "net2:cell:dns=8.8.4.4",
        )
        assertTrue(switchedToCell.changed)
        assertTrue(switchedToCell.primaryChanged)
        assertTrue(switchedToCell.switchedOnline)
    }

    @Test fun selectPrimaryUnderlyingNetworkPrefersActiveThenValidatedAndTransportRank() {
        val cellValidated = UnderlyingNetworkCandidate(
            id = "net2",
            transportRank = 1,
            validated = true,
            isSystemActive = false,
            fingerprint = "net2:cell",
        )
        val wifiUnvalidated = UnderlyingNetworkCandidate(
            id = "net1",
            transportRank = 2,
            validated = false,
            isSystemActive = false,
            fingerprint = "net1:wifi",
        )
        // Unvalidated Wi-Fi must not preempt validated cellular.
        assertEquals("net2:cell", selectPrimaryUnderlyingNetwork(listOf(cellValidated, wifiUnvalidated))?.fingerprint)

        // Once Wi-Fi is validated, Wi-Fi beats cellular.
        val wifiValidated = wifiUnvalidated.copy(validated = true)
        assertEquals("net1:wifi", selectPrimaryUnderlyingNetwork(listOf(cellValidated, wifiValidated))?.fingerprint)

        // Explicit OS active non-VPN network wins even over higher-rank transport.
        val cellActive = cellValidated.copy(isSystemActive = true)
        assertEquals("net2:cell", selectPrimaryUnderlyingNetwork(listOf(cellActive, wifiValidated))?.fingerprint)
    }
}
