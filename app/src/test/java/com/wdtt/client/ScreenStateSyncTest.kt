package com.wdtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenStateSyncTest {

    @Test
    fun freshProcessWhileScreenOnNeedsNoCommand() {
        val sync = ScreenStateStdinSync<Any>()
        val proc = Any()

        assertNull(sync.nextCommandFor(proc))
        // Repeated check stays silent.
        assertNull(sync.nextCommandFor(proc))
    }

    @Test
    fun freshProcessWhileScreenOffReceivesScreenOffOnce() {
        val sync = ScreenStateStdinSync<Any>()
        val proc = Any()

        assertTrue(sync.setDesired(false))
        assertFalse(sync.setDesired(false))

        assertEquals("SCREEN_OFF", sync.nextCommandFor(proc))
        sync.markSent(proc, "SCREEN_OFF")
        assertNull(sync.nextCommandFor(proc))
    }

    @Test
    fun rapidOffThenOnBeforeWriteCoalescesWithoutStaleOff() {
        val sync = ScreenStateStdinSync<Any>()
        val proc = Any()

        // Process started while screen was on.
        assertNull(sync.nextCommandFor(proc))

        // Screen turned off and back on before IO thread acquired lock.
        assertTrue(sync.setDesired(false))
        assertTrue(sync.setDesired(true))

        assertNull(sync.nextCommandFor(proc))
    }

    @Test
    fun toggleDuringWriteEmitsFollowUpCommand() {
        val sync = ScreenStateStdinSync<Any>()
        val proc = Any()

        assertTrue(sync.setDesired(false))
        val first = sync.nextCommandFor(proc)
        assertEquals("SCREEN_OFF", first)

        // Screen turns back on while first write is in flight.
        assertTrue(sync.setDesired(true))
        sync.markSent(proc, first!!)

        val second = sync.nextCommandFor(proc)
        assertEquals("SCREEN_ON", second)
        sync.markSent(proc, second!!)
        assertNull(sync.nextCommandFor(proc))
    }

    @Test
    fun newProcessWhileScreenStillOffGetsScreenOff() {
        val sync = ScreenStateStdinSync<Any>()
        val proc1 = Any()
        val proc2 = Any()

        assertTrue(sync.setDesired(false))
        assertEquals("SCREEN_OFF", sync.nextCommandFor(proc1))
        sync.markSent(proc1, "SCREEN_OFF")

        // Transport restarted while screen remained off.
        assertEquals("SCREEN_OFF", sync.nextCommandFor(proc2))
        sync.markSent(proc2, "SCREEN_OFF")
        assertNull(sync.nextCommandFor(proc2))
    }

    @Test
    fun failedWriteDoesNotMarkStateSent() {
        val sync = ScreenStateStdinSync<Any>()
        val proc = Any()

        assertTrue(sync.setDesired(false))
        assertEquals("SCREEN_OFF", sync.nextCommandFor(proc))
        // Simulate IOException: markSent is NOT called.
        assertEquals("SCREEN_OFF", sync.nextCommandFor(proc))
    }

    @Test
    fun wakeTrackerReportsScreenIsOnAndClearsOnDelivery() {
        val tracker = ScreenWakeNetworkTracker()
        val rec = tracker.onPrimaryNetworkChanged(generation = 1L, shouldRecord = true)
        assertEquals(ScreenOffNetworkResult.SCREEN_IS_ON, rec.result)
        val pending = rec.pending!!
        assertEquals(1L, pending.generation)

        tracker.markDelivered(pending.generation, pending.seq)
        assertNull(tracker.onScreenOn(1L))
    }

    @Test
    fun wakeTrackerRecordsPrimaryChangeDuringSleepAndClearsOnlyAfterDelivery() {
        val tracker = ScreenWakeNetworkTracker()
        tracker.onScreenOff()
        val first = tracker.onPrimaryNetworkChanged(generation = 5L, shouldRecord = true)
        assertEquals(ScreenOffNetworkResult.RECORDED_FOR_WAKE, first.result)
        // Multiple switches during sleep advance seq and coalesce into the latest token.
        val second = tracker.onPrimaryNetworkChanged(generation = 5L, shouldRecord = true)
        assertEquals(ScreenOffNetworkResult.RECORDED_FOR_WAKE, second.result)
        assertTrue(second.pending!!.seq > first.pending!!.seq)

        val woke = tracker.onScreenOn(5L)
        assertEquals(second.pending, woke)
        // Before delivery completes, a rapid SCREEN_OFF -> SCREEN_ON preserves the switch.
        tracker.onScreenOff()
        assertEquals(second.pending, tracker.onScreenOn(5L))

        // Delivering an older seq must not clear the newer switch.
        tracker.markDelivered(5L, first.pending!!.seq)
        assertEquals(second.pending, tracker.pendingFor(5L))

        // Delivering the exact seq clears it.
        tracker.markDelivered(5L, second.pending!!.seq)
        assertNull(tracker.onScreenOn(5L))
    }

    @Test
    fun wakeTrackerPreservesSwitchWhenScreenTurnsOffBeforeCoalesceCompletes() {
        val tracker = ScreenWakeNetworkTracker()
        // Network switches while screen is ON (starts 350 ms coalesce window).
        val rec = tracker.onPrimaryNetworkChanged(generation = 3L, shouldRecord = true)
        assertEquals(ScreenOffNetworkResult.SCREEN_IS_ON, rec.result)
        // Screen turns OFF before NETWORK_CHANGED is delivered -> cancel() runs, markDelivered does not.
        tracker.onScreenOff()
        // Next wake must still replay the undelivered switch.
        val replayed = tracker.onScreenOn(3L)
        assertEquals(rec.pending, replayed)
        tracker.markDelivered(replayed!!.generation, replayed.seq)
        assertNull(tracker.onScreenOn(3L))
    }

    @Test
    fun wakeTrackerIgnoresUnchangedOrStaleGenerationOrStoppedTunnel() {
        val tracker = ScreenWakeNetworkTracker()

        // No network change while screen off -> no wake kick.
        tracker.onScreenOff()
        assertNull(tracker.onScreenOn(5L))

        // Stopped tunnel / initial discovery while screen off -> ignored.
        tracker.onScreenOff()
        val ignored = tracker.onPrimaryNetworkChanged(generation = 5L, shouldRecord = false)
        assertEquals(ScreenOffNetworkResult.IGNORED_WHILE_SCREEN_OFF, ignored.result)
        assertNull(ignored.pending)
        assertNull(tracker.onScreenOn(5L))

        // Generation changed while screen off -> stale pending switch suppressed and cleared.
        tracker.onScreenOff()
        tracker.onPrimaryNetworkChanged(generation = 5L, shouldRecord = true)
        assertNull(tracker.onScreenOn(6L))
        assertNull(tracker.pendingFor(5L))
    }

    @Test
    fun wakeTrackerResetClearsPendingWithoutFlippingScreenOn() {
        val tracker = ScreenWakeNetworkTracker()
        tracker.onScreenOff()
        tracker.onPrimaryNetworkChanged(generation = 5L, shouldRecord = true)
        // Tunnel restarted while screen remained off.
        tracker.reset()
        assertNull(tracker.onScreenOn(5L))

        // While screen is off again, reset preserves screenOff state for subsequent changes.
        tracker.onScreenOff()
        tracker.reset()
        val rec = tracker.onPrimaryNetworkChanged(generation = 7L, shouldRecord = true)
        assertEquals(ScreenOffNetworkResult.RECORDED_FOR_WAKE, rec.result)
        assertEquals(rec.pending, tracker.onScreenOn(7L))
    }
}
