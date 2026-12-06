package com.wdtt.client

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class VkAccount(val id: Long, val name: String)

object VkAccountInfo {
    private const val API_VERSION = "5.199"

    private val client by lazy {
        OkHttpClient.Builder()
            .dns(AppDnsResolver.okHttpDns)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .followRedirects(false)
            .build()
    }

    suspend fun current(context: Context): VkAccount? = withContext(Dispatchers.IO) {
        if (!VkAuthWebViewManager.hasVkSessionCookie()) return@withContext null
        val token = VkCallLiveness.token(context.applicationContext) ?: return@withContext null
        try {
            parse(request(token))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun request(token: String): String {
        val url = HttpUrl.Builder()
            .scheme("https")
            .host("api.vk.ru")
            .addPathSegments("method/users.get")
            .addQueryParameter("v", API_VERSION)
            .build()
        val form = FormBody.Builder()
            .add("access_token", token)
            .build()
        return client.fetchText(Request.Builder().url(url).post(form).build()).body
    }

    internal fun parse(body: String): VkAccount? {
        val user = runCatching { JSONObject(body) }.getOrNull()
            ?.optJSONArray("response")
            ?.optJSONObject(0)
            ?: return null
        val id = user.optLong("id")
        if (id <= 0) return null
        val name = listOf(user.optString("first_name"), user.optString("last_name"))
            .filter { it.isNotBlank() }
            .joinToString(" ")
        return VkAccount(id, name)
    }
}
