package com.wdtt.client

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Вход в звонок VK через API, без WebView: три запроса вместо загрузки
 * страницы звонка (5–15 с на ссылку).
 *  1. api.vk.ru messages.getCallToken — токен звонков по токену аккаунта;
 *  2. OK auth.anonymLogin — сессия, session_data версии 3 с auth_token;
 *  3. OK vchat.joinConversationByLink — в ответе turn_server.
 * Ошибка — вызывающий идёт старым путём (WebView).
 *
 * В логи и текст ошибок попадают только шаг, код HTTP/VK и метка ссылки
 * ([vkLinkTag]): ни токенов, ни session_key, ни хеша, ни error_msg/turn_server.
 */
object VkApiJoin {
    private const val TAG = "VkApiJoin"
    private const val API_VERSION = "5.275"
    private const val OK_APP_KEY = "CGMMEJLGDIHBABABA"
    private const val DEFAULT_OK_BASE = "https://calls.okcdn.ru/"

    private val client by lazy {
        OkHttpClient.Builder()
            .dns(AppDnsResolver.okHttpDns)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .followRedirects(false)
            .build()
    }

    suspend fun join(context: Context, hash: String): Result<VkTurnCreds> = withContext(Dispatchers.IO) {
        val clean = stripVkUrlStatic(hash.trim())
        val started = System.currentTimeMillis()
        val result: Result<VkTurnCreds> = try {
            Result.success(joinOnce(context, clean))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e as? VkStepException ?: VkStepException("сеть: ${e.javaClass.simpleName}"))
        }
        val ms = System.currentTimeMillis() - started
        val tag = vkLinkTag(clean)
        result.onSuccess {
            // VK пустил в звонок — прежняя отметка «завершён» больше не верна.
            VkCallLiveness.noteJoined(clean)
            Log.i(TAG, "$tag TURN за $ms мс (адресов ${it.urls.size})")
        }.onFailure { Log.w(TAG, "$tag не вышло за $ms мс: ${vkSafeReason(it)}") }
        result
    }

    private suspend fun joinOnce(context: Context, clean: String): VkTurnCreds {
        val token = VkCallLiveness.token(context.applicationContext)
            ?: throw VkStepException("нет токена VK")
        val ua = android.webkit.WebSettings.getDefaultUserAgent(context.applicationContext)

        val callTokenResp = post(
            "getCallToken",
            "https://api.vk.ru/method/messages.getCallToken?v=$API_VERSION",
            FormBody.Builder().add("access_token", token).build(),
            ua,
        )
        apiErrorCode(callTokenResp)?.let { code ->
            // Токен отозван или сессия сменилась — следующий вход возьмёт новый.
            if (code in VkCallLiveness.AUTH_CODES) VkCallLiveness.invalidateToken(token)
            throw VkStepException("getCallToken: VK код $code")
        }
        val callResp = callTokenResp.optJSONObject("response") ?: throw VkStepException("getCallToken: нет response")
        val callToken = callResp.optString("token").ifBlank { throw VkStepException("getCallToken: нет token") }
        val endpoint = okEndpoint(callResp.optString("api_base_url"))

        val sessionData = JSONObject()
            .put("version", 3)
            .put("device_id", deviceId(context, clean))
            .put("client_version", 1.1)
            .put("client_type", "SDK_JS")
            .put("auth_token", callToken)
            .toString()
        val login = post(
            "anonymLogin",
            endpoint,
            FormBody.Builder()
                .add("session_data", sessionData)
                .add("method", "auth.anonymLogin")
                .add("format", "JSON")
                .add("application_key", OK_APP_KEY)
                .build(),
            ua,
        )
        apiErrorCode(login)?.let { throw VkStepException("anonymLogin: OK код $it") }
        val sessionKey = login.optString("session_key").ifBlank { throw VkStepException("anonymLogin: нет session_key") }

        val joined = post(
            "join",
            endpoint,
            FormBody.Builder()
                .add("joinLink", clean)
                .add("isVideo", "false")
                .add("protocolVersion", "5")
                .add("capabilities", "2F7F")
                .add("method", "vchat.joinConversationByLink")
                .add("format", "JSON")
                .add("application_key", OK_APP_KEY)
                .add("session_key", sessionKey)
                .build(),
            ua,
        )
        apiErrorCode(joined)?.let { throw VkStepException("join: OK код $it") }
        return parseTurn(joined.optJSONObject("turn_server"))
            ?: throw VkStepException("join: turn_server неполный (${turnMissing(joined.optJSONObject("turn_server"))})")
    }

    /**
     * Постоянный device_id на пару «устройство + звонок»: при обновлении
     * кредов VK видит то же устройство, а не новое каждые 9 минут.
     */
    private fun deviceId(context: Context, hash: String): String {
        val androidId = android.provider.Settings.Secure.getString(
            context.contentResolver,
            android.provider.Settings.Secure.ANDROID_ID,
        ) ?: "unknown"
        return UUID.nameUUIDFromBytes("qwdtt:$androidId:$hash".toByteArray()).toString()
    }

    /** Хост OK из ответа VK — только известные домены звонков. */
    internal fun okEndpoint(apiBaseUrl: String): String {
        val host = runCatching { java.net.URI(apiBaseUrl).host }.getOrNull().orEmpty()
        val trusted = host.endsWith(".okcdn.ru") || host.endsWith(".ok.ru") || host == "ok.ru"
        val base = if (apiBaseUrl.startsWith("https://") && trusted) apiBaseUrl else DEFAULT_OK_BASE
        return base.trimEnd('/') + "/fb.do"
    }

    private suspend fun post(step: String, url: String, body: FormBody, ua: String): JSONObject {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", ua)
            .header("Origin", "https://vk.ru")
            .header("Referer", "https://vk.ru/")
            .post(body)
            .build()
        val resp = client.fetchText(request)
        return try {
            JSONObject(resp.body)
        } catch (e: Exception) {
            throw VkStepException("$step: HTTP ${resp.code}, не JSON")
        }
    }

    /**
     * Код ошибки VK ({"error":{...}}) или OK ({"error_code":...}). Текст
     * ошибки (error_msg) наружу не идёт: OK возвращает в нём присланный
     * session_data с токенами.
     */
    internal fun apiErrorCode(json: JSONObject): Int? {
        val vk = json.optJSONObject("error")
        return when {
            vk != null -> vk.optInt("error_code")
            json.has("error_code") -> json.optInt("error_code")
            else -> null
        }
    }

    /** Каких полей не хватает в turn_server — без самих значений. */
    internal fun turnMissing(ts: JSONObject?): String {
        ts ?: return "нет объекта"
        val missing = buildList {
            if (ts.optString("username").isBlank()) add("username")
            if (ts.optString("credential").isBlank() && ts.optString("password").isBlank()) add("credential")
            if ((ts.optJSONArray("urls")?.length() ?: 0) == 0 && ts.optString("url").isBlank()) add("urls")
        }
        return if (missing.isEmpty()) "поля есть" else "нет: " + missing.joinToString("/")
    }

    internal fun parseTurn(ts: JSONObject?): VkTurnCreds? {
        ts ?: return null
        val user = ts.optString("username")
        val pass = ts.optString("credential").ifBlank { ts.optString("password") }
        val urls = buildList {
            ts.optJSONArray("urls")?.let { arr -> for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let(::add) }
            ts.optString("url").takeIf { it.isNotBlank() }?.let(::add)
        }
        if (user.isBlank() || pass.isBlank() || urls.isEmpty()) return null
        return VkTurnCreds(user, pass, urls)
    }
}
