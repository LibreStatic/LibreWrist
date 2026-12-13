package io.openshm.patcher.ui.screens.home

import io.openshm.patcher.build.BuiltBuild
import io.openshm.patcher.build.FACT_LIST_SEPARATOR
import io.openshm.patcher.build.buildFacts
import io.openshm.patcher.build.factGrants
import io.openshm.patcher.build.grantFact
import io.openshm.patcher.data.LoadedCatalogue
import io.openshm.patcher.data.sourceInputId

/**
 * China mode switched the official app an output is built from (Samsung Health+ from the global to the China
 * build or back): the last build [built] used the other input, so the output needs a rebuild whatever the
 * catalogue serial. Offers the old and the new version of that app.
 */
private fun sourceSwitchOffer(catalogue: LoadedCatalogue, built: BuiltBuild, outputIds: Collection<String>, chinaMode: Boolean): UpdateOffer? {
    for (out in catalogue.outputs.filter { it.id in outputIds }) {
        val now = out.sourceInputId(chinaMode) ?: continue
        val other = out.sourceInputId(!chinaMode) ?: continue
        if (now == other || "input.$now" in built.facts) continue
        val old = built.facts["input.$other"] ?: continue
        return UpdateOffer(catalogue.input(now).label, old.substringAfter('|', ""), catalogue.input(now).versionName)
    }
    return null
}

private fun factList(value: String?): List<String> = value?.split(FACT_LIST_SEPARATOR)?.filter { it.isNotEmpty() }.orEmpty()

/**
 * What the current facts [now] add to the last build's [built] facts: grants per output (with their reason)
 * and apps. Empty for a record made before grants and apps were recorded: there is nothing to compare.
 */
private fun accessChanges(
    catalogue: LoadedCatalogue, built: BuiltBuild, now: Map<String, String>, outputIds: Collection<String>, skippedApps: Set<String>,
): Pair<List<OfferGrant>, List<String>> {
    if ("apps" !in built.facts) return emptyList<OfferGrant>() to emptyList()
    val oldApps = factList(built.facts["apps"]).toSet()
    val newApps = factList(now["apps"]).filter { it !in oldApps }
        .mapNotNull { id -> catalogue.apps.firstOrNull { it.id == id }?.title }
    val grants = catalogue.outputs.filter { it.id in outputIds }.flatMap { out ->
        val old = factList(built.facts["grants.${out.id}"]).toSet()
        factGrants(catalogue, out.id, skippedApps).filter { grantFact(it) !in old }.distinctBy(::grantFact)
            .mapNotNull { g -> catalogue.grants[out.id]?.firstOrNull { it.engine == g } }
            .map { OfferGrant(out.label, it) }
    }
    return grants to newApps
}

/**
 * The Home "update" offer: the loaded [catalogue] is newer than the one the last build ([built]) was
 * made with AND it changes something for [outputIds] (the user's outputs): an input with another
 * hash (offer: its old and new version), else changed patches (offer: [UpdateOffer.patchesOnly]), else
 * new access only (offer: [UpdateOffer.accessOnly]). Every offer lists the grants and apps the update
 * adds for the user's choice [skippedApps] ([UpdateOffer.newGrants], [UpdateOffer.newApps]), so the user
 * sees them before starting it. No offer without a build, or when the record predates the recorded facts
 * (nothing to compare).
 */
internal fun updateOfferFor(
    catalogue: LoadedCatalogue, built: BuiltBuild?, outputIds: Collection<String>, chinaMode: Boolean = false,
    skippedApps: Set<String> = emptySet(),
): UpdateOffer? {
    if (built == null || built.facts.isEmpty()) return null
    val now = buildFacts(catalogue, outputIds, chinaMode, skippedApps)
    val (newGrants, newApps) = accessChanges(catalogue, built, now, outputIds, skippedApps)
    val base = baseOffer(catalogue, built, now, outputIds, chinaMode)
        ?: if (catalogue.serial > built.catalogueSerial && (newGrants.isNotEmpty() || newApps.isNotEmpty())) {
            UpdateOffer(newGrants.firstOrNull()?.outputLabel ?: newApps.first(), "", "", accessOnly = true)
        } else {
            null
        }
    return base?.copy(newGrants = newGrants, newApps = newApps)
}

private fun baseOffer(
    catalogue: LoadedCatalogue, built: BuiltBuild, now: Map<String, String>, outputIds: Collection<String>, chinaMode: Boolean,
): UpdateOffer? {
    sourceSwitchOffer(catalogue, built, outputIds, chinaMode)?.let { return it }
    if (catalogue.serial <= built.catalogueSerial) return null
    for ((key, value) in now) {
        val id = key.removePrefix("input.").takeIf { key.startsWith("input.") } ?: continue
        val old = built.facts[key] ?: continue
        if (old == value) continue
        val input = catalogue.input(id)
        return UpdateOffer(input.label, old.substringAfter('|', ""), input.versionName)
    }
    for ((key, value) in now) {
        val id = key.removePrefix("patches.").takeIf { key.startsWith("patches.") } ?: continue
        val old = built.facts[key] ?: continue
        if (old == value) continue
        val input = catalogue.input(id)
        return UpdateOffer(input.label, input.versionName, input.versionName, patchesOnly = true)
    }
    return null
}
