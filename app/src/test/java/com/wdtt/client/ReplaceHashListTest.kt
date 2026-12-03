package com.wdtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReplaceHashListTest {
    private val a = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
    private val b = "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB"
    private val c = "CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC"
    private val n1 = "NEW1NEW1NEW1NEW1NEW1NEW1NEW1NEW1NEW1NEW1NEW"
    private val n2 = "NEW2NEW2NEW2NEW2NEW2NEW2NEW2NEW2NEW2NEW2NEW"

    @Test
    fun deadAreReplacedInPlace() {
        assertEquals("$n1,$b,$n2", SettingsStore.replaceHashList("$a,$b,$c", listOf(a, c), listOf(n1, n2)))
    }

    @Test
    fun missingFreshRemovesDead() {
        assertEquals("$n1,$b", SettingsStore.replaceHashList("$a,$b,$c", listOf(a, c), listOf(n1)))
        assertEquals(b, SettingsStore.replaceHashList("$a,$b", listOf(a), emptyList()))
    }

    @Test
    fun untouchedWhenNoDeadPresent() {
        assertEquals("$a, $b", SettingsStore.replaceHashList("$a, $b", listOf(c), listOf(n1)))
    }

    @Test
    fun fullLinksAreMatched() {
        val link = "https://vk.com/call/join/$a"
        assertEquals("$n1,$b", SettingsStore.replaceHashList("$link,$b", listOf(a), listOf(n1)))
    }

    private fun profile(id: String, hashes: String, useGlobal: Boolean) = ConnectionProfile(
        id = id, name = id, peer = "1.2.3.4:56000", vkHashes = hashes,
        workersPerHash = 27, listenPort = 9000, password = "", useGlobalHashes = useGlobal,
    )

    @Test
    fun customHashProfileKeepsReplacementAfterReapply() {
        val p = profile("p1", "$a,$b", useGlobal = false)
        val plan = SettingsStore.planHashReplacement("p1", "p1", p, global = c, working = "$a,$b", dead = listOf(a), fresh = listOf(n1))
        assertEquals("$n1,$b", plan.profileHashes)
        assertNull(plan.globalHashes) // общие хеши чужих профилей не трогаем
        assertEquals("$n1,$b", plan.workingHashes)
        // Повторное применение профиля берёт новые ссылки, а не мёртвые.
        val reapplied = SettingsStore.effectiveProfileHashes(p.copy(vkHashes = plan.profileHashes!!), global = c)
        assertEquals("$n1,$b", reapplied)
    }

    @Test
    fun globalHashProfileWritesGlobalHashes() {
        val p = profile("p1", "", useGlobal = true)
        val plan = SettingsStore.planHashReplacement("p1", "p1", p, global = "$a,$b", working = "$a,$b", dead = listOf(a), fresh = listOf(n1))
        assertNull(plan.profileHashes)
        assertEquals("$n1,$b", plan.globalHashes)
        assertEquals("$n1,$b", plan.workingHashes)
    }

    @Test
    fun profileSwitchedDuringGenerationKeepsNewProfileUntouched() {
        val p = profile("p1", "$a,$b", useGlobal = false)
        // Пока создавались звонки, восстановление переключило на профиль p2.
        val plan = SettingsStore.planHashReplacement("p1", "p2", p, global = "", working = c, dead = listOf(a), fresh = listOf(n1))
        assertEquals("$n1,$b", plan.profileHashes) // источник прежнего профиля — да
        assertNull(plan.workingHashes) // рабочий список нового профиля — нет (и без перезапуска)
    }

    @Test
    fun deletedProfileOrAlreadyReplacedListWritesNothing() {
        assertEquals(
            HashReplacement(),
            SettingsStore.planHashReplacement("p1", "p1", null, global = "$a", working = "$a", dead = listOf(a), fresh = listOf(n1)),
        )
        val p = profile("p1", "$b,$c", useGlobal = false)
        assertEquals(
            HashReplacement(),
            SettingsStore.planHashReplacement("p1", "p1", p, global = "", working = "$b,$c", dead = listOf(a), fresh = listOf(n1)),
        )
    }

    @Test
    fun noProfileReplacesWorkingListOnlyWhileStillWithoutProfile() {
        val plan = SettingsStore.planHashReplacement("", "", null, global = "", working = "$a,$b", dead = listOf(a), fresh = listOf(n1))
        assertEquals("$n1,$b", plan.workingHashes)
        assertNull(plan.globalHashes)
        assertEquals(
            HashReplacement(),
            SettingsStore.planHashReplacement("", "p2", null, global = "", working = "$a,$b", dead = listOf(a), fresh = listOf(n1)),
        )
    }
}
