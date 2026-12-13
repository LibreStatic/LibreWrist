package io.openshm.patcher.revert

import io.openshm.patcher.TestCatalogue
import io.openshm.patcher.data.Device
import io.openshm.patcher.data.MemorySetupJournal
import io.openshm.patcher.data.SetupJournalState
import io.openshm.patcher.data.SignerRecord
import io.openshm.patcher.ui.screens.revert.Presence
import io.openshm.patcher.ui.screens.revert.RevertAction
import io.openshm.patcher.ui.screens.revert.RevertEvent
import io.openshm.patcher.ui.screens.revert.RevertItem
import io.openshm.patcher.ui.screens.revert.RevertProbe
import io.openshm.patcher.ui.screens.revert.RevertReport
import io.openshm.patcher.ui.screens.revert.RevertRunner
import io.openshm.patcher.ui.screens.revert.RevertUiState
import io.openshm.patcher.ui.screens.revert.SkipReason
import io.openshm.patcher.ui.screens.revert.StepOutcome
import io.openshm.patcher.ui.screens.revert.WatchReach
import io.openshm.patcher.ui.screens.revert.reduce
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The revert follows what the setup journal recorded, and never removes what another key signed. */
class RevertJournalTest {
    @Before fun catalogue() = TestCatalogue.install()

    private fun journal(build: MemorySetupJournal.() -> Unit): SetupJournalState = MemorySetupJournal().apply(build).read()

    private fun RevertRunner.probeAndRun(): Pair<RevertProbe, RevertReport> = runBlocking {
        val probe = probe(includeWatch = true)
        probe to run(probe.items, probe.watch == WatchReach.Reached || probe.watch == WatchReach.NotNeeded) { _, _ -> }
    }

    private fun RevertProbe.item(action: RevertAction): RevertItem? = items.firstOrNull { it.action == action }

    @Test
    fun aStockAppWeTurnedOffIsTurnedBackOnWithoutAsking() {
        val (phone, watch) = fullInstall()
        val probe = runBlocking { runner(phone, watch, journal = journal { stockDisabled(Device.Watch, STOCK_HM) }).probe(includeWatch = true) }
        assertFalse(probe.item(RevertAction.Enable)!!.askFirst)
    }

    @Test
    fun aStockAppWithoutARecordIsOnlyOffered() {
        val (phone, watch) = fullInstall()
        val probe = runBlocking { runner(phone, watch).probe(includeWatch = true) }
        val item = probe.item(RevertAction.Enable)!!
        assertTrue(item.askFirst)
        // Offered, not chosen: the review leaves it out until the user switches it on.
        val review = RevertUiState().reduce(RevertEvent.Probed(probe, null))
        val row = review.rows.first { it.item.key == item.key }
        assertFalse(row.included)
        val started = review.reduce(RevertEvent.Start)
        assertTrue(started.rows.none { it.item.key == item.key })
        val chosen = review.reduce(RevertEvent.ToggleRow(item.key)).reduce(RevertEvent.Start)
        assertTrue(chosen.rows.any { it.item.key == item.key })
    }

    @Test
    fun aStockAppThatWasAlreadyOffBeforeTheSetupIsLeftAlone() {
        val (phone, watch) = fullInstall()
        val (probe, _) = runner(phone, watch, journal = journal { stockAlreadyOff(Device.Watch, STOCK_HM) }).probeAndRun()
        assertNull(probe.item(RevertAction.Enable))
        assertTrue("enable:$STOCK_HM" !in watch.calls)
    }

    @Test
    fun theSettingGoesBackToTheValueRecordedBeforeTheSetup() {
        val (phone, watch) = fullInstall()
        watch.settings["doze_always_on"] = "0"
        val (probe, _) = runner(phone, watch, journal = journal { settingChanged(Device.Watch, "doze_always_on", "1") }).probeAndRun()
        val item = probe.item(RevertAction.RestoreSetting)!!
        assertFalse(item.askFirst)
        assertEquals("1", item.restoreTo)
        assertTrue("put:doze_always_on=1" in watch.calls)
    }

    @Test
    fun aSettingThatWasAlreadyAtItsRecordedValueIsNotTouched() {
        val (phone, watch) = fullInstall()
        watch.settings["doze_always_on"] = "0"
        val (probe, _) = runner(phone, watch, journal = journal { settingChanged(Device.Watch, "doze_always_on", "0") }).probeAndRun()
        assertEquals(Presence.Absent, probe.item(RevertAction.RestoreSetting)!!.presence)
        assertTrue(watch.calls.none { it.startsWith("put:") })
    }

    @Test
    fun aSettingWithoutARecordIsOnlyOfferedWithTheCatalogueDefault() {
        val (phone, watch) = fullInstall()
        val probe = runBlocking { runner(phone, watch).probe(includeWatch = true) }
        val item = probe.item(RevertAction.RestoreSetting)!!
        assertTrue(item.askFirst)
        assertNull(item.restoreTo)
        assertEquals(Presence.Present, item.presence)
    }

    @Test
    fun packagesAnotherKeySignedAreNeverRemoved() {
        val (phone, watch) = fullInstall()
        val own = SignerRecord("aa".repeat(32), "1a2b3c4d")
        val phoneBridge = outputPkg("bridge-phone")
        val watchBridge = outputPkg("bridge-watch")
        phone.signers[phoneBridge] = setOf("bb".repeat(32))
        watch.signers[watchBridge] = setOf("deadbeef")
        watch.signers[outputPkg("alarm-fork")] = setOf("1a2b3c4d")
        val (probe, report) = runner(phone, watch, ownSigner = own).probeAndRun()
        assertEquals(Presence.Foreign, probe.items.first { it.pkg == phoneBridge }.presence)
        assertEquals(Presence.Foreign, probe.items.first { it.pkg == watchBridge }.presence)
        assertTrue("uninstall:$phoneBridge" !in phone.calls)
        assertTrue("uninstall:$watchBridge" !in watch.calls)
        // Ours (matching signer) and unreadable ones (legacy setups) are still removed.
        assertTrue("uninstall:${outputPkg("alarm-fork")}" in watch.calls)
        assertTrue("uninstall:${outputPkg("shm-watch")}" in watch.calls)
        for (pkg in listOf(phoneBridge, watchBridge)) {
            val outcome = report.outcomes[probe.items.first { it.pkg == pkg }.key]
            assertTrue(outcome == null || outcome == StepOutcome.Skipped(SkipReason.NotOurs))
        }
    }

    @Test
    fun theSignerIsCheckedAgainRightBeforeRemoving() {
        val (phone, watch) = fullInstall()
        val own = SignerRecord("aa".repeat(32), "1a2b3c4d")
        val watchBridge = outputPkg("bridge-watch")
        val r = runner(phone, watch, ownSigner = own)
        val probe = runBlocking { r.probe(includeWatch = true) }
        assertEquals(Presence.Present, probe.items.first { it.pkg == watchBridge }.presence)
        // Replaced by a copy another key signed between the review and the run.
        watch.signers[watchBridge] = setOf("deadbeef")
        val report = runBlocking { r.run(probe.items, true) { _, _ -> } }
        assertEquals(StepOutcome.Skipped(SkipReason.NotOurs), report.outcomes.getValue(probe.items.first { it.pkg == watchBridge }.key))
        assertTrue("uninstall:$watchBridge" !in watch.calls)
    }

    @Test
    fun aSignerTheJournalRecordedCountsAsOursAfterAKeyChange() {
        val (phone, watch) = fullInstall()
        val watchBridge = outputPkg("bridge-watch")
        watch.signers[watchBridge] = setOf("01dc0e0f") // an earlier signing key
        val recorded = journal { installed(Device.Watch, watchBridge, SignerRecord("cc".repeat(32), watch.signers.getValue(watchBridge).single())) }
        runner(phone, watch, journal = recorded, ownSigner = SignerRecord("aa".repeat(32), "1a2b3c4d")).probeAndRun()
        assertTrue("uninstall:$watchBridge" in watch.calls)
    }
}
