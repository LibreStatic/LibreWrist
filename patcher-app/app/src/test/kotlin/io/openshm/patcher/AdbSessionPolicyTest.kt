package io.openshm.patcher

import io.openshm.patcher.adb.AdbClient
import io.openshm.patcher.adb.AdbDeviceRecord
import io.openshm.patcher.adb.AdbRole
import io.openshm.patcher.adb.AdbTransport
import io.openshm.patcher.adb.KeyStatus
import io.openshm.patcher.adb.MemoryAdbDeviceRecords
import io.openshm.patcher.adb.WrongDeviceReason
import io.openshm.patcher.device.AdbDevices
import io.openshm.patcher.device.AdbPurpose
import io.openshm.patcher.device.RecordWatchHostStore
import io.openshm.patcher.device.SelfAdbAttemptPolicy
import io.openshm.patcher.device.SelfAdbController
import io.openshm.patcher.device.SelfAdbPurpose
import io.openshm.patcher.device.SelfAdbSnapshot
import io.openshm.patcher.device.WatchConnection
import io.openshm.patcher.device.WatchLinkStatus
import io.openshm.patcher.ui.screens.devices.DeviceStatus
import io.openshm.patcher.ui.screens.devices.KeyInfo
import io.openshm.patcher.ui.screens.devices.phoneCard
import io.openshm.patcher.ui.screens.devices.watchCard
import io.openshm.patcher.ui.screens.install.SelfAdbPhase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private object IdleTransport : AdbTransport {
    override val isConnected = true
    override fun open(destination: String) = throw java.net.ConnectException("unused")
    override fun close() {}
}

@OptIn(ExperimentalCoroutinesApi::class)
class AdbSessionPolicyTest {
    @After
    fun tearDown() {
        SelfAdbController.finish()
    }

    // --- Self-ADB attempt limits (defect: the attempt timeout used to cover the grant/install work) ---

    private class Outcome {
        var timeout = 0
        var unclaimed = 0
        var idle = 0
    }

    @Test
    fun `an attempt that never connects times out`() = runTest {
        val state = MutableStateFlow(SelfAdbSnapshot(SelfAdbPurpose.PhoneGrants, SelfAdbPhase.WaitingForCode))
        val o = Outcome()
        val job = launch { SelfAdbAttemptPolicy.supervise(state, { o.timeout++ }, { o.unclaimed++ }, { o.idle++ }, { currentTime }) }
        advanceTimeBy(SelfAdbAttemptPolicy.PRE_GRANT_TIMEOUT_MS + 1)
        runCurrent()
        assertEquals(1, o.timeout)
        assertTrue(job.isCompleted)
    }

    @Test
    fun `a connection nobody takes is closed after a minute`() = runTest {
        val client = AdbClient(IdleTransport)
        val state = MutableStateFlow(SelfAdbSnapshot(SelfAdbPurpose.PhoneGrants, SelfAdbPhase.Connecting, client = client))
        val o = Outcome()
        launch { SelfAdbAttemptPolicy.supervise(state, { o.timeout++ }, { o.unclaimed++ }, { o.idle++ }, { currentTime }) }
        advanceTimeBy(SelfAdbAttemptPolicy.UNCLAIMED_MS + 1)
        runCurrent()
        assertEquals(1, o.unclaimed)
        assertEquals(0, o.timeout)
    }

    /** Answers every shell command with an empty success (shell protocol v2 exit frame). */
    private object AnsweringTransport : AdbTransport {
        override val isConnected = true
        override fun open(destination: String): io.openshm.patcher.adb.AdbChannel = object : io.openshm.patcher.adb.AdbChannel {
            private val frame = byteArrayOf(3, 1, 0, 0, 0, 0)
            private var pos = 0
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (pos >= frame.size) return -1
                val n = minOf(length, frame.size - pos)
                System.arraycopy(frame, pos, buffer, offset, n)
                pos += n
                return n
            }
            override fun write(buffer: ByteArray, offset: Int, length: Int) {}
            override fun close() {}
        }
        override fun close() {}
    }

    // Real (short) time: the commands run on IO threads, which virtual time cannot drive.
    @Test
    fun `a long install after the grant is never cut by the pre-grant timeout`() = kotlinx.coroutines.runBlocking {
        val client = AdbClient(AnsweringTransport)
        val state = MutableStateFlow(SelfAdbSnapshot(SelfAdbPurpose.PhoneGrants, SelfAdbPhase.Reconnecting))
        val o = Outcome()
        val job = launch(kotlinx.coroutines.Dispatchers.Default) {
            SelfAdbAttemptPolicy.supervise(
                state, { o.timeout++ }, { o.unclaimed++ }, { o.idle++ },
                preGrantTimeoutMillis = 400, unclaimedMillis = 200, idleMillis = 300, checkMillis = 20,
            )
        }
        kotlinx.coroutines.delay(300) // pairing took most of the pre-grant limit
        state.value = state.value.copy(phase = SelfAdbPhase.Connecting, client = client)
        kotlinx.coroutines.delay(50)
        state.value = state.value.copy(granting = true)
        // Work with a real command every 100 ms, for well past the pre-grant limit.
        repeat(10) {
            client.shell("pm grant x y")
            kotlinx.coroutines.delay(100)
        }
        assertEquals(0, o.timeout)
        assertEquals(0, o.idle)
        assertFalse(job.isCompleted)
        // Background checks do not count; with nothing real for the idle time the attempt ends.
        val end = System.currentTimeMillis() + 3_000
        while (!job.isCompleted && System.currentTimeMillis() < end) {
            client.shell("echo", kind = io.openshm.patcher.adb.OpKind.Background)
            kotlinx.coroutines.delay(30)
        }
        assertTrue(job.isCompleted)
        assertEquals(1, o.idle)
        assertEquals(0, o.timeout)
    }

    @Test
    fun `an attempt that ends on its own stops the supervision quietly`() = runTest {
        val state = MutableStateFlow(SelfAdbSnapshot(SelfAdbPurpose.PhoneGrants, SelfAdbPhase.WaitingForCode))
        val o = Outcome()
        val job = launch { SelfAdbAttemptPolicy.supervise(state, { o.timeout++ }, { o.unclaimed++ }, { o.idle++ }, { currentTime }) }
        advanceTimeBy(60_000)
        state.value = SelfAdbSnapshot()
        runCurrent()
        assertTrue(job.isCompleted)
        assertEquals(0, o.timeout + o.unclaimed + o.idle)
    }

    @Test
    fun `a late failure does not end an attempt whose connection is in use`() {
        assertTrue(SelfAdbController.begin(SelfAdbPurpose.PhoneGrants))
        SelfAdbController.onSession(io.openshm.patcher.adb.SelfAdbState.Connected(AdbClient(IdleTransport)))
        val client = SelfAdbController.takeClient(SelfAdbPurpose.PhoneGrants)
        assertTrue(client != null)
        SelfAdbController.fail("timed out")
        assertTrue(SelfAdbController.state.value.active)
        assertTrue(SelfAdbController.state.value.granting)
        SelfAdbController.fail("service destroyed", force = true)
        assertEquals(SelfAdbPhase.Failed, SelfAdbController.state.value.phase)
    }

    // --- Records and migration ------------------------------------------------------------------

    @Test
    fun `legacy preferences are imported against the original key only`() {
        val records = MemoryAdbDeviceRecords()
        AdbDevices.importLegacy(records, legacyFingerprint = null, watchHost = "192.0.2.9", watchSerialPrefix = "adb-R5CT-", phoneTrusted = true)
        assertNull("without the original key the old pairing cannot work", records.get(AdbRole.Watch))
        AdbDevices.importLegacy(records, legacyFingerprint = "aa", watchHost = "192.0.2.9", watchSerialPrefix = "adb-R5CT-", phoneTrusted = true)
        assertEquals(AdbDeviceRecord(AdbRole.Watch, "aa", host = "192.0.2.9", guidPrefix = "adb-R5CT-"), records.get(AdbRole.Watch))
        assertEquals(AdbDeviceRecord(AdbRole.Phone, "aa"), records.get(AdbRole.Phone))
        // An existing record is never overwritten by the import.
        records.put(AdbDeviceRecord(AdbRole.Watch, "aa", host = "192.0.2.50"))
        AdbDevices.importLegacy(records, "aa", "192.0.2.9", null, phoneTrusted = false)
        assertEquals("192.0.2.50", records.get(AdbRole.Watch)!!.host)
    }

    @Test
    fun `a watch record written for another key counts as not paired`() {
        val records = MemoryAdbDeviceRecords()
        var fp: String? = "watch-key-1"
        val store = RecordWatchHostStore(records, { 42L }) { fp }
        store.paired("192.0.2.9")
        store.serial = "R5CT123"
        assertEquals("192.0.2.9", store.host)
        assertEquals(42L, records.get(AdbRole.Watch)!!.pairedAt)
        fp = "watch-key-2" // the key was replaced
        assertNull(store.host)
        assertNull(store.serial)
        store.host = "192.0.2.10" // a write starts a record for the new key, without the old serial
        assertEquals("watch-key-2", records.get(AdbRole.Watch)!!.identitySha256)
        assertNull(store.serial)
        store.clear()
        assertNull(records.get(AdbRole.Watch))
        fp = null // no key at all: nothing is recorded
        store.host = "192.0.2.11"
        assertNull(records.get(AdbRole.Watch))
    }

    // --- Devices screen mapping -------------------------------------------------------------------

    private val key = KeyInfo(KeyStatus.Ready, "AB:CD", "ab".repeat(32))

    @Test
    fun `the watch card shows state, operations and the record`() {
        val record = AdbDeviceRecord(AdbRole.Watch, "x", serial = "R5CT123ABC", model = "SM-R910", lastActivityAt = 5)
        val card = watchCard(
            WatchLinkStatus(WatchConnection.Connected, listOf(AdbPurpose.Install, AdbPurpose.Build), criticalBusy = true, lastActivityAt = 9),
            record, key, sharedKey = false,
        )
        assertEquals(DeviceStatus.Connected, card.status)
        assertEquals("SM-R910", card.model)
        assertEquals("3ABC", card.serialTail)
        assertEquals(9L, card.lastActivityAt)
        assertEquals(listOf(R.string.devices_op_install, R.string.devices_op_build), card.operations)
        assertTrue(card.busy)
        assertTrue(card.canDisconnect)
        assertEquals("AB:CD", card.keyMd5)

        val idle = watchCard(WatchLinkStatus(WatchConnection.Idle), record, key, sharedKey = true)
        assertEquals(DeviceStatus.NotConnected, idle.status)
        assertEquals(5L, idle.lastActivityAt)
        assertFalse(idle.canDisconnect)
        assertTrue(idle.canForget)
        assertTrue(idle.sharedKey)

        val wrong = watchCard(WatchLinkStatus(WatchConnection.WrongDevice, wrongDevice = WrongDeviceReason.DIFFERENT_SERIAL), record, key, false)
        assertEquals(DeviceStatus.WrongDevice, wrong.status)
        val unreadable = watchCard(WatchLinkStatus(WatchConnection.Idle), record, KeyInfo(KeyStatus.Unreadable, null, null), false)
        assertEquals(DeviceStatus.KeyUnreadable, unreadable.status)
        val none = watchCard(WatchLinkStatus(WatchConnection.NotPaired), null, KeyInfo(KeyStatus.Missing, null, null), false)
        assertEquals(DeviceStatus.NotPaired, none.status)
        assertFalse(none.canForget)
    }

    @Test
    fun `the phone card follows the self-ADB attempt`() {
        val record = AdbDeviceRecord(AdbRole.Phone, "x", lastActivityAt = 7)
        val idle = phoneCard(SelfAdbSnapshot(), paired = true, record = record, key = key, sharedKey = true, model = "Pixel 8")
        assertEquals(DeviceStatus.NotConnected, idle.status)
        assertEquals(7L, idle.lastActivityAt)
        assertTrue(idle.operations.isEmpty())
        val connecting = phoneCard(SelfAdbSnapshot(SelfAdbPurpose.PhoneGrants, SelfAdbPhase.WaitingForCode), false, null, key, false, null)
        assertEquals(DeviceStatus.Connecting, connecting.status)
        assertEquals(listOf(R.string.devices_op_install), connecting.operations)
        val granting = phoneCard(
            SelfAdbSnapshot(SelfAdbPurpose.Troubleshoot, SelfAdbPhase.Granting, client = AdbClient(IdleTransport), granting = true),
            true, record, key, false, null,
        )
        assertEquals(DeviceStatus.Connected, granting.status)
        assertTrue(granting.busy)
        val never = phoneCard(SelfAdbSnapshot(), paired = false, record = null, key = KeyInfo(KeyStatus.Missing, null, null), sharedKey = false, model = null)
        assertEquals(DeviceStatus.NotPaired, never.status)
        assertNull(never.lastActivityAt)
    }
}
