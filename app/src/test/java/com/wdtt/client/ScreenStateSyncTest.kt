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
}
