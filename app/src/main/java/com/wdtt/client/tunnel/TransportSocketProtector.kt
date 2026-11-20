package com.wdtt.client

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.os.Process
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

/**
 * Process-scoped lifecycle coordinator for the transport socket protector.
 * Keeps one listening socket bound across VpnService owner swaps and only
 * rebinds with a fresh endpoint if the accept loop exits unexpectedly.
 */
internal class ProtectorCoordinator<O : Any, S : Any>(
    private val newEndpointName: () -> String = { "wdtt_protect_${UUID.randomUUID()}" },
    private val bindSocket: (String) -> S,
    private val closeSocket: (S) -> Unit,
    private val launchListener: (S, onExit: (S) -> Unit) -> Job?,
) {
    private val owners = OwnerLifetime<O>()
    @Volatile private var publishedName: String? = null
    @Volatile private var server: S? = null
    private var activeEndpointName: String? = null
    private var listener: Job? = null

    @Synchronized fun start(owner: O) {
        if (server == null) {
            val name = newEndpointName()
            val socket = bindSocket(name)
            server = socket
            activeEndpointName = name
            try {
                val startedListener = launchListener(socket) { exited -> onServerExited(exited) }
                if (server === socket) {
                    listener = startedListener
                }
            } catch (t: Throwable) {
                server = null
                activeEndpointName = null
                listener = null
                runCatching { closeSocket(socket) }
                throw t
            }
        }
        owners.replace(owner)
        publishedName = activeEndpointName
    }

    fun name(): String? = publishedName

    fun ownerIdentity(): O? = owners.current

    fun isActiveServer(socket: S): Boolean = server === socket

    suspend fun awaitOwnerReleased(owner: O) {
        owners.awaitReleased(owner)
    }

    @Synchronized fun stop(owner: O) {
        if (owners.current === owner) {
            publishedName = null
            owners.replace(null)
        }
    }

    @Synchronized fun onServerExited(socket: S) {
        if (server === socket) {
            server = null
            activeEndpointName = null
            listener = null
            publishedName = null
        }
    }
}

/** Per-socket transport exception; never excludes the application's UID. */
object TransportSocketProtector {
    private const val TAG = "TransportProtector"
    private const val BIND_ATTEMPTS = 5
    private const val BIND_RETRY_DELAY_MS = 400L

    // A WireGuard reconfiguration recreates VpnService. Keeping one process-scoped
    // LocalServerSocket bound avoids stranding a blocked accept() on the abstract
    // Unix socket name and lets existing Go processes keep using the same endpoint.
    private val coordinator = ProtectorCoordinator<VpnService, LocalServerSocket>(
        bindSocket = ::bindServerSocket,
        closeSocket = ::shutdownAndClose,
        launchListener = ::launchAcceptLoop,
    )

    fun start(owner: VpnService) {
        coordinator.start(owner)
    }

    fun name(): String? = coordinator.name()

    fun ownerIdentity(): VpnService? = coordinator.ownerIdentity()

    /** Completion is published only after GoBackend's onDestroy resets its future. */
    suspend fun awaitOwnerReleased(owner: VpnService) {
        coordinator.awaitOwnerReleased(owner)
    }

    fun stop(owner: VpnService) {
        coordinator.stop(owner)
    }

    private fun bindServerSocket(name: String): LocalServerSocket {
        val socket = try {
            bindWithRetry(BIND_ATTEMPTS, BIND_RETRY_DELAY_MS) { LocalServerSocket(name) }
        } catch (e: IOException) {
            Log.e(TAG, "Protector bind failed after $BIND_ATTEMPTS attempts: ${e.message}")
            throw e
        }
        // Child subprocesses (libclient.so) must not inherit the listening fd.
        runCatching {
            Os.fcntlInt(socket.fileDescriptor, OsConstants.F_SETFD, OsConstants.FD_CLOEXEC)
        }.onFailure {
            Log.w(TAG, "Failed to set CLOEXEC on protector socket: ${it.message}")
        }
        return socket
    }

    private fun launchAcceptLoop(
        socket: LocalServerSocket,
        onExit: (LocalServerSocket) -> Unit,
    ): Job = TunnelManager.scope.launch(Dispatchers.IO) {
        try {
            while (coordinator.isActiveServer(socket)) {
                val client = try {
                    socket.accept()
                } catch (e: IOException) {
                    Log.w(TAG, "Protector accept loop exited: ${e.message}")
                    break
                }
                handleClient(client)
            }
        } finally {
            shutdownAndClose(socket)
            onExit(socket)
        }
    }

    private fun handleClient(client: LocalSocket) {
        client.use {
            it.soTimeout = 3000
            var descriptors = emptyArray<java.io.FileDescriptor>()
            try {
                if (it.peerCredentials.uid != Process.myUid()) return@use
                val req = it.inputStream.read()
                descriptors = it.ancillaryFileDescriptors ?: emptyArray()
                if (req != 1) return@use
                val currentOwner = coordinator.ownerIdentity()
                val protected = descriptors.size == 1 && currentOwner != null &&
                    ParcelFileDescriptor.dup(descriptors.single()).use { fd -> currentOwner.protect(fd.fd) }
                it.outputStream.write(if (protected) 1 else 0)
                it.outputStream.flush()
            } catch (_: Exception) {
                // Reject this socket without losing the protection listener.
            } finally {
                descriptors.forEach { fd -> runCatching { Os.close(fd) } }
            }
        }
    }

    private fun shutdownAndClose(socket: LocalServerSocket) {
        runCatching { Os.shutdown(socket.fileDescriptor, OsConstants.SHUT_RDWR) }
        runCatching { socket.close() }
    }
}
