package io.openshm.patcher.ui.screens.devicelogs

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.openshm.patcher.device.DeviceLogs
import io.openshm.patcher.device.DeviceLogsState
import io.openshm.patcher.device.LaunchRequest
import io.openshm.patcher.device.LogDevice
import io.openshm.patcher.device.PhoneSettings
import io.openshm.patcher.device.logs.LogExport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** A short result shown in a snackbar. */
enum class DeviceLogsMessage { Exported, ExportFailed, Deleted }

/** The export review sheet: what will be written, with personal details hidden by default. */
data class ExportReviewState(
    val redact: Boolean = true,
    val includeHealth: Boolean = false,
    /** Null while the preview is being read. */
    val preview: List<LogExport.SectionPreview>? = null,
)

data class DeviceLogsUiState(
    val logs: DeviceLogsState = DeviceLogsState(),
    /** The device whose tab is selected. */
    val tab: LogDevice = LogDevice.Watch,
    /** The bottom sheet that explains a disconnected device. */
    val helpOpen: Boolean = false,
    val message: DeviceLogsMessage? = null,
    /** "Include health data" for the next recording; off by default. */
    val includeHealth: Boolean = false,
    /** The export review sheet, when open. */
    val review: ExportReviewState? = null,
    /** The consent pop-up shown before "Include health data" turns on. */
    val healthConfirm: Boolean = false,
)

/** What switching "Include health data" does: off applies at once, on first asks for consent. */
internal object HealthConsent {
    fun request(includeHealth: Boolean, enabled: Boolean): Pair<Boolean, Boolean> =
        if (enabled) includeHealth to true else false to false

    fun confirm(): Pair<Boolean, Boolean> = true to false
    fun dismiss(includeHealth: Boolean): Pair<Boolean, Boolean> = includeHealth to false
}

sealed interface DeviceLogsEvent {
    data class SelectTab(val device: LogDevice) : DeviceLogsEvent
    data object ShowHelp : DeviceLogsEvent
    data object HideHelp : DeviceLogsEvent
    data object Retry : DeviceLogsEvent
    data object PairPhone : DeviceLogsEvent
    data object OpenDeveloperOptions : DeviceLogsEvent

    /** Handled by the nav host: it owns the document picker and the navigation. */
    data object OpenWatchPair : DeviceLogsEvent

    /** Opens the export review sheet. */
    data object Export : DeviceLogsEvent

    /** "Save .txt…" in the review sheet; handled by the nav host (document picker), then [DeviceLogsViewModel.export]. */
    data object SaveExport : DeviceLogsEvent
    data object CloseExport : DeviceLogsEvent
    data class SetRedact(val enabled: Boolean) : DeviceLogsEvent
    data class SetExportHealth(val enabled: Boolean) : DeviceLogsEvent

    /** Start (with [DeviceLogsUiState.includeHealth]) when idle, Stop when recording. */
    data object ToggleCapture : DeviceLogsEvent
    /** Off applies at once; on opens the consent pop-up first. */
    data class SetIncludeHealth(val enabled: Boolean) : DeviceLogsEvent
    data object ConfirmIncludeHealth : DeviceLogsEvent
    data object DismissIncludeHealth : DeviceLogsEvent
    data object Extend : DeviceLogsEvent

    /** "Delete logs". */
    data object Clear : DeviceLogsEvent
    data object DismissMessage : DeviceLogsEvent
}

class DeviceLogsViewModel(application: Application) : AndroidViewModel(application) {
    private data class Local(
        val tab: LogDevice = LogDevice.Watch,
        val helpOpen: Boolean = false,
        val message: DeviceLogsMessage? = null,
        val includeHealth: Boolean = false,
        val review: ExportReviewState? = null,
        val healthConfirm: Boolean = false,
    )

    private val local = MutableStateFlow(Local())
    private val outgoing = Channel<LaunchRequest>(Channel.BUFFERED)

    /** System screens to open (Developer options). */
    val launches: Flow<LaunchRequest> = outgoing.receiveAsFlow()

    val state: StateFlow<DeviceLogsUiState> = combine(DeviceLogs.state, local) { logs, l ->
        DeviceLogsUiState(logs, l.tab, l.helpOpen, l.message, l.includeHealth, l.review, l.healthConfirm)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, DeviceLogsUiState(DeviceLogs.state.value))

    private var previewJob: Job? = null

    init {
        // Opening the screen never records: Start is an explicit choice. Old logs expire here too.
        viewModelScope.launch(Dispatchers.IO) { DeviceLogs.purgeExpired(application) }
    }

    fun onEvent(event: DeviceLogsEvent) {
        val app = getApplication<Application>()
        when (event) {
            is DeviceLogsEvent.SelectTab -> local.update { it.copy(tab = event.device, helpOpen = false) }
            DeviceLogsEvent.ShowHelp -> local.update { it.copy(helpOpen = true) }
            DeviceLogsEvent.HideHelp -> local.update { it.copy(helpOpen = false) }
            DeviceLogsEvent.Retry -> {
                DeviceLogs.retry(local.value.tab)
                local.update { it.copy(helpOpen = false) }
            }
            DeviceLogsEvent.PairPhone -> {
                DeviceLogs.pairPhone(app)
                local.update { it.copy(helpOpen = false) }
            }
            DeviceLogsEvent.OpenDeveloperOptions -> {
                outgoing.trySend(PhoneSettings.wirelessDebugging())
                local.update { it.copy(helpOpen = false) }
            }
            DeviceLogsEvent.ToggleCapture ->
                if (DeviceLogs.state.value.capturing) DeviceLogs.stop(app) else DeviceLogs.start(app, local.value.includeHealth)
            is DeviceLogsEvent.SetIncludeHealth -> local.update {
                val (include, confirm) = HealthConsent.request(it.includeHealth, event.enabled)
                it.copy(includeHealth = include, healthConfirm = confirm)
            }
            DeviceLogsEvent.ConfirmIncludeHealth -> local.update {
                val (include, confirm) = HealthConsent.confirm()
                it.copy(includeHealth = include, healthConfirm = confirm)
            }
            DeviceLogsEvent.DismissIncludeHealth -> local.update {
                val (include, confirm) = HealthConsent.dismiss(it.includeHealth)
                it.copy(includeHealth = include, healthConfirm = confirm)
            }
            DeviceLogsEvent.Extend -> DeviceLogs.extend()
            DeviceLogsEvent.Clear -> {
                DeviceLogs.deleteLogs(app)
                local.update { it.copy(message = DeviceLogsMessage.Deleted) }
            }
            DeviceLogsEvent.DismissMessage -> local.update { it.copy(message = null) }
            DeviceLogsEvent.OpenWatchPair -> local.update { it.copy(helpOpen = false) }
            DeviceLogsEvent.Export -> openReview()
            DeviceLogsEvent.CloseExport -> {
                previewJob?.cancel()
                local.update { it.copy(review = null) }
            }
            is DeviceLogsEvent.SetRedact -> updateReview { it.copy(redact = event.enabled) }
            is DeviceLogsEvent.SetExportHealth -> updateReview { it.copy(includeHealth = event.enabled) }
            DeviceLogsEvent.SaveExport -> Unit
        }
    }

    /** Health lines go out only when the recording kept them and the user includes them; the recording's choice is the default. */
    private fun openReview() {
        val logs = DeviceLogs.state.value
        local.update { it.copy(review = ExportReviewState(redact = true, includeHealth = logs.healthCaptured && logs.includeHealth)) }
        loadPreview()
    }

    private fun updateReview(change: (ExportReviewState) -> ExportReviewState) {
        local.update { l -> l.copy(review = l.review?.let { change(it).copy(preview = null) }) }
        loadPreview()
    }

    private fun loadPreview() {
        val review = local.value.review ?: return
        previewJob?.cancel()
        previewJob = viewModelScope.launch {
            val preview = runCatching { DeviceLogs.preview(getApplication(), DeviceLogs.exportOptions(review.includeHealth, review.redact)) }
                .getOrDefault(emptyList())
            local.update { l -> l.copy(review = l.review?.takeIf { it.redact == review.redact && it.includeHealth == review.includeHealth }?.copy(preview = preview) ?: l.review) }
        }
    }

    /** The document picker answered: [uri] is null when it was cancelled. Writes with the options of the review sheet. */
    fun export(uri: Uri?) {
        if (uri == null) return
        val review = local.value.review ?: ExportReviewState()
        val options = DeviceLogs.exportOptions(review.includeHealth, review.redact)
        viewModelScope.launch {
            val ok = runCatching { DeviceLogs.exportTo(getApplication(), uri, options) }.isSuccess
            local.update { it.copy(review = null, message = if (ok) DeviceLogsMessage.Exported else DeviceLogsMessage.ExportFailed) }
        }
    }
}
