package io.openshm.patcher.ui.screens.devmode

import android.app.Application
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.openshm.patcher.data.AppCatalogue
import io.openshm.patcher.device.HealthPlatformDevMode
import io.openshm.patcher.device.AdbPurpose
import io.openshm.patcher.device.DeviceLogs
import io.openshm.patcher.device.WatchLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Health Platform developer mode: [DevModeEvent.Enable] turns it on through the watch's UI, and while
 * the screen is shown a background watch catches the user turning it on by hand (a cheap poll of
 * the front activity, and a view-hierarchy read only while the Health Platform settings are in front).
 * Enable leaves the watch on the Health Platform settings; [onContinue] takes it back to the screen
 * it was on before, if the settings are still in front by then.
 */
class DevModeViewModel(application: Application) : AndroidViewModel(application) {

    private val platform = AppCatalogue.current.platform.healthPlatform
    private val watchLease = WatchLink.get(application).holder(AdbPurpose.DevMode)
    private val probe = HealthPlatformDevMode(platform) { watchLease.client() }
        .also { it.onDecision = { msg -> Log.i(TAG, msg) } }

    /**
     * HP 1.8: one fresh developer mode read is owed, because Enable opened the license screen or a poll saw
     * it in front. The poll does that read once the settings are back in front. It stays owed across failed
     * reads (a dropped connection), and is cleared after a definite read or when Health Platform leaves the
     * front. Written with [watchLock] held, except the reset in [onContinue].
     */
    private var consentRefreshPending = false

    /** Owed reads that ended Unknown (no watch clock or no log line), and when the next one may run. */
    private var unknownConsentReads = 0
    private var nextConsentReadAt = 0L

    private fun oweConsentRefresh() {
        consentRefreshPending = true
        unknownConsentReads = 0
        nextConsentReadAt = 0L
    }

    /** Also ends the wait for consent, so the Enable button can run by itself again (an Off answer, a Cancel). */
    private fun dropConsentRefresh() {
        consentRefreshPending = false
        unknownConsentReads = 0
        nextConsentReadAt = 0L
        if (_state.value.waitingForConsent) _state.update { it.copy(waitingForConsent = false) }
    }

    /** Incremented by [onContinue]: an Enable still running from an ended visit shows no consent notice. */
    @Volatile private var visit = 0

    /** One watch command at a time: the poll and the buttons share the connection. */
    private val watchLock = Mutex()

    private val _state = MutableStateFlow(DevModeUiState())
    val state: StateFlow<DevModeUiState> = _state.asStateFlow()

    private var watcher: Job? = null

    // Diagnostics for Health Platform layouts the detection does not know (docs/health-tracking-protocol.md §8).
    private var versionLogged = false
    private var hpVersion: String? = null
    private var lastLoggedIds: Set<String>? = null
    private var pollDumps = 0
    private var enableDumps = 0

    /** What was in front on the watch before Enable opened the Health Platform settings, until Continue. */
    private var returnTo: String? = null

    init {
        // A new Device logs recording starts with an empty PHONE section: the version and screen dumps are logged
        // again into it instead of being held back by what an earlier recording already got.
        viewModelScope.launch {
            DeviceLogs.state.map { it.capturing }.distinctUntilChanged().drop(1).collect { capturing ->
                if (capturing) resetDiagnostics()
            }
        }
    }

    /** Fresh deduplication and caps for the diagnostics; the cached Health Platform version is kept. */
    private fun resetDiagnostics() {
        versionLogged = false
        lastLoggedIds = null
        pollDumps = 0
        enableDumps = 0
    }

    fun onEvent(event: DevModeEvent) {
        when (event) {
            DevModeEvent.OpenHealthPlatformSettings -> viewModelScope.launch { watchLease.using { open() } }
            DevModeEvent.Enable -> viewModelScope.launch { watchLease.using { enable() } }
            DevModeEvent.DismissNotice -> _state.update { it.copy(notice = null) }
            DevModeEvent.Celebrated -> _state.update { it.copy(celebrate = false) }
        }
    }

    /** Starts the background watch; called while the screen is visible. */
    fun startWatching() {
        if (watcher?.isActive == true || _state.value.detected) return
        watcher = viewModelScope.launch {
            _state.update { it.copy(watching = true) }
            try {
                watchLease.using {
                    while (isActive && !_state.value.detected) {
                        val delayMs = try {
                            if (poll()) {
                                onDetected()
                                break
                            }
                            _state.update { it.copy(watchReachable = true) }
                            POLL_MS
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            log("watch poll failed: ${e.javaClass.simpleName}: ${e.message}")
                            _state.update { it.copy(watchReachable = false) }
                            RETRY_MS
                        }
                        delay(delayMs)
                    }
                }
            } finally {
                _state.update { it.copy(watching = false) }
            }
        }
    }

    /**
     * Called when the user moves on from the screen: if Enable opened the Health Platform settings
     * and they are still in front, goes back to what the watch showed before. Runs in the background
     * so navigation is not held up.
     */
    fun onContinue() {
        // Continue ends this visit; Back from the next step reuses this view model, so a revisit gets fresh
        // diagnostic caps. Backgrounding the app does not pass here and keeps them.
        resetDiagnostics()
        visit++
        dropConsentRefresh()
        val previous = returnTo ?: return
        returnTo = null
        viewModelScope.launch {
            try {
                val left = watchLease.using { watchLock.withLock { probe.leaveSettings() } }
                log(if (left) "left the Health Platform settings for $previous" else "Health Platform settings still in front")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("leave settings failed: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    /** Stops the background watch; called when the screen leaves the foreground. */
    fun stopWatching() {
        watcher?.cancel()
        watcher = null // its lease goes back when it ends; a running button action keeps its own
    }

    override fun onCleared() {
        watchLease.close()
        super.onCleared()
    }

    private suspend fun poll(): Boolean = watchLock.withLock {
        val inFront = probe.settingsInFront()
        logPlatformVersionOnce()
        if (!inFront) {
            // Left Health Platform (e.g. Cancel on the license screen, then BACK): a later return is no answer.
            dropConsentRefresh()
            return@withLock false
        }
        // HP 1.8: the user is on the license screen; reading or relaunching the settings now would disturb it.
        if (HealthPlatformDevMode.isLicenseActivity(probe.frontActivity())) {
            oweConsentRefresh()
            // Also when the user opened it by hand: an unattended Enable must not reopen the settings over it.
            if (!_state.value.waitingForConsent) _state.update { it.copy(waitingForConsent = true) }
            return@withLock false
        }
        val screen = probe.readScreen()
        if (screen.devModeShown) return@withLock true
        if (screen.rowLayout && consentRefreshPending && SystemClock.elapsedRealtime() >= nextConsentReadAt) {
            // One fresh read once the license screen is gone (never on every tick, the relaunch flickers the
            // watch). A failed read throws and leaves it owed for the next tick.
            val state = probe.freshState()
            if (state == HealthPlatformDevMode.DevModeState.Unknown && ++unknownConsentReads < MAX_UNKNOWN_CONSENT_READS) {
                // Still owed, but spaced out: each read relaunches the settings and flickers the watch.
                nextConsentReadAt = SystemClock.elapsedRealtime() + UNKNOWN_CONSENT_RETRY_MS
                log("developer mode unknown after the license screen, read $unknownConsentReads of $MAX_UNKNOWN_CONSENT_READS")
                return@withLock false
            }
            dropConsentRefresh()
            log("license screen gone, developer mode: $state")
            return@withLock state == HealthPlatformDevMode.DevModeState.On
        }
        logUnseenScreenOnPoll()
        false
    }

    /** Logs the Health Platform version the first time the watch answers; one attempt per ViewModel. Call with [watchLock] held. */
    private suspend fun logPlatformVersionOnce() {
        if (versionLogged) return
        versionLogged = true
        try {
            hpVersion = probe.platformVersion()
            record("Health Platform version: ${hpVersion ?: "unknown"}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Health Platform version read failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /** A poll saw the settings in front without the mode: logs the screen when its views changed, at most [MAX_POLL_DUMPS] times. */
    private fun logUnseenScreenOnPoll() {
        if (pollDumps >= MAX_POLL_DUMPS) return
        val lines = probe.lastScreenDescription()
        val ids = lines.map { it.split(' ').getOrNull(3) ?: "-" }.toSet()
        if (ids == lastLoggedIds) return
        lastLoggedIds = ids
        pollDumps++
        logScreen("dev mode not seen on the Health Platform screen (hp ${hpVersion ?: "unknown"}):", lines)
    }

    /** After Enable failed: logs the screen, at most [MAX_ENABLE_DUMPS] times. Call with [watchLock] held or after it. */
    private fun logScreenAfterEnable(why: String) {
        if (enableDumps >= MAX_ENABLE_DUMPS) return
        enableDumps++
        logScreen("enable: $why, Health Platform screen (hp ${hpVersion ?: "unknown"}):", probe.lastScreenDescription())
    }

    /** One header line, then the lines in chunks that stay well under logcat's per-line limit. */
    private fun logScreen(header: String, lines: List<String>) {
        record(header)
        if (lines.isEmpty()) record("  (no views read)")
        lines.chunked(LOG_CHUNK_LINES).forEach { record(it.joinToString("\n")) }
    }

    private suspend fun open() {
        try {
            watchLock.withLock { probe.openSettings() }
            _state.update { it.copy(watchReachable = true) }
            // HP 1.8 only shows the mode in a log line: read it, so a user who already turned it on is detected.
            val state = try {
                watchLock.withLock { delay(OPEN_SETTLE_MS); probe.readDevModeState() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("state read after open failed: ${e.javaClass.simpleName}: ${e.message}")
                null
            }
            if (state == HealthPlatformDevMode.DevModeState.On) onDetected()
            else _state.update { it.copy(notice = DevModeNotice.LookAtWatch) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("open settings failed: ${e.javaClass.simpleName}: ${e.message}")
            _state.update { it.copy(notice = DevModeNotice.Unreachable) }
        }
    }

    private suspend fun enable() {
        _state.update { it.copy(checking = true) }
        val startedVisit = visit
        try {
            val result = watchLock.withLock {
                rememberFront()
                // NeedsConsent: the read is owed even if the user already answered during the settle delay
                // and the settings are back in front before the next poll.
                probe.enable().also { if (it == HealthPlatformDevMode.EnableResult.NeedsConsent) oweConsentRefresh() }
            }
            when (result) {
                HealthPlatformDevMode.EnableResult.On -> onDetected()
                HealthPlatformDevMode.EnableResult.NeedsConsent -> {
                    log("enable: license screen open on the watch, waiting for the user")
                    // The owed read above stays either way; the notice only belongs to the visit that asked.
                    if (visit == startedVisit) {
                        _state.update { it.copy(notice = DevModeNotice.Consent, waitingForConsent = true) }
                    }
                }
                HealthPlatformDevMode.EnableResult.NotSeen -> {
                    logScreenAfterEnable("dev mode not seen after the taps")
                    _state.update { it.copy(notice = DevModeNotice.NotYet) }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: HealthPlatformDevMode.TitleNotFound) {
            log("enable: ${e.message}")
            logScreenAfterEnable("title not found")
            _state.update { it.copy(notice = DevModeNotice.NotYet) }
        } catch (e: Exception) {
            log("enable failed: ${e.javaClass.simpleName}: ${e.message}")
            _state.update { it.copy(notice = DevModeNotice.Unreachable) }
        } finally {
            _state.update { it.copy(checking = false) }
        }
    }

    /** Remembers the watch's front screen before the first Enable, unless it is Health Platform already. */
    private suspend fun rememberFront() {
        if (returnTo != null) return
        val front = try {
            probe.frontActivity()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("front activity read failed: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
        if (front != null && !front.startsWith("${platform.packageName}/")) returnTo = front
    }

    private fun onDetected() {
        record("developer mode seen on the watch")
        _state.update {
            if (it.detected) it else it.copy(
                detected = true, notice = null, celebrate = true, watchReachable = true, waitingForConsent = false,
            )
        }
    }

    /** Logcat only: error details and what was in front on the watch stay out of Device logs recordings. */
    private fun log(message: String) {
        Log.i(TAG, message)
    }

    /**
     * The intended diagnostics (Health Platform version, settings screen dumps, detection): logcat plus the PHONE
     * section of a running Device logs recording (see [DeviceLogs.note]).
     */
    private fun record(message: String) {
        Log.i(TAG, message)
        DeviceLogs.note(TAG, message)
    }

    private companion object {
        const val TAG = "DevMode"
        const val POLL_MS = 1_500L
        const val RETRY_MS = 5_000L
        const val OPEN_SETTLE_MS = 1_500L
        /** Owed developer mode reads that may end Unknown before the poll gives up (Skip for now remains). */
        const val MAX_UNKNOWN_CONSENT_READS = 3
        const val UNKNOWN_CONSENT_RETRY_MS = 10_000L
        const val MAX_POLL_DUMPS = 5
        const val MAX_ENABLE_DUMPS = 3
        const val LOG_CHUNK_LINES = 20
    }
}
