package com.wdtt.client

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/** Настройки и состояние подписанного конфига. Пустой [url] — функция выключена. */
data class RemoteConfigState(
    val url: String = "",
    val publicKey: String = "",
    val lastAppliedSeq: Long = 0L,
    val updatedAt: Long = 0L,
    val lastError: String = "",
) {
    val configured: Boolean get() = url.isNotBlank() && publicKey.isNotBlank()
}

data class RemoteConfigEntry(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val secretRef: String,
)

/** Конфиг, подпись которого уже проверил go_client. Входы — в порядке предпочтения. */
data class RemoteConfigBundle(
    val seq: Long,
    val expiresAtMs: Long,
    val entries: List<RemoteConfigEntry>,
    val vkHashes: List<String>,
)

/** Конфиг отклонён; [message] можно показать пользователю. */
class RemoteConfigRejected(val code: String, message: String) : Exception(message)

/** Почему проверяется, не пора ли обновить конфиг. */
enum class RemoteConfigTrigger {
    /** Приложение вышло на экран. */
    APP_OPENED,
    /** Туннель работает, конфиг проверяется по ходу. */
    SESSION,
    /** Не работает ни один вход: рабочий мог появиться в новом конфиге. */
    OUTAGE,
}

/**
 * Что записать: [profiles] новые или изменённые, [withoutPassword] — имена входов,
 * для которых нет пароля, [deleted] — имена входов, удалённых пользователем.
 */
data class RemoteConfigPlan(
    val profiles: List<ConnectionProfile>,
    val order: List<String>,
    val withoutPassword: List<String>,
    val deleted: List<String> = emptyList(),
)

/**
 * Обновляет входы и ссылки VK из конфига, подписанного Ed25519. Подпись, срок и
 * номер проверяет go_client (`-remote-config-apply`); срок и номер здесь
 * проверяются ещё раз. Паролей в конфиге нет: они берутся из профилей на
 * устройстве. Синхронизация только добавляет и обновляет свои профили.
 */
object RemoteConfigSync {
    const val GROUP_ID = "remote-config"
    internal const val GROUP_NAME = "Подписанный конфиг"
    private const val PROFILE_PREFIX = "remote-"
    private const val STATE_FILE = "remote_config_state.json"
    private const val MAX_BYTES = 1 shl 20
    private const val HOUR_MS = 3_600_000L
    /** Когда не работает ни один вход, новый конфиг ищем чаще. */
    private const val OUTAGE_INTERVAL_MS = 10 * 60_000L
    /** Возвраты в приложение подряд (капча, системные диалоги, поворот) — одно открытие. */
    private const val OPEN_DEBOUNCE_MS = 60_000L
    /** Как часто во время работы туннеля сверяться, не пора ли обновить конфиг. */
    const val SESSION_CHECK_MS = 60_000L

    private val mutex = Mutex() // номер принятого конфига ведёт один писатель
    @Volatile private var lastAttemptAt = 0L

    // ═══ Чистая логика ═══

    /** Публичный ключ Ed25519: 32 байта в base64 или hex. */
    fun isValidPublicKey(key: String): Boolean {
        val trimmed = key.trim()
        if (Regex("[0-9a-fA-F]{64}").matches(trimmed)) return true
        // go_client требует полную запись, с «=» на конце.
        return trimmed.length == 44 && runCatching { Base64.getDecoder().decode(trimmed).size == 32 }.getOrDefault(false)
    }

    fun isValidUrl(url: String): Boolean = url.trim().startsWith("https://", ignoreCase = true)

    /** Профиль создан из подписанного конфига. */
    fun isManaged(profileId: String): Boolean = profileId.startsWith(PROFILE_PREFIX)

    fun profileId(entryId: String): String = PROFILE_PREFIX + MessageDigest.getInstance("SHA-256")
        .digest(entryId.toByteArray()).take(8).joinToString("") { "%02x".format(it) }

    /** Разбирает ответ go_client; отказ — [RemoteConfigRejected]. */
    internal fun parseVerified(output: String): RemoteConfigBundle {
        val json = output.lineSequence().map { it.trim() }.lastOrNull { it.startsWith("{") }
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?: throw RemoteConfigRejected("no_answer", "проверка подписи не выполнена")
        when (json.optString("status")) {
            "ok", "unchanged" -> Unit
            else -> {
                val code = json.optString("code", "error")
                throw RemoteConfigRejected(code, rejectionText(code))
            }
        }
        return try {
            val entries = json.getJSONArray("entries").objects().map { e ->
                RemoteConfigEntry(
                    id = e.getString("id"),
                    name = e.optString("name"),
                    host = e.getString("host"),
                    port = e.getJSONArray("ports").getInt(0),
                    secretRef = e.optString("secret_ref"),
                )
            }
            val hashes = json.optJSONArray("vk_hashes")
            RemoteConfigBundle(
                seq = json.getLong("seq"),
                expiresAtMs = Instant.parse(json.getString("expires_at")).toEpochMilli(),
                entries = entries,
                vkHashes = (0 until (hashes?.length() ?: 0)).map { hashes!!.getString(it) },
            )
        } catch (e: Exception) {
            throw RemoteConfigRejected("malformed", rejectionText("malformed"))
        }
    }

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }

    private fun rejectionText(code: String): String = when (code) {
        "bad_signature" -> "подпись не сходится — конфиг изменён или повреждён"
        "unknown_key" -> "конфиг подписан другим ключом"
        "expired" -> "срок действия конфига истёк"
        "from_future" -> "конфиг выпущен в будущем — проверьте часы устройства"
        "rollback" -> "сервер отдал более старый конфиг, чем уже принят"
        "malformed", "schema", "plain_secret" -> "формат конфига не подходит"
        "state_corrupt" -> "сохранённое состояние повреждено — задайте ключ заново"
        "usage" -> "неверный ключ подписи"
        else -> "конфиг не принят"
    }

    /**
     * Причина отказа для настроек и журнала. Тексты чужих исключений сюда не
     * попадают: в них бывают адрес конфига и токен из его параметров.
     */
    internal fun rejection(e: Exception): RemoteConfigRejected = when (e) {
        is RemoteConfigRejected -> e
        is UnknownHostException -> RemoteConfigRejected("dns", "не удалось скачать: адрес сервера не найден")
        is SocketTimeoutException -> RemoteConfigRejected("timeout", "не удалось скачать: сервер не ответил вовремя")
        is SSLException -> RemoteConfigRejected("tls", "не удалось скачать: защищённое соединение не установлено")
        is SocketException -> RemoteConfigRejected("connect", "не удалось скачать: нет соединения с сервером")
        is MalformedURLException -> RemoteConfigRejected("bad_url", "неверный адрес конфига")
        is IOException -> RemoteConfigRejected("io", "не удалось скачать: ошибка сети")
        else -> RemoteConfigRejected("internal", "внутренняя ошибка")
    }

    internal fun httpRejection(status: Int) = RemoteConfigRejected("http", "не удалось скачать: ответ сервера HTTP $status")

    /** false — этот конфиг уже применён; откат и истёкший срок — [RemoteConfigRejected]. */
    internal fun shouldApply(bundle: RemoteConfigBundle, lastAppliedSeq: Long, nowMs: Long): Boolean {
        val code = when {
            bundle.seq < lastAppliedSeq -> "rollback"
            bundle.expiresAtMs <= nowMs -> "expired"
            bundle.entries.isEmpty() -> "malformed"
            else -> return bundle.seq > lastAppliedSeq
        }
        throw RemoteConfigRejected(code, rejectionText(code))
    }

    /**
     * Пароль входа — от того же входа, от профиля с тем же хостом или от входа с
     * тем же secret_ref. Пароль, трафик, потоки, порт и папка уже созданного
     * профиля сохраняются. Профили пользователя и исчезнувшие из конфига входы
     * не меняются и не удаляются. Удалённые пользователем ([deletedIds]) не
     * создаются заново.
     */
    internal fun plan(
        existing: List<ConnectionProfile>,
        bundle: RemoteConfigBundle,
        deletedIds: Set<String> = emptySet(),
    ): RemoteConfigPlan {
        val byId = existing.associateBy { it.id }
        val known = bundle.entries.associate { e ->
            val own = byId[profileId(e.id)]?.password.orEmpty()
            e.id to own.ifBlank {
                existing.firstOrNull {
                    it.password.isNotBlank() && PeerAddress.host(it.peer).equals(PeerAddress.host(e.host), ignoreCase = true)
                }?.password.orEmpty()
            }
        }
        val bySecretRef = bundle.entries
            .filter { it.secretRef.isNotBlank() && known.getValue(it.id).isNotBlank() }
            .associate { it.secretRef to known.getValue(it.id) }
        val hashes = bundle.vkHashes.map(::stripVkUrlStatic).filter { it.isNotBlank() }.distinct()
            .take(SettingsStore.MAX_VK_HASHES).joinToString(",")

        val withoutPassword = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        val profiles = mutableListOf<ConnectionProfile>()
        val order = mutableListOf<String>()
        for (e in bundle.entries) {
            val name = e.name.ifBlank { e.host }
            val id = profileId(e.id)
            val old = byId[id]
            if (old == null && id in deletedIds) {
                deleted += name
                continue
            }
            val password = known.getValue(e.id).ifBlank { bySecretRef[e.secretRef].orEmpty() }
            if (password.isBlank()) {
                withoutPassword += name
                continue
            }
            val base = old ?: ConnectionProfile(
                id = id, name = name, peer = "", vkHashes = "", workersPerHash = SettingsStore.WORKERS_PER_VK_GROUP,
                listenPort = 9000, password = password, groupId = GROUP_ID, useGlobalHashes = true,
            )
            val updated = base.copy(
                name = name,
                peer = PeerAddress.withPort(e.host, e.port),
                password = password,
                vkHashes = hashes.ifBlank { base.vkHashes },
                useGlobalHashes = hashes.isBlank() && base.useGlobalHashes,
            )
            order += id
            if (updated != old) profiles += updated
        }
        return RemoteConfigPlan(profiles, order, withoutPassword, deleted)
    }

    internal fun isDue(state: RemoteConfigState, lastAttemptAt: Long, intervalHours: Int, trigger: RemoteConfigTrigger, nowMs: Long): Boolean {
        if (!state.configured || intervalHours == SettingsStore.SUB_AUTO_REFRESH_NEVER) return false
        val everyOpen = intervalHours == SettingsStore.SUB_AUTO_REFRESH_EVERY_OPEN
        val interval = when {
            trigger == RemoteConfigTrigger.OUTAGE -> OUTAGE_INTERVAL_MS
            !everyOpen -> intervalHours.coerceAtLeast(1) * HOUR_MS
            trigger == RemoteConfigTrigger.APP_OPENED -> OPEN_DEBOUNCE_MS
            else -> return false // выбрано обновление только при открытии
        }
        val last = maxOf(lastAttemptAt, if (trigger == RemoteConfigTrigger.OUTAGE) 0L else state.updatedAt)
        return nowMs - last >= interval || last > nowMs // часы переводили назад
    }

    // ═══ Синхронизация ═══

    /** Тихое обновление по расписанию подписок; ошибки остаются в настройках и журнале. */
    suspend fun syncIfDue(context: Context, trigger: RemoteConfigTrigger) {
        try {
            val settings = SettingsStore(context)
            // Срок проверяется под замком: одновременные поводы дают одну загрузку.
            mutex.withLock {
                val due = isDue(
                    settings.remoteConfig.first(), lastAttemptAt,
                    settings.subscriptionAutoRefreshHours.first(), trigger, System.currentTimeMillis(),
                )
                if (due) syncLocked(context.applicationContext, reapply = false)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("WDTT", "Remote config sync failed: ${e.javaClass.simpleName}")
        }
    }

    /**
     * Скачивает и применяет конфиг; результат — строка для пользователя.
     * [reapply] — записать профили, даже если этот номер уже применён: по нажатию,
     * например после того, как на устройстве появился недостающий пароль. Входы,
     * удалённые до нажатия, при этом возвращаются.
     */
    suspend fun sync(context: Context, reapply: Boolean = false): Result<String> =
        mutex.withLock { syncLocked(context.applicationContext, reapply) }

    private suspend fun syncLocked(appContext: Context, reapply: Boolean): Result<String> = withContext(Dispatchers.IO) {
        val settings = SettingsStore(appContext)
        val store = ProfilesStore(appContext)
        val state = settings.remoteConfig.first()
        lastAttemptAt = System.currentTimeMillis()
        try {
            if (!state.configured) throw RemoteConfigRejected("not_configured", "укажите адрес и ключ подписи")
            val restore = if (reapply) store.deletedRemoteProfiles() else emptySet()
            val bundle = parseVerified(verify(appContext, download(state.url), state.publicKey))
            val message = if (shouldApply(bundle, state.lastAppliedSeq, System.currentTimeMillis()) || reapply) {
                describe(bundle, store.mergeRemoteConfig(bundle, restore))
            } else {
                "Конфиг №${bundle.seq} уже действует"
            }
            settings.saveRemoteConfigResult(bundle.seq, System.currentTimeMillis())
            TunnelManager.addNetworkLog("[КОНФИГ] $message")
            Result.success(message)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val rejected = rejection(e)
            settings.saveRemoteConfigError(rejected.message.orEmpty())
            TunnelManager.addNetworkLog("[КОНФИГ] Не обновлён: ${rejected.message}. Действуют прежние профили.")
            Result.failure(rejected)
        }
    }

    /** Сохраняет источник. Новый ключ начинает отсчёт номеров заново. */
    suspend fun saveSource(context: Context, url: String, publicKey: String) = mutex.withLock {
        val appContext = context.applicationContext
        val settings = SettingsStore(appContext)
        val keyChanged = settings.remoteConfig.first().publicKey != publicKey.trim()
        if (keyChanged) withContext(Dispatchers.IO) { File(appContext.filesDir, STATE_FILE).delete() }
        settings.saveRemoteConfigSource(url.trim(), publicKey.trim(), resetSeq = keyChanged)
        lastAttemptAt = 0L
    }

    private fun describe(bundle: RemoteConfigBundle, plan: RemoteConfigPlan): String {
        if (plan.order.isEmpty() && plan.withoutPassword.isNotEmpty()) {
            throw RemoteConfigRejected("no_password", "нет пароля ни для одного входа — сначала добавьте профиль с паролем")
        }
        return buildString {
            append("Конфиг №${bundle.seq} применён, входов: ${plan.order.size}")
            if (plan.withoutPassword.isNotEmpty()) {
                append("; без пароля пропущены: ${plan.withoutPassword.joinToString(", ")}")
            }
            if (plan.deleted.isNotEmpty()) append("; удалённые вами не возвращены: ${plan.deleted.joinToString(", ")}")
        }
    }

    private fun download(url: String): ByteArray {
        if (!isValidUrl(url)) throw RemoteConfigRejected("bad_url", "адрес должен начинаться с https://")
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 20_000
            conn.readTimeout = 20_000
            if (conn.responseCode !in 200..299) throw httpRejection(conn.responseCode)
            val body = conn.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                while (out.size() <= MAX_BYTES) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
            if (body.size > MAX_BYTES) throw RemoteConfigRejected("too_large", "файл конфига слишком большой")
            return body
        } finally {
            conn.disconnect()
        }
    }

    private fun verify(context: Context, body: ByteArray, publicKey: String): String {
        val file = File.createTempFile("remote-config", ".json", context.cacheDir)
        var process: Process? = null
        try {
            file.writeBytes(body)
            val started = ProcessBuilder(
                context.applicationInfo.nativeLibraryDir + "/libclient.so",
                "-remote-config-apply", file.absolutePath,
                "-remote-config-keys", publicKey,
                "-remote-config-state", File(context.filesDir, STATE_FILE).absolutePath,
            ).directory(context.filesDir).redirectErrorStream(true).start()
            process = started
            started.outputStream.close()
            // Ответ — одна строка; клиент сети не касается и завершается сразу.
            val output = started.inputStream.bufferedReader().use { it.readText() }
            started.waitFor(5, TimeUnit.SECONDS)
            return output
        } catch (e: IOException) { // не запустился клиент; сеть здесь ни при чём
            throw RemoteConfigRejected("no_answer", "проверка подписи не выполнена")
        } finally {
            process?.destroy()
            file.delete()
        }
    }
}
