package io.openshm.patcher

import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.openshm.patcher.device.DeviceLogs
import io.openshm.patcher.device.LogPurgeJobService
import io.openshm.patcher.device.LogPurgeScheduler
import io.openshm.patcher.device.logs.CaptureWindow
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The device logs are deleted 24 h after a recording stopped even when the app is not opened again. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class LogPurgeJobTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scheduler = context.getSystemService(JobScheduler::class.java)
    private val dir = File(context.cacheDir, "device-logs")

    @Before fun setUp() {
        scheduler.cancelAll()
        dir.deleteRecursively()
        dir.mkdirs()
    }

    @Test fun recentLogsScheduleAPersistedJobForWhenTheyExpire() {
        val now = System.currentTimeMillis()
        File(dir, "watch.txt").apply { writeText("x\n"); setLastModified(now - HOUR) }
        DeviceLogs.purgeExpired(context)

        assertTrue("recent logs are kept", File(dir, "watch.txt").exists())
        val job = scheduler.getPendingJob(LogPurgeScheduler.JOB_ID)
        assertNotNull("a purge job is pending", job)
        assertEquals(ComponentName(context, LogPurgeJobService::class.java), job!!.service)
        assertTrue("survives a reboot", job.isPersisted)
        val expected = CaptureWindow.RETENTION_MS - HOUR
        assertTrue("latency ${job.minLatencyMillis} ~ $expected", job.minLatencyMillis in (expected - 60_000)..expected)
    }

    @Test fun expiredLogsAreDeletedAndNothingIsScheduled() {
        val now = System.currentTimeMillis()
        File(dir, "watch.txt").apply { writeText("x\n"); setLastModified(now - CaptureWindow.RETENTION_MS - HOUR) }
        DeviceLogs.purgeExpired(context)

        assertFalse(File(dir, "watch.txt").exists())
        assertNull(scheduler.getPendingJob(LogPurgeScheduler.JOB_ID))
    }

    @Test fun noLogsNoJob() {
        DeviceLogs.purgeExpired(context)
        assertNull(scheduler.getPendingJob(LogPurgeScheduler.JOB_ID))
    }

    @Test fun theJobServiceIsDeclaredForTheScheduler() {
        val info = context.packageManager.getServiceInfo(ComponentName(context, LogPurgeJobService::class.java), 0)
        assertEquals("android.permission.BIND_JOB_SERVICE", info.permission)
        assertFalse(info.exported)
    }

    private companion object {
        const val HOUR = 60 * 60_000L
    }
}
