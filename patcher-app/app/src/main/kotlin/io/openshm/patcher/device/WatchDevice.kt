package io.openshm.patcher.device

import io.openshm.patcher.adb.AdbException
import io.openshm.patcher.adb.AdbInstaller
import io.openshm.patcher.adb.ApkSource
import io.openshm.patcher.adb.BridgeLinkCommands
import io.openshm.patcher.adb.BridgeIdentity
import io.openshm.patcher.adb.BridgeLinkInfo
import io.openshm.patcher.adb.BridgeStart
import io.openshm.patcher.adb.CompanionAssociation
import io.openshm.patcher.adb.CompanionCommands
import io.openshm.patcher.adb.Grant as AdbGrant
import io.openshm.patcher.adb.GrantApplier
import io.openshm.patcher.adb.GrantCheck
import io.openshm.patcher.adb.GrantChecker
import io.openshm.patcher.adb.GrantReadback
import io.openshm.patcher.adb.GrantReport
import io.openshm.patcher.adb.GrantTarget
import io.openshm.patcher.adb.InstallResult
import io.openshm.patcher.adb.PmParsers
import io.openshm.patcher.adb.RemotePackages
import io.openshm.patcher.build.BuildRunner
import io.openshm.patcher.ui.screens.selftest.SelfTestParsers
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What the watch screens need from the watch; the real one runs over ADB, tests use fakes. Failures are [AdbException]s. */
interface WatchDevice {
    /** Runs [block] with the watch kept awake (a no-op by default); never changes the outcome of [block]. */
    suspend fun <T> stayAwake(block: suspend () -> T): T = block()

    suspend fun install(apk: File, onProgress: (Float) -> Unit): InstallResult

    /**
     * True when [pkg] is installed on the watch from exactly [apk] (same bytes), so sending it again
     * over the watch's slow Wi-Fi would change nothing. False when unsure.
     */
    suspend fun isUpToDate(pkg: String, apk: File): Boolean = false
    suspend fun applyGrants(pkg: String, grants: List<AdbGrant>): GrantReport
    suspend fun isInstalled(pkg: String): Boolean

    /**
     * Sends the bridge [pkg] its START broadcast (clears the stopped state, starts its service).
     * [extras] are boolean intent extras of the broadcast. Failures are [AdbException]s or [IOException]s.
     */
    suspend fun startBridge(pkg: String, receiver: String, action: String, extras: Map<String, Boolean> = emptyMap())

    /** `pm disable-user`; never uninstalls. */
    suspend fun disable(pkg: String)

    /** True when [pkg] is installed but turned off (`pm list packages -d`). */
    suspend fun isDisabled(pkg: String): Boolean = false

    /** Whether [pkg] is installed on the watch, and if so whether it is a system package. */
    suspend fun packageKind(pkg: String): PackageKind

    /**
     * `pm uninstall --user 0` (data is removed, by design). Only called after the user confirmed it
     * for a package of the current build; the install screens never remove anything otherwise.
     */
    suspend fun uninstall(pkg: String): UninstallResult

    /**
     * `pm uninstall -k --user 0`: removes the package but keeps its data and grants, so installing the same
     * package again restores it. The watch's Wear Data Layer forgets what the app published; the self-test's
     * reinstall fix is the only caller.
     */
    suspend fun uninstallKeepData(pkg: String): UninstallResult {
        throw UnsupportedOperationException("uninstallKeepData is not supported")
    }

    /** `pm enable`: turns [pkg] back on after [disable]. The revert is the only caller. */
    suspend fun enable(pkg: String) {
        throw UnsupportedOperationException("enable is not supported")
    }

    /** The value of the secure setting [key] (`settings get secure`), or null when it is unset. */
    suspend fun secureSetting(key: String): String? = null

    /** `settings put secure [key] [value]`. The revert is the only caller. */
    suspend fun putSecureSetting(key: String, value: String) {
        throw UnsupportedOperationException("putSecureSetting is not supported")
    }

    /** The value of the global setting [key] (`settings get global`), or null when it is unset. */
    suspend fun globalSetting(key: String): String? = null

    /** `settings put global [key] '[value]'`. The revert is the only caller. */
    suspend fun putGlobalSetting(key: String, value: String) {
        throw UnsupportedOperationException("putGlobalSetting is not supported")
    }

    /** `settings delete global [key]`. The revert is the only caller. */
    suspend fun deleteGlobalSetting(key: String) {
        throw UnsupportedOperationException("deleteGlobalSetting is not supported")
    }

    /** Every package installed on the watch (`pm list packages`). */
    suspend fun listPackages(): List<String> = emptyList()

    /** The phone's Bluetooth MAC as the bridge [pkg] recorded it (its link provider), or null when unknown or the bridge is older. */
    suspend fun phoneMac(pkg: String): String? = null

    /** The watch's Companion Device Manager associations (user 0). */
    suspend fun companionAssociations(): List<CompanionAssociation> = emptyList()

    /** Associates [pkg] with the device at [mac] in the watch's Companion Device Manager. */
    suspend fun associateCompanion(pkg: String, mac: String) {
        throw UnsupportedOperationException("associateCompanion is not supported")
    }

    /** Removes the association of [pkg] with [mac]. */
    suspend fun disassociateCompanion(pkg: String, mac: String) {
        throw UnsupportedOperationException("disassociateCompanion is not supported")
    }

    /** True when [pkg] is on the watch's Doze allow-list, null when that cannot be read. */
    suspend fun isDozeExempt(pkg: String): Boolean? = null

    /**
     * Reads back [grants] of [pkg] (the self-test's [GrantChecker]), in order; null when this device cannot
     * read them. The install reads them before applying, so granted ones are not sent again and ones the
     * user turned off stay off.
     */
    suspend fun checkGrants(pkg: String, grants: List<AdbGrant>): List<GrantCheck>? = null

    /**
     * The short signer digests `dumpsys package` prints for [pkg] (see `parseSignatureHashes`), or null
     * when they cannot be read. Only a package whose digest matches our key is ever removed as a leftover.
     */
    suspend fun signatureHashes(pkg: String): Set<String>? = null

    /** The versionCode of the installed [pkg], or null when it is missing or cannot be read. */
    suspend fun installedVersionCode(pkg: String): Long? = null

    /** The watch bridge's link facts (identity key, pin, link state), or null when its provider does not answer. */
    suspend fun bridgeLinkInfo(pkg: String): BridgeLinkInfo? = null

    /** The watch bridge's own identity key from its `identity` call (fingerprint checked), or null when unreadable. */
    suspend fun bridgeIdentity(pkg: String): BridgeIdentity? = null

    /** Pins the phone bridge's public key [phoneKey] (base64url) on the watch bridge [pkg]; true when it answered ok. */
    suspend fun associateBridgePeer(pkg: String, phoneKey: String): Boolean {
        throw UnsupportedOperationException("associateBridgePeer is not supported")
    }

    /** Makes the watch bridge [pkg] forget its phone; true when it answered ok. */
    suspend fun revokeBridgePeer(pkg: String): Boolean {
        throw UnsupportedOperationException("revokeBridgePeer is not supported")
    }
}

/** [WatchDevice] over ADB. [link] is normally the flow's [WatchLeaseHolder]: the connection exists only for its lease. */
class AdbWatchDevice(private val link: WatchClientSource, private val awake: WatchAwake? = null) : WatchDevice {
    override suspend fun <T> stayAwake(block: suspend () -> T): T = if (awake != null) awake.around(block) else block()

    override suspend fun install(apk: File, onProgress: (Float) -> Unit): InstallResult {
        val source = ApkSource("base.apk", apk.length()) { apk.inputStream() }
        return AdbInstaller(link.client()).install(listOf(source)) { written, total ->
            onProgress(if (total > 0) written.toFloat() / total else 0f)
        }
    }

    override suspend fun isUpToDate(pkg: String, apk: File): Boolean {
        val adb = link.client()
        val paths = adb.shell("pm path ${io.openshm.patcher.adb.Names.requirePackage(pkg)}").takeIf { it.isSuccess }?.let { PmParsers.parsePaths(it.stdout) }.orEmpty()
        // A split install was not sent by us: send ours.
        val path = paths.singleOrNull()?.takeIf { SelfTestParsers.isSafePath(it) } ?: return false
        val remote = adb.shell("sha256sum $path", HASH_TIMEOUT_MS, io.openshm.patcher.adb.OpKind.Critical).takeIf { it.isSuccess }?.let { SelfTestParsers.sha256sum(it.stdout) }
            ?: return false
        return remote == withContext(Dispatchers.IO) { BuildRunner.sha256(apk) }
    }

    override suspend fun applyGrants(pkg: String, grants: List<AdbGrant>): GrantReport =
        GrantApplier(link.client(), GrantTarget.WATCH).apply(pkg, grants)

    override suspend fun isInstalled(pkg: String): Boolean = RemotePackages(link.client()).isInstalled(pkg)

    override suspend fun startBridge(pkg: String, receiver: String, action: String, extras: Map<String, Boolean>) {
        val command = BridgeStart.watchCommand(pkg, receiver, action, extras)
        link.client().shell(command).requireSuccess(command)
    }

    override suspend fun disable(pkg: String) {
        RemotePackages(link.client()).disableUser(pkg)
    }

    override suspend fun isDisabled(pkg: String): Boolean {
        val out = link.client().shell("pm list packages -d")
        return out.isSuccess && pkg in PmParsers.parsePackageList(out.stdout)
    }

    override suspend fun packageKind(pkg: String): PackageKind {
        val packages = RemotePackages(link.client())
        return when {
            !packages.isInstalled(pkg) -> PackageKind.Missing
            packages.isSystem(pkg) -> PackageKind.System
            else -> PackageKind.User
        }
    }

    override suspend fun uninstall(pkg: String): UninstallResult = uninstallResult(RemotePackages(link.client()).uninstall(pkg))

    override suspend fun uninstallKeepData(pkg: String): UninstallResult =
        uninstallResult(RemotePackages(link.client()).uninstall(pkg, keepData = true))

    private fun uninstallResult(result: io.openshm.patcher.adb.ShellResult): UninstallResult {
        return if (PmParsers.isSuccess(result)) {
            UninstallResult.Success
        } else {
            UninstallResult.Failure((result.stdout + "\n" + result.stderr).trim().lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: "exit code ${result.exitCode}")
        }
    }

    override suspend fun enable(pkg: String) {
        RemotePackages(link.client()).enable(pkg)
    }

    override suspend fun secureSetting(key: String): String? {
        val command = "settings get secure ${requireSettingKey(key)}"
        val out = link.client().shell(command).requireSuccess(command).stdout.trim()
        return out.takeIf { it.isNotEmpty() && it != "null" }
    }

    override suspend fun putSecureSetting(key: String, value: String) {
        require(value.matches(SETTING_VALUE)) { "Not a valid setting value" }
        val command = "settings put secure ${requireSettingKey(key)} $value"
        link.client().shell(command).requireSuccess(command)
    }

    override suspend fun globalSetting(key: String): String? {
        val command = "settings get global ${requireSettingKey(key)}"
        val out = link.client().shell(command).requireSuccess(command).stdout.trim()
        return out.takeIf { it.isNotEmpty() && it != "null" }
    }

    override suspend fun putGlobalSetting(key: String, value: String) {
        require(value.isNotEmpty() && value.none { it == '\'' || it.isISOControl() }) { "Not a valid setting value" }
        val command = "settings put global ${requireSettingKey(key)} '$value'"
        link.client().shell(command).requireSuccess(command)
    }

    override suspend fun deleteGlobalSetting(key: String) {
        val command = "settings delete global ${requireSettingKey(key)}"
        link.client().shell(command).requireSuccess(command)
    }

    override suspend fun listPackages(): List<String> = RemotePackages(link.client()).listPackages()

    override suspend fun phoneMac(pkg: String): String? {
        val out = link.client().shell(CompanionCommands.linkInfoCommand(pkg))
        return if (out.isSuccess) CompanionCommands.parsePhoneMac(out.stdout) else null
    }

    override suspend fun companionAssociations(): List<CompanionAssociation> =
        CompanionCommands.parseAssociations(link.client().shell(CompanionCommands.LIST_COMMAND).requireSuccess(CompanionCommands.LIST_COMMAND).stdout)

    override suspend fun associateCompanion(pkg: String, mac: String) {
        val command = CompanionCommands.associateCommand(pkg, mac)
        link.client().shell(command).requireSuccess(command)
    }

    override suspend fun disassociateCompanion(pkg: String, mac: String) {
        val command = CompanionCommands.disassociateCommand(pkg, mac)
        link.client().shell(command).requireSuccess(command)
    }

    override suspend fun checkGrants(pkg: String, grants: List<AdbGrant>): List<GrantCheck> =
        GrantChecker(link.client()).check(pkg, grants)

    override suspend fun signatureHashes(pkg: String): Set<String>? {
        require(pkg.matches(PACKAGE)) { "Not a valid package name" }
        val out = link.client().shell("dumpsys package $pkg")
        return if (out.isSuccess) io.openshm.patcher.ui.screens.install.parseSignatureHashes(out.stdout, pkg) else null
    }

    override suspend fun installedVersionCode(pkg: String): Long? = RemotePackages(link.client()).versionOf(pkg)?.versionCode

    override suspend fun isDozeExempt(pkg: String): Boolean? {
        val out = link.client().shell("dumpsys deviceidle whitelist")
        return if (out.isSuccess) GrantReadback.deviceIdleWhitelisted(out.stdout, pkg) else null
    }

    override suspend fun bridgeLinkInfo(pkg: String): BridgeLinkInfo? {
        val out = link.client().shell(CompanionCommands.linkInfoCommand(pkg))
        return if (out.isSuccess) BridgeLinkCommands.parseLinkInfo(out.stdout) else null
    }

    override suspend fun bridgeIdentity(pkg: String): BridgeIdentity? {
        val out = link.client().shell(BridgeLinkCommands.identityCommand(pkg))
        return if (out.isSuccess) BridgeLinkCommands.parseIdentity(out.stdout) else null
    }

    override suspend fun associateBridgePeer(pkg: String, phoneKey: String): Boolean {
        val out = link.client().shell(BridgeLinkCommands.associateCommand(pkg, phoneKey))
        return out.isSuccess && BridgeLinkCommands.callSucceeded(out.stdout)
    }

    override suspend fun revokeBridgePeer(pkg: String): Boolean {
        val out = link.client().shell(BridgeLinkCommands.revokeCommand(pkg))
        return out.isSuccess && BridgeLinkCommands.callSucceeded(out.stdout)
    }

    private fun requireSettingKey(key: String): String {
        require(key.matches(SETTING_KEY)) { "Not a valid setting key" }
        return key
    }

    private companion object {
        val SETTING_KEY = Regex("[A-Za-z0-9_]+")
        val SETTING_VALUE = Regex("[A-Za-z0-9_.-]+")
        val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
        const val HASH_TIMEOUT_MS = 60_000L
    }
}
