package io.openshm.patcher

import io.openshm.patcher.adb.InstallResult
import io.openshm.patcher.build.BuiltBuild
import io.openshm.patcher.build.BuiltRecord
import io.openshm.patcher.data.Grant
import io.openshm.patcher.data.GrantKind
import io.openshm.patcher.data.InstallConsent
import io.openshm.patcher.data.LoadedCatalogue
import io.openshm.patcher.data.MemoryAppliedGrants
import io.openshm.patcher.data.MemoryConsent
import io.openshm.patcher.data.PrefsAppliedGrants
import io.openshm.patcher.device.PackageKind
import io.openshm.patcher.device.PhoneGrants
import io.openshm.patcher.device.PhoneInstaller
import io.openshm.patcher.device.PhoneProbe
import io.openshm.patcher.device.UninstallResult
import io.openshm.patcher.engine.Catalogue
import io.openshm.patcher.ui.components.CheckStatus
import io.openshm.patcher.ui.screens.install.GrantRow
import io.openshm.patcher.ui.screens.install.InstallItem
import io.openshm.patcher.ui.screens.install.InstallUiState
import io.openshm.patcher.ui.screens.install.PhoneInstallRunner
import io.openshm.patcher.ui.screens.install.SignerMatch
import io.openshm.patcher.ui.screens.install.allowGrantAgain
import io.openshm.patcher.ui.screens.install.consentItems
import io.openshm.patcher.ui.screens.install.grantKey
import io.openshm.patcher.ui.screens.install.installFooterAuto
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
import java.io.File
import java.io.IOException
import java.nio.file.Files
import io.openshm.patcher.engine.Grant as EngineGrant

/**
 * A phone that behaves like the package manager for one install lifecycle: an update must carry the same
 * signer and a version code that is not lower, keeps the app's data and the grants it still declares, and
 * a fresh install starts with no data and no grants. The user grants and revokes through [grant]/[revoke].
 */
private class StatefulPhone : PhoneInstaller, PhoneProbe {
    class Installed(val signer: String, var versionCode: Int, val data: MutableMap<String, String> = mutableMapOf(), val granted: MutableSet<String> = mutableSetOf())

    val packages = mutableMapOf<String, Installed>()

    /** What the next APK of each package is: its signer, version code and declared grants. */
    var apkSigner = "ours"
    var apkVersion = 1
    var declared = setOf("p.A", "B")

    var abortNext = false
    var throwOnInstall: (String) -> IOException? = { null }
    val sent = mutableListOf<String>()
    val uninstalled = mutableListOf<String>()

    override fun canInstallPackages() = true
    override fun isUpToDate(apk: File, packageName: String) = packages[packageName]?.versionCode == apkVersion && packages[packageName]?.signer == apkSigner

    override suspend fun install(apk: File, packageName: String, onProgress: (Float) -> Unit): InstallResult {
        throwOnInstall(packageName)?.let { throw it }
        sent += packageName
        if (abortNext) {
            abortNext = false
            return InstallResult.Failure("STATUS_FAILURE_ABORTED", "", InstallResult.Stage.COMMIT)
        }
        val current = packages[packageName]
        return when {
            current == null -> {
                packages[packageName] = Installed(apkSigner, apkVersion)
                InstallResult.Success(1)
            }
            current.signer != apkSigner ->
                InstallResult.Failure("INSTALL_FAILED_UPDATE_INCOMPATIBLE", "Existing package signatures do not match", InstallResult.Stage.COMMIT)
            current.versionCode > apkVersion ->
                InstallResult.Failure("INSTALL_FAILED_VERSION_DOWNGRADE", "downgrade", InstallResult.Stage.COMMIT)
            else -> {
                current.versionCode = apkVersion
                current.granted.retainAll(declared) // a grant the new APK no longer declares is gone; new ones start off
                InstallResult.Success(2)
            }
        }
    }

    override fun packageKind(packageName: String) = if (packageName in packages) PackageKind.User else PackageKind.Missing
    override fun startBridge(packageName: String, receiver: String, action: String) = Unit

    override suspend fun uninstall(packageName: String): UninstallResult {
        uninstalled += packageName
        packages.remove(packageName)
        return UninstallResult.Success
    }

    fun grant(pkg: String, name: String) { packages.getValue(pkg).granted += name }
    fun revoke(pkg: String, name: String) { packages.getValue(pkg).granted -= name }

    override fun permissionGranted(pkg: String, permission: String) = packages[pkg]?.granted?.contains(permission) == true
    override fun appOpAllowed(pkg: String, op: String): Boolean? = packages[pkg]?.granted?.contains(op) == true
    override fun listenerEnabled(pkg: String, component: String) = false
}

class InstallLifecycleTest {
    private lateinit var dir: File
    private val prefix = "io.openshm.u123456"
    private val phone = StatefulPhone()
    private val applied = MemoryAppliedGrants()
    private val logged = mutableListOf<String>()
    private val pkg = "$prefix.shmbridge.phone"

    private val required = Grant(GrantKind.Permission, "A", engine = EngineGrant("permission", mapOf("name" to "p.A"), false, null))
    private val optional = Grant(GrantKind.AppOp, "B", optional = true, engine = EngineGrant("appop", mapOf("op" to "B"), true, null))

    @Before fun setUp() {
        dir = Files.createTempDirectory("install-lifecycle").toFile()
        io.openshm.patcher.data.AppCatalogue.install(TestCatalogue.load())
    }

    @After fun tearDown() {
        dir.deleteRecursively()
        InstallConsent.reset(null)
    }

    private fun built() = BuiltBuild(
        "k", prefix, 1, 0,
        listOf(File(dir, "bridge-phone.apk").apply { writeBytes(ByteArray(8) { 1 }) }.let { BuiltRecord("bridge-phone", it.path, it.length(), "00") }),
    )

    private fun state() = MutableStateFlow(
        InstallUiState(listOf(InstallItem("bridge-phone", "Bridge", pkg, CheckStatus.Pending, listOf(GrantRow(required, CheckStatus.Pending, manual = true), GrantRow(optional, CheckStatus.Pending, manual = true))))),
    )

    private fun runner(build: BuiltBuild? = built()) = PhoneInstallRunner(
        phone, PhoneGrants(phone), { build }, { prefix }, {}, { logged += it },
        applied = applied,
        signerCheck = { p -> phone.packages[p]?.let { if (it.signer == "ours") SignerMatch.Ours else SignerMatch.Foreign } ?: SignerMatch.Unknown },
    )

    private fun rows(s: MutableStateFlow<InstallUiState>) = s.value.items.single().grants

    @Test
    fun initialInstallThenTheUserGrantsAndTheGrantsAreRecorded() = runBlocking {
        val s = state()
        val r = runner()
        r.run(s)
        assertEquals(CheckStatus.Passed, s.value.items.single().status)
        assertEquals(1, phone.packages.getValue(pkg).versionCode)
        assertEquals(CheckStatus.Pending, rows(s)[0].status)
        assertEquals(CheckStatus.Warning, rows(s)[1].status) // optional, not given: never a failure
        assertNull(s.value.errorRes)
        phone.grant(pkg, "p.A")
        r.refresh(s)
        assertEquals(CheckStatus.Passed, rows(s)[0].status)
        assertEquals(setOf(grantKey(required)), applied.applied("bridge-phone"))
    }

    @Test
    fun anOrdinaryUpdateKeepsTheDataAndTheGrants() = runBlocking {
        val r = runner()
        r.run(state())
        phone.packages.getValue(pkg).data["paired"] = "yes"
        phone.grant(pkg, "p.A")
        phone.grant(pkg, "B")
        r.refresh(state().also { r.run(it) })

        phone.apkVersion = 2
        val s = state()
        runner().run(s)
        assertEquals(2, phone.packages.getValue(pkg).versionCode)
        assertEquals("yes", phone.packages.getValue(pkg).data["paired"])
        assertEquals(listOf(CheckStatus.Passed, CheckStatus.Passed), rows(s).map { it.status })
        assertTrue(rows(s).none { it.revoked })
        assertTrue(phone.uninstalled.isEmpty())
    }

    private fun catalogueWithExtraPhonePermission(): LoadedCatalogue {
        val text = TestCatalogue.bytes.decodeToString()
        val anchor = "\"bridge-phone\": ["
        val i = text.lastIndexOf(anchor) + anchor.length
        val extra = "\n      {\"kind\": \"permission\", \"name\": \"android.permission.CAMERA\"},"
        return LoadedCatalogue(Catalogue.parse(text.substring(0, i) + extra + text.substring(i)), TestCatalogue.locales)
    }

    @Test
    fun anUpdateWithoutNewPrivilegesNeedsNoReviewButOneWithAnExtraPermissionDoes() {
        InstallConsent.reset(MemoryConsent())
        val catalogue = TestCatalogue.load()
        val outs = listOf(catalogue.output("bridge-phone"))
        InstallConsent.confirm(consentItems(catalogue, outs, prefix, emptySet()))

        // Same catalogue, a newer build: the stored consent still covers it, so the run may start by itself.
        val sameAgain = consentItems(catalogue, outs, prefix, emptySet())
        assertTrue(InstallConsent.covers(sameAgain))
        assertTrue(installFooterAuto(state().value.copy(consentCovered = true), phone = false))

        // The new catalogue asks for one more permission: back to the review, and nothing starts by itself.
        val extended = catalogueWithExtraPhonePermission()
        val withExtra = consentItems(extended, listOf(extended.output("bridge-phone")), prefix, emptySet())
        assertFalse(InstallConsent.covers(withExtra))
        assertEquals(setOf("grant:bridge-phone:permission|name=android.permission.CAMERA"), InstallConsent.record.value!!.newIn(withExtra))
        assertFalse(installFooterAuto(state().value.copy(consentCovered = false), phone = false))
    }

    @Test
    fun aGrantTheUserTurnedOffStaysOffAcrossRunsUntilAllowedAgain() = runBlocking {
        val r = runner()
        val s = state()
        r.run(s)
        phone.grant(pkg, "p.A")
        r.refresh(s)
        phone.revoke(pkg, "p.A")
        r.refresh(s)
        assertTrue(rows(s)[0].revoked)
        assertEquals(CheckStatus.Warning, rows(s)[0].status)

        // An update run: still turned off by the user, never shown as a pending step again.
        phone.apkVersion = 2
        val s2 = state()
        runner().run(s2)
        assertTrue(rows(s2)[0].revoked)
        assertTrue(s2.value.done)

        assertEquals(0, allowGrantAgain(s2, "bridge-phone", "A", applied))
        assertFalse(rows(s2)[0].revoked)
        assertTrue(applied.applied("bridge-phone").isEmpty())
    }

    @Test
    fun aCopyAnotherKeySignedIsOfferedForReplacementAndItsRecordsAreForgotten() = runBlocking {
        phone.packages[pkg] = StatefulPhone.Installed("theirs", 5, granted = mutableSetOf("p.A"))
        applied.record("bridge-phone", setOf(grantKey(required)))
        val s = state()
        val r = runner()
        r.run(s)
        assertNotNull(s.value.conflict)
        assertEquals(CheckStatus.Failed, s.value.items.single().status)
        assertTrue(phone.uninstalled.isEmpty()) // nothing removed without the user's confirmation
        assertEquals("theirs", phone.packages.getValue(pkg).signer)

        r.reinstall(s)
        assertEquals(listOf(pkg), phone.uninstalled)
        assertEquals("ours", phone.packages.getValue(pkg).signer)
        assertEquals(CheckStatus.Passed, s.value.items.single().status)
        // The old copy's grants went with it: a missing grant is now just pending, not "turned off by you".
        assertFalse(rows(s)[0].revoked)
        assertEquals(CheckStatus.Pending, rows(s)[0].status)
    }

    @Test
    fun aDowngradeIsRefusedWithoutRemovingAnything() = runBlocking {
        phone.packages[pkg] = StatefulPhone.Installed("ours", 9)
        val s = state()
        runner().run(s)
        assertFalse(s.value.done)
        assertNull(s.value.conflict)
        assertEquals(9, phone.packages.getValue(pkg).versionCode)
        assertTrue(phone.uninstalled.isEmpty())
    }

    @Test
    fun cancellingTheSystemDialogLeavesThePhoneAsItWasAndCanBeRetried() = runBlocking {
        phone.packages[pkg] = StatefulPhone.Installed("ours", 1, data = mutableMapOf("k" to "v"))
        phone.apkVersion = 2
        phone.abortNext = true
        val s = state()
        val r = runner()
        r.run(s)
        assertEquals(CheckStatus.Failed, s.value.items.single().status)
        assertEquals("STATUS_FAILURE_ABORTED", s.value.errorDetail)
        assertEquals(1, phone.packages.getValue(pkg).versionCode)
        r.run(s)
        assertEquals(CheckStatus.Passed, s.value.items.single().status)
        assertEquals(2, phone.packages.getValue(pkg).versionCode)
        assertEquals("v", phone.packages.getValue(pkg).data["k"])
    }

    @Test
    fun anInterruptedRunRecoversOnTheNextRun() = runBlocking {
        var failures = 1
        phone.throwOnInstall = { if (failures-- > 0) IOException("connection reset") else null }
        val s = state()
        val r = runner()
        r.run(s)
        assertFalse(s.value.done)
        assertFalse(s.value.running)
        assertTrue(phone.packages.isEmpty())
        r.run(s)
        assertEquals(CheckStatus.Passed, s.value.items.single().status)
        assertEquals(listOf(pkg), phone.sent)
    }

    @Test
    fun theRunnerItselfRefusesToInstallOrGrantWithoutCoveringConsent() = runBlocking {
        val r = PhoneInstallRunner(phone, PhoneGrants(phone), { built() }, { prefix }, {}, applied = applied, consented = { false })
        val s = state().apply { value = value.copy(consentCovered = true) }
        r.run(s)
        r.reinstall(s)
        var applyCalls = 0
        assertFalse(r.grantWithAdb(s) { _, _ -> applyCalls++; io.openshm.patcher.adb.GrantReport(emptyList()) })
        assertTrue(phone.sent.isEmpty())
        assertEquals(0, applyCalls)
        assertFalse(s.value.consentCovered)
    }

    @Test
    fun theRecordsOfAnEarlierVersionStillLoad() {
        // What an earlier run stored: the same preferences file, read by a new process.
        val prefs = MemoryPrefs(mapOf("bridge-phone" to setOf(grantKey(required))))
        assertEquals(setOf(grantKey(required)), PrefsAppliedGrants(prefs).applied("bridge-phone"))
    }
}
