package io.openshm.patcher.adb

import java.lang.reflect.Modifier
import javax.net.ssl.SSLContext

/** Drops libadb's cached TLS context so the next TLS use builds one for the key it is given. */
interface TlsContextResetter {
    /** False when the reset is not possible (libadb's internals changed); then only one key works per process. */
    val available: Boolean

    fun reset()
}

/**
 * libadb-android 3.1.1 keeps ONE process-wide `SSLContext` (`SslUtils.sslContext`, a private static
 * field), built for the first key pair it sees and reused for every later pairing and connection,
 * whatever key they pass (upstream issue #32). Clearing that field makes the next TLS use build a
 * context for its own key. The field shape is pinned by `LibAdbReflectionContractTest`.
 */
internal object LibAdbSslContextResetter : TlsContextResetter {
    private const val CLASS = "io.github.muntashirakon.adb.SslUtils"
    private const val FIELD = "sslContext"

    private val sslField by lazy {
        runCatching {
            val f = Class.forName(CLASS, false, LibAdbSslContextResetter::class.java.classLoader).getDeclaredField(FIELD)
            check(Modifier.isStatic(f.modifiers) && !Modifier.isFinal(f.modifiers) && f.type == SSLContext::class.java)
            f.isAccessible = true
            f
        }.getOrNull()
    }

    override val available: Boolean get() = sslField != null

    override fun reset() {
        val f = sslField ?: throw AdbException.RestartRequired()
        synchronized(Class.forName(CLASS, false, LibAdbSslContextResetter::class.java.classLoader)) { f.set(null, null) }
    }
}

/**
 * Serializes libadb's TLS setups by key, so each pairing and connection presents the key it was
 * created for (see [LibAdbSslContextResetter]). Setups with the same key run concurrently; a setup
 * with another key waits until they are done, then the cached context is dropped and rebuilt for it.
 *
 * Only the step that fetches the context runs inside: the `PairingConnectionCtx` constructor and
 * `AdbConnection.connect` (the STLS upgrade happens inside it). An established connection keeps its
 * own SSL engine, so later resets do not affect it.
 *
 * Fail-safe: when the reset is not available, every setup must use the same key; a different one
 * throws [AdbException.RestartRequired] (the previous behaviour after a key reset), and
 * [isolationAvailable] tells the identity registry to keep one shared key for both devices.
 *
 * Residual (documented): a timed-out connect may leave libadb's reader thread running; if it fetches
 * the context later it can cache the old key again. After any failed setup the context is treated as
 * unknown and dropped before the next one, which narrows that window but cannot close it.
 */
class LibAdbTlsGate(
    private val resetter: TlsContextResetter,
    private val waitMillis: Long = WAIT_MS,
) {
    private val lock = Object()

    /** Fingerprint of the key the cached context was (or is being) built for; null when nothing is cached. */
    private var cached: String? = null
    private var unknown = false
    private var holders = 0
    private var resets = 0

    val isolationAvailable: Boolean get() = resetter.available

    /** How often the cached context was dropped. For tests and diagnostics. */
    val resetCount: Int get() = synchronized(lock) { resets }

    /** Runs blocking [block] with libadb's TLS context built for the key with [fingerprint]. */
    fun <T> with(fingerprint: String, block: () -> T): T {
        enter(fingerprint)
        var ok = false
        try {
            return block().also { ok = true }
        } finally {
            exit(ok)
        }
    }

    private fun enter(fingerprint: String) = synchronized(lock) {
        val deadline = System.nanoTime() + waitMillis * 1_000_000
        while (holders > 0 && cached != fingerprint) {
            val left = (deadline - System.nanoTime()) / 1_000_000
            if (left <= 0) throw AdbException.Timeout("waiting for another ADB connection to finish its setup")
            lock.wait(left)
        }
        if (holders == 0) {
            val switching = cached != null && cached != fingerprint
            if (switching || (unknown && resetter.available)) {
                if (!resetter.available) throw AdbException.RestartRequired()
                resetter.reset()
                resets++
            }
            unknown = false
            cached = fingerprint
        }
        holders++
    }

    private fun exit(ok: Boolean) = synchronized(lock) {
        holders--
        if (!ok) unknown = true
        lock.notifyAll()
    }

    companion object {
        const val WAIT_MS = 40_000L

        /** The gate of this process, over libadb's real cached context. */
        val process: LibAdbTlsGate by lazy { LibAdbTlsGate(LibAdbSslContextResetter) }
    }
}
