package io.openshm.patcher.ui.screens.install

import io.openshm.patcher.ui.components.UnattendedRun
import androidx.annotation.StringRes
import io.openshm.patcher.R
import io.openshm.patcher.adb.Grant as AdbGrant
import io.openshm.patcher.adb.GrantReport
import io.openshm.patcher.build.BuiltBuild
import io.openshm.patcher.data.Device
import io.openshm.patcher.device.PackageKind
import io.openshm.patcher.device.UninstallResult
import io.openshm.patcher.device.toAdbGrant
import io.openshm.patcher.ui.components.CheckStatus
import java.io.File
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/* Steps the watch and phone install runners share. */

internal fun InstallUiState.updateItem(index: Int, change: (InstallItem) -> InstallItem) =
    copy(items = items.mapIndexed { i, item -> if (i == index) change(item) else item })

/** Shows an install error; it also ends an unattended run. */
internal fun fail(state: MutableStateFlow<InstallUiState>, @StringRes res: Int, detail: String? = null) {
    state.update { it.copy(errorRes = res, errorDetail = detail) }
    UnattendedRun.fail()
}

/** The message for a refused install; a copy with another signature is called out. */
@StringRes
internal fun installFailureRes(code: String?): Int =
    when (code) {
        "INSTALL_FAILED_UPDATE_INCOMPATIBLE" -> R.string.install_error_signature
        INSTALL_FAILED_USER_RESTRICTED -> R.string.install_error_adb_restricted
        else -> R.string.install_error_failed
    }

/** The package manager's code when the phone blocks installs over debugging (MIUI/HyperOS "Install via USB", OPPO/vivo prompt). */
internal const val INSTALL_FAILED_USER_RESTRICTED = "INSTALL_FAILED_USER_RESTRICTED"

/**
 * True when `getprop persist.security.adbinstall` says installs over debugging are off (Xiaomi's
 * "Install via USB" switch reads "0"). Other vendors print nothing, which is not a block.
 */
internal fun adbInstallBlocked(getpropOutput: String): Boolean = getpropOutput.trim() == "0"

/**
 * True when a refused install means another key signed the installed copy: the package manager's
 * `INSTALL_FAILED_UPDATE_INCOMPATIBLE` (also found in free text, as `pm install` prints it) or the
 * installer session's `STATUS_FAILURE_CONFLICT`.
 */
internal fun isSignatureConflict(code: String?, message: String? = null): Boolean =
    code == "INSTALL_FAILED_UPDATE_INCOMPATIBLE" || code == "STATUS_FAILURE_CONFLICT" ||
        message?.contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE") == true ||
        message?.contains("signatures do not match", ignoreCase = true) == true

/** True when [item] is one of the outputs of the last build for the current prefix (so it is ours). */
internal fun BuiltBuild?.owns(item: InstallItem, prefix: String): Boolean =
    this != null && this.prefix == prefix && outputs.any { it.outputId == item.outputId }

/**
 * Shows the signature error of item [index] with the "uninstall and install" fallback, and returns
 * true, when the installed copy is a user app ([kind] is [PackageKind.User]) and the item is ours.
 * Otherwise returns false and shows nothing: the caller reports the plain error.
 */
internal fun offerReinstall(
    state: MutableStateFlow<InstallUiState>,
    index: Int,
    device: Device,
    owned: Boolean,
    kind: PackageKind,
    detail: String?,
): Boolean {
    if (!owned || kind != PackageKind.User) return false
    val item = state.value.items[index]
    state.update {
        it.copy(
            conflict = SignatureConflict(item.outputId, item.packageName, device),
            confirmingReinstall = false,
            errorRes = if (device == Device.Phone) R.string.reinstall_error_phone else R.string.reinstall_error_watch,
            errorDetail = detail,
        )
    }
    return true
}

/** Opens the confirmation. Does nothing unless a conflict is offered and no run is in progress. */
internal fun requestReinstall(state: MutableStateFlow<InstallUiState>) {
    state.update { if (it.conflict != null && !it.running) it.copy(confirmingReinstall = true) else it }
}

/** Closes the confirmation; the conflict stays offered and nothing is removed. */
internal fun cancelReinstall(state: MutableStateFlow<InstallUiState>) {
    state.update { it.copy(confirmingReinstall = false) }
}

/**
 * Removes the installed copy of the conflicting item, after the user confirmed. Checks again that
 * the item is ours and that the package is not a system app. True when the package is gone (or was
 * already), so the install can be tried again; otherwise the error is set.
 */
internal suspend fun uninstallConflict(
    state: MutableStateFlow<InstallUiState>,
    owns: (InstallItem) -> Boolean,
    kind: suspend (String) -> PackageKind,
    uninstall: suspend (String) -> UninstallResult,
    ioError: (IOException) -> Int,
): Boolean {
    val conflict = state.value.conflict ?: return false
    val index = state.value.items.indexOfFirst { it.outputId == conflict.outputId && it.packageName == conflict.packageName }
    if (index < 0 || !owns(state.value.items[index])) {
        state.update { it.copy(conflict = null, confirmingReinstall = false) }
        return false
    }
    val pkg = conflict.packageName
    state.update {
        it.copy(conflict = null, confirmingReinstall = false, errorRes = null, errorDetail = null)
            .updateItem(index) { i -> i.copy(status = CheckStatus.Running, progress = null) }
    }
    fun failed(res: Int, detail: String?): Boolean {
        state.update { it.updateItem(index) { i -> i.copy(status = CheckStatus.Failed, progress = null) } }
        fail(state, res, detail)
        return false
    }
    return try {
        when (kind(pkg)) {
            PackageKind.System -> failed(
                if (conflict.device == Device.Phone) R.string.reinstall_error_phone else R.string.reinstall_error_watch,
                null,
            )
            PackageKind.Missing -> true
            PackageKind.User -> when (val result = uninstall(pkg)) {
                UninstallResult.Success -> true
                is UninstallResult.Failure -> failed(R.string.reinstall_error_uninstall, result.message)
            }
        }
    } catch (e: IOException) {
        failed(ioError(e), e.message)
    }
}

/**
 * The build files for the items still to install, or null (with the error set) when the last build
 * is missing, was made for another prefix, or a file is gone or changed.
 */
internal fun resolveBuildFiles(state: MutableStateFlow<InstallUiState>, built: BuiltBuild?, prefix: String): Map<String, File>? {
    if (built == null || built.prefix != prefix) {
        fail(state, R.string.install_error_build_missing)
        return null
    }
    val files = HashMap<String, File>()
    for (item in state.value.items.filter { it.status != CheckStatus.Passed }) {
        val record = built.outputs.firstOrNull { it.outputId == item.outputId }
        val file = record?.let { File(it.path) }
        if (record == null || file == null || !file.isFile || file.length() != record.sizeBytes) {
            fail(state, R.string.install_error_build_missing)
            return null
        }
        files[item.outputId] = file
    }
    return files
}

internal val GRANT_DONE = setOf(CheckStatus.Passed, CheckStatus.Warning)

/** How the "grant everything with Wireless debugging" run ended, for the dialog or overlay the screen shows. */
sealed interface AdbOutcome {
    data object Success : AdbOutcome

    /** [detail] is technical text (an exception, the grants still missing); shown as is. */
    data class Failure(val detail: String?) : AdbOutcome
}

/**
 * Decides the outcome of a Wireless debugging grant run once the access state was read again:
 * a run that reports failure fails, and so does a "successful" one after which the system still
 * lacks a required grant of an installed app (optional grants may stay open).
 */
internal fun adbOutcomeOf(ok: Boolean, items: List<InstallItem>, errorDetail: String?): AdbOutcome {
    if (!ok) return AdbOutcome.Failure(errorDetail)
    val missing = items.filter { it.status == CheckStatus.Passed }
        .flatMap { item -> item.grants.filter { !it.grant.optional && it.status !in GRANT_DONE }.map { it.grant.name } }
        .distinct()
    if (missing.isEmpty()) return AdbOutcome.Success
    return AdbOutcome.Failure("Applied over ADB but the system still reports these as missing: ${missing.joinToString(", ")}")
}

private fun failedStatus(row: GrantRow) = if (row.grant.optional) CheckStatus.Warning else CheckStatus.Failed

internal fun setGrant(state: MutableStateFlow<InstallUiState>, item: Int, grant: Int, status: CheckStatus) {
    state.update {
        it.updateItem(item) { i -> i.copy(grants = i.grants.mapIndexed { n, row -> if (n == grant) row.copy(status = status) else row }) }
    }
}

/**
 * Applies the grants of item [index] that did not pass yet through [apply] (an ADB shell on the
 * device). True when every required grant passed; otherwise the error is set. [ioError] picks the
 * message for a failed connection.
 */
internal suspend fun applyItemGrants(
    state: MutableStateFlow<InstallUiState>,
    index: Int,
    apply: suspend (String, List<AdbGrant>) -> GrantReport,
    ioError: (IOException) -> Int,
): Boolean {
    val item = state.value.items[index]
    val todo = item.grants.indices.filter { item.grants[it].status !in GRANT_DONE }
    if (todo.isEmpty()) return true

    // A grant the device layer cannot express counts as a failed one.
    val mapped = ArrayList<Pair<Int, AdbGrant>>()
    for (i in todo) {
        val row = item.grants[i]
        try {
            mapped += i to row.grant.toAdbGrant()
        } catch (e: IllegalArgumentException) {
            setGrant(state, index, i, failedStatus(row))
            if (!row.grant.optional) {
                fail(state, R.string.install_error_grant, e.message)
                return false
            }
        }
    }
    mapped.forEach { (i, _) -> setGrant(state, index, i, CheckStatus.Running) }
    val report = try {
        apply(item.packageName, mapped.map { it.second })
    } catch (e: IOException) {
        mapped.forEach { (i, _) -> setGrant(state, index, i, CheckStatus.Pending) }
        fail(state, ioError(e), e.message)
        return false
    } catch (e: IllegalArgumentException) {
        // A value the command builder refuses (nothing ran).
        mapped.forEach { (i, _) -> setGrant(state, index, i, CheckStatus.Failed) }
        fail(state, R.string.install_error_grant, e.message)
        return false
    }
    mapped.forEachIndexed { n, (i, _) ->
        val outcome = report.outcomes.getOrNull(n)
        val row = item.grants[i]
        setGrant(
            state, index, i,
            when {
                outcome == null -> CheckStatus.Pending
                outcome.applied -> CheckStatus.Passed
                else -> failedStatus(row)
            },
        )
    }
    val failed = report.failedRequired ?: return true
    fail(state, R.string.install_error_grant, failed.result.stderr.ifBlank { failed.result.stdout }.trim().take(200))
    return false
}

/** Whether a package was signed by our signing key. */
enum class SignerMatch {
    Ours,

    /** Another key signed it: never removed by LibreWrist. */
    Foreign,

    /** The signer could not be read: treated like [Foreign] wherever something would be removed. */
    Unknown,
}

/** [found] (the package's signer digests) against [expected] (ours); empty or null [found] is [SignerMatch.Unknown]. */
internal fun signerMatch(found: Set<String>?, expected: Set<String>): SignerMatch = when {
    found.isNullOrEmpty() || expected.isEmpty() -> SignerMatch.Unknown
    found.any { it.lowercase() in expected.map(String::lowercase) } -> SignerMatch.Ours
    else -> SignerMatch.Foreign
}

/** Leftover copies of an earlier prefix: [ours] (our key signed them, removable after confirmation) and [foreign] (left alone). */
data class LeftoverScan(val ours: List<String> = emptyList(), val foreign: List<String> = emptyList())

/**
 * The one answer to "may LibreWrist remove this package?": always when our key signed it, never when
 * another key did, and with an unreadable signer only when [unverifiedAllowed] (a package of the setup's
 * own prefix in the revert, or one the user explicitly included). Leftovers never allow it.
 */
internal fun mayRemove(match: SignerMatch, unverifiedAllowed: Boolean): Boolean = when (match) {
    SignerMatch.Ours -> true
    SignerMatch.Foreign -> false
    SignerMatch.Unknown -> unverifiedAllowed
}

/** Splits [candidates] by [check]; an unknown signer goes with the foreign ones (see [mayRemove]). */
internal fun splitBySigner(candidates: List<String>, check: (String) -> SignerMatch): LeftoverScan {
    val ours = ArrayList<String>()
    val foreign = ArrayList<String>()
    for (pkg in candidates) if (mayRemove(check(pkg), unverifiedAllowed = false)) ours += pkg else foreign += pkg
    return LeftoverScan(ours, foreign)
}

/**
 * The phone rows of [outputId] after a read of the system ([rows]): passed grants are recorded in [store];
 * a grant [store] lists that now reads as missing was turned off by the user, so it becomes a warning
 * marked [GrantRow.revoked] and no run applies it again until "Allow again".
 */
internal fun reconcileGrants(outputId: String, rows: List<GrantRow>, store: io.openshm.patcher.data.AppliedGrantStore): List<GrantRow> {
    val applied = store.applied(outputId)
    store.record(outputId, rows.filter { it.status == CheckStatus.Passed }.mapTo(mutableSetOf()) { grantKey(it.grant) })
    return rows.map { row ->
        when {
            row.status == CheckStatus.Passed -> row.copy(revoked = false)
            row.status == CheckStatus.Running -> row
            grantKey(row.grant) in applied -> row.copy(status = CheckStatus.Warning, revoked = true)
            else -> row.copy(revoked = false)
        }
    }
}

/**
 * Seeds the watch rows of item [index] from a read-back ([states], parallel to the rows; null when the
 * device could not be read) before anything is applied: a granted one passes and is not sent again, one
 * that [applied] lists and reads as missing was turned off by the user and stays off. The rest is applied.
 */
internal fun seedGrants(rows: List<GrantRow>, states: List<io.openshm.patcher.adb.GrantState?>, applied: Set<String>): List<GrantRow> =
    rows.mapIndexed { i, row ->
        if (row.status == CheckStatus.Passed || row.revoked) return@mapIndexed row
        when (states.getOrNull(i)) {
            io.openshm.patcher.adb.GrantState.Granted -> row.copy(status = CheckStatus.Passed)
            io.openshm.patcher.adb.GrantState.Missing ->
                if (grantKey(row.grant) in applied) row.copy(status = CheckStatus.Warning, revoked = true) else row
            else -> row
        }
    }

/** Records the passed grants of item [index] as applied. */
internal fun recordPassed(state: MutableStateFlow<InstallUiState>, index: Int, store: io.openshm.patcher.data.AppliedGrantStore) {
    val item = state.value.items.getOrNull(index) ?: return
    store.record(item.outputId, item.grants.filter { it.status == CheckStatus.Passed }.mapTo(mutableSetOf()) { grantKey(it.grant) })
}

/**
 * "Allow again": the grant [grantName] of [outputId] is no longer treated as turned off by the user (it
 * is forgotten in [store]) and goes back to pending, so the next grant run or the user applies it.
 * Returns the item index, or -1 when there is no such revoked row.
 */
internal fun allowGrantAgain(
    state: MutableStateFlow<InstallUiState>,
    outputId: String,
    grantName: String,
    store: io.openshm.patcher.data.AppliedGrantStore,
): Int {
    val index = state.value.items.indexOfFirst { it.outputId == outputId }
    if (index < 0) return -1
    val row = state.value.items[index].grants.firstOrNull { it.grant.name == grantName && it.revoked } ?: return -1
    store.forget(outputId, setOf(grantKey(row.grant)))
    state.update {
        it.updateItem(index) { item ->
            item.copy(grants = item.grants.map { r -> if (r === row || (r.grant == row.grant && r.revoked)) r.copy(status = CheckStatus.Pending, revoked = false) else r })
        }
    }
    return index
}

/**
 * The signer digests `dumpsys package [pkg]` prints for [pkg] (`signatures:[a1b2c3d4, …]` inside its
 * `PackageSignatures{…}`): the hex `hashCode` of each signing certificate, see [certificateShortHash].
 * Null when the dump has no such line for that package.
 */
internal fun parseSignatureHashes(dump: String, pkg: String): Set<String>? {
    val start = dump.indexOf("Package [$pkg]")
    if (start < 0) return null
    val end = dump.indexOf("Package [", start + 1).let { if (it < 0) dump.length else it }
    val block = dump.indexOf("PackageSignatures{", start)
    if (block < 0 || block >= end) return null
    val match = SIGNATURES.find(dump, block)?.takeIf { it.range.first < end } ?: return null
    val hashes = match.groupValues[1].split(',').map { it.trim().lowercase() }.filter { it.matches(HEX) }
    return hashes.toSet().takeIf { it.isNotEmpty() }
}

private val SIGNATURES = Regex("""signatures:\[([0-9a-fA-F, ]*)\]""")
private val HEX = Regex("[0-9a-f]{1,8}")

/**
 * The short form Android prints for a signing certificate in `dumpsys package`: the hex of
 * `Signature.hashCode()`, which is `Arrays.hashCode` of the DER bytes. Only good for telling our own key
 * from another one, never as a security check on its own.
 */
internal fun certificateShortHash(der: ByteArray): String = Integer.toHexString(der.contentHashCode())

/**
 * The single consent check of the runners: true when [consented] (the stored confirmation covers this
 * run). Otherwise nothing runs and the screen offers the review instead.
 */
internal fun consentGate(state: MutableStateFlow<InstallUiState>, consented: () -> Boolean): Boolean {
    if (consented()) return true
    state.update { it.copy(consentCovered = false, running = false) }
    return false
}
