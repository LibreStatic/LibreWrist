package io.openshm.patcher.device

import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Time limits of one attempt on this phone's own Wireless debugging, in three phases:
 * 1. Until connected (discovery, pairing code, pairing, connect): at most [PRE_GRANT_TIMEOUT_MS].
 * 2. Connected: the attempt's owner must take the connection within [UNCLAIMED_MS], else it is closed.
 * 3. Taken (installs, grants): no overall limit; it ends after [IDLE_MS] without a real command on the
 *    connection ([io.openshm.patcher.adb.AdbActivity]), never while one runs.
 *
 * Pure (state, clock and delays are injected through coroutines) so tests run it on virtual time.
 */
internal object SelfAdbAttemptPolicy {
    const val PRE_GRANT_TIMEOUT_MS = 10L * 60 * 1000
    const val UNCLAIMED_MS = 60_000L
    const val IDLE_MS = 15L * 60 * 1000
    private const val CHECK_MS = 30_000L

    suspend fun supervise(
        state: StateFlow<SelfAdbSnapshot>,
        onTimeout: () -> Unit,
        onUnclaimed: () -> Unit,
        onIdle: () -> Unit,
        now: () -> Long = System::currentTimeMillis,
        preGrantTimeoutMillis: Long = PRE_GRANT_TIMEOUT_MS,
        unclaimedMillis: Long = UNCLAIMED_MS,
        idleMillis: Long = IDLE_MS,
        checkMillis: Long = CHECK_MS,
    ) {
        val connected = withTimeoutOrNull(preGrantTimeoutMillis) { state.first { !it.active || it.client != null } }
        if (connected == null) return onTimeout()
        if (!connected.active) return
        val taken = withTimeoutOrNull(unclaimedMillis) { state.first { !it.active || it.granting } }
        if (taken == null) return onUnclaimed()
        if (!taken.active) return
        val activity = taken.client?.activity ?: return
        while (true) {
            val over = withTimeoutOrNull(checkMillis) { state.first { !it.active } }
            if (over != null) return
            if (!activity.realInFlight && now() - activity.lastRealActivityAt >= idleMillis) return onIdle()
        }
    }
}
