package io.openshm.patcher.ui.screens.greentest

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import io.openshm.patcher.device.GreenLightMode
import io.openshm.patcher.device.GreenLightPhase
import io.openshm.patcher.device.GreenLightReport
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
    data class Finished(val report: GreenLightReport) : GreenTestOutcome {
        /** A plain (25 Hz) test that found [result]. */
        constructor(result: GreenLightResult) : this(GreenLightReport.all(GreenLightMode.Continuous, result))
    }

    /** The app went to the background mid-test; Android freezes a cached process, so the test was stopped. */
    data object LeftApp : GreenTestOutcome

    /** The user cancelled. */
    data object Cancelled : GreenTestOutcome
}

data class GreenTestUiState(
    /** The green paths the current or last test opens. */
    val mode: GreenLightMode = GreenLightMode.Continuous,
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

    /** Bumped by every start and cancel: only the current run may publish (a cancelled one can still return normally). */
    private var generation = 0

    /**
     * Starts a run on [mode]; ignored while one is running. A cancelled run may still be clearing the property:
     * [GreenLightTest.run] serializes runs, cleanup included, so this one waits for it.
     */
    fun start(mode: GreenLightMode = GreenLightMode.Continuous) {
        if (_state.value.running && job?.isActive == true) return
        val run = ++generation
        _state.value = GreenTestUiState(mode = mode)
        job = scope.launch {
            val report = test.run(mode) { phase -> if (run == generation) _state.update { it.copy(phase = phase) } }
            if (run == generation) _state.update { if (it.running) it.copy(outcome = GreenTestOutcome.Finished(report)) else it }
        }
    }

    /** Runs the last mode again. */
    fun retry() = start(_state.value.mode)

    /** Stops the running test with [outcome]; ignored when none runs. */
    fun cancel(outcome: GreenTestOutcome) {
        if (!_state.value.running) return
        generation++
        _state.update { it.copy(outcome = outcome) }
        job?.cancel()
    }
}

/** Runs the standalone green light test when the screen opens and keeps its progress and result. */
class GreenTestViewModel internal constructor(application: Application, test: GreenLightTest) : AndroidViewModel(application) {
    constructor(application: Application) : this(application, GreenLightTest.over(WatchLink.get(application)))

    private val run = GreenTestRun(viewModelScope, test).also { it.start() }
    val state: StateFlow<GreenTestUiState> = run.state

    fun retry() = run.retry()

    /** Starts another test on [mode] (the extra tests of the result screen). */
    fun start(mode: GreenLightMode) = run.start(mode)

    fun cancel() = run.cancel(GreenTestOutcome.Cancelled)

    /** The app left the foreground: the test cannot finish. */
    fun left() = run.cancel(GreenTestOutcome.LeftApp)
}
