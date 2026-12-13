package io.openshm.patcher.device.logs

import android.content.Context
import android.util.Log
import io.openshm.patcher.adb.AdbClient
import io.openshm.patcher.adb.AdbDiscovery
import io.openshm.patcher.adb.AdbException
import io.openshm.patcher.adb.AdbServiceType
import io.openshm.patcher.adb.AndroidOwnAddresses
import io.openshm.patcher.adb.LibAdbBackend
import io.openshm.patcher.adb.PrefsSelfAdbEndpointStore
import io.openshm.patcher.adb.SelfAdbSession
import io.openshm.patcher.adb.SelfAdbState
import io.openshm.patcher.device.AdbDevices
import io.openshm.patcher.device.AdbPurpose
import io.openshm.patcher.device.DisconnectReason
import io.openshm.patcher.device.SelfAdbTrust
import io.openshm.patcher.device.WatchLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** A [LogSession] over an [AdbClient]; [onClose] decides whether closing also closes the link. */
internal class AdbLogSession(private val client: AdbClient, private val onClose: () -> Unit = {}) : LogSession {
    override suspend fun shell(command: String): LogShellResult {
        val result = client.shell(command)
        return LogShellResult(result.exitCode, result.stdout)
    }

    override suspend fun stream(command: String, onLine: (String) -> Unit) = client.streamShell(command, onLine)

    override fun close() = onClose()
}

/**
 * The paired watch, through the shared [WatchLink] under a [AdbPurpose.Diagnostics] lease. Closing a
 * session gives the lease back: the link closes unless another flow holds it, and nothing here ever
 * closes a connection another flow is using.
 */
internal class WatchLogSource(private val link: WatchLink) : DeviceLogSource {
    private val lease = link.holder(AdbPurpose.Diagnostics)

    @Volatile
    private var last: AdbClient? = null

    override suspend fun connect(): LogSession {
        if (link.rememberedHost == null) throw LogLinkException(DisconnectReason.NotPaired)
        try {
            val client = lease.client()
            last = client
            return AdbLogSession(client) { lease.release() }
        } catch (e: Throwable) {
            // Not reached (or cancelled): no lease is kept while the runner waits to retry.
            lease.release()
            throw when (e) {
                is CancellationException -> e
                is AdbException.PairingRequired -> LogLinkException(DisconnectReason.NotPaired, e)
                is AdbException.AuthenticationRejected -> LogLinkException(DisconnectReason.NotPaired, e)
                is AdbException -> LogLinkException(DisconnectReason.WirelessDebuggingOff, e)
                is Exception -> LogLinkException(DisconnectReason.Error, e)
                else -> e
            }
        }
    }

    /** The session ended or failed: drop the connection only if no other flow is using it. */
    override fun reset() {
        last?.let(link::reportBroken)
        last = null
        lease.release()
    }

    /** The recording is over: the lease goes back for good. */
    override fun close() {
        last = null
        lease.close()
    }
}

/**
 * This phone through its own Wireless debugging. Each connect builds a [SelfAdbSession] of its own (the
 * shared `SelfAdbController` stays free for the grants) and uses only its reconnect path: it never enters
 * the pairing-code flow. A key the phone does not trust yet, or Wireless debugging being off, ends in a
 * [LogLinkException] saying which.
 */
internal class PhoneLogSource(context: Context) : DeviceLogSource {
    private val app = context.applicationContext

    override suspend fun connect(): LogSession {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val discovery = AdbDiscovery(app)
        val keyRejected = java.util.concurrent.atomic.AtomicBoolean(false)
        val identity = AdbDevices.identities(app).phoneConnect()
        val session = SelfAdbSession(
            // Reconnect only: the key this phone already trusts.
            backend = LibAdbBackend(identity),
            pairingServices = discovery.discover(AdbServiceType.PAIRING),
            connectServices = discovery.discover(AdbServiceType.CONNECT),
            scope = scope,
            isLocalHost = AndroidOwnAddresses(app)::contains,
            log = {
                Log.i(LOG_TAG, it)
                if (it.startsWith("reconnect failed: AuthenticationRejected") || it.startsWith("reconnect failed: PairingRequired")) {
                    keyRejected.set(true)
                }
            },
            endpointStore = PrefsSelfAdbEndpointStore(app),
        )
        var handedOut = false
        try {
            session.start()
            val settled = withTimeoutOrNull(SETTLE_TIMEOUT_MS) {
                session.state.first { it != SelfAdbState.Idle && it != SelfAdbState.Reconnecting }
            }
            when (settled) {
                is SelfAdbState.Connected -> {
                    SelfAdbTrust.record(app, identity)
                    handedOut = true
                    return AdbLogSession(settled.client) {
                        session.stop() // also closes the client
                        scope.cancel()
                    }
                }
                is SelfAdbState.Failed -> throw LogLinkException(DisconnectReason.Error, settled.error)
                null -> throw LogLinkException(DisconnectReason.WirelessDebuggingOff)
                // The reconnect found nothing usable and the session moved on to wait for pairing: never follow it.
                else -> throw LogLinkException(
                    if (keyRejected.get()) DisconnectReason.KeyNotTrusted else DisconnectReason.WirelessDebuggingOff,
                )
            }
        } finally {
            if (!handedOut) {
                session.stop()
                scope.cancel()
            }
        }
    }

    override fun reset() = Unit

    private companion object {
        const val LOG_TAG = "DeviceLogs"
        const val SETTLE_TIMEOUT_MS = 60_000L
    }
}
