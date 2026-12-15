package io.openshm.patcher.device

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log

/**
 * Deletes the device logs [io.openshm.patcher.device.logs.CaptureWindow.RETENTION_MS] after the recording
 * stopped even when LibreWrist is not opened again: a one-shot job, persisted across reboots, that runs
 * [DeviceLogs.purgeExpired] (which reschedules it when the logs are not old enough yet).
 */
object LogPurgeScheduler {
    const val JOB_ID = 0x5E20

    /** Replaces any pending purge with one at least [delayMs] from now. Never throws. */
    fun schedule(context: Context, delayMs: Long) {
        try {
            val app = context.applicationContext
            val scheduler = app.getSystemService(JobScheduler::class.java) ?: return
            val job = JobInfo.Builder(JOB_ID, ComponentName(app, LogPurgeJobService::class.java))
                .setMinimumLatency(delayMs.coerceAtLeast(0))
                .setPersisted(true)
                .build()
            scheduler.schedule(job)
        } catch (e: Exception) {
            // The purge at app start and on screen open still runs.
            Log.w("DeviceLogs", "log purge not scheduled: ${e.javaClass.simpleName}")
        }
    }
}

class LogPurgeJobService : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        Thread {
            try {
                DeviceLogs.purgeExpired(this)
            } finally {
                jobFinished(params, false)
            }
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = true
}
