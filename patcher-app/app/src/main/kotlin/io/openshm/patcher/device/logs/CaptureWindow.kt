package io.openshm.patcher.device.logs

import java.io.File
import kotlinx.coroutines.delay

/**
 * The time limits of a device-log recording: it runs [INITIAL_MS] after Start, each "+30 min" adds
 * [EXTEND_MS] up to [MAX_MS] after Start, and the logs are deleted [RETENTION_MS] after the recording
 * ended. Pure, so tests use a fake clock.
 */
object CaptureWindow {
    const val INITIAL_MS = 30L * 60_000
    const val EXTEND_MS = 30L * 60_000
    const val MAX_MS = 4L * 60 * 60_000
    const val RETENTION_MS = 24L * 60 * 60_000

    fun deadline(startedAt: Long): Long = startedAt + INITIAL_MS

    /** The deadline after one more extension, never past [MAX_MS] after [startedAt]. */
    fun extended(startedAt: Long, deadline: Long): Long = minOf(deadline + EXTEND_MS, startedAt + MAX_MS)

    fun canExtend(startedAt: Long, deadline: Long): Boolean = deadline < startedAt + MAX_MS

    fun remaining(deadline: Long, now: Long): Long = (deadline - now).coerceAtLeast(0)

    /**
     * Suspends until [now] reaches the deadline [deadline] reports (read again on every tick, so an
     * extension made meanwhile counts). Uses coroutine delays, so tests run on virtual time.
     */
    suspend fun awaitDeadline(now: () -> Long, deadline: () -> Long, tickMs: Long = 1_000) {
        while (true) {
            val left = deadline() - now()
            if (left <= 0) return
            delay(minOf(left, tickMs))
        }
    }
}

/** Deletes recorded device logs once they are older than [CaptureWindow.RETENTION_MS]. */
object LogRetention {
    /**
     * Deletes every file in [dir] when no recording runs and the newest file was last written more than
     * the retention time before [now] (a file is written until the recording stops, so its age is the
     * time since it ended). Returns true when something was deleted.
     */
    fun purgeExpired(dir: File, now: Long, capturing: Boolean, retentionMs: Long = CaptureWindow.RETENTION_MS): Boolean {
        if (!expired(dir, now, capturing, retentionMs)) return false
        dir.listFiles()?.filter { it.isFile }?.forEach { it.delete() }
        return true
    }

    /**
     * How long until the logs in [dir] are past the retention time (0 when they already are), or null when
     * there is nothing to delete later (no logs, or a recording runs: its end schedules the deletion).
     */
    fun dueIn(dir: File, now: Long, capturing: Boolean, retentionMs: Long = CaptureWindow.RETENTION_MS): Long? {
        if (capturing) return null
        val files = dir.listFiles()?.filter { it.isFile }.orEmpty()
        if (files.isEmpty()) return null
        return (files.maxOf { it.lastModified() } + retentionMs - now).coerceAtLeast(0)
    }

    /** True when [dir] holds logs and they are past the retention time (never while recording). */
    fun expired(dir: File, now: Long, capturing: Boolean, retentionMs: Long = CaptureWindow.RETENTION_MS): Boolean {
        if (capturing) return false
        val files = dir.listFiles()?.filter { it.isFile }.orEmpty()
        if (files.isEmpty()) return false
        return now - files.maxOf { it.lastModified() } >= retentionMs
    }
}
