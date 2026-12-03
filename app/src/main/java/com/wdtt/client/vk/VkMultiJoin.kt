package com.wdtt.client

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Вход во все ссылки в пределах бюджета времени, без Android — ради
 * юнит-тестов (обёртка — VkAuthWebViewManager.authenticateAll).
 *
 *  1. [api] — все ссылки параллельно (по [apiParallel]);
 *  2. [perLink] — остальные по очереди (проверка звонка, тихий WebView);
 *  3. [interactive] — одно окно входа, если не вышло ни с одной ссылкой.
 *
 * Бюджет кончился — возвращаем то, что уже получили: туннель поднимется на
 * этих ссылках, а не потеряет их вместе с зависшей. Отмена пользователем
 * ([VkAuthCancelledException]) прерывает всё сразу.
 */
internal object VkMultiJoin {
    class Outcome<T>(val creds: Map<String, T>, val firstError: Throwable?)

    suspend fun <T : Any> collect(
        hashes: List<String>,
        budgetMs: Long,
        api: (suspend (String) -> T?)?,
        perLink: suspend (String) -> Result<T>,
        interactive: (suspend (String) -> Result<T>)?,
        isDead: (String) -> Boolean,
        apiParallel: Int = 4,
    ): Outcome<T> {
        val started = System.nanoTime()
        fun remaining(): Long =
            if (budgetMs == Long.MAX_VALUE) Long.MAX_VALUE
            else budgetMs - (System.nanoTime() - started) / 1_000_000

        val out = linkedMapOf<String, T>()
        var firstError: Throwable? = null
        fun fail(e: Throwable) {
            if (e is CancellationException || e is VkAuthCancelledException) throw e
            if (firstError == null) firstError = e
        }

        if (api != null && hashes.isNotEmpty()) {
            val gate = Semaphore(apiParallel)
            val viaApi = coroutineScope {
                hashes.map { hash ->
                    async { gate.withPermit { withTimeoutOrNull(remaining()) { api(hash) } } }
                }.awaitAll()
            }
            hashes.forEachIndexed { i, hash -> viaApi[i]?.let { out[hash] = it } }
        }

        for (hash in hashes) {
            if (hash in out) continue
            val left = remaining()
            if (left <= 0) {
                fail(VkStepException("нет времени на остальные ссылки"))
                break
            }
            val result = withTimeoutOrNull(left) { perLink(hash) }
                ?: Result.failure(VkStepException("вход не уложился во время"))
            result.onSuccess { out[hash] = it }.onFailure(::fail)
        }

        if (out.isEmpty() && firstError != null && interactive != null) {
            // Окно — на первой ссылке, про которую VK не ответил «звонка нет».
            val target = hashes.firstOrNull { !isDead(it) }
            val left = remaining()
            if (target != null && left > 0) {
                val result = withTimeoutOrNull(left) { interactive(target) }
                    ?: Result.failure(VkStepException("вход не уложился во время"))
                result.onSuccess { out[target] = it }.onFailure(::fail)
            }
        }
        return Outcome(out, firstError)
    }
}
