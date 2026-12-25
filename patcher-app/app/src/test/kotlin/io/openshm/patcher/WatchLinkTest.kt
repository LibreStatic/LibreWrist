package io.openshm.patcher

import io.openshm.patcher.adb.AbortScope
import io.openshm.patcher.adb.AdbBackend
import io.openshm.patcher.adb.AdbChannel
import io.openshm.patcher.adb.AdbException
import io.openshm.patcher.adb.AdbService
import io.openshm.patcher.adb.AdbServiceType
import io.openshm.patcher.adb.AdbTransport
import io.openshm.patcher.adb.OpKind
import io.openshm.patcher.adb.PairingFailure
import io.openshm.patcher.adb.WrongDeviceReason
import io.openshm.patcher.device.AdbPurpose
import io.openshm.patcher.device.AdbWatchDevice
import io.openshm.patcher.device.DisconnectResult
import io.openshm.patcher.device.PackageKind
import io.openshm.patcher.device.SameWatchClient
import io.openshm.patcher.device.WatchConnection
import io.openshm.patcher.device.WatchHostStore
import io.openshm.patcher.device.WatchLink
import java.io.ByteArrayOutputStream
import java.net.ConnectException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Device properties answered to the link's verification command, one per line (model, serial, characteristics, watch feature). */
private const val WATCH_PROPS = "SM-R910\nR5CT123ABC\nnosdcard,watch\ntrue\n"

private class FakeWatchBackend(
    private val refusedPorts: Set<Int> = emptySet(),
    private val pairError: Throwable? = null,
    /** Answer to the verification command; null: the command fails (properties unreadable). */
    var props: String? = null,
) : AdbBackend {
    val connects = mutableListOf<Pair<String, Int>>()
    val pairs = mutableListOf<Triple<String, Int, String>>()
    val transports = mutableListOf<FakeWatchTransport>()

    /** Serial the next connection reports to a plain `getprop`; null: unreadable. */
    @Volatile
    var serial: String? = "R5CT123ABC"

    /** Scripted answers by command: standard output and exit code. */
    val answers = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Int>>()

    /** Commands named `block` wait until this is set (or their channel is closed). */
    @Volatile
    var released = false

    override fun pair(host: String, port: Int, code: String, abort: AbortScope) {
        pairs += Triple(host, port, code)
        pairError?.let { throw it }
    }

    /** When set, a connect waits for it (an in-flight connect). */
    @Volatile
    var connectGate: java.util.concurrent.CountDownLatch? = null

    override fun connect(host: String, port: Int, timeoutMillis: Long, abort: AbortScope): AdbTransport {
        synchronized(this) { connects += host to port }
        connectGate?.await(5, java.util.concurrent.TimeUnit.SECONDS)
        if (port in refusedPorts) throw ConnectException("Connection refused")
        return FakeWatchTransport(this).also { synchronized(this) { transports += it } }
    }
}

private class FakeWatchTransport(private val backend: FakeWatchBackend) : AdbTransport {
    @Volatile
    override var isConnected = true
    val commands = java.util.Collections.synchronizedList(mutableListOf<String>())
    private val serial = backend.serial

    override fun open(destination: String): AdbChannel {
        if (!destination.startsWith("shell,v2,raw:")) throw ConnectException("not scripted")
        val command = destination.removePrefix("shell,v2,raw:")
        commands += command
        return when (command) {
            WatchLink.VERIFY_COMMAND -> backend.props?.let { channel(frames(it, 0)) } ?: channel(frames("", 1))
            "getprop ro.serialno" -> serial?.let { channel(frames("$it\n", 0)) } ?: channel(frames("", 0))
            "block" -> channel(frames("done", 0), blocking = true)
            else -> backend.answers[command].let { channel(frames(it?.first ?: "ok", it?.second ?: 0)) }
        }
    }

    override fun close() {
        isConnected = false
    }

    private fun frames(stdout: String, exit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        fun frame(id: Int, payload: ByteArray) {
            out.write(id)
            for (shift in 0..24 step 8) out.write((payload.size shr shift) and 0xff)
            out.write(payload)
        }
        if (stdout.isNotEmpty()) frame(1, stdout.toByteArray())
        frame(3, byteArrayOf(exit.toByte()))
        return out.toByteArray()
    }

    private fun channel(input: ByteArray, blocking: Boolean = false) = object : AdbChannel {
        var pos = 0

        @Volatile
        var closed = false

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            while (blocking && !backend.released && !closed && isConnected) Thread.sleep(5)
            if (closed) throw java.io.IOException("closed")
            if (pos >= input.size) return -1
            val n = minOf(length, input.size - pos)
            System.arraycopy(input, pos, buffer, offset, n)
            pos += n
            return n
        }

        override fun write(buffer: ByteArray, offset: Int, length: Int) {}

        override fun close() {
            closed = true
        }
    }
}

private class MemoryHostStore(
    override var host: String? = null,
    override var serialPrefix: String? = null,
    override var serial: String? = null,
) : WatchHostStore {
    override var model: String? = null
    override var lastActivityAt: Long? = null
}

private fun connectService(host: String, port: Int, name: String = "adb-$port") =
    AdbService(name, host, port, AdbServiceType.CONNECT)

private suspend fun waitUntil(timeoutMillis: Long = 3_000, condition: () -> Boolean) {
    val end = System.currentTimeMillis() + timeoutMillis
    while (!condition()) {
        if (System.currentTimeMillis() > end) fail("condition not met within $timeoutMillis ms")
        delay(10)
    }
}

/**
 * The link's lifetime rules run on real (short) time: its idle timer lives on its own scope, and the
 * commands run on IO threads, which virtual time cannot drive.
 */
class WatchLinkTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun link(
        backend: FakeWatchBackend,
        store: WatchHostStore,
        services: List<AdbService>,
        timeoutMillis: Long = 300,
        idleMillis: Long = WatchLink.IDLE_MS,
        isOwnAddress: (String) -> Boolean = { false },
        requireWatch: Boolean = true,
    ) = WatchLink(
        backend,
        { flowOf(services) },
        store,
        timeoutMillis,
        isOwnAddress = isOwnAddress,
        scope = scope,
        idleMillis = idleMillis,
        requireWatch = requireWatch,
    )

    private val watch = listOf(connectService("192.0.2.9", 42000, "adb-R5CT123ABC-aaa"))

    @Test
    fun staleRefusedPortIsSkippedAndTheLiveOneUsed() = runBlocking {
        val backend = FakeWatchBackend(refusedPorts = setOf(40001))
        val l = link(backend, MemoryHostStore("192.0.2.9"), listOf(connectService("192.0.2.9", 40001), connectService("192.0.2.9", 40002)))
        val client = l.withLease(AdbPurpose.Detect) { it.client().also { c -> assertTrue(c.isConnected) } }
        assertEquals(listOf("192.0.2.9" to 40001, "192.0.2.9" to 40002), backend.connects)
        assertFalse("the last release closes the connection", client.isConnected)
    }

    @Test
    fun servicesOfOtherHostsAreNeverDialled() = runBlocking {
        val backend = FakeWatchBackend()
        val l = link(backend, MemoryHostStore("192.0.2.9"), listOf(connectService("192.0.2.77", 41000), connectService("192.0.2.9", 42000)))
        l.withLease(AdbPurpose.Detect) { it.client() }
        assertEquals(listOf("192.0.2.9" to 42000), backend.connects)
    }

    @Test
    fun noServiceForTheHostIsAnError() = runBlocking {
        val backend = FakeWatchBackend()
        val l = link(backend, MemoryHostStore("192.0.2.9"), listOf(connectService("192.0.2.77", 41000)))
        try {
            l.withLease(AdbPurpose.Detect) { it.client() }
            fail("expected an error")
        } catch (e: AdbException.Discovery) {
            assertTrue(backend.connects.isEmpty())
        }
    }

    @Test
    fun onlyRefusedPortsReportsTheRefusal() = runBlocking {
        val backend = FakeWatchBackend(refusedPorts = setOf(40001))
        val l = link(backend, MemoryHostStore("192.0.2.9"), listOf(connectService("192.0.2.9", 40001)))
        try {
            l.withLease(AdbPurpose.Detect) { it.client() }
            fail("expected an error")
        } catch (e: AdbException.ConnectionFailed) {
            assertEquals(1, backend.connects.size)
        }
    }

    @Test
    fun withoutAPairedWatchThePairingIsRequired() = runBlocking {
        val l = link(FakeWatchBackend(), MemoryHostStore(null), emptyList())
        assertEquals(WatchConnection.NotPaired, l.status.value.connection)
        try {
            l.withLease(AdbPurpose.Detect) { it.client() }
            fail("expected an error")
        } catch (e: AdbException.PairingRequired) {
        }
    }

    @Test
    fun aLiveClientIsSharedByLeasesAndADroppedOneReplaced() = runBlocking {
        val backend = FakeWatchBackend()
        val l = link(backend, MemoryHostStore("192.0.2.9"), watch)
        val a = l.acquire(AdbPurpose.Install)
        val b = l.acquire(AdbPurpose.Diagnostics)
        val first = a.client()
        assertSame(first, b.client())
        assertEquals(1, backend.connects.size)
        assertEquals(listOf(AdbPurpose.Install, AdbPurpose.Diagnostics), l.status.value.purposes)
        backend.transports.single().close()
        val second = a.client()
        assertFalse(first === second)
        assertEquals(2, backend.connects.size)
        a.release()
        b.release()
    }

    @Test
    fun aReleasedLeaseCannotConnect() = runBlocking {
        val l = link(FakeWatchBackend(), MemoryHostStore("192.0.2.9"), watch)
        val lease = l.acquire(AdbPurpose.SelfTest)
        lease.release()
        lease.release() // idempotent
        try {
            lease.client()
            fail("expected an error")
        } catch (e: IllegalStateException) {
        }
    }

    @Test
    fun pairRemembersTheHostWithoutConnecting() = runBlocking {
        val backend = FakeWatchBackend()
        val store = MemoryHostStore(serial = "OLDWATCH1")
        val l = link(backend, store, watch)
        l.pair("192.0.2.9", 37115, "123456")
        assertEquals(listOf(Triple("192.0.2.9", 37115, "123456")), backend.pairs)
        assertEquals("192.0.2.9", store.host)
        assertNull("a new pairing forgets the earlier watch's serial", store.serial)
        assertTrue(backend.connects.isEmpty())
        assertEquals(WatchConnection.Idle, l.status.value.connection)
    }

    @Test
    fun pairRefusesThePhonesOwnAddress() = runBlocking {
        val backend = FakeWatchBackend()
        val store = MemoryHostStore()
        val l = link(backend, store, emptyList(), isOwnAddress = { it == "192.0.2.5" })
        try {
            l.pair("192.0.2.5", 37115, "123456")
            fail("expected an error")
        } catch (e: AdbException.WrongDevice) {
            assertEquals(WrongDeviceReason.OWN_ADDRESS, e.reason)
        }
        assertTrue(backend.pairs.isEmpty())
        assertNull(store.host)
    }

    @Test
    fun aFailedPairingRemembersNothing() = runBlocking {
        val backend = FakeWatchBackend(pairError = RuntimeException("Exchanging message wasn't successful"))
        val store = MemoryHostStore()
        val l = link(backend, store, emptyList())
        try {
            l.pair("192.0.2.9", 37115, "123456")
            fail("expected an error")
        } catch (e: AdbException.Pairing) {
            assertEquals(PairingFailure.WRONG_CODE, e.reason)
        }
        assertNull(store.host)
    }

    @Test
    fun serialPrefixIsTheInstanceNameWithoutTheRandomSuffix() {
        assertEquals("adb-R5CT123-", WatchLink.serialPrefixOf("adb-R5CT123-aBc9Xz"))
        assertNull(WatchLink.serialPrefixOf("adb-9999"))
        assertNull(WatchLink.serialPrefixOf("something-else-abc"))
        assertNull(WatchLink.serialPrefixOf(""))
    }

    @Test
    fun candidatesPreferTheRememberedHostAndFallBackToTheSerialPrefix() {
        val sameIp = connectService("192.0.2.9", 40001, "adb-R5CT123-aaa")
        val moved = connectService("192.0.2.50", 40002, "adb-R5CT123-bbb")
        val other = connectService("192.0.2.60", 40003, "adb-OTHER99-ccc")
        assertEquals(listOf(sameIp), WatchLink.candidates(listOf(moved, sameIp, other), "192.0.2.9", "adb-R5CT123-"))
        assertEquals(listOf(moved), WatchLink.candidates(listOf(moved, other), "192.0.2.9", "adb-R5CT123-"))
        assertTrue(WatchLink.candidates(listOf(moved, other), "192.0.2.9", null).isEmpty())
        assertTrue(WatchLink.candidates(listOf(other), "192.0.2.9", "adb-R5CT123-").isEmpty())
    }

    @Test
    fun candidatesNeverIncludeThePhonesOwnAddresses() {
        val own = connectService("192.0.2.5", 40001, "adb-R5CT123-aaa")
        val moved = connectService("192.0.2.50", 40002, "adb-R5CT123-bbb")
        val isOwn = { host: String -> host == "192.0.2.5" }
        assertTrue(WatchLink.candidates(listOf(own), "192.0.2.5", null, isOwn).isEmpty())
        assertEquals(listOf(moved), WatchLink.candidates(listOf(own, moved), "192.0.2.9", "adb-R5CT123-", isOwn))
    }

    @Test
    fun networkChangeFindsTheWatchBySerialAndUpdatesTheStore() = runBlocking {
        val backend = FakeWatchBackend()
        val store = MemoryHostStore("192.0.2.9", "adb-R5CT123-")
        val l = link(backend, store, listOf(connectService("192.0.2.50", 40002, "adb-R5CT123-zzz")))
        l.withLease(AdbPurpose.Install) { assertTrue(it.client().isConnected) }
        assertEquals(listOf("192.0.2.50" to 40002), backend.connects)
        assertEquals("192.0.2.50", store.host)
    }

    @Test
    fun connectingRecordsTheSerialPrefix() = runBlocking {
        val store = MemoryHostStore("192.0.2.9")
        link(FakeWatchBackend(), store, listOf(connectService("192.0.2.9", 40001, "adb-R5CT123-aaa"))).withLease(AdbPurpose.Detect) { it.client() }
        assertEquals("adb-R5CT123-", store.serialPrefix)
    }

    @Test
    fun firstConnectionRecordsSerialAndModelAndAnAuthorizedReconnectMatchesThem() = runBlocking {
        val backend = FakeWatchBackend(props = WATCH_PROPS)
        val store = MemoryHostStore("192.0.2.9")
        val l = link(backend, store, watch)
        l.withLease(AdbPurpose.Pair) { it.client() }
        assertEquals("R5CT123ABC", store.serial)
        assertEquals("SM-R910", store.model)
        assertEquals(WatchConnection.Idle, l.status.value.connection)
        // Later: same watch, same key, no new pairing.
        l.withLease(AdbPurpose.Install) { assertTrue(it.client().isConnected) }
        assertEquals(2, backend.connects.size)
        assertTrue(backend.pairs.isEmpty())
        assertEquals("R5CT123ABC", store.serial)
    }

    @Test
    fun aReplacedWatchIsRefusedAsTheWrongDevice() = runBlocking {
        val backend = FakeWatchBackend(props = "SM-R920\nNEWWATCH99\nwatch\n")
        val store = MemoryHostStore("192.0.2.9", serial = "R5CT123ABC")
        val l = link(backend, store, watch)
        try {
            l.withLease(AdbPurpose.Install) { it.client() }
            fail("expected an error")
        } catch (e: AdbException.WrongDevice) {
            assertEquals(WrongDeviceReason.DIFFERENT_SERIAL, e.reason)
        }
        assertFalse(backend.transports.single().isConnected)
        assertEquals(WatchConnection.WrongDevice, l.status.value.connection)
        assertEquals(WrongDeviceReason.DIFFERENT_SERIAL, l.status.value.wrongDevice)
        assertEquals("nothing is re-recorded silently", "R5CT123ABC", store.serial)
        assertTrue(backend.pairs.isEmpty())
    }

    @Test
    fun aDeviceThatIsNotAWatchIsRefused() = runBlocking {
        val backend = FakeWatchBackend(props = "Pixel 8\nPHONE12345\nnosdcard\n")
        val l = link(backend, MemoryHostStore("192.0.2.9"), watch)
        try {
            l.withLease(AdbPurpose.Install) { it.client() }
            fail("expected an error")
        } catch (e: AdbException.WrongDevice) {
            assertEquals(WrongDeviceReason.NOT_A_WATCH, e.reason)
        }
        assertFalse(backend.transports.single().isConnected)
        // The debug fixed watch (an emulator) is exempt from the form-factor check.
        val relaxed = link(backend, MemoryHostStore("192.0.2.9"), watch, requireWatch = false)
        relaxed.withLease(AdbPurpose.Install) { assertTrue(it.client().isConnected) }
    }

    @Test
    fun aWatchWithUnusualCharacteristicsIsAcceptedThroughItsFeature() = runBlocking {
        val backend = FakeWatchBackend(props = "SM-R910\nR5CT123ABC\nnosdcard\ntrue\n")
        val l = link(backend, MemoryHostStore("192.0.2.9"), watch)
        l.withLease(AdbPurpose.Install) { assertTrue(it.client().isConnected) }
    }

    @Test
    fun aPhoneThatDeniesTheWatchFeatureIsRefused() = runBlocking {
        val backend = FakeWatchBackend(props = "Pixel 8\nPHONE12345\nnosdcard\nfalse\n")
        val l = link(backend, MemoryHostStore("192.0.2.9"), watch)
        try {
            l.withLease(AdbPurpose.Install) { it.client() }
            fail("expected an error")
        } catch (e: AdbException.WrongDevice) {
            assertEquals(WrongDeviceReason.NOT_A_WATCH, e.reason)
        }
    }

    @Test
    fun unreadablePropertiesDoNotCountAgainstTheWatch() = runBlocking {
        val backend = FakeWatchBackend(props = null)
        val store = MemoryHostStore("192.0.2.9", serial = "R5CT123ABC")
        link(backend, store, watch).withLease(AdbPurpose.Install) { assertTrue(it.client().isConnected) }
        assertEquals("R5CT123ABC", store.serial)
    }

    @Test
    fun anAuthenticationRejectionShowsThatPairingIsNeeded() = runBlocking {
        val backend = object : AdbBackend {
            override fun pair(host: String, port: Int, code: String, abort: AbortScope) = Unit
            override fun connect(host: String, port: Int, timeoutMillis: Long, abort: AbortScope): AdbTransport =
                throw AdbException.AuthenticationRejected()
        }
        val l = WatchLink(backend, { flowOf(watch) }, MemoryHostStore("192.0.2.9"), 300, scope = scope)
        try {
            l.withLease(AdbPurpose.Install) { it.client() }
            fail("expected an error")
        } catch (e: AdbException) {
        }
        assertEquals(WatchConnection.NeedsPairing, l.status.value.connection)
    }

    @Test
    fun releasingTheLastLeaseWaitsForTheRunningCommand() = runBlocking {
        val backend = FakeWatchBackend()
        val l = link(backend, MemoryHostStore("192.0.2.9"), watch)
        val lease = l.acquire(AdbPurpose.Install)
        val client = lease.client()
        val running = async(Dispatchers.Default) { client.shell("block", kind = OpKind.Critical) }
        waitUntil { client.activity.criticalInFlight }
        assertTrue(l.status.value.criticalBusy)
        lease.release()
        assertTrue("never closed under a critical command", client.isConnected)
        backend.released = true
        assertEquals("done", running.await().stdout)
        waitUntil { !client.isConnected }
        assertEquals(WatchConnection.Idle, l.status.value.connection)
        assertTrue(l.status.value.purposes.isEmpty())
    }

    @Test
    fun idleExpiryIgnoresPingsAndTheNextCommandReconnects() = runBlocking {
        val backend = FakeWatchBackend()
        val store = MemoryHostStore("192.0.2.9")
        val l = link(backend, store, watch, idleMillis = 300)
        val lease = l.acquire(AdbPurpose.Diagnostics)
        val client = lease.client()
        client.shell("real") // real activity
        val started = System.currentTimeMillis()
        // Keep-alive style pings every 50 ms must not keep the link up.
        val pinger = launch(Dispatchers.Default) {
            while (true) {
                runCatching { client.shell("echo", kind = OpKind.Background) }
                delay(50)
            }
        }
        waitUntil { !client.isConnected }
        pinger.cancelAndJoin()
        assertTrue(System.currentTimeMillis() - started >= 250)
        assertEquals(WatchConnection.Idle, l.status.value.connection)
        assertTrue("the last real activity is remembered", store.lastActivityAt != null)
        // The lease survives the idle close; its next command connects again.
        assertTrue(lease.client().isConnected)
        assertEquals(2, backend.connects.size)
        lease.release()
    }

    @Test
    fun realCommandsKeepTheLinkUp() = runBlocking {
        val backend = FakeWatchBackend()
        val l = link(backend, MemoryHostStore("192.0.2.9"), watch, idleMillis = 300)
        val lease = l.acquire(AdbPurpose.SelfTest)
        val client = lease.client()
        repeat(8) {
            client.shell("real")
            delay(100)
        }
        assertTrue(client.isConnected)
        assertEquals(1, backend.connects.size)
        lease.release()
        assertFalse(client.isConnected)
    }

    @Test
    fun aLongCriticalCommandIsNotInterruptedByTheIdleRule() = runBlocking {
        val backend = FakeWatchBackend()
        val l = link(backend, MemoryHostStore("192.0.2.9"), watch, idleMillis = 150)
        val lease = l.acquire(AdbPurpose.Install)
        val client = lease.client()
        val running = async(Dispatchers.Default) { client.shell("block", 10_000, OpKind.Critical) }
        delay(600) // four idle windows
        assertTrue(client.isConnected)
        assertEquals(DisconnectResult.Busy(listOf(AdbPurpose.Install)), l.disconnect())
        assertEquals(DisconnectResult.Busy(listOf(AdbPurpose.Install)), l.forgetPairing())
        l.reportBroken(client) // a failed ping elsewhere must not drop it either
        assertTrue(client.isConnected)
        backend.released = true
        running.await()
        // Once it ended, the normal idle rule applies again.
        waitUntil { !client.isConnected }
        lease.release()
    }

    @Test
    fun aPinnedLeaseKeepsTheLinkUntilUnpinned() = runBlocking {
        val backend = FakeWatchBackend()
        val l = link(backend, MemoryHostStore("192.0.2.9"), watch, idleMillis = 150)
        val pinned = l.acquire(AdbPurpose.Build, pinned = true)
        val client = pinned.client()
        delay(500)
        assertTrue(client.isConnected)
        pinned.unpin()
        waitUntil { !client.isConnected }
        pinned.release()
    }

    @Test
    fun disconnectClosesAnIdleLinkAndKeepsThePairing() = runBlocking {
        val backend = FakeWatchBackend()
        val store = MemoryHostStore("192.0.2.9")
        val l = link(backend, store, watch)
        val lease = l.acquire(AdbPurpose.DevMode)
        val client = lease.client()
        assertEquals(WatchConnection.Connected, l.status.value.connection)
        assertEquals(DisconnectResult.Done, l.disconnect())
        assertFalse(client.isConnected)
        assertEquals(DisconnectResult.NotConnected, l.disconnect())
        assertEquals("192.0.2.9", store.host)
        lease.release()
    }

    @Test
    fun forgetPairingClearsTheRecord() = runBlocking {
        val store = MemoryHostStore("192.0.2.9", "adb-R5CT123-", "R5CT123ABC")
        val l = link(FakeWatchBackend(), store, watch)
        assertEquals(DisconnectResult.Done, l.forgetPairing())
        assertNull(store.host)
        assertNull(store.serial)
        assertNull(store.serialPrefix)
        assertEquals(WatchConnection.NotPaired, l.status.value.connection)
    }

    @Test
    fun reportBrokenDropsOnlyAnIdleConnection() = runBlocking {
        val backend = FakeWatchBackend()
        val l = link(backend, MemoryHostStore("192.0.2.9"), watch)
        val lease = l.acquire(AdbPurpose.Diagnostics)
        val client = lease.client()
        val running = async(Dispatchers.Default) { client.shell("block") }
        waitUntil { client.activity.realInFlight }
        l.reportBroken(client)
        assertTrue(client.isConnected)
        backend.released = true
        running.await()
        l.reportBroken(client)
        assertFalse(client.isConnected)
        lease.release()
    }

    @Test
    fun cancellingAFlowMidOperationReleasesItsLeaseAndClosesTheLink() = runBlocking {
        val backend = FakeWatchBackend()
        val l = link(backend, MemoryHostStore("192.0.2.9"), watch)
        val flow = launch(Dispatchers.Default) {
            l.withLease(AdbPurpose.Revert) { it.client().shell("block", 10_000, OpKind.Critical) }
        }
        waitUntil { backend.transports.isNotEmpty() && l.status.value.criticalBusy }
        flow.cancelAndJoin()
        val transport = backend.transports.single()
        waitUntil { !transport.isConnected }
        assertTrue(l.status.value.purposes.isEmpty())
        assertFalse(l.status.value.criticalBusy)
    }

    @Test
    fun aClosedHolderNeverTakesALeaseAgain() = runBlocking {
        val backend = FakeWatchBackend()
        val l = link(backend, MemoryHostStore("192.0.2.9"), watch)
        val holder = l.holder(AdbPurpose.Install)
        val client = holder.client()
        val running = async(Dispatchers.Default) { client.shell("block", kind = OpKind.Critical) }
        waitUntil { client.activity.criticalInFlight }
        // onCleared while a command is still running in a cancelled view model scope.
        holder.close()
        assertTrue(l.status.value.purposes.isEmpty())
        try {
            holder.client() // the leftover coroutine's next command
            fail("expected a cancellation")
        } catch (e: kotlinx.coroutines.CancellationException) {
        }
        try {
            holder.using { }
            fail("expected a cancellation")
        } catch (e: kotlinx.coroutines.CancellationException) {
        }
        assertTrue(l.status.value.purposes.isEmpty())
        backend.released = true
        running.await()
        waitUntil { !client.isConnected }
    }

    @Test
    fun overlappingActionsKeepTheHolderLeaseUntilTheLastEnds() = runBlocking {
        val backend = FakeWatchBackend()
        val l = link(backend, MemoryHostStore("192.0.2.9"), watch)
        val holder = l.holder(AdbPurpose.Install)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val long = launch(Dispatchers.Default) { holder.using { holder.client(); gate.await() } }
        waitUntil { l.status.value.connection == WatchConnection.Connected }
        holder.using { holder.client().shell("real") } // a short action ends first
        assertEquals(listOf(AdbPurpose.Install), l.status.value.purposes)
        assertEquals(WatchConnection.Connected, l.status.value.connection)
        gate.complete(Unit)
        long.join()
        assertTrue(l.status.value.purposes.isEmpty())
        assertEquals(WatchConnection.Idle, l.status.value.connection)
        // A cancelled action gives the lease back too.
        val cancelled = launch(Dispatchers.Default) { holder.using { holder.client(); kotlinx.coroutines.awaitCancellation() } }
        waitUntil { l.status.value.connection == WatchConnection.Connected }
        cancelled.cancelAndJoin()
        assertTrue(l.status.value.purposes.isEmpty())
    }

    @Test
    fun aCancelledFlowSendsNoFurtherCommand() = runBlocking {
        val backend = FakeWatchBackend()
        val l = link(backend, MemoryHostStore("192.0.2.9"), watch)
        val lease = l.acquire(AdbPurpose.Install)
        val client = lease.client()
        val transport = backend.transports.single()
        val before = transport.commands.size
        val job = launch(Dispatchers.Default) {
            kotlinx.coroutines.currentCoroutineContext().cancel()
            client.shell("pm uninstall x") // the leftover loop's next step
        }
        job.join()
        assertEquals(before, transport.commands.size)
        lease.release()
    }

    @Test
    fun rePairingNeverHandsOutThePreviousWatchsConnection() = runBlocking {
        val backend = FakeWatchBackend(props = WATCH_PROPS)
        val store = MemoryHostStore("192.0.2.9")
        val l = link(backend, store, listOf(connectService("192.0.2.9", 42000), connectService("192.0.2.20", 43000)))
        val logs = l.acquire(AdbPurpose.Diagnostics)
        val old = logs.client()
        // A log stream (a Normal command) runs for the whole capture.
        val stream = async(Dispatchers.Default) { old.shell("block") }
        waitUntil { old.activity.realInFlight }
        backend.props = "SM-R920\nNEWWATCH99\nwatch\ntrue\n"
        l.pair("192.0.2.20", 37115, "123456")
        val lease = l.acquire(AdbPurpose.Pair)
        val fresh = lease.client()
        assertFalse(fresh === old)
        assertEquals("192.0.2.20" to 43000, backend.connects.last())
        assertEquals("the new watch is verified and recorded", "NEWWATCH99", store.serial)
        assertTrue("the running command finishes on the old connection", old.isConnected)
        backend.released = true
        stream.await()
        waitUntil { !old.isConnected }
        assertTrue(fresh.isConnected)
        lease.release()
        logs.release()
    }

    @Test
    fun aSameWatchClientHandsOutOnlyConnectionsToTheWatchItStartedWith() = runBlocking {
        val backend = FakeWatchBackend()
        val l = link(backend, MemoryHostStore("192.0.2.9"), watch + connectService("192.0.2.20", 43000))
        val lease = l.acquire(AdbPurpose.SelfTest)
        val same = SameWatchClient(lease)
        // A serial that cannot be read is not recorded as the watch the flow started with.
        backend.serial = null
        assertTrue(runCatching { same.client() }.exceptionOrNull() is java.io.IOException)
        assertNull(same.serial)
        backend.serial = "R5CT123ABC"
        l.disconnect()
        val first = same.client()
        assertEquals("R5CT123ABC", same.serial)

        // The same watch on a new connection is still the same watch.
        l.disconnect()
        val again = same.client()
        assertFalse(again === first)
        assertEquals("the check runs on the connection that is handed out", "getprop ro.serialno", backend.transports.last().commands.last())

        l.pair("192.0.2.20", 37115, "123456")
        for (other in listOf("NEWWATCH99", null)) {
            backend.serial = other
            l.disconnect()
            assertTrue(runCatching { same.client() }.exceptionOrNull() is java.io.IOException)
        }
        assertFalse("the earlier client never reaches the new watch", again.isConnected)
        assertEquals("R5CT123ABC", same.serial)

        // A new check of what is there may be for the new watch.
        backend.serial = "NEWWATCH99"
        l.disconnect()
        same.startOver()
        assertTrue(same.client().isConnected)
        assertEquals("NEWWATCH99", same.serial)
        lease.release()
    }

    @Test
    fun aFailedPackageQueryNeverCountsAsAMissingPackage() = runBlocking {
        val backend = FakeWatchBackend()
        val lease = link(backend, MemoryHostStore("192.0.2.9"), watch).acquire(AdbPurpose.Revert)
        val device = AdbWatchDevice(lease)
        backend.answers["pm path a.user"] = "" to 1
        backend.answers["pm list packages"] = "package:a.user\npackage:a.system\n" to 0
        backend.answers["pm list packages -s"] = "package:a.system\n" to 0
        assertEquals(PackageKind.User, device.packageKind("a.user"))
        assertEquals(PackageKind.System, device.packageKind("a.system"))
        assertEquals(PackageKind.Missing, device.packageKind("a.missing"))
        backend.answers["pm list packages"] = "" to 1
        assertTrue(runCatching { device.packageKind("a.user") }.exceptionOrNull() is AdbException.CommandFailed)
        lease.release()
    }

    @Test
    fun pairingWaitsForAConnectInFlightSoItCannotWriteTheOldWatchIntoTheNewRecord() = runBlocking {
        val backend = FakeWatchBackend(props = WATCH_PROPS)
        val store = MemoryHostStore("192.0.2.9", "adb-R5CT123ABC-")
        val l = link(backend, store, listOf(connectService("192.0.2.9", 42000, "adb-R5CT123ABC-aaa")))
        val gate = java.util.concurrent.CountDownLatch(1)
        backend.connectGate = gate
        val lease = l.acquire(AdbPurpose.Detect)
        val connecting = async(Dispatchers.Default) { runCatching { lease.client() } }
        waitUntil { backend.connects.isNotEmpty() }
        val pairing = async(Dispatchers.Default) { l.pair("192.0.2.20", 37115, "123456") }
        delay(150)
        assertTrue("pairing waits for the connect", backend.pairs.isEmpty())
        gate.countDown()
        connecting.await()
        pairing.await()
        assertEquals("192.0.2.20", store.host)
        assertNull(store.serial)
        assertNull(store.serialPrefix)
        lease.release()
    }
}
