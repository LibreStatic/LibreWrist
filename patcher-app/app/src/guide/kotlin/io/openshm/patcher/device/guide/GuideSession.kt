package io.openshm.patcher.device.guide

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The walk-through the accessibility service should run right now. The app sets it immediately before
 * it starts a Settings screen and the service clears it when Tic says goodbye; the service shows
 * nothing while it is null, which keeps it inert everywhere else.
 */
object GuideSession {
    /** One start of [request]; [serial] makes a second start of the same request a new value. */
    data class Started(val request: GuideRequest, val serial: Long)

    private val _active = MutableStateFlow<Started?>(null)
    val active: StateFlow<Started?> = _active.asStateFlow()
    private var serial = 0L

    fun start(request: GuideRequest) {
        _active.value = Started(request, ++serial)
    }

    fun finish() {
        _active.value = null
    }

    /** Set while the user is in the accessibility settings to turn Tic on: the service greets them once and clears it. */
    @Volatile var greetOnConnect = false

    /** Uptime of the last greeting, so the app holds the next screen until it has been read. */
    @Volatile var greetedAt = 0L

    const val GREETING_MS = 3_000L

    /** Uptime until which the app stays behind Settings after pairing, so Tic's "got the code" can be read. */
    @Volatile var holdReturnUntil = 0L

    const val CODE_READ_MS = 3_500L
}
