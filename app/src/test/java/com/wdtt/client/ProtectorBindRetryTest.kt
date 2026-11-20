package com.wdtt.client

import java.io.Closeable
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Test

class ProtectorBindRetryTest {

    private class FakeSocket : Closeable {
        var closed = false
        override fun close() { closed = true }
    }

    @Test
    fun succeedsOnFirstAttemptWithoutDelays() {
        val target = FakeSocket()
        val delays = mutableListOf<Long>()
        val result = bindWithRetry(attempts = 5, delayMs = 400, sleep = { delays.add(it) }) { target }
        assertSame(target, result)
        assertEquals(emptyList<Long>(), delays)
    }

    @Test
    fun retriesAfterFailuresAndSucceeds() {
        val target = FakeSocket()
        val delays = mutableListOf<Long>()
        var calls = 0
        val result = bindWithRetry(attempts = 5, delayMs = 400, sleep = { delays.add(it) }) {
            calls++
            if (calls < 3) throw IOException("Address already in use") else target
        }
        assertSame(target, result)
        assertEquals(3, calls)
        // две неудачи — два ожидания между попытками, после успеха не ждём
        assertEquals(listOf(400L, 400L), delays)
    }

    @Test
    fun throwsLastErrorAfterAllAttempts() {
        val delays = mutableListOf<Long>()
        var calls = 0
        val last = IOException("Address already in use")
        try {
            bindWithRetry(attempts = 5, delayMs = 400, sleep = { delays.add(it) }) {
                calls++
                throw if (calls == 5) last else IOException("attempt $calls")
            }
            fail("должен бросить IOException после исчерпания попыток")
        } catch (e: IOException) {
            assertSame(last, e)
        }
        assertEquals(5, calls)
        assertEquals(4, delays.size)
    }

    @Test
    fun singleAttemptDoesNotDelay() {
        var calls = 0
        try {
            bindWithRetry(attempts = 1, delayMs = 400, sleep = { fail("sleep не ожидается") }) {
                calls++
                throw IOException("busy")
            }
            fail("должен бросить IOException")
        } catch (e: IOException) {
            assertEquals("busy", e.message)
        }
        assertEquals(1, calls)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNonPositiveAttempts() {
        bindWithRetry(attempts = 0, delayMs = 400) { FakeSocket() }
    }
}
