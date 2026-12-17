package io.openshm.patcher.device

import android.content.Context
import io.openshm.patcher.adb.AdbException
import io.openshm.patcher.adb.ShellResult
import io.openshm.patcher.data.SetupSession
import kotlinx.coroutines.CancellationException
import java.io.IOException

/** Why the watch could not be reached. */
enum class UnreachableReason {
    /** Not found on the network, off, out of range or Wireless debugging off. */
    NotFound,

    /** The watch no longer accepts this phone's key. */
    NeedsPairing,

    /** The address answers, but it is not the paired watch. */
    WrongDevice,

    /** The phone's own ADB key cannot be read. */
    KeyUnreadable,
    Other,
}

/** What one look at the watch found; the gate of the developer options. */
sealed interface WatchCheck {
    /** No watch was ever paired. */
    data object NotPaired : WatchCheck

    data class Unreachable(val reason: UnreachableReason) : WatchCheck

    data class Connected(
        /** `ro.product.model`, for example `SM-R920`; null when blank. */
        val model: String?,
        /** The watch Samsung Health Monitor package for the build prefix is installed; false only when the watch said it is not. */
        val appsInstalled: Boolean,
        /** The installed watch apps carry the green probe driver; null when it could not be told. */
        val greenTestSupported: Boolean?,
        /** The raw PPG dump property is on; null when it could not be read (the switch stays off limits). */
        val ppgDump: Boolean?,
    ) : WatchCheck
}

/** Remembers whether one installed watch build supports the green test; a build never changes without a new update time. */
interface SupportCache {
    fun get(key: String): Boolean?
    fun put(key: String, value: Boolean)
}

private class PrefsSupportCache(context: Context) : SupportCache {
    private val prefs = context.applicationContext.getSharedPreferences("watch_check", Context.MODE_PRIVATE)

    override fun get(key: String): Boolean? = if (prefs.contains(key)) prefs.getBoolean(key, false) else null

    override fun put(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }
}

/**
 * Looks at the watch once: connection, model, whether the watch apps are installed and carry the green probe
 * driver (watch apps built before 0.13.30 do not), and the PPG dump option. [session] runs its block under one
 * connection lease and throws when the connection fails; the block gets a function that runs one command on
 * the watch. Nothing is stored on the phone but the [cache] of the (slow) driver lookup.
 */
class WatchChecker(
    private val paired: () -> Boolean,
    private val prefix: () -> String = { PpgDumpOption.PLACEHOLDER },
    private val watchPackage: (prefix: String) -> String?,
    private val cache: SupportCache,
    private val session: suspend (block: suspend (shell: suspend (String) -> ShellResult) -> WatchCheck) -> WatchCheck,
) {
    /**
     * [observePpg] wraps the read of the PPG option, so a caller can order that one read against its own writes
     * (it runs the given read and returns its value).
     */
    suspend fun check(observePpg: suspend (read: suspend () -> Boolean?) -> Boolean? = { it() }): WatchCheck {
        if (!paired()) return WatchCheck.NotPaired
        return try {
            session { shell -> inspect(shell, observePpg) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            WatchCheck.Unreachable(classify(e))
        }
    }

    private suspend fun inspect(
        shell: suspend (String) -> ShellResult,
        observePpg: suspend (read: suspend () -> Boolean?) -> Boolean?,
    ): WatchCheck.Connected {
        val prefix = prefix()
        // The privacy control is the first command: it proves the connection (a failure here is the watch being
        // unreachable), so nothing else (the display-only model, the slow app diagnostics) can keep it out of reach.
        val ppg = observePpg {
            shell("getprop ${PpgDumpOption.propertyFor(prefix)}").takeIf { it.isSuccess }?.stdout?.trim()?.let { it == "1" }
        }
        val model = optional { shell("getprop ro.product.model").takeIf { it.isSuccess }?.stdout?.trim()?.ifEmpty { null } }
        val pkg = watchPackage(prefix)
        val apps = try {
            diagnose(shell, pkg, prefix)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A diagnostic that fails or times out tells nothing: it does not hide the options nor ask for a rebuild.
            AppsState(installed = true, supported = null)
        }
        return WatchCheck.Connected(model, appsInstalled = apps.installed, greenTestSupported = apps.supported, ppgDump = ppg)
    }

    /** [block]'s answer, or null when it throws: for what only informs and must not fail the whole check. */
    private suspend fun <T> optional(block: suspend () -> T?): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private data class AppsState(val installed: Boolean, val supported: Boolean?)

    private suspend fun diagnose(shell: suspend (String) -> ShellResult, pkg: String?, prefix: String): AppsState {
        pkg ?: return AppsState(installed = false, supported = null)
        val apk = when (val found = installedApk(shell, pkg)) {
            ApkLookup.Absent -> return AppsState(installed = false, supported = null)
            // Installed or unknown: never a rebuild prompt on a result that did not show the app missing.
            ApkLookup.Unknown -> return AppsState(installed = true, supported = null)
            is ApkLookup.Found -> found.path
        }
        // The serial keys the driver cache, so a cached answer never carries over to another watch.
        val serial = shell("getprop ro.serialno").takeIf { it.isSuccess }?.stdout?.trim().orEmpty()
        return AppsState(installed = true, supported = greenTestSupported(shell, pkg, apk, prefix, serial))
    }

    private sealed interface ApkLookup {
        data class Found(val path: String) : ApkLookup
        /** The package manager answered and does not list the package. */
        data object Absent : ApkLookup
        /** No path came back, and the package manager did not confirm that the package is missing. */
        data object Unknown : ApkLookup
    }

    /** Where [pkg] is installed on the watch. A failed `pm path` alone never counts as "not installed". */
    private suspend fun installedApk(shell: suspend (String) -> ShellResult, pkg: String): ApkLookup {
        val result = shell("pm path $pkg")
        if (result.isSuccess) {
            val paths = result.stdout.lineSequence().map { it.trim() }.filter { it.startsWith("package:") }
                .map { it.removePrefix("package:").trim() }.filter { it.isNotEmpty() }.toList()
            (paths.firstOrNull { it.endsWith("/base.apk") } ?: paths.firstOrNull())?.let { return ApkLookup.Found(it) }
        }
        // `pm path` exits nonzero both for a missing package and for other failures: ask the package list.
        val listed = shell("pm list packages $pkg")
        if (!listed.isSuccess) return ApkLookup.Unknown
        val present = listed.stdout.lineSequence().any { it.trim() == "package:$pkg" }
        return if (present) ApkLookup.Unknown else ApkLookup.Absent
    }

    private suspend fun greenTestSupported(
        shell: suspend (String) -> ShellResult,
        pkg: String,
        apk: String,
        prefix: String,
        serial: String,
    ): Boolean? {
        if (!SAFE_PATH.matches(apk)) return null
        val updated = shell("dumpsys package $pkg").takeIf { it.isSuccess }
            ?.let { LAST_UPDATE.find(it.stdout)?.groupValues?.get(1)?.trim() }?.takeIf { it.isNotEmpty() }
        val key = updated?.takeIf { serial.isNotEmpty() }?.let { "$serial|$pkg|$prefix|$it" }
        key?.let { cache.get(it) }?.let { return it }
        val property = GreenLightTest.propertyFor(prefix)
        // The pipeline's status is grep's, so a failed extraction would look like "no driver". Every dex names
        // java.lang.Object: without that marker in the stream the extraction failed and the answer is unknown.
        val result = shell(
            "unzip -p '$apk' 'classes*.dex' 2>/dev/null | grep -a -o -F -e '$property' -e '$DEX_MARKER' | sort | uniq -c",
        )
        val counts = result.stdout.lineSequence().mapNotNull { COUNT_LINE.matchEntire(it.trim()) }
            .associate { it.groupValues[2] to it.groupValues[1].toBigInteger() }
        if ((counts[DEX_MARKER]?.signum() ?: 0) <= 0) return null
        val found = (counts[property]?.signum() ?: 0) > 0
        key?.let { cache.put(it, found) }
        return found
    }

    companion object {
        private val SAFE_PATH = Regex("""[A-Za-z0-9._/=+@~-]+""")
        private val LAST_UPDATE = Regex("""\blastUpdateTime=([^\r\n]+)""")
        private val COUNT_LINE = Regex("""(\d+)\s+(.+)""")

        /** A string every dex file carries (the root class), proving the extraction produced dex bytes. */
        private const val DEX_MARKER = "Ljava/lang/Object;"

        internal fun classify(e: Exception): UnreachableReason = when (e) {
            is AdbException.PairingRequired, is AdbException.AuthenticationRejected -> UnreachableReason.NeedsPairing
            is AdbException.WrongDevice -> UnreachableReason.WrongDevice
            is AdbException.IdentityUnreadable -> UnreachableReason.KeyUnreadable
            // Discovery, refused or timed-out connections and every other I/O failure: the watch is not reachable.
            is IOException -> UnreachableReason.NotFound
            else -> UnreachableReason.Other
        }

        /** One whole check under a single [AdbPurpose.Diagnostics] lease, connecting silently to the remembered watch. */
        fun over(link: WatchLink, context: Context) = WatchChecker(
            paired = { link.rememberedHost != null },
            prefix = { SetupSession.state.value.packagePrefix },
            watchPackage = GreenLightTest::watchPackageFor,
            cache = PrefsSupportCache(context),
            session = { block ->
                link.withLease(AdbPurpose.Diagnostics) { lease -> block { command -> lease.client().shell(command) } }
            },
        )
    }
}
