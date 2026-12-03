package com.wdtt.client

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class VkApiJoinTest {
    private val hash = "Zq9xKp3LmN7rT2vW8yB4cD6eF1gH5jA0sU3iO7pQ2wE"

    @Test
    fun okEndpointAcceptsOnlyKnownHosts() {
        assertEquals("https://calls.okcdn.ru/fb.do", VkApiJoin.okEndpoint("https://calls.okcdn.ru/"))
        assertEquals("https://api.ok.ru/fb.do", VkApiJoin.okEndpoint("https://api.ok.ru"))
        // Чужой или пустой хост — запасной адрес, а не что прислали.
        assertEquals("https://calls.okcdn.ru/fb.do", VkApiJoin.okEndpoint("https://evil.example/"))
        assertEquals("https://calls.okcdn.ru/fb.do", VkApiJoin.okEndpoint("http://calls.okcdn.ru/"))
        assertEquals("https://calls.okcdn.ru/fb.do", VkApiJoin.okEndpoint(""))
        assertEquals("https://calls.okcdn.ru/fb.do", VkApiJoin.okEndpoint("https://okcdn.ru.evil.example/"))
    }

    @Test
    fun linkTagHidesInviteHash() {
        val tag = vkLinkTag(hash)
        assertTrue(tag, Regex("#[0-9a-f]{6}").matches(tag))
        // Та же ссылка в виде URL — та же метка; ни один кусок хеша не виден.
        assertEquals(tag, vkLinkTag("https://vk.com/call/join/$hash"))
        for (i in 0..hash.length - 4) assertFalse(tag.contains(hash.substring(i, i + 4)))
    }

    @Test
    fun apiErrorKeepsOnlyCode() {
        val token = "\$uumk4Qa9pmeRw72Bo4hzvloCFFknnv6UZ8XZW2YlEuHNu4t6Q9izt41pdbtJfP"
        val ok = JSONObject("""{"error_code":100,"error_msg":"PARAM session_data [{\"auth_token\":\"$token\"}]"}""")
        assertEquals(100, VkApiJoin.apiErrorCode(ok))
        val vk = JSONObject("""{"error":{"error_code":5,"error_msg":"User authorization failed: $token"}}""")
        assertEquals(5, VkApiJoin.apiErrorCode(vk))
        assertNull(VkApiJoin.apiErrorCode(JSONObject("""{"response":{}}""")))
    }

    @Test
    fun incompleteTurnServerIsDescribedWithoutValues() {
        val json = """{"username":"USER-SECRET","credential":"","urls":[]}"""
        val text = turnMissingText(json)
        assertEquals("нет: credential/urls", text)
        assertFalse(text.contains("USER-SECRET"))
        val noUser = turnMissingText("""{"credential":"PASS-SECRET","urls":["turn:x"]}""")
        assertFalse(noUser.contains("PASS-SECRET"))
        assertEquals("нет объекта", turnMissingText("not json $hash"))
    }

    @Test
    fun safeReasonDropsForeignExceptionText() {
        val foreign = IllegalStateException("https://vk.com/call/join/$hash error_msg: secret")
        assertEquals("IllegalStateException", vkSafeReason(foreign))
        assertEquals("join: OK код 9", vkSafeReason(VkStepException("join: OK код 9")))
    }

    @Test
    fun callsStartErrorCarriesOnlyCode() {
        try {
            VkCallHashGenerator.parseCallsStart("""{"error":{"error_code":15,"error_msg":"Access denied: $hash"}}""")
            fail("ожидали ошибку")
        } catch (e: VkCallHashGenerator.CallsStartException) {
            assertEquals(15, e.code)
            assertEquals("VK код 15", e.message)
        }
        assertEquals(
            "https://vk.com/call/join/abc",
            VkCallHashGenerator.parseCallsStart("""{"response":{"join_link":"https://vk.com/call/join/abc"}}""")
        )
    }

    @Test
    fun ipv4FromResolverBecomesInetAddress() {
        val addr = AppDnsResolver.ipv4ToInet(0x4D58_0808L) // 77.88.8.8
        assertEquals("77.88.8.8", addr.hostAddress)
        assertEquals("255.0.0.1", AppDnsResolver.ipv4ToInet(0xFF00_0001L).hostAddress)
    }

    @Test
    fun pingCommandLogHidesInviteHashAndPassword() {
        val secretPwd = "super-secret-pass"
        val cmd = listOf(
            "/data/lib/libclient.so",
            "-ping-only",
            "-peer", "192.0.2.1:56000",
            "-vk", "https://vk.com/call/join/$hash",
            "-password", secretPwd,
            "-go-dns", "77.88.8.8",
        )
        val logged = PingHelper.redactPingCommandForLog(cmd)
        assertTrue(logged.contains(vkLinkTag(hash)))
        assertTrue(logged.contains("-password ***"))
        assertFalse(logged.contains(hash))
        assertFalse(logged.contains(hash.take(8)))
        assertFalse(logged.contains(secretPwd))
    }

    @Test
    fun webViewEndedConfirmationMarksAndClearsLink() {
        val testLink = "endedWebViewCallHash123456"
        VkCallLiveness.noteJoined(testLink)
        assertFalse(VkCallLiveness.isConfirmedEnded(testLink))
        VkCallLiveness.noteEnded("https://vk.com/call/join/$testLink")
        assertTrue(VkCallLiveness.isConfirmedEnded(testLink))
        VkCallLiveness.noteJoined(testLink)
        assertFalse(VkCallLiveness.isConfirmedEnded(testLink))
    }
}
