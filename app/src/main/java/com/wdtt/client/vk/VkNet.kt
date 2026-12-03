package com.wdtt.client

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.security.MessageDigest
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Ответы API VK/OK — несколько килобайт; больше — не наш ответ. */
internal const val VK_MAX_RESPONSE_BYTES = 256L * 1024

/** Ответ без заголовков с куками: код, тело (не больше предела), Location. */
internal class HttpText(val code: Int, val body: String, val location: String?)

/**
 * Запрос, который отменяется вместе с корутиной: Stop и таймауты не ждут
 * блокирующий execute(), а рвут соединение сразу (call.cancel()).
 */
internal suspend fun OkHttpClient.fetchText(request: Request, limit: Long = VK_MAX_RESPONSE_BYTES): HttpText =
    suspendCancellableCoroutine { cont ->
        val call = newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                // Тело читаем здесь же: cancel() прерывает и чтение.
                val text = try {
                    response.use { HttpText(it.code, readBounded(it.body, limit), it.header("Location")) }
                } catch (e: Exception) {
                    cont.resumeWithException(e)
                    return
                }
                cont.resume(text)
            }
        })
    }

/** Тело ответа не больше [limit] байт: длинный ответ — ошибка, а не память. */
internal fun readBounded(body: okhttp3.ResponseBody?, limit: Long = VK_MAX_RESPONSE_BYTES): String {
    body ?: return ""
    val source = body.source()
    if (source.request(limit + 1)) throw IOException("ответ больше $limit байт")
    return source.buffer.readUtf8()
}

/**
 * Ошибка шага входа VK с текстом только из наших слов, кодов HTTP/VK и
 * категорий — без error_msg, URL, хешей и токенов. Такой текст можно
 * писать в лог и показывать пользователю.
 */
internal open class VkStepException(message: String) : Exception(message)

/** VK прямо ответил, что звонка нет (завершён / не найден). */
internal class VkCallEndedException(message: String) : VkStepException(message)

/** Пользователь закрыл окно входа VK: дальше окна не открываем. */
internal class VkAuthCancelledException : VkStepException("Вход VK отменён")

/** Текст ошибки для логов и UI: наш — как есть, чужой — только класс. */
internal fun vkSafeReason(e: Throwable?): String = when (e) {
    null -> "неизвестно"
    is VkStepException -> e.message.orEmpty()
    else -> e.javaClass.simpleName
}

/**
 * Метка ссылки для логов: 6 hex SHA-256 от хеша звонка. По ней видно, что
 * это та же ссылка, но саму ссылку (приглашение в звонок) не восстановить.
 */
internal fun vkLinkTag(hash: String): String {
    val clean = stripVkUrlStatic(hash.trim())
    val digest = MessageDigest.getInstance("SHA-256").digest(clean.toByteArray(Charsets.UTF_8))
    return "#" + digest.take(3).joinToString("") { "%02x".format(it) }
}
