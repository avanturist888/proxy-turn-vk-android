package com.wdtt.client

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class VkCallHashGeneratorTest {
    private val link1 = "https://vk.com/call/join/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
    private val link2 = "https://vk.com/call/join/BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB"

    private suspend fun gen(
        count: Int,
        obtainToken: suspend () -> String?,
        startCall: suspend (String) -> String?,
        invalidated: MutableList<String> = mutableListOf(),
    ) = VkCallHashGenerator.generateHashes(count, obtainToken, startCall, { invalidated += it }, pause = {})

    @Test
    fun tokenFetchIoFailureIsResultFailure() = runBlocking {
        val result = gen(1, { throw IOException("unexpected end of stream") }, { link1 })
        assertTrue(result.isFailure)
    }

    @Test
    fun cancellationIsRethrown() = runBlocking {
        try {
            gen(1, { throw CancellationException("stop") }, { link1 })
            fail("ожидали CancellationException")
        } catch (_: CancellationException) {
        }
    }

    @Test
    fun authErrorInvalidatesTokenAndRetriesOnce() = runBlocking {
        val tokens = ArrayDeque(listOf("old", "new"))
        val used = mutableListOf<String>()
        val invalidated = mutableListOf<String>()
        val result = gen(1, { tokens.removeFirstOrNull() }, { token ->
            used += token
            if (token == "old") throw VkCallHashGenerator.CallsStartException(5) else link1
        }, invalidated)
        assertEquals(listOf("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"), result.getOrThrow())
        assertEquals(listOf("old"), invalidated)
        assertEquals(listOf("old", "new"), used)
    }

    @Test
    fun secondAuthErrorFailsWithoutLoop() = runBlocking {
        var calls = 0
        val result = gen(1, { "t${calls}" }, { calls++; throw VkCallHashGenerator.CallsStartException(5) })
        assertTrue(result.isFailure)
        assertEquals(2, calls)
        assertEquals("VK не создал звонок: VK код 5", result.exceptionOrNull()?.message)
    }

    @Test
    fun createdHashesSurviveLaterNetworkError() = runBlocking {
        var n = 0
        val result = gen(2, { "t" }, { if (n++ == 0) link2 else throw IOException("reset") })
        assertEquals(listOf("BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB"), result.getOrThrow())
    }
}
