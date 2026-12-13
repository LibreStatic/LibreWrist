package io.openshm.patcher.adb

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.util.Log
import java.net.InetAddress
import java.net.NetworkInterface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * User-facing notification strings. These are the only user-facing text in this module; the app
 * passes localised versions. Defaults are English.
 */
data class SelfAdbTexts(
    val channelName: String = "Pairing with this phone",
    val codeChannelName: String = "Pairing code",
    val waitingForService: String = "Open Developer options, Wireless debugging, Pair device with pairing code",
    val enterCodeTitle: String = "Enter the pairing code",
    val enterCodeBody: String = "Type the six-digit code shown on the pairing screen.",
    val replyLabel: String = "Pairing code",
    val replyAction: String = "Enter code",
    val wrongCode: String = "That code did not work. Check the pairing screen and try again.",
    val pairing: String = "Pairing...",
    val connecting: String = "Connecting...",
    val connected: String = "Connected to this phone's ADB",
    val ambiguous: String = "More than one Wireless debugging service was found on this phone. Turn Wireless debugging off and on, then try again.",
    val failed: String = "Could not connect",
    val backToApp: String = "Back to LibreWrist",
    val nextStep: String = "Next step",
)

/**
 * Self-ADB (Shizuku-style): lets the user pair the phone with its own Wireless debugging by typing
 * the code into a notification, because the system pairing dialog disappears when the app's
 * activity is shown. Hooks: [session] for state, [SelfAdbPairingReceiver] for the typed code.
 *
 * Progress goes to a quiet notification. The moment discovery sees the pairing service (that is,
 * the user opened "Pair device with pairing code"), a separate high-importance notification pops
 * up as a heads-up over the pairing dialog with an inline reply, so the code can be typed without
 * leaving it. A wrong code pops it up again.
 *
 * While the user looks for the pairing screen, [setStepHint] replaces the progress text with the next
 * step the app worked out; with a [contentIntent], the progress notification opens the app and offers
 * it as a "back" action too.
 *
 * Needs the `POST_NOTIFICATIONS` runtime permission on Android 13+ (the app requests it). The
 * session is only as long-lived as the process: run it from a foreground service while pairing.
 */
class SelfAdbPairingNotifier(
    context: Context,
    backend: AdbBackend,
    scope: CoroutineScope,
    private val texts: SelfAdbTexts = SelfAdbTexts(),
    private val smallIconRes: Int = android.R.drawable.ic_dialog_info,
    discovery: AdbDiscovery = AdbDiscovery(context),
    private val contentIntent: PendingIntent? = null,
    /** The key a new pairing uses (see [SelfAdbSession]); reconnects use [backend]. */
    pairingBackend: AdbBackend = backend,
) {
    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(NotificationManager::class.java)
    private val scope = scope
    val session = SelfAdbSession(
        backend = backend,
        pairingServices = discovery.discover(AdbServiceType.PAIRING),
        connectServices = discovery.discover(AdbServiceType.CONNECT),
        scope = scope,
        isLocalHost = AndroidOwnAddresses(appContext)::contains,
        log = { Log.i(LOG_TAG, it) },
        endpointStore = PrefsSelfAdbEndpointStore(appContext),
        pairingBackend = pairingBackend,
    )
    private var renderJob: Job? = null
    private val stepHint = MutableStateFlow<String?>(null)

    /** The next step's text, shown while discovery waits for the pairing screen; null for the default. */
    fun setStepHint(text: String?) {
        stepHint.value = text
    }

    /** Posts the notification and starts discovery. Fails if notifications are not allowed. */
    fun start() {
        if (appContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            throw AdbException.Notifications("The notification permission is not granted")
        }
        // Channel importance is fixed once created: the old single channel is replaced.
        manager.deleteNotificationChannel(LEGACY_CHANNEL_ID)
        manager.createNotificationChannels(
            listOf(
                NotificationChannel(CHANNEL_ID, texts.channelName, NotificationManager.IMPORTANCE_LOW),
                NotificationChannel(CODE_CHANNEL_ID, texts.codeChannelName, NotificationManager.IMPORTANCE_HIGH),
            ),
        )
        current = this
        Log.i(LOG_TAG, "notifier start")
        session.start()
        renderJob?.cancel()
        renderJob = scope.launch {
            // One collector, so a hint change never races a state change; the hint only matters while waiting.
            combine(session.state, stepHint) { state, hint -> state to hint.takeIf { state == SelfAdbState.WaitingForPairingService } }
                .distinctUntilChanged()
                .collect { (state, hint) -> render(state, hint) }
        }
    }

    fun stop() {
        Log.i(LOG_TAG, "notifier stop")
        renderJob?.cancel()
        session.stop()
        manager.cancel(NOTIFICATION_ID)
        manager.cancel(CODE_NOTIFICATION_ID)
        if (current === this) current = null
    }

    internal fun onCodeSubmitted(code: String) {
        session.submitCode(code)
        // Clears the reply spinner immediately; the state collector then posts the real status.
        render(SelfAdbState.Pairing)
    }

    private fun render(state: SelfAdbState, hint: String? = null) {
        Log.i(LOG_TAG, "render ${state.javaClass.simpleName}")
        if (state is SelfAdbState.WaitingForCode) {
            // Not "only alert once": every prompt, including the retry after a wrong code, must
            // show as a heads-up over the pairing dialog.
            val prompt = Notification.Builder(appContext, CODE_CHANNEL_ID)
                .setSmallIcon(smallIconRes)
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setContentTitle(texts.enterCodeTitle)
                .setContentText(if (state.lastFailure == null) texts.enterCodeBody else texts.wrongCode)
                .setOngoing(true)
                .addAction(replyAction())
            manager.cancel(NOTIFICATION_ID)
            manager.notify(CODE_NOTIFICATION_ID, prompt.build())
            return
        }
        manager.cancel(CODE_NOTIFICATION_ID)
        val builder = Notification.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(smallIconRes)
            .setOnlyAlertOnce(true)
        contentIntent?.let {
            builder.setContentIntent(it)
                .addAction(Notification.Action.Builder(Icon.createWithResource(appContext, smallIconRes), texts.backToApp, it).build())
        }
        when (state) {
            SelfAdbState.Idle -> {
                manager.cancel(NOTIFICATION_ID)
                return
            }
            SelfAdbState.WaitingForPairingService -> {
                val text = hint ?: texts.waitingForService
                builder.setContentTitle(if (hint != null) texts.nextStep else texts.enterCodeTitle).setContentText(text)
                    .setStyle(Notification.BigTextStyle().bigText(text)).setOngoing(true)
            }
            is SelfAdbState.WaitingForCode -> return // posted above on its own channel
            SelfAdbState.AmbiguousService ->
                builder.setContentTitle(texts.failed).setContentText(texts.ambiguous).setOngoing(true)
            SelfAdbState.Pairing -> builder.setContentTitle(texts.pairing).setOngoing(true)
            SelfAdbState.Reconnecting, SelfAdbState.WaitingForConnectService, SelfAdbState.Connecting ->
                builder.setContentTitle(texts.connecting).setOngoing(true)
            is SelfAdbState.Connected -> builder.setContentTitle(texts.connected).setTimeoutAfter(10_000)
            is SelfAdbState.Failed -> builder.setContentTitle(texts.failed).setContentText(state.error.message)
        }
        manager.notify(NOTIFICATION_ID, builder.build())
    }

    private fun replyAction(): Notification.Action {
        val input = RemoteInput.Builder(KEY_CODE).setLabel(texts.replyLabel).build()
        // Explicit component and FLAG_MUTABLE: required for inline reply on Android 12+.
        val intent = Intent(appContext, SelfAdbPairingReceiver::class.java).setAction(ACTION_PAIR)
        val pending = PendingIntent.getBroadcast(
            appContext,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
        return Notification.Action.Builder(Icon.createWithResource(appContext, smallIconRes), texts.replyAction, pending)
            .addRemoteInput(input)
            .build()
    }

    companion object {
        const val ACTION_PAIR = "io.openshm.patcher.adb.action.SELF_ADB_PAIR"
        const val KEY_CODE = "io.openshm.patcher.adb.extra.PAIRING_CODE"
        const val CHANNEL_ID = "openshm_self_adb_status"
        const val CODE_CHANNEL_ID = "openshm_self_adb_code"
        private const val LOG_TAG = "SelfAdb"
        private const val LEGACY_CHANNEL_ID = "openshm_self_adb"
        private const val NOTIFICATION_ID = 0x5e1f
        private const val CODE_NOTIFICATION_ID = 0x5e20

        /** Removes notifications an earlier process left behind; call it when the process starts. */
        fun clearStale(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.cancel(NOTIFICATION_ID)
            manager.cancel(CODE_NOTIFICATION_ID)
        }

        /** The active notifier, so the manifest-registered receiver can reach it. */
        @Volatile
        internal var current: SelfAdbPairingNotifier? = null
    }
}

/** Receives the code typed into the notification and hands it to the active session. */
class SelfAdbPairingReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != SelfAdbPairingNotifier.ACTION_PAIR) return
        val code = RemoteInput.getResultsFromIntent(intent)
            ?.getCharSequence(SelfAdbPairingNotifier.KEY_CODE)?.toString()?.trim()
            ?: return
        // No active notifier means the process was restarted: the user starts pairing again.
        SelfAdbPairingNotifier.current?.onCodeSubmitted(code)
    }
}

/**
 * Whether a host from mDNS is one of this device's own addresses. `NetworkInterface` alone is not
 * trusted: on recent Android versions apps cannot always enumerate their own interfaces, which
 * would hide the device's own services and leave pairing silently waiting. The addresses the
 * system reports for every network ([ConnectivityManager]) count too.
 */
class AndroidOwnAddresses(context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    fun contains(host: String): Boolean {
        if (SelfAdbSession.isOwnAddress(host)) return true
        val address = try {
            InetAddress.getByName(host)
        } catch (e: Exception) {
            return false
        }
        return fromNetworks(address) || fromInterfaces(address)
    }

    @Suppress("DEPRECATION")
    private fun fromNetworks(address: InetAddress): Boolean = try {
        connectivity?.allNetworks.orEmpty().any { network ->
            connectivity?.getLinkProperties(network)?.linkAddresses.orEmpty().any { it.address == address }
        }
    } catch (e: Exception) {
        false
    }

    private fun fromInterfaces(address: InetAddress): Boolean = try {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .any { nif -> nif.inetAddresses.toList().any { it == address } }
    } catch (e: Exception) {
        false
    }
}
