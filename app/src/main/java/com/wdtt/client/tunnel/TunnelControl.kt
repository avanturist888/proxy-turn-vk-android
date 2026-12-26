package com.wdtt.client

import android.content.Context
import android.content.Intent
import android.os.Build

object TunnelControl {

    /** Туннель работает, подключается или восстанавливается: новые настройки требуют переподключения. */
    fun isActive(context: Context): Boolean =
        RecoveryIntentStore.requested(context) || TunnelManager.running.value ||
            TunnelManager.isConnecting.value || TunnelManager.isReconnecting.value

    fun startAutomatic(context: Context) {
        val intent = Intent(context.applicationContext, TunnelService::class.java).apply { action = "START_AUTOMATIC" }
        if (Build.VERSION.SDK_INT >= 26) context.applicationContext.startForegroundService(intent)
        else context.applicationContext.startService(intent)
    }

    fun stop(context: Context) {
        val stopIntent = Intent(context, TunnelService::class.java).apply { action = "STOP" }
        context.startService(stopIntent)
    }

    /** [profileId] — профиль, который служба применит сама, уже остановив автовосстановление. */
    fun startFromSavedSettings(context: Context, profileId: String? = null) {
        val appContext = context.applicationContext
        val startIntent = Intent(appContext, TunnelService::class.java).apply {
            action = "START_SAVED"
            if (!profileId.isNullOrBlank()) putExtra("profile_id", profileId)
        }
        if (Build.VERSION.SDK_INT >= 26) {
            appContext.startForegroundService(startIntent)
        } else {
            appContext.startService(startIntent)
        }
    }
}
