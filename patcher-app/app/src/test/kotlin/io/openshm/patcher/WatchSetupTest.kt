package io.openshm.patcher

import io.openshm.patcher.adb.AdbException
import io.openshm.patcher.adb.AdbService
import io.openshm.patcher.adb.CompanionAssociation
import io.openshm.patcher.adb.AdbServiceType
import io.openshm.patcher.adb.GrantOutcome
import io.openshm.patcher.adb.GrantReport
import io.openshm.patcher.adb.InstallResult
import io.openshm.patcher.adb.PairingFailure
import io.openshm.patcher.adb.ShellResult
import io.openshm.patcher.build.BuiltBuild
import io.openshm.patcher.build.BuiltRecord
import io.openshm.patcher.data.Grant
import io.openshm.patcher.data.GrantKind
import io.openshm.patcher.data.StockApp
import io.openshm.patcher.data.Device
import io.openshm.patcher.data.OutputApp
import io.openshm.patcher.device.PackageKind
import io.openshm.patcher.device.UninstallResult
import io.openshm.patcher.device.UnsupportedGrantException
import io.openshm.patcher.device.WatchDevice
import io.openshm.patcher.device.toAdbGrant
import io.openshm.patcher.ui.components.CheckStatus
import io.openshm.patcher.ui.screens.disable.DisableStockUiState
import io.openshm.patcher.ui.screens.disable.StockAppChoice
import io.openshm.patcher.ui.screens.disable.StockOutcome
import io.openshm.patcher.ui.screens.disable.disableSelected
import io.openshm.patcher.ui.screens.disable.probeStockApps
import io.openshm.patcher.ui.screens.install.GrantRow
import io.openshm.patcher.ui.screens.install.InstallItem
import io.openshm.patcher.ui.screens.install.InstallUiState
import io.openshm.patcher.ui.screens.install.ApkIdentity
import io.openshm.patcher.ui.screens.install.WatchInstallRunner
import io.openshm.patcher.ui.screens.install.PhoneBridgeLink
import io.openshm.patcher.ui.screens.selftest.BridgeStatus
import io.openshm.patcher.ui.screens.watchpair.WatchPairEvent
import io.openshm.patcher.ui.screens.watchpair.WATCH_GUIDE_STEPS
import io.openshm.patcher.ui.screens.watchpair.WatchPairUiState
import io.openshm.patcher.ui.screens.watchpair.foundWatchAddress
import io.openshm.patcher.ui.screens.watchpair.pairErrorRes
import io.openshm.patcher.ui.screens.watchpair.parseAddress
import io.openshm.patcher.ui.screens.watchpair.reduce
import java.io.File
import java.net.ConnectException
import java.nio.file.Files
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import io.openshm.patcher.adb.Grant as AdbGrant
import io.openshm.patcher.engine.Grant as EngineGrant

private fun engineGrant(kind: String, vararg fields: Pair<String, String>, optional: Boolean = false) =
    EngineGrant(kind, fields.toMap(), optional, null)

private fun grant(kind: GrantKind, name: String, engine: EngineGrant?, optional: Boolean = engine?.optional ?: false) =
    Grant(kind, name, optional, engine)

class GrantMappingTest {
    @Test
    fun everyKindMapsToTheAdbGrant() {
        assertEquals(
            AdbGrant.Permission("android.permission.POST_NOTIFICATIONS", false),
            grant(GrantKind.Permission, "POST_NOTIFICATIONS", engineGrant("permission", "name" to "android.permission.POST_NOTIFICATIONS")).toAdbGrant(),
        )
        assertEquals(
            AdbGrant.AppOp("SCHEDULE_EXACT_ALARM", "allow", true),
            grant(GrantKind.AppOp, "SCHEDULE_EXACT_ALARM", engineGrant("appop", "op" to "SCHEDULE_EXACT_ALARM", "mode" to "allow", optional = true)).toAdbGrant(),
        )
        assertEquals(
            AdbGrant.NotificationListener("p/.Listener", false),
            grant(GrantKind.NotificationListener, "p/.Listener", engineGrant("notificationListener", "component" to "p/.Listener")).toAdbGrant(),
        )
        assertEquals(
            AdbGrant.DeviceIdleWhitelist(false),
            grant(GrantKind.BatteryExemption, "deviceIdleWhitelist", engineGrant("deviceIdleWhitelist")).toAdbGrant(),
        )
        assertEquals(
            AdbGrant.SecureSetting("some_key", "1", false),
            grant(GrantKind.SecureSetting, "some_key", engineGrant("secureSetting", "key" to "some_key", "value" to "1")).toAdbGrant(),
        )
        assertEquals(
            AdbGrant.GlobalSetting("hidden_api_blacklist_exemptions", "Lcom/samsung/android/hardware/sensormanager/", true),
            grant(
                GrantKind.GlobalSetting, "hidden_api_blacklist_exemptions",
                engineGrant("globalSetting", "key" to "hidden_api_blacklist_exemptions", "value" to "Lcom/samsung/android/hardware/sensormanager/", optional = true),
            ).toAdbGrant(),
        )
    }

    @Test
    fun anAppOpWithoutModeDefaultsToAllow() {
        val g = grant(GrantKind.AppOp, "X", engineGrant("appop", "op" to "X")).toAdbGrant() as AdbGrant.AppOp
        assertEquals("allow", g.mode)
    }

    @Test
    fun unknownKindMissingFieldAndMissingEntryAreRejected() {
        for (bad in listOf(
            grant(GrantKind.Permission, "x", engineGrant("teleport")),
            grant(GrantKind.GlobalSetting, "x", engineGrant("globalSetting", "key" to "some_key")),
            grant(GrantKind.Permission, "x", engineGrant("permission")),
            grant(GrantKind.Permission, "x", null),
        )) {
            try {
                bad.toAdbGrant()
                org.junit.Assert.fail("expected a rejection")
            } catch (e: UnsupportedGrantException) {
            }
        }
    }

    @Test
    fun theRealCatalogueGrantsAllMap() {
        TestCatalogue.install()
        val all = io.openshm.patcher.data.AppCatalogue.current.grants.values.flatten()
        assertTrue(all.isNotEmpty())
        all.forEach { it.toAdbGrant() }
    }
}

private class FakeDevice : WatchDevice {
    var stayAwakeCalls = 0

    override suspend fun <T> stayAwake(block: suspend () -> T): T {
        stayAwakeCalls++
        return block()
    }

    val installed = mutableListOf<String>()
    val grantCalls = mutableListOf<Pair<String, List<AdbGrant>>>()
    var installFor: (File) -> InstallResult = { InstallResult.Success(1) }
    var installThrows: java.io.IOException? = null
    var failGrant: (AdbGrant) -> Boolean = { false }
    val present = mutableSetOf<String>()
    val disabled = mutableListOf<String>()
    var disableThrows: (String) -> java.io.IOException? = { null }
    val upToDate = mutableSetOf<String>()
    var upToDateThrows: java.io.IOException? = null

    override suspend fun isUpToDate(pkg: String, apk: File): Boolean {
        upToDateThrows?.let { throw it }
        return pkg in upToDate
    }

    override suspend fun install(apk: File, onProgress: (Float) -> Unit): InstallResult {
        installThrows?.let { throw it }
        installed += apk.name
        onProgress(1f)
        return installFor(apk)
    }

    override suspend fun applyGrants(pkg: String, grants: List<AdbGrant>): GrantReport {
        grantCalls += pkg to grants
        val outcomes = ArrayList<GrantOutcome>()
        for (g in grants) {
            val failed = failGrant(g)
            outcomes += GrantOutcome(g, "cmd", ShellResult(if (failed) 1 else 0, "", if (failed) "denied" else ""))
            if (failed && !g.optional) break
        }
        return GrantReport(outcomes)
    }

    override suspend fun isInstalled(pkg: String) = pkg in present

    val started = mutableListOf<Pair<String, String>>()
    val startedExtras = mutableListOf<Map<String, Boolean>>()
    var startThrows: java.io.IOException? = null

    override suspend fun startBridge(pkg: String, receiver: String, action: String, extras: Map<String, Boolean>) {
        started += pkg to action
        startedExtras += extras
        startThrows?.let { throw it }
    }

    /** Poll results of [phoneMac]: one per call, the last one repeats. */
    var macs: List<String?> = listOf(null)
    var macPolls = 0
    val associations = mutableListOf<CompanionAssociation>()
    val companionCalls = mutableListOf<String>()
    var associateThrows: RuntimeException? = null

    var onMac: () -> Unit = {}

    override suspend fun phoneMac(pkg: String): String? {
        onMac()
        return macs[minOf(macPolls++, macs.lastIndex)]
    }
    override suspend fun companionAssociations(): List<CompanionAssociation> = associations.toList()

    override suspend fun associateCompanion(pkg: String, mac: String) {
        companionCalls += "associate:$pkg:$mac"
        associateThrows?.let { throw it }
        associations += CompanionAssociation(pkg, mac)
    }

    override suspend fun disassociateCompanion(pkg: String, mac: String) {
        companionCalls += "disassociate:$pkg:$mac"
        associations.remove(CompanionAssociation(pkg, mac))
    }

    /** Readback results of [isDozeExempt]: one per call, the last one repeats. */
    var dozeExempt: List<Boolean?> = listOf(true)
    var dozeReads = 0

    override suspend fun isDozeExempt(pkg: String): Boolean? = dozeExempt[minOf(dozeReads++, dozeExempt.lastIndex)]

    override suspend fun disable(pkg: String) {
        disableThrows(pkg)?.let { throw it }
        disabled += pkg
    }

    val off = mutableSetOf<String>()
    var isDisabledThrows: java.io.IOException? = null

    override suspend fun isDisabled(pkg: String): Boolean {
        isDisabledThrows?.let { throw it }
        return pkg in off
    }

    val listed = mutableListOf<String>()
    var onList: () -> Unit = {}
    val kinds = mutableMapOf<String, PackageKind>()
    val uninstalled = mutableListOf<String>()
    var uninstallResult: (String) -> UninstallResult = { UninstallResult.Success }

    override suspend fun listPackages(): List<String> {
        onList()
        return listed.toList()
    }

    override suspend fun packageKind(pkg: String): PackageKind = kinds[pkg] ?: PackageKind.System // never offers a removal

    override suspend fun uninstall(pkg: String): UninstallResult {
        companionCalls += "uninstall:$pkg"
        uninstalled += pkg
        return uninstallResult(pkg).also { if (it == UninstallResult.Success) listed.remove(pkg) }
    }

    /** Signer digests per package; a package not listed reads as unreadable (null). */
    val signers = mutableMapOf<String, Set<String>>()

    override suspend fun signatureHashes(pkg: String): Set<String>? = signers[pkg]

    val versionCodes = mutableMapOf<String, Long>()

    override suspend fun installedVersionCode(pkg: String): Long? = versionCodes[pkg]

    val globals = mutableMapOf<String, String>()

    override suspend fun globalSetting(key: String): String? = globals[key]
}

class WatchInstallRunnerTest {
    private lateinit var dir: File
    private val prefix = "io.openshm.u123456"
    private var locked = 0

    @Before fun setUp() {
        dir = Files.createTempDirectory("watch-install").toFile()
        io.openshm.patcher.data.AppCatalogue.install(TestCatalogue.load())
    }

    @After fun tearDown() {
        dir.deleteRecursively()
    }

    private fun file(id: String, bytes: Int = 8): File = File(dir, "$id.apk").apply { writeBytes(ByteArray(bytes) { 1 }) }

    private fun built(vararg ids: String, builtPrefix: String = prefix) = BuiltBuild(
        "k", builtPrefix, 1, 0,
        ids.map { id -> file(id).let { BuiltRecord(id, it.path, it.length(), "00") } },
    )

    private val required = grant(GrantKind.Permission, "A", engineGrant("permission", "name" to "p.A"))
    private val optionalGrant = grant(GrantKind.AppOp, "B", engineGrant("appop", "op" to "B", optional = true))

    private fun item(id: String, vararg grants: Grant, status: CheckStatus = CheckStatus.Pending) =
        InstallItem(id, id, "$prefix.$id", status, grants.map { GrantRow(it, CheckStatus.Pending) })

    private fun state(vararg items: InstallItem) = MutableStateFlow(InstallUiState(items.toList()))

    private fun runner(device: WatchDevice, build: BuiltBuild?, currentPrefix: String = prefix) =
        WatchInstallRunner(device, { build }, { currentPrefix }, { locked++ }, { logged += it }, { pauses += it })

    private val pauses = mutableListOf<Long>()

    private val bridgeOutputs = listOf(
        OutputApp("alarm-fork", "Alarm", Device.Watch, "\${PKG_PREFIX}.shmbridge.alarm", null, singleCopy = true),
        OutputApp("bridge-watch", "Bridge", Device.Watch, "\${PKG_PREFIX}.shmbridge.watch", null, singleCopy = true, companionLink = true),
        OutputApp("shealth", "Health+", Device.Watch, "\${PKG_PREFIX}.shealth", null),
    )

    private fun cleaningRunner(device: WatchDevice, build: BuiltBuild?) =
        WatchInstallRunner(device, { build }, { prefix }, { locked++ }, { logged += it }, { pauses += it }, bridgeOutputs, "io.openshm.patcher",
            ownSignatures = { setOf("ours") })

    private val old = "io.openshm.u98ff48"

    @Test
    fun nothingRunsWithoutAConfirmationThatCoversThePlan() = runBlocking {
        val device = FakeDevice()
        val s = state(item("a", required)).apply { value = value.copy(consentCovered = true) }
        val runner = WatchInstallRunner(device, { built("a") }, { prefix }, { locked++ }, consented = { false })
        runner.run(s)
        runner.reinstall(s)
        assertTrue(device.installed.isEmpty())
        assertTrue(device.grantCalls.isEmpty())
        assertFalse(s.value.consentCovered)
        assertFalse(s.value.running)
    }

    @Test
    fun theValueOfASettingBeforeTheFirstChangeIsJournaled() = runBlocking {
        val setting = grant(GrantKind.GlobalSetting, "hidden_api_blacklist_exemptions", engineGrant("globalSetting", "key" to "hidden_api_blacklist_exemptions", "value" to "Lx/"))
        val device = FakeDevice().apply { globals["hidden_api_blacklist_exemptions"] = "Lother/" }
        val journal = io.openshm.patcher.data.MemorySetupJournal()
        val s = state(item("a", setting))
        WatchInstallRunner(device, { built("a") }, { prefix }, { locked++ }, journal = journal).run(s)
        assertEquals("Lother/", journal.read().previousSetting(Device.Watch, "hidden_api_blacklist_exemptions"))
        // A second run does not overwrite the first value.
        device.globals["hidden_api_blacklist_exemptions"] = "Lother/,Lx/"
        WatchInstallRunner(device, { built("a") }, { prefix }, { locked++ }, journal = journal).run(state(item("a", setting)))
        assertEquals("Lother/", journal.read().previousSetting(Device.Watch, "hidden_api_blacklist_exemptions"))
    }

    @Test
    fun aFreshInstallAndARemovedLeftoverAreJournaled() = runBlocking {
        val device = FakeDevice().apply {
            kinds["$prefix.a"] = PackageKind.Missing
            listed += "$old.shmbridge.watch"
            kinds["$old.shmbridge.watch"] = PackageKind.User
            signers["$old.shmbridge.watch"] = setOf("ours")
        }
        val journal = io.openshm.patcher.data.MemorySetupJournal()
        journal.installed(Device.Watch, "$old.shmbridge.watch", io.openshm.patcher.data.SignerRecord("x", "ours"))
        val runner = WatchInstallRunner(device, { built("a") }, { prefix }, { locked++ }, outputs = bridgeOutputs, ownPackage = "io.openshm.patcher",
            ownSignatures = { setOf("ours") }, journal = journal)
        val s = state(item("a"))
        runner.run(s)
        assertTrue(journal.read().freshlyInstalled(Device.Watch, "$prefix.a"))
        runner.removeLeftoversOnly(s)
        assertNull(journal.read().signer(Device.Watch, "$old.shmbridge.watch"))
    }
    private val older = "io.openshm.u77aa11"

    @Test
    fun theInstallRunsWhileTheWatchIsKeptAwake() = runBlocking {
        val device = FakeDevice()
        runner(device, built("alarm-fork")).run(state(item("alarm-fork")))
        assertEquals(1, device.stayAwakeCalls)
    }

    @Test
    fun theFirstPendingItemShowsAsRunningWhileTheWatchIsListedForLeftovers() = runBlocking {
        val s = state(item("alarm-fork"), item("bridge-watch"))
        var seen: InstallItem? = null
        val device = FakeDevice().apply { onList = { seen = s.value.items.first() } }
        cleaningRunner(device, built("alarm-fork", "bridge-watch")).run(s)
        assertEquals(CheckStatus.Running, seen?.status)
        assertNull(seen?.progress)
    }

    @Test
    fun anInstallRunOnlyListsLeftoverBridgesAndNeverRemovesThem() = runBlocking {
        val device = FakeDevice().apply {
            listed += listOf("$old.shmbridge.watch", "$old.shmbridge.alarm", "$old.shealth", "$prefix.shmbridge.watch")
            kinds["$old.shmbridge.watch"] = PackageKind.User
            kinds["$old.shmbridge.alarm"] = PackageKind.System
            signers["$old.shmbridge.watch"] = setOf("ours")
            associations += CompanionAssociation("$old.shmbridge.watch", mac)
        }
        val s = state(item("a"))
        cleaningRunner(device, built("a")).run(s)
        assertTrue(device.companionCalls.none { it.startsWith("disassociate:") || it.startsWith("uninstall:") })
        assertTrue(device.uninstalled.isEmpty())
        assertEquals(listOf("$old.shmbridge.watch"), s.value.leftoversFound)
        assertEquals(listOf("a.apk"), device.installed)
        assertTrue(s.value.done)
    }

    @Test
    fun theConfirmedRemovalDisassociatesThenUninstallsOnlyCopiesOurKeySigned() = runBlocking {
        val device = FakeDevice().apply {
            listed += listOf("$old.shmbridge.watch", "$old.shmbridge.alarm", "$older.shmbridge.watch")
            kinds["$old.shmbridge.watch"] = PackageKind.User
            kinds["$old.shmbridge.alarm"] = PackageKind.User
            kinds["$older.shmbridge.watch"] = PackageKind.User
            signers["$old.shmbridge.watch"] = setOf("ours")
            signers["$old.shmbridge.alarm"] = setOf("theirs")
            // $older.shmbridge.watch: unreadable signer, treated as another key's
            associations += CompanionAssociation("$old.shmbridge.watch", mac)
        }
        val s = state(item("a"))
        val runner = cleaningRunner(device, built("a"))
        runner.run(s)
        assertEquals(listOf("$old.shmbridge.watch"), s.value.leftoversFound)
        assertEquals(setOf("$old.shmbridge.alarm", "$older.shmbridge.watch"), s.value.leftoversForeign.toSet())
        runner.removeLeftoversOnly(s)
        assertEquals(listOf("disassociate:$old.shmbridge.watch:$mac", "uninstall:$old.shmbridge.watch"), device.companionCalls)
        assertEquals(listOf("$old.shmbridge.watch"), device.uninstalled)
        assertTrue(s.value.leftoversFound.isEmpty())
        assertTrue(s.value.leftoversKept.isEmpty())
        assertFalse(s.value.running)
    }

    @Test
    fun aFailedLeftoverUninstallIsLoggedAndKept() = runBlocking {
        val device = FakeDevice().apply {
            listed += "$old.shmbridge.watch"
            kinds["$old.shmbridge.watch"] = PackageKind.User
            signers["$old.shmbridge.watch"] = setOf("ours")
            uninstallResult = { UninstallResult.Failure("DELETE_FAILED_DEVICE_POLICY_MANAGER") }
        }
        val s = state(item("a"))
        val runner = cleaningRunner(device, built("a"))
        runner.run(s)
        assertTrue(s.value.done)
        runner.removeLeftoversOnly(s)
        assertNull(s.value.errorRes)
        assertEquals(listOf("$old.shmbridge.watch"), s.value.leftoversKept)
        assertTrue(logged.any { it.contains("$old.shmbridge.watch") && it.contains("DELETE_FAILED") })
    }

    private val logged = mutableListOf<String>()

    @Test
    fun aWatchThatCannotBeFoundFailsTheItemWithTheAsleepMessageAndTheRunCanBeRetried() = runBlocking {
        val device = FakeDevice().apply { installThrows = AdbException.Discovery("no _adb-tls-connect service") }
        val s = state(item("a"))
        val r = runner(device, built("a"))
        r.run(s)
        assertEquals(R.string.watch_error_asleep, s.value.errorRes)
        assertFalse(s.value.running)
        assertEquals(CheckStatus.Failed, s.value.items.single().status)
        device.installThrows = null
        r.run(s)
        assertNull(s.value.errorRes)
        assertEquals(CheckStatus.Passed, s.value.items.single().status)
        assertEquals(listOf("a.apk"), device.installed)
    }

    @Test
    fun installsInOrderAppliesGrantsAndLocksThePrefix() = runBlocking {
        val device = FakeDevice()
        val s = state(item("a", required, optionalGrant), item("b"))
        runner(device, built("a", "b")).run(s)
        assertEquals(listOf("a.apk", "b.apk"), device.installed)
        assertEquals(listOf("$prefix.a"), device.grantCalls.map { it.first })
        assertTrue(s.value.done)
        assertFalse(s.value.running)
        assertNull(s.value.errorRes)
        assertEquals(1, locked)
    }

    @Test
    fun anAppAlreadyInstalledFromTheSameBytesIsNotSentButStillGranted() = runBlocking {
        val device = FakeDevice().apply { upToDate += "$prefix.a" }
        val s = state(item("a", required), item("b"))
        runner(device, built("a", "b")).run(s)
        assertEquals(listOf("b.apk"), device.installed)
        assertEquals(listOf("$prefix.a"), device.grantCalls.map { it.first })
        assertTrue(s.value.done)
        assertEquals(1, locked)
    }

    private fun identityRunner(device: WatchDevice, ownApp: Boolean = true, identity: (File) -> ApkIdentity?) =
        WatchInstallRunner(device, { built("a") }, { prefix }, { locked++ }, { logged += it }, { pauses += it },
            apkIdentity = identity, isOwnApp = { ownApp })

    private fun identityDevice(code: Long = 7, signer: String = "s1") = FakeDevice().apply {
        versionCodes["$prefix.a"] = code
        signers["$prefix.a"] = setOf(signer, "other")
    }

    @Test
    fun anAppWithTheSameVersionCodeAndSignerIsNotSentEvenWhenTheBytesDiffer() = runBlocking {
        val device = identityDevice()
        val s = state(item("a", required))
        identityRunner(device) { ApkIdentity(7, setOf("s1")) }.run(s)
        assertTrue(device.installed.isEmpty())
        assertEquals(listOf("$prefix.a"), device.grantCalls.map { it.first })
        assertTrue(s.value.done)
        assertTrue(logged.any { "versionCode 7, same signer" in it })
    }

    @Test
    fun aRepairRunSendsAnOwnAppWithTheSameVersionCodeAndSigner() = runBlocking {
        // The self-test saw other bytes than the build: its Fix forces the install past the versionCode shortcut.
        val device = identityDevice()
        val s = state(item("a", required))
        WatchInstallRunner(device, { built("a") }, { prefix }, { locked++ }, { logged += it }, { pauses += it },
            apkIdentity = { ApkIdentity(7, setOf("s1")) }, isOwnApp = { true }, forceInstall = { setOf("a") }).run(s)
        assertEquals(listOf("a.apk"), device.installed)
        assertTrue(s.value.done)
        assertTrue(logged.none { "same signer" in it })
    }

    @Test
    fun aRepairRunOfAnotherOutputStillSkipsTheSameVersionCode() = runBlocking {
        val device = identityDevice()
        val s = state(item("a", required))
        WatchInstallRunner(device, { built("a") }, { prefix }, { locked++ }, { logged += it }, { pauses += it },
            apkIdentity = { ApkIdentity(7, setOf("s1")) }, isOwnApp = { true }, forceInstall = { setOf("b") }).run(s)
        assertTrue(device.installed.isEmpty())
    }

    @Test
    fun aRepairRunStillSkipsIdenticalBytes() = runBlocking {
        val device = identityDevice().apply { upToDate += "$prefix.a" }
        val s = state(item("a", required))
        WatchInstallRunner(device, { built("a") }, { prefix }, { locked++ }, { logged += it }, { pauses += it },
            apkIdentity = { ApkIdentity(7, setOf("s1")) }, isOwnApp = { true }, forceInstall = { setOf("a") }).run(s)
        assertTrue(device.installed.isEmpty())
    }

    @Test
    fun aVendorBasedAppWithTheSameVersionCodeAndSignerIsStillSentWhenTheBytesDiffer() = runBlocking {
        // A patched vendor app keeps the vendor's versionCode: only the bytes tell a patch change apart.
        val device = identityDevice()
        val s = state(item("a"))
        identityRunner(device, ownApp = false) { ApkIdentity(7, setOf("s1")) }.run(s)
        assertEquals(listOf("a.apk"), device.installed)
    }

    @Test
    fun anAppWithAnotherVersionCodeIsInstalled() = runBlocking {
        val device = identityDevice(code = 6)
        val s = state(item("a"))
        identityRunner(device) { ApkIdentity(7, setOf("s1")) }.run(s)
        assertEquals(listOf("a.apk"), device.installed)
    }

    @Test
    fun anAppWithAnotherSignerIsInstalled() = runBlocking {
        val device = identityDevice(signer = "s2")
        val s = state(item("a"))
        identityRunner(device) { ApkIdentity(7, setOf("s1")) }.run(s)
        assertEquals(listOf("a.apk"), device.installed)
    }

    @Test
    fun anUnreadableApkIdentityMeansInstalling() = runBlocking {
        val device = identityDevice()
        val s = state(item("a"))
        identityRunner(device) { null }.run(s)
        assertEquals(listOf("a.apk"), device.installed)
        val t = state(item("a"))
        device.installed.clear()
        identityRunner(device) { throw IllegalStateException("bad") }.run(t)
        assertEquals(listOf("a.apk"), device.installed)
    }

    @Test
    fun aFailedUpToDateCheckFallsBackToInstalling() = runBlocking {
        val device = FakeDevice().apply { upToDateThrows = AdbException.ConnectionFailed(ConnectException()) }
        val s = state(item("a"))
        runner(device, built("a")).run(s)
        assertEquals(listOf("a.apk"), device.installed)
        assertTrue(s.value.done)
    }

    @Test
    fun aBridgeIsStartedOnceAfterItsGrantsAndOtherItemsAreNot() = runBlocking {
        val device = FakeDevice()
        val s = state(item("shm-watch"), item("bridge-watch", required), item("alarm-fork"))
        runner(device, built("shm-watch", "bridge-watch", "alarm-fork")).run(s)
        assertEquals(listOf("$prefix.bridge-watch" to "$prefix.shmbridge.START"), device.started)
        assertEquals(listOf("$prefix.bridge-watch"), device.grantCalls.map { it.first })
        assertTrue(s.value.done)
    }

    @Test
    fun theStartCarriesTheCatalogueSwitchValues() = runBlocking {
        val cat = io.openshm.patcher.data.AppCatalogue.current
        for ((skipped, expected) in listOf(setOf("alarm") to false, emptySet<String>() to true)) {
            val device = FakeDevice()
            val extras = { out: OutputApp -> cat.startSwitches(out, 34, skipped) }
            WatchInstallRunner(device, { built("bridge-watch") }, { prefix }, { locked++ }, { logged += it },
                startExtras = extras).run(state(item("bridge-watch")))
            assertEquals(listOf(mapOf("alarms" to expected)), device.startedExtras)
        }
    }

    @Test
    fun theSwitchStaysOnWhereTheForkIsNotOffered() {
        val cat = io.openshm.patcher.data.AppCatalogue.current
        val bridgeOut = cat.output("bridge-watch")
        assertEquals(mapOf("alarms" to false), cat.startSwitches(bridgeOut, 34, setOf("alarm")))
        assertEquals(mapOf("alarms" to true), cat.startSwitches(bridgeOut, 33, setOf("alarm")))
        assertEquals(mapOf("alarms" to true), cat.startSwitches(bridgeOut, 34, emptySet()))
        assertEquals(emptyMap<String, Boolean>(), cat.startSwitches(cat.output("bridge-phone"), 34, setOf("alarm")))
    }

    private val bridge get() = "$prefix.bridge-watch"
    private val mac = "B8:34:46:0D:88:F4"

    private fun bridgeRun(device: FakeDevice): MutableStateFlow<InstallUiState> {
        val s = state(item("bridge-watch"))
        runBlocking { runner(device, built("bridge-watch")).run(s) }
        return s
    }

    @Test
    fun theBridgeShowsAsRunningWhileItIsLinkedToThePhone() {
        val s = state(item("bridge-watch"))
        val seen = mutableListOf<CheckStatus>()
        val device = FakeDevice().apply {
            macs = listOf(null, mac)
            onMac = { seen += s.value.items.single().status }
        }
        runBlocking { runner(device, built("bridge-watch")).run(s) }
        assertEquals(listOf(CheckStatus.Running, CheckStatus.Running), seen)
        assertEquals(CheckStatus.Passed, s.value.items.single().status)
        assertTrue(s.value.done)
    }

    @Test
    fun theBridgeIsAssociatedWhenThePhoneMacAppearsAndStartedAgain() {
        val device = FakeDevice().apply { macs = listOf(null, null, mac.lowercase()) }
        val s = bridgeRun(device)
        assertTrue(s.value.done)
        assertEquals(listOf("associate:$bridge:$mac"), device.companionCalls)
        assertEquals(listOf(bridge to "$prefix.shmbridge.START", bridge to "$prefix.shmbridge.START"), device.started)
        assertEquals(listOf(2000L, 2000L, 5000L), pauses)
        assertEquals(1, device.dozeReads)
    }

    @Test
    fun withoutAPhoneMacNothingIsAssociatedAndTheRunPasses() {
        val device = FakeDevice()
        val s = bridgeRun(device)
        assertTrue(s.value.done)
        assertNull(s.value.errorRes)
        assertTrue(device.companionCalls.isEmpty())
        assertEquals(1, device.started.size)
        assertEquals(0, device.dozeReads)
        assertEquals(10, pauses.size)
        assertEquals(20_000L, pauses.sum())
    }

    @Test
    fun pollingUsesVirtualTime() = kotlinx.coroutines.test.runTest {
        val device = FakeDevice()
        val s = state(item("bridge-watch"))
        WatchInstallRunner(device, { built("bridge-watch") }, { prefix }, { locked++ }, { logged += it }).run(s)
        assertEquals(20_000L, testScheduler.currentTime)
        assertTrue(s.value.done)
    }

    @Test
    fun anExistingExactAssociationIsLeftAlone() {
        val device = FakeDevice().apply {
            macs = listOf(mac)
            associations += CompanionAssociation(bridge, mac)
        }
        bridgeRun(device)
        assertTrue(device.companionCalls.isEmpty())
        assertEquals(1, device.started.size)
    }

    @Test
    fun aDozeExemptionDroppedAfterTheUpdateOfAnAssociatedBridgeIsRestored() {
        val device = FakeDevice().apply {
            macs = listOf(mac)
            associations += CompanionAssociation(bridge, mac)
            dozeExempt = listOf(false, true)
        }
        val s = bridgeRun(device)
        assertTrue(s.value.done)
        val restores = device.grantCalls
        assertEquals(listOf(bridge to listOf<AdbGrant>(AdbGrant.DeviceIdleWhitelist())), restores)
        assertEquals(2, device.dozeReads)
        assertEquals(listOf(5000L, 5000L), pauses)
        assertEquals(1, device.started.size)
    }

    @Test
    fun aDozeExemptionThatKeepsDisappearingStopsAfterThreeTries() {
        val device = FakeDevice().apply {
            macs = listOf(mac)
            associations += CompanionAssociation(bridge, mac)
            dozeExempt = listOf(false)
        }
        val s = bridgeRun(device)
        assertTrue(s.value.done)
        assertNull(s.value.errorRes)
        assertEquals(3, device.grantCalls.size)
        assertEquals(3, device.dozeReads)
    }

    @Test
    fun anUnreadableDozeListIsLeftAlone() {
        val device = FakeDevice().apply {
            macs = listOf(mac)
            associations += CompanionAssociation(bridge, mac)
            dozeExempt = listOf(null)
        }
        bridgeRun(device)
        assertTrue(device.grantCalls.isEmpty())
        assertEquals(1, device.dozeReads)
    }

    @Test
    fun anAssociationWithAnOldPhoneIsReplaced() {
        val device = FakeDevice().apply {
            macs = listOf(mac)
            associations += CompanionAssociation(bridge, "11:22:33:44:55:66")
            associations += CompanionAssociation("other.pkg.x", "11:22:33:44:55:66")
        }
        bridgeRun(device)
        assertEquals(listOf("disassociate:$bridge:11:22:33:44:55:66", "associate:$bridge:$mac"), device.companionCalls)
        assertEquals(2, device.started.size)
        assertTrue(CompanionAssociation("other.pkg.x", "11:22:33:44:55:66") in device.associations)
    }

    @Test
    fun aFailingAssociationIsLoggedAndTheRunStillPasses() {
        val device = FakeDevice().apply {
            macs = listOf(mac)
            associateThrows = UnsupportedOperationException("no")
        }
        val s = bridgeRun(device)
        assertTrue(s.value.done)
        assertNull(s.value.errorRes)
        assertEquals(1, device.started.size)
        assertEquals(1, logged.size)
    }

    @Test
    fun theBridgesArePairedBeforeTheCompanionLinkAndAFailureOnlyLeavesANote() {
        val device = FakeDevice().apply { macs = listOf(mac) }
        val phone = object : PhoneBridgeLink {
            override fun status(): BridgeStatus = BridgeStatus.Reading(serviceRunning = true, linkUp = false, hello = false, proto = 2)
            override fun call(method: String, arg: String?): Map<String, String>? = error("not reached")
        }
        val s = state(item("bridge-watch"))
        val runner = WatchInstallRunner(device, { built("bridge-watch") }, { prefix }, { locked++ }, { logged += it }, { pauses += it }, phoneBridge = { phone })
        runBlocking { runner.run(s) }
        assertTrue(s.value.done)
        assertNull(s.value.errorRes)
        // This fake watch has no protocol 2 status: linking fails, the companion link still runs.
        assertEquals(R.string.bridge_link_notice_failed, s.value.bridgeNotice)
        assertTrue(logged.first().startsWith("bridge link:"))
        assertTrue(device.companionCalls.any { it.startsWith("associate:") })
    }

    @Test
    fun aWatchOnlySetupShowsNoBridgeNote() {
        val s = bridgeRun(FakeDevice().apply { macs = listOf(mac) })
        assertNull(s.value.bridgeNotice)
    }

    @Test
    fun otherItemsAndFailedGrantsNeverGetTheCompanionStep() {
        val device = FakeDevice().apply { macs = listOf(mac) }
        val s = state(item("shm-watch"), item("alarm-fork"))
        runBlocking { runner(device, built("shm-watch", "alarm-fork")).run(s) }
        assertEquals(0, device.macPolls)
        assertTrue(device.companionCalls.isEmpty())
    }

    @Test
    fun aFailedStartRequestIsLoggedAndDoesNotStopTheRun() = runBlocking {
        val device = FakeDevice().apply { startThrows = AdbException.ConnectionFailed(ConnectException()) }
        val s = state(item("bridge-watch"), item("alarm-fork"))
        runner(device, built("bridge-watch", "alarm-fork")).run(s)
        assertEquals(listOf("bridge-watch.apk", "alarm-fork.apk"), device.installed)
        assertNull(s.value.errorRes)
        assertTrue(s.value.done)
        assertEquals(1, logged.size)
    }

    @Test
    fun aFailedRequiredGrantDoesNotStartTheBridge() = runBlocking {
        val device = FakeDevice().apply { failGrant = { it is AdbGrant.Permission } }
        val s = state(item("bridge-watch", required))
        runner(device, built("bridge-watch")).run(s)
        assertTrue(device.started.isEmpty())
    }

    @Test
    fun missingOutdatedOrChangedBuildsStopBeforeInstalling() = runBlocking {
        val cases = listOf(
            built("a", builtPrefix = "io.openshm.uffffff"), // other prefix
            built("zzz"), // no record for the output
            built("a").also { File(it.outputs.single().path).appendBytes(byteArrayOf(0)) }, // size changed
            null,
        )
        for (build in cases) {
            val device = FakeDevice()
            val s = state(item("a"))
            runner(device, build).run(s)
            assertEquals(R.string.install_error_build_missing, s.value.errorRes)
            assertTrue(device.installed.isEmpty())
            assertFalse(s.value.running)
        }
        assertEquals(0, locked)
    }

    @Test
    fun anInstallFailureStopsWithItsMessageAndLocksNothing() = runBlocking {
        val device = FakeDevice().apply {
            installFor = { InstallResult.Failure("INSTALL_FAILED_UPDATE_INCOMPATIBLE", "signatures do not match", InstallResult.Stage.COMMIT) }
        }
        val s = state(item("a"), item("b"))
        runner(device, built("a", "b")).run(s)
        assertEquals(listOf("a.apk"), device.installed)
        assertEquals(R.string.install_error_signature, s.value.errorRes)
        assertTrue(s.value.errorDetail!!.contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE"))
        assertEquals(CheckStatus.Failed, s.value.items[0].status)
        assertEquals(CheckStatus.Pending, s.value.items[1].status)
        assertEquals(0, locked)
    }

    @Test
    fun otherInstallFailuresUseTheGenericMessage() = runBlocking {
        val device = FakeDevice().apply { installFor = { InstallResult.Failure("INSTALL_FAILED_OLDER_SDK", "too old", InstallResult.Stage.COMMIT) } }
        val s = state(item("a"))
        runner(device, built("a")).run(s)
        assertEquals(R.string.install_error_failed, s.value.errorRes)
    }

    @Test
    fun aConnectionFailureReportsTheWatchUnreachable() = runBlocking {
        val device = FakeDevice().apply { installThrows = AdbException.ConnectionFailed(ConnectException()) }
        val s = state(item("a"))
        runner(device, built("a")).run(s)
        assertEquals(R.string.watch_error_unreachable, s.value.errorRes)
        assertEquals(CheckStatus.Failed, s.value.items[0].status)
        assertFalse(s.value.running)
    }

    @Test
    fun aFailedRequiredGrantStopsTheRun() = runBlocking {
        val device = FakeDevice().apply { failGrant = { it is AdbGrant.Permission } }
        val s = state(item("a", required, optionalGrant), item("b"))
        runner(device, built("a", "b")).run(s)
        assertEquals(listOf("a.apk"), device.installed)
        assertEquals(R.string.install_error_grant, s.value.errorRes)
        assertEquals(CheckStatus.Passed, s.value.items[0].status)
        assertEquals(CheckStatus.Failed, s.value.items[0].grants[0].status)
        assertEquals(CheckStatus.Pending, s.value.items[0].grants[1].status)
        assertFalse(s.value.done)
        assertEquals(1, locked)
    }

    @Test
    fun aFailedOptionalGrantIsAWarningAndTheRunContinues() = runBlocking {
        val device = FakeDevice().apply { failGrant = { it is AdbGrant.AppOp } }
        val s = state(item("a", required, optionalGrant), item("b"))
        runner(device, built("a", "b")).run(s)
        assertEquals(listOf("a.apk", "b.apk"), device.installed)
        assertEquals(CheckStatus.Passed, s.value.items[0].grants[0].status)
        assertEquals(CheckStatus.Warning, s.value.items[0].grants[1].status)
        assertNull(s.value.errorRes)
        assertTrue(s.value.done)
    }

    @Test
    fun anUnknownRequiredGrantKindFailsTheRunButAnOptionalOneDoesNot() = runBlocking {
        val unknown = grant(GrantKind.Permission, "x", engineGrant("teleport"))
        val unknownOptional = grant(GrantKind.Permission, "y", engineGrant("teleport", optional = true))
        val device = FakeDevice()
        val s = state(item("a", unknown))
        runner(device, built("a")).run(s)
        assertEquals(R.string.install_error_grant, s.value.errorRes)
        assertEquals(CheckStatus.Failed, s.value.items[0].grants[0].status)
        assertTrue(device.grantCalls.isEmpty())

        val s2 = state(item("a", unknownOptional, required))
        runner(device, built("a")).run(s2)
        assertNull(s2.value.errorRes)
        assertEquals(CheckStatus.Warning, s2.value.items[0].grants[0].status)
        assertEquals(CheckStatus.Passed, s2.value.items[0].grants[1].status)
    }

    @Test
    fun startingAgainResumesWithoutReinstallingOrRegrantingPassedWork() = runBlocking {
        val device = FakeDevice().apply { failGrant = { it is AdbGrant.Permission } }
        val s = state(item("a", required), item("b"))
        val build = built("a", "b")
        runner(device, build).run(s)
        assertEquals(listOf("a.apk"), device.installed)

        device.failGrant = { false }
        runner(device, build).run(s)
        assertEquals(listOf("a.apk", "b.apk"), device.installed) // a is not sent again
        assertEquals(2, device.grantCalls.size) // a's failed grant retried once more
        assertTrue(s.value.done)

        runner(device, build).run(s) // everything passed: nothing happens
        assertEquals(listOf("a.apk", "b.apk"), device.installed)
        assertEquals(2, device.grantCalls.size)
    }

    @Test
    fun aResumedRunOnlyChecksTheFilesStillNeeded() = runBlocking {
        val device = FakeDevice()
        val s = state(item("a", status = CheckStatus.Passed), item("b"))
        runner(device, built("b")).run(s)
        assertEquals(listOf("b.apk"), device.installed)
        assertNull(s.value.errorRes)
    }
}

class DisableStockRunTest {
    private fun app(pkg: String) = StockApp(Device.Watch, pkg, pkg, false, "")
    private fun state(vararg pkgs: String, selected: Boolean = true) =
        MutableStateFlow(DisableStockUiState(pkgs.map { StockAppChoice(app(it), selected) }))

    @Test
    fun installedAppsAreDisabledAndAbsentOnesSkipped() = runBlocking {
        val device = FakeDevice().apply { present += "p.one" }
        val s = state("p.one", "p.two")
        disableSelected(device, s)
        assertEquals(listOf("p.one"), device.disabled)
        assertEquals(listOf(StockOutcome.Disabled, StockOutcome.NotInstalled), s.value.choices.map { it.outcome })
        assertTrue(s.value.done)
        assertFalse(s.value.running)
    }

    @Test
    fun theProbeMarksAppsThatAreAlreadyOffOrAbsent() = runBlocking {
        val device = FakeDevice().apply {
            present += listOf("p.on", "p.off")
            off += "p.off"
        }
        val s = state("p.on", "p.off", "p.gone")
        probeStockApps(device, s)
        assertEquals(listOf(StockOutcome.None, StockOutcome.AlreadyOff, StockOutcome.NotInstalled), s.value.choices.map { it.outcome })
        assertEquals(listOf(true, false, false), s.value.choices.map { it.selected })
        assertEquals(1, s.value.selectedCount)
        assertFalse(s.value.nothingLeft)
    }

    @Test
    fun whenEveryAppIsAlreadyOffNothingIsLeft() = runBlocking {
        val device = FakeDevice().apply {
            present += "p.off"
            off += "p.off"
        }
        val s = state("p.off", "p.gone")
        probeStockApps(device, s)
        assertTrue(s.value.nothingLeft)
        assertEquals(0, s.value.selectedCount)
        assertTrue(device.disabled.isEmpty())
    }

    @Test
    fun anUnreachableWatchLeavesTheListAsItWas() = runBlocking {
        val device = FakeDevice().apply {
            present += "p.one"
            isDisabledThrows = AdbException.ConnectionFailed()
        }
        val s = state("p.one")
        probeStockApps(device, s)
        assertEquals(StockOutcome.None, s.value.choices.single().outcome)
        assertTrue(s.value.choices.single().selected)
        assertFalse(s.value.nothingLeft)
    }

    @Test
    fun unselectedAppsAreLeftAlone() = runBlocking {
        val device = FakeDevice().apply { present += "p.one" }
        val s = state("p.one", selected = false)
        disableSelected(device, s)
        assertTrue(device.disabled.isEmpty())
        assertEquals(StockOutcome.None, s.value.choices.single().outcome)
    }

    @Test
    fun aRefusedAppIsMarkedFailedAndTheStepIsNotDone() = runBlocking {
        val device = FakeDevice().apply {
            present += listOf("p.one", "p.two")
            disableThrows = { if (it == "p.one") AdbException.CommandFailed("pm", ShellResult(1, "", "no")) else null }
        }
        val s = state("p.one", "p.two")
        disableSelected(device, s)
        assertEquals(listOf("p.two"), device.disabled)
        assertEquals(StockOutcome.Failed, s.value.choices[0].outcome)
        assertFalse(s.value.done)
        assertNotNull(s.value.errorRes)
    }

    @Test
    fun aConnectionFailureStopsTheRun() = runBlocking {
        val device = FakeDevice().apply {
            present += listOf("p.one", "p.two")
            disableThrows = { AdbException.ConnectionFailed() }
        }
        val s = state("p.one", "p.two")
        disableSelected(device, s)
        assertEquals(R.string.watch_error_unreachable, s.value.errorRes)
        assertTrue(device.disabled.isEmpty())
        assertFalse(s.value.done)
        assertFalse(s.value.running)
    }
}

class WatchPairLogicTest {
    @Test
    fun addressesNeedAHostAndAPortInRange() {
        assertEquals("192.0.2.17" to 37115, parseAddress("192.0.2.17:37115"))
        assertEquals("watch.local" to 1, parseAddress(" watch.local:1 "))
        listOf("", "192.0.2.17", "192.0.2.17:", ":37115", "192.0.2.17:0", "192.0.2.17:70000", "a b:12").forEach { assertNull(it, parseAddress(it)) }
    }

    @Test
    fun theWatchIsTheFirstServiceThatIsNotThisPhone() {
        fun svc(host: String, port: Int) = AdbService("n$port", host, port, AdbServiceType.PAIRING)
        val own = { host: String -> host == "192.0.2.2" }
        assertNull(foundWatchAddress(emptyList(), own))
        assertNull(foundWatchAddress(listOf(svc("192.0.2.2", 1)), own))
        assertEquals("192.0.2.9:7", foundWatchAddress(listOf(svc("192.0.2.2", 1), svc("192.0.2.9", 7), svc("192.0.2.10", 8)), own))
    }

    private val found = WatchPairUiState(foundAddress = "192.0.2.9:37115", guideOpen = false)

    @Test
    fun manualAddressNeedsAValidHostAndPort() {
        val manual = WatchPairUiState(code = "123456").reduce(WatchPairEvent.ToggleManual)
        assertTrue(manual.manual && manual.entryVisible)
        assertFalse(manual.canPair)
        val typed = manual.reduce(WatchPairEvent.HostChanged(" 192.0.2.9 ")).reduce(WatchPairEvent.PortChanged("37a115"))
        assertEquals("192.0.2.9:37115", typed.address)
        assertTrue(typed.canPair)
        val badPort = typed.reduce(WatchPairEvent.PortChanged("70000"))
        assertTrue(badPort.portInvalid)
        assertFalse(badPort.canPair)
        val badHost = typed.reduce(WatchPairEvent.HostChanged("a b"))
        assertTrue(badHost.hostInvalid)
        assertFalse(badHost.canPair)
        assertFalse(typed.hostInvalid || typed.portInvalid)
        // Fields left empty are not an error yet, only not pairable.
        assertFalse(manual.hostInvalid || manual.portInvalid)
    }

    @Test
    fun manualModeIgnoresTheDiscoveredAddressAndGoingBackUsesIt() {
        val s = found.copy(code = "123456").reduce(WatchPairEvent.ToggleManual)
        assertFalse(s.canPair)
        assertTrue(s.reduce(WatchPairEvent.ToggleManual).canPair)
    }

    @Test
    fun theGuideClosesByItselfTheFirstTimeTheWatchIsFound() {
        val searching = WatchPairUiState()
        assertTrue(searching.guideOpen)
        assertFalse(searching.entryVisible)
        val seen = searching.reduce(WatchPairEvent.Discovered("192.0.2.9:37115"))
        assertFalse(seen.guideOpen)
        assertTrue(seen.entryVisible)
        // Reopened by the user, it stays open while the same watch is still announced.
        val reopened = seen.reduce(WatchPairEvent.ShowGuide)
        assertTrue(reopened.reduce(WatchPairEvent.Discovered("192.0.2.9:40000")).guideOpen)
        // The watch going away does not touch the guide; it closes again when it comes back.
        val gone = reopened.reduce(WatchPairEvent.Discovered(null))
        assertTrue(gone.guideOpen && gone.foundAddress == null)
        assertFalse(gone.reduce(WatchPairEvent.Discovered("192.0.2.9:1")).guideOpen)
    }

    @Test
    fun guideStepsStayInRange() {
        assertEquals(0, WatchPairUiState().reduce(WatchPairEvent.GuideStep(-3)).guideStep)
        assertEquals(WATCH_GUIDE_STEPS - 1, WatchPairUiState().reduce(WatchPairEvent.GuideStep(99)).guideStep)
        assertEquals(2, WatchPairUiState().reduce(WatchPairEvent.GuideStep(2)).guideStep)
        assertFalse(WatchPairUiState().reduce(WatchPairEvent.HideGuide).guideOpen)
    }

    @Test
    fun startingToPairKeepsTheCodeEntryButFreezesTheForm() {
        val ready = found.copy(code = "123456")
        assertTrue(ready.entryVisible)
        val pairing = ready.reduce(WatchPairEvent.Pair)
        assertTrue(pairing.pairing)
        // The field stays (read-only) so the focus and the keyboard are not lost.
        assertTrue(pairing.entryVisible)
        // Neither edits nor a second Pair nor discovery change anything while pairing.
        assertEquals(pairing, pairing.reduce(WatchPairEvent.CodeChanged("000000")))
        assertEquals(pairing, pairing.reduce(WatchPairEvent.Pair))
        assertEquals(pairing, pairing.reduce(WatchPairEvent.Discovered("192.0.2.1:2")))
        // A failure brings the entry back with its error.
        val failed = pairing.copy(pairing = false, errorRes = R.string.watchpair_error_wrong_code)
        assertTrue(failed.entryVisible)
        assertEquals("123456", failed.code)
    }

    @Test
    fun anIncompleteCodeDoesNotStartPairing() {
        assertEquals(found.copy(code = "123"), found.copy(code = "123").reduce(WatchPairEvent.Pair))
    }

    @Test
    fun pairingFailuresMapToTheirMessages() {
        fun res(r: PairingFailure) = pairErrorRes(AdbException.Pairing(r))
        assertEquals(R.string.watchpair_error_wrong_code, res(PairingFailure.WRONG_CODE))
        assertEquals(R.string.watchpair_error_timeout, res(PairingFailure.TIMEOUT))
        assertEquals(R.string.watchpair_error_network, res(PairingFailure.NETWORK))
        assertEquals(R.string.watchpair_error_other, res(PairingFailure.UNKNOWN))
        assertEquals(R.string.watchpair_error_restart, pairErrorRes(AdbException.RestartRequired()))
        assertEquals(R.string.watchpair_error_other, pairErrorRes(RuntimeException()))
    }
}
