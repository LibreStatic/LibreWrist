package io.openshm.patcher.build

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.util.Log
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.IBinder
import android.os.PowerManager
import io.openshm.patcher.MainActivity
import io.openshm.patcher.R
import io.openshm.patcher.data.AppCatalogue
import io.openshm.patcher.data.InputStore
import io.openshm.patcher.data.RebuildScope
import io.openshm.patcher.data.SetupSession
import io.openshm.patcher.data.cloudKeyBackup
import io.openshm.patcher.data.playServicesInstalled
import io.openshm.patcher.data.effectiveChinaMode
import io.openshm.patcher.data.sourceInputId
import io.openshm.patcher.data.CloudRestoreResult
import io.openshm.patcher.data.signingKeyStore
import kotlinx.coroutines.runBlocking
import io.openshm.patcher.device.WatchKeepAlive
import io.openshm.patcher.ui.screens.build.BuildStage
import io.openshm.patcher.ui.screens.build.titleRes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Runs the build in a foreground service (type `specialUse`, see the manifest) so it survives the
 * screen closing or the app going to the background. [BuildController] is the source of truth; this
 * service only does the work, shows the progress notification and stops itself at the end.
 *
 * Lifecycle: a start while a build runs is a no-op. The service is not sticky: if the process dies the
 * build is gone (state Idle, no record), and the Build screen starts it again next time. A [WatchKeepAlive]
 * keeps the watch link alive during the build; after a successful build it outlives this service (the
 * process-wide instance stops when the watch install is done or after [WatchKeepAlive.AFTER_BUILD_MS]). Outputs are
 * built one after the other on one background coroutine; a partial wake lock (with a timeout) keeps the
 * CPU awake meanwhile.
 */
class BuildService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            // From the notification's Cancel action: stop cooperatively; a stale tap with nothing running just stops the service.
            if (!BuildController.requestCancel() && job?.isActive != true) stopSelf()
            return START_NOT_STICKY
        }
        createChannel()
        // The result of an earlier build is stale once a new one starts.
        getSystemService(NotificationManager::class.java).cancel(RESULT_NOTIFICATION_ID)
        startForeground(NOTIFICATION_ID, progressNotification(BuildController.state.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        if (job?.isActive == true || BuildController.state.value.phase == BuildRunPhase.Running) return START_NOT_STICKY
        val session = SetupSession.state.value
        val outputIds = session.outputIds
        val disabled = AppCatalogue.current.effectiveDisabled(session.disabledPatches)
        val chinaMode = effectiveChinaMode()
        val key = buildKey(AppCatalogue.current.serial, session.packagePrefix, outputIds, disabled, chinaMode)
        if (!BuildController.tryBegin(key)) return START_NOT_STICKY
        val keepAlive = WatchKeepAlive.get(this)
        keepAlive.start(pinned = true) // the pending watch install needs the link: idleness does not close it
        job = scope.launch {
            val lock = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "openshm:build")
            lock.acquire(WAKE_LOCK_TIMEOUT_MS)
            wakeLock = lock
            // Only what the notification shows, at most once per interval: every log line changes the
            // state, and the system drops updates to an unfinished progress notification above ~5/s.
            val notifier = launch {
                BuildController.state
                    .map { ProgressView(it.outputId, it.stage, (it.progress * PROGRESS_MAX).toInt()) }
                    .distinctUntilChanged()
                    .sample(NOTIFICATION_INTERVAL_MS)
                    .collect { notify(NOTIFICATION_ID, progressNotification(it)) }
            }
            try {
                execute(key, session.packagePrefix, outputIds, disabled, chinaMode)
            } catch (e: Throwable) {
                // The message of an engine or platform error; key material is never part of one.
                BuildController.onLog("FAILED: ${e.javaClass.simpleName}: ${e.message}")
                BuildController.fail("${e.javaClass.simpleName}: ${e.message}")
            } finally {
                withContext(NonCancellable) {
                    // Wait for the collector: a progress update still in flight would otherwise post
                    // an ongoing notification after the final one (or after the service is gone),
                    // and nothing would ever remove it.
                    notifier.cancelAndJoin()
                }
                if (lock.isHeld) lock.release()
                // A built result is installed on the watch next, so the link stays alive a while longer
                // (until the watch install finishes, or this limit); otherwise nothing needs it.
                if (BuildController.state.value.phase == BuildRunPhase.Succeeded) keepAlive.stopAfter(WatchKeepAlive.AFTER_BUILD_MS)
                else keepAlive.stop()
                finish()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        wakeLock?.takeIf { it.isHeld }?.release()
        if (BuildController.state.value.phase == BuildRunPhase.Running) {
            // Interrupted: the progress notification must not outlive the service.
            getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
            WatchKeepAlive.get(this).stop()
            BuildController.fail("The build was interrupted.")
        }
        super.onDestroy()
    }

    private fun execute(key: String, prefix: String, outputIds: List<String>, disabled: Set<String>, chinaMode: Boolean) {
        val catalogue = AppCatalogue.current
        val inputs = InputStore(this)
        for (id in outputIds.mapNotNull { catalogue.output(it).sourceInputId(chinaMode) }.distinct()) {
            if (inputs.verifiedSize(catalogue.input(id)) == null) {
                BuildController.onLog("FAILED: input '$id' is missing or does not match; import it again")
                BuildController.fail("Input '$id' is missing or does not match the expected file.")
                return
            }
        }
        BuildController.onLog("preparing the signing key")
        val keyStore = signingKeyStore(this)
        if (!keyStore.exists()) {
            // Optional: a key backed up to the Google account comes back before a new one is created.
            val restored = try {
                runBlocking { cloudKeyBackup(this@BuildService).restoreIfNoKey() }
            } catch (e: Throwable) {
                null
            }
            if (restored is CloudRestoreResult.Restored) BuildController.onLog("signing key restored from the Google account backup")
            val decision = firstKeyDecision(keyStore.exists(), restored, playServicesInstalled(this), FirstKeyGate.newKeyConfirmed)
            if (decision == FirstKeyDecision.Block) {
                // Never a silent new key while an earlier one may be waiting in the Google account.
                BuildController.onLog("FAILED: the Google account could not be checked for an earlier signing key")
                BuildController.failKeyCheck("The Google account could not be checked for an earlier signing key.")
                return
            }
        }
        val signingKey = keyStore.load()
        FirstKeyGate.consumed()
        val storage = BuildStorage(this)
        // The previous record tells which outputs can be kept; read it before it is cleared.
        val reusable = storage.record.read()?.takeIf { it.prefix == prefix }?.outputs?.associateBy { it.outputId }.orEmpty()
        val fingerprints = currentFingerprints(this, catalogue, prefix, outputIds, disabled, chinaMode)
        storage.record.clear()
        val runner = BuildRunner(
            catalogue = catalogue.engine,
            engine = RealBuildEngine(catalogue.engine),
            inputFile = inputs::file,
            openAsset = assets::open,
            outputsDir = storage.outputsDir,
            workDir = storage.workDir,
            cancelled = BuildController::isCancelRequested,
            indexCacheDir = storage.indexCacheDir,
        )
        val sink = object : BuildSink {
            override fun onStage(outputId: String, index: Int, count: Int, stage: BuildStage) =
                BuildController.onStage(outputId, index, count, stage)

            override fun onLog(line: String) {
                // Also in logcat, so phase and index timings survive after the build screen is gone.
                Log.i("Build", line)
                BuildController.onLog(line)
            }
        }
        val outcome = runner.run(
            BuildRequest(outputIds, prefix, signingKey, ownCertificateSha256(this), disabled, fingerprints, reusable, chinaMode), sink,
        )
        val records = outcome.files.map { BuiltRecord(it.outputId, it.file.path, it.sizeBytes, it.sha256, it.fingerprint, it.reused) }
        if (outcome.cancelled) {
            BuildController.onLog("build cancelled; partial outputs deleted")
            writePartialRecord(storage, prefix, catalogue.serial, records)
            BuildController.cancelled()
        } else if (outcome.ok) {
            storage.record.write(
                BuiltBuild(key, prefix, catalogue.serial, System.currentTimeMillis(), records, buildFacts(catalogue, outputIds, chinaMode, SetupSession.state.value.skippedApps)),
            )
            // A rebuild from Home also installs every app this run patched again instead of reusing it.
            RebuildScope.addRebuilt(records.filterNot { it.reused }.map { it.outputId })
            BuildController.succeed()
        } else {
            writePartialRecord(storage, prefix, catalogue.serial, records)
            BuildController.fail(outcome.error ?: "The build failed.")
        }
    }

    /**
     * After a failed or cancelled build, keeps the complete outputs (reused or built before the failure)
     * so the next build can reuse them. The empty key means "not a finished build" to the Build screen.
     */
    private fun writePartialRecord(storage: BuildStorage, prefix: String, serial: Long, records: List<BuiltRecord>) {
        if (records.isEmpty()) return
        storage.record.write(BuiltBuild("", prefix, serial, System.currentTimeMillis(), records))
    }

    /**
     * Always removes the progress notification (a removal is never rate-limited) and posts the result
     * as a new notification under its own id: as an update of the progress one it could be dropped by
     * the system's rate limit, leaving the ongoing "Building your apps" notification behind for good.
     * A cancelled build gets no result notification: the user knows.
     */
    private fun finish() {
        val state = BuildController.state.value
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (state.phase != BuildRunPhase.Cancelled) {
            notify(RESULT_NOTIFICATION_ID, resultNotification(state.phase == BuildRunPhase.Succeeded))
        }
        stopSelf()
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.build_channel_name), NotificationManager.IMPORTANCE_LOW)
                .apply { description = getString(R.string.build_channel_description) },
        )
    }

    private fun notify(id: Int, notification: Notification) {
        // Without the notification permission this is silently dropped; the build does not depend on it.
        getSystemService(NotificationManager::class.java).notify(id, notification)
    }

    private fun builder(): Notification.Builder = Notification.Builder(this, CHANNEL_ID)
        .setSmallIcon(android.R.drawable.stat_notify_sync)
        .setContentIntent(
            PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE),
        )

    /** The part of [BuildRunState] the progress notification shows. */
    private data class ProgressView(val outputId: String?, val stage: BuildStage?, val progress: Int)

    private fun progressNotification(state: BuildRunState): Notification =
        progressNotification(ProgressView(state.outputId, state.stage, (state.progress * PROGRESS_MAX).toInt()))

    private fun progressNotification(view: ProgressView): Notification {
        val b = builder().setContentTitle(getString(R.string.build_notification_title))
            .setOngoing(true).setOnlyAlertOnce(true).addAction(cancelAction())
        val stage = view.stage
        val outputId = view.outputId
        if (stage != null && outputId != null) {
            b.setContentText(getString(R.string.build_notification_progress, AppCatalogue.current.output(outputId).label, getString(stage.titleRes())))
            b.setProgress(PROGRESS_MAX, view.progress, false)
        } else {
            b.setProgress(0, 0, true)
        }
        return b.build()
    }

    /** An explicit, immutable intent to this (non-exported) service; no receiver is involved. */
    private fun cancelAction(): Notification.Action {
        val intent = Intent(this, BuildService::class.java).setAction(ACTION_CANCEL)
        val pending = PendingIntent.getService(this, 1, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel), getString(R.string.action_cancel), pending,
        ).build()
    }

    /** Not titled "Building your apps": the build is over. */
    private fun resultNotification(ok: Boolean): Notification = builder()
        .setSmallIcon(if (ok) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error)
        .setOngoing(false)
        .setAutoCancel(true)
        .setContentTitle(getString(if (ok) R.string.build_notification_done else R.string.build_notification_failed))
        .build()

    companion object {
        private const val ACTION_CANCEL = "io.openshm.patcher.action.CANCEL_BUILD"
        private const val CHANNEL_ID = "build"
        private const val NOTIFICATION_ID = 1
        private const val RESULT_NOTIFICATION_ID = 2
        private const val NOTIFICATION_INTERVAL_MS = 1_000L
        private const val PROGRESS_MAX = 1000
        private const val WAKE_LOCK_TIMEOUT_MS = 30L * 60 * 1000

        /**
         * Removes a progress notification left by an earlier process (killed mid-build, or a late
         * update that outlived the service). Call it when the process starts: no build can be
         * running then. The "done" and "failed" notifications have their own id and stay.
         */
        fun clearStaleProgress(context: Context) {
            if (BuildController.state.value.phase == BuildRunPhase.Running) return
            val manager = context.getSystemService(NotificationManager::class.java)
            val stale = manager.activeNotifications.any {
                it.id == NOTIFICATION_ID && it.notification.flags and Notification.FLAG_ONGOING_EVENT != 0
            }
            if (stale) manager.cancel(NOTIFICATION_ID)
        }

        /** Starts the service; does nothing if a build is already running. */
        fun start(context: Context) {
            if (BuildController.state.value.phase == BuildRunPhase.Running) return
            context.startForegroundService(Intent(context, BuildService::class.java))
        }
    }
}
