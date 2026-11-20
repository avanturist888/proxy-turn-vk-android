package com.wdtt.client

import android.net.LocalServerSocket
import android.net.VpnService
import android.os.Process
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Bind с ретраем: удержатель имени (посторонний процесс или недозакрытый fd)
 * может освободиться через мгновение — пробуем снова, прежде чем сдаться.
 * При неудаче bind() не отдаёт созданный объект (fd освобождает система),
 * закрывать нечего. Чистая функция — тестируется без Android.
 */
internal fun <T> bindWithRetry(
    attempts: Int,
    delayMs: Long,
    sleep: (Long) -> Unit = { Thread.sleep(it) },
    bind: () -> T,
): T {
    require(attempts > 0) { "attempts must be positive" }
    var last: IOException? = null
    for (attempt in 1..attempts) {
        try {
            return bind()
        } catch (e: IOException) {
            last = e
            if (attempt < attempts) sleep(delayMs)
        }
    }
    throw last ?: IOException("bind failed")
}

/** Per-socket transport exception; never excludes the application's UID. */
object TransportSocketProtector {
    private const val TAG = "TransportProtector"
    private const val BIND_ATTEMPTS = 5
    private const val BIND_RETRY_DELAY_MS = 400L
    // A WireGuard reconfiguration recreates VpnService. Existing Go processes
    // must reconnect to the new owner using the same private endpoint name.
    private val endpointName = "wdtt_protect_${UUID.randomUUID()}"
    private val owners = OwnerLifetime<VpnService>()
    private var service: VpnService?
        get() = owners.current
        set(value) { owners.replace(value) }
    @Volatile private var socketName: String? = null
    private var server: LocalServerSocket? = null
    private var listener: Job? = null

    @Synchronized fun start(owner: VpnService) {
        stopCurrent()
        val name = endpointName
        val socket = try {
            bindWithRetry(BIND_ATTEMPTS, BIND_RETRY_DELAY_MS) { LocalServerSocket(name) }
        } catch (e: IOException) {
            Log.e(TAG, "Protector bind failed after $BIND_ATTEMPTS attempts: ${e.message}")
            throw e
        }
        // Go-процесс (libclient.so) форкается от нас: без CLOEXEC он унаследует
        // слушающий fd и имя может остаться занятым даже после нашей смерти.
        runCatching {
            Os.fcntlInt(socket.fileDescriptor, OsConstants.F_SETFD, OsConstants.FD_CLOEXEC)
        }.onFailure {
            Log.w(TAG, "Failed to set CLOEXEC on protector socket: ${it.message}")
        }
        service = owner
        server = socket
        socketName = name
        listener = TunnelManager.scope.launch(Dispatchers.IO) {
            while (service === owner) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                client.use {
                    it.soTimeout = 3000
                    var descriptors = emptyArray<java.io.FileDescriptor>()
                    try {
                        if (it.peerCredentials.uid != Process.myUid()) return@use
                        if (it.inputStream.read() != 1) return@use
                        descriptors = it.ancillaryFileDescriptors ?: emptyArray()
                        val protected = descriptors.size == 1 && service === owner &&
                            ParcelFileDescriptor.dup(descriptors.single()).use { fd -> owner.protect(fd.fd) }
                        it.outputStream.write(if (protected) 1 else 0)
                        it.outputStream.flush()
                    } catch (_: Exception) {
                        // Reject this socket without losing the protection listener.
                    } finally {
                        descriptors.forEach { fd -> runCatching { Os.close(fd) } }
                    }
                }
            }
        }
    }

    fun name(): String? = socketName

    fun ownerIdentity(): VpnService? = service

    /** Completion is published only after GoBackend's onDestroy resets its future. */
    suspend fun awaitOwnerReleased(owner: VpnService) {
        owners.awaitReleased(owner)
    }

    @Synchronized fun stop(owner: VpnService) {
        if (service === owner) stopCurrent()
    }

    private fun stopCurrent() {
        socketName = null
        service = null
        runCatching { server?.close() }
        server = null
        listener?.cancel()
        listener = null
    }
}
