package io.openshm.patcher

import io.openshm.patcher.ui.nav.Route
import io.openshm.patcher.ui.nav.route
import io.openshm.patcher.ui.screens.selftest.SelfTestFix
import org.junit.Assert.assertEquals
import org.junit.Test

class SelfTestFixRouteTest {
    @Test
    fun `the phone connection fix opens this phone's Wireless debugging step`() {
        assertEquals(Route.PhoneAdb, SelfTestFix.PhoneAdb.route())
    }
}
