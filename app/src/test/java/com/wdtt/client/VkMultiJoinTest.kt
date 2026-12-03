package com.wdtt.client

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class VkMultiJoinTest {
    private val a = "AAAAAAAAAAAAAAAAAAAA"
    private val b = "BBBBBBBBBBBBBBBBBBBB"

    @Test
    fun fastLinkIsKeptWhenSlowLinkExceedsBudget() = runBlocking {
        val started = System.nanoTime()
        val outcome = VkMultiJoin.collect<String>(
            hashes = listOf(a, b),
            budgetMs = 300,
            api = { hash -> if (hash == a) "credsA" else awaitCancellation() },
            perLink = { awaitCancellation() },
            interactive = null,
            isDead = { false },
        )
        val ms = (System.nanoTime() - started) / 1_000_000
        assertEquals(mapOf(a to "credsA"), outcome.creds)
        assertTrue("вернулись за $ms мс", ms < 2_000)
    }

    @Test
    fun userCancelAbortsWithoutTryingOtherLinks() = runBlocking {
        val calls = AtomicInteger()
        try {
            VkMultiJoin.collect<String>(
                hashes = listOf(a, b),
                budgetMs = Long.MAX_VALUE,
                api = null,
                perLink = { calls.incrementAndGet(); Result.failure<String>(VkAuthCancelledException()) },
                interactive = { fail("окно после отмены"); Result.failure(IllegalStateException()) },
                isDead = { false },
            )
            fail("ожидали VkAuthCancelledException")
        } catch (_: VkAuthCancelledException) {
        }
        assertEquals(1, calls.get())
    }

    @Test
    fun interactiveRetrySkipsConfirmedDeadFirstLink() = runBlocking {
        var target: String? = null
        val outcome = VkMultiJoin.collect<String>(
            hashes = listOf(a, b),
            budgetMs = Long.MAX_VALUE,
            api = null,
            perLink = { Result.failure<String>(VkStepException("нет")) },
            interactive = { hash -> target = hash; Result.success("creds") },
            isDead = { it == a },
        )
        assertEquals(b, target)
        assertEquals(mapOf(b to "creds"), outcome.creds)
    }

    @Test
    fun noCredsReturnsEmptyWithFirstError() = runBlocking {
        val outcome = VkMultiJoin.collect<String>(
            hashes = listOf(a),
            budgetMs = Long.MAX_VALUE,
            api = { null },
            perLink = { Result.failure<String>(VkStepException("первая")) },
            interactive = null,
            isDead = { false },
        )
        assertTrue(outcome.creds.isEmpty())
        assertEquals("первая", outcome.firstError?.message)
    }

    /** Отмена корутины рвёт соединение OkHttp сразу, а не по таймауту чтения. */
    @Test
    fun cancellingCoroutineCancelsInFlightHttpCall() = runBlocking {
        ServerSocket(0).use { server ->
            val accepted = CountDownLatch(1)
            var clientClosed = false
            val serverThread = Thread {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    accepted.countDown()
                    val input = socket.getInputStream()
                    try {
                        // Запрос читаем и не отвечаем; -1 — клиент закрыл соединение.
                        while (input.read() != -1) Unit
                        clientClosed = true
                    } catch (_: SocketTimeoutException) {
                    }
                }
            }.apply { start() }

            val client = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build()
            val request = Request.Builder().url("http://127.0.0.1:${server.localPort}/").build()
            val job = launch(Dispatchers.IO) { client.fetchText(request) }
            assertTrue(accepted.await(5, TimeUnit.SECONDS))
            withTimeout(2_000) { job.cancelAndJoin() }
            serverThread.join(5_000)
            assertFalse(serverThread.isAlive)
            assertTrue("соединение закрыто клиентом", clientClosed)
        }
    }
}
