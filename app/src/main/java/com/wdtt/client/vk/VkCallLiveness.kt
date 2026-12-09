package com.wdtt.client

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Итог одного запроса токена: от него зависит, когда пробовать снова. */
internal sealed class TokenFetchResult {
    data class Success(val token: String) : TokenFetchResult()

    /** Сеть, DNS, таймаут, HTTP 429/5xx: скоро может пройти — повтор через короткое окно. */
    object TransientFailure : TokenFetchResult() {
        override fun toString() = "TransientFailure"
    }

    /** Нет сессии/кук, пустой токен, отказ VK: повтор не раньше полного окна. */
    object AuthFailure : TokenFetchResult() {
        override fun toString() = "AuthFailure"
    }
}

/**
 * Кэш токена, привязанный к эпохе сессии VK. [reset] (выход, смена
 * аккаунта, новый вход) поднимает эпоху: токен, который ещё летел от
 * прежнего аккаунта, в кэш уже не попадёт и вызывающему не вернётся.
 * Один запрос токена за раз: параллельные входы ждут его, а не шлют свои.
 * После неудачи новый запрос — не раньше [retryMs] (сессия/токен) или
 * [transientRetryMs] (сеть, DNS, перегрузка сервера).
 */
internal class EpochTokenCache(
    private val ttlMs: Long,
    private val retryMs: Long,
    private val transientRetryMs: Long = 5_000L,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()
    private val stateLock = Any()
    private var epoch = 0L
    private var token: String? = null
    private var tokenAt = 0L
    private var failedAt = 0L
    private var failedRetryMs = 0L

    fun reset() = synchronized(stateLock) {
        epoch++
        token = null
        tokenAt = 0L
        failedAt = 0L
        failedRetryMs = 0L
    }

    /** VK отверг [stale] — забываем его, но не более новый токен. */
    fun invalidate(stale: String) = synchronized(stateLock) {
        if (token == stale) token = null
    }

    suspend fun get(fetch: suspend () -> TokenFetchResult): String? = mutex.withLock {
        val t = now()
        val started: Long
        synchronized(stateLock) {
            val cached = token
            if (cached != null && t - tokenAt < ttlMs) return@withLock cached
            // Не вышло недавно — не ждём таймаут на каждом звонке.
            if (failedAt != 0L && t - failedAt < failedRetryMs) return@withLock null
            started = epoch
        }
        // Отмена (CancellationException) пролетает насквозь: неудачей не считается.
        val result = fetch()
        val publishedAt = now()
        synchronized(stateLock) {
            if (epoch != started) {
                null // аккаунт сменился, пока ждали ответ
            } else {
                when (result) {
                    is TokenFetchResult.Success -> {
                        token = result.token
                        tokenAt = publishedAt
                        failedAt = 0L
                        failedRetryMs = 0L
                        result.token
                    }
                    TokenFetchResult.TransientFailure, TokenFetchResult.AuthFailure -> {
                        failedAt = publishedAt.coerceAtLeast(1L)
                        failedRetryMs = if (result == TokenFetchResult.TransientFailure) transientRetryMs else retryMs
                        null
                    }
                }
            }
        }
    }
}

/**
 * Быстрая проверка, жив ли звонок, одним запросом к API VK с токеном аккаунта.
 * Тихий вход в мёртвый звонок ждёт таймаут 22 с; этот запрос — доли секунды.
 * Unknown — не смогли понять (нет токена, сеть, сессия, незнакомый ответ):
 * тогда вызывающий идёт обычным путём через WebView. Ended — только когда
 * VK прямо ответил, что звонка нет.
 */
object VkCallLiveness {
    private const val TAG = "VkLiveness"
    private const val API_VERSION = "5.199"
    private const val TOKEN_TTL_MS = 30 * 60_000L
    private const val TOKEN_RETRY_MS = 5 * 60_000L
    /** Сбой сети/DNS сразу после смены сети не должен отключать быстрый путь на минуты. */
    private const val TOKEN_TRANSIENT_RETRY_MS = 5_000L
    private const val WEB_APP_ID = "6287487"

    /** Ошибки сессии/токена VK: это не «звонок завершён». */
    internal val AUTH_CODES = setOf(5, 102, 103, 104, 105, 1114, 9005)
    private val ENDED_CODES = setOf(951, 954, 9000, 9001, 9002, 9003, 9004)
    private val AUTH_WORDS = listOf("session", "token", "auth", "login", "cookie", "сесси", "токен", "авториз")
    private val CALL_WORDS = listOf("call", "conversation", "link", "звон", "ссылк")
    private val ENDED_WORDS = listOf("ended", "finished", "not found", "not exist", "заверш", "не найден")

    sealed class State {
        object Alive : State() {
            override fun toString() = "Alive"
        }
        /** [reason] — только наш текст и код VK, без error_msg. */
        data class Ended(val reason: String) : State()
        data class Unknown(val reason: String, val auth: Boolean = false) : State()
    }

    private val tokens = EpochTokenCache(TOKEN_TTL_MS, TOKEN_RETRY_MS, TOKEN_TRANSIENT_RETRY_MS)

    /** Звонки, про которые VK прямо ответил «завершён» за эту сессию приложения. */
    private val ended = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun isConfirmedEnded(hash: String): Boolean = stripVkUrlStatic(hash.trim()) in ended

    fun forget(hashes: Collection<String>) {
        hashes.forEach { ended.remove(stripVkUrlStatic(it.trim())) }
    }

    /** Вход в звонок удался — отметка «завершён» для него устарела. */
    fun noteJoined(hash: String) = forget(listOf(hash))

    /** WebView подтвердил, что звонок недействителен/завершён — фиксируем в ended. */
    fun noteEnded(hash: String) {
        val clean = stripVkUrlStatic(hash.trim())
        if (clean.isNotEmpty()) ended.add(clean)
    }

    /** Выход, сброс кук или новый вход в VK: токен прежней сессии не годится. */
    fun resetToken() = tokens.reset()

    internal fun invalidateToken(stale: String) = tokens.invalidate(stale)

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

    /** Токен VK API без окон; null — не вышло (тогда остаётся старый путь). */
    internal suspend fun token(context: Context): String? = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        tokens.get {
            val started = System.currentTimeMillis()
            val result = try {
                webToken(app)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "web_token: ${e.javaClass.simpleName}")
                tokenFailureOf(e)
            }
            val outcome = when (result) {
                is TokenFetchResult.Success -> "получен"
                TokenFetchResult.TransientFailure -> "не получен (сеть)"
                TokenFetchResult.AuthFailure -> "не получен"
            }
            Log.i(TAG, "token $outcome за ${System.currentTimeMillis() - started} мс")
            result
        }
    }

    /** Сеть/DNS/таймаут (IOException) — временно; остальное — как отказ сессии. */
    internal fun tokenFailureOf(e: Exception): TokenFetchResult =
        if (e is IOException) TokenFetchResult.TransientFailure else TokenFetchResult.AuthFailure

    /** Перегрузка или сбой сервера — временно, а не отказ сессии. */
    internal fun isTransientHttp(code: Int): Boolean = code == 429 || code in 500..599

    /**
     * Токен веб-версии VK: так его получает сам vk.com — POST на
     * login.vk.com/?act=web_token с куками сессии. Без окон и редиректов.
     */
    private suspend fun webToken(context: Context): TokenFetchResult {
        val ua = android.webkit.WebSettings.getDefaultUserAgent(context)
        val cm = android.webkit.CookieManager.getInstance()
        // Сессия бывает на vk.ru (новый вход) или vk.com (старый). Куки —
        // ровно те, что браузер отправил бы на login.<домен>.
        var transient = false
        for (domain in listOf("vk.ru", "vk.com")) {
            val cookies = cm.getCookie("https://login.$domain/").orEmpty()
            if (cookies.isBlank()) continue
            val form = okhttp3.FormBody.Builder()
                .add("version", "1")
                .add("app_id", WEB_APP_ID)
                .add("access_token", "")
                .build()
            val request = Request.Builder()
                .url("https://login.$domain/?act=web_token")
                .header("Cookie", cookies)
                .header("User-Agent", ua)
                .header("Origin", "https://$domain")
                .header("Referer", "https://$domain/")
                .post(form)
                .build()
            val resp = client.fetchText(request)
            val json = runCatching { JSONObject(resp.body) }.getOrNull()
            val token = json?.optJSONObject("data")?.optString("access_token")?.takeIf { it.isNotBlank() }
            // error_info — свободный текст сервера: в лог только код.
            Log.i(TAG, "web_token $domain HTTP ${resp.code} code=${json?.optString("error_code").orEmpty()} ok=${token != null}")
            if (token != null) return TokenFetchResult.Success(token)
            if (isTransientHttp(resp.code)) transient = true
        }
        return if (transient) TokenFetchResult.TransientFailure else TokenFetchResult.AuthFailure
    }

    suspend fun check(context: Context, hash: String): State = withContext(Dispatchers.IO) {
        val clean = stripVkUrlStatic(hash.trim())
        if (!VkAuthWebViewManager.hasVkSessionCookie()) return@withContext remember(clean, State.Unknown("нет сессии VK"))
        val token = token(context) ?: return@withContext remember(clean, State.Unknown("нет токена VK"))
        var state = query(token, clean)
        if (state is State.Unknown && state.auth) {
            // Токен протух — один раз берём новый.
            tokens.invalidate(token)
            val again = token(context)
            if (again != null && again != token) state = query(again, clean)
        }
        remember(clean, state)
    }

    private suspend fun query(token: String, clean: String): State = try {
        val resp = client.fetchText(callPreviewRequest(token, clean))
        if (resp.code !in 200..299) State.Unknown("HTTP ${resp.code}") else classify(resp.body)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        State.Unknown("сеть: ${e.javaClass.simpleName}")
    }

    private fun remember(clean: String, state: State): State {
        record(clean, state)
        Log.i(TAG, "${vkLinkTag(clean)} → $state")
        return state
    }

    /** Запоминает ответ VK; вынесено без логов ради юнит-тестов. */
    internal fun record(clean: String, state: State) {
        when (state) {
            is State.Ended -> ended.add(clean)
            is State.Alive -> ended.remove(clean)
            else -> Unit
        }
    }

    private fun callPreviewRequest(token: String, clean: String): Request {
        val url = HttpUrl.Builder()
            .scheme("https")
            .host("api.vk.ru")
            .addPathSegments("method/messages.getCallPreview")
            .addQueryParameter("v", API_VERSION)
            .build()
        // Токен и ссылка — в теле POST, а не в URL: адрес запроса может попасть в текст ошибки.
        val form = okhttp3.FormBody.Builder()
            .add("access_token", token)
            .add("link", "https://vk.com/call/join/$clean")
            .build()
        return Request.Builder().url(url).post(form).build()
    }

    /**
     * Разбор ответа; вынесен отдельно ради юнит-тестов. Ended — только на
     * явный ответ «звонка нет»: ошибка сессии/токена или незнакомый текст —
     * Unknown. error_msg используется для классификации и наружу не идёт.
     */
    internal fun classify(body: String): State {
        if (body.isBlank()) return State.Unknown("пустой ответ")
        val json = runCatching { JSONObject(body) }.getOrNull() ?: return State.Unknown("не JSON")
        val err = json.optJSONObject("error")
        if (err != null) {
            val code = err.optInt("error_code")
            val msg = err.optString("error_msg").lowercase()
            val authText = AUTH_WORDS.any { it in msg }
            val endedText = CALL_WORDS.any { it in msg } && ENDED_WORDS.any { it in msg }
            return when {
                code in AUTH_CODES || authText -> State.Unknown("VK код $code: сессия/токен", auth = true)
                code in ENDED_CODES || endedText -> State.Ended("VK код $code")
                else -> State.Unknown("VK код $code")
            }
        }
        if (json.optJSONObject("response") == null) return State.Unknown("нет response")
        return State.Alive
    }
}
