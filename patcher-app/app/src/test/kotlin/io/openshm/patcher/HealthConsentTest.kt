package io.openshm.patcher

import io.openshm.patcher.ui.screens.devicelogs.HealthConsent
import org.junit.Assert.assertEquals
import org.junit.Test

class HealthConsentTest {
    @Test fun turningOnAsksFirstAndKeepsTheSwitchOff() {
        assertEquals(false to true, HealthConsent.request(includeHealth = false, enabled = true))
    }

    @Test fun allowSwitchesItOnAndClosesThePopUp() {
        assertEquals(true to false, HealthConsent.confirm())
    }

    @Test fun cancelLeavesItOffAndClosesThePopUp() {
        assertEquals(false to false, HealthConsent.dismiss(includeHealth = false))
    }

    @Test fun turningOffAppliesAtOnceWithoutAsking() {
        assertEquals(false to false, HealthConsent.request(includeHealth = true, enabled = false))
    }
}
