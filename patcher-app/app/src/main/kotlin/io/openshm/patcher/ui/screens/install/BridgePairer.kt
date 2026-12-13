package io.openshm.patcher.ui.screens.install

import androidx.annotation.StringRes
import io.openshm.patcher.R
import io.openshm.patcher.adb.BridgeLinkInfo
import io.openshm.patcher.device.WatchDevice
import io.openshm.patcher.ui.screens.selftest.BridgeStatus
import java.io.IOException
import kotlinx.coroutines.delay

/** The phone bridge as this app sees it on the phone: its status row and its provisioning calls. */
interface PhoneBridgeLink {
    /** Blocking read of the status provider. */
    fun status(): BridgeStatus

    /** Blocking provisioning call (`associate` with the watch key, `revoke`); null when the bridge refused or has no such call. */
    fun call(method: String, arg: String?): Map<String, String>?
}

/** How linking the two bridges ended. */
sealed interface BridgePairing {
    /** Both sides pin each other and the secure link came up. */
    data object Linked : BridgePairing

    /** Both sides already pinned each other (an update): nothing was written. */
    data object AlreadyLinked : BridgePairing

    /** Both keys are pinned, but the secure link did not come up within the wait (Bluetooth off, watch asleep...). */
    data object Pending : BridgePairing

    /** The phone bridge is too old to link securely (it has no identity). */
    data object UpdatePhone : BridgePairing

    /** The watch bridge is too old to link securely. */
    data object UpdateWatch : BridgePairing

    /** The phone bridge is not installed, or does not let this app in. */
    data object PhoneUnavailable : BridgePairing

    /** Not attempted: no phone bridge in this setup. */
    data object Skipped : BridgePairing

    data class Failed(val reason: String) : BridgePairing
}

/** The note the watch install screen shows for [this] outcome, or null when there is nothing to say. */
@StringRes
internal fun BridgePairing.noticeRes(): Int? = when (this) {
    BridgePairing.Linked, BridgePairing.AlreadyLinked, BridgePairing.Skipped -> null
    BridgePairing.Pending -> R.string.bridge_link_notice_pending
    BridgePairing.UpdatePhone -> R.string.bridge_link_notice_update_phone
    BridgePairing.UpdateWatch -> R.string.bridge_link_notice_update_watch
    BridgePairing.PhoneUnavailable -> R.string.bridge_link_notice_phone_missing
    is BridgePairing.Failed -> R.string.bridge_link_notice_failed
}

/**
 * Links the watch bridge and the phone bridge to each other, acting as the trusted introducer:
 * reads each bridge's public identity key and pins it on the other one. Only public keys move; the
 * private keys never leave each bridge's keystore. Runs after the watch bridge START and before
 * [CompanionLinker] (which waits for the phone address the watch records after an authenticated
 * session).
 *
 * - Idempotent: when both sides already pin each other nothing is written (updates do not re-link).
 * - The watch is written first (ADB is the less reliable channel; a failure leaves the phone as it
 *   was), then the phone. Each write is read back.
 * - Then it waits up to [MAX_WAIT_MS] for both sides to report an authenticated link.
 * - A bridge without the protocol 2 status columns is reported as "update needed", never linked.
 *
 * Never throws (only cancellation propagates): the bridges keep their previous state on any error.
 */
internal class BridgePairer(
    private val watch: WatchDevice,
    private val phone: PhoneBridgeLink?,
    private val log: (String) -> Unit,
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    suspend fun pair(watchPkg: String): BridgePairing = try {
        // Nothing to say when this setup has no phone bridge (a watch-only install).
        pairOrThrow(watchPkg).also { if (it != BridgePairing.Skipped) log("bridge link: $it") }
    } catch (e: IOException) {
        BridgePairing.Failed("watch unreachable (${e.javaClass.simpleName})").also { log("bridge link: $it") }
    } catch (e: IllegalArgumentException) {
        BridgePairing.Failed("rejected (${e.javaClass.simpleName})").also { log("bridge link: $it") }
    } catch (e: UnsupportedOperationException) {
        BridgePairing.Failed("not supported").also { log("bridge link: $it") }
    }

    private suspend fun pairOrThrow(watchPkg: String): BridgePairing {
        val phone = phone ?: return BridgePairing.Skipped
        val w = watch.bridgeLinkInfo(watchPkg) ?: return BridgePairing.Failed("watch bridge link facts unreadable")
        if (w.proto < PROTO) return BridgePairing.UpdateWatch
        val p = phone.status() as? BridgeStatus.Reading ?: return BridgePairing.PhoneUnavailable
        if (p.proto < PROTO) return BridgePairing.UpdatePhone
        if (w.idSpki.isEmpty() || w.idFp.isEmpty()) return BridgePairing.Failed("watch bridge has no identity key")
        if (p.idSpki.isEmpty() || p.idFp.isEmpty()) return BridgePairing.Failed("phone bridge has no identity key")
        if (w.peerFp == p.idFp && p.peerFp == w.idFp) {
            log("bridge link: already linked (phone ${short(p.idFp)}, watch ${short(w.idFp)}; auth ${p.auth}/${w.auth})")
            return BridgePairing.AlreadyLinked
        }
        if (w.peerFp != p.idFp) {
            val ok = watch.associateBridgePeer(watchPkg, p.idSpki)
            val back = watch.bridgeLinkInfo(watchPkg)
            if (!ok || back?.peerFp != p.idFp) return BridgePairing.Failed("the watch bridge did not take the phone key")
            log("bridge link: watch now pins phone ${short(p.idFp)}")
        }
        if (p.peerFp != w.idFp) {
            val r = phone.call(ASSOCIATE, w.idSpki)
            if (r?.get("ok") != "true") return BridgePairing.Failed("the phone bridge did not take the watch key (${r?.get("error") ?: "refused"})")
            val back = phone.status() as? BridgeStatus.Reading
            if (back?.peerFp != w.idFp) return BridgePairing.Failed("the phone bridge did not keep the watch key")
            log("bridge link: phone now pins watch ${short(w.idFp)}")
        }
        return if (waitForSecureLink(watchPkg)) BridgePairing.Linked else BridgePairing.Pending
    }

    private suspend fun waitForSecureLink(watchPkg: String): Boolean {
        var waited = 0L
        while (true) {
            val p = phone?.status() as? BridgeStatus.Reading
            val w: BridgeLinkInfo? = watch.bridgeLinkInfo(watchPkg)
            if (p?.auth == AUTH_OK && w?.auth == AUTH_OK) {
                log("bridge link: secure link up (${p.transport} RFCOMM)")
                return true
            }
            if (waited >= MAX_WAIT_MS) {
                log("bridge link: not connected yet (phone ${p?.auth}, watch ${w?.auth})")
                return false
            }
            pause(POLL_MS)
            waited += POLL_MS
        }
    }

    private fun short(fp: String) = fp.take(16)

    companion object {
        const val PROTO = 2
        const val ASSOCIATE = "associate"
        const val REVOKE = "revoke"
        const val AUTH_OK = "ok"
        const val POLL_MS = 2_000L
        const val MAX_WAIT_MS = 30_000L
    }
}
