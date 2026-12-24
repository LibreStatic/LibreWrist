package io.openshm.patcher

import io.openshm.patcher.ui.screens.install.SignerMatch
import io.openshm.patcher.R
import io.openshm.patcher.adb.ShellResult
import io.openshm.patcher.build.BuiltBuild
import io.openshm.patcher.build.BuiltRecord
import io.openshm.patcher.data.AppCatalogue
import io.openshm.patcher.data.LoadedCatalogue
import io.openshm.patcher.data.SessionState
import io.openshm.patcher.data.WatchProfile
import io.openshm.patcher.device.PhoneGrants
import io.openshm.patcher.device.PhoneProbe
import io.openshm.patcher.ui.components.CheckStatus
import io.openshm.patcher.ui.screens.home.homeStatusOf
import io.openshm.patcher.ui.screens.selftest.BridgeStatus
import io.openshm.patcher.ui.screens.selftest.BridgeStatusSource
import io.openshm.patcher.ui.screens.selftest.FileHasher
import io.openshm.patcher.ui.screens.selftest.InstalledPackage
import io.openshm.patcher.ui.screens.selftest.ManualAnswersStore
import io.openshm.patcher.ui.screens.selftest.PackageInspector
import io.openshm.patcher.ui.screens.selftest.PhoneAdbMiss
import io.openshm.patcher.ui.screens.selftest.PhoneWearDump
import io.openshm.patcher.ui.screens.selftest.PhoneWearRead
import io.openshm.patcher.ui.screens.selftest.ReportHeader
import io.openshm.patcher.ui.screens.selftest.SelfTestFix
import io.openshm.patcher.ui.screens.selftest.SelfTestParsers
import io.openshm.patcher.ui.screens.selftest.SelfTestResult
import io.openshm.patcher.ui.screens.selftest.SelfTestRow
import io.openshm.patcher.ui.screens.selftest.SelfTestRunner
import io.openshm.patcher.ui.screens.selftest.SelfTestSection
import io.openshm.patcher.ui.screens.selftest.SelfTestText
import io.openshm.patcher.ui.screens.selftest.SelfTestUiState
import io.openshm.patcher.ui.screens.selftest.TRUST_HELPER_LABEL
import io.openshm.patcher.ui.screens.selftest.TRUST_HELPER_PACKAGE
import io.openshm.patcher.ui.screens.selftest.applyTrustRefreshFallback
import io.openshm.patcher.ui.screens.selftest.WatchShell
import io.openshm.patcher.ui.screens.selftest.answer
import io.openshm.patcher.ui.screens.selftest.applyReinstallFallback
import io.openshm.patcher.ui.screens.selftest.askAgain
import io.openshm.patcher.ui.screens.selftest.buildSelfTestReport
import io.openshm.patcher.ui.screens.selftest.engineLogSummary
import io.openshm.patcher.ui.screens.selftest.result
import io.openshm.patcher.adb.AdbException
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private const val PREFIX = "io.test"
private const val CERT = "aa11bb22cc33dd44ee55ff6600770088aa11bb22cc33dd44ee55ff6600770088"
private const val OTHER_CERT = "00ff00ff00ff00ff00ff00ff00ff00ff00ff00ff00ff00ff00ff00ff00ff00ff"
private val PHONE_OUTPUTS = listOf("shm-phone", "bridge-phone")
private val WATCH_OUTPUTS = listOf("shm-watch", "bridge-watch", "alarm-fork")
private const val STOCK = "com.samsung.android.shealthmonitor"

private class FakeManualAnswers : ManualAnswersStore {
    var stored: String? = null
    override fun fingerprint() = stored
    override fun save(fp: String) { stored = fp }
    override fun clear() { stored = null }
}

/** Every interface of the runner as a configurable fake; the defaults describe a fully healthy setup. */
private class World(val catalogue: LoadedCatalogue) {
    fun pkg(id: String) = catalogue.output(id).packageName(PREFIX)
    fun sha(id: String) = java.security.MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).joinToString("") { "%02x".format(it) }

    var cert: String? = CERT
    var build: BuiltBuild? = BuiltBuild(
        "k", PREFIX, catalogue.serial, 0L,
        (PHONE_OUTPUTS + WATCH_OUTPUTS).map { BuiltRecord(it, "/files/$it.apk", 1L, sha(it)) },
    )
    val installed = (PHONE_OUTPUTS).associate { pkg(it) to InstalledPackage("1.0", setOf(CERT), "/phone/$it.apk") }.toMutableMap<String, InstalledPackage?>()
    val phoneFileSha = PHONE_OUTPUTS.associate { "/phone/$it.apk" to sha(it) }.toMutableMap<String, String?>()
    var bridgeStatus: BridgeStatus = BridgeStatus.Reading(serviceRunning = true, linkUp = true, hello = true, proto = 2, auth = "ok")
    val queriedAuthorities = ArrayList<String>()
    var watchConnected = true
    val watchCommands = ArrayList<String>()
    var watchFailure: IOException? = null

    val listenerOn = mutableSetOf(pkg("bridge-phone"))
    val deniedPermissions = mutableSetOf<String>()
    val missingWatchPermissions = mutableSetOf<String>()
    var watchInstalled = (WATCH_OUTPUTS).associate { pkg(it) to "/data/app/~~x==/${pkg(it)}-1==/base.apk" }.toMutableMap()
    val watchFileSha = WATCH_OUTPUTS.associate { "/data/app/~~x==/${pkg(it)}-1==/base.apk" to sha(it) }.toMutableMap()
    var stockDisabled = true
    var stockInstalled = true

    val companionPackage = catalogue.platform.companionApp.packageName
    val healthPackage = catalogue.platform.healthPlatform.packageName
    init {
        installed[companionPackage] = InstalledPackage("5.0", setOf(CERT), null, versionCode = 50L, lastUpdateTime = 1000L)
    }
    var phoneBuild = "phone/build:1"
    var watchBuild: String? = "watch/build:1"
    var healthVersion: Long? = 100L
    var healthUpdated = "2025-01-02 03:04:05"
    val store = FakeManualAnswers()

    /** What this phone's Wear Data Layer dump is (null: no phone connection) and what the watch's is (null: the command fails). */
    var phoneWearDump: String? = wearDump()
    var phoneWearDumpFromChina = false
    /** Why there is no phone dump when [phoneWearDump] is null. */
    var phoneMiss = PhoneAdbMiss.Other
    var watchWearDump: String? = wearDump(watchIsLocal = true)
    var phoneDumpCalls = 0

    val leftoverWatch = mutableListOf<String>()
    val leftoverPhone = mutableListOf<String>()
    /** Leftovers another key signed; every other leftover is signed with ours. */
    val foreignLeftovers = mutableSetOf<String>()

    val inspector = object : PackageInspector {
        override fun inspect(pkg: String) = installed[pkg]
        override fun candidatePackages() = listenOf() + leftoverPhone
    }
    val hasher = object : FileHasher {
        override fun sha256(path: String) = phoneFileSha[path]
    }
    val bridge = object : BridgeStatusSource {
        override fun query(authority: String): BridgeStatus {
            queriedAuthorities += authority
            return bridgeStatus
        }
    }
    val probe = object : PhoneProbe {
        override fun permissionGranted(pkg: String, permission: String) = permission !in deniedPermissions
        override fun appOpAllowed(pkg: String, op: String): Boolean? = true
        override fun listenerEnabled(pkg: String, component: String) = pkg in listenerOn
    }
    val watch = object : WatchShell {
        override suspend fun connect() = watchConnected
        override suspend fun run(command: String): ShellResult {
            watchCommands += command
            watchFailure?.let { throw it }
            return answer(command)
        }
    }

    private fun ok(out: String) = ShellResult(0, out, "")
    private fun fail() = ShellResult(1, "", "not found")

    private fun answer(command: String): ShellResult {
        val words = command.split(' ')
        return when {
            command == "pm list packages" -> ok((watchInstalled.keys + leftoverWatch + STOCK).joinToString("\n") { "package:$it" })
            command == "pm list packages -d" -> ok(if (stockDisabled) "package:$STOCK\n" else "")
            words[0] == "pm" && words[1] == "path" ->
                if (words[2] == STOCK) { if (stockInstalled) ok("package:/system/app/Stock/Stock.apk\n") else fail() }
                else watchInstalled[words[2]]?.let { ok("package:$it\n") } ?: fail()
            words[0] == "sha256sum" -> watchFileSha[words[1]]?.let { ok("$it  ${words[1]}\n") } ?: fail()
            command == "getprop ro.build.fingerprint" -> watchBuild?.let { ok("$it\n") } ?: fail()
            words[0] == "dumpsys" && words[1] == "package" && words[2] in leftoverWatch -> ok(
                "  Package [${words[2]}] (1a2b):\n    signatures=PackageSignatures{9f0 version:2, signatures:[${if (words[2] in foreignLeftovers) "deadbeef" else OWN_WATCH_SIGNER}], past signatures:[]}\n",
            )
            words[0] == "dumpsys" && words[1] == "package" -> ok(
                (if (words[2] == healthPackage) healthVersion?.let { "    versionCode=$it minSdk=30\n    lastUpdateTime=$healthUpdated\n" }.orEmpty() else "") +
                catalogue.grants.values.flatten().filter { it.engine?.kind == "permission" }.joinToString("\n") {
                    val name = it.engine!!.fields.getValue("name")
                    "      $name: granted=${name !in missingWatchPermissions}, flags=[ ]"
                },
            )
            words[0] == "dumpsys" && words[1] == "activity" -> watchWearDump?.let { ok(it) } ?: fail()
            words[0] == "dumpsys" && words[1] == "deviceidle" -> ok(watchInstalled.keys.joinToString("\n") { "user,$it,10100" })
            words[0] == "appops" -> ok("${words[3]}: allow\n")
            command == "settings get secure enabled_notification_listeners" ->
                ok(watchInstalled.keys.joinToString(":") { "$it/$it.SamsungAlarmListener" })
            command.startsWith("settings get global ") ->
                ok(
                    catalogue.grants.values.flatten().firstOrNull { it.engine?.kind == "globalSetting" }
                        ?.engine?.fields?.get("value")?.plus("\n") ?: "null\n",
                )
            words[0] == "settings" -> ok("0\n")
            else -> fail()
        }
    }

    private fun listenOf() = listenerOn.toList()

    /** The grant keys earlier install runs recorded, per output. */
    val applied = mutableMapOf<String, Set<String>>()

    fun recordApplied(outputId: String, name: String) {
        val grant = catalogue.grantsFor(outputId, emptySet()).first { it.name == name }
        applied[outputId] = applied[outputId].orEmpty() + io.openshm.patcher.ui.screens.install.grantKey(grant)
    }

    fun runner(outputIds: List<String> = PHONE_OUTPUTS + WATCH_OUTPUTS) = SelfTestRunner(
        catalogue = catalogue,
        outputIds = outputIds,
        prefix = PREFIX,
        build = { build },
        signingCertSha256 = { cert },
        packages = inspector,
        hasher = hasher,
        phoneGrants = PhoneGrants(probe),
        bridge = bridge,
        watch = watch,
        io = Dispatchers.Unconfined,
        phoneBuild = { phoneBuild },
        manualAnswers = store,
        applied = { applied[it].orEmpty() },
        phoneLeftoverSigner = { if (it in foreignLeftovers) SignerMatch.Foreign else SignerMatch.Ours },
        watchOwnSignatures = { setOf(OWN_WATCH_SIGNER) },
        phoneWearDump = {
            phoneDumpCalls++
            phoneWearDump?.let { PhoneWearRead.Read(PhoneWearDump(it, phoneWearDumpFromChina)) } ?: PhoneWearRead.Missed(phoneMiss)
        },
    )
}

private const val OWN_WATCH_SIGNER = "c0ffee12"

private fun SelfTestUiState.rows() = sections.flatMap { it.rows }
private fun SelfTestUiState.row(id: String): SelfTestRow = rows().first { it.id == id }

class SelfTestRunnerTest {
    private lateinit var world: World

    @Before
    fun setUp() {
        world = World(TestCatalogue.load())
    }

    private fun run(): SelfTestUiState {
        val runner = world.runner()
        val state = MutableStateFlow(runner.initial())
        runBlocking { runner.run(state) }
        return state.value
    }

    private fun automated(state: SelfTestUiState) = state.rows().filter { !it.isHuman }

    private fun withWatchPlugin() {
        val plugin = world.catalogue.platform.companionApp.watchPlugins.first()
        world.installed[plugin] = InstalledPackage("1.0", setOf(CERT), null)
    }

    private fun settingsRow() = run().row("watch-settings-link")

    @Test
    fun `watch settings are not needed without a watch plugin on the phone`() {
        world.phoneWearDump = wearDump(processed = emptyList())
        val row = settingsRow()
        assertEquals(CheckStatus.Passed, row.status)
        assertEquals(R.string.selftest_detail_trust_not_needed, row.detail?.res)
    }

    @Test
    fun `watch settings pass when processed, with the phone dump read once per run`() {
        withWatchPlugin()
        val state = run()
        val row = state.row("watch-settings-link")
        assertEquals(CheckStatus.Passed, row.status)
        assertEquals(R.string.selftest_detail_trust_ok, row.detail?.res)
        val ids = state.rows().map { it.id }
        assertEquals(ids.indexOf("watch-data-layer") + 1, ids.indexOf("watch-settings-link"))
        assertEquals(1, world.phoneDumpCalls)
        // The next run reads the phone again.
        run()
        assertEquals(2, world.phoneDumpCalls)
    }

    @Test
    fun `missing watch settings data warns with the repair and never blocks`() {
        withWatchPlugin()
        world.phoneWearDump = wearDump(processed = emptyList())
        val state = run()
        val row = state.row("watch-settings-link")
        assertEquals(CheckStatus.Warning, row.status)
        assertEquals(R.string.selftest_detail_trust_missing, row.detail?.res)
        assertEquals(SelfTestFix.RefreshWatchTrust, row.fix)
        assertEquals(0, state.failedCount)

        val after = applyTrustRefreshFallback(state, tried = true).row("watch-settings-link")
        assertEquals(R.string.selftest_detail_trust_not_enough, after.detail?.res)
        assertEquals(SelfTestFix.RefreshWatchTrust, after.fix)
        assertEquals(CheckStatus.Warning, after.status)
        assertEquals(row, applyTrustRefreshFallback(state, tried = false).row("watch-settings-link"))
    }

    @Test
    fun `a passing row is left alone by the repair fallback`() {
        withWatchPlugin()
        val state = run()
        assertEquals(state, applyTrustRefreshFallback(state, tried = true))
    }

    @Test
    fun `missing watch settings data without the watch over ADB offers pairing`() {
        withWatchPlugin()
        world.watchConnected = false
        world.phoneWearDump = wearDump(processed = emptyList())
        val row = settingsRow()
        assertEquals(CheckStatus.Warning, row.status)
        assertEquals(SelfTestFix.WatchPair, row.fix)
    }

    @Test
    fun `watch settings without a phone dump reuse the phone step and details`() {
        withWatchPlugin()
        world.phoneWearDump = null
        for ((miss, detail) in listOf(
            PhoneAdbMiss.Other to R.string.selftest_detail_wear_phone_unavailable,
            PhoneAdbMiss.NotPaired to R.string.selftest_detail_wear_phone_not_paired,
            PhoneAdbMiss.WirelessDebuggingOff to R.string.selftest_detail_wear_phone_debugging_off,
        )) {
            world.phoneMiss = miss
            val row = settingsRow()
            assertEquals(CheckStatus.Warning, row.status)
            assertEquals(detail, row.detail?.res)
            assertEquals(SelfTestFix.PhoneAdb, row.fix)
        }
    }

    @Test
    fun `watch settings without a service, a watch or the section only warn without a fix`() {
        withWatchPlugin()
        fun expect(detail: Int) {
            val row = settingsRow()
            assertEquals(CheckStatus.Warning, row.status)
            assertEquals(detail, row.detail?.res)
            assertNull(row.fix)
        }
        world.phoneWearDump = "No services match: com.google.android.wearable.app.cn\n"
        expect(R.string.selftest_detail_wear_no_service)
        world.phoneWearDump = wearDump(watchInTable = false, watchCaps = emptyList())
        expect(R.string.selftest_detail_wear_watch_not_seen)
        world.phoneWearDumpFromChina = true
        expect(R.string.selftest_detail_wear_watch_not_seen_cn)
        world.phoneWearDumpFromChina = false
        world.phoneWearDump = wearDump(processed = null)
        expect(R.string.selftest_detail_trust_unknown)
    }

    @Test
    fun `a helper left on the watch is reported whatever the phone says, and can be removed`() {
        world.leftoverWatch += TRUST_HELPER_PACKAGE
        for (dump in listOf(wearDump(), wearDump(processed = emptyList()), null)) {
            world.phoneWearDump = dump
            val row = run().row("watch-leftovers")
            assertEquals(CheckStatus.Warning, row.status)
            assertEquals(R.string.selftest_detail_trust_helper_left, row.detail?.res)
            assertEquals(SelfTestFix.RemoveTrustHelper, row.fix)
        }
    }

    @Test
    fun `a left helper is reported without a bridge, and old bridges then are not`() {
        world.leftoverWatch += listOf("io.openshm.u98ff48.shmbridge.watch", TRUST_HELPER_PACKAGE)
        for (outputs in listOf(listOf("shm-phone", "shm-watch"), listOf("bridge-phone", "shm-watch"))) {
            val runner = world.runner(outputs)
            val state = MutableStateFlow(runner.initial())
            runBlocking { runner.run(state) }
            val row = state.value.row("watch-leftovers")
            assertEquals(R.string.selftest_detail_trust_helper_left, row.detail?.res)
            assertEquals(SelfTestFix.RemoveTrustHelper, row.fix)
        }
    }

    @Test
    fun `an app under the helper's name that another key signed is never offered for removal`() {
        world.leftoverWatch += TRUST_HELPER_PACKAGE
        world.foreignLeftovers += TRUST_HELPER_PACKAGE
        val row = run().row("watch-leftovers")
        assertEquals(CheckStatus.Warning, row.status)
        assertEquals(R.string.selftest_detail_leftovers_foreign, row.detail?.res)
        assertNull(row.fix)
    }

    @Test
    fun `a left helper does not hide a copy that another key signed`() {
        val foreign = "io.openshm.u98ff48.shmbridge.watch"
        world.leftoverWatch += listOf(foreign, TRUST_HELPER_PACKAGE)
        world.foreignLeftovers += foreign
        val row = run().row("watch-leftovers")
        assertEquals(CheckStatus.Warning, row.status)
        assertEquals(R.string.selftest_detail_leftovers_found_and_foreign, row.detail?.res)
        assertEquals(listOf(TRUST_HELPER_LABEL, foreign), row.detail?.args)
        assertEquals(SelfTestFix.RemoveTrustHelper, row.fix)
    }

    @Test
    fun `old copies come before a left helper, which the install step does not remove`() {
        world.leftoverWatch += listOf("io.openshm.u98ff48.shmbridge.watch", TRUST_HELPER_PACKAGE)
        val row = run().row("watch-leftovers")
        assertEquals(CheckStatus.Failed, row.status)
        assertEquals(listOf("io.openshm.u98ff48.shmbridge.watch"), row.detail?.args)
        assertEquals(SelfTestFix.InstallWatch, row.fix)
    }

    @Test
    fun `another watch on the phone does not answer for the one over ADB`() {
        withWatchPlugin()
        world.watchWearDump = wearDump(watchNodeId = "99999999", watchIsLocal = true)
        val row = settingsRow()
        assertEquals(CheckStatus.Warning, row.status)
        assertEquals(R.string.selftest_detail_wear_watch_not_seen, row.detail?.res)
        assertNull(row.fix)
        world.watchWearDump = null
        val unidentified = settingsRow()
        assertEquals(CheckStatus.Warning, unidentified.status)
        assertEquals(R.string.selftest_detail_error, unidentified.detail?.res)
        assertNull(unidentified.fix)
    }

    @Test
    fun `the Wear Data Layer row passes when the phone sees the watch capabilities`() {
        assertEquals("com.samsung.android.shealthmonitors", world.pkg("shm-phone"))
        assertEquals(world.pkg("shm-phone"), world.pkg("shm-watch"))
        val row = run().row("watch-data-layer")
        assertEquals(CheckStatus.Passed, row.status)
        assertEquals(R.string.selftest_detail_wear_ok, row.detail?.res)
        assertEquals(1, world.phoneDumpCalls)
        assertTrue(world.watchCommands.any { it.startsWith("dumpsys activity service") })
    }

    @Test
    fun `an unfinished transfer from another phone fails with the reinstall fix`() {
        world.phoneWearDump = wearDump(watchCaps = emptyList(), denylist = "{ddb4a2ee=[AppKey[com.google.android.gms,38918a453d07199354f8b19af05ec6562ced5788]]}")
        val row = run().row("watch-data-layer")
        assertEquals(CheckStatus.Failed, row.status)
        assertEquals(R.string.selftest_detail_wear_transfer_pending, row.detail?.res)
        assertEquals(SelfTestFix.ReinstallWatchApp, row.fix)
    }

    @Test
    fun `no phone connection only warns, and offers this phone's Wireless debugging step`() {
        world.phoneWearDump = null
        val row = run().row("watch-data-layer")
        assertEquals(CheckStatus.Warning, row.status)
        assertEquals(R.string.selftest_detail_wear_phone_unavailable, row.detail?.res)
        assertEquals(SelfTestFix.PhoneAdb, row.fix)
    }

    @Test
    fun `an unpaired phone says so and offers the pairing step`() {
        world.phoneWearDump = null
        world.phoneMiss = PhoneAdbMiss.NotPaired
        val row = run().row("watch-data-layer")
        assertEquals(CheckStatus.Warning, row.status)
        assertEquals(R.string.selftest_detail_wear_phone_not_paired, row.detail?.res)
        assertEquals(SelfTestFix.PhoneAdb, row.fix)
    }

    @Test
    fun `Wireless debugging off says so and offers the pairing step`() {
        world.phoneWearDump = null
        world.phoneMiss = PhoneAdbMiss.WirelessDebuggingOff
        val row = run().row("watch-data-layer")
        assertEquals(R.string.selftest_detail_wear_phone_debugging_off, row.detail?.res)
        assertEquals(SelfTestFix.PhoneAdb, row.fix)
    }

    @Test
    fun `a phone without a Wear service warns with its own message and no fix`() {
        world.phoneWearDump = "No services match: com.google.android.wearable.app.cn\n"
        val row = run().row("watch-data-layer")
        assertEquals(CheckStatus.Warning, row.status)
        assertEquals(R.string.selftest_detail_wear_no_service, row.detail?.res)
        assertNull(row.fix)
    }

    @Test
    fun `a watch that does not publish the capabilities and one that is not received are told apart`() {
        world.phoneWearDump = wearDump(watchCaps = emptyList())
        world.watchWearDump = wearDump(watchCaps = emptyList(), watchIsLocal = true)
        val silent = run().row("watch-data-layer")
        assertEquals(CheckStatus.Failed, silent.status)
        assertEquals(R.string.selftest_detail_wear_watch_silent, silent.detail?.res)
        assertNull(silent.fix)
        world.watchWearDump = wearDump(watchIsLocal = true)
        val notReceived = run().row("watch-data-layer")
        assertEquals(R.string.selftest_detail_wear_not_received, notReceived.detail?.res)
        assertEquals(SelfTestFix.ReinstallWatchApp, notReceived.fix)
    }

    @Test
    fun `a Wear OS China phone gets the China wording, never the Google Play services reset`() {
        world.phoneWearDumpFromChina = true
        world.phoneWearDump = wearDump(watchCaps = emptyList())
        val notReceived = run()
        val row = notReceived.row("watch-data-layer")
        assertEquals(CheckStatus.Failed, row.status)
        assertEquals(R.string.selftest_detail_wear_not_received_cn, row.detail?.res)
        assertEquals(SelfTestFix.ReinstallWatchApp, row.fix)
        // After a reinstall that did not help: no second reinstall and no escalation to the Google Play services reset.
        val after = applyReinstallFallback(notReceived, tried = true).row("watch-data-layer")
        assertEquals(R.string.selftest_detail_wear_reinstall_not_enough_cn, after.detail?.res)
        assertEquals(null, after.fix)

        world.phoneWearDump = wearDump(watchCaps = emptyList(), denylist = "{ddb4a2ee=[AppKey[com.google.android.gms,38918a453d07199354f8b19af05ec6562ced5788]]}")
        assertEquals(R.string.selftest_detail_wear_not_received_cn, run().row("watch-data-layer").detail?.res)

        world.phoneWearDump = wearDump(watchInTable = false, watchCaps = emptyList())
        val unseen = run().row("watch-data-layer")
        assertEquals(R.string.selftest_detail_wear_watch_not_seen_cn, unseen.detail?.res)
        assertNull(unseen.fix)
    }

    @Test
    fun `a Google Play services phone still escalates after a reinstall that did not help`() {
        world.phoneWearDump = wearDump(watchCaps = emptyList())
        val after = applyReinstallFallback(run(), tried = true).row("watch-data-layer")
        assertEquals(R.string.selftest_detail_wear_reinstall_not_enough, after.detail?.res)
        assertEquals(SelfTestFix.WearableTroubleshoot, after.fix)
    }

    @Test
    fun `the watch dump is optional`() {
        world.phoneWearDump = wearDump(watchCaps = emptyList())
        world.watchWearDump = null
        assertEquals(R.string.selftest_detail_wear_not_received, run().row("watch-data-layer").detail?.res)
        world.watchConnected = false
        assertEquals(R.string.selftest_detail_wear_not_received, run().row("watch-data-layer").detail?.res)
    }

    @Test
    fun `the Wear Data Layer row is absent without a phone and a watch output of the same package`() {
        val runner = world.runner(listOf("shm-phone", "bridge-phone", "bridge-watch", "alarm-fork"))
        assertTrue(runner.initial().rows().none { it.id == "watch-data-layer" })
        val runnerWatchOnly = world.runner(listOf("shm-watch"))
        assertTrue(runnerWatchOnly.initial().rows().none { it.id == "watch-data-layer" })
    }

    @Test
    fun `leftover bridge rows pass when no copy of an earlier prefix is installed`() {
        val state = run()
        assertEquals(CheckStatus.Passed, state.row("watch-leftovers").status)
        assertEquals(CheckStatus.Passed, state.row("phone-leftovers").status)
    }

    @Test
    fun `leftover bridge rows fail and list the packages of an earlier prefix`() {
        world.leftoverWatch += "io.openshm.u98ff48.shmbridge.watch"
        world.leftoverPhone += "ar.facu.shmbridge.phone"
        val state = run()
        val watchRow = state.row("watch-leftovers")
        val phoneRow = state.row("phone-leftovers")
        assertEquals(CheckStatus.Failed, watchRow.status)
        assertEquals(listOf("io.openshm.u98ff48.shmbridge.watch"), watchRow.detail?.args)
        assertEquals(SelfTestFix.InstallWatch, watchRow.fix)
        assertEquals(CheckStatus.Failed, phoneRow.status)
        assertEquals(listOf("ar.facu.shmbridge.phone"), phoneRow.detail?.args)
        assertEquals(SelfTestFix.InstallPhone, phoneRow.fix)
    }

    @Test
    fun `leftovers another key signed only warn, with no fix that would loop back to the install step`() {
        world.leftoverWatch += "io.openshm.u98ff48.shmbridge.watch"
        world.leftoverPhone += "ar.facu.shmbridge.phone"
        world.foreignLeftovers += listOf("io.openshm.u98ff48.shmbridge.watch", "ar.facu.shmbridge.phone")
        val state = run()
        for (id in listOf("watch-leftovers", "phone-leftovers")) {
            val row = state.row(id)
            assertEquals(CheckStatus.Warning, row.status)
            assertNull(row.fix)
            assertEquals(R.string.selftest_detail_leftovers_foreign, row.detail?.res)
        }
    }

    @Test
    fun `mixed leftovers fail with the install fix and name both groups`() {
        world.leftoverWatch += listOf("io.openshm.u98ff48.shmbridge.watch", "io.openshm.u98ff48.shmbridge.alarm")
        world.foreignLeftovers += "io.openshm.u98ff48.shmbridge.alarm"
        val row = run().row("watch-leftovers")
        assertEquals(CheckStatus.Failed, row.status)
        assertEquals(SelfTestFix.InstallWatch, row.fix)
        assertEquals(R.string.selftest_detail_leftovers_found_and_foreign, row.detail?.res)
        assertEquals(listOf("io.openshm.u98ff48.shmbridge.watch", "io.openshm.u98ff48.shmbridge.alarm"), row.detail?.args)
    }

    @Test
    fun `initial state lists every row waiting, questions included`() {
        val state = world.runner().initial()
        assertTrue(state.rows().all { it.status == CheckStatus.Pending })
        assertTrue(state.running)
        assertEquals(4, state.rows().count { it.isHuman })
        assertEquals("phone-pkg-shm-phone", state.rows().first().id)
        assertEquals(
            listOf("phone-pkg-shm-phone", "phone-pkg-bridge-phone"),
            state.rows().filter { it.id.startsWith("phone-pkg-") }.map { it.id },
        )
    }

    @Test
    fun `a setup without the bridge has no bridge rows, grants or link check`() {
        AppCatalogue.install(world.catalogue)
        // skipping the bridge also skips the alarm app that needs it
        val ids = SessionState(watchProfile = WatchProfile.WearOs5, skippedApps = setOf("bridge")).activeOutputIds
        assertEquals(listOf("shm-phone", "shm-watch", "shealth-phone"), ids)
        val runner = world.runner(ids)
        val initial = runner.initial().rows().map { it.id }
        assertTrue(initial.toString(), initial.none { "bridge" in it || "alarm" in it })
        val state = MutableStateFlow(runner.initial())
        runBlocking { runner.run(state) }
        assertTrue(world.queriedAuthorities.isEmpty())
        assertTrue(state.value.rows().none { "bridge" in it.id })
    }

    @Test
    fun `a healthy setup passes every automated row and leaves the questions open`() {
        val state = run()
        val failing = automated(state).filter { it.status != CheckStatus.Passed }
        assertTrue("not passed: ${failing.map { it.id to it.status }}", failing.isEmpty())
        assertFalse(state.running)
        assertFalse(state.finished)
        assertNull(state.result(1L))
        assertEquals(1, state.humanCheck?.index)
        assertEquals(4, state.humanCheck?.total)
        assertEquals(listOf("io.test.shmbridge.phone.status"), world.queriedAuthorities)
    }

    @Test
    fun `answering every question yes ends in an all passed result`() {
        var state = run()
        repeat(4) { state = state.answer(true) }
        assertTrue(state.allPassed)
        assertTrue(state.canContinue)
        assertNull(state.humanCheck)
        val result = state.result(5L)!!
        assertEquals(SelfTestResult(5L, state.totalCount, 0, 0), result)
        assertEquals(CheckStatus.Passed, result.overall)
    }

    @Test
    fun `answering no fails that question with its fix and blocks continuing`() {
        var state = run().answer(false)
        val row = state.row("human-platform")
        assertEquals(CheckStatus.Failed, row.status)
        assertEquals(SelfTestFix.DevMode, row.fix)
        repeat(3) { state = state.answer(true) }
        assertTrue(state.finished)
        assertFalse(state.canContinue)
        assertEquals(CheckStatus.Failed, state.result(1L)!!.overall)
    }

    @Test
    fun `the questions stay closed while automated rows run`() {
        val state = world.runner().initial()
        assertFalse(state.manualOpen)
        assertNull(state.humanCheck)
        assertFalse(state.finished)
    }

    @Test
    fun `an automated failure keeps the questions closed and ends the run`() {
        world.leftoverWatch += "io.openshm.u98ff48.shmbridge.watch"
        val state = run()
        assertFalse(state.manualOpen)
        assertNull(state.humanCheck)
        assertTrue(state.finished)
        assertFalse(state.canContinue)
        assertEquals(CheckStatus.Failed, state.result(1L)!!.overall)
    }

    @Test
    fun `problems are shown first, failures before warnings, and leave their sections`() {
        fun row(id: String, status: CheckStatus) = SelfTestRow(id, SelfTestText(R.string.selftest_title), status)
        val state = SelfTestUiState(
            listOf(
                SelfTestSection(R.string.selftest_section_phone, listOf(row("a", CheckStatus.Passed), row("w", CheckStatus.Warning))),
                SelfTestSection(R.string.selftest_section_watch, listOf(row("f", CheckStatus.Failed))),
            ),
        )
        val shown = state.displayedSections
        assertEquals(R.string.selftest_section_attention, shown.first().title)
        assertEquals(listOf("f", "w"), shown.first().rows.map { it.id })
        // The watch section held only the failure, so it is gone; the phone section keeps its passed row.
        assertEquals(listOf(R.string.selftest_section_attention, R.string.selftest_section_phone), shown.map { it.title })
        assertEquals(listOf("a"), shown[1].rows.map { it.id })
        // Nothing to lift: the sections stay as they are.
        val clean = SelfTestUiState(listOf(SelfTestSection(R.string.selftest_section_phone, listOf(row("a", CheckStatus.Passed)))))
        assertEquals(clean.automatedSections, clean.displayedSections)
    }

    @Test
    fun `an automated warning does not hold the questions back`() {
        fun row(id: String, status: CheckStatus, question: Int? = null) =
            SelfTestRow(id, SelfTestText(R.string.selftest_title), status, question = question)
        val state = SelfTestUiState(
            listOf(
                SelfTestSection(R.string.selftest_section_phone, listOf(row("a", CheckStatus.Passed), row("b", CheckStatus.Warning))),
                SelfTestSection(R.string.selftest_section_human, listOf(row("q", CheckStatus.Pending, R.string.selftest_ecg_question))),
            ),
        )
        assertTrue(state.manualOpen)
        assertEquals(1, state.humanCheck?.index)
        assertFalse(state.finished)
        assertEquals(listOf(R.string.selftest_section_phone), state.automatedSections.map { it.title })
        assertEquals(R.string.selftest_section_human, state.manualSection?.title)
    }

    @Test
    fun `installed file with another hash than the build fails with a reinstall fix`() {
        world.phoneFileSha["/phone/shm-phone.apk"] = "f".repeat(64)
        val row = run().row("phone-pkg-shm-phone")
        assertEquals(CheckStatus.Failed, row.status)
        assertEquals(R.string.selftest_detail_hash_mismatch, row.detail?.res)
        assertEquals(SelfTestFix.InstallPhone, row.fix)
    }

    @Test
    fun `a package signed with another certificate fails`() {
        world.installed[world.pkg("bridge-phone")] = InstalledPackage("1.0", setOf(OTHER_CERT), "/phone/bridge-phone.apk")
        val row = run().row("phone-pkg-bridge-phone")
        assertEquals(CheckStatus.Failed, row.status)
        assertEquals(R.string.selftest_detail_wrong_cert, row.detail?.res)
    }

    @Test
    fun `certificate comparison ignores case`() {
        world.installed[world.pkg("bridge-phone")] = InstalledPackage("1.0", setOf(CERT.uppercase()), "/phone/bridge-phone.apk")
        assertEquals(CheckStatus.Passed, run().row("phone-pkg-bridge-phone").status)
    }

    @Test
    fun `a missing package fails and its access row is skipped`() {
        world.installed.remove(world.pkg("bridge-phone"))
        val state = run()
        assertEquals(CheckStatus.Failed, state.row("phone-pkg-bridge-phone").status)
        assertEquals(R.string.selftest_detail_not_installed, state.row("phone-pkg-bridge-phone").detail?.res)
        assertEquals(CheckStatus.Warning, state.row("phone-grants-bridge-phone").status)
        assertEquals(R.string.selftest_detail_skipped_not_installed, state.row("phone-grants-bridge-phone").detail?.res)
    }

    @Test
    fun `no recorded build for another prefix is a warning that points to the build`() {
        world.build = world.build!!.copy(prefix = "io.other")
        val row = run().row("phone-pkg-shm-phone")
        assertEquals(CheckStatus.Warning, row.status)
        assertEquals(SelfTestFix.Build, row.fix)
    }

    @Test
    fun `an unreadable signing key is a warning, not a failure`() {
        world.cert = null
        val row = run().row("phone-pkg-shm-phone")
        assertEquals(CheckStatus.Warning, row.status)
        assertEquals(R.string.selftest_detail_cert_unavailable, row.detail?.res)
    }

    @Test
    fun `phone access missing names what is missing`() {
        world.listenerOn.clear()
        world.deniedPermissions += "android.permission.BLUETOOTH_CONNECT"
        val row = run().row("phone-grants-bridge-phone")
        assertEquals(CheckStatus.Failed, row.status)
        assertEquals(R.string.selftest_detail_grants_missing, row.detail?.res)
        val missing = row.detail!!.args.single()
        assertTrue(missing, "BLUETOOTH_CONNECT" in missing && "BridgeNotificationListener" in missing)
        assertEquals(SelfTestFix.InstallPhone, row.fix)
    }

    @Test
    fun `bridge status provider denied fails with the build as the fix`() {
        world.bridgeStatus = BridgeStatus.Denied
        val row = run().row("link-bridge")
        assertEquals(CheckStatus.Failed, row.status)
        assertEquals(R.string.selftest_detail_bridge_denied, row.detail?.res)
        assertEquals(SelfTestFix.Build, row.fix)
    }

    @Test
    fun `bridge status provider missing fails`() {
        world.bridgeStatus = BridgeStatus.ProviderMissing
        val row = run().row("link-bridge")
        assertEquals(CheckStatus.Failed, row.status)
        assertEquals(R.string.selftest_detail_bridge_missing, row.detail?.res)
    }

    @Test
    fun `bridge link states are reported one by one`() {
        val cases = listOf(
            BridgeStatus.Reading(serviceRunning = false, linkUp = false, hello = false) to (CheckStatus.Failed to R.string.selftest_detail_bridge_not_running),
            BridgeStatus.Reading(serviceRunning = true, linkUp = false, hello = false, proto = 2, auth = "associated") to (CheckStatus.Failed to R.string.selftest_detail_bridge_link_down),
            BridgeStatus.Reading(serviceRunning = true, linkUp = true, hello = false, proto = 2, auth = "ok") to (CheckStatus.Warning to R.string.selftest_detail_bridge_no_hello),
            BridgeStatus.Reading(serviceRunning = true, linkUp = true, hello = true, proto = 2, auth = "ok") to (CheckStatus.Passed to R.string.selftest_detail_bridge_ok),
        )
        for ((status, expected) in cases) {
            world.bridgeStatus = status
            val row = run().row("link-bridge")
            assertEquals(expected.first, row.status)
            assertEquals(expected.second, row.detail?.res)
        }
    }

    @Test
    fun `bridge link security states are reported with the step that fixes them`() {
        fun reading(proto: Int = 2, auth: String, linkUp: Boolean = true, update: String = "") =
            BridgeStatus.Reading(serviceRunning = true, linkUp = linkUp, hello = linkUp, proto = proto, auth = auth, update = update)
        val cases = listOf(
            reading(proto = 1, auth = "") to Triple(CheckStatus.Warning, R.string.bridge_selftest_update_phone, SelfTestFix.Build),
            reading(auth = "unassociated", linkUp = false) to Triple(CheckStatus.Failed, R.string.bridge_selftest_unlinked, SelfTestFix.InstallWatch),
            reading(auth = "peer_mismatch", linkUp = false) to Triple(CheckStatus.Failed, R.string.bridge_selftest_peer_changed, SelfTestFix.InstallWatch),
            reading(auth = "handshake_failed", linkUp = false) to Triple(CheckStatus.Failed, R.string.bridge_selftest_handshake, SelfTestFix.InstallWatch),
            reading(auth = "legacy", update = "watch") to Triple(CheckStatus.Warning, R.string.bridge_selftest_update_watch, SelfTestFix.Build),
            reading(auth = "legacy") to Triple(CheckStatus.Warning, R.string.bridge_selftest_legacy, SelfTestFix.InstallWatch),
            // Half-linked (the watch pins the phone, the phone kept its legacy link) and pinned-but-down.
            reading(auth = "legacy", linkUp = false) to Triple(CheckStatus.Failed, R.string.bridge_selftest_half_linked, SelfTestFix.InstallWatch),
            reading(auth = "associated", linkUp = false) to Triple(CheckStatus.Failed, R.string.selftest_detail_bridge_link_down, SelfTestFix.InstallWatch),
        )
        for ((status, expected) in cases) {
            world.bridgeStatus = status
            val row = run().row("link-bridge")
            assertEquals(status.toString(), expected.first, row.status)
            assertEquals(status.toString(), expected.second, row.detail?.res)
            assertEquals(status.toString(), expected.third, row.fix)
        }
    }

    @Test
    fun `watch not connected skips every watch row with a pairing fix and runs no command`() {
        world.watchConnected = false
        val state = run()
        // The Wear Data Layer and watch settings rows are checked from the phone, so they are not skipped (their watch part is optional).
        val watchRows = state.sections[1].rows.filter { it.id != "watch-data-layer" && it.id != "watch-settings-link" }
        assertTrue(watchRows.isNotEmpty())
        for (row in watchRows) {
            assertEquals(row.id, CheckStatus.Warning, row.status)
            assertEquals(R.string.selftest_detail_watch_skipped, row.detail?.res)
            assertEquals(SelfTestFix.WatchPair, row.fix)
        }
        assertEquals(CheckStatus.Passed, state.row("watch-data-layer").status)
        assertEquals(R.string.selftest_detail_trust_not_needed, state.row("watch-settings-link").detail?.res)
        assertTrue(world.watchCommands.isEmpty())
        // The phone side is unaffected.
        assertEquals(CheckStatus.Passed, state.row("phone-pkg-shm-phone").status)
        assertEquals(CheckStatus.Passed, state.row("link-bridge").status)
    }

    @Test
    fun `a broken watch link during a check is a warning with a pairing fix`() {
        world.watchFailure = IOException("connection reset")
        val row = run().row("watch-pkg-shm-watch")
        assertEquals(CheckStatus.Warning, row.status)
        assertEquals(R.string.selftest_detail_watch_no_answer, row.detail?.res)
        assertEquals(SelfTestFix.WatchPair, row.fix)
    }

    @Test
    fun `a watch command that answers with a protocol error is not reported as an unreachable watch`() {
        world.watchFailure = AdbException.Protocol("unexpected shell packet")
        val row = run().row("watch-grants-bridge-watch")
        assertEquals(CheckStatus.Warning, row.status)
        assertEquals(R.string.selftest_detail_error, row.detail?.res)
        assertEquals(SelfTestFix.WatchGrants, row.fix)
    }

    @Test
    fun `watch package with another hash than the build fails`() {
        val path = world.watchInstalled.getValue(world.pkg("bridge-watch"))
        world.watchFileSha[path] = "d".repeat(64)
        val row = run().row("watch-pkg-bridge-watch")
        assertEquals(CheckStatus.Failed, row.status)
        assertEquals(R.string.selftest_detail_hash_mismatch, row.detail?.res)
        assertEquals(SelfTestFix.InstallWatch, row.fix)
        assertTrue(world.watchCommands.contains("sha256sum $path"))
    }

    @Test
    fun `watch package not installed fails and skips its access row`() {
        world.watchInstalled.remove(world.pkg("alarm-fork"))
        val state = run()
        assertEquals(CheckStatus.Failed, state.row("watch-pkg-alarm-fork").status)
        assertEquals(R.string.selftest_detail_skipped_not_installed, state.row("watch-grants-alarm-fork").detail?.res)
    }

    @Test
    fun `a phone grant turned off since the last setup is a warning that leads to the install step`() {
        world.deniedPermissions += "android.permission.BLUETOOTH_CONNECT"
        world.recordApplied("bridge-phone", "BLUETOOTH_CONNECT")
        val row = run().row("phone-grants-bridge-phone")
        assertEquals(CheckStatus.Warning, row.status)
        assertEquals(R.string.selftest_detail_grants_turned_off, row.detail?.res)
        assertTrue("BLUETOOTH_CONNECT" in row.detail!!.args.single())
        assertEquals(SelfTestFix.InstallPhone, row.fix)
    }

    @Test
    fun `a missing grant never recorded still fails even next to one turned off`() {
        world.listenerOn.clear()
        world.deniedPermissions += "android.permission.BLUETOOTH_CONNECT"
        world.recordApplied("bridge-phone", "BLUETOOTH_CONNECT")
        val row = run().row("phone-grants-bridge-phone")
        assertEquals(CheckStatus.Failed, row.status)
        assertEquals(R.string.selftest_detail_grants_missing, row.detail?.res)
        assertFalse("BLUETOOTH_CONNECT" in row.detail!!.args.single())
    }

    @Test
    fun `a watch grant turned off since the last setup is a warning whose fix is the watch install step`() {
        world.missingWatchPermissions += "android.permission.BLUETOOTH_CONNECT"
        world.recordApplied("bridge-watch", "BLUETOOTH_CONNECT")
        val state = run()
        val row = state.row("watch-grants-bridge-watch")
        assertEquals(CheckStatus.Warning, row.status)
        assertEquals(R.string.selftest_detail_grants_turned_off, row.detail?.res)
        assertEquals(SelfTestFix.InstallWatch, row.fix)
    }

    @Test
    fun `watch access read back from the device names a missing permission`() {
        world.missingWatchPermissions += "android.permission.BLUETOOTH_CONNECT"
        val row = run().row("watch-grants-bridge-watch")
        assertEquals(CheckStatus.Failed, row.status)
        assertTrue("BLUETOOTH_CONNECT" in row.detail!!.args.single())
        assertEquals(SelfTestFix.WatchGrants, row.fix)
    }

    @Test
    fun `an optional grant that is missing is only a warning`() {
        world.missingWatchPermissions += "com.samsung.android.hardware.sensormanager.permission.READ_ADDITIONAL_HEALTH_DATA"
        val row = run().row("watch-grants-shm-watch")
        assertEquals(CheckStatus.Warning, row.status)
        assertEquals(R.string.selftest_detail_grants_optional, row.detail?.res)
        assertTrue(run().canContinueAfterAnswers())
    }

    @Test
    fun `the stock app still on is a warning because turning it off is optional`() {
        world.stockDisabled = false
        val row = run().row("watch-stock-$STOCK")
        assertEquals(CheckStatus.Warning, row.status)
        assertEquals(SelfTestFix.DisableStock, row.fix)
    }

    @Test
    fun `a stock app that is not on the watch passes`() {
        world.stockDisabled = false
        world.stockInstalled = false
        assertEquals(CheckStatus.Passed, run().row("watch-stock-$STOCK").status)
    }

    private fun SelfTestUiState.canContinueAfterAnswers(): Boolean {
        var s = this
        repeat(4) { s = s.answer(true) }
        return s.canContinue
    }

    // Reusing the manual answers

    private fun runAndRemember(): String {
        val first = run()
        val fingerprint = first.manualFingerprint
        assertTrue(fingerprint != null)
        world.store.stored = fingerprint
        return fingerprint!!
    }

    @Test
    fun `a matching stored fingerprint answers the questions from the last time`() {
        runAndRemember()
        val state = run()
        val human = state.rows().filter { it.isHuman }
        assertEquals(4, human.size)
        assertTrue(human.all { it.status == CheckStatus.Passed && it.detail == SelfTestText(R.string.selftest_detail_answer_reused) })
        assertNull(state.humanCheck)
        assertTrue(state.manualReused)
        assertTrue(state.finished)
        assertTrue(state.canContinue)
        assertFalse(state.resolvingManual)
    }

    @Test
    fun `no stored fingerprint or another one asks the questions`() {
        var state = run()
        assertEquals(1, state.humanCheck?.index)
        assertFalse(state.manualReused)
        assertFalse(state.resolvingManual)
        assertTrue(state.manualFingerprint != null)
        world.store.stored = "something else"
        state = run()
        assertEquals(1, state.humanCheck?.index)
        assertFalse(state.manualReused)
    }

    private fun assertInvalidates(change: () -> Unit) {
        runAndRemember()
        change()
        val state = run()
        assertFalse(state.manualReused)
        assertEquals(1, state.humanCheck?.index)
    }

    @Test
    fun `a new build of an output invalidates the stored answers`() = assertInvalidates {
        world.build = world.build!!.let { b -> b.copy(outputs = b.outputs.map { if (it.outputId == "shm-phone") it.copy(sha256 = "ff".repeat(32)) else it }) }
        world.phoneFileSha["/phone/shm-phone.apk"] = "ff".repeat(32)
    }

    @Test
    fun `an update of the companion app invalidates the stored answers`() = assertInvalidates {
        world.installed[world.companionPackage] = InstalledPackage("5.0", setOf(CERT), null, versionCode = 50L, lastUpdateTime = 2000L)
    }

    @Test
    fun `a new phone OS build invalidates the stored answers`() = assertInvalidates { world.phoneBuild = "phone/build:2" }

    @Test
    fun `a new Health Platform version on the watch invalidates the stored answers`() = assertInvalidates { world.healthVersion = 101L }

    @Test
    fun `a new watch OS build invalidates the stored answers`() = assertInvalidates { world.watchBuild = "watch/build:2" }

    @Test
    fun `an unreachable watch leaves no fingerprint and asks the questions`() {
        runAndRemember()
        world.watchConnected = false
        val state = run()
        assertNull(state.manualFingerprint)
        assertFalse(state.manualReused)
        assertFalse(state.resolvingManual)
        assertFalse(state.running)
    }

    @Test
    fun `a watch read that fails leaves no fingerprint`() {
        world.watchBuild = null
        assertNull(run().manualFingerprint)
        world.watchBuild = "watch/build:1"
        world.healthVersion = null
        assertNull(run().manualFingerprint)
    }

    @Test
    fun `a package row that did not pass leaves no fingerprint`() {
        world.installed.remove(world.pkg("shm-phone"))
        val state = run()
        assertNull(state.manualFingerprint)
        assertFalse(state.resolvingManual)
        world.installed[world.pkg("shm-phone")] = InstalledPackage("1.0", setOf(CERT), "/phone/shm-phone.apk")
        world.build = null
        assertNull(run().manualFingerprint)
    }

    @Test
    fun `the questions stay closed while the manual answers are being resolved`() {
        val initial = world.runner().initial()
        assertTrue(initial.resolvingManual)
        assertFalse(initial.manualOpen)
        val done = run()
        val resolving = done.copy(resolvingManual = true)
        assertFalse(resolving.manualOpen)
        assertNull(resolving.humanCheck)
        assertFalse(resolving.finished)
    }

    @Test
    fun `asking again resets the reused answers to pending`() {
        runAndRemember()
        val state = run().askAgain()
        val human = state.rows().filter { it.isHuman }
        assertTrue(human.all { it.status == CheckStatus.Pending && it.detail == null })
        assertFalse(state.manualReused)
        assertEquals(1, state.humanCheck?.index)
        assertEquals(world.store.stored, state.manualFingerprint)
    }
}

class SelfTestSupportTest {
    @Test
    fun `the package stamp is read from dumpsys output`() {
        val dump = "Packages:\n  Package [x] (1):\n    versionCode=123 minSdk=30 targetSdk=33\n    versionName=2.0\n    lastUpdateTime=2025-03-04 05:06:07\n"
        assertEquals(SelfTestParsers.WatchPackageStamp(123L, "2025-03-04 05:06:07"), SelfTestParsers.packageStamp(dump))
        assertNull(SelfTestParsers.packageStamp("versionCode=123 minSdk=30"))
        assertNull(SelfTestParsers.packageStamp("lastUpdateTime=2025-03-04 05:06:07"))
        assertNull(SelfTestParsers.packageStamp(""))
    }

    @Test
    fun `sha256sum output is parsed to lowercase hex`() {
        val digest = "ABCDEF0123456789".repeat(4)
        assertEquals(digest.lowercase(), SelfTestParsers.sha256sum("$digest  /data/app/x/base.apk\n"))
        assertEquals(digest.lowercase(), SelfTestParsers.sha256sum("$digest\n"))
        assertNull(SelfTestParsers.sha256sum("sha256sum: /nope: No such file or directory"))
        assertNull(SelfTestParsers.sha256sum("abc  /x"))
    }

    @Test
    fun `only plain absolute paths are used in shell commands`() {
        assertTrue(SelfTestParsers.isSafePath("/data/app/~~aB3-x==/io.test.app-Zy_9==/base.apk"))
        assertFalse(SelfTestParsers.isSafePath("/data/app/x; reboot"))
        assertFalse(SelfTestParsers.isSafePath("/data/app/$(id)/base.apk"))
        assertFalse(SelfTestParsers.isSafePath("relative/base.apk"))
        assertFalse(SelfTestParsers.isSafePath("/data/../etc/x"))
    }

    @Test
    fun `home status reads the persisted result`() {
        val day = 24L * 60 * 60 * 1000
        assertEquals(CheckStatus.Pending, homeStatusOf(null, 1L).status)
        assertNull(homeStatusOf(null, 1L).daysAgo)
        val passed = homeStatusOf(SelfTestResult(10 * day, 8, 0, 0), 12 * day + 5)
        assertEquals(CheckStatus.Passed, passed.status)
        assertEquals(2, passed.daysAgo)
        assertEquals(CheckStatus.Warning, homeStatusOf(SelfTestResult(0, 7, 1, 0), 0).status)
        assertEquals(CheckStatus.Failed, homeStatusOf(SelfTestResult(0, 6, 1, 1), 0).status)
        assertEquals(0, homeStatusOf(SelfTestResult(5 * day, 1, 0, 0), 4 * day).daysAgo) // clock went back
    }

    @Test
    fun `the report has versions, ids, results and the log summary but nothing from the devices or keys`() {
        val world = World(TestCatalogue.load())
        val runner = world.runner()
        val state = MutableStateFlow(runner.initial())
        world.phoneFileSha["/phone/shm-phone.apk"] = "f".repeat(64)
        runBlocking { runner.run(state) }
        val header = ReportHeader(
            appVersion = "0.1.0 (1)",
            catalogueSerial = 7,
            inputs = listOf("shm-watch Samsung Health Monitor 1.5.2.009"),
            packages = listOf("shm-phone io.test.shm"),
        )
        val report = buildSelfTestReport(
            header, state.value,
            sectionTitle = { "section$it" },
            rowText = { text -> "text${text.res}(${text.args.joinToString()})" },
            engineLog = engineLogSummary(listOf("== shm-phone (1/5) ==", "start unpack", "FAILED: boom", "x".repeat(500))),
        )
        assertTrue(report.contains("App: 0.1.0 (1)"))
        assertTrue(report.contains("Catalogue serial: 7"))
        assertTrue(report.contains("shm-watch Samsung Health Monitor 1.5.2.009"))
        assertTrue(report.contains("[FAIL]"))
        assertTrue(report.contains("[PASS]"))
        assertTrue(report.contains("== shm-phone (1/5) =="))
        assertTrue(report.contains("FAILED: boom"))
        assertFalse(report.contains("start unpack"))
        assertFalse(report.contains(CERT))
        assertFalse(report.contains("/phone/"))
        assertFalse(report.lines().any { it.length > 400 })
    }

    @Test
    fun `an empty engine log is reported as not available`() {
        val report = buildSelfTestReport(
            ReportHeader("v", 1, emptyList(), emptyList()), SelfTestUiState(), { "" }, { "" }, engineLogSummary(emptyList()),
        )
        assertTrue(report.contains("not available"))
    }
}
