package io.openshm.patcher.ui.screens.settings

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.openshm.patcher.BuildConfig
import io.openshm.patcher.data.ADVANCE_SECONDS_DEFAULT
import io.openshm.patcher.data.AppUpdatePrefs
import io.openshm.patcher.data.Automation
import io.openshm.patcher.data.CatalogueCheckPrefs
import io.openshm.patcher.device.GreenLightResult
import io.openshm.patcher.device.GreenLightTest
import io.openshm.patcher.device.PpgDumpOption
import io.openshm.patcher.device.PpgDumpStatus
import io.openshm.patcher.device.WatchLink
import io.openshm.patcher.update.AppUpdateScheduler
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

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
    /** The raw PPG dump developer option as the watch reports it; never stored on the phone. */
    val ppgDump: PpgDumpStatus = PpgDumpStatus.Unknown,
    /** A read or change of the option is running. */
    val ppgDumpBusy: Boolean = false,
    /** The privacy confirmation before turning the option on is showing. */
    val ppgDumpConfirm: Boolean = false,
    /** The last change did not go through. */
    val ppgDumpFailed: Boolean = false,
    /** The confirmation before the green light test is showing. */
    val greenTestConfirm: Boolean = false,
    /** The green light test is running (about 20 seconds, longer when the watch app restarts). */
    val greenTestRunning: Boolean = false,
    /** The result of the last green light test; null before the first one. */
    val greenTestResult: GreenLightResult? = null,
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

    private val ppgDump = PpgDumpOption.over(WatchLink.get(application))
    private val greenTest = GreenLightTest.over(WatchLink.get(application))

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
     * Passive read over the existing connection, run on every resume of the screen: the property is lost when the
     * watch restarts, so a cached On would be stale. Without a connection the state becomes [PpgDumpStatus.Unknown]
     * and "Check the watch" shows again. Skipped while a check or change is running.
     */
    fun refreshPpgDump() {
        if (_state.value.ppgDumpBusy) return
        viewModelScope.launch {
            _state.update { it.copy(ppgDumpBusy = true) }
            val status = ppgDump.read()
            _state.update { it.copy(ppgDump = status, ppgDumpBusy = false) }
        }
    }

    /** The "Check the watch" action: connects to the remembered watch and reads the option. */
    fun checkPpgDump() {
        viewModelScope.launch {
            _state.update { it.copy(ppgDumpBusy = true, ppgDumpFailed = false) }
            val status = ppgDump.read(connect = true)
            _state.update { it.copy(ppgDump = status, ppgDumpBusy = false, ppgDumpFailed = status == PpgDumpStatus.Unavailable) }
        }
    }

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
            val status = ppgDump.set(on)
            _state.update {
                it.copy(ppgDump = status, ppgDumpBusy = false, ppgDumpFailed = status == PpgDumpStatus.Unavailable)
            }
        }
    }

    fun requestGreenTest() = _state.update { it.copy(greenTestConfirm = true) }

    fun dismissGreenTest() = _state.update { it.copy(greenTestConfirm = false) }

    /** Runs the standalone green light test once; ignored while one is running. */
    fun confirmGreenTest() {
        if (_state.value.greenTestRunning) return
        _state.update { it.copy(greenTestConfirm = false, greenTestRunning = true, greenTestResult = null) }
        viewModelScope.launch {
            val result = greenTest.run()
            _state.update { it.copy(greenTestRunning = false, greenTestResult = result) }
        }
    }
}
