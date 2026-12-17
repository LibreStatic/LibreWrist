package io.openshm.patcher.ui.screens.greentest

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import io.openshm.patcher.device.GreenLightPhase
import io.openshm.patcher.device.GreenLightResult
import io.openshm.patcher.device.GreenLightTest
import io.openshm.patcher.device.WatchLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import androidx.lifecycle.viewModelScope

/** How a green light test ended. */
sealed interface GreenTestOutcome {
    data class Finished(val result: GreenLightResult) : GreenTestOutcome

    /** The app went to the background mid-test; Android freezes a cached process, so the test was stopped. */
    data object LeftApp : GreenTestOutcome

    /** The user cancelled. */
    data object Cancelled : GreenTestOutcome
}

data class GreenTestUiState(
    val phase: GreenLightPhase = GreenLightPhase.Preparing,
    /** Null while the test is running. */
    val outcome: GreenTestOutcome? = null,
) {
    val running: Boolean get() = outcome == null
}

/** One green light test at a time on [scope]; a cancelled run still clears the watch property (see [GreenLightTest.run]). */
internal class GreenTestRun(private val scope: CoroutineScope, private val test: GreenLightTest) {
    private val _state = MutableStateFlow(GreenTestUiState())
    val state: StateFlow<GreenTestUiState> = _state.asStateFlow()
    private var job: Job? = null

    /** Starts a run; ignored while one is running. */
    fun start() {
        if (_state.value.running && job?.isActive == true) return
        _state.value = GreenTestUiState()
        // A cancelled run may still be clearing the property: wait, or its clear would erase this run's request.
        val previous = job
        job = scope.launch {
            previous?.join()
            val result = test.run { phase -> _state.update { if (it.running) it.copy(phase = phase) else it } }
            _state.update { if (it.running) it.copy(outcome = GreenTestOutcome.Finished(result)) else it }
        }
    }

    /** Stops the running test with [outcome]; ignored when none runs. */
    fun cancel(outcome: GreenTestOutcome) {
        if (!_state.value.running) return
        _state.update { it.copy(outcome = outcome) }
        job?.cancel()
    }
}

/** Runs the standalone green light test when the screen opens and keeps its progress and result. */
class GreenTestViewModel internal constructor(application: Application, test: GreenLightTest) : AndroidViewModel(application) {
    constructor(application: Application) : this(application, GreenLightTest.over(WatchLink.get(application)))

    private val run = GreenTestRun(viewModelScope, test).also { it.start() }
    val state: StateFlow<GreenTestUiState> = run.state

    fun retry() = run.start()

    fun cancel() = run.cancel(GreenTestOutcome.Cancelled)

    /** The app left the foreground: the test cannot finish. */
    fun left() = run.cancel(GreenTestOutcome.LeftApp)
}
