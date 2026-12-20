package io.openshm.patcher.device

import io.openshm.patcher.adb.AdbClient
import io.openshm.patcher.engine.HealthPlatform
import kotlinx.coroutines.delay

/**
 * Health Platform developer mode on the watch, driven over watch ADB. The flag itself is internal to the
 * service, so it is read from the service's settings screen, which shows a subtitle view under its title
 * while the mode is on, and turned on by tapping that title several times (docs/health-tracking-protocol.md
 * §8). Both are found by view id, so the watch's language does not matter. The package, screen, view ids
 * and tap count are the catalogue's `platform.healthPlatform`.
 *
 * HP 1.8 layout facts (docs/health-tracking-protocol.md §8), which are constants here and not catalogue
 * fields: the subtitle is gone. Under the title there is a `feature_mode_container` holding a
 * `developer_mode_button` row ([ROW_ID]), present in the hierarchy at any visibility. The title taps only
 * show or hide that row, not the mode. Tapping the row opens `LicenseActivity` ([LICENSE_ACTIVITY_SUFFIX]),
 * a license notice with Agree / Cancel; Agree opens an On / Off dialog, and the answer toggles the real
 * flag. The flag cannot be read, but `SettingsMainActivity.onCreate` logs `initDevView: isDevMode: <bool>`
 * (tag [LOG_TAG], Log.d), so the state is read by recreating the settings (new task, clear task) and
 * reading that line. The patcher never taps Agree or On: accepting the notice is the user's decision.
 */
class HealthPlatformDevMode(private val platform: HealthPlatform, private val client: suspend () -> AdbClient) {

    /** What the settings screen shows, read from its view hierarchy. */
    data class SettingsScreen(
        val devModeShown: Boolean,
        val titleCenter: Pair<Int, Int>?,
        /** The HP 1.8 developer-mode row exists (at any visibility). */
        val rowLayout: Boolean = false,
        /** Absolute centre of the HP 1.8 developer-mode row while it is visible. */
        val devModeRowCenter: Pair<Int, Int>? = null,
    )

    /** Developer mode as far as it can be told. [Unknown]: HP 1.8 layout but no `isDevMode` log line. */
    enum class DevModeState { On, Off, Unknown }

    /** What [enable] ended with. [NeedsConsent]: the license screen is open on the watch, waiting for the user. */
    enum class EnableResult { On, NeedsConsent, NotSeen }

    /** Receives the branch decisions of the HP 1.8 path, for the app's log. */
    var onDecision: (String) -> Unit = {}

    /** Wakes the watch and brings up the Health Platform settings screen. */
    suspend fun openSettings() {
        val adb = client()
        adb.shell("input keyevent KEYCODE_WAKEUP")
        adb.shell("am start -a ${platform.settingsAction} -n ${platform.settingsComponent}").requireSuccess("am start")
    }

    /** Whether a Health Platform screen is the one in front on the watch. */
    suspend fun settingsInFront(): Boolean = isHealthPlatformInFront(topResumed(), platform)

    /** The activity in front on the watch ("package/class"), or null when none is reported. */
    suspend fun frontActivity(): String? = parseTopResumed(topResumed())

    /**
     * Leaves the Health Platform screens if they are still in front, with BACK presses, so the watch
     * goes back to what was in front before [openSettings]. Stops as soon as another screen is in
     * front; returns whether the Health Platform screens are gone.
     */
    suspend fun leaveSettings(): Boolean {
        repeat(MAX_BACKS) {
            if (!settingsInFront()) return true
            client().shell("input keyevent KEYCODE_BACK")
            delay(BACK_SETTLE_MS)
        }
        return !settingsInFront()
    }

    private suspend fun topResumed(): String =
        client().shell("dumpsys activity activities 2>/dev/null | grep topResumedActivity").stdout

    /**
     * Reads the settings screen's view hierarchy from `dumpsys activity top`. Not a UI Automator
     * dump: ending a UI Automator session "restores" the user rotation, and on a watch worn with the
     * button on the right that flips the screen upside down each time.
     */
    suspend fun readScreen(): SettingsScreen {
        val dump = client().shell("dumpsys activity top", DUMP_TIMEOUT_MS).stdout
        lastDump = dump
        return parseSettingsScreen(dump, platform)
    }

    /** The raw `dumpsys activity top` text of the last [readScreen], for diagnostics. */
    private var lastDump: String = ""

    /** Compact description of the views on the last screen read (see [describeSettingsScreen]). */
    fun lastScreenDescription(): List<String> = describeSettingsScreen(lastDump, platform)

    /** The Health Platform's `versionName`, or null when it cannot be read. */
    suspend fun platformVersion(): String? =
        parseVersionName(client().shell("dumpsys package ${platform.packageName}", DUMP_TIMEOUT_MS).stdout)

    /**
     * Opens the settings and returns the developer-mode state (see [readDevModeState]).
     */
    suspend fun openAndReadState(): DevModeState {
        openSettings()
        delay(SETTLE_MS)
        return readDevModeState()
    }

    /**
     * The developer-mode state, with the settings in front. HP 1.7: the subtitle shows it. HP 1.8 (row
     * layout): [readIsDevModeFresh]; [DevModeState.Unknown] when the log has no line.
     */
    suspend fun readDevModeState(): DevModeState {
        val screen = readScreen()
        if (!screen.rowLayout) return if (screen.devModeShown) DevModeState.On else DevModeState.Off
        return freshState()
    }

    /** HP 1.8 state through [readIsDevModeFresh]; call only on the row layout. */
    suspend fun freshState(): DevModeState {
        val isDevMode = readIsDevModeFresh()
        onDecision("hp18 isDevMode=${isDevMode ?: "no log line"}")
        return when (isDevMode) {
            true -> DevModeState.On
            false -> DevModeState.Off
            null -> DevModeState.Unknown
        }
    }

    /**
     * Recreates the settings screen (new task, clear task: `onCreate` runs and logs `isDevMode`) and
     * returns the value of the last such line logged since the relaunch, or null when there is none.
     * The cut-off is the watch's own clock, read just before, so the clock difference with the phone
     * does not matter; the lines of earlier launches are older than that. Without a readable clock
     * there is no cut-off, and the whole buffer could hold an older launch's line, so it returns null.
     */
    suspend fun readIsDevModeFresh(): Boolean? {
        val adb = client()
        adb.shell("input keyevent KEYCODE_WAKEUP")
        val since = adb.shell("date '+%m-%d %H:%M:%S.000'").stdout.trim()
        if (!DATE_TIME.matches(since)) {
            onDecision("hp18 watch clock unreadable: '$since'")
            return null
        }
        adb.shell("am start -W -f $FLAGS_NEW_CLEAR_TASK -a ${platform.settingsAction} -n ${platform.settingsComponent}")
            .requireSuccess("am start")
        delay(SETTLE_MS)
        val log = adb.shell("logcat -d -v brief -T '$since' -s '$LOG_TAG:D'", DUMP_TIMEOUT_MS).stdout
        return parseIsDevMode(log)
    }

    /**
     * Turns developer mode on. HP 1.7: opens the settings, and only if the mode is not shown already, taps
     * the title `taps` times, then reads the screen again; the taps toggle the flag, so they are never sent
     * while the mode is on. HP 1.8: if the log says on, [EnableResult.On]; otherwise the row is shown (title
     * taps, only while it is hidden) and tapped, which opens the license screen: [EnableResult.NeedsConsent].
     */
    suspend fun enable(): EnableResult {
        openSettings()
        delay(SETTLE_MS)
        val before = readScreen()
        if (!before.rowLayout) {
            if (before.devModeShown) return EnableResult.On
            tapTitleAndRead(before)
            return if (readScreen().devModeShown) EnableResult.On else EnableResult.NotSeen
        }
        onDecision("hp18 layout")
        if (freshState() == DevModeState.On) return EnableResult.On
        var screen = readScreen()
        if (screen.devModeRowCenter == null) {
            onDecision("hp18 row hidden, tapping the title")
            tapTitleAndRead(screen)
            screen = readScreen()
        }
        val (x, y) = screen.devModeRowCenter ?: return EnableResult.NotSeen
        onDecision("hp18 tapping the developer mode row")
        client().shell("input tap $x $y", TAP_TIMEOUT_MS).requireSuccess("input tap")
        delay(SETTLE_MS)
        // The tap uses unscrolled bounds, so on a long screen it can miss: the notice says what to do then.
        onDecision("hp18 license screen open: ${isLicenseActivity(frontActivity())}")
        return EnableResult.NeedsConsent
    }

    private suspend fun tapTitleAndRead(screen: SettingsScreen) {
        val (x, y) = screen.titleCenter ?: throw TitleNotFound()
        client().shell(
            "for i in \$(seq ${platform.taps}); do input tap $x $y; done",
            TAP_TIMEOUT_MS,
        ).requireSuccess("input tap")
        delay(SETTLE_MS)
    }

    /** The settings screen did not show its title (locked watch, screen off, or a changed layout). */
    class TitleNotFound : Exception("Health Platform settings title not found on the watch screen")

    companion object {
        private const val DUMP_TIMEOUT_MS = 15_000L
        private const val TAP_TIMEOUT_MS = 30_000L
        private const val SETTLE_MS = 1_500L
        private const val BACK_SETTLE_MS = 700L

        /** HP 1.8: the developer-mode row, its license screen, and the log line `onCreate` writes. */
        const val ROW_ID = "app:id/developer_mode_button"
        const val LICENSE_ACTIVITY_SUFFIX = ".wear.settings.home.LicenseActivity"
        const val LOG_TAG = "SHS#SettingsMainActivity"
        const val LOG_MESSAGE_PREFIX = "initDevView: isDevMode: "

        /** `am start -f`: FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_CLEAR_TASK. */
        private const val FLAGS_NEW_CLEAR_TASK = "0x10008000"

        private val DATE_TIME = Regex("""\d\d-\d\d \d\d:\d\d:\d\d\.\d{3}""")
        private val IS_DEV_MODE = Regex("""\Q$LOG_MESSAGE_PREFIX\E(true|false)""")

        /** The value of the last `initDevView: isDevMode:` line in [logcat], or null when there is none. */
        internal fun parseIsDevMode(logcat: String): Boolean? =
            IS_DEV_MODE.findAll(logcat).lastOrNull()?.groupValues?.get(1)?.toBooleanStrict()

        private fun className(activity: String?): String? = activity?.substringAfter('/', "")?.ifEmpty { null }

        /** Whether [activity] ("package/class") is the HP 1.8 license screen. */
        internal fun isLicenseActivity(activity: String?): Boolean =
            className(activity)?.let { it.endsWith(LICENSE_ACTIVITY_SUFFIX) } == true

        /**
         * The user just answered the license dialog: the front activity went from the license screen
         * back to the settings. Time for one fresh state read.
         */
        internal fun consentAnswered(previous: String?, current: String?, platform: HealthPlatform): Boolean =
            isLicenseActivity(previous) && className(current)?.substringAfterLast('.') ==
                platform.settingsComponent.substringAfter('/').substringAfterLast('.')

        /** BACK presses at most: the settings screen, plus Health Platform screens left under it. */
        private const val MAX_BACKS = 4

        /** A view line: indent, class{hash FLAGS flags2 l,t-r,b [#hex id]} (the flags' first letter is V, I or G). */
        private val VIEW = Regex("""^(\s*)\S+\{[0-9a-f]+ ([VIG])\S* \S+ (-?\d+),(-?\d+)-(-?\d+),(-?\d+)(?: #[0-9a-f]+ ([^\s}]+))?""")

        private val TOP_RESUMED = Regex("""topResumedActivity=ActivityRecord\{\S+ \S+ (\S+/\S+)""")

        internal fun isHealthPlatformInFront(dumpsys: String, platform: HealthPlatform): Boolean =
            dumpsys.lineSequence().any { "topResumedActivity" in it && " ${platform.packageName}/" in it }

        /** The "package/class" of the first `topResumedActivity` line, or null. */
        internal fun parseTopResumed(dumpsys: String): String? =
            dumpsys.lineSequence().firstNotNullOfOrNull { TOP_RESUMED.find(it)?.groupValues?.get(1) }

        /**
         * Finds the title and the developer-mode subtitle in the Health Platform activity's part of
         * `dumpsys activity top`. View bounds there are relative to the parent, so the title's
         * centre is made absolute by adding the offsets of the enclosing views (by indentation).
         */
        internal fun parseSettingsScreen(dumpsysTop: String, platform: HealthPlatform): SettingsScreen {
            var shown = false
            var title: Pair<Int, Int>? = null
            var row = false
            var rowCenter: Pair<Int, Int>? = null
            forEachView(dumpsysTop, platform) { v ->
                when (v.id) {
                    platform.devModeViewId -> if (v.visible) shown = true
                    platform.titleViewId -> if (v.visible) title = (v.left + v.right) / 2 to (v.top + v.bottom) / 2
                    ROW_ID -> {
                        row = true
                        if (v.visible) rowCenter = (v.left + v.right) / 2 to (v.top + v.bottom) / 2
                    }
                    else -> {}
                }
            }
            return SettingsScreen(shown, title, row, rowCenter)
        }

        /** One view line of the Health Platform activity, with absolute bounds and its nesting level. */
        private class ViewLine(
            val depth: Int,
            val visibility: String,
            val className: String,
            val id: String,
            val left: Int,
            val top: Int,
            val right: Int,
            val bottom: Int,
        ) {
            val visible get() = visibility == "V"
        }

        /** Walks the views in the Health Platform `  ACTIVITY ` section of `dumpsys activity top`. */
        private inline fun forEachView(dumpsysTop: String, platform: HealthPlatform, action: (ViewLine) -> Unit) {
            var inActivity = false
            val parents = ArrayList<Triple<Int, Int, Int>>() // indent, absolute left, absolute top
            for (line in dumpsysTop.lineSequence()) {
                if (line.startsWith("  ACTIVITY ")) {
                    inActivity = line.substringAfter("  ACTIVITY ").startsWith("${platform.packageName}/")
                    parents.clear()
                    continue
                }
                if (!inActivity) continue
                val m = VIEW.find(line) ?: continue
                val indent = m.groupValues[1].length
                while (parents.isNotEmpty() && parents.last().first >= indent) parents.removeAt(parents.size - 1)
                val (baseX, baseY) = parents.lastOrNull()?.let { it.second to it.third } ?: (0 to 0)
                val left = baseX + m.groupValues[3].toInt()
                val top = baseY + m.groupValues[4].toInt()
                val right = baseX + m.groupValues[5].toInt()
                val bottom = baseY + m.groupValues[6].toInt()
                val cls = line.trim().substringBefore('{').substringAfterLast('.')
                action(ViewLine(parents.size, m.groupValues[2], cls, m.groupValues[7], left, top, right, bottom))
                parents += Triple(indent, left, top)
            }
        }

        /** Maximum entries [describeSettingsScreen] returns before the "more" entry. */
        internal const val MAX_DESCRIBED_VIEWS = 80

        /**
         * One compact entry per view of the Health Platform activity, `"<depth> <V|I|G> <Class> <id or -> l,t-r,b"`
         * (absolute bounds), capped at [MAX_DESCRIBED_VIEWS] with a final "... N more" entry. For logs: it shows
         * what a Health Platform version's settings screen looks like.
         */
        internal fun describeSettingsScreen(dumpsysTop: String, platform: HealthPlatform): List<String> {
            val all = ArrayList<String>()
            forEachView(dumpsysTop, platform) { v ->
                val id = v.id.ifEmpty { "-" }
                all += "${v.depth} ${v.visibility} ${v.className} $id ${v.left},${v.top}-${v.right},${v.bottom}"
            }
            if (all.size <= MAX_DESCRIBED_VIEWS) return all
            val more = all.size - MAX_DESCRIBED_VIEWS
            return all.take(MAX_DESCRIBED_VIEWS) + "\u2026 $more more"
        }

        /** The first `versionName=` value in `dumpsys package` output, or null. */
        internal fun parseVersionName(dumpsys: String): String? =
            dumpsys.lineSequence().firstNotNullOfOrNull { line ->
                line.trim().takeIf { it.startsWith("versionName=") }?.substringAfter('=')?.trim()?.ifEmpty { null }
            }
    }
}
