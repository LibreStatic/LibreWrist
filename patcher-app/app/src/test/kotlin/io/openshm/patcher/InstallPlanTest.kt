package io.openshm.patcher

import io.openshm.patcher.adb.GrantState
import io.openshm.patcher.build.buildFacts
import io.openshm.patcher.data.Device
import io.openshm.patcher.data.Grant
import io.openshm.patcher.data.GrantKind
import io.openshm.patcher.data.InstallConsent
import io.openshm.patcher.data.LoadedCatalogue
import io.openshm.patcher.data.MemoryAppliedGrants
import io.openshm.patcher.data.MemoryConsent
import io.openshm.patcher.data.MemorySetupJournal
import io.openshm.patcher.data.PrefsAppliedGrants
import io.openshm.patcher.data.PrefsConsent
import io.openshm.patcher.data.PrefsSetupJournal
import io.openshm.patcher.data.SignerRecord
import io.openshm.patcher.engine.Catalogue
import io.openshm.patcher.ui.nav.Route
import io.openshm.patcher.ui.nav.reviewSkippedRoutes
import io.openshm.patcher.ui.components.CheckStatus
import io.openshm.patcher.ui.screens.install.ConsentRecord
import io.openshm.patcher.ui.screens.install.GrantPlanStatus
import io.openshm.patcher.ui.screens.install.GrantRow
import io.openshm.patcher.ui.screens.install.InstallItem
import io.openshm.patcher.ui.screens.install.InstallUiState
import io.openshm.patcher.ui.screens.install.PlanFacts
import io.openshm.patcher.ui.screens.install.SignerMatch
import io.openshm.patcher.ui.screens.install.allowGrantAgain
import io.openshm.patcher.ui.screens.install.buildPlan
import io.openshm.patcher.ui.screens.install.certificateShortHash
import io.openshm.patcher.ui.screens.install.consentHash
import io.openshm.patcher.ui.screens.install.consentItems
import io.openshm.patcher.ui.screens.install.grantKey
import io.openshm.patcher.ui.screens.install.newSinceConsent
import io.openshm.patcher.ui.screens.install.parseSignatureHashes
import io.openshm.patcher.ui.screens.install.reconcileGrants
import io.openshm.patcher.ui.screens.install.seedGrants
import io.openshm.patcher.ui.screens.install.signerMatch
import io.openshm.patcher.ui.screens.install.splitBySigner
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import io.openshm.patcher.engine.Grant as EngineGrant

/** The install plan, its consent hash, the applied-grant records and the setup journal. */
class InstallPlanTest {
    private val catalogue = TestCatalogue.load()
    private val prefix = "io.openshm.u123456"

    @After fun tearDown() = InstallConsent.reset(null)

    private fun watchOutputs() = listOf(catalogue.output("bridge-watch"), catalogue.output("alarm-fork"))

    /** The repository catalogue with the bridge's usage-stats grant tagged for the optional alarm app. */
    private fun withForApp(): LoadedCatalogue {
        val loaded = TestCatalogue.load()
        // Catalogues from serial 65 carry the tag already; older ones get it here.
        if (loaded.grants.getValue("bridge-watch").any { it.engine?.forApp == "alarm" && it.name == "GET_USAGE_STATS" }) return loaded
        val text = TestCatalogue.bytes.decodeToString()
        val tagged = text.replace("\"op\": \"GET_USAGE_STATS\",", "\"op\": \"GET_USAGE_STATS\", \"forApp\": \"alarm\",")
        assertNotEquals(text, tagged)
        return LoadedCatalogue(Catalogue.parse(tagged), TestCatalogue.locales)
    }

    // ---- consent items and hash ----

    @Test
    fun consentItemsCoverAppsGrantsStockAppsAndDeveloperModeButNoVersions() {
        val outs = listOf(catalogue.output("shm-watch"), catalogue.output("bridge-watch"))
        val items = consentItems(catalogue, outs, prefix, emptySet())
        assertTrue("app:Watch:bridge-watch:$prefix.shmbridge.watch" in items)
        assertTrue(items.any { it.startsWith("grant:bridge-watch:permission|name=android.permission.BLUETOOTH_CONNECT") })
        assertTrue("disable:Watch:com.samsung.android.shealthmonitor" in items)
        assertTrue("devmode" in items)
        assertEquals(catalogue.grantsFor("bridge-watch", emptySet()).size, items.count { it.startsWith("grant:bridge-watch:") })
        assertTrue(items.none { it.contains("version", ignoreCase = true) })
    }

    @Test
    fun theHashIgnoresOrderAndChangesWithAnyItem() {
        val a = setOf("app:Phone:x:p", "grant:x:permission|name=A")
        assertEquals(consentHash(a), consentHash(a.reversed()))
        assertNotEquals(consentHash(a), consentHash(a + "grant:x:permission|name=B"))
        assertEquals(64, consentHash(a).length)
    }

    @Test
    fun aGrantKeyIsStableWhateverTheFieldOrder() {
        val one = Grant(GrantKind.AppOp, "OP", engine = EngineGrant("appop", linkedMapOf("op" to "OP", "mode" to "allow"), false, null))
        val two = Grant(GrantKind.AppOp, "OP", engine = EngineGrant("appop", linkedMapOf("mode" to "allow", "op" to "OP"), false, "note"))
        assertEquals(grantKey(one), grantKey(two))
        assertEquals("appop|mode=allow|op=OP", grantKey(one))
    }

    @Test
    fun theSamePlanAndPartOfItAreCoveredButAnExtraGrantIsNot() {
        val items = consentItems(catalogue, watchOutputs(), prefix, emptySet())
        val record = ConsentRecord(consentHash(items), items, 1L)
        assertTrue(record.covers(items))
        // A rebuild of one app only: part of the confirmed plan.
        assertTrue(record.covers(consentItems(catalogue, listOf(catalogue.output("alarm-fork")), prefix, emptySet())))
        // An update whose catalogue adds a permission: needs a review.
        val extra = items + "grant:alarm-fork:permission|name=android.permission.CAMERA"
        assertFalse(record.covers(extra))
        assertEquals(setOf("grant:alarm-fork:permission|name=android.permission.CAMERA"), record.newIn(extra))
        // Another prefix is another set of apps.
        assertFalse(record.covers(consentItems(catalogue, watchOutputs(), "io.openshm.u999999", emptySet())))
    }

    @Test
    fun aDamagedRecordCoversNothing() {
        val items = setOf("app:Phone:x:p")
        val damaged = ConsentRecord("0".repeat(64), items, 1L)
        assertFalse(damaged.intact)
        assertFalse(damaged.covers(items))
        assertEquals(items, damaged.newIn(items))
        assertEquals(items, newSinceConsent(null, items))
    }

    @Test
    fun theReviewStepIsPassedOverOnlyWhileTheConsentCoversThePlan() {
        assertEquals(setOf(Route.Review), reviewSkippedRoutes(true))
        assertTrue(reviewSkippedRoutes(false).isEmpty())
    }

    @Test
    fun aConfirmationIsStoredAndClearedThroughTheStore() {
        val store = MemoryConsent()
        InstallConsent.reset(store)
        val items = setOf("app:Phone:x:p", "grant:x:permission|name=A")
        assertFalse(InstallConsent.covers(items))
        InstallConsent.confirm(items, 42L)
        assertTrue(InstallConsent.covers(items))
        assertEquals(consentHash(items), store.read()?.hash)
        assertFalse(InstallConsent.covers(items + "devmode"))
        InstallConsent.clear()
        assertNull(store.read())
        assertFalse(InstallConsent.covers(items))
    }

    @Test
    fun aStoredConsentSurvivesARestart() {
        val prefs = MemoryPrefs()
        val items = setOf("app:Watch:a:p", "devmode")
        InstallConsent.reset(PrefsConsent(prefs))
        InstallConsent.confirm(items, 7L)
        InstallConsent.reset(PrefsConsent(prefs))
        assertTrue(InstallConsent.covers(items))
        assertEquals(7L, InstallConsent.record.value?.atMillis)
    }

    // ---- grantsFor ----

    @Test
    fun aGrantForAnOptionalAppIsDroppedWhileThatAppIsSkippedAndWhenWhatItNeedsIsSkipped() {
        val tagged = withForApp()
        val all = tagged.grantsFor("bridge-watch", emptySet())
        assertTrue(all.any { it.name == "GET_USAGE_STATS" })
        assertTrue(tagged.grantsFor("bridge-watch", setOf("alarm")).none { it.name == "GET_USAGE_STATS" })
        // The alarm app requires the bridge app: skipping the bridge skips the alarm app too.
        assertTrue(tagged.grantsFor("bridge-watch", setOf("bridge")).none { it.name == "GET_USAGE_STATS" })
        assertEquals(all.count { it.engine?.forApp == null }, tagged.grantsFor("bridge-watch", setOf("alarm")).size)
        // Revert keeps the full map.
        assertEquals(all.size, tagged.grants.getValue("bridge-watch").size)
        // The consent no longer asks for it.
        assertTrue(consentItems(tagged, watchOutputs(), prefix, setOf("alarm")).none { it.contains("GET_USAGE_STATS") })
    }

    @Test
    fun aPermissionOnlyASwitchedOffPatchDeclaresIsNotAskedFor() {
        val off = setOf("shm-health-connect-bp-sync")
        fun names(disabled: Set<String>) = catalogue.grantsFor("shm-phone", emptySet(), disabled).map { it.name }
        assertEquals(listOf("BLUETOOTH_CONNECT", "BLUETOOTH_SCAN", "WRITE_BLOOD_PRESSURE"), names(emptySet()))
        assertEquals(listOf("BLUETOOTH_CONNECT", "BLUETOOTH_SCAN"), names(off))
        // Another output and the revert's full map are not affected.
        assertEquals(catalogue.grantsFor("bridge-watch", emptySet()), catalogue.grantsFor("bridge-watch", emptySet(), off))
        assertTrue(catalogue.grants.getValue("shm-phone").any { it.name == "WRITE_BLOOD_PRESSURE" })
        val outs = listOf(catalogue.output("shm-phone"))
        assertTrue(consentItems(catalogue, outs, prefix, emptySet(), off).none { "BLOOD_PRESSURE" in it })
        assertFalse("BLOOD_PRESSURE" in buildFacts(catalogue, listOf("shm-phone"), disabledPatches = off).getValue("grants.shm-phone"))
    }

    // ---- plan statuses ----

    private class Facts(val installed: Boolean?, val granted: (Grant) -> Boolean?) : PlanFacts {
        override fun installed(device: Device, packageName: String) = installed
        override fun installedVersion(device: Device, packageName: String) = if (installed == true) "1.0" else null
        override fun newVersion(outputId: String) = "1.1"
        override fun granted(device: Device, packageName: String, grant: Grant) = granted(grant)
    }

    @Test
    fun aFreshInstallPlansEveryGrantAsNewEvenWithOldRecords() {
        val outs = listOf(catalogue.output("alarm-fork"))
        val recorded = catalogue.grantsFor("alarm-fork", emptySet()).map(::grantKey).toSet()
        val plan = buildPlan(catalogue, outs, prefix, emptySet(), Facts(false) { true }) { recorded }
        assertTrue(plan.apps.single().grants.all { it.status == GrantPlanStatus.New })
        assertEquals("1.1", plan.apps.single().newVersion)
        assertNull(plan.apps.single().installedVersion)
        assertEquals(plan.consentItems, consentItems(catalogue, outs, prefix, emptySet()))
    }

    @Test
    fun anUpdateTellsGrantedRevokedAndNewGrantsApart() {
        val outs = listOf(catalogue.output("alarm-fork"))
        val grants = catalogue.grantsFor("alarm-fork", emptySet())
        val (first, second, third) = grants
        val plan = buildPlan(catalogue, outs, prefix, emptySet(), Facts(true) { g ->
            when (g) { first -> true; second -> false; else -> false }
        }) { setOf(grantKey(second)) }
        val status = plan.apps.single().grants.associate { it.grant to it.status }
        assertEquals(GrantPlanStatus.AlreadyGranted, status[first])
        assertEquals(GrantPlanStatus.TurnedOffByUser, status[second])
        assertEquals(GrantPlanStatus.New, status[third])
        assertEquals("1.0", plan.apps.single().installedVersion)
    }

    @Test
    fun anUnreadableDeviceTrustsTheRecords() {
        val outs = listOf(catalogue.output("alarm-fork"))
        val grants = catalogue.grantsFor("alarm-fork", emptySet())
        val plan = buildPlan(catalogue, outs, prefix, emptySet(), Facts(null) { null }) { setOf(grantKey(grants[0])) }
        val status = plan.apps.single().grants.map { it.status }
        assertEquals(GrantPlanStatus.AlreadyGranted, status[0])
        assertTrue(status.drop(1).all { it == GrantPlanStatus.New })
    }

    @Test
    fun theHiddenApiExemptionIsFlaggedAsAffectingTheWholeDevice() {
        val outs = catalogue.outputs
        val plan = buildPlan(catalogue, outs, prefix, emptySet(), object : PlanFacts {}) { emptySet() }
        assertEquals(
            outs.flatMap { catalogue.grantsFor(it.id, emptySet()) }.count { it.kind == GrantKind.GlobalSetting },
            plan.systemWide.size,
        )
    }

    // ---- applied grants: revoked by the user, allowed again ----

    private val a = Grant(GrantKind.Permission, "A", engine = EngineGrant("permission", mapOf("name" to "p.A"), false, null))
    private val b = Grant(GrantKind.AppOp, "B", optional = true, engine = EngineGrant("appop", mapOf("op" to "B"), true, null))

    @Test
    fun aRecordedGrantThatReadsMissingIsMarkedTurnedOffByTheUser() {
        val store = MemoryAppliedGrants()
        val first = reconcileGrants("o", listOf(GrantRow(a, CheckStatus.Passed), GrantRow(b, CheckStatus.Pending)), store)
        assertEquals(setOf(grantKey(a)), store.applied("o"))
        assertFalse(first[1].revoked)
        // The user turned A off in the system settings.
        val after = reconcileGrants("o", listOf(GrantRow(a, CheckStatus.Pending), GrantRow(b, CheckStatus.Pending)), store)
        assertTrue(after[0].revoked)
        assertEquals(CheckStatus.Warning, after[0].status)
        assertFalse(after[1].revoked)
        assertEquals(CheckStatus.Pending, after[1].status)
    }

    @Test
    fun theWatchReadBackSkipsGrantedOnesAndKeepsRevokedOnesOff() {
        val rows = listOf(GrantRow(a, CheckStatus.Pending), GrantRow(b, CheckStatus.Pending))
        val seeded = seedGrants(rows, listOf(GrantState.Granted, GrantState.Missing), setOf(grantKey(b)))
        assertEquals(CheckStatus.Passed, seeded[0].status)
        assertTrue(seeded[1].revoked)
        // Never applied before: a missing grant is simply applied.
        val fresh = seedGrants(rows, listOf(GrantState.Missing, null), emptySet())
        assertEquals(listOf(CheckStatus.Pending, CheckStatus.Pending), fresh.map { it.status })
        assertTrue(fresh.none { it.revoked })
    }

    @Test
    fun allowAgainForgetsTheRecordAndPutsTheRowBackToPending() {
        val store = MemoryAppliedGrants().apply { record("o", setOf(grantKey(a), grantKey(b))) }
        val state = MutableStateFlow(
            InstallUiState(listOf(InstallItem("o", "O", "p.o", CheckStatus.Passed, listOf(GrantRow(a, CheckStatus.Warning, revoked = true), GrantRow(b, CheckStatus.Passed))))),
        )
        assertEquals(0, allowGrantAgain(state, "o", "A", store))
        assertEquals(setOf(grantKey(b)), store.applied("o"))
        val row = state.value.items[0].grants[0]
        assertEquals(CheckStatus.Pending, row.status)
        assertFalse(row.revoked)
        assertEquals(-1, allowGrantAgain(state, "o", "B", store))
        assertEquals(-1, allowGrantAgain(state, "missing", "A", store))
    }

    @Test
    fun appliedGrantsSurviveARestartAndCanBeForgotten() {
        val prefs = MemoryPrefs()
        PrefsAppliedGrants(prefs).record("o", setOf("k1", "k2"))
        val reopened = PrefsAppliedGrants(prefs)
        assertEquals(setOf("k1", "k2"), reopened.applied("o"))
        reopened.forget("o", setOf("k1"))
        assertEquals(setOf("k2"), PrefsAppliedGrants(prefs).applied("o"))
        reopened.forget("o")
        assertTrue(PrefsAppliedGrants(prefs).applied("o").isEmpty())
        assertFalse("o" in prefs.values)
    }

    // ---- signers ----

    @Test
    fun signerMatchTellsOursForeignAndUnreadableApart() {
        assertEquals(SignerMatch.Ours, signerMatch(setOf("ABCD"), setOf("abcd")))
        assertEquals(SignerMatch.Foreign, signerMatch(setOf("1234"), setOf("abcd")))
        assertEquals(SignerMatch.Unknown, signerMatch(null, setOf("abcd")))
        assertEquals(SignerMatch.Unknown, signerMatch(emptySet(), setOf("abcd")))
        assertEquals(SignerMatch.Unknown, signerMatch(setOf("abcd"), emptySet()))
        val matches = mapOf("a" to SignerMatch.Ours, "b" to SignerMatch.Foreign, "c" to SignerMatch.Unknown)
        val scan = splitBySigner(listOf("a", "b", "c")) { matches.getValue(it) }
        assertEquals(listOf("a"), scan.ours)
        assertEquals(listOf("b", "c"), scan.foreign)
    }

    @Test
    fun theDumpsysSignatureLineIsReadForTheRightPackageOnly() {
        val dump = """
            Packages:
              Package [io.openshm.u1.shmbridge.watch] (4f2a1b):
                userId=10123
                signatures=PackageSignatures{9c1d2e version:3, signatures:[1a2b3c4d], past signatures:[]}
              Package [com.example.other] (77aa00):
                userId=10200
                signatures=PackageSignatures{11 version:2, signatures:[deadbeef, 0f0f], past signatures:[]}
              Package [io.openshm.u1.nosig] (1):
                userId=10300
        """.trimIndent()
        assertEquals(setOf("1a2b3c4d"), parseSignatureHashes(dump, "io.openshm.u1.shmbridge.watch"))
        assertEquals(setOf("deadbeef", "0f0f"), parseSignatureHashes(dump, "com.example.other"))
        assertNull(parseSignatureHashes(dump, "io.openshm.u1.nosig"))
        assertNull(parseSignatureHashes(dump, "io.openshm.missing"))
    }

    @Test
    fun aPackageWithoutItsOwnSignatureLineDoesNotBorrowTheNextOne() {
        val dump = """
              Package [a.b] (1):
                userId=1
              Package [c.d] (2):
                signatures=PackageSignatures{1 version:2, signatures:[abcdef], past signatures:[]}
        """.trimIndent()
        assertNull(parseSignatureHashes(dump, "a.b"))
        assertEquals(setOf("abcdef"), parseSignatureHashes(dump, "c.d"))
    }

    @Test
    fun theShortHashIsTheHexOfTheCertificateHashCode() {
        val der = byteArrayOf(1, 2, 3, 4)
        assertEquals(Integer.toHexString(java.util.Arrays.hashCode(der)), certificateShortHash(der))
    }

    // ---- setup journal ----

    @Test
    fun theJournalOnlyCreditsUsWithStockAppsThatWereOnBefore() {
        val j = MemorySetupJournal()
        j.stockAlreadyOff(Device.Watch, "stock.a")
        j.stockDisabled(Device.Watch, "stock.a")
        j.stockDisabled(Device.Phone, "stock.b")
        j.stockAlreadyOff(Device.Phone, "stock.b")
        val s = j.read()
        assertFalse(s.stockDisabledByUs(Device.Watch, "stock.a"))
        assertTrue(s.stockOffBefore(Device.Watch, "stock.a"))
        assertTrue(s.stockDisabledByUs(Device.Phone, "stock.b"))
        assertFalse(s.stockOffBefore(Device.Phone, "stock.b"))
        j.stockEnabled(Device.Phone, "stock.b")
        assertFalse(j.read().stockDisabledByUs(Device.Phone, "stock.b"))
    }

    @Test
    fun theJournalKeepsTheFirstValueOfAChangedSetting() {
        val j = MemorySetupJournal()
        j.settingChanged(Device.Watch, "doze_always_on", "0")
        j.settingChanged(Device.Watch, "doze_always_on", "1")
        j.settingChanged(Device.Watch, "other", null)
        assertEquals("0", j.read().previousSetting(Device.Watch, "doze_always_on"))
        assertEquals("", j.read().previousSetting(Device.Watch, "other"))
        assertNull(j.read().previousSetting(Device.Phone, "doze_always_on"))
    }

    @Test
    fun theJournalSurvivesARestartAndIsClearedByARevert() {
        val prefs = MemoryPrefs()
        val j = PrefsSetupJournal(prefs)
        j.stockDisabled(Device.Watch, "stock.a")
        j.settingChanged(Device.Watch, "doze_always_on", "1")
        j.installed(Device.Phone, "p.x", SignerRecord("aa".repeat(32), "1a2b"))
        val reopened = PrefsSetupJournal(prefs).read()
        assertEquals(j.read(), reopened)
        assertEquals("1a2b", reopened.signer(Device.Phone, "p.x")?.short)
        j.removed(Device.Phone, "p.x")
        assertNull(PrefsSetupJournal(prefs).read().signer(Device.Phone, "p.x"))
        j.clear()
        assertEquals(io.openshm.patcher.data.SetupJournalState(), PrefsSetupJournal(prefs).read())
    }
}
