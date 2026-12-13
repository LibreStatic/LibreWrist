package io.openshm.patcher.device.guide

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import io.openshm.patcher.device.DebugStep
import io.openshm.patcher.device.LaunchRequest
import io.openshm.patcher.device.SetupProbe

/**
 * Starts the Settings screen behind a [LaunchRequest]. A screen inside Developer options opens About
 * phone instead while they are still hidden, because that is where the user unhides them; the in-app
 * card and the status notification say what to tap there. Nothing watches or touches Settings itself.
 */
@Composable
fun rememberSettingsLauncher(): (LaunchRequest) -> Unit {
    val context = LocalContext.current
    return remember(context) { { request -> startPlain(context, resolve(context, request)) } }
}

/** About phone in place of a Developer options screen while they are hidden (and not blocked by policy). */
private fun resolve(context: Context, request: LaunchRequest): LaunchRequest {
    if (!request.needsDeveloperOptions) return request
    if (SetupProbe.nextStep(SetupProbe.read(context), null) != DebugStep.UnlockDeveloperOptions) return request
    return aboutPhone()
}

private fun aboutPhone() = LaunchRequest(
    Intent(Settings.ACTION_DEVICE_INFO_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
)

/** False when neither the screen nor its fallback could be started. */
private fun startPlain(context: Context, request: LaunchRequest): Boolean =
    try {
        context.startActivity(request.intent)
        true
    } catch (e: ActivityNotFoundException) {
        request.fallback?.let { runCatching { context.startActivity(it) }.isSuccess } ?: false
    }

/** Opens About phone, where the user taps Build number to unhide Developer options. */
fun openAboutPhone(context: Context): Boolean = startPlain(context, aboutPhone())
