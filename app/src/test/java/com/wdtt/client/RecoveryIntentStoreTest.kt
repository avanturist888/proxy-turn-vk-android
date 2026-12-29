package com.wdtt.client

import android.content.SharedPreferences
import org.junit.Assert.*
import org.junit.Test

class RecoveryIntentStoreTest {
    private val prefs = FakePreferences()

    @Test fun sameBootKeepsIntentAfterProcessDeath() {
        RecoveryIntentStore.save(prefs, requested = true, currentBootCount = 7)
        assertTrue(RecoveryIntentStore.load(prefs, currentBootCount = 7, tunnelActive = false))
        assertEquals(mapOf("requested" to true, "boot_count" to 7), prefs.values)
    }

    @Test fun rebootDropsIntentAndClearsIt() {
        RecoveryIntentStore.save(prefs, requested = true, currentBootCount = 7)
        assertFalse(RecoveryIntentStore.load(prefs, currentBootCount = 8, tunnelActive = false))
        assertEquals(mapOf("requested" to false), prefs.values)
    }

    @Test fun newRequestAfterRebootIsValidAgain() {
        RecoveryIntentStore.save(prefs, requested = true, currentBootCount = 7)
        // The system always-on start saves the intent before reading it.
        RecoveryIntentStore.save(prefs, requested = true, currentBootCount = 8)
        assertTrue(RecoveryIntentStore.load(prefs, currentBootCount = 8, tunnelActive = false))
    }

    @Test fun legacyIntentWithoutBootCountIsStaleWhenTunnelIsInactive() {
        prefs.values["requested"] = true
        assertFalse(RecoveryIntentStore.load(prefs, currentBootCount = 7, tunnelActive = false))
        assertEquals(mapOf("requested" to false), prefs.values)
    }

    @Test fun legacyIntentWithoutBootCountIsKeptForLiveTunnel() {
        prefs.values["requested"] = true
        assertTrue(RecoveryIntentStore.load(prefs, currentBootCount = 7, tunnelActive = true))
    }

    @Test fun explicitStopIsNeverValid() {
        RecoveryIntentStore.save(prefs, requested = true, currentBootCount = 7)
        RecoveryIntentStore.save(prefs, requested = false, currentBootCount = 7)
        assertFalse(RecoveryIntentStore.load(prefs, currentBootCount = 7, tunnelActive = false))
        assertFalse(isRecoveryIntentValid(false, 7, 7, tunnelActive = true))
        assertFalse(isRecoveryIntentValid(false, -1, -1, tunnelActive = true))
    }

    @Test fun unavailableBootCountKeepsSavedIntent() {
        RecoveryIntentStore.save(prefs, requested = true, currentBootCount = -1)
        assertEquals(mapOf("requested" to true), prefs.values)
        assertTrue(RecoveryIntentStore.load(prefs, currentBootCount = -1, tunnelActive = false))
        assertTrue(isRecoveryIntentValid(true, 7, -1, tunnelActive = false))
    }

    @Test fun transientUnavailableBootCountPreservesExistingBootCount() {
        RecoveryIntentStore.save(prefs, requested = true, currentBootCount = 7)
        RecoveryIntentStore.save(prefs, requested = true, currentBootCount = -1)
        assertEquals(mapOf("requested" to true, "boot_count" to 7), prefs.values)
        assertTrue(RecoveryIntentStore.load(prefs, currentBootCount = 7, tunnelActive = false))
    }

    private class FakePreferences : SharedPreferences, SharedPreferences.Editor {
        val values = mutableMapOf<String, Any?>()

        override fun getBoolean(key: String, defValue: Boolean) = values[key] as Boolean? ?: defValue
        override fun getInt(key: String, defValue: Int) = values[key] as Int? ?: defValue
        override fun edit(): SharedPreferences.Editor = this
        override fun putBoolean(key: String, value: Boolean) = apply { values[key] = value }
        override fun putInt(key: String, value: Int) = apply { values[key] = value }
        override fun remove(key: String) = apply { values.remove(key) }
        override fun commit() = true

        override fun apply() = Unit
        override fun getAll() = values
        override fun contains(key: String) = key in values
        override fun getString(key: String, defValue: String?) = error("unused")
        override fun getStringSet(key: String, defValues: MutableSet<String>?) = error("unused")
        override fun getLong(key: String, defValue: Long) = error("unused")
        override fun getFloat(key: String, defValue: Float) = error("unused")
        override fun putString(key: String, value: String?) = error("unused")
        override fun putStringSet(key: String, values: MutableSet<String>?) = error("unused")
        override fun putLong(key: String, value: Long) = error("unused")
        override fun putFloat(key: String, value: Float) = error("unused")
        override fun clear() = error("unused")
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
    }
}
