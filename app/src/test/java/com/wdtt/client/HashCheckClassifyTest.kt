package com.wdtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class HashCheckClassifyTest {
    private val hash = "HASHCHECKHASHCHECKHASHCHECKHASHCHECK0000001"

    private fun status(err: Throwable, ended: Boolean = false, session: Boolean = true) =
        HashCheckHelper.accountFailureResult(hash, err, confirmedEnded = ended, hasSession = session).status

    @Test
    fun onlyConfirmedEndIsDead() {
        assertEquals("dead", status(VkCallEndedException("Звонок завершён")))
        assertEquals("dead", status(VkStepException("Тихий вход: timeout"), ended = true))
        // Таймаут, сеть, 5xx — ссылка, возможно, живая.
        assertEquals("error", status(VkStepException("Тихий вход: timeout")))
        assertEquals("error", status(java.io.IOException("HTTP 502")))
        // Нет сессии VK — нужен вход, а не «закрыт».
        assertEquals("auth", status(VkStepException("Нужен вход в аккаунт VK"), session = false))
    }

    @Test
    fun messageHasNoForeignText() {
        val r = HashCheckHelper.accountFailureResult(
            hash, IllegalStateException("https://vk.com/call/join/$hash"), confirmedEnded = false, hasSession = true
        )
        assertFalse(r.message.contains(hash))
    }
}
