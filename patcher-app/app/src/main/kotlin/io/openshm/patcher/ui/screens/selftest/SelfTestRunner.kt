package io.openshm.patcher.ui.screens.selftest

import io.openshm.patcher.ui.screens.install.grantKey
import io.openshm.patcher.R
import io.openshm.patcher.adb.AdbException
import io.openshm.patcher.adb.Grant as AdbGrant
import io.openshm.patcher.adb.GrantChecker
import io.openshm.patcher.adb.GrantState
import io.openshm.patcher.adb.PmParsers
import io.openshm.patcher.adb.ShellResult
import io.openshm.patcher.build.BuiltBuild
import io.openshm.patcher.build.BuiltRecord
import io.openshm.patcher.data.Device
import io.openshm.patcher.data.Grant
import io.openshm.patcher.data.GrantKind
import io.openshm.patcher.data.LoadedCatalogue
import io.openshm.patcher.data.OutputApp
import io.openshm.patcher.device.PhoneGrants
import io.openshm.patcher.device.toAdbGrant
import io.openshm.patcher.ui.components.CheckStatus
import io.openshm.patcher.ui.screens.install.GrantRow
import io.openshm.patcher.ui.screens.install.LeftoverBridges
import io.openshm.patcher.ui.screens.install.LeftoverScan
import io.openshm.patcher.ui.screens.install.SignerMatch
import io.openshm.patcher.ui.screens.install.parseSignatureHashes
import io.openshm.patcher.ui.screens.install.signerMatch
import io.openshm.patcher.ui.screens.install.splitBySigner
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/* What the self-test needs from the outside world. Each one is an interface so the checks run in JVM tests. */

/** An installed package as the platform reports it. [signerSha256] are lowercase hex digests of the signing certificates. */
data class InstalledPackage(
    val versionName: String?,
    val signerSha256: Set<String>,
    val apkPath: String?,
    val versionCode: Long? = null,
    val lastUpdateTime: Long? = null,
)

interface PackageInspector {
    /** Null when the package is not installed (or not visible to this app). */
    fun inspect(pkg: String): InstalledPackage?

    /** Packages with a notification listener or a launcher activity (the phone bridge and Samsung Health+); the phone cannot list all packages. */
    fun candidatePackages(): List<String> = emptyList()
}

interface FileHasher {
    /** Lowercase hex SHA-256 of the file, or null when it cannot be read. */
    fun sha256(path: String): String?
}

/** What the bridge's status provider answered. */
sealed interface BridgeStatus {
    /**
     * The protocol 2 fields default to what a protocol 1 bridge (no such columns) means: [proto] 1
     * (needs an update before it can be linked securely), no identity, nothing pinned.
     */
    data class Reading(
        val serviceRunning: Boolean,
        val linkUp: Boolean,
        val hello: Boolean,
        val proto: Int = 1,
        val linkProto: Int = 0,
        /** `unassociated` | `legacy` | `associated` | `ok` | `peer_mismatch` | `handshake_failed`; "" on protocol 1. */
        val auth: String = "",
        /** "" or the bridge that needs an update (`watch` on the phone's status). */
        val update: String = "",
        val peerApp: Int = -1,
        /** The bridge's public identity key (base64url P-256 SPKI) and its SHA-256 fingerprint. */
        val idSpki: String = "",
        val idFp: String = "",
        /** Fingerprint of the key the bridge pins (its peer), "" when none. */
        val peerFp: String = "",
        val transport: String = "",
    ) : BridgeStatus

    /** No provider answers on the authority: the bridge is not installed or not visible. */
    data object ProviderMissing : BridgeStatus

    /** The provider threw a [SecurityException]: this app's certificate is not the one the bridge trusts. */
    data object Denied : BridgeStatus
}

interface BridgeStatusSource {
    /** Blocking query of the status provider with [authority]. */
    fun query(authority: String): BridgeStatus
}

/** The phone's shell on the watch (ADB). */
interface WatchShell {
    /** True when the watch can be reached right now. */
    suspend fun connect(): Boolean

    /** Runs one command; [IOException] when the link breaks. */
    suspend fun run(command: String): ShellResult
}

/** Output parsers that only the watch checks need. */
object SelfTestParsers {
    private val sha256Line = Regex("""^([0-9a-fA-F]{64})(\s|$)""")

    /** The digest at the start of a `sha256sum <file>` line, lowercase; null when there is none. */
    fun sha256sum(output: String): String? =
        output.lineSequence().mapNotNull { sha256Line.find(it.trim())?.groupValues?.get(1)?.lowercase() }.firstOrNull()

    private val safePath = Regex("""/[A-Za-z0-9_./=~+@-]+""")

    /** True for an absolute path that is safe to put in a shell command without quoting. */
    fun isSafePath(path: String): Boolean = safePath.matches(path) && !path.contains("..")

    /** What identifies one installed version of a package on the watch: `versionCode` and `lastUpdateTime`. */
    data class WatchPackageStamp(val versionCode: Long, val lastUpdateTime: String)

    private val lastUpdate = Regex("""\blastUpdateTime=([^\r\n]+)""")

    /** The stamp in `dumpsys package <pkg>` output; null when either field is missing. */
    fun packageStamp(dumpsys: String): WatchPackageStamp? {
        val code = PmParsers.parseVersion(dumpsys)?.versionCode ?: return null
        val updated = lastUpdate.find(dumpsys)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return WatchPackageStamp(code, updated)
    }
}

/** Where the fingerprint of the last manual answers is kept, so the questions are not asked again while nothing changed. */
interface ManualAnswersStore {
    fun fingerprint(): String?
    fun save(fp: String)
    fun clear()
}

/** A null [fix] keeps the row's own fix, unless [noFix]: then the row offers none (no step can fix it). */
private data class Outcome(val status: CheckStatus, val detail: SelfTestText? = null, val fix: SelfTestFix? = null, val noFix: Boolean = false)

private fun text(res: Int, vararg args: String) = SelfTestText(res, args.toList())

private class Check(val section: Int, val row: SelfTestRow, val run: suspend (RunContext) -> Outcome)

/**
 * One run's shared access: the watch is connected once with commands one at a time (ADB streams are not shared
 * between rows), and this phone's Wear Data Layer dump is read once (each read opens a self-ADB connection and can
 * take 20 s). Nothing outlives the run.
 */
private class RunContext(private val watch: WatchShell, private val readPhoneDump: suspend () -> PhoneWearRead) {
    private val phoneLock = Mutex()
    private var phoneRead: PhoneWearRead? = null

    suspend fun phoneWearDump(): PhoneWearRead = phoneLock.withLock { phoneRead ?: readPhoneDump().also { phoneRead = it } }

    private val connectLock = Mutex()
    private var connected: Boolean? = null
    private val shellLock = Mutex()

    suspend fun watchAvailable(): Boolean = connectLock.withLock { connected ?: watch.connect().also { connected = it } }

    suspend fun shell(command: String): ShellResult = shellLock.withLock { watch.run(command) }
}

/** Row id of the Wear Data Layer check. */
internal const val WEAR_ROW_ID = "watch-data-layer"

/** Row id of the check that watch settings from Galaxy Wearable can reach the watch. */
internal const val WATCH_SETTINGS_ROW_ID = "watch-settings-link"

/** Row id of the check for what earlier setups and repairs left on the watch. */
internal const val WATCH_LEFTOVERS_ROW_ID = "watch-leftovers"

/** Row id of the watch access check of output [outputId]. */
internal fun watchGrantsRowId(outputId: String) = "watch-grants-$outputId"

/** The output id of a [watchGrantsRowId] row, or null for other rows. */
internal fun outputOfWatchGrantsRow(rowId: String): String? = rowId.removePrefix("watch-grants-").takeIf { it != rowId }

/** The watch could not be reached at all, as opposed to a command that ran and went wrong. */
private fun IOException.isLinkFailure(): Boolean =
    this !is AdbException || this is AdbException.ConnectionFailed || this is AdbException.Discovery ||
        this is AdbException.PairingRequired || this is AdbException.AuthenticationRejected || this is AdbException.Timeout
private const val AUTH_UNASSOCIATED = "unassociated"
private const val AUTH_LEGACY = "legacy"
private const val AUTH_ASSOCIATED = "associated"
private const val AUTH_PEER_MISMATCH = "peer_mismatch"
private const val AUTH_HANDSHAKE_FAILED = "handshake_failed"
private const val SECTION_PHONE = 0
private const val SECTION_WATCH = 1
private const val SECTION_LINK = 2
private const val SECTION_HUMAN = 3

/**
 * The self-test: one row per fact worth knowing about the installed apps, each checked against the
 * real device and run in parallel. Plain code over interfaces, so it runs in JVM tests;
 * [SelfTestViewModel] wires the real ones.
 *
 * Phone rows: the package is installed, signed with the user's key and byte-identical to the last
 * build; the access the catalogue lists is granted; the bridge reports a live link. Watch rows (only
 * when the watch can be reached; otherwise skipped with a way to pair): the same package and access
 * checks over ADB and the stock apps being off. What nothing can read is asked as a question.
 */
internal class SelfTestRunner(
    private val catalogue: LoadedCatalogue,
    private val outputIds: List<String>,
    private val prefix: String,
    private val build: () -> BuiltBuild?,
    private val signingCertSha256: () -> String?,
    private val packages: PackageInspector,
    private val hasher: FileHasher,
    private val phoneGrants: PhoneGrants,
    private val bridge: BridgeStatusSource,
    private val watch: WatchShell,
    private val io: CoroutineDispatcher,
    /** The phone's OS build fingerprint. */
    private val phoneBuild: () -> String,
    private val manualAnswers: ManualAnswersStore,
    /** Where a check that threw is reported (the app's log; nothing in JVM tests). */
    private val logFailure: (String, Throwable) -> Unit = { _, _ -> },
    /** The apps the user skipped: grants tagged for one of them (`forApp`) are not expected. */
    private val skippedApps: Set<String> = emptySet(),
    /** The patches the user switched off: a permission only one of them declares is not expected. */
    private val disabledPatches: Set<String> = emptySet(),
    /** The grant keys ([grantKey]) each output got from earlier runs: one of them that reads missing was turned off since. */
    private val applied: (String) -> Set<String> = { emptySet() },
    /** Who signed a leftover copy on the phone; only ours can be removed by the install step. */
    private val phoneLeftoverSigner: (String) -> SignerMatch = { SignerMatch.Unknown },
    /** Our signer digests as `dumpsys package` prints them on the watch (current key plus earlier recorded ones). */
    private val watchOwnSignatures: suspend (String) -> Set<String> = { emptySet() },
    /**
     * The output of [WEAR_DUMP_COMMAND] (or [WEAR_DUMP_COMMAND_CN]) on this phone (over its own Wireless debugging,
     * silently), or why no command could be run. Parsed in memory only: it names other apps, so it is never logged or stored.
     */
    private val phoneWearDump: suspend () -> PhoneWearRead = { PhoneWearRead.Missed(PhoneAdbMiss.Other) },
) {
    private val outputs = catalogue.outputs.filter { it.id in outputIds }

    private fun grantsOf(outputId: String) = catalogue.grantsFor(outputId, skippedApps, disabledPatches)

    private val checks: List<Check> by lazy {
        buildList {
            for (out in outputs.filter { it.device == Device.Phone }) {
                add(Check(SECTION_PHONE, pendingRow("phone-pkg-${out.id}", text(R.string.selftest_package_title, out.label), SelfTestFix.InstallPhone)) { phonePackage(out) })
                if (grantsOf(out.id).isNotEmpty()) {
                    add(Check(SECTION_PHONE, pendingRow("phone-grants-${out.id}", text(R.string.selftest_grants_title, out.label), SelfTestFix.InstallPhone)) { phoneAccess(out) })
                }
            }
            if (hasBridge(Device.Phone)) {
                add(Check(SECTION_PHONE, pendingRow("phone-leftovers", text(R.string.selftest_leftovers_title), SelfTestFix.InstallPhone)) { phoneLeftovers() })
            }
            for (out in outputs.filter { it.device == Device.Watch }) {
                add(Check(SECTION_WATCH, pendingRow("watch-pkg-${out.id}", text(R.string.selftest_package_title, out.label), SelfTestFix.InstallWatch)) { watchPackage(it, out) })
                if (grantsOf(out.id).isNotEmpty()) {
                    add(Check(SECTION_WATCH, pendingRow(watchGrantsRowId(out.id), text(R.string.selftest_grants_title, out.label), SelfTestFix.WatchGrants)) { watchAccess(it, out) })
                }
            }
            // Also without a bridge: the watch settings repair can leave its helper on any watch.
            if (outputs.any { it.device == Device.Watch }) {
                add(Check(SECTION_WATCH, pendingRow(WATCH_LEFTOVERS_ROW_ID, text(R.string.selftest_leftovers_title), SelfTestFix.InstallWatch)) { watchLeftovers(it) })
            }
            wearPackage()?.let { pkg ->
                add(Check(SECTION_WATCH, pendingRow(WEAR_ROW_ID, text(R.string.selftest_wear_title), null)) { wearDataLayer(it, pkg) })
                add(Check(SECTION_WATCH, pendingRow(WATCH_SETTINGS_ROW_ID, text(R.string.selftest_trust_title), null)) { watchSettingsLink(it) })
            }
            // A stock app is turned off for the output that replaces it: not checked once that output was restored.
            val stockApps = catalogue.stockAppsToDisable.filter { stock -> stock.device == Device.Watch && outputs.any { it.id == stock.replacedBy } }
            for (stock in stockApps) {
                add(Check(SECTION_WATCH, pendingRow("watch-stock-${stock.packageName}", text(R.string.selftest_stock_title, stock.label), SelfTestFix.DisableStock)) { watchStock(it, stock.packageName, stock.optional) })
            }
            outputs.firstNotNullOfOrNull { it.statusAuthority(prefix) }?.let { authority ->
                add(Check(SECTION_LINK, pendingRow("link-bridge", text(R.string.selftest_bridge_link_title), SelfTestFix.InstallPhone)) { bridgeLink(authority) })
            }
        }
    }

    /** The package a phone output and a watch output share (the Wear capabilities pair them), or null when none does. */
    private fun wearPackage(): String? = wearWatchOutput()?.packageName(prefix)

    /** The watch output behind [wearPackage]: the app whose capabilities the phone must receive, or null. */
    internal fun wearWatchOutput(): OutputApp? {
        val phonePackages = outputs.filter { it.device == Device.Phone }.map { it.packageName(prefix) }.toSet()
        return outputs.filter { it.device == Device.Watch }.firstOrNull { it.packageName(prefix) in phonePackages }
    }

    private fun hasBridge(device: Device) = outputs.any { it.device == device && it.singleCopy }

    private fun pendingRow(id: String, title: SelfTestText, fix: SelfTestFix?) = SelfTestRow(id, title, CheckStatus.Pending, fix = fix)

    private val humanRows = listOf(
        SelfTestRow("human-platform", text(R.string.selftest_watch_platform), CheckStatus.Pending, fix = SelfTestFix.DevMode, question = R.string.selftest_platform_question),
        SelfTestRow("human-watch-connected", text(R.string.selftest_gms_title), CheckStatus.Pending, fix = SelfTestFix.WearablePairing, question = R.string.selftest_gms_question),
        SelfTestRow("human-shm", text(R.string.selftest_shm_title), CheckStatus.Pending, question = R.string.selftest_shm_question),
        SelfTestRow("human-ecg", text(R.string.selftest_ecg_title), CheckStatus.Pending, question = R.string.selftest_ecg_question),
    )

    /** Every row, waiting; sections without rows are left out. */
    fun initial(): SelfTestUiState {
        val titles = listOf(R.string.selftest_section_phone, R.string.selftest_section_watch, R.string.selftest_section_link, R.string.selftest_section_human)
        val rows = checks.groupBy({ it.section }, { it.row }) + (SECTION_HUMAN to humanRows)
        return SelfTestUiState(
            titles.indices.mapNotNull { i -> rows[i]?.takeIf { it.isNotEmpty() }?.let { SelfTestSection(titles[i], it) } },
            resolvingManual = true,
        )
    }

    /**
     * Runs the automated rows in parallel, writing each row's progress into [state]. Questions are left to
     * the user, unless nothing they depend on changed since the last time they were all answered yes.
     */
    suspend fun run(state: MutableStateFlow<SelfTestUiState>) {
        state.update { it.copy(resolvingManual = true, manualFingerprint = null, manualReused = false) }
        val context = RunContext(watch) { withContext(io) { phoneWearDump() } }
        coroutineScope {
            for (check in checks) {
                launch {
                    val id = check.row.id
                    state.update { it.withRow(id) { row -> row.copy(status = CheckStatus.Running, detail = null) } }
                    val outcome = execute(check, context)
                    state.update { it.withRow(id) { row -> row.copy(status = outcome.status, detail = outcome.detail, fix = if (outcome.noFix) null else outcome.fix ?: row.fix) } }
                }
            }
        }
        val failed = state.value.sections.flatMap { it.rows }.any { !it.isHuman && it.status == CheckStatus.Failed }
        val fingerprint = if (failed) null else manualFingerprint(state.value, context)
        val reused = fingerprint != null && fingerprint == stored()
        state.update { current ->
            val resolved = current.copy(resolvingManual = false, manualFingerprint = fingerprint, manualReused = reused)
            if (!reused) resolved else resolved.copy(sections = resolved.sections.map { s ->
                s.copy(rows = s.rows.map { if (it.isHuman) it.copy(status = CheckStatus.Passed, detail = SelfTestText(R.string.selftest_detail_answer_reused)) else it })
            })
        }
    }

    private fun stored(): String? = try {
        manualAnswers.fingerprint()
    } catch (e: RuntimeException) {
        logFailure("reading the stored manual answers failed", e)
        null
    }

    /**
     * SHA-256 of everything the manual answers depend on, or null when it cannot be known (a package
     * row did not pass, no build record, the watch cannot be read). Components, sorted: each checked
     * output's build sha256; phone: package, versionCode and lastUpdateTime of the companion app and its
     * watch plugins when installed; the phone's OS build fingerprint; watch: `ro.build.fingerprint` and
     * the Health Platform's versionCode and lastUpdateTime.
     */
    private suspend fun manualFingerprint(state: SelfTestUiState, context: RunContext): String? = try {
        computeFingerprint(state, context)
    } catch (e: CancellationException) {
        throw e
    } catch (e: IOException) {
        logFailure("manual answers fingerprint failed", e)
        null
    } catch (e: RuntimeException) {
        logFailure("manual answers fingerprint failed", e)
        null
    }

    private suspend fun computeFingerprint(state: SelfTestUiState, context: RunContext): String? {
        val pkgRows = state.sections.flatMap { it.rows }.filter { it.id.startsWith("phone-pkg-") || it.id.startsWith("watch-pkg-") }
        if (pkgRows.any { it.status != CheckStatus.Passed }) return null
        val parts = ArrayList<String>()
        for (out in outputs) parts += "output:${out.id}:${recordOf(out.id)?.sha256?.lowercase() ?: return null}"
        val companion = catalogue.platform.companionApp
        for (pkg in listOf(companion.packageName) + companion.watchPlugins) {
            val installed = withContext(io) { packages.inspect(pkg) } ?: continue
            parts += "phone:$pkg:${installed.versionCode}:${installed.lastUpdateTime}"
        }
        parts += "phone-build:${withContext(io) { phoneBuild() }}"
        if (!context.watchAvailable()) return null
        val prop = context.shell("getprop ro.build.fingerprint")
        val watchBuild = prop.stdout.trim().takeIf { prop.isSuccess && it.isNotEmpty() } ?: return null
        parts += "watch-build:$watchBuild"
        val health = catalogue.platform.healthPlatform.packageName
        val dump = context.shell("dumpsys package $health")
        val stamp = (if (dump.isSuccess) SelfTestParsers.packageStamp(dump.stdout) else null) ?: return null
        parts += "watch:$health:${stamp.versionCode}:${stamp.lastUpdateTime}"
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(parts.sorted().joinToString("\n").toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    private suspend fun execute(check: Check, context: RunContext): Outcome = try {
        check.run(context)
    } catch (e: CancellationException) {
        throw e
    } catch (e: IOException) {
        logFailure("check ${check.row.id} failed", e)
        if (check.section == SECTION_WATCH && e.isLinkFailure()) {
            Outcome(CheckStatus.Warning, text(R.string.selftest_detail_watch_no_answer), SelfTestFix.WatchPair)
        } else {
            Outcome(CheckStatus.Warning, text(R.string.selftest_detail_error))
        }
    } catch (e: RuntimeException) {
        logFailure("check ${check.row.id} failed", e)
        Outcome(CheckStatus.Warning, text(R.string.selftest_detail_error))
    }

    // Phone

    private suspend fun phonePackage(out: OutputApp): Outcome {
        val pkg = out.packageName(prefix)
        val installed = withContext(io) { packages.inspect(pkg) }
            ?: return Outcome(CheckStatus.Failed, text(R.string.selftest_detail_not_installed), SelfTestFix.InstallPhone)
        val cert = withContext(io) { signingCertSha256() }
            ?: return Outcome(CheckStatus.Warning, text(R.string.selftest_detail_cert_unavailable))
        if (cert.lowercase() !in installed.signerSha256.map { it.lowercase() }) {
            return Outcome(CheckStatus.Failed, text(R.string.selftest_detail_wrong_cert), SelfTestFix.InstallPhone)
        }
        val record = recordOf(out.id)
            ?: return Outcome(CheckStatus.Warning, text(R.string.selftest_detail_no_build), SelfTestFix.Build)
        val path = installed.apkPath ?: return Outcome(CheckStatus.Warning, text(R.string.selftest_detail_hash_unreadable))
        val actual = withContext(io) { hasher.sha256(path) }
            ?: return Outcome(CheckStatus.Warning, text(R.string.selftest_detail_hash_unreadable))
        if (!actual.equals(record.sha256, ignoreCase = true)) {
            return Outcome(CheckStatus.Failed, text(R.string.selftest_detail_hash_mismatch), SelfTestFix.InstallPhone)
        }
        val detail = installed.versionName?.let { text(R.string.selftest_detail_package_ok, it) } ?: text(R.string.selftest_detail_package_ok_no_version)
        return Outcome(CheckStatus.Passed, detail)
    }

    private suspend fun phoneAccess(out: OutputApp): Outcome {
        val pkg = out.packageName(prefix)
        if (withContext(io) { packages.inspect(pkg) } == null) {
            return Outcome(CheckStatus.Warning, text(R.string.selftest_detail_skipped_not_installed), SelfTestFix.InstallPhone)
        }
        // Settings and the Doze list cannot be read by another app: those rows are left out.
        val rows = grantsOf(out.id)
            .filter { it.kind != GrantKind.SecureSetting && it.kind != GrantKind.GlobalSetting && it.kind != GrantKind.BatteryExemption }
            .map { GrantRow(it, CheckStatus.Pending) }
        val refreshed = withContext(io) { phoneGrants.refresh(pkg, rows) }
        val recorded = applied(out.id)
        val notGranted = refreshed.filter { it.status != CheckStatus.Passed && it.status != CheckStatus.Warning }
        val (revoked, missing) = notGranted.partition { grantKey(it.grant) in recorded }
        val optional = refreshed.filter { it.status == CheckStatus.Warning }.map { it.grant.name }
        // The install screen offers "Allow again" for what was turned off.
        return accessOutcome(missing.map { it.grant.name }, optional, emptyList(), SelfTestFix.InstallPhone, revoked.map { it.grant.name }, SelfTestFix.InstallPhone)
    }

    private suspend fun phoneLeftovers(): Outcome {
        val installed = withContext(io) { packages.candidatePackages() }
        val found = LeftoverBridges.find(catalogue.outputs, Device.Phone, prefix, installed)
        val scan = withContext(io) { splitBySigner(found) { pkg -> runCatching { phoneLeftoverSigner(pkg) }.getOrDefault(SignerMatch.Unknown) } }
        return leftoversOutcome(scan, SelfTestFix.InstallPhone)
    }

    private suspend fun bridgeLink(authority: String): Outcome {
        return when (val status = withContext(io) { bridge.query(authority) }) {
            BridgeStatus.ProviderMissing -> Outcome(CheckStatus.Failed, text(R.string.selftest_detail_bridge_missing), SelfTestFix.InstallPhone)
            BridgeStatus.Denied -> Outcome(CheckStatus.Failed, text(R.string.selftest_detail_bridge_denied), SelfTestFix.Build)
            is BridgeStatus.Reading -> when {
                !status.serviceRunning -> Outcome(CheckStatus.Failed, text(R.string.selftest_detail_bridge_not_running), SelfTestFix.InstallPhone)
                // Secure link (protocol 2): what keeps the bridges from talking comes first.
                status.proto < 2 -> Outcome(CheckStatus.Warning, text(R.string.bridge_selftest_update_phone), SelfTestFix.Build)
                status.auth == AUTH_UNASSOCIATED -> Outcome(CheckStatus.Failed, text(R.string.bridge_selftest_unlinked), SelfTestFix.InstallWatch)
                status.auth == AUTH_PEER_MISMATCH -> Outcome(CheckStatus.Failed, text(R.string.bridge_selftest_peer_changed), SelfTestFix.InstallWatch)
                status.auth == AUTH_HANDSHAKE_FAILED -> Outcome(CheckStatus.Failed, text(R.string.bridge_selftest_handshake), SelfTestFix.InstallWatch)
                // Half-linked: the phone still waits on the legacy link while the watch, which pins the
                // phone already, only dials the secure one. Running the watch step again finishes it.
                !status.linkUp && status.auth == AUTH_LEGACY ->
                    Outcome(CheckStatus.Failed, text(R.string.bridge_selftest_half_linked), SelfTestFix.InstallWatch)
                // Pinned but not connected: out of range, or the watch does not pin this phone (yet).
                !status.linkUp && status.auth == AUTH_ASSOCIATED ->
                    Outcome(CheckStatus.Failed, text(R.string.selftest_detail_bridge_link_down), SelfTestFix.InstallWatch)
                !status.linkUp -> Outcome(CheckStatus.Failed, text(R.string.selftest_detail_bridge_link_down))
                !status.hello -> Outcome(CheckStatus.Warning, text(R.string.selftest_detail_bridge_no_hello))
                status.auth == AUTH_LEGACY && status.update == "watch" ->
                    Outcome(CheckStatus.Warning, text(R.string.bridge_selftest_update_watch), SelfTestFix.Build)
                status.auth == AUTH_LEGACY -> Outcome(CheckStatus.Warning, text(R.string.bridge_selftest_legacy), SelfTestFix.InstallWatch)
                else -> Outcome(CheckStatus.Passed, text(R.string.selftest_detail_bridge_ok))
            }
        }
    }

    // Watch

    private fun skippedWatch() = Outcome(CheckStatus.Warning, text(R.string.selftest_detail_watch_skipped), SelfTestFix.WatchPair)

    /** Base APK path of [pkg] on the watch, or null when it is not installed. */
    private suspend fun watchPath(context: RunContext, pkg: String): String? {
        val result = context.shell("pm path $pkg")
        return if (result.isSuccess) PmParsers.parsePaths(result.stdout).firstOrNull() else null
    }

    private suspend fun watchLeftovers(context: RunContext): Outcome {
        if (!context.watchAvailable()) return skippedWatch()
        val listed = context.shell("pm list packages")
        if (!listed.isSuccess) return Outcome(CheckStatus.Warning, text(R.string.selftest_detail_error))
        val installed = PmParsers.parsePackageList(listed.stdout)
        val oldCopies = if (hasBridge(Device.Watch)) LeftoverBridges.find(catalogue.outputs, Device.Watch, prefix, installed) else emptyList()
        // Besides old copies, the helper that an interrupted watch settings repair left (see [WatchTrustRefresh]).
        val found = oldCopies + installed.filter { it == TRUST_HELPER_PACKAGE }
        val signers = found.associateWith { pkg ->
            val dump = context.shell("dumpsys package $pkg")
            signerMatch(if (dump.isSuccess) parseSignatureHashes(dump.stdout, pkg) else null, watchOwnSignatures(pkg))
        }
        val scan = splitBySigner(found) { signers.getValue(it) }
        if (scan.ours == listOf(TRUST_HELPER_PACKAGE)) {
            val detail = if (scan.foreign.isEmpty()) text(R.string.selftest_detail_trust_helper_left)
            else text(R.string.selftest_detail_leftovers_found_and_foreign, TRUST_HELPER_LABEL, scan.foreign.joinToString(", "))
            return Outcome(CheckStatus.Warning, detail, SelfTestFix.RemoveTrustHelper)
        }
        // The install step removes the old copies but not the helper, which is reported once they are gone.
        return leftoversOutcome(scan.copy(ours = scan.ours - TRUST_HELPER_PACKAGE), SelfTestFix.InstallWatch)
    }

    /**
     * Copies our key signed fail with the install step as the fix (it offers their removal); copies another
     * key signed (or of an unreadable signer) are only a warning without a fix, since no step removes them:
     * a fix there would send the user round in circles.
     */
    private fun leftoversOutcome(scan: LeftoverScan, fix: SelfTestFix): Outcome = when {
        scan.ours.isNotEmpty() -> {
            val detail = if (scan.foreign.isEmpty()) text(R.string.selftest_detail_leftovers_found, scan.ours.joinToString(", "))
            else text(R.string.selftest_detail_leftovers_found_and_foreign, scan.ours.joinToString(", "), scan.foreign.joinToString(", "))
            Outcome(CheckStatus.Failed, detail, fix)
        }
        scan.foreign.isNotEmpty() -> Outcome(CheckStatus.Warning, text(R.string.selftest_detail_leftovers_foreign, scan.foreign.joinToString(", ")), noFix = true)
        else -> Outcome(CheckStatus.Passed, text(R.string.selftest_detail_leftovers_none))
    }

    private suspend fun watchPackage(context: RunContext, out: OutputApp): Outcome {
        if (!context.watchAvailable()) return skippedWatch()
        val path = watchPath(context, out.packageName(prefix))
            ?: return Outcome(CheckStatus.Failed, text(R.string.selftest_detail_not_installed), SelfTestFix.InstallWatch)
        val record = recordOf(out.id) ?: return Outcome(CheckStatus.Warning, text(R.string.selftest_detail_no_build), SelfTestFix.Build)
        if (!SelfTestParsers.isSafePath(path)) return Outcome(CheckStatus.Warning, text(R.string.selftest_detail_hash_unreadable))
        val digest = context.shell("sha256sum $path").let { if (it.isSuccess) SelfTestParsers.sha256sum(it.stdout) else null }
            ?: return Outcome(CheckStatus.Warning, text(R.string.selftest_detail_hash_unreadable))
        return if (digest.equals(record.sha256, ignoreCase = true)) {
            Outcome(CheckStatus.Passed, text(R.string.selftest_detail_watch_ok))
        } else {
            Outcome(CheckStatus.Failed, text(R.string.selftest_detail_hash_mismatch), SelfTestFix.InstallWatch)
        }
    }

    private suspend fun watchAccess(context: RunContext, out: OutputApp): Outcome {
        if (!context.watchAvailable()) return skippedWatch()
        val pkg = out.packageName(prefix)
        if (watchPath(context, pkg) == null) {
            return Outcome(CheckStatus.Warning, text(R.string.selftest_detail_skipped_not_installed), SelfTestFix.InstallWatch)
        }
        val grants: List<Grant> = grantsOf(out.id)
        val mapped = ArrayList<Pair<Grant, AdbGrant>>()
        val unknown = ArrayList<String>()
        for (grant in grants) {
            try {
                mapped += grant to grant.toAdbGrant()
            } catch (e: IllegalArgumentException) {
                unknown += grant.name
            }
        }
        val checks = GrantChecker { command -> context.shell(command) }.check(pkg, mapped.map { it.second })
        val missing = ArrayList<String>()
        val optional = ArrayList<String>()
        val revoked = ArrayList<String>()
        val recorded = applied(out.id)
        checks.forEachIndexed { i, check ->
            val (grant, _) = mapped[i]
            when (check.state) {
                GrantState.Granted -> Unit
                GrantState.Missing -> when {
                    grant.optional -> optional += grant.name
                    grantKey(grant) in recorded -> revoked += grant.name
                    else -> missing += grant.name
                }
                GrantState.Unknown -> unknown += grant.name
            }
        }
        // What was turned off since is not applied by the fix: the watch install screen offers "Allow again".
        return accessOutcome(missing, optional, unknown, SelfTestFix.WatchGrants, revoked, SelfTestFix.InstallWatch)
    }

    private suspend fun watchStock(context: RunContext, pkg: String, optional: Boolean): Outcome {
        if (!context.watchAvailable()) return skippedWatch()
        val disabled = context.shell("pm list packages -d")
        if (disabled.isSuccess && pkg in PmParsers.parsePackageList(disabled.stdout)) {
            return Outcome(CheckStatus.Passed, text(R.string.selftest_detail_stock_off))
        }
        if (watchPath(context, pkg) == null) return Outcome(CheckStatus.Passed, text(R.string.selftest_detail_stock_absent))
        return Outcome(
            if (optional) CheckStatus.Warning else CheckStatus.Failed,
            text(R.string.selftest_detail_stock_still_on),
            SelfTestFix.DisableStock,
        )
    }

    /** The phone's Google Play services must see the capabilities the watch app publishes, or the phone app finds no watch. */
    private suspend fun wearDataLayer(context: RunContext, pkg: String): Outcome {
        val read = context.phoneWearDump()
        val phoneRaw = (read as? PhoneWearRead.Read)?.dump
        val phone = phoneRaw?.let { parseWearDataLayerDump(it.text) }
        val china = phoneRaw?.fromWearOsChina == true
        val watch = watchWearDump(context)
        return when (classifyWearDataLayer(pkg, phone, watch)) {
            // The self-test never pairs: the phone's own Wireless debugging step does, and the row is checked again on return.
            WearDataLayerVerdict.PhoneUnavailable -> phoneDumpUnavailable(read)
            WearDataLayerVerdict.NoWearService -> Outcome(CheckStatus.Warning, text(R.string.selftest_detail_wear_no_service), noFix = true)
            WearDataLayerVerdict.WatchNotSeen -> Outcome(
                CheckStatus.Failed,
                text(if (china) R.string.selftest_detail_wear_watch_not_seen_cn else R.string.selftest_detail_wear_watch_not_seen),
                noFix = true,
            )
            WearDataLayerVerdict.Seen -> Outcome(CheckStatus.Passed, text(R.string.selftest_detail_wear_ok))
            // The held-back transfer is about Google Play services: Wear OS China is told to reinstall like NotReceived.
            WearDataLayerVerdict.TransferPending ->
                if (china) Outcome(CheckStatus.Failed, text(R.string.selftest_detail_wear_not_received_cn), SelfTestFix.ReinstallWatchApp)
                else Outcome(CheckStatus.Failed, text(R.string.selftest_detail_wear_transfer_pending), SelfTestFix.ReinstallWatchApp)
            WearDataLayerVerdict.WatchNotPublishing -> Outcome(CheckStatus.Failed, text(R.string.selftest_detail_wear_watch_silent), noFix = true)
            WearDataLayerVerdict.NotReceived -> Outcome(
                CheckStatus.Failed,
                text(if (china) R.string.selftest_detail_wear_not_received_cn else R.string.selftest_detail_wear_not_received),
                SelfTestFix.ReinstallWatchApp,
            )
        }
    }

    private fun phoneDumpUnavailable(read: PhoneWearRead) = Outcome(
        CheckStatus.Warning,
        text(
            when ((read as? PhoneWearRead.Missed)?.reason) {
                PhoneAdbMiss.WirelessDebuggingOff -> R.string.selftest_detail_wear_phone_debugging_off
                PhoneAdbMiss.NotPaired -> R.string.selftest_detail_wear_phone_not_paired
                else -> R.string.selftest_detail_wear_phone_unavailable
            },
        ),
        SelfTestFix.PhoneAdb,
    )

    /** The watch's own dump, or null: the watch part of the Data Layer checks is optional. */
    private suspend fun watchWearDump(context: RunContext): WearDataLayerDump? {
        if (!context.watchAvailable()) return null
        return try {
            context.shell(WEAR_DUMP_COMMAND).takeIf { it.isSuccess }?.let { parseWearDataLayerDump(it.stdout) }
        } catch (e: IOException) {
            null
        }
    }

    /**
     * Without the watch's trusted-peers data on the phone, Galaxy Wearable reads nothing from the watch and drops
     * setting changes. Never a failure: the health features work without it and a failure would block the setup.
     */
    private suspend fun watchSettingsLink(context: RunContext): Outcome {
        val plugins = catalogue.platform.companionApp.watchPlugins
        if (withContext(io) { plugins.none { packages.inspect(it) != null } }) {
            return Outcome(CheckStatus.Passed, text(R.string.selftest_detail_trust_not_needed))
        }
        val read = context.phoneWearDump()
        val phoneRaw = (read as? PhoneWearRead.Read)?.dump
        val china = phoneRaw?.fromWearOsChina == true
        val phone = phoneRaw?.let { parseWearDataLayerDump(it.text) }
        val watchNodes = if (context.watchAvailable()) {
            readWatchNodeIds { command -> context.shell(command).takeIf { it.isSuccess }?.stdout }
        } else {
            null
        }
        return when (classifyWearTrust(phone, watchNodes)) {
            WearTrustState.PhoneUnavailable -> phoneDumpUnavailable(read)
            WearTrustState.NoWearService -> Outcome(CheckStatus.Warning, text(R.string.selftest_detail_wear_no_service), noFix = true)
            WearTrustState.WatchNotSeen -> Outcome(
                CheckStatus.Warning,
                text(if (china) R.string.selftest_detail_wear_watch_not_seen_cn else R.string.selftest_detail_wear_watch_not_seen),
                noFix = true,
            )
            WearTrustState.WatchUnidentified -> Outcome(CheckStatus.Warning, text(R.string.selftest_detail_error), noFix = true)
            WearTrustState.Unknown -> Outcome(CheckStatus.Warning, text(R.string.selftest_detail_trust_unknown), noFix = true)
            WearTrustState.Missing -> Outcome(
                CheckStatus.Warning,
                text(R.string.selftest_detail_trust_missing),
                // The repair installs on the watch, so it needs the watch.
                if (context.watchAvailable()) SelfTestFix.RefreshWatchTrust else SelfTestFix.WatchPair,
            )
            WearTrustState.Processed -> Outcome(CheckStatus.Passed, text(R.string.selftest_detail_trust_ok))
        }
    }

    // Shared

    private fun recordOf(outputId: String): BuiltRecord? =
        build()?.takeIf { it.prefix == prefix }?.outputs?.firstOrNull { it.outputId == outputId }

    private fun accessOutcome(
        missing: List<String>,
        optional: List<String>,
        unknown: List<String>,
        fix: SelfTestFix,
        revoked: List<String> = emptyList(),
        revokedFix: SelfTestFix = fix,
    ): Outcome = when {
        missing.isNotEmpty() -> Outcome(CheckStatus.Failed, text(R.string.selftest_detail_grants_missing, missing.joinToString(", ")), fix)
        // Turned off since the last setup (by the user or the system): a warning, never a blocker.
        revoked.isNotEmpty() -> Outcome(CheckStatus.Warning, text(R.string.selftest_detail_grants_turned_off, revoked.joinToString(", ")), revokedFix)
        unknown.isNotEmpty() -> Outcome(CheckStatus.Warning, text(R.string.selftest_detail_grants_unknown, unknown.joinToString(", ")), fix)
        optional.isNotEmpty() -> Outcome(CheckStatus.Warning, text(R.string.selftest_detail_grants_optional, optional.joinToString(", ")), fix)
        else -> Outcome(CheckStatus.Passed, text(R.string.selftest_detail_grants_ok))
    }
}

internal fun SelfTestUiState.withRow(id: String, change: (SelfTestRow) -> SelfTestRow) =
    copy(sections = sections.map { s -> s.copy(rows = s.rows.map { if (it.id == id) change(it) else it }) })

/**
 * After a reinstall of the watch app ran ([tried]) and the Data Layer row still fails with the reinstall as its
 * fix, offering it again would only loop: the row then points to the troubleshooting screen (clearing Google
 * Play services data on the phone) as the last resort. Other rows and states are returned unchanged.
 */
internal fun applyReinstallFallback(state: SelfTestUiState, tried: Boolean): SelfTestUiState {
    if (!tried) return state
    val row = state.sections.flatMap { it.rows }.firstOrNull { it.id == WEAR_ROW_ID } ?: return state
    if (row.status != CheckStatus.Failed || row.fix != SelfTestFix.ReinstallWatchApp) return state
    // Wear OS China hosts the data layer: clearing Google Play services data would not help there, and the one
    // reinstall attempt was used, so the row keeps no fix.
    if (row.detail?.res == R.string.selftest_detail_wear_not_received_cn) {
        return state.withRow(WEAR_ROW_ID) { it.copy(detail = SelfTestText(R.string.selftest_detail_wear_reinstall_not_enough_cn), fix = null) }
    }
    return state.withRow(WEAR_ROW_ID) {
        it.copy(detail = SelfTestText(R.string.selftest_detail_wear_reinstall_not_enough), fix = SelfTestFix.WearableTroubleshoot)
    }
}

/**
 * After the watch settings repair ran ([tried]) and the phone still has not processed the watch's data, the row says
 * so and what to try next. The repair stays offered.
 */
internal fun applyTrustRefreshFallback(state: SelfTestUiState, tried: Boolean): SelfTestUiState {
    if (!tried) return state
    val row = state.sections.flatMap { it.rows }.firstOrNull { it.id == WATCH_SETTINGS_ROW_ID } ?: return state
    if (row.detail?.res != R.string.selftest_detail_trust_missing) return state
    return state.withRow(WATCH_SETTINGS_ROW_ID) { it.copy(detail = SelfTestText(R.string.selftest_detail_trust_not_enough)) }
}

/** Records the answer to the first open question: "yes" passes it, "no" fails it (and offers its fix). */
internal fun SelfTestUiState.answer(yes: Boolean): SelfTestUiState {
    val open = sections.flatMap { it.rows }.firstOrNull { it.isHuman && it.status == CheckStatus.Pending } ?: return this
    return withRow(open.id) {
        if (yes) it.copy(status = CheckStatus.Passed, detail = null)
        else it.copy(status = CheckStatus.Failed, detail = SelfTestText(R.string.selftest_detail_answered_no))
    }
}

/** Back to waiting for an answer, every question again (the stored answers stay until the user answers). */
internal fun SelfTestUiState.askAgain(): SelfTestUiState = copy(
    sections = sections.map { s -> s.copy(rows = s.rows.map { if (it.isHuman) it.copy(status = CheckStatus.Pending, detail = null) else it }) },
    manualReused = false,
)

/** What the self-test's watch access fix may do for one output: apply [apply], or send the user to the review first. */
internal data class WatchGrantFix(val apply: List<Grant>, val needsReview: Boolean)

/**
 * The watch access fix follows the install's rules: a grant an earlier run applied ([applied] lists its
 * key) is never applied again here (granted, nothing to do; missing, it was turned off since and only
 * "Allow again" brings it back), and a grant the stored confirmation does not cover ([covers]) needs the
 * review first, in which case nothing is applied.
 */
internal fun watchGrantFix(outputId: String, grants: List<Grant>, covers: (Set<String>) -> Boolean, applied: Set<String>): WatchGrantFix {
    val open = grants.filter { grantKey(it) !in applied }
    val needsReview = open.any { !covers(setOf("grant:$outputId:${grantKey(it)}")) }
    return WatchGrantFix(if (needsReview) emptyList() else open, needsReview)
}
