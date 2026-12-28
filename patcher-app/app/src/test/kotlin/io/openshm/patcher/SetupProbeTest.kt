package io.openshm.patcher

import io.openshm.patcher.device.DebugSetupState
import io.openshm.patcher.device.DebugStep
import io.openshm.patcher.device.SetupProbe
import io.openshm.patcher.ui.screens.install.SelfAdbPhase
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SetupProbeTest {
    private val blocked = DebugSetupState(debuggingBlocked = true, developerOptions = true, adbWifi = true)
    private val hidden = DebugSetupState(debuggingBlocked = false, developerOptions = false, adbWifi = false)
    private val wirelessOff = DebugSetupState(debuggingBlocked = false, developerOptions = true, adbWifi = false)
    private val wirelessOn = DebugSetupState(debuggingBlocked = false, developerOptions = true, adbWifi = true)
    private val unknown = DebugSetupState()

    @Test
    fun settingsDecideTheStepBeforeTheAttemptKnowsMore() {
        val table = listOf(
            blocked to DebugStep.Blocked,
            hidden to DebugStep.UnlockDeveloperOptions,
            wirelessOff to DebugStep.TurnOnWirelessDebugging,
            wirelessOn to DebugStep.OpenPairingDialog,
        )
        // Before an attempt and while it waits for the pairing screen, only the settings count.
        for (phase in listOf(null, SelfAdbPhase.Reconnecting, SelfAdbPhase.WaitingForService, SelfAdbPhase.Ambiguous, SelfAdbPhase.Failed)) {
            for ((state, expected) in table) assertEquals("$state / $phase", expected, SetupProbe.nextStep(state, phase))
        }
    }

    @Test
    fun blockedWinsOverHiddenDeveloperOptions() {
        assertEquals(DebugStep.Blocked, SetupProbe.nextStep(hidden.copy(debuggingBlocked = true), null))
    }

    @Test
    fun hiddenDeveloperOptionsWinOverAStaleWirelessFlag() {
        assertEquals(DebugStep.UnlockDeveloperOptions, SetupProbe.nextStep(hidden.copy(adbWifi = true), null))
    }

    @Test
    fun redactedDeveloperOptionsNeverSendAndroid17ToAboutPhone() {
        val state = hidden.copy(developerOptions = SetupProbe.developerOptions(37, false))
        assertNull(state.developerOptions)
        assertEquals(DebugStep.OpenPairingDialog, SetupProbe.nextStep(state.copy(adbWifi = true), null))
        assertEquals(DebugStep.TurnOnWirelessDebugging, SetupProbe.nextStep(state, null))
        assertEquals(DebugStep.TurnOnWirelessDebugging, SetupProbe.nextStep(state.copy(adbWifi = null), null))
        assertEquals(DebugStep.Blocked, SetupProbe.nextStep(state.copy(debuggingBlocked = true), null))
    }

    @Test
    fun onlyAReportedOffOnAndroid17AndLaterIsAmbiguous() {
        assertEquals(false, SetupProbe.developerOptions(36, false))
        assertEquals(true, SetupProbe.developerOptions(37, true))
        assertNull(SetupProbe.developerOptions(36, null))
        assertNull(SetupProbe.developerOptions(38, false))
    }

    @Test
    fun onlyOfferUnlockHelpWhileWirelessDebuggingMayNeedTurningOn() {
        for (step in DebugStep.entries) {
            assertEquals(step == DebugStep.TurnOnWirelessDebugging, SetupProbe.offerUnlock(step, 37))
            assertFalse(SetupProbe.offerUnlock(step, 36))
        }
    }

    @Test
    fun earlierAndroidVersionsKeepTheReportedDeveloperSetting() {
        for (sdk in 31..36) {
            for (enabled in listOf(true, false, null)) {
                assertEquals(enabled, SetupProbe.developerOptions(sdk, enabled))
            }
        }
    }

    @Test
    fun theAttemptsOwnEvidenceWinsOverTheSettings() {
        for (state in listOf(blocked, hidden, wirelessOff, wirelessOn, unknown)) {
            for (phase in listOf(SelfAdbPhase.WaitingForCode, SelfAdbPhase.WrongCode, SelfAdbPhase.Connecting)) {
                assertEquals("$state / $phase", DebugStep.TypeCode, SetupProbe.nextStep(state, phase))
            }
            assertEquals(DebugStep.Connected, SetupProbe.nextStep(state, SelfAdbPhase.Granting))
        }
    }

    @Test
    fun unreadableValuesFallBackToThePlainPath() {
        // Nothing readable: the same advice the plain path gives (Developer options, Wireless debugging).
        assertEquals(DebugStep.TurnOnWirelessDebugging, SetupProbe.nextStep(unknown, null))
        assertEquals(DebugStep.TurnOnWirelessDebugging, SetupProbe.nextStep(unknown.copy(developerOptions = true), null))
        assertEquals(DebugStep.OpenPairingDialog, SetupProbe.nextStep(unknown.copy(adbWifi = true), null))
        assertEquals(DebugStep.UnlockDeveloperOptions, SetupProbe.nextStep(unknown.copy(developerOptions = false), null))
    }

    @Test
    fun progressDotsCoverEveryStepButBlocked() {
        assertEquals(5, DebugStep.COUNT)
        assertEquals(0, DebugStep.Blocked.position)
        assertEquals(listOf(1, 2, 3, 4, 5), DebugStep.entries.drop(1).map { it.position })
    }

    @Test
    fun notificationTextFollowsTheStepWithoutMarkdown() {
        val texts = mapOf(
            R.string.setup_step_blocked to "Blocked here",
            R.string.setup_step_unlock_notification to "In About phone, tap Build number 7 times, then come back to LibreWrist",
            R.string.setup_step_turn_on to "Turn on **Wireless debugging**",
            R.string.setup_step_pair to "Tap **Pair device with pairing code**",
        )
        val resolve = { id: Int -> texts.getValue(id) }
        assertEquals("Blocked here", SetupProbe.notificationHint(blocked, null, resolve))
        // Not the card's text: its "come back here" would point at Settings, where the notification is read.
        assertEquals("In About phone, tap Build number 7 times, then come back to LibreWrist", SetupProbe.notificationHint(hidden, null, resolve))
        assertEquals("Turn on Wireless debugging", SetupProbe.notificationHint(wirelessOff, SelfAdbPhase.WaitingForService, resolve))
        assertEquals("Tap Pair device with pairing code", SetupProbe.notificationHint(wirelessOn, SelfAdbPhase.WaitingForService, resolve))
        // The code prompt and the connected state keep the notifier's own texts.
        assertNull(SetupProbe.notificationHint(wirelessOn, SelfAdbPhase.WaitingForCode, resolve))
        assertNull(SetupProbe.notificationHint(wirelessOn, SelfAdbPhase.Granting, resolve))
    }

    @Test
    fun everyStepHasItsOwnCardText() {
        val ids = DebugStep.entries.map(SetupProbe::cardText)
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test
    fun theManifestDeclaresNoAccessibilityService() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertFalse(manifest.contains("BIND_ACCESSIBILITY_SERVICE"))
        assertFalse(manifest.contains("android.accessibilityservice"))
        assertTrue(File("src/main/res/xml").listFiles().orEmpty().none { it.readText().contains("accessibility-service") })
    }
}
