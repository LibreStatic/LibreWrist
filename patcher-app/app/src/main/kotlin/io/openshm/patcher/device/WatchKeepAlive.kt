package io.openshm.patcher.device

import android.content.Context
import android.util.Log
import io.openshm.patcher.adb.AdbException
import io.openshm.patcher.adb.OpKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/** What the keep-alive needs from the watch link; the real one is [WatchLink], tests use a fake. */
interface KeepAliveLink {
    /** A watch was paired (its host is remembered). */
    val isPaired: Boolean

    /** Takes a lease for the keep-alive. [pinned]: a pending operation needs the link, so idleness does not close it. */
    fun begin(purpose: AdbPurpose, pinned: Boolean): KeepAliveHold
}

/** One keep-alive run's lease on the link. */
interface KeepAliveHold {
    /** The pending operation is over: from now on the link's normal idle rule applies. */
    fun unpin()

    /** Gives the lease back. Idempotent. */
    fun end()

    /** A real command runs on the link; a ping now would only compete with it. */
    val busy: Boolean

    /** A connection is open. */
    val connected: Boolean

    /** Runs a trivial background command over the live link; throws when the link is dead. */
    suspend fun ping()

    /** Drops the dead link (only if nobody uses it) and connects again; throws when the watch cannot be reached. */
    suspend fun reconnect()

    /** Drops the dead link if nobody uses it, without connecting again. */
    fun dropBroken()
}

internal class AdbKeepAliveLink(private val link: WatchLink) : KeepAliveLink {
    override val isPaired: Boolean get() = link.rememberedHost != null

    override fun begin(purpose: AdbPurpose, pinned: Boolean): KeepAliveHold = Hold(link, link.acquire(purpose, pinned))

    private class Hold(private val link: WatchLink, private val lease: WatchLease) : KeepAliveHold {
        override fun unpin() = lease.unpin()

        override fun end() = lease.release()

        override val busy: Boolean get() = lease.clientIfConnected()?.activity?.realInFlight == true

        override val connected: Boolean get() = lease.clientIfConnected() != null

        override suspend fun ping() {
            val client = lease.clientIfConnected() ?: throw AdbException.NotConnected()
            // A half-open TCP link can block a read for a long time; treat a slow answer as dead.
            withTimeout(PING_TIMEOUT_MS) { client.shell("echo", kind = OpKind.Background).requireSuccess("echo") }
        }

        override suspend fun reconnect() {
            dropBroken()
            lease.client()
        }

        override fun dropBroken() {
            lease.clientIfConnected()?.let(link::reportBroken)
        }
    }

    private companion object {
        const val PING_TIMEOUT_MS = 20_000L
    }
}

/**
 * Keeps the Wireless debugging link to the watch alive while the phone is busy with something long:
 * the watch drops an idle adbd, and a connection that sat unused for 15+ minutes was gone by the time
 * the install needed it. Every [intervalMillis] a trivial background command is sent (it never counts
 * as activity), skipped while a real command runs.
 *
 * During the build the keep-alive holds a pinned lease: the pending install needs the link, so it
 * reconnects when a ping fails. After the build ([stopAfter]) the lease is unpinned: the link's normal
 * 15-minute idle rule applies, a dead link is not re-established, and the keep-alive ends once the link
 * closed or the deadline passed. Other flows (the revert) use an unpinned keep-alive from the start.
 *
 * Never throws. Logs only short, non-secret messages through [log]. Scheduling uses [scope]'s
 * dispatcher and [now], so tests drive it with virtual time.
 */
class WatchKeepAlive(
    private val link: KeepAliveLink,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
    private val intervalMillis: Long = INTERVAL_MS,
    private val log: (String) -> Unit = {},
) {
    private var job: Job? = null
    private var hold: KeepAliveHold? = null
    private var deadline: Long = Long.MAX_VALUE

    @Volatile
    private var pinned = false

    val isRunning: Boolean @Synchronized get() = job?.isActive == true

    /** Starts pinging (no-op when already running or when no watch is paired). */
    @Synchronized
    fun start(purpose: AdbPurpose = AdbPurpose.Build, pinned: Boolean = false) {
        if (job?.isActive == true || !link.isPaired) return
        deadline = Long.MAX_VALUE
        this.pinned = pinned
        val run = link.begin(purpose, pinned)
        hold = run
        job = scope.launch { loop(run) }.also { it.invokeOnCompletion { run.end() } }
    }

    /** The pending operation finished: unpinned from now on, and stops by itself [millis] from now at the latest. */
    @Synchronized
    fun stopAfter(millis: Long) {
        deadline = now() + millis
        pinned = false
        hold?.unpin()
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
        hold?.end()
        hold = null
    }

    private suspend fun loop(run: KeepAliveHold) {
        while (scope.isActive) {
            delay(intervalMillis)
            if (now() >= deadline || !link.isPaired) break
            if (!tick(run)) break
        }
        log("keep-alive ended")
    }

    /** False when the keep-alive has nothing left to keep. */
    private suspend fun tick(link: KeepAliveHold): Boolean {
        if (link.busy) return true
        if (!link.connected) {
            if (!pinned) return false
            reconnect(link, "link is down")
            return true
        }
        try {
            link.ping()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (pinned) {
                reconnect(link, "ping failed (${e.javaClass.simpleName})")
            } else {
                log("keep-alive ping failed (${e.javaClass.simpleName}); letting the link go")
                link.dropBroken()
                return false
            }
        }
        return true
    }

    private suspend fun reconnect(link: KeepAliveHold, why: String) {
        log("keep-alive $why; reconnecting")
        try {
            link.reconnect()
            log("keep-alive reconnected")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log("keep-alive reconnect failed (${e.javaClass.simpleName})")
        }
    }

    companion object {
        const val INTERVAL_MS = 60_000L

        /**
         * How long the keep-alive outlives a finished build at most, waiting for the watch install. The
         * link's own idle rule (15 minutes without a real command) normally ends it first.
         */
        const val AFTER_BUILD_MS = WatchLink.IDLE_MS

        @Volatile
        private var instance: WatchKeepAlive? = null

        /**
         * The process-wide keep-alive. It is not tied to a service: after the build it lives as long as
         * the app process does (at most [AFTER_BUILD_MS], or until the watch install finishes).
         */
        fun get(context: Context): WatchKeepAlive = instance ?: synchronized(this) {
            instance ?: WatchKeepAlive(
                AdbKeepAliveLink(WatchLink.get(context)),
                CoroutineScope(SupervisorJob() + Dispatchers.IO),
                log = { Log.i("WatchKeepAlive", it) },
            ).also { instance = it }
        }
    }
}
