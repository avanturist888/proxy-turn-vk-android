package com.wdtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TeamsWorkersTest {
    @Test
    fun teamsWorkersClampsAndRoundsToMultipleOfNine() {
        assertEquals(9, SettingsStore.teamsWorkers(0))
        assertEquals(9, SettingsStore.teamsWorkers(1))
        assertEquals(9, SettingsStore.teamsWorkers(9))
        assertEquals(9, SettingsStore.teamsWorkers(17))
        assertEquals(18, SettingsStore.teamsWorkers(18))
        assertEquals(27, SettingsStore.teamsWorkers(27))
        assertEquals(36, SettingsStore.teamsWorkers(36))
        assertEquals(45, SettingsStore.teamsWorkers(45))
        assertEquals(54, SettingsStore.teamsWorkers(54))
        assertEquals(54, SettingsStore.teamsWorkers(108))
    }

    @Test
    fun teamsPowerAbove27IsNotClampedByHashCount() {
        // Регрессия 34728b6: в режиме VK Teams при 0/1 хеше предел 54, не 27.
        assertEquals(54, SettingsStore.maxWorkers(accountMode = false, hashCount = 1, teams = true))
        assertEquals(36, SettingsStore.configuredWorkers(36, accountMode = false, hashCount = 1, teams = true))
        assertEquals(54, SettingsStore.configuredWorkers(54, accountMode = false, hashCount = 1, teams = true))
        assertEquals(54, SettingsStore.configuredWorkers(108, accountMode = false, hashCount = 1, teams = true))
    }

    @Test
    fun obfsModeNormalizationAndDisplay() {
        assertEquals("unified", SettingsStore.normalizeObfsMode("unified"))
        assertEquals("unified", SettingsStore.normalizeObfsMode("UNIFIED"))
        assertEquals("video", SettingsStore.normalizeObfsMode("video"))
        assertEquals("audio", SettingsStore.normalizeObfsMode("audio"))
        assertEquals("audio", SettingsStore.normalizeObfsMode("unknown"))
        assertEquals("Голос + видео (OPUS + H.264)", SettingsStore.obfsModeDisplay("unified"))
        assertEquals("Видеозвонок (H.264)", SettingsStore.obfsModeDisplay("video"))
        assertEquals("Аудиозвонок (OPUS)", SettingsStore.obfsModeDisplay("audio"))
    }

    @Test
    fun vkAccountInfoParseHandlesValidAndInvalidPayloads() {
        val parsed = VkAccountInfo.parse("""{"response":[{"id":12345,"first_name":"Ivan","last_name":"Petrov"}]}""")
        assertEquals(VkAccount(12345L, "Ivan Petrov"), parsed)

        val firstOnly = VkAccountInfo.parse("""{"response":[{"id":42,"first_name":"Alice","last_name":""}]}""")
        assertEquals(VkAccount(42L, "Alice"), firstOnly)

        assertNull(VkAccountInfo.parse("""{"error":{"error_code":5}}"""))
        assertNull(VkAccountInfo.parse("""{"response":[{"id":0,"first_name":"Bad"}]}"""))
        assertNull(VkAccountInfo.parse("not json"))
    }

    @Test
    fun pingTimeoutAccountsForColdTeamsEntry() {
        assertEquals(140_000L, PingHelper.pingTimeoutMs(teams = true))
        assertEquals(20_000L, PingHelper.pingTimeoutMs(teams = false))
    }
}
