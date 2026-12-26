package com.wdtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecoveryFailoverTest {
    private fun profile(peer: String, password: String) = ConnectionProfile(
        id = "p", name = "P", peer = peer, vkHashes = "", workersPerHash = 9, listenPort = 9000, password = password,
    )

    @Test
    fun switchIsExplainedOnce() {
        val trace = FailoverTrace()
        assertNull(trace.onAttempt("A"))
        trace.onFailed("A", FailoverReason.EXIT_LOST)
        assertEquals("[РЕЗЕРВ] A: пропал выход в интернет → переключаюсь на B", trace.onAttempt("B"))
        assertNull(trace.onAttempt("B"))
    }

    @Test
    fun retryOfSameEntryIsNotASwitch() {
        val trace = FailoverTrace()
        trace.onFailed("A", FailoverReason.ATTEMPT_FAILED)
        assertNull(trace.onAttempt("A"))
        assertNull(trace.onAttempt("B"))
    }

    @Test
    fun networkLossDoesNotBlameEntry() {
        val trace = FailoverTrace()
        trace.onFailed("A", FailoverReason.NOT_CONNECTED_IN_TIME)
        trace.reset()
        assertNull(trace.onAttempt("B"))
    }

    @Test
    fun labelShowsProfileAndRealHost() {
        assertEquals("«Дом» (entry.example.org)", failoverEntryLabel(" Дом ", "entry.example.org:3478"))
        assertEquals("entry.example.org", failoverEntryLabel("", "entry.example.org"))
        assertEquals("«Дом» (адрес не задан)", failoverEntryLabel("Дом", ""))
    }

    @Test
    fun profilesThatCannotConnectAreSkipped() {
        assertTrue(isRecoveryCandidate(profile("entry.example.org", "secret")))
        assertFalse(isRecoveryCandidate(profile("", "secret")))
        assertFalse(isRecoveryCandidate(profile("entry.example.org", " ")))
    }

    /** Ручной выбор пробуется первым в каждом круге, остальные идут в порядке списка. */
    @Test
    fun manualChoiceStaysFirstAndOthersFollowListOrder() {
        val ids = listOf("a", "b", "c")
        assertEquals(listOf("c", "a", "b"), recoveryProfileOrder(ids, "b"))
    }
}
