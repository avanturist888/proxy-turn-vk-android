package com.wdtt.client

import org.junit.Assert.assertEquals
import org.junit.Test

class AccountWorkersTest {
    @Test
    fun defaultIsEightPerLink() {
        assertEquals(8, SettingsStore.VK_ACCOUNT_DEFAULT_WORKERS_PER_HASH)
        assertEquals(40, SettingsStore.accountWorkers(5, 8))
    }

    @Test
    fun perLinkIsClampedToOneToTen() {
        assertEquals(10, SettingsStore.clampAccountWorkersPerHash(15))
        assertEquals(8, SettingsStore.clampAccountWorkersPerHash(0))
        assertEquals(8, SettingsStore.clampAccountWorkersPerHash(-3))
        assertEquals(1, SettingsStore.clampAccountWorkersPerHash(1))
        assertEquals(10, SettingsStore.clampAccountWorkersPerHash(10))
    }

    @Test
    fun totalIsPerLinkTimesLinks() {
        assertEquals(60, SettingsStore.accountWorkers(6, 10))
        assertEquals(3, SettingsStore.accountWorkers(1, 3))
        // Больше 10 ссылок приложение не использует, меньше 1 — считаем одну.
        assertEquals(72, SettingsStore.accountWorkers(9, 8))
        assertEquals(80, SettingsStore.accountWorkers(11, 8))
        assertEquals(8, SettingsStore.accountWorkers(0, 8))
    }

    @Test
    fun maxWorkersDependsOnMode() {
        assertEquals(60, SettingsStore.maxWorkers(accountMode = true, hashCount = 6))
        assertEquals(10, SettingsStore.maxWorkers(accountMode = true, hashCount = 1))
        // Аноним: 27 на ссылку, но не больше потолка Go-клиента форка (108).
        assertEquals(108, SettingsStore.maxWorkers(accountMode = false, hashCount = 6))
        assertEquals(54, SettingsStore.maxWorkers(accountMode = false, hashCount = 2))
        assertEquals(1, SettingsStore.minWorkers(accountMode = true))
        assertEquals(9, SettingsStore.minWorkers(accountMode = false))
    }

    @Test
    fun tenLinksGiveUpToHundredStreams() {
        assertEquals(10, SettingsStore.MAX_VK_HASHES)
        assertEquals(100, SettingsStore.accountWorkers(10, 10))
        assertEquals(80, SettingsStore.accountWorkers(10, 8))
        // Больше 10 ссылок не берём.
        assertEquals(100, SettingsStore.accountWorkers(12, 10))
    }

    @Test
    fun accountModeKeepsSavedAnonymousPower() {
        // Аккаунт VK задаёт потоки на ссылку; анонимная «Мощность» не срезается.
        assertEquals(27, SettingsStore.configuredWorkers(27, accountMode = true, hashCount = 1))
        assertEquals(54, SettingsStore.configuredWorkers(54, accountMode = true, hashCount = 1))
        // Аноним: кратно 9 в пределах 9..27×ссылок.
        assertEquals(27, SettingsStore.configuredWorkers(54, accountMode = false, hashCount = 1))
        assertEquals(18, SettingsStore.configuredWorkers(20, accountMode = false, hashCount = 2))
        assertEquals(9, SettingsStore.configuredWorkers(1, accountMode = false, hashCount = 1))
    }
}
