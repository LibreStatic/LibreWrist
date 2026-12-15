package io.openshm.patcher

import io.openshm.patcher.ui.nav.Route
import io.openshm.patcher.ui.nav.route
import io.openshm.patcher.ui.screens.selftest.SelfTestFix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class WatchTroubleshootRouteTest {
    @Test
    fun `the self-test opens the troubleshooting worded for a paired watch`() {
        assertEquals(Route.WatchTroubleshoot, SelfTestFix.WearableTroubleshoot.route())
    }

    @Test
    fun `the paired-watch troubleshooting has its own path`() {
        assertNotEquals(Route.WearableTroubleshoot.path, Route.WatchTroubleshoot.path)
    }
}
