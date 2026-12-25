package io.openshm.patcher.device

import android.content.Context
import io.openshm.patcher.adb.AdbActivityListener
import io.openshm.patcher.adb.AdbBackend
import io.openshm.patcher.adb.AdbClient
import io.openshm.patcher.adb.AdbDiscovery
import io.openshm.patcher.adb.AdbException
import io.openshm.patcher.adb.AdbPairing
import io.openshm.patcher.adb.AdbService
import io.openshm.patcher.adb.AdbServiceType
import io.openshm.patcher.adb.DeviceIdentity
import io.openshm.patcher.adb.LibAdbBackend
import io.openshm.patcher.adb.OpKind
import io.openshm.patcher.adb.SelfAdbSession
import io.openshm.patcher.adb.WrongDeviceReason
import java.io.IOException
import java.net.ConnectException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** Why a flow holds the watch link; shown on the Devices screen. */
enum class AdbPurpose { Detect, Pair, Build, Install, Revert, SelfTest, DevMode, DisableStock, Diagnostics }

/**
 * What LibreWrist remembers about the paired watch (plain addresses and identifiers, not secrets).
 * The real one is bound to the watch's key fingerprint (see [AdbDevices]); tests keep it in memory.
 */
interface WatchHostStore {
    var host: String?

    /**
     * The `adb-<serial>-` prefix of the watch's mDNS instance name, recorded when connecting. It lets
     * a reconnect find the watch again after it got a new address. Optional: without it only [host] counts.
     */
    var serialPrefix: String?
        get() = null
        set(@Suppress("UNUSED_PARAMETER") value) {}

    /** Serial the watch reported on its first connection after pairing; later connections must match it. */
    var serial: String?
        get() = null
        set(@Suppress("UNUSED_PARAMETER") value) {}

    var model: String?
        get() = null
        set(@Suppress("UNUSED_PARAMETER") value) {}

    /** Last real operation on the watch (keep-alive pings excluded). */
    var lastActivityAt: Long?
        get() = null
        set(@Suppress("UNUSED_PARAMETER") value) {}

    /** A new pairing with the watch at [host]: what was recorded about an earlier watch no longer applies. */
    fun paired(host: String) {
        this.host = host
        serialPrefix = null
        serial = null
        model = null
    }

    /** "Forget on this phone": nothing about the watch is kept. */
    fun clear() {
        host = null
        serialPrefix = null
        serial = null
        model = null
    }
}

/** Something that hands out the watch's [AdbClient] for one flow. */
interface WatchClientSource {
    suspend fun client(): AdbClient
}

/** The device's serial; [IOException] when it cannot be read, as no two unknown watches count as the same. */
internal suspend fun AdbClient.serialNumber(): String =
    shell("getprop ro.serialno").takeIf { it.isSuccess }?.stdout?.trim()?.ifEmpty { null }
        ?: throw IOException("the watch's serial cannot be read")

/**
 * Hands out [source]'s client only while it is the watch of the first call (or of the first after [startOver]);
 * another one paired meanwhile throws an [IOException]. The serial is read on the very client that is returned, so a
 * command sent on that client reaches the watch that was checked.
 */
internal class SameWatchClient(private val source: WatchClientSource) : WatchClientSource {
    /** The watch of that first call, or null before it. */
    @Volatile
    var serial: String? = null
        private set

    /** The next call may be for another watch: a new check of what is there starts. */
    fun startOver() {
        serial = null
    }

    override suspend fun client(): AdbClient {
        val client = source.client()
        val now = client.serialNumber()
        val first = serial ?: now.also { serial = it }
        if (now != first) throw IOException("another watch is connected")
        return client
    }
}

/** How the watch link stands, for the Devices screen. */
enum class WatchConnection { NotPaired, Idle, Connecting, Connected, NeedsPairing, WrongDevice, KeyUnreadable }

data class WatchLinkStatus(
    val connection: WatchConnection = WatchConnection.Idle,
    /** The flows holding the link right now. */
    val purposes: List<AdbPurpose> = emptyList(),
    /** An install, push or verification is running: the link is not closed under it. */
    val criticalBusy: Boolean = false,
    val connectedSince: Long? = null,
    /** Last real operation (pings excluded): in memory while connected, else what the store remembers. */
    val lastActivityAt: Long? = null,
    val wrongDevice: WrongDeviceReason? = null,
)

sealed interface DisconnectResult {
    data object Done : DisconnectResult
    data object NotConnected : DisconnectResult

    /** An install or another critical step is running; nothing was closed. */
    data class Busy(val purposes: List<AdbPurpose>) : DisconnectResult
}

/**
 * One flow's hold on the watch link. While at least one lease is held the link may stay connected;
 * when the last one is released, the connection closes as soon as no command runs on it. A lease that
 * sees no real command for [WatchLink.IDLE_MS] lets the connection close too (its next command
 * reconnects). A [pinned] lease (the build's keep-alive) keeps the connection open regardless.
 */
class WatchLease internal constructor(
    private val link: WatchLink,
    val purpose: AdbPurpose,
    pinned: Boolean,
) : WatchClientSource {
    @Volatile
    internal var pinned: Boolean = pinned

    @Volatile
    var isReleased: Boolean = false
        internal set

    /** The live connection, connecting (and verifying the watch) when there is none. */
    override suspend fun client(): AdbClient = link.clientFor(this)

    /** The live connection, or null; never connects. */
    fun clientIfConnected(): AdbClient? = if (isReleased) null else link.currentIfConnected()

    /** From now on the normal idle rule applies to this lease. */
    fun unpin() = link.unpin(this)

    fun release() = link.release(this)
}

/**
 * A lease taken on first use and given back by [release] (taken again by a later [client]). View
 * models hold one per flow, release it when the flow ends and [close] it in `onCleared`: after that
 * nothing takes a lease through it again, so a coroutine that outlives its view model cannot leak one.
 */
class WatchLeaseHolder(private val link: WatchLink, private val purpose: AdbPurpose) : WatchClientSource {
    private var lease: WatchLease? = null
    private var closed = false

    override suspend fun client(): AdbClient {
        currentCoroutineContext().ensureActive()
        return lease().client()
    }

    @Synchronized
    private fun lease(): WatchLease {
        if (closed) throw CancellationException("The watch lease holder was closed")
        return lease?.takeUnless { it.isReleased } ?: link.acquire(purpose).also { lease = it }
    }

    @Synchronized
    fun release() {
        lease?.release()
        lease = null
    }

    private var users = 0

    /**
     * Runs one flow action under the holder: the lease is released when the last running action ends
     * (also on failure or cancellation), so overlapping actions do not cut each other's link.
     */
    suspend fun <T> using(block: suspend () -> T): T {
        synchronized(this) {
            if (closed) throw CancellationException("The watch lease holder was closed")
            users++
        }
        try {
            return block()
        } finally {
            synchronized(this) {
                users--
                if (users == 0) release()
            }
        }
    }

    /** Releases the lease for good: later [client] calls throw [CancellationException]. Idempotent. */
    @Synchronized
    fun close() {
        closed = true
        release()
    }

    val isClosed: Boolean @Synchronized get() = closed
}

/**
 * The phone's ADB link to the watch: pairs, remembers the watch, and connects for the flows that hold
 * a [WatchLease]. The connect port changes every time Wireless debugging is toggled, and NsdManager
 * keeps stale announcements, so every announced port of the remembered host is tried and only refused
 * ones are skipped.
 *
 * Session policy:
 * - Connections exist only for leases. The last release closes it once no command runs.
 * - 15 minutes ([idleMillis]) without a real command close it; [OpKind.Background] commands (pings,
 *   heartbeats, checks) never count. It is never closed while a command other than a background one
 *   runs, nor while a pinned lease is held.
 * - Nothing here closes a connection someone else is using: [reportBroken] only drops an idle one.
 * - Every new connection is verified: never one of this phone's own addresses, and the device must
 *   say it is a watch and report the serial recorded at pairing ([WrongDeviceReason]). A mismatch
 *   closes it and shows [WatchConnection.WrongDevice]; nothing is re-paired silently.
 *
 * Android-free (backend, discovery, storage, clock and scope are injected) so JVM tests drive it with
 * fakes; [WatchLink.get] wires the real ones.
 */
open class WatchLink(
    private val backend: AdbBackend,
    private val connectServices: () -> Flow<List<AdbService>>,
    private val store: WatchHostStore,
    private val serviceTimeoutMillis: Long = SERVICE_TIMEOUT_MS,
    private val isOwnAddress: (String) -> Boolean = { false },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val now: () -> Long = System::currentTimeMillis,
    private val idleMillis: Long = IDLE_MS,
    /** False only for the debug fixed watch, which may be an emulator of another form factor. */
    private val requireWatch: Boolean = true,
) {
    private val connectMutex = Mutex()
    private val lock = Any()
    private var current: AdbClient? = null
    private var connectedSince: Long? = null
    private val leases = LinkedHashSet<WatchLease>()
    private var lastReal = 0L
    private var idleJob: Job? = null
    private var connecting = false
    private var problem: WatchConnection? = null
    private var wrongReason: WrongDeviceReason? = null

    private val _status = MutableStateFlow(WatchLinkStatus())
    val status: StateFlow<WatchLinkStatus> = _status.asStateFlow()

    init {
        publish()
    }

    val rememberedHost: String? get() = store.host

    /** The `adb-<serial>-` prefix recorded for the watch, if any (see [WatchHostStore.serialPrefix]). */
    val rememberedSerialPrefix: String? get() = store.serialPrefix

    /** Takes a lease for [purpose]; release it when the flow ends. */
    fun acquire(purpose: AdbPurpose, pinned: Boolean = false): WatchLease {
        val lease = WatchLease(this, purpose, pinned)
        synchronized(lock) { leases += lease }
        publish()
        return lease
    }

    /** Runs [block] under a lease for [purpose], released afterwards (also on failure or cancellation). */
    suspend fun <T> withLease(purpose: AdbPurpose, block: suspend (WatchLease) -> T): T {
        val lease = acquire(purpose)
        try {
            return block(lease)
        } finally {
            lease.release()
        }
    }

    /** A lazily taken lease for a view model (see [WatchLeaseHolder]). */
    fun holder(purpose: AdbPurpose): WatchLeaseHolder = WatchLeaseHolder(this, purpose)

    /**
     * Pairs with the watch's pairing service at [host]:[port] and remembers [host] as a new pairing.
     * Connecting is left to the caller's lease. This phone's own addresses are refused.
     *
     * Runs under the connect lock, so a connect to the previous watch cannot finish afterwards and
     * write its host or serial into the new record. The previous connection is never handed out again:
     * it is closed now, or, while a command still runs on it (a log stream), as soon as that ends.
     */
    open suspend fun pair(host: String, port: Int, code: String) {
        if (isOwnAddress(host)) throw AdbException.WrongDevice(WrongDeviceReason.OWN_ADDRESS)
        connectMutex.withLock {
            AdbPairing(backend).pair(host, port, code)
            synchronized(lock) {
                detachCurrentLocked()
                problem = null
                wrongReason = null
            }
            store.paired(host)
        }
        publish()
    }

    /** Closes the connection now (the user's "Disconnect"); pairing and keys stay. Refused during a critical step. */
    fun disconnect(): DisconnectResult {
        val result = synchronized(lock) {
            val c = current ?: return DisconnectResult.NotConnected
            if (c.activity.criticalInFlight) return DisconnectResult.Busy(purposesLocked())
            closeCurrentLocked()
            DisconnectResult.Done
        }
        publish()
        return result
    }

    /**
     * "Forget on this phone" for the record: closes the connection and forgets the watch. Refused
     * during a critical step. The caller deletes the key afterwards (see [AdbDevices]).
     */
    fun forgetPairing(): DisconnectResult {
        synchronized(lock) {
            current?.let { if (it.activity.criticalInFlight) return DisconnectResult.Busy(purposesLocked()) }
            closeCurrentLocked()
            problem = null
            wrongReason = null
        }
        store.clear()
        publish()
        return DisconnectResult.Done
    }

    /**
     * [client] looked dead to its user (a failed ping, an ended log stream). It is dropped only when
     * no real command runs on it; otherwise that command finds out by itself.
     */
    fun reportBroken(client: AdbClient) {
        synchronized(lock) {
            if (client !== current || client.activity.realInFlight) return
            closeCurrentLocked()
        }
        publish()
    }

    internal fun currentIfConnected(): AdbClient? = synchronized(lock) { current?.takeIf { it.isConnected } }

    internal suspend fun clientFor(lease: WatchLease): AdbClient {
        currentCoroutineContext().ensureActive()
        synchronized(lock) {
            check(lease in leases) { "The watch lease was already released" }
            current?.takeIf { it.isConnected }?.let { return it }
        }
        return connectMutex.withLock {
            synchronized(lock) {
                check(lease in leases) { "The watch lease was already released" }
                current?.takeIf { it.isConnected }?.let { return@withLock it }
                closeCurrentLocked()
            }
            val host = store.host ?: run {
                publish()
                throw AdbException.PairingRequired()
            }
            setConnecting(true)
            val client = try {
                connectToRemembered(host).also { verify(it) }
            } catch (e: CancellationException) {
                setConnecting(false)
                throw e
            } catch (e: AdbException.WrongDevice) {
                setProblem(WatchConnection.WrongDevice, e.reason)
                throw e
            } catch (e: AdbException.PairingRequired) {
                setProblem(WatchConnection.NeedsPairing)
                throw e
            } catch (e: AdbException.AuthenticationRejected) {
                setProblem(WatchConnection.NeedsPairing)
                throw e
            } catch (e: AdbException.IdentityUnreadable) {
                setProblem(WatchConnection.KeyUnreadable)
                throw e
            } catch (e: Exception) {
                setConnecting(false)
                throw e
            }
            synchronized(lock) {
                current = client
                connectedSince = now()
                lastReal = now()
                connecting = false
                problem = null
                wrongReason = null
                client.activity.listener = Listener(client)
            }
            maybeClose()
            scheduleIdle()
            publish()
            client
        }
    }

    internal fun release(lease: WatchLease) {
        synchronized(lock) {
            if (!leases.remove(lease)) return
            lease.isReleased = true
        }
        maybeClose()
        scheduleIdle()
        publish()
    }

    internal fun unpin(lease: WatchLease) {
        synchronized(lock) {
            if (!lease.pinned) return
            lease.pinned = false
            // The idle window starts now: the pinned time was a pending operation, not idleness.
            lastReal = maxOf(lastReal, now())
        }
        scheduleIdle()
        publish()
    }

    private inner class Listener(private val client: AdbClient) : AdbActivityListener {
        override fun onOpStarted(kind: OpKind) {
            if (kind != OpKind.Background) synchronized(lock) { if (current === client) lastReal = now() }
            publish()
        }

        override fun onOpEnded(kind: OpKind) {
            if (kind != OpKind.Background) synchronized(lock) { if (current === client) lastReal = now() }
            maybeClose()
            scheduleIdle()
            publish()
        }
    }

    /** No lease is left and no real command runs: close now. */
    private fun maybeClose() {
        synchronized(lock) {
            val c = current ?: return
            if (leases.isEmpty() && !c.activity.realInFlight) closeCurrentLocked()
        }
    }

    private fun scheduleIdle() {
        synchronized(lock) {
            idleJob?.cancel()
            idleJob = null
            val c = current ?: return
            // Rescheduled when the command ends or the lease is unpinned.
            if (c.activity.realInFlight || leases.any { it.pinned }) return
            val wait = (lastReal + idleMillis - now()).coerceAtLeast(0)
            idleJob = scope.launch {
                delay(wait)
                onIdleTimer(c)
            }
        }
    }

    private fun onIdleTimer(client: AdbClient) {
        val closed = synchronized(lock) {
            if (current !== client || client.activity.realInFlight || leases.any { it.pinned }) return
            if (leases.isEmpty() || now() - lastReal >= idleMillis) {
                closeCurrentLocked()
                true
            } else {
                false
            }
        }
        if (closed) publish() else scheduleIdle()
    }

    /**
     * Stops handing out [current]. Closed now when nothing real runs on it; otherwise the running
     * command finishes on it and the connection closes when the last one ends.
     */
    private fun detachCurrentLocked() {
        val c = current ?: return
        if (!c.activity.realInFlight) {
            closeCurrentLocked()
            return
        }
        c.activity.listener = object : AdbActivityListener {
            override fun onOpStarted(kind: OpKind) = Unit

            override fun onOpEnded(kind: OpKind) {
                if (!c.activity.realInFlight) runCatching { c.close() }
            }
        }
        current = null
        connectedSince = null
        idleJob?.cancel()
        idleJob = null
        // The command may have ended just before the listener was set.
        if (!c.activity.realInFlight) runCatching { c.close() }
    }

    private fun closeCurrentLocked() {
        val c = current ?: return
        c.activity.listener = null
        runCatching { c.close() }
        current = null
        connectedSince = null
        idleJob?.cancel()
        idleJob = null
        if (lastReal > 0 && store.lastActivityAt != lastReal) runCatching { store.lastActivityAt = lastReal }
    }

    private fun setConnecting(value: Boolean) {
        synchronized(lock) { connecting = value }
        publish()
    }

    private fun setProblem(value: WatchConnection, reason: WrongDeviceReason? = null) {
        synchronized(lock) {
            connecting = false
            problem = value
            wrongReason = reason
        }
        publish()
    }

    private fun purposesLocked(): List<AdbPurpose> = leases.map { it.purpose }.distinct()

    private fun publish() {
        val next = synchronized(lock) {
            val c = current
            val live = c?.isConnected == true
            val connection = when {
                live -> WatchConnection.Connected
                connecting -> WatchConnection.Connecting
                problem != null -> problem!!
                store.host == null -> WatchConnection.NotPaired
                else -> WatchConnection.Idle
            }
            WatchLinkStatus(
                connection = connection,
                purposes = purposesLocked(),
                criticalBusy = c?.activity?.criticalInFlight == true,
                connectedSince = if (live) connectedSince else null,
                lastActivityAt = if (live && lastReal > 0) lastReal else store.lastActivityAt,
                wrongDevice = wrongReason,
            )
        }
        _status.value = next
    }

    private suspend fun connectToRemembered(host: String): AdbClient {
        val tried = HashSet<Pair<String, Int>>()
        var refused: AdbException? = null
        var client: AdbClient? = null
        val prefix = store.serialPrefix
        val found = withTimeoutOrNull(serviceTimeoutMillis) {
            connectServices().firstOrNull { list ->
                for (service in candidates(list, host, prefix, isOwnAddress)) {
                    if (!tried.add(service.host to service.port)) continue
                    try {
                        client = AdbClient.connect(backend, service.host, service.port)
                        remember(service)
                        return@firstOrNull true
                    } catch (e: AdbException.ConnectionFailed) {
                        if (!isRefused(e)) throw e
                        refused = e
                    }
                }
                false
            }
        }
        if (found == null) {
            throw refused ?: AdbException.Discovery("The watch's Wireless debugging service was not found")
        }
        return checkNotNull(client)
    }

    /**
     * Checks that [client] reached the paired watch. Values that cannot be read do not count against
     * it; a readable mismatch closes it and throws [AdbException.WrongDevice]. The first connection
     * after pairing records the serial and model (trust on first use over the pairing).
     */
    private suspend fun verify(client: AdbClient) {
        val lines = try {
            client.shell(VERIFY_COMMAND, VERIFY_TIMEOUT_MS, OpKind.Background).takeIf { it.isSuccess }?.stdout?.lines()
        } catch (e: CancellationException) {
            runCatching { client.close() }
            throw e
        } catch (e: Exception) {
            null
        } ?: return
        val model = lines.getOrNull(0)?.trim()?.takeIf { DeviceIdentity.MODEL.matches(it) }
        val serial = lines.getOrNull(1)?.trim()?.takeIf { DeviceIdentity.SERIAL.matches(it) }
        val characteristics = lines.getOrNull(2)?.trim().orEmpty()
        // `pm has-feature` prints "true" or "false"; anything else (old pm, error text) is unreadable.
        val watchFeature = lines.getOrNull(3)?.trim()?.toBooleanStrictOrNull()
        val notWatchByProps = characteristics.isNotEmpty() && characteristics.split(',').none { it.trim() == "watch" }
        val expected = store.serial
        val reason = when {
            // Both signals must say "not a watch" when both are readable: a watch build with unusual
            // characteristics still declares the watch feature, so it is never refused for that alone.
            requireWatch && notWatchByProps && watchFeature != true -> WrongDeviceReason.NOT_A_WATCH
            serial != null && expected != null && serial != expected -> WrongDeviceReason.DIFFERENT_SERIAL
            else -> null
        }
        if (reason != null) {
            runCatching { client.close() }
            throw AdbException.WrongDevice(reason)
        }
        if (expected == null && serial != null) store.serial = serial
        if (model != null && store.model != model) store.model = model
    }

    /** Records the address and serial prefix of the service that worked. */
    private fun remember(service: AdbService) {
        if (store.host != service.host) store.host = service.host
        serialPrefixOf(service.name)?.let { if (store.serialPrefix != it) store.serialPrefix = it }
    }

    companion object {
        const val SERVICE_TIMEOUT_MS = 20_000L

        /** A connection with no real command for this long is closed (keep-alive pings do not count). */
        const val IDLE_MS = 15L * 60 * 1000

        /** Model, serial and form factor (build characteristics, then the watch feature) in one round trip, one value per line. */
        internal const val VERIFY_COMMAND =
            // `pm has-feature` exits 1 when the feature is missing; `; true` keeps the whole answer readable.
            "getprop ro.product.model; getprop ro.serialno; getprop ro.build.characteristics; pm has-feature android.hardware.type.watch; true"
        private const val VERIFY_TIMEOUT_MS = 10_000L

        @Volatile
        private var instance: WatchLink? = null

        fun get(context: Context): WatchLink = instance ?: synchronized(this) {
            instance ?: create(context.applicationContext).also { instance = it }
        }

        private fun create(context: Context): WatchLink {
            val store = AdbDevices.watchStore(context)
            // A fixed debug watch (see AdbDiscovery.fixedServices) counts as the paired one.
            val fixed = AdbDiscovery.fixedServices?.firstOrNull()
            if (fixed != null && store.host == null) {
                // Its emulator only accepts a key it already trusts; the record needs that key's fingerprint.
                AdbDevices.identities(context).watch.store.fingerprint()
                AdbDevices.invalidateFingerprints()
                store.host = fixed.host
            }
            val discovery = AdbDiscovery(context)
            return WatchLink(
                LibAdbBackend(AdbDevices.identities(context).watch),
                { discovery.discover(AdbServiceType.CONNECT) },
                store,
                isOwnAddress = SelfAdbSession.Companion::isOwnAddress,
                requireWatch = fixed == null,
            )
        }

        /**
         * The `adb-<serial>-` part of an mDNS instance name such as `adb-<serial>-<random>` (the random
         * suffix changes, the serial does not), or null for a name that does not look like one.
         */
        internal fun serialPrefixOf(instanceName: String): String? {
            if (!instanceName.startsWith("adb-")) return null
            val cut = instanceName.lastIndexOf('-')
            return if (cut > "adb-".length) instanceName.substring(0, cut + 1) else null
        }

        /**
         * The announced services to try for the watch at [host]: those at that address; only when there
         * are none, those whose instance name starts with the recorded [serialPrefix] (the watch got a
         * new address). This phone's own addresses ([isOwn]) are never a watch.
         */
        internal fun candidates(
            services: List<AdbService>,
            host: String,
            serialPrefix: String?,
            isOwn: (String) -> Boolean = { false },
        ): List<AdbService> {
            val others = services.filter { !isOwn(it.host) }
            val byHost = others.filter { it.host == host }
            if (byHost.isNotEmpty() || serialPrefix == null) return byHost
            return others.filter { it.name.startsWith(serialPrefix) }
        }

        /** True when the cause chain is a refused TCP connection (nothing listens on the port). */
        internal fun isRefused(t: Throwable): Boolean =
            generateSequence(t) { it.cause?.takeIf { c -> c !== it } }.take(8).any { it is ConnectException }
    }
}
