package io.openshm.patcher

import io.openshm.patcher.ui.components.CheckStatus
import io.openshm.patcher.ui.screens.install.InstallItem
import io.openshm.patcher.ui.screens.install.InstallUiState
import io.openshm.patcher.ui.screens.install.SelfAdbPhase
import io.openshm.patcher.ui.screens.install.continuesAfterAdbSuccess
import io.openshm.patcher.ui.screens.install.installFooterAuto
import io.openshm.patcher.ui.screens.install.installNeedsUser
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

class InstallFooterAutoTest {
    @Test
    fun startIsAutoWithoutErrorOnlyOnceTheChangesWereConfirmed() {
        assertTrue(installFooterAuto(InstallUiState(consentCovered = true), phone = false))
        assertTrue(installFooterAuto(InstallUiState(consentCovered = true), phone = true))
        // Without a stored confirmation that covers this exact set nothing starts by itself.
        assertFalse(installFooterAuto(InstallUiState(), phone = false))
        assertFalse(installFooterAuto(InstallUiState(), phone = true))
    }

    @Test
    fun anUnconfirmedRunWaitsForTheUserButContinueAfterADoneRunStillAdvances() {
        assertTrue(installNeedsUser(InstallUiState(), phone = false))
        val done = InstallUiState(items = listOf(InstallItem("shm-watch", "SHM", "p", CheckStatus.Passed)))
        assertTrue(installFooterAuto(done, phone = false))
        assertFalse(installNeedsUser(done, phone = false))
    }

    @Test
    fun theLeftoverConfirmationWaitsForTheUser() {
        assertTrue(installNeedsUser(InstallUiState(consentCovered = true, confirmingLeftovers = true), phone = false))
    }

    @Test
    fun theAdbSuccessOverlayStaysOnTheStepWhileOldCopiesWait() {
        val done = InstallUiState(items = listOf(InstallItem("bridge-phone", "Bridge", "p", CheckStatus.Passed)))
        assertTrue(continuesAfterAdbSuccess(done))
        // Moving on would skip the removal card and the self-test would send the user back here.
        assertFalse(continuesAfterAdbSuccess(done.copy(leftoversFound = listOf("old.prefix.shealth"))))
        // Once the removal runs, the card shows its progress and the step may move on afterwards.
        assertTrue(continuesAfterAdbSuccess(done.copy(leftoversFound = listOf("old.prefix.shealth"), removingLeftovers = listOf("old.prefix.shealth"))))
        assertFalse(continuesAfterAdbSuccess(done.copy(bridgeNeedsOpen = true)))
    }

    @Test
    fun retryIsNeverAuto() {
        assertFalse(installFooterAuto(InstallUiState(errorRes = R.string.action_retry), phone = false))
    }

    @Test
    fun continueWaitsWhileThePhoneBridgeStillNeedsOpening() {
        val done = InstallUiState(
            items = listOf(InstallItem("bridge-phone", "Bridge", "p", CheckStatus.Passed)),
            bridgeNeedsOpen = true,
        )
        assertTrue(done.done)
        assertFalse(installFooterAuto(done, phone = true))
        assertTrue(installFooterAuto(done.copy(bridgeNeedsOpen = false), phone = true))
        assertFalse(installFooterAuto(done.copy(running = true, bridgeNeedsOpen = false), phone = true))
        assertFalse(installFooterAuto(done.copy(running = true), phone = false))
        assertTrue(installFooterAuto(done, phone = false))
        assertTrue(installNeedsUser(done, phone = true))
        assertFalse(installNeedsUser(done, phone = false))
    }

    @Test
    fun waitsForTheUserOnlyWhereNothingRunsByItself() {
        assertFalse(installNeedsUser(InstallUiState(consentCovered = true), phone = true))
        assertFalse(installNeedsUser(InstallUiState(running = true, needsUnknownSources = true), phone = false))
        assertTrue(installNeedsUser(InstallUiState(consentCovered = true, needsUnknownSources = true), phone = false))
        // An error ends the run instead of pausing it.
        assertFalse(installNeedsUser(InstallUiState(needsUnknownSources = true, errorRes = R.string.action_retry), phone = false))
        for (phase in SelfAdbPhase.entries) {
            val expected = phase in setOf(SelfAdbPhase.WaitingForService, SelfAdbPhase.WaitingForCode, SelfAdbPhase.WrongCode, SelfAdbPhase.Ambiguous)
            assertEquals(phase.name, expected, installNeedsUser(InstallUiState(selfAdb = phase), phone = true))
        }
    }

    @Test
    fun anUnattendedRunStopsOnOldCopiesOnlyTheUserCanRemove() {
        val done = InstallUiState(
            items = listOf(InstallItem("bridge-watch", "Bridge", "w", CheckStatus.Passed)),
            leftoversFound = listOf("io.openshm.uc959db.shmbridge.watch"),
        )
        assertTrue(done.done)
        for (phone in listOf(true, false)) {
            assertFalse(installFooterAuto(done, phone))
            assertTrue(installNeedsUser(done, phone))
            // While Android removes them nothing waits on the user, and once gone the run goes on.
            assertFalse(installNeedsUser(done.copy(removingLeftovers = done.leftoversFound), phone))
            assertTrue(installFooterAuto(done.copy(leftoversFound = emptyList()), phone))
            // Copies another key signed are never removed here, so they never hold the run.
            assertTrue(installFooterAuto(done.copy(leftoversFound = emptyList(), leftoversForeign = done.leftoversFound), phone))
        }
    }
}
