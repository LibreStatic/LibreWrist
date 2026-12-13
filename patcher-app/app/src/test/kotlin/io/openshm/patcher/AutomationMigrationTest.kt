package io.openshm.patcher

import io.openshm.patcher.data.Automation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Preferences written by versions before the explicit-choice tracking (every key written on every change,
 * unattended on by default) load into the new model without a choice being invented.
 */
class AutomationMigrationTest {
    @After fun tearDown() {
        Automation.load(MemoryPrefs())
    }

    /** What an old version wrote after any change: every key, with unattended as given. */
    private fun oldPrefs(unattended: Boolean, freeRun: Boolean = false, uninstall: Boolean = false) = MemoryPrefs(
        mapOf(
            "guidePet" to true, "unattended" to unattended, "freeRun" to freeRun, "uninstallMismatch" to uninstall,
            "freeRunWarningHidden" to false, "appsNoticeSeen" to true, "advanceSeconds" to 9,
        ),
    )

    @Test
    fun aFreshInstallStartsWithUnattendedOffAndNoQuestion() {
        val p = MemoryPrefs()
        Automation.load(p)
        val s = Automation.state.value
        assertFalse(s.unattended)
        assertFalse(s.unattendedQuestionPending)
        assertEquals(2, p.getInt("schema", 0))
        assertTrue(Automation.explicitKeys().isEmpty())
    }

    @Test
    fun noStoredUnattendedKeyMeansTheOldDefaultWasInheritedAndBecomesOffSilently() {
        // An old version that never wrote anything but China mode (it was the only absent/present key).
        val p = MemoryPrefs(mapOf("chinaMode" to true))
        Automation.load(p)
        assertFalse(Automation.state.value.unattended)
        assertFalse(Automation.state.value.unattendedQuestionPending)
        assertEquals(true, Automation.state.value.chinaMode)
        assertEquals(setOf("chinaMode"), Automation.explicitKeys())
    }

    @Test
    fun aStoredOffIsAnExplicitChoiceAndIsKept() {
        val p = oldPrefs(unattended = false)
        Automation.load(p)
        assertFalse(Automation.state.value.unattended)
        assertFalse(Automation.state.value.unattendedQuestionPending)
        assertTrue("unattended" in Automation.explicitKeys())
        // The other values an old version stored load as they were.
        assertEquals(9, Automation.state.value.advanceSeconds)
        assertTrue(Automation.state.value.appsNoticeSeen)
    }

    @Test
    fun aStoredGuideOnIsTheOldDefaultNotAChoiceSoTipsStayOn() {
        // What a .noguide install wrote while its switch was hidden: guidePet=true by the write-all.
        Automation.load(oldPrefs(unattended = false))
        assertTrue(Automation.state.value.guidePet)
        assertFalse("guidePet" in Automation.explicitKeys())
    }

    @Test
    fun aStoredGuideOffIsAChoiceAndIsKept() {
        val p = MemoryPrefs(oldPrefs(unattended = false).values + ("guidePet" to false))
        Automation.load(p)
        assertFalse(Automation.state.value.guidePet)
        assertTrue("guidePet" in Automation.explicitKeys())
    }

    @Test
    fun aStoredOnIsAmbiguousActsAsOffAndIsAskedOnce() {
        val p = oldPrefs(unattended = true, freeRun = true, uninstall = true)
        Automation.load(p)
        val s = Automation.state.value
        assertTrue(s.unattendedQuestionPending)
        assertFalse(s.unattended)
        // Stored values differing from defaults that never changed were chosen and are kept.
        assertTrue(s.freeRun)
        assertTrue(s.uninstallMismatch)
        assertFalse(s.freeRunActive)
        assertFalse(s.uninstallActive)
        assertEquals(setOf("freeRun", "uninstallMismatch"), Automation.explicitKeys())

        // Asked once: loading again (next launch) still asks, until answered.
        Automation.load(p)
        assertTrue(Automation.state.value.unattendedQuestionPending)

        Automation.answerUnattendedQuestion(keepOn = true)
        assertTrue(Automation.state.value.unattended)
        assertFalse(Automation.state.value.unattendedQuestionPending)
        assertTrue("unattended" in Automation.explicitKeys())

        Automation.load(p)
        assertTrue(Automation.state.value.unattended)
        assertFalse(Automation.state.value.unattendedQuestionPending)
    }

    @Test
    fun answeringAskMeFirstStoresOffAsAChoice() {
        val p = oldPrefs(unattended = true)
        Automation.load(p)
        Automation.answerUnattendedQuestion(keepOn = false)
        assertFalse(Automation.state.value.unattended)
        assertEquals(false, p.values["unattended"])
        assertFalse(p.contains("unattendedQuestion"))
        Automation.load(p)
        assertFalse(Automation.state.value.unattended)
        assertFalse(Automation.state.value.unattendedQuestionPending)
    }

    @Test
    fun aChangeWritesOnlyTheKeysItChangedAndMarksThemExplicit() {
        val p = MemoryPrefs()
        Automation.load(p)
        p.writes.clear()
        Automation.acknowledgeAppsNotice()
        assertTrue("appsNoticeSeen" in p.writes)
        assertFalse("unattended" in p.writes)
        assertFalse(p.contains("unattended"))
        assertEquals(setOf("appsNoticeSeen"), Automation.explicitKeys())
        Automation.setGuidePet(false)
        assertEquals(setOf("appsNoticeSeen", "guidePet"), Automation.explicitKeys())
        // Setting a value it already has writes nothing.
        p.writes.clear()
        Automation.setGuidePet(false)
        assertTrue(p.writes.isEmpty())
    }
}
