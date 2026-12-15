package io.openshm.patcher.adb

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A backend standing in for [LibAdbBackend]: records which key each pairing and connection presented
 * (by fingerprint), and lets the device reject keys it does not trust.
 */
private class KeyRecordingBackend(private val identity: AdbIdentity, private val device: FakeDevice) : AdbBackend {
    override fun pair(host: String, port: Int, code: String, abort: AbortScope) {
        val fp = identity.store.fingerprint()
        device.presented += "pair:$fp"
        device.trusted += fp
    }

    override fun connect(host: String, port: Int, timeoutMillis: Long, abort: AbortScope): AdbTransport {
        val fp = identity.store.fingerprint()
        device.presented += "connect:$fp"
        if (fp !in device.trusted) throw AdbException.AuthenticationRejected()
        return FakeTransport { FakeChannel() }
    }
}

/** The device side: the keys it trusts (its "Paired devices" list) and what was presented to it. */
private class FakeDevice {
    val trusted: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf())
    val presented: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
}

class AdbIdentityTest {
    private val base = File(System.getProperty("java.io.tmpdir"), "adb-identity-test-" + System.nanoTime())

    @After
    fun cleanup() {
        base.deleteRecursively()
    }

    private fun registry(isolation: Boolean = true) = AdbIdentityRegistry(base) { isolation }

    private fun snapshot(store: AdbKeyStore): List<ByteArray> =
        listOf(AdbKeyStore.KEY_FILE, AdbKeyStore.CERT_FILE).map { File(store.dir, it).readBytes() }

    @Test
    fun `watch and phone use independent keys`() {
        val r = registry()
        r.initialize(phoneTrustsLegacyKey = false)
        assertEquals(PhoneKeyMode.Separate, r.phoneMode())
        val watch = r.watch
        val phone = r.phoneConnect()
        assertNotEquals(watch.store.dir, phone.store.dir)
        assertNotEquals(watch.store.fingerprint(), phone.store.fingerprint())
        assertEquals(AdbRole.Watch, watch.role)
        assertEquals(AdbRole.Phone, phone.role)
        assertEquals(AdbIdentityRegistry.WATCH_DEVICE_NAME, watch.deviceName)
        assertEquals(AdbIdentityRegistry.PHONE_DEVICE_NAME, phone.deviceName)
        assertTrue(watch.isLegacy)
        assertFalse(phone.isLegacy)
        assertFalse(r.phoneSharesWatchKey())
        // Forgetting the phone's key leaves the watch's untouched.
        val watchFp = watch.store.fingerprint()
        phone.store.reset()
        assertEquals(watchFp, watch.store.fingerprint())
    }

    @Test
    fun `the watch keeps the original key directory, so an update does not make it pair again`() {
        val original = AdbKeyStore(File(base, "adb")).fingerprint() // what an older version created
        val r = registry()
        r.initialize(phoneTrustsLegacyKey = true)
        assertEquals(original, r.watch.store.fingerprint())
    }

    @Test
    fun `a phone paired with the original key keeps it until it moves, and nothing is copied or deleted`() {
        val legacy = AdbKeyStore(File(base, "adb"))
        legacy.fingerprint()
        val before = snapshot(legacy)
        val r = registry()
        r.initialize(phoneTrustsLegacyKey = true)
        assertEquals(PhoneKeyMode.SharedLegacy, r.phoneMode())
        assertTrue(r.phoneConnect().isLegacy)
        assertTrue(r.phoneSharesWatchKey())
        assertEquals(AdbIdentityRegistry.WATCH_DEVICE_NAME, r.phoneConnect().deviceName)
        // A new pairing uses the phone's own, newly generated key: never a copy of the original.
        val pairing = r.phonePairing()
        assertFalse(pairing.isLegacy)
        assertNotEquals(legacy.fingerprint(), pairing.store.fingerprint())
        assertFalse(File(base, "adb-phone/" + AdbKeyStore.KEY_FILE).readBytes().contentEquals(before[0]))
        // Not moved until a verified connection with the new key.
        assertEquals(PhoneKeyMode.SharedLegacy, r.phoneMode())
        assertFalse("the original key does not count as the phone's own", r.adoptSeparatePhone(r.phoneConnect()))
        assertEquals(PhoneKeyMode.SharedLegacy, r.phoneMode())
        assertTrue(r.adoptSeparatePhone(pairing))
        assertEquals(PhoneKeyMode.Separate, r.phoneMode())
        assertFalse(r.phoneConnect().isLegacy)
        // The original key is still there, byte for byte (the watch needs it).
        val after = snapshot(legacy)
        assertArrayEquals(before[0], after[0])
        assertArrayEquals(before[1], after[1])
    }

    @Test
    fun `a trusted flag without the original key on disk starts separate`() {
        val r = registry()
        r.initialize(phoneTrustsLegacyKey = true)
        assertEquals(PhoneKeyMode.Separate, r.phoneMode())
        assertFalse(File(base, "adb").exists())
    }

    @Test
    fun `the initial state is computed once and survives an app restart`() {
        AdbKeyStore(File(base, "adb")).fingerprint()
        val r = registry()
        r.initialize(phoneTrustsLegacyKey = true)
        r.initialize(phoneTrustsLegacyKey = false) // later calls change nothing
        val phoneFp = r.phonePairing().store.fingerprint()
        val restarted = registry()
        restarted.initialize(phoneTrustsLegacyKey = false)
        assertEquals(PhoneKeyMode.SharedLegacy, restarted.phoneMode())
        assertEquals(phoneFp, restarted.phonePairing().store.fingerprint())
        assertEquals(r.watch.store.fingerprint(), restarted.watch.store.fingerprint())
    }

    @Test
    fun `asking for a separate key makes the next phone attempt use it, and can be withdrawn`() {
        AdbKeyStore(File(base, "adb")).fingerprint()
        val r = registry()
        r.initialize(phoneTrustsLegacyKey = true)
        r.requestSeparatePhone(true)
        assertTrue(r.separateRequested())
        assertFalse(r.phoneConnect().isLegacy)
        assertEquals(PhoneKeyMode.SharedLegacy, r.phoneMode())
        r.requestSeparatePhone(false)
        assertTrue(r.phoneConnect().isLegacy)
        r.requestSeparatePhone(true)
        assertTrue(r.adoptSeparatePhone(r.phonePairing()))
        assertFalse(r.separateRequested())
    }

    @Test
    fun `without TLS isolation both devices keep the original key`() {
        AdbKeyStore(File(base, "adb")).fingerprint()
        val r = registry(isolation = false)
        r.initialize(phoneTrustsLegacyKey = false)
        assertTrue(r.phoneConnect().isLegacy)
        assertTrue(r.phonePairing().isLegacy)
        assertTrue(r.phoneSharesWatchKey())
        assertFalse(r.adoptSeparatePhone(AdbIdentity(AdbRole.Phone, r.phoneStore, AdbIdentityRegistry.PHONE_DEVICE_NAME)))
        assertFalse(File(base, "adb-phone").exists())
    }

    @Test
    fun `forgetting a phone that shares the original key detaches it without deleting the key`() {
        val legacy = AdbKeyStore(File(base, "adb")).apply { fingerprint() }
        val r = registry()
        r.initialize(phoneTrustsLegacyKey = true)
        r.detachPhoneFromLegacy()
        assertEquals(PhoneKeyMode.Separate, r.phoneMode())
        assertTrue(legacy.exists())
    }

    @Test
    fun `the registry file is owner-only`() {
        registry().initialize(phoneTrustsLegacyKey = false)
        val perms = Files.getPosixFilePermissions(File(base, AdbIdentityRegistry.FILE).toPath())
        assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), perms)
    }

    // --- Records -------------------------------------------------------------------------------

    @Test
    fun `device records persist, reload and are bound to a key fingerprint`() {
        val file = File(base, FileAdbDeviceRecords.FILE)
        val records = FileAdbDeviceRecords(file)
        assertFalse(records.exists)
        assertNull(records.get(AdbRole.Watch))
        val watch = AdbDeviceRecord(AdbRole.Watch, "aa".repeat(32), host = "192.0.2.9", guidPrefix = "adb-R5CT-", serial = "R5CT", model = "SM-R910", pairedAt = 1, lastActivityAt = 2)
        records.put(watch)
        records.put(AdbDeviceRecord(AdbRole.Phone, "bb".repeat(32), pairedAt = 3))
        val reloaded = FileAdbDeviceRecords(file)
        assertEquals(watch, reloaded.get(AdbRole.Watch))
        assertTrue(reloaded.get(AdbRole.Watch)!!.isFor("aa".repeat(32)))
        assertFalse(reloaded.get(AdbRole.Watch)!!.isFor("bb".repeat(32)))
        assertFalse(reloaded.get(AdbRole.Watch)!!.isFor(null))
        reloaded.update(AdbRole.Watch) { it?.copy(lastActivityAt = 9) }
        assertEquals(9L, FileAdbDeviceRecords(file).get(AdbRole.Watch)!!.lastActivityAt)
        reloaded.remove(AdbRole.Phone)
        assertNull(FileAdbDeviceRecords(file).get(AdbRole.Phone))
        assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), Files.getPosixFilePermissions(file.toPath()))
    }

    @Test
    fun `an unreadable records file reads as empty instead of crashing`() {
        val file = File(base, FileAdbDeviceRecords.FILE)
        base.mkdirs()
        file.writeText("watch.role=\\u12")
        assertNull(FileAdbDeviceRecords(file).get(AdbRole.Watch))
    }

    @Test
    fun `a records file from a newer version is read but never overwritten`() {
        val file = File(base, FileAdbDeviceRecords.FILE)
        base.mkdirs()
        val newer = "schema=2\nwatch.identity=${"aa".repeat(32)}\nwatch.futureField=x\n"
        file.writeText(newer)
        val records = FileAdbDeviceRecords(file)
        assertTrue(records.get(AdbRole.Watch)!!.isFor("aa".repeat(32)))
        records.update(AdbRole.Watch) { it?.copy(lastActivityAt = 9) }
        assertEquals(9L, records.get(AdbRole.Watch)!!.lastActivityAt)
        assertEquals(newer, file.readText())
    }

    // --- Session: which key is presented ---------------------------------------------------------

    private class SessionEnv(connect: AdbIdentity, pairing: AdbIdentity, val device: FakeDevice = FakeDevice()) {
        val pairingServices = MutableStateFlow<List<AdbService>>(emptyList())
        val connectServices = MutableStateFlow(listOf(AdbService("me", "192.168.1.5", 41000, AdbServiceType.CONNECT)))
        val scope = CoroutineScope(Dispatchers.Default)
        val session = SelfAdbSession(
            KeyRecordingBackend(connect, device), pairingServices, connectServices, scope,
            connectServiceTimeoutMillis = 300, reconnectTimeoutMillis = 150,
            isLocalHost = { it == "192.168.1.5" },
            pairingBackend = KeyRecordingBackend(pairing, device),
        )

        suspend fun await(predicate: (SelfAdbState) -> Boolean) = withTimeout(3_000) { session.state.first(predicate) }
    }

    @Test
    fun `an authorized reconnect presents the key the phone trusts and does not pair`() = runBlocking {
        val r = registry()
        r.initialize(phoneTrustsLegacyKey = false)
        val phone = r.phoneConnect()
        val env = SessionEnv(phone, r.phonePairing())
        env.device.trusted += phone.store.fingerprint()
        env.session.start()
        val connected = env.await { it is SelfAdbState.Connected } as SelfAdbState.Connected
        assertFalse(connected.viaPairing)
        assertEquals(listOf("connect:${phone.store.fingerprint()}"), env.device.presented)
        env.scope.cancel()
    }

    @Test
    fun `a revoked pairing leads to the pairing flow without regenerating the key`() = runBlocking {
        val r = registry()
        r.initialize(phoneTrustsLegacyKey = false)
        val phone = r.phoneConnect()
        val fp = phone.store.fingerprint()
        val before = snapshot(phone.store)
        val env = SessionEnv(phone, r.phonePairing()) // the device no longer trusts the key
        env.session.start()
        env.await { it is SelfAdbState.WaitingForPairingService }
        env.pairingServices.value = listOf(AdbService("me", "192.168.1.5", 40001, AdbServiceType.PAIRING))
        env.await { it is SelfAdbState.WaitingForCode }
        env.session.submitCode("123456")
        val connected = env.await { it is SelfAdbState.Connected } as SelfAdbState.Connected
        assertTrue(connected.viaPairing)
        assertEquals(fp, phone.store.fingerprint())
        val after = snapshot(phone.store)
        assertArrayEquals(before[0], after[0])
        assertEquals(listOf("connect:$fp", "pair:$fp", "connect:$fp"), env.device.presented)
        env.scope.cancel()
    }

    @Test
    fun `moving a shared phone to its own key reconnects with the original and pairs with the new one`() = runBlocking {
        val legacy = AdbKeyStore(File(base, "adb")).apply { fingerprint() }
        val r = registry()
        r.initialize(phoneTrustsLegacyKey = true)
        val legacyFp = legacy.fingerprint()
        val env = SessionEnv(r.phoneConnect(), r.phonePairing())
        // Android dropped the old pairing: the original key is no longer trusted by the phone.
        env.session.start()
        env.await { it is SelfAdbState.WaitingForPairingService }
        env.pairingServices.value = listOf(AdbService("me", "192.168.1.5", 40002, AdbServiceType.PAIRING))
        env.await { it is SelfAdbState.WaitingForCode }
        env.session.submitCode("654321")
        val connected = env.await { it is SelfAdbState.Connected } as SelfAdbState.Connected
        assertTrue(connected.viaPairing)
        val phoneFp = r.phonePairing().store.fingerprint()
        assertNotEquals(legacyFp, phoneFp)
        assertEquals(listOf("connect:$legacyFp", "pair:$phoneFp", "connect:$phoneFp"), env.device.presented)
        // The caller adopts the new key only now, after the verified connection.
        assertEquals(PhoneKeyMode.SharedLegacy, r.phoneMode())
        assertTrue(r.adoptSeparatePhone(r.phonePairing()))
        assertSame(r.phoneStore, r.phoneConnect().store)
        assertEquals(legacyFp, legacy.fingerprint()) // still there for the watch
        env.scope.cancel()
    }
}
