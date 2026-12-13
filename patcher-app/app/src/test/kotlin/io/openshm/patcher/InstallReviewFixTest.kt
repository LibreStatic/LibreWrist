package io.openshm.patcher

import io.openshm.patcher.build.BuiltBuild
import io.openshm.patcher.build.BuiltRecord
import io.openshm.patcher.build.buildFacts
import io.openshm.patcher.data.Device
import io.openshm.patcher.data.Grant
import io.openshm.patcher.data.GrantKind
import io.openshm.patcher.data.InstallConsent
import io.openshm.patcher.data.MemoryConsent
import io.openshm.patcher.data.PrefsAppliedGrants
import io.openshm.patcher.data.PrefsConsent
import io.openshm.patcher.data.PrefsSetupJournal
import io.openshm.patcher.data.SetupJournalState
import io.openshm.patcher.data.SignerRecord
import io.openshm.patcher.data.mergeConsent
import io.openshm.patcher.ui.components.CheckStatus
import io.openshm.patcher.ui.screens.home.ownAppOutputs
import io.openshm.patcher.ui.screens.home.staleOwnApps
import io.openshm.patcher.ui.screens.home.updateOfferFor
import io.openshm.patcher.ui.screens.install.ConsentRecord
import io.openshm.patcher.ui.screens.install.InstallItem
import io.openshm.patcher.ui.screens.install.InstallUiState
import io.openshm.patcher.ui.screens.install.PlanFacts
import io.openshm.patcher.ui.screens.install.SignerMatch
import io.openshm.patcher.ui.screens.install.buildPlan
import io.openshm.patcher.ui.screens.install.consentHash
import io.openshm.patcher.ui.screens.install.consentItems
import io.openshm.patcher.ui.screens.install.foreignNoticeVisible
import io.openshm.patcher.ui.screens.install.grantKey
import io.openshm.patcher.ui.screens.install.mayRemove
import io.openshm.patcher.ui.screens.install.reviewMarks
import io.openshm.patcher.ui.screens.install.splitBySigner
import io.openshm.patcher.ui.screens.install.undoNotes
import io.openshm.patcher.ui.screens.selftest.watchGrantFix
import io.openshm.patcher.ui.screens.welcome.grantTitle
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The review findings fixed on the install, consent and journal side. */
class InstallReviewFixTest {
    private val catalogue = TestCatalogue.load()
    private val prefix = "io.openshm.u123456"

    @After fun tearDown() = InstallConsent.reset(null)

    private fun items(vararg ids: String) = consentItems(catalogue, ids.map { catalogue.output(it) }, prefix, emptySet())

    // ---- ARCH-5: a partial confirmation merges into the stored one ----

    @Test
    fun confirmingOneAppKeepsTheConfirmationOfTheOthers() {
        InstallConsent.reset(MemoryConsent())
        val full = items("shm-watch", "bridge-watch", "alarm-fork")
        InstallConsent.confirm(full)
        // A rebuild of the bridge whose catalogue gained a grant: reviewed and confirmed on its own.
        val partial = items("bridge-watch") + "grant:bridge-watch:permission|name=android.permission.CAMERA"
        assertFalse(InstallConsent.covers(partial))
        InstallConsent.confirm(partial)
        // The next full run needs no review: the other apps stay confirmed, the bridge has its new grant.
        assertTrue(InstallConsent.covers(full + partial))
        assertTrue(InstallConsent.record.value!!.intact)
    }

    @Test
    fun aMergeReplacesWhatTheStoredConfirmationSaidAboutTheReviewedApps() {
        val old = setOf("app:Watch:a:p.a", "grant:a:old", "app:Watch:b:p.b", "grant:b:x", "devmode")
        val merged = mergeConsent(ConsentRecord(consentHash(old), old, 1L), setOf("app:Watch:a:p.a", "grant:a:new"))
        assertEquals(setOf("app:Watch:a:p.a", "grant:a:new", "app:Watch:b:p.b", "grant:b:x", "devmode"), merged)
        // A damaged record is not merged.
        assertEquals(setOf("grant:a:new"), mergeConsent(ConsentRecord("0", old, 1L), setOf("grant:a:new")))
        assertEquals(setOf("grant:a:new"), mergeConsent(null, setOf("grant:a:new")))
    }

    // ---- ARCH-13: format versions ----

    @Test
    fun theStoresWriteTheirFormatAndAFirstFormatBlobStillLoads() {
        val consentPrefs = MemoryPrefs(mapOf("hash" to consentHash(setOf("devmode")), "items" to setOf("devmode"), "at" to 5L))
        assertEquals(setOf("devmode"), PrefsConsent(consentPrefs).read()?.items)
        PrefsConsent(consentPrefs).write(ConsentRecord(consentHash(setOf("x")), setOf("x"), 6L))
        assertEquals(1, consentPrefs.values["format"])

        val grantPrefs = MemoryPrefs(mapOf("bridge-watch" to setOf("k1")))
        assertEquals(setOf("k1"), PrefsAppliedGrants(grantPrefs).applied("bridge-watch"))
        PrefsAppliedGrants(grantPrefs).record("bridge-watch", setOf("k2"))
        assertEquals(1, grantPrefs.values["format"])
        assertTrue(PrefsAppliedGrants(grantPrefs).applied("format").isEmpty())

        val journalPrefs = MemoryPrefs(mapOf("stockDisabledByUs" to setOf("Watch:s")))
        val journal = PrefsSetupJournal(journalPrefs)
        assertTrue(journal.read().stockDisabledByUs(Device.Watch, "s"))
        journal.installed(Device.Phone, "p", SignerRecord("a", "b"))
        assertEquals(1, journalPrefs.values["format"])
    }

    @Test
    fun aNewerFormatIsReadConservativelyAndNeverOverwritten() {
        val consentPrefs = MemoryPrefs(mapOf("format" to 2, "hash" to consentHash(setOf("devmode")), "items" to setOf("devmode")))
        assertNull(PrefsConsent(consentPrefs).read()) // covers nothing: the review is shown again

        val grantPrefs = MemoryPrefs(mapOf("format" to 2, "bridge-watch" to setOf("k1")))
        val grants = PrefsAppliedGrants(grantPrefs)
        assertEquals(setOf("k1"), grants.applied("bridge-watch")) // still keeps turned-off grants off
        grants.record("bridge-watch", setOf("k2"))
        grants.forget("bridge-watch")
        assertEquals(setOf("k1"), grantPrefs.values["bridge-watch"])

        val journalPrefs = MemoryPrefs(mapOf("format" to 2, "stockDisabledByUs" to setOf("Watch:s")))
        val journal = PrefsSetupJournal(journalPrefs)
        assertEquals(SetupJournalState(), journal.read()) // the revert asks, as without a journal
        journal.stockDisabled(Device.Watch, "t")
        assertEquals(setOf("Watch:s"), journalPrefs.values["stockDisabledByUs"])
        assertEquals(2, journalPrefs.values["format"])
    }

    // ---- ARCH-6 / SEC-05: one removal rule ----

    @Test
    fun oneRuleDecidesWhatMayBeRemoved() {
        assertTrue(mayRemove(SignerMatch.Ours, unverifiedAllowed = false))
        assertFalse(mayRemove(SignerMatch.Foreign, unverifiedAllowed = true))
        assertFalse(mayRemove(SignerMatch.Unknown, unverifiedAllowed = false))
        assertTrue(mayRemove(SignerMatch.Unknown, unverifiedAllowed = true))
        // Leftovers never allow an unverified signer.
        val scan = splitBySigner(listOf("a", "b")) { if (it == "a") SignerMatch.Ours else SignerMatch.Unknown }
        assertEquals(listOf("a"), scan.ours)
        assertEquals(listOf("b"), scan.foreign)
    }

    // ---- ARCH-3: the self-test's watch fix ----

    private val a = Grant(GrantKind.Permission, "A", engine = io.openshm.patcher.engine.Grant("permission", mapOf("name" to "p.A"), false, null))
    private val b = Grant(GrantKind.AppOp, "B", engine = io.openshm.patcher.engine.Grant("appop", mapOf("op" to "B"), false, null))

    @Test
    fun theWatchFixAppliesOnlyConfirmedGrantsThatWereNeverApplied() {
        val confirmed = setOf("grant:o:${grantKey(a)}", "grant:o:${grantKey(b)}")
        val covers: (Set<String>) -> Boolean = { confirmed.containsAll(it) }
        // B was applied before and reads missing now: turned off since, left alone.
        val fix = watchGrantFix("o", listOf(a, b), covers, applied = setOf(grantKey(b)))
        assertFalse(fix.needsReview)
        assertEquals(listOf(a), fix.apply)
    }

    @Test
    fun aGrantTheConfirmationDoesNotCoverSendsTheFixToTheReview() {
        val covers: (Set<String>) -> Boolean = { setOf("grant:o:${grantKey(a)}").containsAll(it) }
        val fix = watchGrantFix("o", listOf(a, b), covers, applied = emptySet())
        assertTrue(fix.needsReview)
        assertTrue(fix.apply.isEmpty())
    }

    // ---- UX-01 / UX-04: review marks and undo notes ----

    @Test
    fun withoutAnEarlierConfirmationNothingIsMarkedNew() {
        val new = setOf("app:Watch:a:p", "grant:a:k")
        assertTrue(reviewMarks(null, new).isEmpty())
        assertTrue(reviewMarks(ConsentRecord("0", emptySet(), 1L), new).isEmpty())
        val intact = ConsentRecord(consentHash(setOf("x")), setOf("x"), 1L)
        assertEquals(new, reviewMarks(intact, new))
    }

    @Test
    fun theUndoNotesOnlyMentionWhatThePlanChanges() {
        val phoneOnly = buildPlan(catalogue, listOf(catalogue.output("bridge-phone")), prefix, emptySet(), object : PlanFacts {}) { emptySet() }
        assertEquals(listOf(R.string.review_undo_apps), undoNotes(phoneOnly))
        assertFalse(phoneOnly.devMode)
        val watch = buildPlan(catalogue, listOf(catalogue.output("shm-watch")), prefix, emptySet(), object : PlanFacts {}) { emptySet() }
        assertEquals(listOf(R.string.review_undo_apps, R.string.review_undo_stock, R.string.review_undo_exemption), undoNotes(watch))
    }

    // ---- UX-13: the note about similar apps ----

    @Test
    fun theForeignLeftoverNoteShowsOncePerSetOfPackages() {
        val base = InstallUiState(listOf(InstallItem("o", "O", "p", CheckStatus.Passed)), leftoversForeign = listOf("x.y"))
        assertTrue(foreignNoticeVisible(base))
        assertFalse(foreignNoticeVisible(base.copy(leftoversForeignSeen = setOf("x.y"))))
        assertTrue(foreignNoticeVisible(base.copy(leftoversForeignSeen = setOf("x.y"), leftoversForeign = listOf("x.y", "z.w"))))
        // Removable copies of ours get the warning card instead.
        assertFalse(foreignNoticeVisible(base.copy(leftoversFound = listOf("a.b"))))
    }

    // ---- UX-17: out-of-date own apps ----

    private fun built(fingerprints: Map<String, String>, facts: Boolean = true) = BuiltBuild(
        "k", prefix, catalogue.serial, 0,
        fingerprints.map { (id, fp) -> BuiltRecord(id, "/x/$id.apk", 1, "00", fp) },
        if (facts) buildFacts(catalogue, catalogue.outputs.map { it.id }) else emptyMap(),
    )

    @Test
    fun ownAppsWhoseBuildIsOlderAreOfferedForARebuild() {
        val own = ownAppOutputs(catalogue, catalogue.outputs.map { it.id }, chinaMode = false)
        assertTrue("bridge-watch" in own && "bridge-phone" in own)
        assertFalse("shm-watch" in own)
        val b = built(mapOf("bridge-watch" to "old", "bridge-phone" to "same"))
        assertEquals(listOf("bridge-watch"), staleOwnApps(b, own, mapOf("bridge-watch" to "new", "bridge-phone" to "same", "alarm-fork" to "x")))
        val offer = updateOfferFor(catalogue, b, catalogue.outputs.map { it.id }, staleOwn = listOf("bridge-watch"))
        assertNotNull(offer)
        assertEquals(listOf("bridge-watch"), offer!!.ownApps)
        // A build record from before the facts existed still gets the offer.
        assertEquals(listOf("bridge-watch"), updateOfferFor(catalogue, built(mapOf("bridge-watch" to "old"), facts = false), listOf("bridge-watch"), staleOwn = listOf("bridge-watch"))?.ownApps)
        assertNull(updateOfferFor(catalogue, b, catalogue.outputs.map { it.id }))
    }

    // ---- UX-18: titles ----

    @Test
    fun theHealthPermissionsHaveTheirOwnTitles() {
        fun title(name: String) = grantTitle(Grant(GrantKind.Permission, name))
        assertEquals(R.string.grant_title_body_sensors, title("BODY_SENSORS"))
        assertEquals(R.string.grant_title_heart_rate, title("READ_HEART_RATE"))
        assertEquals(R.string.grant_title_bluetooth, title("BLUETOOTH_SCAN"))
        assertEquals(R.string.grant_title_usage_access, grantTitle(Grant(GrantKind.AppOp, "GET_USAGE_STATS")))
        val generic = catalogue.grants.values.flatten().filter { grantTitle(it) == R.string.grant_permission || grantTitle(it) == R.string.grant_appop }
        assertTrue(generic.map { it.name }.toString(), generic.isEmpty())
    }

    @Test
    fun aRefusedConsentGateLeavesTheScreenIdleSoTheReviewCanOpen() {
        val state = kotlinx.coroutines.flow.MutableStateFlow(InstallUiState(running = true))
        assertFalse(io.openshm.patcher.ui.screens.install.consentGate(state) { false })
        assertFalse(state.value.running)
        assertFalse(state.value.consentCovered)
    }
}
