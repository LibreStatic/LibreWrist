package io.openshm.patcher.device

import io.openshm.patcher.adb.ShellResult
import io.openshm.patcher.data.AppCatalogue
import io.openshm.patcher.data.Device
import io.openshm.patcher.data.SetupSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** What the standalone green light test found. */
sealed interface GreenLightResult {
    /** Most of the [readings] were usable (status 0): [valid] of them. */
    data class Works(val readings: Int, val valid: Int = readings) : GreenLightResult

    /** Readings arrived but most were marked unusable; [statuses] maps each status to its count. */
    data class NoSignal(val readings: Int, val statuses: Map<Int, Int>) : GreenLightResult

    /** The run ended without a single reading. */
    data object NoReadings : GreenLightResult

    /** The Health Tracking Service refused the tracker: Health Platform developer mode is off. */
    data object DevModeOff : GreenLightResult

    /** A blood pressure measurement was running or started meanwhile. */
    data object Busy : GreenLightResult

    /** The watch reported another reason it could not read the green light. */
    data class Failed(val reason: String) : GreenLightResult

    data object NotPaired : GreenLightResult

    /** The commands could not run, or the run started but no result line arrived in time. */
    data object Unavailable : GreenLightResult

    /** Nothing on the watch ever answered the request: its apps most likely lack the green probe driver. */
    data object NoResponse : GreenLightResult
}

/** Where a running green light test is, for the progress screen. */
sealed interface GreenLightPhase {
    /** Before the request is sent to the watch. */
    data object Preparing : GreenLightPhase

    /** The request is set; the watch starts the sensor (this also covers a restart of the watch app). */
    data object StartingSensor : GreenLightPhase

    /** The watch reads the sensor: [elapsedMs] of [totalMs]. */
    data class Measuring(val elapsedMs: Long, val totalMs: Long = GreenLightTest.RUN_MS) : GreenLightPhase

    /** The measuring time is over; the result line has not arrived yet. */
    data object Analyzing : GreenLightPhase
}

/** One line of the watch's `GreenProbe` log about a standalone run. */
sealed interface GreenLightLine {
    data object Start : GreenLightLine
    data class Done(val readings: Int, val statuses: Map<Int, Int>) : GreenLightLine
    data class Failed(val reason: String) : GreenLightLine
}

/**
 * The developer action "Test green light" (#42): asks the watch to read the raw green PPG of
 * PPG_CONTINUOUS on its own for about 20 seconds (watch-mod `GreenProbeDriver`, no blood pressure
 * measurement and no calibration screen) and reports what came out. The request is the system
 * property [propertyFor] the watch build's package prefix, whose value is a nonce: a new value starts
 * one run, so repeating the test needs no cleanup and the value is left in place afterwards. The
 * watch logs only counts for the run (tag `GreenProbe`, lines `standalone <nonce> start|done|failed`),
 * which [parseLine] reads back over `logcat`.
 *
 * The watch driver only polls the property if it existed when the Samsung Health Monitor process
 * started, so when no start line shows up the watch app is closed and opened again, and starts
 * polling with the nonce already set. [shell] runs one command on the watch (null when it could not
 * run); [pause] and [nonce] are injectable for tests.
 */
class GreenLightTest(
    private val paired: () -> Boolean,
    /** The package prefix the watch apps were built with (the `shminterop` placeholder in a test). */
    private val prefix: () -> String = { PpgDumpOption.PLACEHOLDER },
    /** The installed watch Samsung Health Monitor package for the prefix, or null when none is known. */
    private val watchPackage: (prefix: String) -> String?,
    private val nonce: () -> Long = { System.currentTimeMillis() },
    private val pause: suspend (millis: Long) -> Unit = { delay(it) },
    /** Milliseconds on a monotonic clock; only differences are used. */
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
    /** Serializes runs, cleanup included: one run's late clear must never erase the next run's request. */
    private val lock: Mutex = RUN_LOCK,
    private val shell: suspend (command: String) -> ShellResult?,
) {
    suspend fun run(onPhase: (GreenLightPhase) -> Unit = {}): GreenLightResult {
        if (!paired()) return GreenLightResult.NotPaired
        val pkg = watchPackage(prefix()) ?: return GreenLightResult.Unavailable
        onPhase(GreenLightPhase.Preparing)
        // Held until the clear below is done, also for a cancelled run, so a new run (from any screen) waits for it.
        return lock.withLock { runLocked(pkg, onPhase) }
    }

    private suspend fun runLocked(pkg: String, onPhase: (GreenLightPhase) -> Unit): GreenLightResult {
        val id = nonce().toString()
        // Clear the nonce afterwards, once the set may have reached the watch: left set, a later start of
        // the watch app would run the probe again (the watch also ignores a nonce older than 2 minutes).
        try {
            val set = exec("setprop ${propertyFor(prefix())} $id")
            if (set == null || !set.isSuccess) return GreenLightResult.Unavailable
            onPhase(GreenLightPhase.StartingSensor)
            return await(pkg, id, onPhase)
        } finally {
            // Also when the caller is cancelled (Settings closed mid-test): the clear must still run.
            withContext(NonCancellable) { exec("setprop ${propertyFor(prefix())} ''") }
        }
    }

    private suspend fun await(pkg: String, id: String, onPhase: (GreenLightPhase) -> Unit): GreenLightResult {
        var waited = 0L
        var startedAt: Long? = null
        // Reports the phase for the lines just read; the first Start line fixes the measuring start time.
        fun report(lines: List<GreenLightLine>) {
            if (startedAt == null && lines.any { it is GreenLightLine.Start }) startedAt = now()
            val from = startedAt ?: return
            if (lines.any { it !is GreenLightLine.Start }) return
            val elapsed = now() - from
            onPhase(if (elapsed >= RUN_MS) GreenLightPhase.Analyzing else GreenLightPhase.Measuring(elapsed))
        }
        pause(START_WAIT_MS)
        waited += START_WAIT_MS
        var lines = readLines(id) ?: return GreenLightResult.Unavailable
        report(lines)
        if (lines.isEmpty()) {
            // Restarting the app would end a blood pressure measurement the inert driver cannot refuse.
            // Only the running SHM process counts: a killed one may have left a start line without a stop.
            // pidof exits 1 with no output when the app is not running; null means the shell itself failed.
            when (bloodPressureActive(pkg)) {
                null -> return GreenLightResult.Unavailable
                true -> return GreenLightResult.Busy
                false -> Unit
            }
            if (!restartWatchApp(pkg)) return GreenLightResult.Unavailable
        }
        while (true) {
            lines.firstOrNull { it !is GreenLightLine.Start }?.let { return resultOf(it) }
            if (waited >= TOTAL_WAIT_MS) return if (startedAt == null) GreenLightResult.NoResponse else GreenLightResult.Unavailable
            pause(POLL_MS)
            waited += POLL_MS
            lines = readLines(id) ?: return GreenLightResult.Unavailable
            report(lines)
        }
    }

    private suspend fun readLines(id: String): List<GreenLightLine>? {
        val result = exec("logcat -d -s GreenProbe:I")
        if (result == null || !result.isSuccess) return null
        return result.stdout.lineSequence().mapNotNull { parseLine(it, id) }.toList()
    }

    /**
     * Whether the running watch app process holds a blood pressure measurement; null when the shell failed.
     * pidof exits 1 with no output when the app is not running: no process, no measurement.
     */
    private suspend fun bloodPressureActive(pkg: String): Boolean? {
        val pidof = exec("pidof $pkg") ?: return null
        if (pidof.exitCode == 1 && pidof.stdout.isBlank() && pidof.stderr.isBlank()) return false
        if (!pidof.isSuccess) return null
        // Any other answer without a pid is malformed: unknown, never "no process".
        val pid = pidof.stdout.trim().split(Regex("\\s+")).firstOrNull()?.toIntOrNull() ?: return null
        val bp = exec("logcat -d --pid=$pid -s BpAdapter:I")
        if (bp == null || !bp.isSuccess) return null
        return bloodPressureRunning(bp.stdout)
    }

    /** Closes and opens the watch app; false when its launcher could not be found or started. */
    private suspend fun restartWatchApp(pkg: String): Boolean {
        // Resolve first: without a launcher the app could not be reopened, so it must not be stopped.
        val resolved = exec("cmd package resolve-activity --brief -c android.intent.category.LAUNCHER $pkg")
        val activity = resolved?.takeIf { it.isSuccess }?.let { parseLauncher(it.stdout, pkg) } ?: return false
        // Stop and start as one step: a cancellation between them would leave the watch app closed.
        val caller = currentCoroutineContext()
        return withContext(NonCancellable) {
            val start = ReturnAfterPairing.command(pkg, activity)
            // Cancelled before the stop was sent: send nothing. The measurement check above may be stale by now, and
            // a stop that never reached the watch needs no relaunch.
            if (!caller.isActive) return@withContext false
            val stopped = exec("am force-stop $pkg")
            if (stopped == null || !stopped.isSuccess) return@withContext false
            // Cancelled meanwhile: withdraw the request first, so the reopened app finds no nonce and starts no probe.
            if (!caller.isActive) exec("setprop ${propertyFor(prefix())} ''")
            val started = exec(start)
            // A cancel that lands during the launch is not recovered with a second stop: a blood pressure measurement
            // could begin in the new process between any check and that stop. The final clear withdraws the request;
            // a probe the new app already accepted runs to its end (up to 20 seconds), as for any cancelled test.
            started != null && started.isSuccess
        }
    }

    private suspend fun exec(command: String): ShellResult? = try {
        shell(command)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    companion object {
        /** Wait before looking for the start line: the watch polls its property every 2 seconds. */
        const val START_WAIT_MS = 4_000L
        const val POLL_MS = 3_000L

        /** The watch run lasts 20 seconds; this leaves room for a restarted app and the log. */
        const val TOTAL_WAIT_MS = 45_000L

        /** How long the watch reads the sensor. */
        const val RUN_MS = 20_000L

        /** One green light test at a time in this process. */
        private val RUN_LOCK = Mutex()

        private const val SOURCE = "PPG_CONTINUOUS[GREEN] standalone "
        private val DONE = Regex("""^done: n=(\d+) st=\{([^}]*)\}""")

        /** The property watch-mod reads (`GreenProbeDriver.PROP`, `debug.shminterop.green_probe` in the source). */
        fun propertyFor(prefix: String): String = "debug.$prefix.green_probe"

        /** The line of the run [nonce] in one `logcat` line, or null for any other line. */
        fun parseLine(line: String, nonce: String): GreenLightLine? {
            val at = line.indexOf(SOURCE + nonce + " ")
            if (at < 0) return null
            val rest = line.substring(at + SOURCE.length + nonce.length + 1).trim()
            if (rest == "start") return GreenLightLine.Start
            if (rest.startsWith("failed: ")) return GreenLightLine.Failed(rest.removePrefix("failed: ").trim())
            val done = DONE.find(rest) ?: return null
            val statuses = done.groupValues[2].split(',').mapNotNull { part ->
                val (key, count) = part.split(':', limit = 2).takeIf { it.size == 2 } ?: return@mapNotNull null
                (key.trim().toIntOrNull() ?: return@mapNotNull null) to (count.trim().toIntOrNull() ?: return@mapNotNull null)
            }.toMap()
            return GreenLightLine.Done(done.groupValues[1].toInt(), statuses)
        }

        fun resultOf(line: GreenLightLine): GreenLightResult = when (line) {
            GreenLightLine.Start -> GreenLightResult.Unavailable
            is GreenLightLine.Done -> when {
                line.readings == 0 -> GreenLightResult.NoReadings
                (line.statuses[0] ?: 0) * 2 > line.readings -> GreenLightResult.Works(line.readings, line.statuses[0] ?: 0)
                else -> GreenLightResult.NoSignal(line.readings, line.statuses)
            }
            is GreenLightLine.Failed -> when {
                line.reason == "SDK_POLICY_ERROR" -> GreenLightResult.DevModeOff
                line.reason.startsWith("skipped") || line.reason.startsWith("superseded") -> GreenLightResult.Busy
                else -> GreenLightResult.Failed(line.reason)
            }
        }

        /**
         * The `package/activity` line of `cmd package resolve-activity --brief`, as the activity class
         * (relative names such as `.Main` stay as they are), or null when [output] has no such line for [pkg].
         */
        /** True when the last BpAdapter `start:` line in [log] comes after its last `stop` line. */
        fun bloodPressureRunning(log: String): Boolean {
            var running = false
            for (line in log.lineSequence()) {
                val at = line.indexOf("BpAdapter: ")
                if (at < 0) continue
                val message = line.substring(at + "BpAdapter: ".length).trim()
                if (message.startsWith("start:")) running = true
                else if (message == "stop") running = false
            }
            return running
        }

        fun parseLauncher(output: String, pkg: String): String? =
            output.lineSequence().map { it.trim() }.lastOrNull { it.startsWith("$pkg/") }?.substringAfter('/')?.ifEmpty { null }

        /** The watch Samsung Health Monitor package: the watch output the Health Platform notes as needing developer mode. */
        fun watchPackageFor(prefix: String): String? {
            val catalogue = AppCatalogue.current
            val ids = catalogue.platform.healthPlatform.requiredBy
            return catalogue.outputs.firstOrNull { it.device == Device.Watch && it.id in ids }?.packageName(prefix)
        }

        /** Runs commands under a short [AdbPurpose.Diagnostics] lease, connecting to the remembered watch. */
        fun over(link: WatchLink) = GreenLightTest(
            paired = { link.rememberedHost != null },
            prefix = { SetupSession.state.value.packagePrefix },
            watchPackage = ::watchPackageFor,
        ) { command ->
            link.withLease(AdbPurpose.Diagnostics) { lease -> lease.client().shell(command) }
        }
    }
}
