package io.openshm.patcher

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.openshm.patcher.data.Automation
import io.openshm.patcher.device.LaunchRequest
import io.openshm.patcher.device.PhoneSettings
import io.openshm.patcher.device.SettingsTarget
import io.openshm.patcher.device.guide.GuideHost
import io.openshm.patcher.device.guide.GuideRequest
import io.openshm.patcher.device.guide.GuideRoute
import io.openshm.patcher.device.guide.NoGuide
import io.openshm.patcher.device.guide.guideRoute
import io.openshm.patcher.device.guide.installedGuide
import io.openshm.patcher.device.guide.rememberSettingsLauncher
import io.openshm.patcher.ui.screens.devices.DevicesEvent
import io.openshm.patcher.ui.screens.devices.DevicesViewModel
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Only the guide build (`-Pguide`) may ever start Tic's overlay: every other build binds [NoGuide] and
 * opens every Settings hand-off plainly, whatever the request, the tips switch or a host claims.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class GuideAvailabilityTest {
    @get:Rule
    val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    private val guided = LaunchRequest(Intent(Settings.ACTION_SETTINGS), guide = GuideRequest.WirelessDebugging)

    @After
    fun reset() {
        context.getSharedPreferences("automation", Context.MODE_PRIVATE).edit().clear().commit()
        Automation.init(context)
    }

    @Test
    fun withoutTheGuideEveryRequestIsPlainAndTheServiceIsNeverAsked() {
        val requests = listOf(
            guided,
            PhoneSettings.wirelessDebugging(),
            PhoneSettings.intentFor(SettingsTarget.Overlay, "org.example", null),
            PhoneSettings.unknownSources(context),
            LaunchRequest(Intent(Settings.ACTION_SETTINGS)),
        )
        for (request in requests) for (tips in listOf(true, false)) {
            val route = guideRoute(request, guideAvailable = false, tipsOn = tips) { error("asked for the service") }
            assertEquals(GuideRoute.Plain, route)
        }
    }

    @Test
    fun theGuideBuildRoutesByTipsAndService() {
        val plain = LaunchRequest(Intent(Settings.ACTION_SETTINGS))
        assertEquals(GuideRoute.Plain, guideRoute(plain, true, true) { true })
        assertEquals(GuideRoute.Plain, guideRoute(guided, true, false) { true })
        assertEquals(GuideRoute.Guided, guideRoute(guided, true, true) { true })
        assertEquals(GuideRoute.AskFirst, guideRoute(guided, true, true) { false })
    }

    @Test
    fun removingPhoneAccessOpensSettingsWithoutStartingPairing() {
        val devices = DevicesViewModel(ApplicationProvider.getApplicationContext())
        try {
            devices.onEvent(DevicesEvent.OpenWirelessDebugging)
            val removal = runBlocking { withTimeout(1_000) { devices.launches.first() } }
            val pairing = PhoneSettings.wirelessDebugging()
            assertEquals(pairing.intent.action, removal.intent.action)
            assertTrue(removal.needsDeveloperOptions)
            assertEquals(GuideRoute.Plain, guideRoute(removal, true, true) { error("asked for the service") })
            assertEquals(GuideRequest.WirelessDebugging, pairing.guide)
            assertEquals(GuideRoute.Guided, guideRoute(pairing, true, true) { true })
        } finally {
            devices.viewModelScope.cancel()
        }
    }

    @Test
    fun theBoundGuideMatchesTheBuild() {
        assertEquals(BuildConfig.GUIDE_AVAILABLE, installedGuide.available)
        if (!BuildConfig.GUIDE_AVAILABLE) {
            assertSame(NoGuide, installedGuide)
            assertFalse(installedGuide.isEnabled(context))
            assertEquals(0L, installedGuide.returnHoldMillis())
        }
    }

    @Test
    fun theUpdateAssetPrefixMatchesTheBuild() {
        // Local builds add `.debug` or `.remoteacceptance` after the package of the shipped build.
        val base = BuildConfig.APPLICATION_ID.removeSuffix(".debug").removeSuffix(".remoteacceptance")
        val expected = when (base) {
            "io.openshm.patcher" -> "openshm-patcher"
            "io.openshm.patcher.noguide" -> "openshm-patcher-noguide"
            "io.openshm.patcher.guide" -> "openshm-patcher-guide"
            else -> error("unexpected application id ${BuildConfig.APPLICATION_ID}")
        }
        assertEquals(expected, BuildConfig.UPDATE_ASSET_PREFIX)
        assertEquals(base == "io.openshm.patcher.guide", BuildConfig.GUIDE_AVAILABLE)
        // Local packages cannot be updated from the production release channel.
        if (base != BuildConfig.APPLICATION_ID) assertEquals("", BuildConfig.UPDATE_REPO)
    }

    /** A host that claims the service is on: only a build with the guide may hand a request to it. */
    private class ClaimingHost : GuideHost {
        val handed = mutableListOf<Pair<LaunchRequest, GuideRoute>>()
        override val available = true
        override fun isEnabled(context: Context) = true

        @Composable
        override fun rememberGuidedLauncher(plain: (LaunchRequest) -> Unit): (LaunchRequest, GuideRoute) -> Unit =
            remember { { request, route -> handed += request to route } }

        override fun returnHoldMillis() = 0L
    }

    @Test
    fun theLauncherOnlyHandsOffToTheGuideInTheGuideBuild() {
        Automation.setGuidePet(true)
        val host = ClaimingHost()
        var launch: ((LaunchRequest) -> Unit)? = null
        compose.setContent { launch = rememberSettingsLauncher(host) }
        compose.runOnIdle { assertNotNull(launch) }
        compose.runOnIdle { launch!!(guided) }
        val started = shadowOf(ApplicationProvider.getApplicationContext<android.app.Application>()).nextStartedActivity
        if (BuildConfig.GUIDE_AVAILABLE) {
            assertEquals(listOf(guided to GuideRoute.Guided), host.handed)
        } else {
            assertTrue("the guide was handed ${host.handed}", host.handed.isEmpty())
            assertEquals(Settings.ACTION_SETTINGS, started?.action)
        }
    }
}
