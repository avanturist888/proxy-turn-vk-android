package com.wdtt.client

import android.content.Context

/** Включает режим «Вход через аккаунт VK» и, если сессии ещё нет, открывает вход. */
object VkAccountSetup {
    suspend fun enableAndLogin(context: Context): Result<Unit> {
        val store = SettingsStore(context.applicationContext)
        store.saveVkTeamsCreds(false)
        store.saveVkAuthMode("account")
        if (VkAuthWebViewManager.hasVkSessionCookie()) return Result.success(Unit)
        return VkAuthWebViewManager.loginOnly(context)
    }
}
