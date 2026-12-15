package io.openshm.patcher

import android.content.Context
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.openshm.patcher.data.Automation
import io.openshm.patcher.data.AutomationState
import io.openshm.patcher.ui.screens.welcome.AutomationToggles
import io.openshm.patcher.ui.screens.welcome.WelcomeEvent
import io.openshm.patcher.ui.theme.PatcherTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * The old "Interactive guide" switch became "Show Tic's tips" on the same `guidePet` key: whatever the
 * user chose before carries over, and the switch is shown in every build.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class TicTipsSettingTest {
    @get:Rule
    val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs get() = context.getSharedPreferences("automation", Context.MODE_PRIVATE)

    @After
    fun reset() {
        prefs.edit().clear().commit()
        Automation.init(context)
    }

    @Test
    fun aGuideTurnedOffBeforeKeepsTheTipsOff() {
        prefs.edit().clear().putBoolean("guidePet", false).commit()
        Automation.init(context)
        assertFalse(Automation.state.value.guidePet)
    }

    @Test
    fun aGuideLeftOnOrNeverSetShowsTheTips() {
        prefs.edit().clear().commit()
        Automation.init(context)
        assertTrue(Automation.state.value.guidePet)
        prefs.edit().putBoolean("guidePet", true).commit()
        Automation.init(context)
        assertTrue(Automation.state.value.guidePet)
    }

    @Test
    fun turningTheTipsOffIsStoredUnderTheOldKey() {
        prefs.edit().clear().commit()
        Automation.init(context)
        Automation.setGuidePet(false)
        assertFalse(prefs.getBoolean("guidePet", true))
    }

    @Test
    fun theSwitchIsShownAndSendsItsEvent() {
        val events = mutableListOf<WelcomeEvent>()
        compose.setContent {
            PatcherTheme { AutomationToggles(AutomationState(guidePet = true), onEvent = { events += it }) }
        }
        val label = context.getString(R.string.setup_tips_title)
        compose.onNodeWithText(label).assertIsOn().performClick()
        assertEquals(WelcomeEvent.SetGuidePet(false), events.single())
    }

    @Test
    fun theSwitchShowsAStoredOff() {
        compose.setContent { PatcherTheme { AutomationToggles(AutomationState(guidePet = false), onEvent = {}) } }
        compose.onNodeWithText(context.getString(R.string.setup_tips_title)).assertIsOff()
    }
}
