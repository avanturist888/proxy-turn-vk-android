package com.wdtt.client

import android.content.Intent
import android.net.VpnService
import com.wireguard.android.backend.GoBackend

/** The sole Android VPN entry point, including system always-on starts. */
class AlwaysOnVpnService : GoBackend.VpnService() {
    companion object {
        private const val ACTION_WARMUP = "com.wdtt.client.WARMUP"
        fun warmupIntent(context: android.content.Context): Intent =
            Intent(context, AlwaysOnVpnService::class.java).setAction(ACTION_WARMUP)
    }
    private fun ensureProtectorStarted() {
        if (TransportSocketProtector.ownerIdentity() === this && TransportSocketProtector.name() != null) return
        // Занятое имя сокета не должно ронять always-on сервис: туннель
        // стартует без protector и честно сфейлит позже с читаемой ошибкой,
        // а при следующем старте сервиса сокет переустановится.
        try {
            TransportSocketProtector.start(this)
        } catch (e: Exception) {
            android.util.Log.e("AlwaysOnVpnService", "Protector start failed, continuing without it: ${e.message}")
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureProtectorStarted()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        ensureProtectorStarted()
        val systemStart = isSystemVpnStart(
            intent?.action == VpnService.SERVICE_INTERFACE,
            intent == null,
            android.os.Build.VERSION.SDK_INT >= 29 && isAlwaysOn,
        )
        if (systemStart) RecoveryIntentStore.setRequested(this, true)
        val requested = RecoveryIntentStore.requested(this)
        if (shouldResumeConnection(systemStart, intent == null, requested)) {
            TunnelControl.startAutomatic(applicationContext)
        }
        if (!requested) TunnelManager.releaseUnrequestedWarmService(applicationContext)
        return if (requested) START_STICKY else START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        TransportSocketProtector.stop(this)
    }
}
