package io.openshm.patcher.device.guide

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import io.openshm.patcher.device.LaunchRequest

/**
 * Tic's interactive guide over the Settings screens LibreWrist hands off to. Only the guide build
 * (`-Pguide`, package `.guide`) has one: its accessibility service lives in `src/guide`, which no other
 * build compiles. Main code reaches it only through [installedGuide], which every other build binds to
 * [NoGuide] (`src/guideOff`), so their APKs carry neither the service nor its code.
 */
interface GuideHost {
    /** False in every build without the accessibility service. */
    val available: Boolean

    /** The user turned the accessibility service on in Android's accessibility settings. */
    fun isEnabled(context: Context): Boolean

    /**
     * Handles a request [guideRoute] sent to [GuideRoute.Guided] or [GuideRoute.AskFirst]: starts it with Tic
     * on it, or first explains the service and offers to turn it on (always the user's step). [plain] opens a
     * request without the guide, for "Not now" and for anything that cannot be guided.
     */
    @Composable
    fun rememberGuidedLauncher(plain: (LaunchRequest) -> Unit): (LaunchRequest, GuideRoute) -> Unit

    /** How long the app should stay behind Settings before it comes back after pairing, so Tic's last words can be read. */
    fun returnHoldMillis(): Long
}

/** The builds without the guide: every request opens plainly and nothing waits for Tic. */
object NoGuide : GuideHost {
    override val available: Boolean = false

    override fun isEnabled(context: Context): Boolean = false

    @Composable
    override fun rememberGuidedLauncher(plain: (LaunchRequest) -> Unit): (LaunchRequest, GuideRoute) -> Unit =
        remember(plain) { { request, _ -> plain(request) } }

    override fun returnHoldMillis(): Long = 0L
}

/** Where a Settings hand-off goes. */
enum class GuideRoute {
    /** Opened as is, without Tic. */
    Plain,

    /** Opened with Tic on it: the service is on. */
    Guided,

    /** The service is off: explain it and offer to turn it on first. */
    AskFirst,
}

/**
 * Only a request that names a walk-through, in a build that has the guide ([guideAvailable]), with Tic's tips
 * on, ever leaves [GuideRoute.Plain]. [serviceOn] is asked only then.
 */
fun guideRoute(request: LaunchRequest, guideAvailable: Boolean, tipsOn: Boolean, serviceOn: () -> Boolean): GuideRoute = when {
    request.guide == null || !guideAvailable || !tipsOn -> GuideRoute.Plain
    serviceOn() -> GuideRoute.Guided
    else -> GuideRoute.AskFirst
}
