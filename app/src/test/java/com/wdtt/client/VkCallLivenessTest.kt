package com.wdtt.client

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class VkCallLivenessTest {
    private fun error(code: Int, msg: String) = """{"error":{"error_code":$code,"error_msg":"$msg"}}"""
    private fun ok(token: String): TokenFetchResult = TokenFetchResult.Success(token)
    private val transient: TokenFetchResult = TokenFetchResult.TransientFailure
    private val auth: TokenFetchResult = TokenFetchResult.AuthFailure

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
                ok("old-account")
            }
        }
        started.await()
        cache.reset() // выход / вход другим аккаунтом, пока токен летел
        gate.complete(Unit)
        assertNull(old.await())
        yield()
        assertEquals("new-account", cache.get { ok("new-account") })
    }

    @Test
    fun cacheInvalidateAndFailureBackoff() = runBlocking {
        var now = 0L
        val cache = EpochTokenCache(ttlMs = 1_000, retryMs = 1_000, now = { now })
        assertEquals("a", cache.get { ok("a") })
        assertEquals("a", cache.get { ok("b") })
        cache.invalidate("other") // чужой токен не трогает текущий
        assertEquals("a", cache.get { ok("b") })
        cache.invalidate("a")
        assertEquals("b", cache.get { ok("b") })

        val failing = EpochTokenCache(ttlMs = 1_000, retryMs = 1_000, now = { now })
        now = 10
        assertNull(failing.get { auth })
        assertNull(failing.get { ok("x") }) // недавно не вышло — не ждём снова
        failing.reset()
        assertEquals("x", failing.get { ok("x") })
    }

    @Test
    fun transientFailureRetriesAfterShortWindow() = runBlocking {
        var now = 1_000L
        val cache = EpochTokenCache(ttlMs = 60_000, retryMs = 300_000, transientRetryMs = 5_000, now = { now })
        assertNull(cache.get { transient })
        now += 4_999
        var calls = 0
        assertNull(cache.get { calls++; ok("x") }) // ещё в коротком окне
        assertEquals(0, calls)
        now += 1
        assertEquals("x", cache.get { calls++; ok("x") }) // не 5 минут, а короткое окно
        assertEquals(1, calls)
    }

    @Test
    fun authFailureHonorsFullRetryWindow() = runBlocking {
        var now = 1_000L
        val cache = EpochTokenCache(ttlMs = 60_000, retryMs = 300_000, transientRetryMs = 5_000, now = { now })
        assertNull(cache.get { auth })
        now += 5_000
        assertNull(cache.get { ok("x") })
        now += 294_999
        assertNull(cache.get { ok("x") })
        now += 1
        assertEquals("x", cache.get { ok("x") })
    }

    @Test
    fun successClearsFailureState() = runBlocking {
        var now = 1_000L
        val cache = EpochTokenCache(ttlMs = 1_000, retryMs = 300_000, transientRetryMs = 5_000, now = { now })
        assertNull(cache.get { transient })
        now += 5_000
        assertEquals("a", cache.get { ok("a") })
        cache.invalidate("a")
        // Прошлая неудача забыта: следующий запрос идёт сразу.
        assertEquals("b", cache.get { ok("b") })
    }

    @Test
    fun cancellationDoesNotPoisonCache() = runBlocking {
        val cache = EpochTokenCache(ttlMs = 60_000, retryMs = 300_000, transientRetryMs = 5_000, now = { 1_000L })
        var cancelled = false
        try {
            cache.get { throw CancellationException("stop") }
        } catch (e: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertEquals("x", cache.get { ok("x") })
    }

    @Test
    fun resetClearsFailureState() = runBlocking {
        val cache = EpochTokenCache(ttlMs = 60_000, retryMs = 300_000, transientRetryMs = 5_000, now = { 1_000L })
        assertNull(cache.get { auth })
        cache.reset()
        assertEquals("x", cache.get { ok("x") })
    }

    @Test
    fun tokenErrorClassification() {
        assertEquals(transient, VkCallLiveness.tokenFailureOf(UnknownHostException("host")))
        assertEquals(transient, VkCallLiveness.tokenFailureOf(SocketTimeoutException("timeout")))
        assertEquals(auth, VkCallLiveness.tokenFailureOf(IllegalStateException("x")))
        assertTrue(VkCallLiveness.isTransientHttp(429))
        assertTrue(VkCallLiveness.isTransientHttp(500))
        assertTrue(VkCallLiveness.isTransientHttp(503))
        assertFalse(VkCallLiveness.isTransientHttp(200))
        assertFalse(VkCallLiveness.isTransientHttp(401))
        assertFalse(VkCallLiveness.isTransientHttp(403))
    }
}
