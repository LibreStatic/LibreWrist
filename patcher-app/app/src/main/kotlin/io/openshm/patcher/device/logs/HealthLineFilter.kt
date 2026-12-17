package io.openshm.patcher.device.logs

/**
 * Recognises the log lines that carry health data written by our own code in the patched apps
 * (watch-mod): ECG signal statistics and per-beat heart rate (`EcgAdapter`), the SpO2 adapter's night
 * windows, events, signal statistics and red/IR ratio (`SpO2Adapter`), the blood pressure PPG statistics
 * (`BpAdapter`), the opt-in raw PPG wire dump of the blood pressure measurement (`PpgWireDump`, tag
 * `PpgWire`, every line), the green statistics of the #42 probe beside it (`GreenProbe`; its standalone start, done and failed lines only count readings and stay), the irregular heart rhythm adapter's raw PPG samples and window statistics (`IhrnAdapter`,
 * which logs under the shared `ShmInterop` tag), the sleep-state test driver (`ApneaTestDriver`), and the
 * night journal lines the capture reads (`spo2-journal <pkg> ...`). Vendor apps may log health values in their
 * own words; those cannot be recognised here, and the screen says so.
 */
object HealthLineFilter {
    /** Tag to message prefixes that mark a health line; an empty list means every line of that tag. */
    val HEALTH_TAGS: Map<String, List<String>> = mapOf(
        "EcgAdapter" to listOf("stats:", "beats:"),
        "SpO2Adapter" to listOf("GET_DATA", "cmd GET_DATA", "night", "SIMULATION", "stats:", "orientation:"),
        "BpAdapter" to listOf("stats:"),
        "PpgWire" to emptyList(),
        "GreenProbe" to listOf("PPG_CONTINUOUS[GREEN] green:", "PPG_ON_DEMAND[GREEN] green:"),
        "ShmInterop" to listOf("single:", "window:"),
        "ApneaTestDriver" to emptyList(),
    )

    /** Night journal lines appended by the capture; `spo2-journal:` (with a colon) is only a diagnostic. */
    private const val JOURNAL_PREFIX = "spo2-journal "

    /** `MM-DD HH:MM:SS.mmm  pid  tid L tag: message` (logcat `threadtime`). */
    private val THREADTIME = Regex("""^\d\d-\d\d \d\d:\d\d:\d\d\.\d+\s+\d+\s+\d+\s+[VDIWEFA]\s+(.*?)\s*: (.*)$""")

    fun isHealth(line: String): Boolean {
        if (line.startsWith(JOURNAL_PREFIX)) return true
        val match = THREADTIME.find(line) ?: return false
        val prefixes = HEALTH_TAGS[match.groupValues[1].trim()] ?: return false
        val message = match.groupValues[2].trimStart()
        return prefixes.isEmpty() || prefixes.any { message.startsWith(it) }
    }

    /** A sink that drops health lines before they reach [next]. */
    fun filtering(next: LogSink): LogSink = LogSink { line -> if (!isHealth(line)) next.append(line) }
}
