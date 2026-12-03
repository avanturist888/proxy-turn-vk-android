package com.wdtt.client

import android.content.Context
import android.webkit.WebSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

object VkCallHashGenerator {
    private const val VK_CLIENT_ID = "6287487"
    private const val API_VERSION = "5.199"
    private const val REDIRECT_URI = "https://oauth.vk.com/blank.html"
    /** VK режет частое создание звонков: «Internal server error». */
    private const val VK_RATE_LIMIT_CODE = 10

    /** Ошибка calls.start: только код VK, без error_msg. */
    internal class CallsStartException(val code: Int) : VkStepException("VK код $code")

    private val client by lazy {
        OkHttpClient.Builder()
            .followRedirects(false)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(40, TimeUnit.SECONDS)
            .build()
    }

    suspend fun generateHashes(context: Context, count: Int = 1): Result<List<String>> {
        if (!VkAuthWebViewManager.hasVkSessionCookie()) {
            return Result.failure(IllegalStateException("Сначала войдите в аккаунт VK"))
        }
        return generateHashes(count, { obtainAccessToken(context) }, ::startCall, VkCallLiveness::invalidateToken)
    }

    /**
     * Сама логика без Android — ради юнит-тестов. Любая ошибка токена, сети, VK —
     * Result.failure (уже созданные хеши не теряем), отмена корутины —
     * CancellationException наружу.
     */
    internal suspend fun generateHashes(
        count: Int,
        obtainToken: suspend () -> String?,
        startCall: suspend (String) -> String?,
        invalidateToken: (String) -> Unit,
        pause: suspend (Long) -> Unit = { delay(it) },
    ): Result<List<String>> = withContext(Dispatchers.IO) {
        val hashes = mutableListOf<String>()
        val total = count.coerceIn(1, SettingsStore.MAX_VK_HASHES)
        try {
            var token = obtainToken()
                ?: return@withContext Result.failure(
                    IllegalStateException("Не удалось получить токен VK. Перелогиньтесь в аккаунт VK.")
                )
            var tokenRetried = false
            var index = 0
            while (index < total) {
                // VK режет частое создание звонков (примерно 4 подряд) — пауза и повторы.
                if (index > 0) pause(3_000)
                val joinLink = try {
                    startCallWithRetry(token, startCall, pause)
                } catch (e: CallsStartException) {
                    if (e.code !in VkCallLiveness.AUTH_CODES || tokenRetried) throw e
                    // Токен отозван или аккаунт сменился: забываем его и один раз берём новый.
                    tokenRetried = true
                    invalidateToken(token)
                    token = obtainToken() ?: throw e
                    continue
                }
                    ?: return@withContext if (hashes.isNotEmpty()) Result.success(hashes) else Result.failure(
                        IllegalStateException("Не удалось создать звонок VK (${index + 1}/$total)")
                    )
                val hash = stripVkUrlStatic(joinLink)
                if (hash.length < 16) {
                    return@withContext Result.failure(IllegalStateException("VK вернул некорректную ссылку на звонок"))
                }
                hashes.add(hash)
                index++
            }
            Result.success(hashes)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (hashes.isNotEmpty()) Result.success(hashes)
            else Result.failure(IllegalStateException("VK не создал звонок: ${vkSafeReason(e)}"))
        }
    }

    /**
     * VK режет частое создание звонков ответом error_code=10 «Internal server
     * error» — это не поломка, а лимит: подождать и повторить.
     */
    private suspend fun startCallWithRetry(
        token: String,
        startCall: suspend (String) -> String?,
        pause: suspend (Long) -> Unit,
    ): String? {
        val pausesMs = longArrayOf(5_000, 10_000, 20_000)
        var attempt = 0
        while (true) {
            try {
                return startCall(token)
            } catch (e: CallsStartException) {
                if (e.code != VK_RATE_LIMIT_CODE || attempt >= pausesMs.size) throw e
                pause(pausesMs[attempt++])
            }
        }
    }

    private suspend fun obtainAccessToken(context: Context): String? {
        // Веб-токен по кукам — без окна; OAuth-пути ниже — запасные.
        VkCallLiveness.token(context)?.let { return it }
        obtainAccessTokenViaHttp(context)?.let { return it }
        return VkAuthWebViewManager.obtainAccessToken(context).getOrNull()
    }

    private data class HttpHop(val token: String? = null, val nextUrl: String? = null)

    private suspend fun obtainAccessTokenViaHttp(context: Context): String? {
        val cookieHeader = VkAuthWebViewManager.buildVkCookieHeader()
        if (cookieHeader.isBlank()) return null

        val ua = WebSettings.getDefaultUserAgent(context)
        var url = buildAuthorizeUrl()

        // Без non-local return из use/let/repeat — иначе ART VerifyError на части устройств.
        for (step in 0 until 12) {
            val request = Request.Builder()
                .url(url)
                .header("Cookie", cookieHeader)
                .header("User-Agent", ua)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .get()
                .build()

            val hop = parseAuthorizeResponse(client.fetchText(request))

            val token = hop.token
            if (token != null) return token
            val next = hop.nextUrl
            if (next.isNullOrBlank()) return null
            url = next
        }
        return null
    }

    private fun parseAuthorizeResponse(response: HttpText): HttpHop {
        val location = response.location.orEmpty()
        val fromLocation = extractAccessToken(location)
        if (fromLocation != null) return HttpHop(token = fromLocation)

        if (location.isNotBlank()) return HttpHop(nextUrl = location)
        if (response.code !in 200..299) return HttpHop()

        val body = response.body
        val href = Regex("""location\.href\s*=\s*["']([^"']+)["']""")
            .find(body)?.groupValues?.getOrNull(1)
            .orEmpty()
        val fromHref = extractAccessToken(href)
        if (fromHref != null) return HttpHop(token = fromHref)

        val grantUrl = Regex("""(https://login\.vk\.com/\?act=grant_access[^"'\\s<]+)""")
            .find(body)?.groupValues?.getOrNull(1)
            ?.replace("&amp;", "&")
        return HttpHop(nextUrl = grantUrl)
    }

    private fun buildAuthorizeUrl(): String {
        val redirect = URLEncoder.encode(REDIRECT_URI, Charsets.UTF_8.name())
        return "https://oauth.vk.com/authorize" +
            "?client_id=$VK_CLIENT_ID" +
            "&display=mobile" +
            "&redirect_uri=$redirect" +
            "&response_type=token" +
            "&scope=messages" +
            "&state=wdtt" +
            "&v=$API_VERSION"
    }

    internal fun extractAccessToken(url: String): String? {
        if (!url.contains("access_token=")) return null
        val part = when {
            url.contains('#') -> url.substringAfter('#')
            url.contains('?') -> url.substringAfter('?')
            else -> url
        }
        return part.split('&')
            .firstOrNull { it.startsWith("access_token=") }
            ?.substringAfter("access_token=")
            ?.takeIf { it.isNotBlank() }
    }

    private suspend fun startCall(accessToken: String): String? {
        val url = HttpUrl.Builder()
            .scheme("https")
            .host("api.vk.ru")
            .addPathSegments("method/calls.start")
            .addQueryParameter("v", API_VERSION)
            .build()
        // Токен — в теле POST, а не в URL: адрес запроса может попасть в текст ошибки.
        val form = okhttp3.FormBody.Builder().add("access_token", accessToken).build()
        val body = client.fetchText(Request.Builder().url(url).post(form).build()).body
        return parseCallsStart(body)
    }

    /** Ответ calls.start: ссылка или [CallsStartException] с кодом; error_msg наружу не идёт. */
    internal fun parseCallsStart(body: String): String? {
        if (body.isBlank()) return null
        val json = JSONObject(body)
        val err = json.optJSONObject("error")
        if (err != null) {
            throw CallsStartException(err.optInt("error_code"))
        }
        return json.optJSONObject("response")?.optString("join_link")?.takeIf { it.isNotBlank() }
    }
}
