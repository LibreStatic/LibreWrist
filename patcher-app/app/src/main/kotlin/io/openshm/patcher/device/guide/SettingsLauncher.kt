package io.openshm.patcher.device.guide

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import io.openshm.patcher.BuildConfig
import io.openshm.patcher.data.Automation
import io.openshm.patcher.device.DebugStep
import io.openshm.patcher.device.LaunchRequest
import io.openshm.patcher.device.SetupProbe

/**
 * Starts the Settings screen behind a [LaunchRequest]. A screen inside Developer options opens About
 * phone instead while they are still hidden, because that is where the user unhides them; the in-app
 * card and the status notification say what to tap there. In every build but the guide build nothing
 * watches or touches Settings itself; in the guide build a request that names a walk-through goes to
 * Tic's accessibility guide ([installedGuide]) when [guideRoute] says so.
 */
@Composable
fun rememberSettingsLauncher(host: GuideHost = installedGuide): (LaunchRequest) -> Unit {
    val context = LocalContext.current
    val plain = remember(context) { { request: LaunchRequest -> startPlain(context, resolve(context, request)); Unit } }
    val guided = host.rememberGuidedLauncher(plain)
    return remember(context, host, plain, guided) {
        { request ->
            val route = guideRoute(
                request,
                guideAvailable = BuildConfig.GUIDE_AVAILABLE && host.available,
                tipsOn = Automation.state.value.guidePet,
                serviceOn = { host.isEnabled(context) },
            )
            if (route == GuideRoute.Plain) plain(request) else guided(request, route)
        }
    }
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
