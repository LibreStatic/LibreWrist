package io.openshm.patcher.device

import android.content.Context
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import android.provider.Settings
import androidx.annotation.StringRes
import io.openshm.patcher.R
import io.openshm.patcher.ui.screens.install.SelfAdbPhase

/**
 * What the phone's own settings say about Wireless debugging. Each value is null when it could not be
 * read (an OEM or a newer Android may refuse); the probe then falls back to the plain Settings path.
 */
data class DebugSetupState(
    /** `UserManager.DISALLOW_DEBUGGING_FEATURES` is set (a work profile or a policy). */
    val debuggingBlocked: Boolean? = null,
    /** `Settings.Global.DEVELOPMENT_SETTINGS_ENABLED`: Developer options are shown. */
    val developerOptions: Boolean? = null,
    /** `adb_wifi_enabled`: Wireless debugging is on. */
    val adbWifi: Boolean? = null,
)

/** The next thing the user does to pair this phone with its own Wireless debugging. */
enum class DebugStep {
    /** Debugging is forbidden on this phone: no step can work. */
    Blocked,
    UnlockDeveloperOptions,
    TurnOnWirelessDebugging,
    OpenPairingDialog,
    TypeCode,
    Connected,
    ;

    /** 1-based position in the progress dots; 0 for [Blocked], which has no progress to show. */
    val position: Int get() = if (this == Blocked) 0 else ordinal

    companion object {
        /** How many progress dots there are: every step but [Blocked]. */
        val COUNT = entries.size - 1
    }
}

/**
 * Works out the guided setup's next step from public (or readable) settings and the self-ADB attempt.
 * It never reads another app's screen: only global settings, a user restriction, and what the app's
 * own mDNS discovery and connection already know ([SelfAdbPhase]).
 */
object SetupProbe {
    private const val ADB_WIFI_ENABLED = "adb_wifi_enabled"

    /**
     * The next step. Evidence from the attempt wins over the settings: the pairing service seen by mDNS
     * means the pairing dialog is open, whatever a setting says. A value that could not be read never
     * sends the user somewhere else than the plain path would.
     */
    fun nextStep(state: DebugSetupState, phase: SelfAdbPhase?): DebugStep = when {
        phase == SelfAdbPhase.Granting -> DebugStep.Connected
        phase == SelfAdbPhase.WaitingForCode || phase == SelfAdbPhase.WrongCode || phase == SelfAdbPhase.Connecting -> DebugStep.TypeCode
        state.debuggingBlocked == true -> DebugStep.Blocked
        state.developerOptions == false -> DebugStep.UnlockDeveloperOptions
        state.adbWifi == true -> DebugStep.OpenPairingDialog
        else -> DebugStep.TurnOnWirelessDebugging
    }

    /** The step's text for the in-app card (may hold `**bold**`). */
    @StringRes
    fun cardText(step: DebugStep): Int = when (step) {
        DebugStep.Blocked -> R.string.setup_step_blocked
        DebugStep.UnlockDeveloperOptions -> R.string.setup_step_unlock
        DebugStep.TurnOnWirelessDebugging -> R.string.setup_step_turn_on
        DebugStep.OpenPairingDialog -> R.string.setup_step_pair
        DebugStep.TypeCode -> R.string.setup_step_code
        DebugStep.Connected -> R.string.setup_step_connected
    }

    /**
     * The step's text for the status notification while the user is in Settings, or null when the
     * notifier's own text fits better (the code prompt has its own notification; connected is shown as such).
     */
    @StringRes
    fun notificationText(step: DebugStep): Int? = when (step) {
        DebugStep.TypeCode, DebugStep.Connected -> null
        // The card's "come back here" would point at Settings, where the notification is read.
        DebugStep.UnlockDeveloperOptions -> R.string.setup_step_unlock_notification
        else -> cardText(step)
    }

    /** The status notification's text for [state] and [phase], resolved with [text]; null for the default. */
    fun notificationHint(state: DebugSetupState, phase: SelfAdbPhase?, text: (Int) -> String): String? =
        notificationText(nextStep(state, phase))?.let { plain(text(it)) }

    /** Notifications have no `**bold**`: the markers are dropped. */
    fun plain(text: String): String = text.replace("**", "")

    // Android 17 can return 0 to third-party apps even when Developer options are on.
    internal fun developerOptions(sdk: Int, enabled: Boolean?): Boolean? =
        if (sdk >= 37 && enabled == false) null else enabled

    // A redacted zero can also mean the menu really is hidden. Keep the wireless actions available.
    internal fun offerUnlock(step: DebugStep, sdk: Int): Boolean =
        sdk >= 37 && step == DebugStep.TurnOnWirelessDebugging

    fun read(context: Context): DebugSetupState {
        val resolver = context.contentResolver
        return DebugSetupState(
            debuggingBlocked = runCatching {
                context.getSystemService(UserManager::class.java)?.hasUserRestriction(UserManager.DISALLOW_DEBUGGING_FEATURES)
            }.getOrNull(),
            developerOptions = developerOptions(
                Build.VERSION.SDK_INT,
                readFlag { Settings.Global.getInt(resolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED) },
            ),
            adbWifi = readFlag { Settings.Global.getInt(resolver, ADB_WIFI_ENABLED) },
        )
    }

    /** Missing (never set) reads as off; a refused read ([SecurityException]) as unknown. */
    private inline fun readFlag(get: () -> Int): Boolean? = try {
        get() != 0
    } catch (e: Settings.SettingNotFoundException) {
        false
    } catch (e: SecurityException) {
        null
    } catch (e: RuntimeException) {
        null
    }

    /**
     * Calls [onChange] on the main thread whenever Developer options or Wireless debugging is switched.
     * Only for the length of a pairing attempt: close the returned handle when it ends.
     */
    fun observe(context: Context, onChange: () -> Unit): AutoCloseable {
        val resolver = context.applicationContext.contentResolver
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) = onChange()
        }
        listOf(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, ADB_WIFI_ENABLED).forEach { key ->
            runCatching { resolver.registerContentObserver(Settings.Global.getUriFor(key), false, observer) }
        }
        return AutoCloseable { runCatching { resolver.unregisterContentObserver(observer) } }
    }
}
