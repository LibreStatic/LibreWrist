package io.openshm.patcher.ui.screens.install

import io.openshm.patcher.data.Device
import io.openshm.patcher.data.Grant
import io.openshm.patcher.data.GrantKind
import io.openshm.patcher.data.LoadedCatalogue
import io.openshm.patcher.data.OutputApp
import io.openshm.patcher.data.StockApp
import java.security.MessageDigest

/*
 * The set of changes one install run makes on the phone and the watch, reviewed and confirmed once on the
 * review screen. The consent covers the privileges (apps, grants, apps turned off, developer mode), not the
 * versions: an update that brings nothing new needs no new confirmation. Pure code, tested on the JVM.
 */

/** A stable identity of a catalogue grant, the same across catalogue serials while the grant itself is unchanged. */
internal fun grantKey(grant: Grant): String {
    val e = grant.engine ?: return "${grant.kind.name}|${grant.name}"
    return e.kind + e.fields.toSortedMap().entries.joinToString("") { "|${it.key}=${it.value}" }
}

/** Where a grant of the plan stands before the run. */
enum class GrantPlanStatus {
    /** Not applied yet: the run applies it. */
    New,

    /** Applied already (read from the device, or recorded by an earlier run on the watch). */
    AlreadyGranted,

    /** Applied by an earlier run and turned off since by the user: the run leaves it off. */
    TurnedOffByUser,
}

data class PlannedGrant(val grant: Grant, val status: GrantPlanStatus) {
    /** Changes a setting of the whole device, not only of the app (the hidden-API exemption list). */
    val affectsWholeDevice: Boolean get() = affectsWholeDevice(grant)

    /** Relaxes a protection Android puts on sideloaded apps. */
    val relaxesSafeguard: Boolean get() = relaxesSafeguard(grant)
}

internal fun affectsWholeDevice(grant: Grant): Boolean = grant.kind == GrantKind.GlobalSetting

internal fun relaxesSafeguard(grant: Grant): Boolean = grant.name == "ACCESS_RESTRICTED_SETTINGS"

data class PlannedApp(
    val output: OutputApp,
    val packageName: String,
    /** The installed version name, or null when the app is not installed or the version is unknown. */
    val installedVersion: String?,
    /** The version name of the built APK, or null when unknown. */
    val newVersion: String?,
    /** True when installed, false when not, null when unknown (the watch is not asked before the run). */
    val installed: Boolean?,
    val grants: List<PlannedGrant>,
) {
    val outputId: String get() = output.id
    val device: Device get() = output.device
}

data class InstallPlan(
    val apps: List<PlannedApp>,
    /** Stock apps the setup offers to turn off later (the user picks them on that step). */
    val disables: List<StockApp>,
    /** The Health Platform developer mode must be on for an app of this plan; LibreWrist cannot turn it off again. */
    val devMode: Boolean,
    /** What the confirmation covers, see [consentItems]. */
    val consentItems: Set<String>,
) {
    val hash: String get() = consentHash(consentItems)

    /** Grants that change a setting of the whole device. */
    val systemWide: List<PlannedGrant> get() = apps.flatMap { it.grants }.filter { it.affectsWholeDevice }
}

/** Lowercase hex SHA-256 over the sorted [items], one per line. */
internal fun consentHash(items: Collection<String>): String =
    MessageDigest.getInstance("SHA-256").digest(items.sorted().joinToString("\n").toByteArray())
        .joinToString("") { "%02x".format(it) }

/**
 * What a confirmation covers for [outputs] (the outputs of this run): each app with its package, each grant
 * this setup applies to it ([LoadedCatalogue.grantsFor]), each stock app it offers to turn off, and the
 * developer mode when an output needs it. Versions are not part of it.
 */
internal fun consentItems(
    catalogue: LoadedCatalogue, outputs: List<OutputApp>, prefix: String, skippedApps: Set<String>, disabledPatches: Set<String> = emptySet(),
): Set<String> {
    val ids = outputs.map { it.id }.toSet()
    return buildSet {
        for (out in outputs) {
            add("app:${out.device.name}:${out.id}:${out.packageName(prefix)}")
            catalogue.grantsFor(out.id, skippedApps, disabledPatches).forEach { add("grant:${out.id}:${grantKey(it)}") }
        }
        catalogue.stockAppsToDisable.filter { it.replacedBy in ids }.forEach { add("disable:${it.device.name}:${it.packageName}") }
        if (catalogue.platform.healthPlatform.requiredBy.any { it in ids }) add("devmode")
    }
}

/** What the device layers know before the run, for [buildPlan]; everything may be unknown. */
internal interface PlanFacts {
    fun installedVersion(device: Device, packageName: String): String? = null

    /** True or false when known whether [packageName] is installed on [device]; null when unknown. */
    fun installed(device: Device, packageName: String): Boolean? = null
    fun newVersion(outputId: String): String? = null

    /** True when the device reports [grant] as applied to [packageName], false when not, null when it cannot tell. */
    fun granted(device: Device, packageName: String, grant: Grant): Boolean? = null
}

/**
 * The plan for [outputs]: per app its versions and its grants with their status. A grant that reads as
 * applied is [GrantPlanStatus.AlreadyGranted]; one that reads as missing while [applied] (the grants an
 * earlier run recorded for that output) lists it is [GrantPlanStatus.TurnedOffByUser]; an unreadable one
 * counts as applied when recorded (the watch, before the run reads it), new otherwise.
 */
internal fun buildPlan(
    catalogue: LoadedCatalogue,
    outputs: List<OutputApp>,
    prefix: String,
    skippedApps: Set<String>,
    facts: PlanFacts,
    disabledPatches: Set<String> = emptySet(),
    applied: (String) -> Set<String>,
): InstallPlan {
    val apps = outputs.map { out ->
        val pkg = out.packageName(prefix)
        val installed = facts.installed(out.device, pkg)
        val recorded = if (installed == false) emptySet() else applied(out.id)
        PlannedApp(
            output = out,
            packageName = pkg,
            installedVersion = facts.installedVersion(out.device, pkg),
            newVersion = facts.newVersion(out.id),
            installed = installed,
            grants = catalogue.grantsFor(out.id, skippedApps, disabledPatches).map { grant ->
                val key = grantKey(grant)
                val status = when (if (installed == false) false else facts.granted(out.device, pkg, grant)) {
                    true -> GrantPlanStatus.AlreadyGranted
                    false -> if (key in recorded) GrantPlanStatus.TurnedOffByUser else GrantPlanStatus.New
                    null -> if (key in recorded) GrantPlanStatus.AlreadyGranted else GrantPlanStatus.New
                }
                PlannedGrant(grant, status)
            },
        )
    }
    val ids = outputs.map { it.id }.toSet()
    return InstallPlan(
        apps = apps,
        disables = catalogue.stockAppsToDisable.filter { it.replacedBy in ids },
        devMode = catalogue.platform.healthPlatform.requiredBy.any { it in ids },
        consentItems = consentItems(catalogue, outputs, prefix, skippedApps, disabledPatches),
    )
}

/** The confirmation of a plan, as stored: the [hash] of its [items] and when it was given. */
data class ConsentRecord(val hash: String, val items: Set<String>, val atMillis: Long) {
    /** The stored hash still matches the stored items (a damaged record covers nothing). */
    val intact: Boolean get() = hash == consentHash(items)

    /**
     * True when [items] (the plan about to run) asks for nothing beyond what was confirmed: the same plan,
     * or part of it (a rebuild of one app). Any new app, grant, stock app or developer mode needs a review.
     */
    fun covers(items: Set<String>): Boolean = intact && this.items.containsAll(items)

    /** What [items] asks for that this confirmation did not cover. */
    fun newIn(items: Set<String>): Set<String> = if (intact) items - this.items else items
}

/** The consent items of [planItems] that a review must show as new: everything without a record. */
internal fun newSinceConsent(record: ConsentRecord?, planItems: Set<String>): Set<String> = record?.newIn(planItems) ?: planItems
