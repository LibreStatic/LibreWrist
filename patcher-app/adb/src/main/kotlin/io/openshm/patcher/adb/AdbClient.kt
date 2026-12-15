package io.openshm.patcher.adb

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.ConnectException
import java.util.concurrent.atomic.AtomicReference

/**
 * A connected ADB session: run shell commands, or open raw service streams for installs and pulls.
 * All suspend functions run the blocking transport on an IO thread and honour their timeout.
 */
class AdbClient(
    private val transport: AdbTransport,
    private val defaultTimeoutMillis: Long = DEFAULT_TIMEOUT_MS,
    /** Commands in flight on this connection and its last real activity (see [OpKind]). */
    val activity: AdbActivity = AdbActivity(),
) : Closeable {

    val isConnected: Boolean get() = transport.isConnected

    /**
     * Runs [command] on the device. Uses `shell,v2` (separate stdout/stderr and a real exit code);
     * if the daemon refuses it, falls back to a plain shell with an exit-code marker.
     *
     * [command] is passed to the device shell as is; build it from validated parts only.
     */
    suspend fun shell(
        command: String,
        timeoutMillis: Long = defaultTimeoutMillis,
        kind: OpKind = OpKind.Normal,
    ): ShellResult = activity.track(kind) {
        val channel = AtomicReference<AdbChannel?>()
        blockingIo(timeoutMillis, "shell: ${command.take(60)}", onAbort = { channel.get()?.close() }) {
            runShell(command) { channel.set(it) }
        }
    }

    /**
     * Opens [destination] and runs [block] with the channel, closing it afterwards. A timeout or
     * cancellation closes the channel to unblock [block]. [block] runs on an IO thread.
     *
     * With [stallTimeoutMillis] > 0 the operation is also aborted when no byte was read or written
     * for that long, so a slow transfer that keeps moving is never cut by [timeoutMillis] alone.
     */
    suspend fun <T> useChannel(
        destination: String,
        timeoutMillis: Long = defaultTimeoutMillis,
        kind: OpKind = OpKind.Normal,
        stallTimeoutMillis: Long = 0,
        block: (AdbChannel) -> T,
    ): T = activity.track(kind) {
        val channel = AtomicReference<AdbChannel?>()
        val stall = if (stallTimeoutMillis > 0) StallWatch(stallTimeoutMillis) else null
        blockingIo(timeoutMillis, "stream: ${destination.take(60)}", onAbort = { channel.get()?.close() }, stall = stall) {
            val opened = openChannel(destination)
            channel.set(opened)
            val used = if (stall != null) ProgressChannel(opened, stall) else opened
            used.use(block)
        }
    }

    /**
     * Runs [command] on the legacy `shell:` service (raw text, no framing) and calls [onLine] for
     * every output line until the stream ends. Meant for long-lived commands such as `logcat`:
     * there is no overall timeout, and cancelling the coroutine closes the channel, which ends the
     * read. [onLine] runs on an IO thread. [command] must be built from validated parts only.
     */
    suspend fun streamShell(command: String, onLine: (String) -> Unit) {
        // Normal: a log stream is real, user-started activity, so the link stays up while it runs.
        useChannel("shell:$command", Long.MAX_VALUE) { channel ->
            val splitter = Utf8LineSplitter(onLine)
            val buf = ByteArray(8192)
            while (true) {
                val n = channel.read(buf, 0, buf.size)
                if (n < 0) break
                splitter.feed(buf, 0, n)
            }
            splitter.finish()
        }
    }

    /**
     * Model and serial of the device, validated, so the app can record them at pairing time and
     * compare on later connects (the app owns that policy).
     */
    suspend fun deviceIdentity(): DeviceIdentity {
        val model = shell("getprop ro.product.model").requireSuccess().stdout.trim()
        val serial = shell("getprop ro.serialno").requireSuccess().stdout.trim()
        if (!DeviceIdentity.MODEL.matches(model)) throw AdbException.Protocol("Unexpected device model value")
        if (serial.isNotEmpty() && !DeviceIdentity.SERIAL.matches(serial)) {
            throw AdbException.Protocol("Unexpected device serial value")
        }
        return DeviceIdentity(model, serial)
    }

    override fun close() {
        transport.close()
    }

    private fun openChannel(destination: String): AdbChannel {
        if (!transport.isConnected) throw AdbException.NotConnected()
        return transport.open(destination)
    }

    private fun runShell(command: String, publish: (AdbChannel) -> Unit): ShellResult {
        val v2 = try {
            openChannel("shell,v2,raw:$command")
        } catch (e: ConnectException) {
            null
        }
        if (v2 != null) {
            publish(v2)
            return v2.use { ShellV2.readResult(it) }
        }
        val marker = LegacyShell.newMarker()
        val legacy = openChannel("shell:" + LegacyShell.wrap(command, marker))
        publish(legacy)
        return legacy.use { LegacyShell.parse(it.readFully(), marker) }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 30_000L

        /** Connects through [backend] and wraps the transport. */
        suspend fun connect(
            backend: AdbBackend,
            host: String,
            port: Int,
            timeoutMillis: Long = 15_000,
            activity: AdbActivity = AdbActivity(),
        ): AdbClient {
            val abort = AbortScope()
            val transport = try {
                blockingIo(timeoutMillis + 2_000, "connecting to $host:$port", onAbort = abort::close) {
                    val t = backend.connect(host, port, timeoutMillis, abort)
                    if (abort.isAborted) {
                        // The result arrived after the caller gave up: do not leak it.
                        runCatching { t.close() }
                        throw AdbException.Timeout("connecting to $host:$port")
                    }
                    t
                }
            } catch (t: kotlinx.coroutines.CancellationException) {
                throw t
            } catch (t: Throwable) {
                throw AdbErrors.mapConnect(t)
            }
            return AdbClient(transport, activity = activity)
        }
    }
}

/**
 * How a command counts for the connection's lifetime policy:
 * - [Critical]: installs, pushes and their verification; a connection is never closed while one runs.
 * - [Normal]: real work; it counts as activity.
 * - [Background]: keep-alive pings, the keep-awake heartbeat and connection checks; not activity, and
 *   a connection may be closed under them.
 */
enum class OpKind { Critical, Normal, Background }

/** Told when commands start and end on a connection. Called on whatever thread runs the command. */
interface AdbActivityListener {
    fun onOpStarted(kind: OpKind)

    fun onOpEnded(kind: OpKind)
}

/** Commands in flight on one connection, and the time of its last real (non-[OpKind.Background]) command. */
class AdbActivity(private val clock: () -> Long = System::currentTimeMillis) {
    private val counts = IntArray(OpKind.entries.size)

    @Volatile
    var lastRealActivityAt: Long = clock()
        private set

    @Volatile
    var listener: AdbActivityListener? = null

    fun inFlight(kind: OpKind): Int = synchronized(counts) { counts[kind.ordinal] }

    val criticalInFlight: Boolean get() = inFlight(OpKind.Critical) > 0

    /** A [OpKind.Critical] or [OpKind.Normal] command is running. */
    val realInFlight: Boolean get() = synchronized(counts) { counts[OpKind.Critical.ordinal] + counts[OpKind.Normal.ordinal] > 0 }

    internal suspend fun <T> track(kind: OpKind, block: suspend () -> T): T {
        begin(kind)
        try {
            return block()
        } finally {
            end(kind)
        }
    }

    private fun begin(kind: OpKind) {
        synchronized(counts) {
            counts[kind.ordinal]++
            if (kind != OpKind.Background) lastRealActivityAt = clock()
        }
        listener?.onOpStarted(kind)
    }

    private fun end(kind: OpKind) {
        synchronized(counts) {
            counts[kind.ordinal]--
            if (kind != OpKind.Background) lastRealActivityAt = clock()
        }
        listener?.onOpEnded(kind)
    }
}

/** Last time bytes moved on a channel, for [AdbClient.useChannel]'s stall timeout. */
internal class StallWatch(val limitMillis: Long, private val nanoTime: () -> Long = System::nanoTime) {
    @Volatile
    private var last = nanoTime()

    fun progressed() {
        last = nanoTime()
    }

    fun idleMillis(): Long = (nanoTime() - last) / 1_000_000
}

/** Reports every read or write that moved bytes to [watch]. */
private class ProgressChannel(private val inner: AdbChannel, private val watch: StallWatch) : AdbChannel {
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        inner.read(buffer, offset, length).also { if (it > 0) watch.progressed() }

    override fun write(buffer: ByteArray, offset: Int, length: Int) {
        inner.write(buffer, offset, length)
        watch.progressed()
    }

    override fun close() = inner.close()
}

/** [serial] is empty when the device does not expose one. */
data class DeviceIdentity(val model: String, val serial: String) {
    companion object {
        val MODEL = Regex("[A-Za-z0-9][A-Za-z0-9 ._+-]{0,63}")
        val SERIAL = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
    }
}

internal fun AdbChannel.readFully(limit: Int = ShellV2.MAX_OUTPUT_BYTES): ByteArray {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(8192)
    while (true) {
        val n = read(buf, 0, buf.size)
        if (n < 0) break
        out.write(buf, 0, n)
        if (out.size() > limit) throw AdbException.Protocol("Command output exceeds $limit bytes")
    }
    return out.toByteArray()
}

/** Decoder of the `shell,v2` framing: 1-byte id, 4-byte little-endian length, payload. */
internal object ShellV2 {
    const val MAX_OUTPUT_BYTES = 16 * 1024 * 1024
    const val HEADER_SIZE = 5
    const val ID_STDIN = 0
    private const val ID_STDOUT = 1
    private const val ID_STDERR = 2
    private const val ID_EXIT = 3

    fun readResult(channel: AdbChannel): ShellResult {
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        var exit: Int? = null
        val header = ByteArray(HEADER_SIZE)
        while (true) {
            if (!readExactly(channel, header, HEADER_SIZE)) break
            val id = header[0].toInt() and 0xff
            val length = (header[1].toInt() and 0xff) or
                ((header[2].toInt() and 0xff) shl 8) or
                ((header[3].toInt() and 0xff) shl 16) or
                ((header[4].toInt() and 0xff) shl 24)
            if (length < 0 || length > MAX_OUTPUT_BYTES) throw AdbException.Protocol("Bad shell packet length $length")
            val payload = ByteArray(length)
            if (!readExactly(channel, payload, length)) throw AdbException.Protocol("Truncated shell packet")
            when (id) {
                ID_STDOUT -> stdout.write(payload)
                ID_STDERR -> stderr.write(payload)
                ID_EXIT -> exit = if (length >= 1) payload[0].toInt() and 0xff else 0
                else -> Unit // stdin close, window size: not meaningful for output
            }
            if (stdout.size() + stderr.size() > MAX_OUTPUT_BYTES) {
                throw AdbException.Protocol("Command output exceeds $MAX_OUTPUT_BYTES bytes")
            }
            if (id == ID_EXIT) break
        }
        val code = exit ?: throw AdbException.Protocol("The shell ended without an exit status")
        // toString(String), not toString(Charset): the Charset overload is API 33 and minSdk is 31.
        return ShellResult(code, stdout.toString("UTF-8"), stderr.toString("UTF-8"))
    }

    /** Writes a packet header for [length] payload bytes of stream [id] at the start of [target]. */
    fun putHeader(target: ByteArray, id: Int, length: Int) {
        target[0] = id.toByte()
        target[1] = length.toByte()
        target[2] = (length shr 8).toByte()
        target[3] = (length shr 16).toByte()
        target[4] = (length shr 24).toByte()
    }

    /** Fills the first [count] bytes of [target]; false when the stream ended before the first byte. */
    private fun readExactly(channel: AdbChannel, target: ByteArray, count: Int): Boolean {
        var done = 0
        while (done < count) {
            val n = channel.read(target, done, count - done)
            if (n < 0) {
                if (done == 0) return false
                throw AdbException.Protocol("Stream ended inside a packet")
            }
            done += n
        }
        return true
    }
}

/** Exit-code wrapper for daemons without `shell,v2`. stderr is merged into stdout there. */
internal object LegacyShell {
    fun newMarker(): String = "__OPENSHM_EXIT_" + java.util.UUID.randomUUID().toString().replace("-", "").take(12) + "__"

    fun wrap(command: String, marker: String): String = "( $command ) 2>&1; echo \"$marker\$?\""

    fun parse(output: ByteArray, marker: String): ShellResult {
        val text = output.toString(Charsets.UTF_8)
        val at = text.lastIndexOf(marker)
        if (at < 0) throw AdbException.Protocol("The shell did not report an exit status")
        val code = text.substring(at + marker.length).trim().toIntOrNull()
            ?: throw AdbException.Protocol("Unreadable exit status")
        return ShellResult(code, text.substring(0, at), "")
    }
}

/**
 * Splits a UTF-8 byte stream into lines. Partial lines, and multibyte sequences cut by a read
 * boundary, are carried over to the next [feed]. A trailing `\r` is dropped from each line.
 */
internal class Utf8LineSplitter(private val onLine: (String) -> Unit) {
    private var pending = ByteArray(256)
    private var size = 0

    fun feed(bytes: ByteArray, offset: Int, length: Int) {
        // Splitting on the raw 0x0A byte is safe: it never occurs inside a UTF-8 multibyte sequence.
        for (i in offset until offset + length) {
            val b = bytes[i]
            if (b == NEWLINE) {
                emit()
            } else {
                if (size == pending.size) pending = pending.copyOf(size * 2)
                pending[size++] = b
            }
        }
    }

    /** Emits the trailing partial line, if any. */
    fun finish() {
        if (size > 0) emit()
    }

    private fun emit() {
        var end = size
        if (end > 0 && pending[end - 1] == CR) end--
        val line = String(pending, 0, end, Charsets.UTF_8)
        size = 0
        onLine(line)
    }

    private companion object {
        const val NEWLINE = '\n'.code.toByte()
        const val CR = '\r'.code.toByte()
    }
}
