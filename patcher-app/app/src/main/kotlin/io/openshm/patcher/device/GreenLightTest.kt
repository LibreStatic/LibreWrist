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

    /** Most of the [readings] were marked usable, but they barely change: a very weak pulse at best (#103). */
    data class Weak(val readings: Int) : GreenLightResult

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

    /** The watch ran the plain 25 Hz test instead of the mode asked for: its apps predate the test modes. */
    data object NeedsRebuild : GreenLightResult
}

/** A green path of the watch's Health Tracking Service; [label] starts its `GreenProbe` lines. */
enum class GreenLightSource(val label: String) {
    /** PPG_CONTINUOUS, 25 Hz: the path of the plain test. */
    Continuous("PPG_CONTINUOUS[GREEN]"),

    /** PPG_ON_DEMAND, 100 Hz: the path the blood pressure measurement reads. */
    OnDemand("PPG_ON_DEMAND[GREEN]"),
}

/** Which green paths one test opens; [property] is the watch's mode value (`GreenProbeDriver.MODE_PROP`). */
enum class GreenLightMode(val property: String, val sources: List<GreenLightSource>) {
    /** The plain test. The empty value is also what watch apps without modes expect. */
    Continuous("", listOf(GreenLightSource.Continuous)),
    OnDemand("on_demand", listOf(GreenLightSource.OnDemand)),

    /** Both paths open at the same time, as during a blood pressure measurement with its probe. */
    Both("both", listOf(GreenLightSource.OnDemand, GreenLightSource.Continuous)),
}

/** What one test found for each green path of its [mode], in the mode's order. */
data class GreenLightReport(val mode: GreenLightMode, val results: Map<GreenLightSource, GreenLightResult>) {
    /** The result of [source], or Unavailable when the mode did not open it. */
    operator fun get(source: GreenLightSource): GreenLightResult = results[source] ?: GreenLightResult.Unavailable

    /** The one result every path shares (a run that never reached the sensors), or null when they differ. */
    val shared: GreenLightResult? get() = results.values.distinct().singleOrNull()

    companion object {
        /** The same [result] for every path of [mode]. */
        fun all(mode: GreenLightMode, result: GreenLightResult) = GreenLightReport(mode, mode.sources.associateWith { result })
    }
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

/** One line of the watch's `GreenProbe` log about a standalone run (of one green path). */
sealed interface GreenLightLine {
    data object Start : GreenLightLine

    /** [weak]: the statistics lines of the run stay near the sensor's noise ([GreenLightTest.isWeak]). */
    data class Done(val readings: Int, val statuses: Map<Int, Int>, val weak: Boolean = false) : GreenLightLine
    data class Failed(val reason: String) : GreenLightLine
}

/**
 * The developer action "Test green light" (#42): asks the watch to read the raw green PPG of
 * PPG_CONTINUOUS on its own for about 20 seconds (watch-mod `GreenProbeDriver`, no blood pressure
 * measurement and no calibration screen) and reports what came out. A [GreenLightMode] may ask for
 * PPG_ON_DEMAND (100 Hz) instead, or for both at once: the mode property [modePropertyFor] is set
 * before the nonce, and each path logs its own lines. Watch apps built before the modes ignore the
 * property and run the plain test, which [GreenLightResult.NeedsRebuild] reports. The request is the system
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
    /** The plain test (PPG_CONTINUOUS only). */
    suspend fun run(onPhase: (GreenLightPhase) -> Unit = {}): GreenLightResult =
        run(GreenLightMode.Continuous, onPhase)[GreenLightSource.Continuous]

    suspend fun run(mode: GreenLightMode, onPhase: (GreenLightPhase) -> Unit = {}): GreenLightReport {
        if (!paired()) return GreenLightReport.all(mode, GreenLightResult.NotPaired)
        val pkg = watchPackage(prefix()) ?: return GreenLightReport.all(mode, GreenLightResult.Unavailable)
        onPhase(GreenLightPhase.Preparing)
        // Held until the clear below is done, also for a cancelled run, so a new run (from any screen) waits for it.
        return lock.withLock { runLocked(pkg, mode, onPhase) }
    }

    private suspend fun runLocked(pkg: String, mode: GreenLightMode, onPhase: (GreenLightPhase) -> Unit): GreenLightReport {
        val id = nonce().toString()
        // Clear the nonce afterwards, once the set may have reached the watch: left set, a later start of
        // the watch app would run the probe again (the watch also ignores a nonce older than 2 minutes).
        try {
            // The mode first: the watch reads it when it sees the new nonce. Always set, so a mode a killed run
            // left behind cannot change this run, and bound to this nonce, so the watch ignores it for any other
            // request (one from a phone without modes included).
            val setMode = exec("setprop ${modePropertyFor(prefix())} ${quoted(modeValue(mode, id))}")
            if (setMode == null || !setMode.isSuccess) return GreenLightReport.all(mode, GreenLightResult.Unavailable)
            val set = exec("setprop ${propertyFor(prefix())} $id")
            if (set == null || !set.isSuccess) return GreenLightReport.all(mode, GreenLightResult.Unavailable)
            onPhase(GreenLightPhase.StartingSensor)
            return await(pkg, id, mode, onPhase)
        } finally {
            // Also when the caller is cancelled (Settings closed mid-test): the clear must still run. The nonce
            // first: a watch that still sees it then also still sees its mode.
            withContext(NonCancellable) {
                exec("setprop ${propertyFor(prefix())} ''")
                exec("setprop ${modePropertyFor(prefix())} ''")
            }
        }
    }

    private suspend fun await(pkg: String, id: String, mode: GreenLightMode, onPhase: (GreenLightPhase) -> Unit): GreenLightReport {
        fun all(result: GreenLightResult) = GreenLightReport.all(mode, result)
        var waited = 0L
        var startedAt: Long? = null
        // Reports the phase for the lines just read; the first Start line fixes the measuring start time.
        fun report(lines: List<SourcedLine>) {
            if (startedAt == null && lines.any { it.line is GreenLightLine.Start }) startedAt = now()
            val from = startedAt ?: return
            if (lines.any { it.line !is GreenLightLine.Start }) return
            val elapsed = now() - from
            onPhase(if (elapsed >= RUN_MS) GreenLightPhase.Analyzing else GreenLightPhase.Measuring(elapsed))
        }
        pause(START_WAIT_MS)
        waited += START_WAIT_MS
        var lines = readLines(id) ?: return all(GreenLightResult.Unavailable)
        report(lines)
        if (lines.isEmpty()) {
            // Restarting the app would end a blood pressure measurement the inert driver cannot refuse.
            // Only the running SHM process counts: a killed one may have left a start line without a stop.
            // pidof exits 1 with no output when the app is not running; null means the shell itself failed.
            when (bloodPressureActive(pkg)) {
                null -> return all(GreenLightResult.Unavailable)
                true -> return all(GreenLightResult.Busy)
                false -> Unit
            }
            if (!restartWatchApp(pkg)) return all(GreenLightResult.Unavailable)
        }
        while (true) {
            outcome(mode, lines)?.let { return it }
            if (waited >= TOTAL_WAIT_MS) {
                if (startedAt == null) return all(GreenLightResult.NoResponse)
                // Paths that ended keep their result; the others never answered in time.
                return GreenLightReport(mode, mode.sources.associateWith { source ->
                    lines.firstOrNull { it.source == source && it.line !is GreenLightLine.Start }?.let { resultOf(it.line) }
                        ?: GreenLightResult.Unavailable
                })
            }
            pause(POLL_MS)
            waited += POLL_MS
            lines = readLines(id) ?: return all(GreenLightResult.Unavailable)
            report(lines)
        }
    }

    private suspend fun readLines(id: String): List<SourcedLine>? {
        val result = exec("logcat -d -s GreenProbe:I")
        if (result == null || !result.isSuccess) return null
        return parseRun(result.stdout, id)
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

        private val DONE = Regex("""^done: n=(\d+) st=\{([^}]*)\}""")

        /** The mean sample-to-sample difference at the end of a statistics line (`GreenProbe.Stats.format`). */
        private val MAD = Regex("""\bmad=(\d+(?:\.\d+)?)""")

        /**
         * A run whose typical sample-to-sample difference is below this has a very weak signal at best. Measured at
         * 25 Hz: 23 to 32 with the green light unusable (#42) and in #103, against 660 to 1400 on a worn watch whose
         * green light works. At 100 Hz it was 23 to 40; a pulse changes about four times less from one sample to the
         * next there, so the limit stays close to that. This low, most of the difference is noise, so it does not
         * tell a weak pulse from none: the raw samples of #103 have one of about 250 counts.
         */
        const val WEAK_MAD = 60.0

        /** The property watch-mod reads (`GreenProbeDriver.PROP`, `debug.shminterop.green_probe` in the source). */
        fun propertyFor(prefix: String): String = "debug.$prefix.green_probe"

        /** The mode property (`GreenProbeDriver.MODE_PROP`, `debug.shminterop.green_probe_mode` in the source). */
        fun modePropertyFor(prefix: String): String = "debug.$prefix.green_probe_mode"

        /** The mode property value of [mode] for the request [nonce]: `<mode>@<nonce>`, empty for the plain test. */
        internal fun modeValue(mode: GreenLightMode, nonce: String): String =
            if (mode.property.isEmpty()) "" else "${mode.property}@$nonce"

        /** A setprop value: the empty one as '' (mode values are plain words). */
        private fun quoted(value: String) = value.ifEmpty { "''" }

        /**
         * The report once [lines] settle the run of [mode], or null while it goes on. Watch apps without modes
         * run the plain test whatever the mode, so a PPG_CONTINUOUS start where none was asked for, or a
         * PPG_CONTINUOUS start and end with no PPG_ON_DEMAND line at all (the new driver logs every start line
         * first), means they need a rebuild. A PPG_CONTINUOUS failure with no start line is a refusal of the
         * request itself (expired, already run, unknown mode), which the driver logs before it picks the paths:
         * it ends every path with that failure, since a rebuild would not fix it.
         */
        internal fun outcome(mode: GreenLightMode, lines: List<SourcedLine>): GreenLightReport? {
            if (mode != GreenLightMode.Continuous) {
                val continuous = lines.filter { it.source == GreenLightSource.Continuous }
                val continuousStarted = continuous.any { it.line is GreenLightLine.Start }
                if (!continuousStarted) {
                    continuous.firstOrNull { it.line is GreenLightLine.Failed }?.let { return GreenLightReport.all(mode, resultOf(it.line)) }
                }
                val continuousEnded = continuous.any { it.line !is GreenLightLine.Start }
                val anyOnDemand = lines.any { it.source == GreenLightSource.OnDemand }
                val old = continuousStarted && when (mode) {
                    GreenLightMode.OnDemand -> true
                    else -> continuousEnded && !anyOnDemand
                }
                if (old) return GreenLightReport.all(mode, GreenLightResult.NeedsRebuild)
            }
            val ends = mode.sources.associateWith { source ->
                lines.firstOrNull { it.source == source && it.line !is GreenLightLine.Start }?.line
            }
            if (ends.values.any { it == null }) return null
            return GreenLightReport(mode, ends.mapValues { resultOf(it.value!!) })
        }

        /** The line of the run [nonce] of [source] in one `logcat` line, or null for any other line. */
        fun parseLine(line: String, nonce: String, source: GreenLightSource = GreenLightSource.Continuous): GreenLightLine? {
            val head = source.label + " standalone " + nonce + " "
            val at = line.indexOf(head)
            if (at < 0) return null
            val rest = line.substring(at + head.length).trim()
            if (rest == "start") return GreenLightLine.Start
            if (rest.startsWith("failed: ")) return GreenLightLine.Failed(rest.removePrefix("failed: ").trim())
            val done = DONE.find(rest) ?: return null
            val statuses = done.groupValues[2].split(',').mapNotNull { part ->
                val (key, count) = part.split(':', limit = 2).takeIf { it.size == 2 } ?: return@mapNotNull null
                (key.trim().toIntOrNull() ?: return@mapNotNull null) to (count.trim().toIntOrNull() ?: return@mapNotNull null)
            }.toMap()
            return GreenLightLine.Done(done.groupValues[1].toInt(), statuses)
        }

        /** The line of the run [nonce] of any green path, with its path. */
        internal fun parseSourcedLine(line: String, nonce: String): SourcedLine? =
            GreenLightSource.entries.firstNotNullOfOrNull { source -> parseLine(line, nonce, source)?.let { SourcedLine(source, it) } }

        /** The lines of the run [nonce] in a whole `logcat` output; each end line knows whether its signal was weak. */
        internal fun parseRun(log: String, nonce: String): List<SourcedLine> {
            // The statistics lines carry no nonce: those of a path belong to this run from its start line on.
            val mads = mutableMapOf<GreenLightSource, MutableList<Double>>()
            return log.lineSequence().mapNotNull { text ->
                val parsed = parseSourcedLine(text, nonce)
                if (parsed == null) {
                    val source = GreenLightSource.entries.firstOrNull { it.label + " green: " in text }
                    MAD.find(text)?.let { mads[source]?.add(it.groupValues[1].toDouble()) }
                    return@mapNotNull null
                }
                when (val line = parsed.line) {
                    GreenLightLine.Start -> parsed.also { mads[it.source] = mutableListOf() }
                    is GreenLightLine.Done -> parsed.copy(line = line.copy(weak = isWeak(mads[parsed.source].orEmpty())))
                    is GreenLightLine.Failed -> parsed
                }
            }.toList()
        }

        /**
         * Whether the statistics lines of a run, as their [mads] in order, stay near the noise. The first one is left
         * out: the reading settles there, with a large swing even without a pulse. The median, so one movement does
         * not hide a weak run. False with fewer than two lines left, which is too little to tell.
         */
        internal fun isWeak(mads: List<Double>): Boolean {
            val settled = mads.drop(1).sorted()
            if (settled.size < 2) return false
            // The mean of the two middle values; both are the same one for an odd count.
            val median = (settled[(settled.size - 1) / 2] + settled[settled.size / 2]) / 2
            return median < WEAK_MAD
        }

        fun resultOf(line: GreenLightLine): GreenLightResult = when (line) {
            GreenLightLine.Start -> GreenLightResult.Unavailable
            is GreenLightLine.Done -> when {
                line.readings == 0 -> GreenLightResult.NoReadings
                (line.statuses[0] ?: 0) * 2 > line.readings && line.weak -> GreenLightResult.Weak(line.readings)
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

/** One parsed `GreenProbe` line and the green path it is about. */
internal data class SourcedLine(val source: GreenLightSource, val line: GreenLightLine)
