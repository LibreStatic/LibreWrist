package io.openshm.patcher.device

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import io.openshm.patcher.MainActivity
import io.openshm.patcher.R
import io.openshm.patcher.adb.AdbClient
import io.openshm.patcher.adb.AdbException
import io.openshm.patcher.adb.LibAdbBackend
import io.openshm.patcher.adb.OpKind
import io.openshm.patcher.adb.SelfAdbPairingNotifier
import io.openshm.patcher.adb.SelfAdbState
import io.openshm.patcher.adb.SelfAdbTexts
import io.openshm.patcher.device.guide.installedGuide
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Keeps the phone's Wireless debugging fallback alive while the user is in Developer options: a
 * backgrounded process is frozen within seconds on recent Android, which would stall discovery and
 * pairing. It owns the [SelfAdbPairingNotifier] (and so the session and the connection) from the
 * start until [SelfAdbController] says the attempt is over or fails, within the limits of
 * [SelfAdbAttemptPolicy] (the timeout covers only the steps before the connection is handed over, so an
 * install or grant run is never cut by it). It is not sticky: if the process dies the attempt is gone.
 *
 * Keys: reconnects use the key the phone already trusts, a new pairing uses the phone's own key
 * ([io.openshm.patcher.adb.AdbIdentityRegistry]); a phone still on the original shared key moves to its
 * own only after such a pairing connected and answered.
 */
class SelfAdbService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    private var notifier: SelfAdbPairingNotifier? = null
    private var settingsWatch: AutoCloseable? = null

    /** The attempt this instance works for and the start that asked for it; main thread only, like [job]. */
    private var attempt = 0L
    private var startId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(LOG_TAG, "service start, attempt phase=${SelfAdbController.state.value.phase}")
        createChannel()
        startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        val current = SelfAdbController.state.value
        val busy = job?.isActive == true
        this.startId = startId
        if (busy && (!current.active || current.attempt == attempt)) return START_NOT_STICKY
        if (!current.active) {
            Log.i(LOG_TAG, "service stops: no attempt is active")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // The next attempt began before this instance was done with the last one.
        if (busy) {
            Log.i(LOG_TAG, "service moves on to the next attempt")
            job?.cancel()
            releaseNotifier()
        }
        val mine = current.attempt
        attempt = mine
        val identities = AdbDevices.identities(this)
        val connectIdentity = identities.phoneConnect()
        val pairingIdentity = identities.phonePairing()
        val fresh = SelfAdbPairingNotifier(
            this,
            LibAdbBackend(connectIdentity),
            scope,
            texts(),
            contentIntent = openAppIntent(),
            pairingBackend = LibAdbBackend(pairingIdentity),
        )
        try {
            fresh.start()
        } catch (e: AdbException.Notifications) {
            Log.i(LOG_TAG, "service stops: notifications not allowed")
            SelfAdbController.fail(e.message, needsNotifications = true, attempt = mine)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        notifier = fresh
        SelfAdbController.setCodeSink { fresh.session.submitCode(it) }
        // The next step in the status notification, again whenever Developer options or Wireless debugging is switched.
        val hint = { fresh.setStepHint(SetupProbe.notificationHint(SetupProbe.read(this), SelfAdbController.state.value.phase, ::getString)) }
        hint()
        settingsWatch = SetupProbe.observe(this, hint)
        job = scope.launch {
            val follow = launch {
                val returnAfterPairing = ReturnAfterPairing()
                fresh.session.state.collect {
                    val comeBack = returnAfterPairing.onState(it)
                    if (it is SelfAdbState.Connected) {
                        val identity = if (it.viaPairing) pairingIdentity else connectIdentity
                        if (answers(it.client)) {
                            SelfAdbTrust.record(this@SelfAdbService, identity)
                            if (it.viaPairing && identities.adoptSeparatePhone(identity)) {
                                Log.i(LOG_TAG, "this phone now uses its own key")
                            }
                        }
                        // Before the owner takes the connection, so its work runs with the app in view.
                        if (comeBack) bringAppToFront(it.client)
                    }
                    SelfAdbController.onSession(it, mine)
                    Log.i(LOG_TAG, "attempt phase=${SelfAdbController.state.value.phase}")
                }
            }
            val limits = launch {
                SelfAdbAttemptPolicy.supervise(
                    SelfAdbController.state,
                    onTimeout = {
                        Log.i(LOG_TAG, "attempt timed out before connecting")
                        SelfAdbController.fail(getString(R.string.phone_adb_timeout), attempt = mine)
                    },
                    onUnclaimed = {
                        Log.i(LOG_TAG, "nobody took the connection; closing it")
                        SelfAdbController.finishAttempt(mine)
                    },
                    onIdle = {
                        Log.i(LOG_TAG, "connection idle; closing it")
                        SelfAdbController.finishAttempt(mine)
                    },
                )
            }
            SelfAdbController.state.first { !it.active || !it.isAttempt(mine) }
            follow.cancel()
            limits.cancel()
            Log.i(LOG_TAG, "service ends: attempt over")
            // On the main thread, so it never runs in the middle of a start that moves on to the next attempt.
            withContext(Dispatchers.Main) { end() }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        val current = SelfAdbController.state.value
        // A later attempt gets an instance of its own: Android destroys this one first, then creates that one.
        val mine = current.active && current.attempt == attempt
        Log.i(LOG_TAG, "service destroyed, attempt active=$mine")
        if (mine) {
            // The connection goes with the service, so this ends even an attempt whose work runs.
            SelfAdbController.fail(getString(R.string.phone_adb_interrupted), force = true, attempt = attempt)
        }
        scope.cancel()
        releaseNotifier()
        super.onDestroy()
    }

    /** The user paired (or turned Wireless debugging on) in Settings: show the app again. Best effort. */
    private suspend fun bringAppToFront(client: AdbClient) {
        // Guide build: Tic just read the code out loud, let that be read before the app covers it (0 elsewhere).
        val hold = installedGuide.returnHoldMillis()
        if (hold > 0) delay(hold)
        try {
            val result = client.shell(ReturnAfterPairing.command(packageName, MainActivity::class.java.name), FRONT_TIMEOUT_MS)
            Log.i(LOG_TAG, "app brought to front, exit=${result.exitCode}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(LOG_TAG, "could not bring the app to front: ${e.javaClass.simpleName}")
        }
    }

    /** A connection that answers a trivial command (it is on this phone's own address, see [SelfAdbSession]). */
    private suspend fun answers(client: AdbClient): Boolean = try {
        client.shell("echo ok", FRONT_TIMEOUT_MS, OpKind.Background).let { r -> r.isSuccess && r.stdout.trim() == "ok" }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(LOG_TAG, "the new connection did not answer: ${e.javaClass.simpleName}")
        false
    }

    private fun end() {
        job = null
        releaseNotifier()
        stopForeground(STOP_FOREGROUND_REMOVE)
        // Only up to the last start seen: one that is on its way is for the next attempt and still has to arrive.
        stopSelf(startId)
    }

    private fun releaseNotifier() {
        SelfAdbController.setCodeSink(null)
        settingsWatch?.close()
        settingsWatch = null
        notifier?.stop() // also closes the connection
        notifier = null
    }

    private fun createChannel() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.selfadb_service_channel), NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun notification(): Notification = Notification.Builder(this, CHANNEL_ID)
        .setSmallIcon(android.R.drawable.stat_notify_sync)
        .setContentTitle(getString(R.string.selfadb_service_title))
        .setOngoing(true)
        .setContentIntent(openAppIntent())
        .build()

    private fun openAppIntent(): PendingIntent =
        PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    private fun texts() = SelfAdbTexts(
        channelName = getString(R.string.selfadb_channel),
        codeChannelName = getString(R.string.selfadb_code_channel),
        waitingForService = getString(R.string.selfadb_waiting_service),
        enterCodeTitle = getString(R.string.selfadb_enter_code_title),
        enterCodeBody = getString(R.string.selfadb_enter_code_body),
        replyLabel = getString(R.string.selfadb_reply_label),
        replyAction = getString(R.string.selfadb_reply_action),
        wrongCode = getString(R.string.selfadb_wrong_code),
        pairing = getString(R.string.selfadb_pairing),
        connecting = getString(R.string.selfadb_connecting),
        connected = getString(R.string.selfadb_connected),
        ambiguous = getString(R.string.selfadb_ambiguous),
        failed = getString(R.string.selfadb_failed),
        backToApp = getString(R.string.setup_back_to_app),
        nextStep = getString(R.string.setup_step_heading),
    )

    companion object {
        private const val LOG_TAG = "SelfAdb"
        private const val CHANNEL_ID = "selfadb_service"
        private const val NOTIFICATION_ID = 2
        /** The limit of the steps before the connection is handed over (see [SelfAdbAttemptPolicy]). */
        const val TIMEOUT_MS = SelfAdbAttemptPolicy.PRE_GRANT_TIMEOUT_MS
        private const val FRONT_TIMEOUT_MS = 5_000L

        /** Removes notifications left by an earlier process; call it when the process starts. */
        fun clearStale(context: Context) {
            context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
            SelfAdbPairingNotifier.clearStale(context)
        }

        /** Starts the service for an attempt that [SelfAdbController.begin] accepted. */
        fun start(context: Context) {
            context.startForegroundService(Intent(context, SelfAdbService::class.java))
        }
    }
}
