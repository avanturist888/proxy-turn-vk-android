package com.wdtt.client

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileConnectionSyncTest {
    private fun ports(
        peer: String,
        manual: Boolean = false,
        dtls: Int = 56000,
        wg: Int = 56001,
        listen: Int = 9000,
        extra: Boolean = false,
    ) = resolveProfileConnectionPorts(peer, listen, manual, dtls, wg, extra)

    // ═══ resolveProfileConnectionPorts ═══

    @Test
    fun explicitCustomPortEnablesManualPorts() {
        val expected = ProfileConnectionPorts("example.org", true, 3478)
        assertEquals(expected, ports("example.org:3478"))
        assertEquals(expected, ports(" example.org:3478 ", manual = true, dtls = 4000))
    }

    @Test
    fun explicitDefaultPortReplacesPreviousCustomPort() {
        assertEquals(
            ProfileConnectionPorts("example.org", false, 56000),
            ports("example.org:56000", manual = true, dtls = 3478),
        )
    }

    @Test
    fun explicitDefaultPortKeepsManualPortsForOtherCustomPorts() {
        val expected = ProfileConnectionPorts("example.org", true, 56000)
        assertEquals(expected, ports("example.org:56000", wg = 51820))
        assertEquals(expected, ports("example.org:56000", listen = 9001))
    }

    @Test
    fun customRawOrDirectPortKeepsManualPortsButDoesNotEnableThem() {
        assertTrue(ports("example.org:56000", manual = true, extra = true).manualPortsEnabled)
        assertFalse(ports("example.org:56000", manual = false, extra = true).manualPortsEnabled)
    }

    @Test
    fun missingPortKeepsSavedPortSettings() {
        assertEquals(
            ProfileConnectionPorts("example.org", false, 3478),
            ports("example.org", manual = false, dtls = 3478),
        )
        assertEquals(
            ProfileConnectionPorts("example.org", true, 3478),
            ports("example.org", manual = true, dtls = 3478),
        )
        assertEquals("", ports("").peer)
    }

    @Test
    fun customListenPortEnablesManualPortsWithoutRevivingInactiveServerPort() {
        assertEquals(
            ProfileConnectionPorts("example.org", true, 56000),
            ports("example.org", manual = false, dtls = 3478, listen = 9001),
        )
        assertEquals(
            ProfileConnectionPorts("example.org", true, 3478),
            ports("example.org", manual = true, dtls = 3478, listen = 9001),
        )
    }

    @Test
    fun invalidPortFallsBackToSavedPortSettings() {
        for (port in listOf("0", "65536", "99999999999", "abc", "-1", "+80", "")) {
            assertEquals(
                ProfileConnectionPorts("example.org", false, 56000),
                ports("example.org:$port"),
            )
            assertEquals(
                ProfileConnectionPorts("example.org", true, 3478),
                ports("example.org:$port", manual = true, dtls = 3478),
            )
        }
    }

    @Test
    fun ipv6PortIsNotConfusedWithAddress() {
        assertEquals(ProfileConnectionPorts("2001:db8::1", true, 3478), ports("[2001:db8::1]:3478"))
        assertEquals(ProfileConnectionPorts("2001:db8::1", false, 56000), ports("[2001:db8::1]"))
        assertEquals(ProfileConnectionPorts("2001:db8::1", false, 56000), ports("2001:db8::1"))
    }

    @Test
    fun ipv6SurvivesHostAndPortRoundTrip() {
        val host = PeerAddress.host("[2001:db8::1]:3478")
        assertEquals("2001:db8::1", host)
        assertEquals("[2001:db8::1]:3478", PeerAddress.ensurePort(host, 3478))
        assertEquals("[2001:db8::1]:3478", PeerAddress.httpEndpoint("[2001:db8::1]", 3478))
    }

    // ═══ PeerAddress ═══

    @Test
    fun invalidPortIsDroppedInsteadOfBecomingPartOfAddress() {
        for (peer in listOf("example.org:abc", "example.org:-1", "example.org:", "example.org:0", "example.org:65536")) {
            assertEquals(peer, "example.org", PeerAddress.host(peer))
            assertNull(peer, PeerAddress.port(peer))
            assertFalse(peer, PeerAddress.hasExplicitPort(peer))
            assertEquals(peer, "example.org:56000", PeerAddress.ensurePort(peer, 56000))
            assertEquals(peer, "example.org:56002", PeerAddress.withPort(peer, 56002))
            assertEquals(peer, "example.org:56000", PeerAddress.httpEndpoint(peer, 56000))
        }
    }

    @Test
    fun ipv6WithoutValidPortUsesDefaultPort() {
        for (peer in listOf("[2001:db8::1]:abc", "[2001:db8::1]:0", "[2001:db8::1]:", "[2001:db8::1]", "2001:db8::1")) {
            assertEquals(peer, "2001:db8::1", PeerAddress.host(peer))
            assertNull(peer, PeerAddress.port(peer))
            assertFalse(peer, PeerAddress.hasExplicitPort(peer))
            assertEquals(peer, "[2001:db8::1]:56000", PeerAddress.ensurePort(peer, 56000))
        }
    }

    @Test
    fun validExplicitPortWinsOverDefault() {
        assertEquals("[2001:db8::1]:3478", PeerAddress.ensurePort("[2001:db8::1]:3478", 56000))
        assertEquals(3478, PeerAddress.port("[2001:db8::1]:3478"))
        assertEquals("example.org:1", PeerAddress.ensurePort(" example.org:1 ", 56000))
        assertEquals("example.org:65535", PeerAddress.ensurePort("example.org:65535", 56000))
        assertEquals("", PeerAddress.ensurePort(" ", 56000))
    }

    // ═══ Запись профиля в активное подключение ═══

    private val peer = stringPreferencesKey("peer")
    private val hashes = stringPreferencesKey("vk_hashes")
    private val workers = intPreferencesKey("workers_per_hash")
    private val listenPort = intPreferencesKey("listen_port")
    private val dtlsPort = intPreferencesKey("server_dtls_port")
    private val rawPort = intPreferencesKey("server_raw_port")
    private val manualPorts = booleanPreferencesKey("manual_ports_enabled")
    private val profileId = stringPreferencesKey("current_profile_id")
    private val profileName = stringPreferencesKey("current_profile_name")

    private val edited = ConnectionProfile(
        id = "p1", name = "Новое имя", peer = "new.example.org:3478", vkHashes = "hash-b,hash-c",
        workersPerHash = 27, listenPort = 9001, password = "new-secret", useGlobalHashes = false,
    )

    private fun activeConnection(id: String?): MutablePreferences = mutablePreferencesOf(
        peer to "old.example.org:56000",
        hashes to "hash-a",
        workers to 9,
        listenPort to 9000,
    ).apply {
        if (id != null) {
            this[profileId] = id
            this[profileName] = "Старое имя"
        }
    }

    @Test
    fun editedActiveProfileUpdatesWholeConnection() {
        val prefs = activeConnection("p1")
        var password: String? = null

        assertTrue(SettingsStore.putProfileIfActive(prefs, edited) { password = it })

        assertEquals("new.example.org", prefs[peer])
        assertEquals("hash-b,hash-c", prefs[hashes])
        assertEquals(27, prefs[workers])
        assertEquals(9001, prefs[listenPort])
        assertEquals(3478, prefs[dtlsPort])
        assertEquals(true, prefs[manualPorts])
        assertEquals("p1", prefs[profileId])
        assertEquals("Новое имя", prefs[profileName])
        assertEquals("new-secret", password)
    }

    @Test
    fun remoteUpdateOfActiveProfileKeepsUserWorkers() {
        val prefs = activeConnection("p1")
        assertTrue(SettingsStore.putProfileIfActive(prefs, edited, preserveUserWorkers = true) {})
        assertEquals("new.example.org", prefs[peer])
        assertEquals("hash-b,hash-c", prefs[hashes])
        assertEquals(9, prefs[workers])
    }

    @Test
    fun editedInactiveProfileLeavesConnectionUntouched() {
        for (activeId in listOf("p2", "", null)) {
            val prefs = activeConnection(activeId)
            val before = prefs.toPreferences()

            assertFalse(SettingsStore.putProfileIfActive(prefs, edited) { error("пароль не должен меняться") })

            assertEquals(before, prefs)
        }
    }

    @Test
    fun blankProfileIdNeverMatchesEmptySelection() {
        val prefs = activeConnection("")
        assertFalse(SettingsStore.putProfileIfActive(prefs, edited.copy(id = "")) { error("не активен") })
        assertEquals("old.example.org:56000", prefs[peer])
    }

    // ═══ Переключение профиля ═══

    @Test
    fun switchingProfilesDoesNotLeakPreviousServerPort() {
        val prefs = activeConnection(null)

        SettingsStore.putProfile(prefs, edited, preserveUserWorkers = false) {}
        assertEquals(3478, prefs[dtlsPort])

        val next = edited.copy(id = "p2", peer = "other.example.org:56000", listenPort = 9000)
        SettingsStore.putProfile(prefs, next, preserveUserWorkers = false) {}
        assertEquals("other.example.org", prefs[peer])
        assertEquals(56000, prefs[dtlsPort])
        assertEquals(false, prefs[manualPorts])
        assertEquals("p2", prefs[profileId])
    }

    @Test
    fun switchingProfilesKeepsCustomRawPortActive() {
        val prefs = activeConnection("p1")
        prefs[manualPorts] = true
        prefs[rawPort] = 57003

        SettingsStore.putProfile(prefs, edited.copy(peer = "a.example.org:56000", listenPort = 9000), false) {}

        assertEquals(true, prefs[manualPorts])
        assertEquals(57003, prefs[rawPort])
    }

    // ═══ Порты из «Секретов» после выбора профиля ═══

    /** Адрес, который START_SAVED соберёт из сохранённых настроек (обычный режим с DTLS). */
    private fun savedStartAddress(prefs: MutablePreferences): String = PeerAddress.ensurePort(
        prefs[peer] ?: "",
        if (prefs[manualPorts] == true) prefs[dtlsPort] ?: 56000 else 56000,
    )

    @Test
    fun portSavedAfterProfileSelectionIsNotRolledBack() {
        val prefs = activeConnection(null)
        SettingsStore.putProfile(prefs, edited.copy(peer = "example.org:3478"), preserveUserWorkers = false) {}
        assertEquals("example.org", prefs[peer])
        assertEquals("example.org:3478", savedStartAddress(prefs))

        prefs[dtlsPort] = 56000
        assertEquals("example.org:56000", savedStartAddress(prefs))

        SettingsStore.normalizeEmbeddedPeerPort(prefs)
        assertEquals(56000, prefs[dtlsPort])
        assertEquals("example.org:56000", savedStartAddress(prefs))
    }

    @Test
    fun legacyEmbeddedPortMovesToPortSettingsOnce() {
        val prefs = mutablePreferencesOf(peer to "example.org:3478")

        SettingsStore.normalizeEmbeddedPeerPort(prefs)
        assertEquals("example.org", prefs[peer])
        assertEquals(3478, prefs[dtlsPort])
        assertEquals(true, prefs[manualPorts])

        prefs[dtlsPort] = 4000
        SettingsStore.normalizeEmbeddedPeerPort(prefs)
        assertEquals(4000, prefs[dtlsPort])
    }

    @Test
    fun legacyEmbeddedDefaultPortWithCustomListenPortEnablesManualPorts() {
        val prefs = mutablePreferencesOf(
            peer to "example.org:56000",
            listenPort to 9001,
            manualPorts to false,
        )

        SettingsStore.normalizeEmbeddedPeerPort(prefs)
        assertEquals("example.org", prefs[peer])
        assertEquals(56000, prefs[dtlsPort])
        assertEquals(true, prefs[manualPorts])
    }

    @Test
    fun normalizationIgnoresMissingPeer() {
        val prefs = mutablePreferencesOf(dtlsPort to 3478)
        val before = prefs.toPreferences()
        SettingsStore.normalizeEmbeddedPeerPort(prefs)
        assertEquals(before, prefs)
    }

    // ═══ Профиль, выбранный вручную при активном туннеле ═══

    @Test
    fun manualProfileIsAppliedBeforeStart() = runBlocking {
        val applied = mutableListOf<String>()
        assertTrue(applyRequestedProfile("p2", automatic = false) { applied += it; true })
        assertEquals(listOf("p2"), applied)
    }

    @Test
    fun missingManualProfileStopsStart() = runBlocking {
        assertFalse(applyRequestedProfile("deleted", automatic = false) { false })
    }

    @Test
    fun startWithoutManualProfileKeepsSavedSettings() = runBlocking {
        for ((id, automatic) in listOf(null to false, "" to false, "p2" to true)) {
            assertTrue(applyRequestedProfile(id, automatic) { error("профиль не должен применяться") })
        }
    }
}
