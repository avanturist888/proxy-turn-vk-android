package com.wdtt.client

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VkCallLivenessTest {
    private fun error(code: Int, msg: String) = """{"error":{"error_code":$code,"error_msg":"$msg"}}"""

    @Test
    fun sessionErrorsAreNotDead() {
        val s = VkCallLiveness.classify(error(102, "session not found"))
        assertTrue(s is VkCallLiveness.State.Unknown && s.auth)
        assertTrue(VkCallLiveness.classify(error(5, "User authorization failed")) is VkCallLiveness.State.Unknown)
        // Код «звонок завершён», но текст про сессию — не верим.
        assertTrue(VkCallLiveness.classify(error(9001, "Session expired")) is VkCallLiveness.State.Unknown)
        // «not found» без звонка в тексте — не вердикт.
        assertTrue(VkCallLiveness.classify(error(100, "Not found")) is VkCallLiveness.State.Unknown)
        assertTrue(VkCallLiveness.classify(error(10, "Internal server error")) is VkCallLiveness.State.Unknown)
        assertTrue(VkCallLiveness.classify("<html>502</html>") is VkCallLiveness.State.Unknown)
    }

    @Test
    fun confirmedEndedCallIsDead() {
        assertTrue(VkCallLiveness.classify(error(100, "Call not found")) is VkCallLiveness.State.Ended)
        assertTrue(VkCallLiveness.classify(error(9001, "Call finished")) is VkCallLiveness.State.Ended)
        assertTrue(VkCallLiveness.classify(error(954, "")) is VkCallLiveness.State.Ended)
        assertEquals(VkCallLiveness.State.Alive, VkCallLiveness.classify("""{"response":{}}"""))
    }

    @Test
    fun reasonDoesNotCarryServerText() {
        val s = VkCallLiveness.classify(error(100, "Call not found: SECRETTEXT"))
        assertFalse(s.toString().contains("SECRETTEXT"))
        assertFalse(VkCallLiveness.classify(error(102, "session SECRETTEXT")).toString().contains("SECRETTEXT"))
    }

    @Test
    fun successfulJoinClearsEndedMark() {
        val hash = "LIVENESSTESTHASH0000000000000000000000001"
        VkCallLiveness.record(hash, VkCallLiveness.State.Ended("VK код 954"))
        assertTrue(VkCallLiveness.isConfirmedEnded("https://vk.com/call/join/$hash"))
        VkCallLiveness.noteJoined(hash)
        assertFalse(VkCallLiveness.isConfirmedEnded(hash))
    }

    @Test
    fun resetDropsTokenFetchedForPreviousAccount() = runBlocking {
        val cache = EpochTokenCache(ttlMs = 60_000, retryMs = 60_000)
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val old = async {
            cache.get {
                started.complete(Unit)
                gate.await()
                "old-account"
            }
        }
        started.await()
        cache.reset() // выход / вход другим аккаунтом, пока токен летел
        gate.complete(Unit)
        assertNull(old.await())
        yield()
        assertEquals("new-account", cache.get { "new-account" })
    }

    @Test
    fun cacheInvalidateAndFailureBackoff() = runBlocking {
        var now = 0L
        val cache = EpochTokenCache(ttlMs = 1_000, retryMs = 1_000, now = { now })
        assertEquals("a", cache.get { "a" })
        assertEquals("a", cache.get { "b" })
        cache.invalidate("other") // чужой токен не трогает текущий
        assertEquals("a", cache.get { "b" })
        cache.invalidate("a")
        assertEquals("b", cache.get { "b" })

        val failing = EpochTokenCache(ttlMs = 1_000, retryMs = 1_000, now = { now })
        now = 10
        assertNull(failing.get { null })
        assertNull(failing.get { "x" }) // недавно не вышло — не ждём снова
        failing.reset()
        assertEquals("x", failing.get { "x" })
    }
}
