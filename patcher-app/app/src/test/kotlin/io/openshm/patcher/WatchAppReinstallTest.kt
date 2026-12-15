package io.openshm.patcher

import io.openshm.patcher.R
import io.openshm.patcher.ui.components.CheckStatus
import io.openshm.patcher.ui.screens.install.SignerMatch
import io.openshm.patcher.ui.screens.selftest.SelfTestFix
import io.openshm.patcher.ui.screens.selftest.SelfTestRow
import io.openshm.patcher.ui.screens.selftest.SelfTestSection
import io.openshm.patcher.ui.screens.selftest.SelfTestText
import io.openshm.patcher.ui.screens.selftest.SelfTestUiState
import io.openshm.patcher.ui.screens.selftest.WEAR_ROW_ID
import io.openshm.patcher.ui.screens.selftest.applyReinstallFallback
import io.openshm.patcher.ui.screens.selftest.GrantsResult
import io.openshm.patcher.ui.screens.selftest.ReinstallProblem
import io.openshm.patcher.ui.screens.selftest.ReinstallResult
import io.openshm.patcher.ui.screens.selftest.WatchAppReinstall
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchAppReinstallTest {
    private val calls = mutableListOf<String>()
    private val pauses = mutableListOf<Long>()
    private var buildIntact = true
    private var userApp = true
    private var signer = SignerMatch.Ours
    private var uninstalled = true
    private var installResults = ArrayDeque(listOf(true))
    private var phoneSeesAfter = 1
    private var phoneChecks = 0
    private var installThrows = false
    private var grants = GrantsResult.Applied

    private fun reinstall() = WatchAppReinstall(
        buildFileIntact = { calls += "build"; buildIntact },
        isUserApp = { calls += "user"; userApp },
        signer = { calls += "signer"; signer },
        uninstallKeepData = { calls += "uninstall"; uninstalled },
        rememberGrants = { calls += "remember" },
        reapplyGrants = { calls += "grants"; grants },
        install = {
            calls += "install"
            if (installThrows) throw IOException("closed")
            installResults.removeFirstOrNull() ?: false
        },
        phoneSeesWatch = { calls += "phone"; ++phoneChecks >= phoneSeesAfter },
        pause = { pauses += it },
    )

    private fun run() = runBlocking { reinstall().run() }

    @Test
    fun `a clean run uninstalls, installs and waits until the phone sees the app`() {
        phoneSeesAfter = 3
        assertEquals(ReinstallResult.Seen, run())
        assertEquals(listOf("build", "user", "signer", "remember", "uninstall", "install", "grants", "phone", "phone", "phone"), calls)
        assertEquals(listOf(5_000L, 5_000L, 5_000L), pauses)
    }

    @Test
    fun `a foreign or unknown signer stops before the uninstall`() {
        for (match in listOf(SignerMatch.Foreign, SignerMatch.Unknown)) {
            calls.clear()
            signer = match
            assertEquals(ReinstallResult.Stopped(ReinstallProblem.Signer), run())
            assertTrue("uninstall" !in calls && "install" !in calls)
        }
    }

    @Test
    fun `a missing or changed build file stops before the uninstall`() {
        buildIntact = false
        assertEquals(ReinstallResult.Stopped(ReinstallProblem.BuildFile), run())
        assertEquals(listOf("build"), calls)
    }

    @Test
    fun `a package that is not a user app stops before the uninstall`() {
        userApp = false
        assertEquals(ReinstallResult.Stopped(ReinstallProblem.NotUserApp), run())
        assertEquals(listOf("build", "user"), calls)
    }

    @Test
    fun `a failed uninstall stops without installing`() {
        uninstalled = false
        assertEquals(ReinstallResult.Stopped(ReinstallProblem.Uninstall), run())
        assertEquals(listOf("build", "user", "signer", "remember", "uninstall"), calls)
    }

    @Test
    fun `an install that fails once is retried`() {
        installResults = ArrayDeque(listOf(false, true))
        assertEquals(ReinstallResult.Seen, run())
        assertEquals(2, calls.count { it == "install" })
    }

    @Test
    fun `an install that fails twice ends with an error and no further steps`() {
        installResults = ArrayDeque(listOf(false, false, true))
        assertEquals(ReinstallResult.Stopped(ReinstallProblem.Install), run())
        assertEquals(listOf("build", "user", "signer", "remember", "uninstall", "install", "install"), calls)
        assertTrue(pauses.isEmpty())
    }

    @Test
    fun `an install that throws counts as a failed attempt`() {
        installThrows = true
        assertEquals(ReinstallResult.Stopped(ReinstallProblem.Install), run())
        assertEquals(2, calls.count { it == "install" })
    }

    @Test
    fun `a phone that never sees the app still finishes after the wait`() {
        phoneSeesAfter = Int.MAX_VALUE
        assertEquals(ReinstallResult.NotSeenYet, run())
        assertEquals(12, phoneChecks)
        assertEquals(60_000L, pauses.sum())
    }

    @Test
    fun `access that needs the review or fails to apply stops before polling the phone`() {
        for ((result, problem) in listOf(GrantsResult.NeedsReview to ReinstallProblem.GrantsReview, GrantsResult.Failed to ReinstallProblem.GrantsFailed)) {
            calls.clear()
            installResults = ArrayDeque(listOf(true))
            grants = result
            assertEquals(ReinstallResult.Stopped(problem), run())
            assertEquals("grants", calls.last())
            assertTrue("phone" !in calls && pauses.isEmpty())
        }
    }

    @Test
    fun `a failed install never re-applies access`() {
        installResults = ArrayDeque(listOf(false, false))
        run()
        assertTrue("grants" !in calls)
    }

    private fun wearState(status: CheckStatus, fix: SelfTestFix?) = SelfTestUiState(
        sections = listOf(SelfTestSection(R.string.selftest_section_attention, listOf(
            SelfTestRow(WEAR_ROW_ID, SelfTestText(R.string.selftest_wear_title), status, SelfTestText(R.string.selftest_detail_wear_not_received), fix),
        ))),
    )

    private fun SelfTestUiState.wearRow() = sections.flatMap { it.rows }.first { it.id == WEAR_ROW_ID }

    @Test
    fun `after a reinstall that did not help the failed row points to the troubleshooting`() {
        val row = applyReinstallFallback(wearState(CheckStatus.Failed, SelfTestFix.ReinstallWatchApp), tried = true).wearRow()
        assertEquals(SelfTestFix.WearableTroubleshoot, row.fix)
        assertEquals(R.string.selftest_detail_wear_reinstall_not_enough, row.detail?.res)
    }

    @Test
    fun `the fallback leaves the row alone when no reinstall ran or the row is not a failed reinstall fix`() {
        val failed = wearState(CheckStatus.Failed, SelfTestFix.ReinstallWatchApp)
        assertEquals(failed, applyReinstallFallback(failed, tried = false))
        val passed = wearState(CheckStatus.Passed, null)
        assertEquals(passed, applyReinstallFallback(passed, tried = true))
        val other = wearState(CheckStatus.Failed, SelfTestFix.InstallWatch)
        assertEquals(other, applyReinstallFallback(other, tried = true))
    }
}
