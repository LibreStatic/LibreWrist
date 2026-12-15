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
        // The app that replaces it is not there: nothing says LibreWrist turned the stock app off.
        watch.kinds.remove(outputPkg("shm-watch"))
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
        // Ours (matching signer) is removed; an unreadable vendor-named one is only offered.
        assertTrue("uninstall:${outputPkg("alarm-fork")}" in watch.calls)
        assertTrue(probe.items.first { it.pkg == outputPkg("shm-watch") && it.device == Device.Watch }.unverified)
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

    @Test
    fun anOldInstallGetsItsStockAppBackByDefault() {
        // An install made before the journal: the stock app is off and its replacement is installed.
        val (phone, watch) = fullInstall()
        val probe = runBlocking { runner(phone, watch).probe(includeWatch = true) }
        val item = probe.item(RevertAction.Enable)!!
        assertTrue(item.assumedOurs)
        assertFalse(item.askFirst)
        val review = RevertUiState().reduce(RevertEvent.Probed(probe, null))
        assertTrue(review.rows.first { it.item.key == item.key }.included)
        runBlocking { runner(phone, watch).run(review.reduce(RevertEvent.Start).rows.map { it.item }, true) { _, _ -> } }
        assertTrue("enable:$STOCK_HM" in watch.calls)
    }

    private fun stockState() = kotlinx.coroutines.flow.MutableStateFlow(
        io.openshm.patcher.ui.screens.disable.DisableStockUiState(
            choices = io.openshm.patcher.data.AppCatalogue.current.stockAppsToDisable.filter { it.device == Device.Watch }
                .map { io.openshm.patcher.ui.screens.disable.StockAppChoice(it, selected = true) },
        ),
    )

    @Test
    fun anOldInstallVisitingDisableStockDoesNotRecordTheStockAppAsTheUsersChoice() {
        val (phone, watch) = fullInstall()
        val j = MemorySetupJournal()
        // The replacement was not installed fresh by this journal: an earlier LibreWrist may have turned it off.
        runBlocking { io.openshm.patcher.ui.screens.disable.probeStockApps(watch, stockState(), j) { false } }
        assertFalse(j.read().stockOffBefore(Device.Watch, STOCK_HM))
        runner(phone, watch, journal = j.read()).probeAndRun()
        assertTrue("enable:$STOCK_HM" in watch.calls)
    }

    @Test
    fun aStockAppFoundOffRightAfterAFreshInstallIsTheUsersChoice() {
        val (phone, watch) = fullInstall()
        val j = MemorySetupJournal()
        j.freshInstall(Device.Watch, outputPkg("shm-watch"))
        val knows: (io.openshm.patcher.data.StockApp) -> Boolean = { app ->
            j.read().freshlyInstalled(Device.Watch, io.openshm.patcher.data.AppCatalogue.current.output(app.replacedBy!!).packageName(PREFIX))
        }
        runBlocking { io.openshm.patcher.ui.screens.disable.probeStockApps(watch, stockState(), j, knows) }
        assertTrue(j.read().stockOffBefore(Device.Watch, STOCK_HM))
        val (probe, _) = runner(phone, watch, journal = j.read()).probeAndRun()
        assertNull(probe.item(RevertAction.Enable))
        assertTrue("enable:$STOCK_HM" !in watch.calls)
    }

    @Test
    fun aStockAppTheUserTurnedOffAfterAJournaledInstallIsOnlyOffered() {
        // This version installed the replacement fresh and left the stock app on; the user turned it off later.
        val (phone, watch) = fullInstall()
        val j = journal { freshInstall(Device.Watch, outputPkg("shm-watch")) }
        val probe = runBlocking { runner(phone, watch, journal = j).probe(includeWatch = true) }
        val item = probe.item(RevertAction.Enable)!!
        assertFalse(item.assumedOurs)
        assertTrue(item.askFirst)
    }

    @Test
    fun aVendorNamedPackageWithAnUnreadableSignerIsOnlyOfferedAndNeverRemovedByDefault() {
        val (phone, watch) = fullInstall()
        val own = SignerRecord("aa".repeat(32), "1a2b3c4d")
        val shmWatch = outputPkg("shm-watch")
        val bridge = outputPkg("bridge-watch")
        // No signer readable for any package (FakeWatch.signers is empty).
        val r = runner(phone, watch, ownSigner = own)
        val probe = runBlocking { r.probe(includeWatch = true) }
        val vendor = probe.items.first { it.pkg == shmWatch && it.device == Device.Watch }
        assertTrue(vendor.unverified)
        assertTrue(vendor.askFirst)
        // Our prefixed package keeps today's behaviour.
        assertFalse(probe.items.first { it.pkg == bridge }.unverified)
        val review = RevertUiState().reduce(RevertEvent.Probed(probe, null))
        assertFalse(review.rows.first { it.item.key == vendor.key }.included)
        runBlocking { r.run(review.reduce(RevertEvent.Start).rows.map { it.item }, true) { _, _ -> } }
        assertTrue("uninstall:$shmWatch" !in watch.calls)
        assertTrue("uninstall:$bridge" in watch.calls)
    }

    @Test
    fun aVendorNamedPackageThatCannotBeVerifiedAtRunTimeIsSkipped() {
        val (phone, watch) = fullInstall()
        val shmWatch = outputPkg("shm-watch")
        val item = RevertItem(Device.Watch, "Health Monitor", shmWatch, RevertAction.Uninstall, Presence.Present, "shm-watch")
        val report = runBlocking { runner(phone, watch, ownSigner = SignerRecord("aa".repeat(32), "1a2b3c4d")).run(listOf(item), true) { _, _ -> } }
        assertEquals(StepOutcome.Skipped(SkipReason.NotVerified), report.outcomes.getValue(item.key))
        assertTrue("uninstall:$shmWatch" !in watch.calls)
        // The user included it explicitly: removed.
        val included = runBlocking { runner(phone, watch).run(listOf(item.copy(askFirst = true, unverified = true)), true) { _, _ -> } }
        assertEquals(StepOutcome.Done, included.outcomes.getValue(item.key))
    }
}
