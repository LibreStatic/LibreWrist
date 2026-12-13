package io.openshm.patcher.adb

import java.io.Closeable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * Seam between this library's logic and libadb. Everything above it is plain Kotlin and is tested
 * with fakes; [LibAdbBackend] is the only implementation that touches libadb.
 */
interface AdbBackend {
    /**
     * Pairs with the Wireless debugging pairing service. Blocking. Every socket-owning resource
     * must be registered with [abort] as soon as it exists, so a timeout can close it.
     */
    fun pair(host: String, port: Int, code: String, abort: AbortScope)

    /** Opens an authenticated connection. Blocking. Same [abort] contract as [pair]. */
    fun connect(host: String, port: Int, timeoutMillis: Long, abort: AbortScope): AdbTransport
}

/**
 * Resources of one blocking operation. [close] (called on timeout or cancellation) closes
 * everything registered so far and everything registered later, which unblocks libadb calls that
 * have no timeout of their own.
 */
class AbortScope : Closeable {
    private val resources = ArrayList<Closeable>()
    private var aborted = false

    val isAborted: Boolean @Synchronized get() = aborted

    /** Registers [resource]; if the scope is already aborted, closes it and throws. */
    fun register(resource: Closeable) {
        val closeNow = synchronized(this) {
            if (!aborted) resources += resource
            aborted
        }
        if (closeNow) {
            runCatching { resource.close() }
            throw java.io.IOException("Operation aborted")
        }
    }

    override fun close() {
        val toClose = synchronized(this) {
            aborted = true
            resources.toList().also { resources.clear() }
        }
        toClose.forEach { runCatching { it.close() } }
    }
}

/** One authenticated ADB connection that can open service streams. */
interface AdbTransport : Closeable {
    val isConnected: Boolean

    /**
     * Opens a service stream such as `shell,v2,raw:ls` or `exec:cat /x`. Blocking.
     *
     * @throws java.net.ConnectException if the daemon refuses the service.
     */
    fun open(destination: String): AdbChannel
}

/** A bidirectional byte stream to one service. */
interface AdbChannel : Closeable {
    /** Returns the number of bytes read, or -1 at end of stream. Blocking. */
    fun read(buffer: ByteArray, offset: Int, length: Int): Int

    /** Writes all the bytes. Blocking. */
    fun write(buffer: ByteArray, offset: Int, length: Int)
}

/** Outcome of a shell command. */
data class ShellResult(val exitCode: Int, val stdout: String, val stderr: String) {
    val isSuccess: Boolean get() = exitCode == 0

    /** Returns this result or throws [AdbException.CommandFailed]. */
    fun requireSuccess(command: String = ""): ShellResult =
        if (isSuccess) this else throw AdbException.CommandFailed(command, this)
}

private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/**
 * Runs blocking [block] on an IO thread with a timeout. libadb's calls ignore thread interruption,
 * so on timeout or cancellation [onAbort] must unblock them (normally by closing the channel or
 * transport); the abandoned thread then ends by itself.
 */
internal suspend fun <T> blockingIo(
    timeoutMillis: Long,
    what: String,
    onAbort: () -> Unit = {},
    stall: StallWatch? = null,
    block: () -> T,
): T {
    // A cancelled caller must not send one more command before it notices.
    currentCoroutineContext().ensureActive()
    val job = ioScope.async { block() }
    try {
        return withTimeout(timeoutMillis) {
            if (stall == null) return@withTimeout job.await()
            coroutineScope {
                val watchdog = launch {
                    val step = (stall.limitMillis / 4).coerceIn(10, 1_000)
                    while (true) {
                        delay(step)
                        if (stall.idleMillis() >= stall.limitMillis) throw Stalled()
                    }
                }
                try {
                    job.await()
                } finally {
                    watchdog.cancel()
                }
            }
        }
    } catch (e: Stalled) {
        runCatching(onAbort)
        job.cancel()
        throw AdbException.Timeout("no progress for ${stall?.limitMillis} ms: $what")
    } catch (e: TimeoutCancellationException) {
        runCatching(onAbort)
        job.cancel()
        throw AdbException.Timeout(what)
    } catch (e: CancellationException) {
        runCatching(onAbort)
        job.cancel()
        throw e
    }
}

/** Thrown inside [blockingIo] when its [StallWatch] saw no progress for too long. */
private class Stalled : Exception()
