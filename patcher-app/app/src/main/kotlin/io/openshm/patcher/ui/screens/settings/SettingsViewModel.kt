package io.openshm.patcher.ui.screens.settings

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.openshm.patcher.BuildConfig
import io.openshm.patcher.data.ADVANCE_SECONDS_DEFAULT
import io.openshm.patcher.data.AppUpdatePrefs
import io.openshm.patcher.data.Automation
import io.openshm.patcher.data.CatalogueCheckPrefs
import io.openshm.patcher.device.PpgDumpOption
import io.openshm.patcher.device.PpgDumpStatus
import io.openshm.patcher.device.WatchCheck
import io.openshm.patcher.device.WatchChecker
import io.openshm.patcher.device.WatchLink
import io.openshm.patcher.update.AppUpdateScheduler
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The watch status block of the developer options: looking, or what the look found. */
sealed interface WatchUi {
    data object Checking : WatchUi
    data class Result(val check: WatchCheck) : WatchUi
}

data class SettingsUiState(
    val autoCheck: Boolean = true,
    /** False when this build has no update repository: the switch and the button are disabled. */
    val updatesAvailable: Boolean = true,
    /** A manual check is running. */
    val checking: Boolean = false,
    val versionName: String = "",
    val versionCode: Int = 0,
    /** Seconds the unattended countdown takes between steps. */
    val advanceSeconds: Int = ADVANCE_SECONDS_DEFAULT,
    /** The daily patch catalogue check on Home. */
    val catalogueAutoCheck: Boolean = true,
    /** What the last look at the watch found; gates the whole developer section. */
    val watch: WatchUi = WatchUi.Checking,
    /** A change of the PPG option is running. */
    val ppgDumpBusy: Boolean = false,
    /** The privacy confirmation before turning the option on is showing. */
    val ppgDumpConfirm: Boolean = false,
    /** The last change did not go through. */
    val ppgDumpFailed: Boolean = false,
    /** One-shot: the option was just turned on (true) or off (false) and the snackbar has not shown yet. */
    val ppgSnackbar: Boolean? = null,
)

/** The values behind the Settings screen; the update checks themselves are in the activity-scoped update view model. */
class SettingsViewModel(application: Application) : AndroidViewModel(application) {
    private val prefs = AppUpdatePrefs(application)
    private val _state = MutableStateFlow(
        SettingsUiState(
            autoCheck = prefs.autoCheck,
            updatesAvailable = BuildConfig.UPDATE_REPO.isNotEmpty(),
            versionName = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE,
            advanceSeconds = Automation.state.value.advanceSeconds,
            catalogueAutoCheck = CatalogueCheckPrefs(application).autoCheck,
        ),
    )
    val state: StateFlow<SettingsUiState> = _state.asStateFlow()

    private val link = WatchLink.get(application)
    private val ppgDump = PpgDumpOption.over(link)
    private val checker = WatchChecker.over(link, application)
    private var checkJob: Job? = null
    private var connectedAt: Long? = null

    /** The remembered watch the shown result is about: a pairing change (forgotten or new watch) makes it stale. */
    private var checkedHost: String? = null

    /** Bumped by every PPG change: a check that read the option before a change must not undo it on screen. */
    private var ppgChanges = 0

    /** What the last PPG change left on the watch (null when it could not be verified), kept apart from what is shown. */
    private var lastPpgWrite: Boolean? = null

    /**
     * Orders every PPG write against every PPG read: a write is either wholly before a read (its effect is in
     * the value read, and in the change count taken with it) or wholly after (it replaces that value).
     */
    private val ppgLock = Mutex()

    init {
        viewModelScope.launch {
            Automation.state.collect { automation -> _state.update { it.copy(advanceSeconds = automation.advanceSeconds) } }
        }
    }

    fun setAutoCheck(value: Boolean) {
        prefs.autoCheck = value
        AppUpdateScheduler.sync(getApplication())
        _state.value = _state.value.copy(autoCheck = value)
    }

    fun setAdvanceSeconds(value: Int) = Automation.setAdvanceSeconds(value)

    fun setCatalogueAutoCheck(value: Boolean) {
        CatalogueCheckPrefs(getApplication()).autoCheck = value
        _state.update { it.copy(catalogueAutoCheck = value) }
    }

    /**
     * Looks at the watch. Run on every resume of the screen, skipped while a check runs. A Connected result under
     * [FRESH_MS] old is kept, but the PPG option (a privacy control, lost when the watch restarts or set over ADB
     * meanwhile) is still read again; [force] (Retry, Check again) always looks again. A refresh over a Connected
     * result keeps showing it until the new one is in; anything else shows [WatchUi.Checking].
     */
    fun checkWatch(force: Boolean = false) {
        if (checkJob?.isActive == true) return
        val shown = (_state.value.watch as? WatchUi.Result)?.check
        val since = connectedAt
        val host = link.rememberedHost
        val samePairing = host == checkedHost
        val fresh = !force && samePairing && shown is WatchCheck.Connected && since != null && elapsedMs() - since < FRESH_MS
        if (!fresh && (force || !samePairing || shown !is WatchCheck.Connected)) _state.update { it.copy(watch = WatchUi.Checking) }
        // Taken again under [ppgLock] with each PPG read: only a write that finishes after that read replaces it.
        var changesBefore = ppgChanges
        checkJob = viewModelScope.launch {
            if (fresh) {
                // Only the privacy option is read again; the rest of a fresh result stands.
                val status = ppgLock.withLock { ppgDump.read(connect = true).also { changesBefore = ppgChanges } }
                if (status == PpgDumpStatus.On || status == PpgDumpStatus.Off) {
                    if (ppgChanges == changesBefore) {
                        _state.update { state ->
                            val now = (state.watch as? WatchUi.Result)?.check
                            if (now is WatchCheck.Connected) state.copy(watch = WatchUi.Result(now.copy(ppgDump = status == PpgDumpStatus.On))) else state
                        }
                    }
                    return@launch
                }
                // The option could not be read: look at the whole watch again, which reads the option anew.
                _state.update { it.copy(watch = WatchUi.Checking) }
            }
            val checked = checker.check { read -> ppgLock.withLock { read().also { changesBefore = ppgChanges } } }
            connectedAt = if (checked is WatchCheck.Connected) elapsedMs() else null
            checkedHost = host
            _state.update { state ->
                // A PPG change finished after this check read the option: keep what that change left, even when the
                // screen showed Checking meanwhile (a forced check over a running change).
                state.copy(watch = WatchUi.Result(mergePpgWrite(checked, ppgChanges != changesBefore, lastPpgWrite)))
            }
        }
    }

    private fun elapsedMs() = System.nanoTime() / 1_000_000L

    /** Turning on asks for confirmation first; turning off applies at once. */
    fun requestPpgDump(on: Boolean) {
        if (on) _state.update { it.copy(ppgDumpConfirm = true, ppgDumpFailed = false) } else applyPpgDump(false)
    }

    fun confirmPpgDump() {
        _state.update { it.copy(ppgDumpConfirm = false) }
        applyPpgDump(true)
    }

    fun dismissPpgDump() = _state.update { it.copy(ppgDumpConfirm = false) }

    private fun applyPpgDump(on: Boolean) {
        viewModelScope.launch {
            _state.update { it.copy(ppgDumpBusy = true, ppgDumpFailed = false) }
            val status = ppgLock.withLock {
                ppgDump.set(on).also { status ->
                    // Every attempt counts: an unverified one may have changed the option too.
                    lastPpgWrite = if (status == PpgDumpStatus.On || status == PpgDumpStatus.Off) status == PpgDumpStatus.On else null
                    ppgChanges++
                }
            }
            val changed = status == PpgDumpStatus.On || status == PpgDumpStatus.Off
            _state.update { state ->
                val shown = (state.watch as? WatchUi.Result)?.check
                state.copy(
                    // The write may have gone through even when the read-back failed: the state is unknown then (the
                    // switch stays disabled until the watch is checked again), never the old value shown as current.
                    watch = if (shown is WatchCheck.Connected) {
                        WatchUi.Result(shown.copy(ppgDump = if (changed) status == PpgDumpStatus.On else null))
                    } else {
                        state.watch
                    },
                    ppgDumpBusy = false,
                    ppgDumpFailed = !changed,
                    ppgSnackbar = if (changed) status == PpgDumpStatus.On else null,
                )
            }
        }
    }

    /** The snackbar for the last change was taken. */
    fun snackbarShown() = _state.update { it.copy(ppgSnackbar = null) }

    private companion object {
        /** A Connected result younger than this is not looked up again on resume. */
        const val FRESH_MS = 60_000L
    }
}

/**
 * The result a watch check publishes. A PPG write that finished after the check started wins over the value
 * the check read, whatever the screen showed meanwhile: [lastWrite] is its verified state, or null when unverified.
 */
internal fun mergePpgWrite(checked: WatchCheck, writtenSinceStart: Boolean, lastWrite: Boolean?): WatchCheck =
    if (writtenSinceStart && checked is WatchCheck.Connected) checked.copy(ppgDump = lastWrite) else checked
