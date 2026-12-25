package io.openshm.patcher.ui.screens.revert

import io.openshm.patcher.adb.AdbException
import io.openshm.patcher.adb.GrantReadback
import io.openshm.patcher.data.Device
import io.openshm.patcher.data.LoadedCatalogue
import io.openshm.patcher.data.OutputApp
import io.openshm.patcher.data.SetupJournalState
import io.openshm.patcher.data.SignerRecord
import io.openshm.patcher.ui.screens.install.SignerMatch
import io.openshm.patcher.ui.screens.install.signerMatch
import io.openshm.patcher.ui.screens.install.mayRemove
import io.openshm.patcher.data.StockApp
import io.openshm.patcher.device.PackageKind
import io.openshm.patcher.device.PhoneInstaller
import io.openshm.patcher.device.UninstallResult
import io.openshm.patcher.device.WatchDevice
import io.openshm.patcher.engine.RevertSetting
import io.openshm.patcher.ui.screens.install.BridgePairer
import io.openshm.patcher.ui.screens.install.PhoneBridgeLink
import io.openshm.patcher.ui.screens.selftest.TRUST_HELPER_LABEL
import io.openshm.patcher.ui.screens.selftest.TRUST_HELPER_PACKAGE
import java.io.IOException
import kotlinx.coroutines.CancellationException

/** Whether the watch could be asked about the revert. */
sealed interface WatchReach {
    data object Reached : WatchReach

    /** The watch did not answer (not paired, Wi-Fi, Wireless debugging off): its part is left for later. */
    data class Unreachable(val cause: IOException) : WatchReach

    /** The user chose to leave the watch alone. */
    data object Skipped : WatchReach

    /** The scope leaves the watch alone (a phone app only): it is neither contacted nor reported on. */
    data object NotNeeded : WatchReach
}

/** What the probe found: the entries to show and whether the watch answered. */
data class RevertProbe(val items: List<RevertItem>, val watch: WatchReach)

enum class SkipReason {
    NotInstalled, SystemApp, NothingToDo, NotOurs,

    /** The signer could not be read, so the package was left alone and may still be ours: not [settled]. */
    NotVerified,
}

/** How one step ended. A user cancelling the phone's removal prompt is [Cancelled], an outcome, not an error. */
sealed interface StepOutcome {
    data object Running : StepOutcome
    data object Done : StepOutcome
    data class Skipped(val reason: SkipReason) : StepOutcome
    data object Cancelled : StepOutcome
    data class Failed(val message: String) : StepOutcome

    /** The watch stopped answering before this step ran. */
    data class WatchUnreachable(val message: String) : StepOutcome
}

/** A step that left nothing of ours behind: it worked, or there was nothing to do or it is not ours. */
val StepOutcome.settled: Boolean
    get() = this is StepOutcome.Done || (this is StepOutcome.Skipped && reason != SkipReason.NotVerified)

/**
 * [complete] is true only when the watch was covered and every step settled: nothing is left on either
 * device, so the setup state can be forgotten.
 */
data class RevertReport(val outcomes: Map<String, StepOutcome>, val watchCovered: Boolean) {
    val complete: Boolean get() = watchCovered && outcomes.values.all { it.settled }
}

/**
 * Finds what the setup left on each device and undoes it, against the [PhoneInstaller] and
 * [WatchDevice] interfaces. Nothing is thrown out of [probe] or [run]: every exception becomes a
 * per-step outcome (or marks the watch as unreachable), and only cancellation propagates.
 * System packages are never removed, and neither is [ownPackage] nor a package another key signed.
 *
 * [journal] says what the setup itself changed: a stock app is only turned back on without asking when
 * the setup turned it off, and a setting is only put back to the value recorded before the setup changed
 * it. Without a record the entry is offered with [RevertItem.askFirst] (the user includes it or not).
 * [ownSigner] (our current key) and the signers in [journal] decide whether a package is ours.
 */
private const val PREFIX_PLACEHOLDER = "\${PKG_PREFIX}"

class RevertRunner(
    private val phone: PhoneInstaller,
    private val watch: WatchDevice,
    private val catalogue: LoadedCatalogue,
    private val storedPrefix: String?,
    private val ownPackage: String,
    private val scope: RevertScope = RevertScope.All,
    private val log: (String) -> Unit = {},
    private val journal: SetupJournalState = SetupJournalState(),
    private val ownSigner: SignerRecord? = null,
    /** The keys that ever signed the watch settings helper (see [io.openshm.patcher.data.TrustHelperSigners]). */
    private val helperSigners: Set<String> = emptySet(),
    /** The phone bridge at a status authority, for revoking the bridges' link; null when it cannot be reached. */
    private val phoneBridge: (String) -> PhoneBridgeLink? = { null },
) {
    private val outputs: List<OutputApp> = catalogue.outputs
    private val stockApps: List<StockApp> = catalogue.stockAppsToDisable

    /** The secure settings the setup put away from their default on the watch (`platform.revertSettings`). */
    private val settings: List<RevertSetting> =
        catalogue.platform.revertSettings.filter { it.device == "watch" && it.kind == "secureSetting" }

    /** Hidden-API style lists on the watch (global setting key to the entries our grants appended). */
    private val exemptions: Map<String, List<String>> = catalogue.globalSettingEntries

    private sealed interface Call<out T> {
        class Ok<T>(val value: T) : Call<T>
        class Unreachable(val cause: IOException) : Call<Nothing>
        class Error(val message: String) : Call<Nothing>
    }

    private suspend fun <T> guarded(block: suspend () -> T): Call<T> = try {
        Call.Ok(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: AdbException.CommandFailed) {
        Call.Error(messageOf(e))
    } catch (e: IOException) {
        Call.Unreachable(e)
    } catch (e: Exception) {
        Call.Error(messageOf(e))
    }

    /**
     * Asks the devices the [scope] involves what is there. With [includeWatch] false the watch is not
     * contacted at all (the user skipped it). An unreachable watch leaves its entries out and the
     * phone's in. The prefixes are always looked for among every catalogue output, so an install made
     * under an earlier prefix is found in a scoped run too.
     */
    suspend fun probe(includeWatch: Boolean = true): RevertProbe {
        val watchInvolved = scope.involvesWatch(outputs)
        var reach: WatchReach = if (watchInvolved) WatchReach.Skipped else WatchReach.NotNeeded
        var watchPackages: List<String> = emptyList()
        if (watchInvolved && includeWatch) {
            when (val listed = guarded { watch.listPackages() }) {
                is Call.Ok -> { watchPackages = listed.value; reach = WatchReach.Reached }
                is Call.Unreachable -> reach = WatchReach.Unreachable(listed.cause)
                is Call.Error -> reach = WatchReach.Unreachable(IOException(listed.message))
            }
        }
        val phonePackages = if (!scope.involvesPhone(outputs)) emptyList() else when (val r = guarded { phone.ownCandidatePackages() }) {
            is Call.Ok -> r.value
            else -> emptyList()
        }
        val prefixes = RevertPlan.prefixes(storedPrefix, outputs, watchPackages, phonePackages)
        // The helper of the self-test's watch settings repair is only there when a repair was interrupted.
        val helper = watchPackages.filter { it == TRUST_HELPER_PACKAGE }.map { RevertCandidate(Device.Watch, TRUST_HELPER_LABEL, it) }
        val candidates = (RevertPlan.candidates(outputs, prefixes, exclude = setOf(ownPackage)) + helper).filter(scope::includes)

        val items = ArrayList<RevertItem>()
        for (c in candidates.filter { it.device == Device.Phone }) {
            val presence = when (val r = guarded { phone.packageKind(c.pkg) }) {
                is Call.Ok -> presenceWithSigner(Device.Phone, c, presenceOf(r.value))
                else -> Presence.Unknown to false
            }
            items += uninstallItem(Device.Phone, c, presence)
        }
        if (reach == WatchReach.Reached) {
            val watchItems = probeWatch(candidates.filter { it.device == Device.Watch })
            if (watchItems == null) reach = WatchReach.Unreachable(IOException("The watch stopped answering"))
            else items += watchItems
        }
        // Watch entries first, as the run goes.
        return RevertProbe(items.sortedBy { if (it.device == Device.Watch) 0 else 1 }, reach)
    }

    /** The watch's entries, or null when it stopped answering part way. */
    private suspend fun probeWatch(candidates: List<RevertCandidate>): List<RevertItem>? {
        val items = ArrayList<RevertItem>()
        for (c in candidates) {
            val presence = when (val r = guarded { watch.packageKind(c.pkg) }) {
                is Call.Ok -> presenceWithSigner(Device.Watch, c, presenceOf(r.value))
                is Call.Unreachable -> return null
                is Call.Error -> Presence.Unknown to false
            }
            items += uninstallItem(Device.Watch, c, presence)
        }
        if (!scope.includesWatchExtras(catalogue.watchExtraOutputs)) return items
        for (stock in stockApps.filter { it.device == Device.Watch }) {
            val disabled = when (val r = guarded { watch.isDisabled(stock.packageName) }) {
                is Call.Ok -> r.value
                is Call.Unreachable -> return null
                is Call.Error -> false
            }
            // Off before the setup looked: the user's choice, left alone.
            if (journal.stockOffBefore(Device.Watch, stock.packageName) && !journal.stockDisabledByUs(Device.Watch, stock.packageName)) continue
            val byUs = journal.stockDisabledByUs(Device.Watch, stock.packageName)
            // No record, but the app that replaces it is installed: an earlier LibreWrist (before the journal)
            // turned it off along with that install, so it comes back with the revert. Otherwise: ask.
            val replacement = stock.replacedBy?.let { id -> items.firstOrNull { it.outputId == id && it.action == RevertAction.Uninstall } }
            // A replacement this journal saw installed fresh means the journal was there: no record is the user's choice.
            val assumed = !byUs && replacement != null && !journal.freshlyInstalled(Device.Watch, replacement.pkg) &&
                (replacement.presence == Presence.Present || replacement.presence == Presence.Unknown)
            items += RevertItem(
                Device.Watch, stock.label, stock.packageName, RevertAction.Enable,
                if (disabled) Presence.Present else Presence.Absent,
                askFirst = !byUs && !assumed,
                assumedOurs = assumed,
            )
        }
        for (setting in settings) {
            val current = when (val r = guarded { watch.secureSetting(setting.key) }) {
                is Call.Ok -> r.value
                is Call.Unreachable -> return null
                is Call.Error -> null
            }
            // Only the value recorded before the setup changed it is put back without asking; otherwise the
            // user may have chosen the current value, so the catalogue default is only offered.
            val previous = journal.previousSetting(Device.Watch, setting.key)
            val differs = when (previous) {
                null -> current != null && current != setting.default
                "" -> false // it was unset before; secure settings are not deleted
                else -> current != previous
            }
            items += RevertItem(
                Device.Watch, setting.key, setting.key, RevertAction.RestoreSetting,
                if (differs) Presence.Present else Presence.Absent,
                askFirst = previous == null,
                restoreTo = previous,
            )
        }
        for ((key, entries) in exemptions) {
            val presence = when (val r = guarded { watch.globalSetting(key) }) {
                is Call.Ok -> if (entries.any { GrantReadback.listContainsEntry(r.value, it) }) Presence.Present else Presence.Absent
                is Call.Unreachable -> return null
                is Call.Error -> Presence.Unknown
            }
            items += RevertItem(Device.Watch, key, key, RevertAction.RemoveExemption, presence)
        }
        return items
    }

    /**
     * Whether our key signed [pkg] on [device]: compared with our current key and the signer the journal
     * recorded for it. What an unreadable signer allows is decided by [mayRemove]: our own prefixed
     * packages are still removed, a package with a vendor name is only removed when the user includes it.
     */
    private suspend fun signer(device: Device, pkg: String): SignerMatch {
        val recorded = journal.signer(device, pkg)
        return if (device == Device.Phone) {
            val expected = setOfNotNull(ownSigner?.sha256, recorded?.sha256)
            when (val r = guarded { phone.signingCertificates(pkg) }) {
                is Call.Ok -> signerMatch(r.value, expected)
                else -> SignerMatch.Unknown
            }
        } else {
            val expected = setOfNotNull(ownSigner?.short, recorded?.short) + if (pkg == TRUST_HELPER_PACKAGE) helperSigners else emptySet()
            when (val r = guarded { watch.signatureHashes(pkg) }) {
                is Call.Ok -> signerMatch(r.value, expected)
                is Call.Unreachable -> throw Down(r.cause)
                is Call.Error -> SignerMatch.Unknown
            }
        }
    }

    /** True when [outputId]'s package name carries the build prefix (our own namespace, never a vendor app's). */
    private fun prefixed(outputId: String?): Boolean =
        outputId != null && outputs.firstOrNull { it.id == outputId }?.packageTemplate?.contains(PREFIX_PLACEHOLDER) == true

    /** The presence of candidate [c] after its signer check, and whether that signer could not be verified. */
    private suspend fun presenceWithSigner(device: Device, c: RevertCandidate, presence: Presence): Pair<Presence, Boolean> {
        if (presence != Presence.Present) return presence to false
        return try {
            val match = signer(device, c.pkg)
            when {
                match == SignerMatch.Foreign -> Presence.Foreign to false
                // The helper's name alone does not make it ours, and the user cannot tell either.
                // It stays in the plan, so the run checks it again and is not complete while it cannot be told.
                match == SignerMatch.Unknown && c.pkg == TRUST_HELPER_PACKAGE -> Presence.Unknown to false
                else -> presence to !mayRemove(match, unverifiedAllowed = prefixed(c.outputId))
            }
        } catch (e: Down) {
            Presence.Unknown to false
        }
    }

    private fun uninstallItem(device: Device, c: RevertCandidate, probed: Pair<Presence, Boolean>): RevertItem {
        val (presence, unverified) = probed
        return RevertItem(device, c.label, c.pkg, RevertAction.Uninstall, presence, c.outputId, askFirst = unverified, unverified = unverified)
    }

    private fun presenceOf(kind: PackageKind) = when (kind) {
        PackageKind.Missing -> Presence.Absent
        PackageKind.System -> Presence.System
        PackageKind.User -> Presence.Present
    }

    /**
     * Acts on the actionable [items]: the watch first (it needs the patcher alive), then the phone;
     * on each device removals, then re-enabling, then the settings. Each step re-checks the device
     * right before acting, so a package that changed since the probe is handled. [watchCovered] is
     * false when the watch was unreachable or skipped, which keeps the result partial.
     */
    suspend fun run(items: List<RevertItem>, watchCovered: Boolean, onStep: (RevertItem, StepOutcome) -> Unit): RevertReport =
        if (watchCovered) watch.stayAwake { runSteps(items, watchCovered, onStep) } else runSteps(items, watchCovered, onStep)

    private suspend fun runSteps(items: List<RevertItem>, watchCovered: Boolean, onStep: (RevertItem, StepOutcome) -> Unit): RevertReport {
        val outcomes = LinkedHashMap<String, StepOutcome>()
        var watchDown: String? = null
        val ordered = items.filter { it.actionable }
            .sortedWith(compareBy({ if (it.device == Device.Watch) 0 else 1 }, { it.action.ordinal }))
        for (item in ordered) {
            onStep(item, StepOutcome.Running)
            val down = watchDown
            val outcome = if (item.device == Device.Watch && down != null) {
                StepOutcome.WatchUnreachable(down)
            } else {
                execute(item) { watchDown = it.message ?: it.javaClass.simpleName }
            }
            log("revert ${item.device} ${item.action} ${item.pkg}: ${outcome::class.simpleName}")
            outcomes[item.key] = outcome
            onStep(item, outcome)
        }
        return RevertReport(outcomes, watchCovered && watchDown == null)
    }

    private class Down(val reason: IOException) : Exception(reason)
    private class Fail(message: String) : Exception(message)

    private fun <T> Call<T>.get(): T = when (this) {
        is Call.Ok -> value
        is Call.Unreachable -> throw Down(cause)
        is Call.Error -> throw Fail(message)
    }

    /** Never throws (but cancellation): a lost watch is reported through [onWatchDown], anything else is a failed step. */
    private suspend fun execute(item: RevertItem, onWatchDown: (IOException) -> Unit): StepOutcome = try {
        when (item.action) {
            RevertAction.Uninstall -> uninstall(item)
            RevertAction.Enable -> enable(item)
            RevertAction.RestoreSetting -> restore(item)
            RevertAction.RemoveExemption -> removeExemption(item)
        }
    } catch (e: Down) {
        if (item.device == Device.Watch) {
            onWatchDown(e.reason)
            StepOutcome.WatchUnreachable(messageOf(e.reason))
        } else {
            StepOutcome.Failed(messageOf(e.reason)) // the phone's own installer has no link to lose
        }
    } catch (e: Fail) {
        StepOutcome.Failed(e.message.orEmpty())
    }

    private suspend fun uninstall(item: RevertItem): StepOutcome {
        if (item.pkg == ownPackage) return StepOutcome.Skipped(SkipReason.NothingToDo)
        val onWatch = item.device == Device.Watch
        // Asked again right before acting: the probe may be old.
        val kind = guarded { if (onWatch) watch.packageKind(item.pkg) else phone.packageKind(item.pkg) }.get()
        when (kind) {
            PackageKind.Missing -> return StepOutcome.Skipped(SkipReason.NotInstalled)
            PackageKind.System -> return StepOutcome.Skipped(SkipReason.SystemApp)
            PackageKind.User -> Unit
        }
        // Checked again right before acting: a copy another key signed is never removed.
        val match = signer(item.device, item.pkg)
        if (match == SignerMatch.Foreign) return StepOutcome.Skipped(SkipReason.NotOurs)
        // An unverifiable vendor-named package goes only when the user included it (ask-first rows run only then).
        // The repair helper is never one of those: its package name alone does not show whose it is.
        val unverifiedAllowed = item.pkg != TRUST_HELPER_PACKAGE && (prefixed(item.outputId) || item.askFirst)
        if (!mayRemove(match, unverifiedAllowed)) return StepOutcome.Skipped(SkipReason.NotVerified)
        if (onWatch) dropCompanionAssociations(item.pkg)
        revokeBridgeLink(item, onWatch)
        return when (val result = guarded { if (onWatch) watch.uninstall(item.pkg) else phone.uninstall(item.pkg) }.get()) {
            UninstallResult.Success -> StepOutcome.Done
            is UninstallResult.Failure ->
                if (result.message.startsWith(ABORTED)) StepOutcome.Cancelled else StepOutcome.Failed(result.message)
        }
    }

    /**
     * Removes the watch's companion associations of [pkg] (the bridge's link to the phone) before the
     * package goes. Errors are only logged, never fail or skip the removal; a lost watch is [Down].
     */
    private suspend fun dropCompanionAssociations(pkg: String) {
        val found = when (val r = guarded { watch.companionAssociations() }) {
            is Call.Ok -> r.value
            is Call.Unreachable -> throw Down(r.cause)
            is Call.Error -> {
                log("revert: companion associations of $pkg not listed: ${r.message}")
                return
            }
        }
        for (association in found.filter { it.packageName == pkg }) {
            when (val r = guarded { watch.disassociateCompanion(pkg, association.mac) }) {
                is Call.Ok -> Unit
                is Call.Unreachable -> throw Down(r.cause)
                is Call.Error -> log("revert: companion association of $pkg not removed: ${r.message}")
            }
        }
    }

    /**
     * Before a bridge goes, the bridges' secure link is revoked: the removed bridge forgets its peer,
     * and when the watch bridge goes the phone bridge stops trusting it (it stops listening). The
     * uninstall wipes the removed bridge's keys anyway; this keeps the bridge that stays from
     * waiting for a peer that is gone. Errors are only logged; a lost watch is [Down].
     */
    private suspend fun revokeBridgeLink(item: RevertItem, onWatch: Boolean) {
        val out = outputs.firstOrNull { it.id == item.outputId } ?: return
        if (onWatch && out.companionLink) {
            when (val r = guarded { watch.revokeBridgePeer(item.pkg) }) {
                is Call.Ok -> if (!r.value) log("revert: the watch bridge ${item.pkg} did not revoke its link (older bridge)")
                is Call.Unreachable -> throw Down(r.cause)
                is Call.Error -> log("revert: link of ${item.pkg} not revoked: ${r.message}")
            }
            val phoneOut = outputs.firstOrNull { it.device == Device.Phone && it.statusAuthority != null }
            storedPrefix?.let { prefix -> phoneOut?.statusAuthority(prefix)?.let { revokePhone(it) } }
        } else if (!onWatch && out.statusAuthority != null) {
            val suffix = out.packageTemplate.removePrefix(PREFIX_TOKEN)
            if (suffix != out.packageTemplate && item.pkg.endsWith(suffix)) {
                out.statusAuthority(item.pkg.removeSuffix(suffix))?.let { revokePhone(it) }
            }
        }
    }

    private fun revokePhone(authority: String) {
        try {
            val r = phoneBridge(authority)?.call(BridgePairer.REVOKE, null)
            if (r?.get("ok") != "true") log("revert: the phone bridge did not revoke its link")
        } catch (e: RuntimeException) {
            log("revert: phone bridge link not revoked: ${e.javaClass.simpleName}")
        }
    }

    private suspend fun enable(item: RevertItem): StepOutcome {
        if (!guarded { watch.isDisabled(item.pkg) }.get()) return StepOutcome.Skipped(SkipReason.NothingToDo)
        guarded { watch.enable(item.pkg) }.get()
        return StepOutcome.Done
    }

    private suspend fun restore(item: RevertItem): StepOutcome {
        val setting = settings.firstOrNull { it.key == item.pkg } ?: return StepOutcome.Skipped(SkipReason.NothingToDo)
        val target = item.restoreTo ?: setting.default
        // An empty recorded value means the setting was unset before; secure settings are not deleted.
        if (target.isEmpty()) return StepOutcome.Skipped(SkipReason.NothingToDo)
        val current = guarded { watch.secureSetting(setting.key) }.get()
        if (current == target || (item.restoreTo == null && current == null)) return StepOutcome.Skipped(SkipReason.NothingToDo)
        guarded { watch.putSecureSetting(setting.key, target) }.get()
        return StepOutcome.Done
    }

    private suspend fun removeExemption(item: RevertItem): StepOutcome {
        val entries = exemptions[item.pkg] ?: return StepOutcome.Skipped(SkipReason.NothingToDo)
        val current = guarded { watch.globalSetting(item.pkg) }.get()
        if (entries.none { GrantReadback.listContainsEntry(current, it) }) return StepOutcome.Skipped(SkipReason.NothingToDo)
        var rest: String? = current
        for (entry in entries) rest = rest?.let { GrantReadback.removeListEntry(it, entry) }
        if (rest == null) {
            guarded { watch.deleteGlobalSetting(item.pkg) }.get()
        } else {
            if (rest.any { it == '\'' || it.isISOControl() }) {
                return StepOutcome.Failed("The ${item.pkg} list cannot be rewritten safely")
            }
            guarded { watch.putGlobalSetting(item.pkg, rest) }.get()
        }
        return StepOutcome.Done
    }

    private fun messageOf(e: Throwable): String = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName

    private companion object {
        const val PREFIX_TOKEN = "\${PKG_PREFIX}"
        /** The platform's text for a removal the user declined. */
        const val ABORTED = "STATUS_FAILURE_ABORTED"
    }
}
