package io.openshm.patcher.device

import io.openshm.patcher.adb.ShellResult
import io.openshm.patcher.data.SetupSession
import kotlinx.coroutines.CancellationException

/** What the watch reports for the raw PPG dump developer option. */
enum class PpgDumpStatus {
    /** The watch is paired but not connected right now: the state has not been read. */
    Unknown,
    /** No watch was ever paired. */
    NotPaired,
    /** Connecting, reading or changing failed. */
    Unavailable,
    Off,
    On,
}

/**
 * The developer option that makes the watch log the raw PPG wire values during blood pressure
 * measurements (watch-mod `BpAdapter`, tag `PpgWire`). The state is the system property
 * [propertyFor] the installed watch build's package [prefix] on the watch and nothing is stored on the phone; `debug.*` properties are lost when the
 * watch restarts, so the option switches itself off then. [shell] runs one command on the watch and
 * returns null when it could not run: with `connect` false only over a connection that already exists,
 * with `connect` true after connecting to the remembered watch. [paired] tells whether a watch was ever paired.
 */
class PpgDumpOption(
    private val paired: () -> Boolean,
    /** The package prefix the watch apps were built with (the `shminterop` placeholder in a test). */
    private val prefix: () -> String = { PLACEHOLDER },
    private val shell: suspend (command: String, connect: Boolean) -> ShellResult?,
) {
    /** [connect] false is the passive read: [PpgDumpStatus.Unknown] when no connection exists. */
    suspend fun read(connect: Boolean = false): PpgDumpStatus {
        if (!paired()) return PpgDumpStatus.NotPaired
        val result = run("getprop ${propertyFor(prefix())}", connect)
        if (result == null) return if (connect) PpgDumpStatus.Unavailable else PpgDumpStatus.Unknown
        if (!result.isSuccess) return PpgDumpStatus.Unavailable
        return if (result.stdout.trim() == "1") PpgDumpStatus.On else PpgDumpStatus.Off
    }

    /** Sets the property and returns the state read back afterwards; [PpgDumpStatus.Unavailable] when the command failed. */
    suspend fun set(on: Boolean): PpgDumpStatus {
        if (!paired()) return PpgDumpStatus.NotPaired
        val result = run("setprop ${propertyFor(prefix())} ${if (on) 1 else 0}", true)
        if (result == null || !result.isSuccess) return PpgDumpStatus.Unavailable
        return read(connect = true)
    }

    private suspend fun run(command: String, connect: Boolean): ShellResult? = try {
        shell(command, connect)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    companion object {
        const val PLACEHOLDER = "shminterop"

        /**
         * The property watch-mod reads (`BpAdapter.PPG_DUMP_PROP`, `debug.shminterop.ppg_dump` in the source). The
         * build rewrites the `shminterop` placeholder in injected code to the package prefix, so the watch reads
         * `debug.<prefix>.ppg_dump` and the phone has to write that same name.
         */
        fun propertyFor(prefix: String): String = "debug.$prefix.ppg_dump"

        /**
         * Runs commands under a short [AdbPurpose.Diagnostics] lease. Without `connect` only an existing
         * connection is used; with it the lease connects silently to the remembered, verified watch (no pairing flow).
         */
        fun over(link: WatchLink) = PpgDumpOption(
            paired = { link.rememberedHost != null },
            prefix = { SetupSession.state.value.packagePrefix },
        ) { command, connect ->
            link.withLease(AdbPurpose.Diagnostics) { lease ->
                val client = if (connect) lease.client() else lease.clientIfConnected()
                client?.shell(command)
            }
        }
    }
}
