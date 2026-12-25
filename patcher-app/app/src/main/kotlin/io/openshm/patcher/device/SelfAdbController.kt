package io.openshm.patcher.device

import io.openshm.patcher.adb.AdbClient
import io.openshm.patcher.adb.SelfAdbState
import io.openshm.patcher.ui.screens.install.SelfAdbPhase
import io.openshm.patcher.ui.screens.install.toPhase
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Who started the attempt, so the one that owns the connection is the only one that takes it. */
enum class SelfAdbPurpose { PhoneGrants, Troubleshoot, PhoneLog, Setup, SelfTest }

/**
 * What the screens see of the phone's Wireless debugging fallback. [client] is set once connected
 * and until the grants are done; [error] and [needsNotifications] explain a [SelfAdbPhase.Failed].
 */
data class SelfAdbSnapshot(
    val purpose: SelfAdbPurpose? = null,
    val phase: SelfAdbPhase? = null,
    val client: AdbClient? = null,
    val granting: Boolean = false,
    val error: String? = null,
    val needsNotifications: Boolean = false,
    /**
     * The object that began the attempt (a view model), compared by identity. Two screens of the same
     * [purpose] can be alive at once (the same step opened twice in the back stack); only this one takes
     * the connection and acts on the outcome. Null: any caller of the purpose may.
     */
    val owner: Any? = null,
    /** Which attempt this is, so a service that still ends an earlier one leaves this one alone. */
    val attempt: Long = 0,
) {
    /** The attempt is under way, so [SelfAdbService] has to keep running. */
    val active: Boolean get() = phase != null && phase != SelfAdbPhase.Failed

    /** True when [caller] may act on this attempt: it began it, or the attempt has no owner. */
    fun ownedBy(caller: Any?): Boolean = owner == null || owner === caller

    /** True when this is the attempt [id], or when any will do (null). */
    fun isAttempt(id: Long?): Boolean = id == null || attempt == id
}

/**
 * The process-wide source of truth for the fallback, like `BuildController`: [SelfAdbService]
 * writes the session's progress here and a view model reads it, so recreating the view model (or
 * the screen) changes nothing. The service stops once the attempt is no longer [SelfAdbSnapshot.active],
 * which is what [finish], [fail] and a timeout cause.
 */
object SelfAdbController {
    private val _state = MutableStateFlow(SelfAdbSnapshot())
    val state: StateFlow<SelfAdbSnapshot> = _state.asStateFlow()

    private val attempts = AtomicLong()

    @Volatile
    private var codeSink: ((String) -> Unit)? = null

    /**
     * A code that arrived before the session was ready for it: the user can type it in the app the
     * moment the pairing dialog opens, while the session still needs a moment to discover the pairing service.
     */
    @Volatile
    private var pendingCode: String? = null

    /** The session's latest state is [SelfAdbState.WaitingForCode]: a code goes straight in. */
    @Volatile
    private var waitingForCode = false

    /** Starts an attempt for [purpose] owned by [owner]; false (nothing changes) when one is already under way. */
    fun begin(purpose: SelfAdbPurpose, owner: Any? = null): Boolean {
        while (true) {
            val current = _state.value
            if (current.active) return false
            if (_state.compareAndSet(current, SelfAdbSnapshot(purpose, SelfAdbPhase.Reconnecting, owner = owner, attempt = attempts.incrementAndGet()))) {
                pendingCode = null
                return true
            }
        }
    }

    /**
     * Follows the session. [SelfAdbState.Idle] (before start, after stop) is not progress and is ignored. The
     * session of an earlier [attempt] is ignored too (null: any).
     */
    fun onSession(session: SelfAdbState, attempt: Long? = null) {
        if (!_state.value.isAttempt(attempt)) return
        when (session) {
            // Handed over once: a failed pairing waits for a new code, never the same one again.
            is SelfAdbState.WaitingForCode -> pendingCode?.let { code ->
                pendingCode = null
                codeSink?.invoke(code)
            }
            else -> Unit
        }
        waitingForCode = session is SelfAdbState.WaitingForCode
        val phase = session.toPhase() ?: return
        _state.update { current ->
            if (!current.active || !current.isAttempt(attempt)) return@update current // stopped or failed already: late states do not revive it
            when (session) {
                is SelfAdbState.Connected -> current.copy(phase = phase, client = session.client)
                is SelfAdbState.Failed -> current.copy(phase = phase, client = null, error = session.error.message)
                else -> current.copy(phase = phase, client = null)
            }
        }
    }

    /**
     * Hands out the connection once, to the owner of the attempt. Null when not connected, when
     * the attempt belongs to another [purpose] or another [owner], or when it was already taken.
     */
    fun takeClient(purpose: SelfAdbPurpose, owner: Any? = null): AdbClient? {
        while (true) {
            val current = _state.value
            val client = current.client
            if (!current.active || current.purpose != purpose || !current.ownedBy(owner) || client == null || current.granting) return null
            if (_state.compareAndSet(current, current.copy(granting = true))) return client
        }
    }

    /**
     * Ends the attempt as failed. Once its owner took the connection ([SelfAdbSnapshot.granting]) only
     * the owner ends it (with [finish]), or [force] when the connection is gone anyway (the service is
     * being destroyed): a timeout or a late failure must not cut an install or a grant run. Does nothing
     * when the attempt under way is not [attempt] (null: any).
     */
    fun fail(message: String?, needsNotifications: Boolean = false, force: Boolean = false, attempt: Long? = null) {
        _state.update {
            if (!it.isAttempt(attempt) || it.granting && !force) return@update it
            pendingCode = null
            SelfAdbSnapshot(it.purpose, SelfAdbPhase.Failed, error = message, needsNotifications = needsNotifications, owner = it.owner, attempt = it.attempt)
        }
    }

    /** The attempt is over (grants done, or the user cancelled): back to idle; the service stops. */
    fun finish() {
        pendingCode = null
        _state.value = SelfAdbSnapshot()
    }

    /** [finish], but only for an attempt of [purpose] (and [owner]) that is still under way (a view model going away). */
    fun finishIfOwned(purpose: SelfAdbPurpose, owner: Any? = null) {
        _state.update { if (it.active && it.purpose == purpose && it.ownedBy(owner)) SelfAdbSnapshot() else it }
    }

    /** [finish], but only for [attempt]: its service must not end a later one. */
    fun finishAttempt(attempt: Long) {
        _state.update { if (it.active && it.attempt == attempt) SelfAdbSnapshot() else it }
    }

    fun submitCode(code: String) {
        if (waitingForCode) codeSink?.invoke(code) else pendingCode = code
    }

    internal fun setCodeSink(sink: ((String) -> Unit)?) {
        codeSink = sink
    }
}
