package io.openshm.patcher

import io.openshm.patcher.data.Device
import io.openshm.patcher.data.MemorySetupJournal
import io.openshm.patcher.data.SetupJournalState
import io.openshm.patcher.data.SignerRecord
import io.openshm.patcher.ui.screens.selftest.TRUST_HELPER_PACKAGE
import io.openshm.patcher.ui.screens.selftest.TrustHelper
import io.openshm.patcher.ui.screens.selftest.TrustRefreshProblem
import io.openshm.patcher.ui.screens.selftest.TrustRefreshResult
import io.openshm.patcher.ui.screens.selftest.WatchTrustRefresh
import io.openshm.patcher.ui.screens.selftest.WearTrustState
import io.openshm.patcher.ui.screens.selftest.clearButHelper
import io.openshm.patcher.ui.screens.selftest.watchSignatures
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test

class WatchTrustRefreshTest {
    private val calls = mutableListOf<String>()
    private var state = WearTrustState.Missing
    private var stateThrows = false
    private var helper = TrustHelper.Absent
    private var helperThrows = false

    /** What the watch has after a failed install: another installer's app, or an install that landed unseen. */
    private var afterFailedInstall = TrustHelper.Absent
    private var prepared = true
    private var installResults = ArrayDeque(listOf(true))
    private var uninstallResults = ArrayDeque<Boolean>()
    private var processedAfter = 1
    private var polls = 0
    private var pollThrows = false
    private var waited = 0L
    private var pause: suspend (Long) -> Unit = { waited += it }

    private fun refresh() = WatchTrustRefresh(
        readState = { calls += "state"; if (stateThrows) throw IOException("unreachable"); state },
        phoneProcessed = {
            calls += "poll"
            polls++
            if (pollThrows) throw IOException("closed")
            polls >= processedAfter
        },
        helperOnWatch = { calls += "helper"; if (helperThrows) throw IOException("unreachable"); helper },
        prepare = { calls += "prepare"; prepared },
        install = {
            calls += "install"
            (installResults.removeFirstOrNull() ?: false).also { helper = if (it) TrustHelper.Ours else afterFailedInstall }
        },
        // Suspends like the real one, so it only gets this far after a cancellation when it is protected from it.
        uninstall = {
            yield()
            calls += "uninstall"
            (uninstallResults.removeFirstOrNull() ?: true).also { if (it) helper = TrustHelper.Absent }
        },
        pause = { pause(it) },
    )

    private fun run() = runBlocking { refresh().run() }

    private fun count(call: String) = calls.count { it == call }

    @Test
    fun `installs, waits for the phone and removes the helper`() {
        processedAfter = 3
        assertEquals(TrustRefreshResult.Fixed, run())
        assertEquals(listOf("state", "helper", "prepare", "install", "poll", "poll", "poll", "helper", "uninstall"), calls)
        assertEquals(15_000L, waited)
    }

    @Test
    fun `an unreachable watch or an unreadable phone changes nothing`() {
        stateThrows = true
        assertEquals(TrustRefreshResult.Stopped(TrustRefreshProblem.Unreachable), run())
        assertEquals(listOf("state"), calls)
        calls.clear()
        stateThrows = false
        state = WearTrustState.PhoneUnavailable
        assertEquals(TrustRefreshResult.Stopped(TrustRefreshProblem.Unreachable), run())
        assertEquals(listOf("state"), calls)
    }

    @Test
    fun `removing a leftover helper installs nothing and does not need the phone`() {
        state = WearTrustState.PhoneUnavailable
        helper = TrustHelper.Ours
        assertEquals(TrustRefreshResult.Recheck, runBlocking { refresh().removeLeftover() })
        assertEquals(listOf("helper", "helper", "uninstall"), calls)
        calls.clear()
        helper = TrustHelper.Absent
        assertEquals(TrustRefreshResult.Recheck, runBlocking { refresh().removeLeftover() })
        assertEquals(listOf("helper"), calls)
    }

    @Test
    fun `an unreachable watch keeps the leftover helper for another try`() {
        helperThrows = true
        assertEquals(TrustRefreshResult.Stopped(TrustRefreshProblem.Unreachable), runBlocking { refresh().removeLeftover() })
        assertEquals(listOf("helper"), calls)
    }

    @Test
    fun `a helper that cannot be prepared changes nothing`() {
        prepared = false
        helper = TrustHelper.Ours
        assertEquals(TrustRefreshResult.Stopped(TrustRefreshProblem.Prepare), run())
        assertEquals(listOf("state", "helper", "prepare"), calls)
    }

    @Test
    fun `already processed only removes a leftover helper`() {
        state = WearTrustState.Processed
        helper = TrustHelper.Ours
        assertEquals(TrustRefreshResult.Fixed, run())
        assertEquals(listOf("state", "helper", "helper", "uninstall"), calls)
    }

    @Test
    fun `a leftover helper is removed before the install`() {
        helper = TrustHelper.Ours
        assertEquals(TrustRefreshResult.Fixed, run())
        assertEquals(listOf("state", "helper", "prepare", "helper", "uninstall", "install", "poll", "helper", "uninstall"), calls)
    }

    @Test
    fun `an app of another key under the helper's name is never touched`() {
        helper = TrustHelper.Foreign
        assertEquals(TrustRefreshResult.Stopped(TrustRefreshProblem.NotOurs), run())
        assertEquals(listOf("state", "helper"), calls)
        assertEquals(TrustRefreshResult.Recheck, runBlocking { refresh().removeLeftover() })
        state = WearTrustState.Processed
        assertEquals(TrustRefreshResult.Fixed, run())
        assertEquals(0, count("uninstall"))
    }

    @Test
    fun `a leftover helper that stays is not installed over`() {
        helper = TrustHelper.Ours
        uninstallResults = ArrayDeque(listOf(false, false))
        assertEquals(TrustRefreshResult.Recheck, run())
        assertEquals(0, count("install"))
    }

    @Test
    fun `a failing install is retried once and uninstalls what landed`() {
        installResults = ArrayDeque(listOf(false, false))
        assertEquals(TrustRefreshResult.Stopped(TrustRefreshProblem.Install), run())
        assertEquals(2, count("install"))
        assertEquals(0, count("uninstall"))
        assertEquals(0, count("poll"))
        // A lost connection hid an install that did land.
        installResults = ArrayDeque(listOf(false, false))
        afterFailedInstall = TrustHelper.Ours
        assertEquals(TrustRefreshResult.Stopped(TrustRefreshProblem.Install), run())
        assertEquals(1, count("uninstall"))
    }

    @Test
    fun `an app another installer put there during the repair is not removed`() {
        installResults = ArrayDeque(listOf(false, false))
        afterFailedInstall = TrustHelper.Foreign
        assertEquals(TrustRefreshResult.Recheck, run())
        assertEquals(0, count("uninstall"))
    }

    @Test
    fun `the helper's recorded signer vouches only for the helper and outlives a cleared journal`() {
        val journal = MemorySetupJournal()
        journal.installed(Device.Watch, "app", SignerRecord("a", "aa"))
        journal.installed(Device.Phone, "phone.app", SignerRecord("p", "pp"))
        journal.installed(Device.Watch, TRUST_HELPER_PACKAGE, SignerRecord("h", "hh"))
        assertEquals(setOf("aa"), journal.read().watchSignatures())
        assertEquals(setOf("aa"), journal.read().watchSignatures("app"))
        assertEquals(setOf("aa", "hh"), journal.read().watchSignatures(TRUST_HELPER_PACKAGE))
        journal.clearButHelper()
        assertEquals(setOf(SetupJournalState.key(Device.Watch, TRUST_HELPER_PACKAGE)), journal.read().signers.keys)
        journal.removed(Device.Watch, TRUST_HELPER_PACKAGE)
        journal.clearButHelper()
        assertEquals(SetupJournalState(), journal.read())
    }

    @Test
    fun `a failing install with a failing uninstall asks for a new check`() {
        installResults = ArrayDeque(listOf(false, false))
        afterFailedInstall = TrustHelper.Ours
        uninstallResults = ArrayDeque(listOf(false, false))
        assertEquals(TrustRefreshResult.Recheck, run())
        assertEquals(2, count("uninstall"))
    }

    @Test
    fun `the uninstall publishes again, which can finish a timed out wait`() {
        processedAfter = 14
        assertEquals(TrustRefreshResult.Fixed, run())
        assertEquals(12 + 2, count("poll"))
        // Right after the first wait: its polls, then the look at the helper's signer.
        assertEquals(List(12) { "poll" } + listOf("helper", "uninstall", "poll", "poll"), calls.drop(calls.indexOf("poll")))
    }

    @Test
    fun `never processed ends as not yet after both waits`() {
        processedAfter = Int.MAX_VALUE
        assertEquals(TrustRefreshResult.NotYet(helperLeft = false), run())
        assertEquals(12 + 6, count("poll"))
        assertEquals(90_000L, waited)
        assertEquals(1, count("uninstall"))
    }

    @Test
    fun `a failing uninstall is retried once and reported`() {
        uninstallResults = ArrayDeque(listOf(false, false))
        assertEquals(TrustRefreshResult.FixedButHelperLeft, run())
        assertEquals(2, count("uninstall"))
        calls.clear()
        helper = TrustHelper.Absent
        polls = 0
        processedAfter = Int.MAX_VALUE
        installResults = ArrayDeque(listOf(true))
        uninstallResults = ArrayDeque(listOf(false, false))
        assertEquals(TrustRefreshResult.NotYet(helperLeft = true), run())
    }

    @Test
    fun `an IOException while polling still uninstalls`() {
        pollThrows = true
        assertEquals(TrustRefreshResult.NotYet(helperLeft = false), run())
        assertEquals(1, count("uninstall"))
    }

    @Test
    fun `cancellation still uninstalls`() = runBlocking {
        val waiting = CompletableDeferred<Unit>()
        pause = { waiting.complete(Unit); awaitCancellation() }
        val job = launch { refresh().run() }
        waiting.await()
        yield()
        job.cancelAndJoin()
        assertEquals(listOf("state", "helper", "prepare", "install", "helper", "uninstall"), calls)
    }
}
