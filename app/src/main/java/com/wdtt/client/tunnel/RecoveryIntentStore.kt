package com.wdtt.client

import android.content.Context
import android.content.SharedPreferences
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal const val UNKNOWN_BOOT_COUNT = -1

/**
 * A sticky service restart only happens within one OS boot, so an intent saved in another boot is
 * stale. An intent without a boot count (saved by an older version) counts only for a live tunnel.
 */
internal fun isRecoveryIntentValid(
    requested: Boolean,
    savedBootCount: Int,
    currentBootCount: Int,
    tunnelActive: Boolean,
): Boolean = when {
    !requested -> false
    currentBootCount < 0 -> true // The device does not report boots: keep the saved intent.
    savedBootCount < 0 -> tunnelActive
    else -> savedBootCount == currentBootCount
}

/** Survives process death but not a reboot; an explicit Stop prevents an accidental sticky start. */
object RecoveryIntentStore {
    private const val KEY_REQUESTED = "requested"
    private const val KEY_BOOT_COUNT = "boot_count"

    @Volatile private var cachedBootCount = UNKNOWN_BOOT_COUNT
    private val requestedState = MutableStateFlow(false)
    private val observable = requestedState.asStateFlow()

    @Synchronized fun requested(context: Context): Boolean {
        val tunnelActive = TunnelManager.running.value || TunnelManager.isConnecting.value ||
            TunnelManager.isReconnecting.value
        return load(prefs(context), bootCount(context), tunnelActive).also { requestedState.value = it }
    }

    fun observe(context: Context): StateFlow<Boolean> {
        requested(context)
        return observable
    }

    @Synchronized fun setRequested(context: Context, requested: Boolean) {
        save(prefs(context), requested, bootCount(context))
        requestedState.value = requested
    }

    /** Reads the intent and clears it from [prefs] when it is stale. */
    internal fun load(prefs: SharedPreferences, currentBootCount: Int, tunnelActive: Boolean): Boolean {
        val saved = prefs.getBoolean(KEY_REQUESTED, false)
        val valid = isRecoveryIntentValid(
            saved, prefs.getInt(KEY_BOOT_COUNT, UNKNOWN_BOOT_COUNT), currentBootCount, tunnelActive,
        )
        if (saved && !valid) save(prefs, false, currentBootCount)
        return valid
    }

    internal fun save(prefs: SharedPreferences, requested: Boolean, currentBootCount: Int) {
        val editor = prefs.edit().putBoolean(KEY_REQUESTED, requested)
        if (!requested) {
            editor.remove(KEY_BOOT_COUNT)
        } else if (currentBootCount >= 0) {
            editor.putInt(KEY_BOOT_COUNT, currentBootCount)
        }
        editor.commit()
    }

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences("recovery", Context.MODE_PRIVATE)

    private fun bootCount(context: Context): Int {
        val cached = cachedBootCount
        if (cached >= 0) return cached
        val value = try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, UNKNOWN_BOOT_COUNT)
        } catch (_: SecurityException) {
            UNKNOWN_BOOT_COUNT
        }
        if (value >= 0) cachedBootCount = value
        return value
    }
}
