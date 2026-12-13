package io.openshm.patcher

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.openshm.patcher.device.DebugSetupState
import io.openshm.patcher.ui.screens.install.LocalDebugSetupState
import io.openshm.patcher.ui.screens.install.SelfAdbPhase
import io.openshm.patcher.ui.screens.phoneadb.PhoneAdbScreen
import io.openshm.patcher.ui.screens.phoneadb.PhoneAdbUiState
import io.openshm.patcher.ui.theme.PatcherTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The step card is the one guide, and the Wireless debugging buttons only show where they can help. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-420dpi")
class SetupGuideScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private fun text(id: Int) = context.getString(id)

    private fun show(settings: DebugSetupState, phase: SelfAdbPhase? = null) = compose.setContent {
        PatcherTheme {
            CompositionLocalProvider(LocalDebugSetupState provides settings) {
                PhoneAdbScreen(PhoneAdbUiState(phase = phase), {}, {}, {}, {}, {})
            }
        }
    }

    @Test
    fun blockedHidesTheWirelessButtonsAndNamesTheWayOut() {
        show(DebugSetupState(debuggingBlocked = true, developerOptions = true, adbWifi = false))
        compose.onAllNodesWithText(text(R.string.phoneadb_connect)).assertCountEquals(0)
        compose.onAllNodesWithText(text(R.string.selfadb_open_wireless)).assertCountEquals(0)
        compose.onNodeWithText(text(R.string.setup_blocked_way_out_unattended), substring = true).assertExists()
    }

    @Test
    fun hiddenDeveloperOptionsLeaveAboutPhoneAsTheOnlyAction() {
        show(DebugSetupState(debuggingBlocked = false, developerOptions = false, adbWifi = false))
        compose.onNodeWithText(text(R.string.setup_step_unlock_action)).assertExists()
        compose.onAllNodesWithText(text(R.string.selfadb_open_wireless)).assertCountEquals(0)
        compose.onAllNodesWithText(text(R.string.phoneadb_connect)).assertCountEquals(0)
    }

    @Test
    fun visibleDeveloperOptionsKeepTheWirelessButtons() {
        show(DebugSetupState(debuggingBlocked = false, developerOptions = true, adbWifi = false))
        compose.onNodeWithText(text(R.string.phoneadb_connect)).assertExists()
        compose.onNodeWithText(text(R.string.selfadb_open_wireless)).assertExists()
    }

    @Test
    fun whileWaitingTheCardIsTheOnlyInstruction() {
        show(DebugSetupState(debuggingBlocked = false, developerOptions = true, adbWifi = true), SelfAdbPhase.WaitingForService)
        // The old phase text (a numbered list of its own) is gone; its first line is plain text.
        val phaseText = text(R.string.phone_adb_waiting_service).replace("**", "").lineSequence().first().removePrefix("1. ")
        compose.onAllNodesWithText(phaseText, substring = true).assertCountEquals(0)
        // One progress readout: the card's ("Step 3 of 5"), none from an older walk-through.
        compose.onAllNodesWithContentDescription(context.getString(R.string.setup_progress_cd, 3, 5)).assertCountEquals(1)
        compose.onAllNodesWithContentDescription(context.getString(R.string.setup_progress_cd, 1, 4)).assertCountEquals(0)
        compose.onNodeWithText(text(R.string.setup_step_heading)).assertExists()
    }
}
