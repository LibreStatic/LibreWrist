package io.openshm.patcher

import io.openshm.patcher.adb.BridgeLinkInfo
import io.openshm.patcher.adb.GrantReport
import io.openshm.patcher.adb.InstallResult
import io.openshm.patcher.device.PackageKind
import io.openshm.patcher.device.UninstallResult
import io.openshm.patcher.device.WatchDevice
import io.openshm.patcher.ui.screens.install.BridgePairer
import io.openshm.patcher.ui.screens.install.BridgePairing
import io.openshm.patcher.ui.screens.install.PhoneBridgeLink
import io.openshm.patcher.ui.screens.selftest.BridgeStatus
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import io.openshm.patcher.adb.Grant as AdbGrant

private const val WATCH_PKG = "io.example.shmbridge.watch"
private const val WATCH_KEY = "watch-spki"
private val WATCH_FP = "a".repeat(64)
private const val PHONE_KEY = "phone-spki"
private val PHONE_FP = "b".repeat(64)

/** A watch whose bridge link facts change as the pairer writes to it. */
private class PairWatch(var info: BridgeLinkInfo?) : WatchDevice {
    val calls = mutableListOf<String>()
    var acceptKey = true
    var down: IOException? = null

    /** The auth value the bridge reports once it pins the phone key. */
    var authOnceLinked = "ok"

    override suspend fun bridgeLinkInfo(pkg: String): BridgeLinkInfo? {
        down?.let { throw it }
        return info
    }

    override suspend fun associateBridgePeer(pkg: String, phoneKey: String): Boolean {
        calls += "associate:$phoneKey"
        if (!acceptKey) return false
        info = info?.copy(peerFp = if (phoneKey == PHONE_KEY) PHONE_FP else "other", auth = authOnceLinked)
        return true
    }

    override suspend fun revokeBridgePeer(pkg: String): Boolean {
        calls += "revoke"
        return true
    }

    override suspend fun install(apk: File, onProgress: (Float) -> Unit): InstallResult = error("unused")
    override suspend fun applyGrants(pkg: String, grants: List<AdbGrant>): GrantReport = error("unused")
    override suspend fun isInstalled(pkg: String): Boolean = true
    override suspend fun startBridge(pkg: String, receiver: String, action: String, extras: Map<String, Boolean>) = Unit
    override suspend fun disable(pkg: String) = Unit
    override suspend fun packageKind(pkg: String): PackageKind = PackageKind.User
    override suspend fun uninstall(pkg: String): UninstallResult = UninstallResult.Success
}

private class PairPhone(var status: BridgeStatus) : PhoneBridgeLink {
    val calls = mutableListOf<String>()
    var reply: Map<String, String>? = mapOf("ok" to "true")
    var authOnceLinked = "ok"

    /** Runs after the phone takes a key (the secure link coming up on the watch side too). */
    var onAssociate: () -> Unit = {}

    override fun status(): BridgeStatus = status

    override fun call(method: String, arg: String?): Map<String, String>? {
        calls += "$method:$arg"
        val r = reply
        if (r?.get("ok") == "true" && method == BridgePairer.ASSOCIATE) {
            val s = status as BridgeStatus.Reading
            status = s.copy(peerFp = if (arg == WATCH_KEY) WATCH_FP else "other", auth = authOnceLinked)
            onAssociate()
        }
        return r
    }
}

private fun watchInfo(proto: Int = 2, peerFp: String = "", auth: String = "unassociated") = BridgeLinkInfo(
    proto = proto,
    linkProto = 0,
    auth = auth,
    update = "",
    peerApp = -1,
    idSpki = if (proto >= 2) WATCH_KEY else "",
    idFp = if (proto >= 2) WATCH_FP else "",
    peerFp = peerFp,
    transport = "",
)

private fun phoneStatus(proto: Int = 2, peerFp: String = "", auth: String = "unassociated") = BridgeStatus.Reading(
    serviceRunning = true,
    linkUp = false,
    hello = false,
    proto = proto,
    auth = auth,
    idSpki = if (proto >= 2) PHONE_KEY else "",
    idFp = if (proto >= 2) PHONE_FP else "",
    peerFp = peerFp,
)

class BridgePairerTest {
    private val log = mutableListOf<String>()
    private var paused = 0L

    private fun pairer(watch: WatchDevice, phone: PhoneBridgeLink?) =
        BridgePairer(watch, phone, log = { log += it }, pause = { paused += it })

    @Test
    fun linksBothSidesWatchFirstAndWaitsForTheSecureLink() = runBlocking {
        val order = mutableListOf<String>()
        val w = PairWatch(watchInfo())
        val p = PairPhone(phoneStatus())
        val wrapped = object : PhoneBridgeLink by p {
            override fun call(method: String, arg: String?): Map<String, String>? {
                order += "phone"
                return p.call(method, arg)
            }
        }
        val trackingWatch = object : WatchDevice by w {
            override suspend fun associateBridgePeer(pkg: String, phoneKey: String): Boolean {
                order += "watch"
                return w.associateBridgePeer(pkg, phoneKey)
            }
        }

        val result = pairer(trackingWatch, wrapped).pair(WATCH_PKG)

        assertEquals(BridgePairing.Linked, result)
        assertEquals(listOf("watch", "phone"), order)
        assertEquals(listOf("associate:$PHONE_KEY"), w.calls)
        assertEquals(listOf("associate:$WATCH_KEY"), p.calls)
        assertEquals(0L, paused)
    }

    @Test
    fun anAlreadyLinkedPairIsLeftAlone() = runBlocking {
        val w = PairWatch(watchInfo(peerFp = PHONE_FP, auth = "associated"))
        val p = PairPhone(phoneStatus(peerFp = WATCH_FP, auth = "associated"))

        assertEquals(BridgePairing.AlreadyLinked, pairer(w, p).pair(WATCH_PKG))
        assertTrue(w.calls.isEmpty())
        assertTrue(p.calls.isEmpty())
    }

    @Test
    fun onlyTheSideMissingThePeerIsWritten() = runBlocking {
        val w = PairWatch(watchInfo(peerFp = PHONE_FP, auth = "associated"))
        val p = PairPhone(phoneStatus()).apply { onAssociate = { w.info = w.info?.copy(auth = "ok") } }

        assertEquals(BridgePairing.Linked, pairer(w, p).pair(WATCH_PKG))
        assertTrue(w.calls.isEmpty())
        assertEquals(listOf("associate:$WATCH_KEY"), p.calls)
    }

    @Test
    fun oldBridgesAreReportedAsNeedingAnUpdate() = runBlocking {
        val oldWatch = PairWatch(watchInfo(proto = 1))
        val p = PairPhone(phoneStatus())
        assertEquals(BridgePairing.UpdateWatch, pairer(oldWatch, p).pair(WATCH_PKG))
        assertTrue(p.calls.isEmpty())

        val w = PairWatch(watchInfo())
        val oldPhone = PairPhone(phoneStatus(proto = 1))
        assertEquals(BridgePairing.UpdatePhone, pairer(w, oldPhone).pair(WATCH_PKG))
        assertTrue(w.calls.isEmpty())
        assertTrue(oldPhone.calls.isEmpty())
    }

    @Test
    fun aMissingPhoneBridgeLeavesTheWatchUntouched() = runBlocking {
        val w = PairWatch(watchInfo())
        assertEquals(BridgePairing.PhoneUnavailable, pairer(w, PairPhone(BridgeStatus.ProviderMissing)).pair(WATCH_PKG))
        assertEquals(BridgePairing.PhoneUnavailable, pairer(w, PairPhone(BridgeStatus.Denied)).pair(WATCH_PKG))
        assertTrue(w.calls.isEmpty())
    }

    @Test
    fun noPhoneBridgeInTheSetupSkipsQuietly() = runBlocking {
        val w = PairWatch(watchInfo())
        assertEquals(BridgePairing.Skipped, pairer(w, null).pair(WATCH_PKG))
        assertTrue(w.calls.isEmpty())
        assertTrue(log.isEmpty())
    }

    @Test
    fun aWatchThatRefusesTheKeyLeavesThePhoneUntouched() = runBlocking {
        val w = PairWatch(watchInfo()).apply { acceptKey = false }
        val p = PairPhone(phoneStatus())

        val result = pairer(w, p).pair(WATCH_PKG)

        assertTrue(result is BridgePairing.Failed)
        assertTrue(p.calls.isEmpty())
    }

    @Test
    fun aPhoneThatRefusesTheKeyFails() = runBlocking {
        val w = PairWatch(watchInfo())
        val p = PairPhone(phoneStatus()).apply { reply = mapOf("ok" to "false", "error" to "bad_key") }

        val result = pairer(w, p).pair(WATCH_PKG)

        assertTrue(result is BridgePairing.Failed)
        assertTrue((result as BridgePairing.Failed).reason.contains("bad_key"))
    }

    @Test
    fun anUnreachableWatchFailsWithoutThrowing() = runBlocking {
        val w = PairWatch(watchInfo()).apply { down = IOException("closed") }
        val p = PairPhone(phoneStatus())

        assertTrue(pairer(w, p).pair(WATCH_PKG) is BridgePairing.Failed)
        assertTrue(p.calls.isEmpty())
    }

    @Test
    fun aLinkThatDoesNotComeUpIsPendingAfterTheWait() = runBlocking {
        val w = PairWatch(watchInfo()).apply { authOnceLinked = "associated" }
        val p = PairPhone(phoneStatus()).apply { authOnceLinked = "associated" }

        assertEquals(BridgePairing.Pending, pairer(w, p).pair(WATCH_PKG))
        assertEquals(BridgePairer.MAX_WAIT_MS, paused)
    }
}
