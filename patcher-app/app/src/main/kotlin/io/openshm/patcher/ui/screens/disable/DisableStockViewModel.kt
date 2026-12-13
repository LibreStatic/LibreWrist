package io.openshm.patcher.ui.screens.disable

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.openshm.patcher.R
import io.openshm.patcher.adb.AdbException
import io.openshm.patcher.data.AppCatalogue
import io.openshm.patcher.data.Device
import io.openshm.patcher.data.PrefsSetupJournal
import io.openshm.patcher.data.SetupJournal
import io.openshm.patcher.data.SetupSession
import io.openshm.patcher.data.StockApp
import io.openshm.patcher.device.AdbPurpose
import io.openshm.patcher.device.AdbWatchDevice
import io.openshm.patcher.device.WatchDevice
import io.openshm.patcher.device.WatchLink
import io.openshm.patcher.ui.screens.install.watchErrorRes
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal fun DisableStockUiState.reduce(event: DisableStockEvent): DisableStockUiState = when (event) {
    is DisableStockEvent.Toggle -> copy(
        choices = choices.map { if (it.app.packageName == event.packageName) it.copy(selected = !it.selected) else it },
    )
    DisableStockEvent.Disable -> copy(running = true, errorRes = null)
}

private fun DisableStockUiState.setOutcome(packageName: String, outcome: StockOutcome) = copy(
    choices = choices.map { if (it.app.packageName == packageName) it.copy(outcome = outcome) else it },
)

/**
 * Checks each stock app on the watch before the user acts: one that is already off or not installed
 * is marked so and unselected, so the screen does not offer to turn it off again. A watch that
 * cannot be reached leaves the list as it was; the disable run reports that itself.
 */
internal suspend fun probeStockApps(
    device: WatchDevice,
    state: MutableStateFlow<DisableStockUiState>,
    journal: SetupJournal? = null,
    knowsOffBefore: (StockApp) -> Boolean = { true },
) {
    for (choice in state.value.choices) {
        val pkg = choice.app.packageName
        val found = try {
            when {
                !device.isInstalled(pkg) -> StockOutcome.NotInstalled
                // Off before the setup did anything: recorded, so the revert never turns it back on by itself.
                // Only when that is known: an earlier LibreWrist may have turned it off (left unrecorded).
                device.isDisabled(pkg) -> StockOutcome.AlreadyOff.also { if (knowsOffBefore(choice.app)) journal?.stockAlreadyOff(Device.Watch, pkg) }
                else -> continue
            }
        } catch (e: AdbException.CommandFailed) {
            continue
        } catch (e: IOException) {
            return
        }
        state.update { s ->
            if (s.running) s else s.copy(
                choices = s.choices.map { if (it.app.packageName == pkg && it.outcome == StockOutcome.None) it.copy(outcome = found, selected = false) else it },
            )
        }
    }
}

/**
 * Turns the selected stock apps off (`pm disable-user`) when they are installed; an app that is not
 * there is marked and skipped. Nothing is uninstalled. Sets [DisableStockUiState.done] only when
 * every selected app ended up off or absent.
 */
internal suspend fun disableSelected(
    device: WatchDevice,
    state: MutableStateFlow<DisableStockUiState>,
    journal: SetupJournal? = null,
    knowsOffBefore: (StockApp) -> Boolean = { true },
) {
    state.update { it.copy(running = true, done = false, errorRes = null) }
    var failures = 0
    try {
        for (choice in state.value.choices.filter { it.selected }) {
            val pkg = choice.app.packageName
            state.update { it.setOutcome(pkg, StockOutcome.Running) }
            try {
                if (device.isInstalled(pkg)) {
                    val wasOff = device.isDisabled(pkg)
                    device.disable(pkg)
                    // Only what the setup itself turned off is turned back on by the revert.
                    if (!wasOff) journal?.stockDisabled(Device.Watch, pkg)
                    else if (knowsOffBefore(choice.app)) journal?.stockAlreadyOff(Device.Watch, pkg)
                    state.update { it.setOutcome(pkg, StockOutcome.Disabled) }
                } else {
                    state.update { it.setOutcome(pkg, StockOutcome.NotInstalled) }
                }
            } catch (e: AdbException.CommandFailed) {
                failures++
                state.update { it.setOutcome(pkg, StockOutcome.Failed) }
            } catch (e: IOException) {
                state.update { it.setOutcome(pkg, StockOutcome.None).copy(errorRes = watchErrorRes(e)) }
                return
            }
        }
        state.update { if (failures == 0) it.copy(done = true) else it.copy(errorRes = R.string.disable_error_some) }
    } finally {
        state.update { it.copy(running = false) }
    }
}

/** The apps to turn off come straight from the catalogue; required apps start selected, optional ones start off. */
class DisableStockViewModel(application: Application) : AndroidViewModel(application) {
    private val _state = MutableStateFlow(
        DisableStockUiState(
            choices = AppCatalogue.current.stockAppsToDisable
                .filter { it.device == Device.Watch }
                .map { StockAppChoice(it, selected = !it.optional) },
        ),
    )
    val state: StateFlow<DisableStockUiState> = _state.asStateFlow()

    private val watchLease = WatchLink.get(application).holder(AdbPurpose.DisableStock)
    private val device = AdbWatchDevice(watchLease)
    private val journal = PrefsSetupJournal.get(application)

    /** An app found off is only the user's own choice when this setup installed its replacement fresh. */
    private fun knowsOffBefore(app: StockApp): Boolean {
        val id = app.replacedBy ?: return true
        val out = AppCatalogue.current.outputs.firstOrNull { it.id == id } ?: return true
        return journal.read().freshlyInstalled(Device.Watch, out.packageName(SetupSession.state.value.packagePrefix))
    }

    init {
        viewModelScope.launch(Dispatchers.IO) { try { probeStockApps(device, _state, journal, ::knowsOffBefore) } finally { watchLease.release() } }
    }

    fun onEvent(event: DisableStockEvent) {
        val s = _state.value
        if (event is DisableStockEvent.Disable && (s.running || s.selectedCount == 0)) return
        _state.update { it.reduce(event) }
        if (event is DisableStockEvent.Disable) {
            viewModelScope.launch(Dispatchers.IO) { try { disableSelected(device, _state, journal, ::knowsOffBefore) } finally { watchLease.release() } }
        }
    }

    /** The screen moved on. */
    fun onNavigated() = _state.update { it.copy(done = false) }

    override fun onCleared() {
        watchLease.release()
        super.onCleared()
    }
}
