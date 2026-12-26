package com.wdtt.client

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.ConnectException
import java.net.MalformedURLException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.Instant
import javax.net.ssl.SSLHandshakeException

class RemoteConfigSyncTest {
    private val now = Instant.parse("2030-01-01T00:00:00Z").toEpochMilli()

    private val answer = """{"status":"ok","seq":7,"issued_at":"2029-12-31T00:00:00Z","expires_at":"2030-02-01T00:00:00Z",""" +
        """"entries":[{"id":"main","name":"Основной","host":"main.example.org","ports":[3478,56000],"priority":1,"secret_ref":"shared"},""" +
        """{"id":"spare","host":"2001:db8::1","ports":[56000],"priority":2,"secret_ref":"shared"}],"vk_hashes":["call-1","https://vk.com/call/join/call-2"]}"""

    private val bundle = RemoteConfigSync.parseVerified(answer)

    private fun userProfile(id: String, peer: String, password: String) = ConnectionProfile(
        id = id, name = "Мой $id", peer = peer, vkHashes = "own-call", workersPerHash = 18, listenPort = 9001,
        password = password, trafficMb = 5.0, groupId = "g", useGlobalHashes = false,
    )

    private fun rejection(block: () -> Unit): String = assertThrows(RemoteConfigRejected::class.java) { block() }.code

    @Test
    fun parsesVerifiedConfig() {
        assertEquals(7L, bundle.seq)
        assertEquals(listOf("main", "spare"), bundle.entries.map { it.id })
        assertEquals(3478, bundle.entries[0].port)
        assertEquals(Instant.parse("2030-02-01T00:00:00Z").toEpochMilli(), bundle.expiresAtMs)
        // Строки журнала вокруг ответа не мешают.
        assertEquals(bundle, RemoteConfigSync.parseVerified("log line\n$answer\n"))
    }

    @Test
    fun rejectedConfigNeverBecomesBundle() {
        for (code in listOf("bad_signature", "unknown_key", "expired", "rollback", "state_corrupt")) {
            // Даже если вместе с отказом пришли входы.
            val output = answer.replace("\"status\":\"ok\"", "\"status\":\"error\",\"code\":\"$code\"")
            assertEquals(code, rejection { RemoteConfigSync.parseVerified(output) })
        }
        assertEquals("no_answer", rejection { RemoteConfigSync.parseVerified("") })
        assertEquals("no_answer", rejection { RemoteConfigSync.parseVerified("linker error") })
        assertEquals("malformed", rejection { RemoteConfigSync.parseVerified("""{"status":"ok","seq":1}""") })
        assertEquals("error", rejection { RemoteConfigSync.parseVerified("{}") })
    }

    @Test
    fun rollbackAndExpiryAreRejectedLocallyToo() {
        assertTrue(RemoteConfigSync.shouldApply(bundle, 6, now))
        assertFalse(RemoteConfigSync.shouldApply(bundle, 7, now))
        assertEquals("rollback", rejection { RemoteConfigSync.shouldApply(bundle, 8, now) })
        assertEquals("expired", rejection { RemoteConfigSync.shouldApply(bundle, 6, bundle.expiresAtMs) })
        assertEquals("malformed", rejection { RemoteConfigSync.shouldApply(bundle.copy(entries = emptyList()), 6, now) })
    }

    @Test
    fun newEntriesTakePasswordFromDevice() {
        val mine = userProfile("p1", "main.example.org:56000", "device-secret")
        val plan = RemoteConfigSync.plan(listOf(mine), bundle)

        assertEquals(2, plan.profiles.size)
        assertEquals(plan.order, plan.profiles.map { it.id })
        assertTrue(plan.withoutPassword.isEmpty())
        val (main, spare) = plan.profiles
        assertEquals("main.example.org:3478", main.peer)
        assertEquals("device-secret", main.password)
        assertEquals("[2001:db8::1]:56000", spare.peer)
        assertEquals("device-secret", spare.password) // тот же secret_ref
        assertEquals("call-1,call-2", main.vkHashes)
        assertFalse(main.useGlobalHashes)
        assertEquals(RemoteConfigSync.GROUP_ID, main.groupId)
        // Профиль пользователя не затронут.
        assertTrue(plan.profiles.none { it.id == mine.id })
    }

    @Test
    fun updateKeepsLocalPasswordAndUserSettings() {
        val id = RemoteConfigSync.profileId("main")
        val managed = userProfile(id, "old.example.org:1", "local-secret")
        val updated = RemoteConfigSync.plan(listOf(managed), bundle).profiles.single { it.id == id }

        assertEquals("main.example.org:3478", updated.peer)
        assertEquals("Основной", updated.name)
        assertEquals("local-secret", updated.password)
        assertEquals(managed.trafficMb, updated.trafficMb, 0.0)
        assertEquals(managed.workersPerHash, updated.workersPerHash)
        assertEquals(managed.listenPort, updated.listenPort)
        assertEquals(managed.groupId, updated.groupId)
    }

    @Test
    fun entryWithoutPasswordIsSkippedNotCreated() {
        val plan = RemoteConfigSync.plan(listOf(userProfile("p1", "other.example.org", "x")), bundle)
        assertTrue(plan.profiles.isEmpty())
        assertTrue(plan.order.isEmpty())
        assertEquals(listOf("Основной", "2001:db8::1"), plan.withoutPassword)
    }

    @Test
    fun emptyHashListKeepsExistingLinks() {
        val id = RemoteConfigSync.profileId("main")
        val managed = userProfile(id, "main.example.org:1", "s")
        val updated = RemoteConfigSync.plan(listOf(managed), bundle.copy(vkHashes = emptyList())).profiles.single { it.id == id }
        assertEquals("own-call", updated.vkHashes)
        assertFalse(updated.useGlobalHashes)
    }

    @Test
    fun repeatedPlanChangesNothing() {
        val mine = userProfile("p1", "main.example.org", "s")
        val first = RemoteConfigSync.plan(listOf(mine), bundle)
        val second = RemoteConfigSync.plan(listOf(mine) + first.profiles, bundle)
        assertTrue(second.profiles.isEmpty())
        assertEquals(first.order, second.order)
    }

    @Test
    fun profileIdIsSafeForStoredList() {
        assertTrue(Regex("remote-[0-9a-f]{16}").matches(RemoteConfigSync.profileId("a, b/ц")))
        assertFalse(RemoteConfigSync.profileId("a") == RemoteConfigSync.profileId("b"))
    }

    @Test
    fun publicKeyAndUrlValidation() {
        assertTrue(RemoteConfigSync.isValidPublicKey("ab".repeat(32)))
        assertTrue(RemoteConfigSync.isValidPublicKey(" " + "A".repeat(43) + "= "))
        for (bad in listOf("", "abc", "ab".repeat(31), "A".repeat(43), "не ключ")) {
            assertFalse(bad, RemoteConfigSync.isValidPublicKey(bad))
        }
        assertTrue(RemoteConfigSync.isValidUrl(" https://example.org/c.json"))
        assertFalse(RemoteConfigSync.isValidUrl("http://example.org/c.json"))
    }

    @Test
    fun refreshSchedule() {
        val hour = 3_600_000L
        val state = RemoteConfigState(url = "https://example.org", publicKey = "k", updatedAt = now - 5 * hour)
        fun due(s: RemoteConfigState = state, attempt: Long = 0L, hours: Int = 6, works: Boolean = true) =
            RemoteConfigSync.isDue(
                s, attempt, hours, if (works) RemoteConfigTrigger.SESSION else RemoteConfigTrigger.OUTAGE, now,
            )
        assertFalse(due())
        assertTrue(due(hours = 4))
        assertFalse(due(hours = 4, attempt = now - hour)) // недавняя неудача
        assertTrue(due(works = false)) // не работает ни один вход
        assertFalse(due(works = false, attempt = now - 60_000L))
        assertFalse(due(hours = SettingsStore.SUB_AUTO_REFRESH_NEVER, works = false))
        assertFalse(due(state.copy(url = "")))
        assertTrue(due(state.copy(updatedAt = now + hour)))
    }

    /** Моменты обновлений (в минутах), если [trigger] срабатывает каждые [everyMinutes]. */
    private fun syncTimes(trigger: RemoteConfigTrigger, hours: Int, everyMinutes: Int, totalMinutes: Int): List<Int> {
        var state = RemoteConfigState(url = "https://example.org", publicKey = "k", updatedAt = now)
        return (everyMinutes..totalMinutes step everyMinutes).filter { minute ->
            val at = now + minute * 60_000L
            RemoteConfigSync.isDue(state, 0L, hours, trigger, at).also { if (it) state = state.copy(updatedAt = at) }
        }
    }

    @Test
    fun longSessionRefreshesAtConfiguredInterval() {
        val day = 24 * 60
        assertEquals(listOf(360, 720, 1080, 1440), syncTimes(RemoteConfigTrigger.SESSION, 6, 1, day))
        assertEquals(listOf(720, 1440), syncTimes(RemoteConfigTrigger.SESSION, 12, 1, day))
        assertTrue(syncTimes(RemoteConfigTrigger.SESSION, SettingsStore.SUB_AUTO_REFRESH_NEVER, 1, day).isEmpty())
        // «При каждом открытии»: по ходу сессии не обновляем.
        assertTrue(syncTimes(RemoteConfigTrigger.SESSION, SettingsStore.SUB_AUTO_REFRESH_EVERY_OPEN, 1, day).isEmpty())
    }

    @Test
    fun everyOpenRefreshesOnOpenWithDebounce() {
        val everyOpen = SettingsStore.SUB_AUTO_REFRESH_EVERY_OPEN
        assertEquals(listOf(5, 10, 15), syncTimes(RemoteConfigTrigger.APP_OPENED, everyOpen, 5, 15))
        val state = RemoteConfigState(url = "https://example.org", publicKey = "k")
        fun due(attempt: Long, hours: Int = everyOpen) =
            RemoteConfigSync.isDue(state, attempt, hours, RemoteConfigTrigger.APP_OPENED, now)
        assertTrue(due(0L))
        assertFalse(due(now - 5_000L)) // вернулись из системного диалога
        assertTrue(due(now - 60_000L))
        // С интервалом в часах открытие приложения его не сокращает.
        assertFalse(due(now - 3_600_000L, hours = 6))
        assertFalse(due(0L, hours = SettingsStore.SUB_AUTO_REFRESH_NEVER))
    }

    // ═══ Причины отказа ═══

    @Test
    fun networkErrorTextNeverReachesUser() {
        val marker = "https://config.example.org/c.json?token=SYNTHETIC-MARKER"
        val codes = listOf(
            IOException(marker), UnknownHostException(marker), SocketTimeoutException(marker), ConnectException(marker),
            SSLHandshakeException(marker), MalformedURLException(marker), IllegalStateException(marker),
        ).map { error ->
            val rejected = RemoteConfigSync.rejection(error)
            assertFalse(rejected.message, rejected.message.orEmpty().contains("example.org"))
            assertFalse(rejected.message, rejected.message.orEmpty().contains("SYNTHETIC"))
            assertNull(rejected.cause) // иначе текст всплыл бы в трассировке
            rejected.code
        }
        assertEquals(listOf("io", "dns", "timeout", "connect", "tls", "bad_url", "internal"), codes)
        assertEquals("не удалось скачать: ответ сервера HTTP 503", RemoteConfigSync.httpRejection(503).message)
        // Незнакомый код от клиента тоже не показывается как есть.
        val unknown = assertThrows(RemoteConfigRejected::class.java) {
            RemoteConfigSync.parseVerified("""{"status":"error","code":"SYNTHETIC"}""")
        }
        assertEquals("конфиг не принят", unknown.message)
    }

    // ═══ Слияние с профилями, которые меняются во время загрузки ═══

    @get:Rule
    val folder = TemporaryFolder()

    private val managedId = RemoteConfigSync.profileId("main")
    private val spareId = RemoteConfigSync.profileId("spare")

    private fun withStore(test: suspend (DataStore<Preferences>) -> Unit) = runBlocking {
        val job = Job()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + job)) {
            folder.root.resolve("profiles.preferences_pb")
        }
        try {
            test(store)
        } finally {
            job.cancelAndJoin()
        }
    }

    private fun MutablePreferences.save(profile: ConnectionProfile) = ProfilesStore.putProfile(this, profile) { "enc:$it" }

    private suspend fun DataStore<Preferences>.merge(restore: Set<String> = emptySet()): RemoteConfigPlan {
        lateinit var plan: RemoteConfigPlan
        edit { prefs ->
            plan = ProfilesStore.mergeRemoteConfig(prefs, bundle, restore, { it.removePrefix("enc:") }, { "enc:$it" })
        }
        return plan
    }

    private fun Preferences.ids() = this[stringPreferencesKey("profiles_ids")].orEmpty().split(",").filter { it.isNotBlank() }
    private fun Preferences.text(field: String, id: String) = this[stringPreferencesKey("profile_${field}_$id")]
    private fun Preferences.traffic(id: String) = this[doublePreferencesKey("profile_traffic_$id")]

    @Test
    fun passwordChangedDuringDownloadSurvives() = withStore { store ->
        val managed = userProfile(managedId, "old.example.org:1", "old-secret")
        store.edit { it.save(managed) }
        // Конфиг ещё скачивается, а пользователь уже сменил пароль и число потоков.
        store.edit { it.save(managed.copy(password = "new-secret", workersPerHash = 27)) }
        val plan = store.merge()

        val prefs = store.data.first()
        assertEquals("enc:new-secret", prefs.text("pass_enc", managedId))
        assertEquals(27, prefs[intPreferencesKey("profile_workers_$managedId")])
        assertEquals("main.example.org:3478", prefs.text("peer", managedId))
        assertEquals("call-1,call-2", prefs.text("hashes", managedId))
        assertEquals(false, prefs[booleanPreferencesKey("profile_use_global_hashes_$managedId")])
        assertEquals("g", prefs.text("group_id", managedId))
        // В активное подключение уходит этот же пароль.
        assertEquals("new-secret", plan.profiles.single { it.id == managedId }.password)
    }

    @Test
    fun trafficCountedDuringMergesIsNotLost() = withStore { store ->
        store.edit { it.save(userProfile(managedId, "old.example.org:1", "s").copy(trafficMb = 0.0)) }
        coroutineScope {
            repeat(4) { launch(Dispatchers.IO) { repeat(25) { store.edit { ProfilesStore.addTraffic(it, managedId, 1.0) } } } }
            repeat(10) {
                launch(Dispatchers.IO) {
                    // Возвращаем старый адрес, чтобы слиянию каждый раз было что писать.
                    store.edit { it[stringPreferencesKey("profile_peer_$managedId")] = "old.example.org:1" }
                    store.merge()
                }
            }
        }
        val prefs = store.data.first()
        assertEquals(100.0, prefs.traffic(managedId)!!, 0.0)
        assertEquals("main.example.org:3478", prefs.text("peer", managedId))
    }

    @Test
    fun profileDeletedDuringDownloadStaysDeleted() = withStore { store ->
        val mine = userProfile("p1", "main.example.org", "s")
        store.edit { it.save(mine) }
        store.merge()
        assertEquals(listOf("p1", managedId, spareId), store.data.first().ids())

        val restore = ProfilesStore.deletedRemoteProfiles(store.data.first()) // нажали «обновить», удалённых нет
        store.edit { ProfilesStore.removeProfile(it, managedId) }
        val plan = store.merge(restore)

        var prefs = store.data.first()
        assertEquals(listOf("p1", spareId), prefs.ids())
        assertEquals(listOf("Основной"), plan.deleted)
        assertNull(prefs.text("name", managedId))
        assertNull(prefs.text("pass_enc", managedId))

        // Следующее нажатие возвращает удалённое, и пометка снимается.
        store.merge(ProfilesStore.deletedRemoteProfiles(prefs))
        prefs = store.data.first()
        assertTrue(managedId in prefs.ids())
        assertTrue(ProfilesStore.deletedRemoteProfiles(prefs).isEmpty())
    }

    @Test
    fun manualProfilesAreNotTouchedAndGroupIsCreatedOnce() = withStore { store ->
        store.edit { it.save(userProfile("p1", "main.example.org:56000", "s")) }
        val before = store.data.first().asMap().filterKeys { it.name.endsWith("_p1") }
        store.merge()
        store.merge()

        val prefs = store.data.first()
        assertEquals(before, prefs.asMap().filterKeys { it.name.endsWith("_p1") })
        assertEquals(RemoteConfigSync.GROUP_ID, prefs[stringPreferencesKey("groups_ids")])
        assertEquals(listOf("p1", managedId, spareId), prefs.ids())
    }

    @Test
    fun deletingManualProfileLeavesNoMark() = withStore { store ->
        store.edit { it.save(userProfile("p1", "main.example.org", "s")) }
        store.edit { ProfilesStore.removeProfile(it, "p1") }
        assertTrue(ProfilesStore.deletedRemoteProfiles(store.data.first()).isEmpty())
        assertTrue(store.data.first().ids().isEmpty())
    }

    @Test
    fun managedSyncKeepsSecretsPasswordAndListenPort() {
        val prefs = mutablePreferencesOf(
            stringPreferencesKey("current_profile_id") to managedId,
            stringPreferencesKey("current_profile_name") to "Старое имя",
            stringPreferencesKey("peer") to "old.example.org",
            stringPreferencesKey("vk_hashes") to "old-call",
            intPreferencesKey("workers_per_hash") to 24,
            intPreferencesKey("listen_port") to 9111,
            intPreferencesKey("server_dtls_port") to 56000,
            booleanPreferencesKey("manual_ports_enabled") to true,
        )
        var activePassword = "secret-from-secrets-dialog"
        val updated = userProfile(managedId, "main.example.org:3478", "old-profile-secret").copy(
            name = "Новое имя",
            vkHashes = "call-1,call-2",
            workersPerHash = 9,
            listenPort = 9000,
            useGlobalHashes = false,
        )

        assertTrue(
            SettingsStore.putManagedProfileIfActive(
                prefs = prefs,
                profile = updated,
                currentPassword = { activePassword },
                putPassword = { activePassword = it },
            ),
        )

        assertEquals("secret-from-secrets-dialog", activePassword)
        assertEquals(9111, prefs[intPreferencesKey("listen_port")])
        assertEquals(24, prefs[intPreferencesKey("workers_per_hash")])
        assertEquals("main.example.org", prefs[stringPreferencesKey("peer")])
        assertEquals(3478, prefs[intPreferencesKey("server_dtls_port")])
        assertEquals(true, prefs[booleanPreferencesKey("manual_ports_enabled")])
        assertEquals("call-1,call-2", prefs[stringPreferencesKey("vk_hashes")])
        assertEquals("Новое имя", prefs[stringPreferencesKey("current_profile_name")])
    }

    @Test
    fun managedSyncFillsEmptyActivePasswordFromProfile() {
        val prefs = mutablePreferencesOf(
            stringPreferencesKey("current_profile_id") to managedId,
            stringPreferencesKey("peer") to "old.example.org",
            intPreferencesKey("listen_port") to 9000,
        )
        var activePassword = ""
        val updated = userProfile(managedId, "main.example.org:56000", "profile-secret")

        assertTrue(
            SettingsStore.putManagedProfileIfActive(
                prefs = prefs,
                profile = updated,
                currentPassword = { activePassword },
                putPassword = { activePassword = it },
            ),
        )
        assertEquals("profile-secret", activePassword)
        assertEquals("main.example.org", prefs[stringPreferencesKey("peer")])
        assertEquals(false, prefs[booleanPreferencesKey("manual_ports_enabled")])
    }
}
