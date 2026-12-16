package io.openshm.patcher.device

import android.content.Context
import android.content.Intent
import android.net.Uri
import io.openshm.patcher.BuildConfig
import io.openshm.patcher.data.AppCatalogue
import io.openshm.patcher.data.SetupSession
import io.openshm.patcher.device.logs.CaptureWindow
import io.openshm.patcher.device.logs.DeviceLogRunner
import io.openshm.patcher.device.logs.ExportOptions
import io.openshm.patcher.device.logs.HealthLineFilter
import io.openshm.patcher.device.logs.LogRedactor
import io.openshm.patcher.device.logs.LogRetention
import io.openshm.patcher.device.logs.DeviceLogSource
import io.openshm.patcher.device.logs.LogBuffer
import io.openshm.patcher.device.logs.LogExport
import io.openshm.patcher.device.logs.PackageTargets
import io.openshm.patcher.device.logs.PhoneLogSource
import io.openshm.patcher.device.logs.RunnerListener
import io.openshm.patcher.device.logs.WatchLogSource
import io.openshm.patcher.ui.screens.install.SelfAdbPhase
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class LogDevice { Watch, Phone }

enum class DisconnectReason { WirelessDebuggingOff, NotPaired, KeyNotTrusted, Error }

sealed interface LogLinkStatus {
    /** Capture not started. */
    data object Idle : LogLinkStatus
    data object Connecting : LogLinkStatus
    data object Streaming : LogLinkStatus
    data object Reconnecting : LogLinkStatus
    data class Disconnected(val reason: DisconnectReason) : LogLinkStatus
}

data class DeviceLogState(
    val device: LogDevice,
    val status: LogLinkStatus = LogLinkStatus.Idle,
    val lineCount: Long = 0,
    /** Monitored packages actually installed. */
    val packages: List<String> = emptyList(),
    /** The last ~2000 lines, for the UI. */
    val tail: List<String> = emptyList(),
    /** For example "SM-L320 · Android 15". */
    val deviceLabel: String? = null,
)

/** Why the last recording ended. */
enum class CaptureStopReason { User, TimedOut }

data class DeviceLogsState(
    val capturing: Boolean = false,
    val watch: DeviceLogState = DeviceLogState(LogDevice.Watch),
    val phone: DeviceLogState = DeviceLogState(LogDevice.Phone),
    /** Wall-clock start of the running recording; null when none runs. */
    val startedAtMillis: Long? = null,
    /** Wall-clock time the running recording stops by itself ([CaptureWindow]); null when none runs. */
    val deadlineMillis: Long? = null,
    /** The running (or last) recording keeps health lines; off unless the user ticked it. */
    val includeHealth: Boolean = false,
    /** The stored logs may contain health lines (a recording with health data wrote to them). */
    val healthCaptured: Boolean = false,
    val stopReason: CaptureStopReason? = null,
) {
    val canExtend: Boolean
        get() = capturing && startedAtMillis != null && deadlineMillis != null && CaptureWindow.canExtend(startedAtMillis, deadlineMillis)
}

/**
 * Process-wide capture of the watch's and the phone's logcat, filtered to the patched and patchable apps
 * of each device and buffered in files in the cache directory. Nothing records until the user taps Start:
 * [start] runs the capture in [DeviceLogService] (a foreground service, so it goes on in the background)
 * for [CaptureWindow.INITIAL_MS], [extend] adds time up to [CaptureWindow.MAX_MS], and [stop] ends it at
 * once and keeps the buffers. Health lines are dropped while recording unless the user included them.
 * [exportTo] writes both buffers into one text file through [ExportOptions] (redaction on by default in
 * the review); [deleteLogs] removes them, and [purgeExpired] does so [CaptureWindow.RETENTION_MS] after
 * the recording ended. Nothing is ever sent anywhere.
 */
object DeviceLogs {
    private const val DIR = "device-logs"
    private const val HEALTH_FLAG = "health.flag"
    private const val PUBLISH_INTERVAL_MS = 250L
    /** logcat `threadtime` timestamp (`MM-DD HH:MM:SS.mmm`) for [note] lines, so they sort and parse like captured ones. */
    private val NOTE_TIME: java.time.format.DateTimeFormatter = java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS")

    /** Wall clock; replaced in tests. */
    internal var now: () -> Long = System::currentTimeMillis

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(DeviceLogsState())
    val state: StateFlow<DeviceLogsState> = _state.asStateFlow()

    private val lock = Any()
    private var appContext: Context? = null
    private var captureJob: Job? = null
    private val buffers = HashMap<LogDevice, LogBuffer>()
    private val runners = HashMap<LogDevice, DeviceLogRunner>()

    /**
     * Starts the capture of both devices through the foreground service, for [CaptureWindow.INITIAL_MS].
     * Only on the user's explicit Start. [includeHealth] keeps health lines (off by default). Idempotent
     * while a recording runs.
     */
    fun start(context: Context, includeHealth: Boolean = false) {
        val app = context.applicationContext
        synchronized(lock) { appContext = app }
        if (_state.value.capturing) return
        val startedAt = now()
        if (includeHealth) runCatching { File(dirOf(app), HEALTH_FLAG).apply { parentFile?.mkdirs() }.writeText("1") }
        _state.update {
            it.copy(
                capturing = true, startedAtMillis = startedAt, deadlineMillis = CaptureWindow.deadline(startedAt),
                includeHealth = includeHealth, healthCaptured = it.healthCaptured || includeHealth, stopReason = null,
            )
        }
        DeviceLogService.start(app)
    }

    /** Adds [CaptureWindow.EXTEND_MS] to the running recording, never past [CaptureWindow.MAX_MS] after its start. */
    fun extend() {
        _state.update {
            val started = it.startedAtMillis
            val deadline = it.deadlineMillis
            if (!it.capturing || started == null || deadline == null) it else it.copy(deadlineMillis = CaptureWindow.extended(started, deadline))
        }
    }

    /** Stops the capture and the service at once. The buffers are kept until deleted or expired. */
    fun stop(context: Context) {
        endCapture(CaptureStopReason.User)
        context.applicationContext.stopService(Intent(context.applicationContext, DeviceLogService::class.java))
    }

    /** Reconnects [device] now (also done automatically when [AdbPresence] sees it on the network). */
    fun retry(device: LogDevice) {
        synchronized(lock) { runners[device] }?.retry()
    }

    /**
     * Pairs this phone with its own Wireless debugging through the shared pairing flow, then reconnects the
     * phone capture. Returns quietly when another pairing attempt is under way.
     */
    fun pairPhone(context: Context) {
        val app = context.applicationContext
        synchronized(lock) { appContext = app }
        if (!SelfAdbController.begin(SelfAdbPurpose.PhoneLog)) return
        SelfAdbService.start(app)
        scope.launch {
            val done = withTimeoutOrNull(SelfAdbService.TIMEOUT_MS + 5_000) {
                SelfAdbController.state.first {
                    (it.purpose == SelfAdbPurpose.PhoneLog && it.phase == SelfAdbPhase.Granting) || !it.active
                }
            }
            if (done != null && done.active && done.purpose == SelfAdbPurpose.PhoneLog) {
                SelfAdbController.finish() // the key is trusted now; the service closes the pairing connection
                delay(1_000)
                retry(LogDevice.Phone)
            }
        }
    }

    /** Deletes both buffers (files included) and resets the counts and tails. */
    fun clear() {
        for (device in LogDevice.entries) bufferFor(device)?.clear()
        appContextOrNull()?.let { app -> runCatching { File(dirOf(app), HEALTH_FLAG).delete() } }
        _state.update {
            it.copy(
                watch = it.watch.copy(lineCount = 0, tail = emptyList()),
                phone = it.phone.copy(lineCount = 0, tail = emptyList()),
                healthCaptured = it.capturing && it.includeHealth,
            )
        }
    }

    /** "Delete logs": the same as [clear], named for the screen. */
    fun deleteLogs(context: Context) {
        synchronized(lock) { appContext = context.applicationContext }
        clear()
    }

    /**
     * Deletes the logs when they are older than [CaptureWindow.RETENTION_MS] after the recording ended, and
     * otherwise schedules [LogPurgeJobService] for the moment they will be. Called by that job, at app start
     * and on screen open, so the deletion happens even if the app is not opened again.
     */
    fun purgeExpired(context: Context) {
        val app = context.applicationContext
        synchronized(lock) { appContext = app }
        val dir = dirOf(app)
        if (LogRetention.expired(dir, now(), _state.value.capturing)) {
            clear()
            LogRetention.purgeExpired(dir, now(), _state.value.capturing, retentionMs = 0)
            return
        }
        if (File(dir, HEALTH_FLAG).isFile) {
            _state.update { it.copy(healthCaptured = true) }
        }
        LogRetention.dueIn(dir, now(), _state.value.capturing)?.let { LogPurgeScheduler.schedule(app, it) }
    }

    /** The export options of the review sheet: [redact] hides personal details with the current package prefix. */
    fun exportOptions(includeHealth: Boolean, redact: Boolean): ExportOptions =
        ExportOptions(includeHealth, if (redact) LogRedactor(SetupSession.state.value.packagePrefix) else null)

    /** What the review sheet shows: both sections after [options]. */
    suspend fun preview(context: Context, options: ExportOptions): List<LogExport.SectionPreview> = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        synchronized(lock) { appContext = app }
        synchronized(lock) { buffers.values.toList() }.forEach { it.flush() }
        LogExport.preview(sections(app), options)
    }

    /** Writes both devices' logs into the document at [uri], each line through [options]. */
    suspend fun exportTo(context: Context, uri: Uri, options: ExportOptions) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        synchronized(lock) { appContext = app }
        synchronized(lock) { buffers.values.toList() }.forEach { it.flush() }
        val now = System.currentTimeMillis()
        val serial = runCatching { AppCatalogue.current.serial }.getOrDefault(0L)
        val out = app.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("Could not open the export file")
        out.use { LogExport.write(it, LogExport.header(BuildConfig.VERSION_NAME, now, serial), sections(app), options) }
    }

    private fun sections(app: Context): List<LogExport.Section> {
        val current = _state.value
        return listOf(
            LogExport.Section("WATCH", current.watch.deviceLabel, fileFor(app, LogDevice.Watch)),
            LogExport.Section("PHONE", current.phone.deviceLabel, fileFor(app, LogDevice.Phone)),
        )
    }

    private fun appContextOrNull(): Context? = synchronized(lock) { appContext }

    fun exportFileName(nowMillis: Long = System.currentTimeMillis()): String = LogExport.fileName(nowMillis)

    // ---- capture, driven by DeviceLogService ----

    /** Starts the capture coroutines; a second call while one runs does nothing. */
    internal fun beginCapture(context: Context) {
        val app = context.applicationContext
        synchronized(lock) {
            appContext = app
            if (captureJob?.isActive == true) return
            _state.update {
                // A service started without [start] (it is not sticky, so only a direct start) still gets the time limit.
                val startedAt = it.startedAtMillis ?: now()
                it.copy(capturing = true, startedAtMillis = startedAt, deadlineMillis = it.deadlineMillis ?: CaptureWindow.deadline(startedAt))
            }
            captureJob = scope.launch { capture(app) }
        }
    }

    /** Ends the capture (the service may already be gone). */
    internal fun endCapture(reason: CaptureStopReason? = null) {
        val job = synchronized(lock) { captureJob.also { captureJob = null } }
        _state.update {
            it.copy(capturing = false, startedAtMillis = null, deadlineMillis = null, stopReason = reason ?: it.stopReason)
        }
        job?.cancel()
        // The buffers are written until the capture coroutines end; the job re-checks the age and reschedules if early.
        appContextOrNull()?.let { LogPurgeScheduler.schedule(it, CaptureWindow.RETENTION_MS) }
    }

    private suspend fun capture(app: Context) {
        val watch = LogDevice.Watch
        val phone = LogDevice.Phone
        val includeHealth = _state.value.includeHealth
        val runnerFor = mapOf(
            watch to newRunner(watch, WatchLogSource(WatchLink.get(app)), bufferFor(watch, app)!!, includeHealth),
            phone to newRunner(phone, PhoneLogSource(app), bufferFor(phone, app)!!, includeHealth),
        )
        synchronized(lock) { runners.putAll(runnerFor) }
        try {
            coroutineScope {
                launch { runnerFor.getValue(watch).run() }
                launch { runnerFor.getValue(phone).run() }
                launch {
                    while (true) {
                        publish()
                        delay(PUBLISH_INTERVAL_MS)
                    }
                }
                launch {
                    // The time limit: the recording ends by itself at the (possibly extended) deadline.
                    CaptureWindow.awaitDeadline(now, { _state.value.deadlineMillis ?: Long.MIN_VALUE })
                    scope.launch { endCapture(CaptureStopReason.TimedOut) }
                }
                launch {
                    AdbPresence.state.collect { presence ->
                        val now = _state.value
                        if (presence.watchAvailable && now.watch.status is LogLinkStatus.Disconnected) runnerFor.getValue(watch).retry()
                        if (presence.phoneAvailable && now.phone.status is LogLinkStatus.Disconnected) runnerFor.getValue(phone).retry()
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                synchronized(lock) { runners.clear() }
                publish()
                synchronized(lock) { buffers.values.toList() }.forEach { it.flush() }
                _state.update {
                    it.copy(
                        capturing = false,
                        watch = it.watch.copy(status = LogLinkStatus.Idle),
                        phone = it.phone.copy(status = LogLinkStatus.Idle),
                    )
                }
            }
        }
    }

    private fun newRunner(device: LogDevice, source: DeviceLogSource, buffer: LogBuffer, includeHealth: Boolean) = DeviceLogRunner(
        source = source,
        targets = { PackageTargets.of(AppCatalogue.current, device, SetupSession.state.value.packagePrefix) },
        // Without health data the night journal is not read and known health lines never reach the file.
        sink = if (includeHealth) buffer else HealthLineFilter.filtering(buffer),
        readJournal = device == LogDevice.Watch && includeHealth,
        listener = object : RunnerListener {
            override fun status(status: LogLinkStatus) = update(device) { it.copy(status = status) }
            override fun label(label: String?) = update(device) { it.copy(deviceLabel = label ?: it.deviceLabel) }
            override fun packages(packages: List<String>) = update(device) { it.copy(packages = packages) }
        },
    )

    private val published = HashMap<LogDevice, Long>()

    /** Pushes line counts and tails of buffers that changed, and flushes the ones due. */
    private fun publish() {
        for (device in LogDevice.entries) {
            val buffer = synchronized(lock) { buffers[device] } ?: continue
            buffer.flushIfDue()
            if (published[device] == buffer.revision) continue
            published[device] = buffer.revision
            val count = buffer.lineCount
            val tail = buffer.tail()
            update(device) { it.copy(lineCount = count, tail = tail) }
        }
    }

    private fun update(device: LogDevice, change: (DeviceLogState) -> DeviceLogState) {
        _state.update {
            if (device == LogDevice.Watch) it.copy(watch = change(it.watch)) else it.copy(phone = change(it.phone))
        }
    }

    /**
     * Adds diagnostic lines of the patcher itself (one per line of [message], under [tag], in logcat `threadtime`
     * form) to the PHONE recording while one runs; does nothing otherwise. Only the callers' own diagnostics reach
     * the file this way (today the developer mode step's Health Platform version and screen dumps, tag DevMode),
     * not everything the patcher logs, so recording keeps the scope the Device logs screen describes.
     */
    fun note(tag: String, message: String) {
        if (!_state.value.capturing) return
        // The same buffer the capture opens (bufferFor keeps one per device), created here when a line comes in before
        // the capture coroutine got to it, so nothing noted right after Start is lost.
        val buffer = bufferFor(LogDevice.Phone) ?: return
        val stamp = NOTE_TIME.format(java.time.LocalDateTime.now())
        val prefix = String.format(java.util.Locale.ROOT, "%s %5d %5d I %s: ", stamp, android.os.Process.myPid(), android.os.Process.myTid(), tag)
        // Best effort: a failed write of the recording only loses these lines, never the caller's result.
        try {
            message.lines().forEach { buffer.append(prefix + it) }
        } catch (e: java.io.IOException) {
            android.util.Log.w("DeviceLogs", "note not recorded: ${e.javaClass.simpleName}")
        }
    }

    private fun bufferFor(device: LogDevice, context: Context? = null): LogBuffer? = synchronized(lock) {
        buffers[device] ?: (context ?: appContext)?.let { ctx ->
            LogBuffer(fileFor(ctx, device)).also { buffers[device] = it }
        }
    }

    private fun dirOf(context: Context): File = File(context.cacheDir, DIR)

    private fun fileFor(context: Context, device: LogDevice): File =
        File(dirOf(context), if (device == LogDevice.Watch) "watch.txt" else "phone.txt")
}
