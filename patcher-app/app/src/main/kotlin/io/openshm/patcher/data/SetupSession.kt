package io.openshm.patcher.data

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.VisibleForTesting
import io.openshm.patcher.engine.Catalogue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The choice made on the Profile screen. [sdk] is the highest Android SDK the watch family runs (Wear OS
 * 5 is Android 14, Wear OS 3 and 4 are Android 12 and 13); an official watch app whose `minSdk` is above
 * it cannot be installed there and is left out of the setup.
 */
enum class WatchProfile(val sdk: Int) {
    WearOs5(34),
    WearOs3Or4(33),
}

data class SessionState(
    val watchProfile: WatchProfile = WatchProfile.WearOs5,
    val packagePrefix: String = PackagePrefix.generate(),
    /** Once anything is installed the prefix is locked: an upgrade needs the same prefix and key. */
    val prefixLocked: Boolean = false,
    /** Ids of the optional patches the user switched off on the Customize screen; empty means every
     *  optional patch is applied. Each `offByDefault` pattern is added once, the first time the app
     *  sees it (see [seedOffByDefault]); after that the user's choice stands. */
    val disabledPatches: Set<String> = emptySet(),
    /** Ids of the optional catalogue apps the user switched off on the Acquire screen; empty means all are included.
     *  An optional app a catalogue update adds is added here once for an existing setup (see [seedNewApps]). */
    val skippedApps: Set<String> = emptySet(),
    /** Ids of the outputs the user restored (removed) from Home; they stay out of Home and the self-test until installed again. */
    val restoredOutputs: Set<String> = emptySet(),
    /** Ids of the outputs a repair (the self-test's Fix) wants installed even when the watch copy has the same versionCode
     *  and signer. Not stored: it only lives until the install that repairs them. */
    val forceInstall: Set<String> = emptySet(),
) {
    /** The outputs of this setup (see [LoadedCatalogue.selectedOutputs]), in the catalogue `installOrder` order. */
    val outputIds: List<String>
        get() = AppCatalogue.current.selectedOutputs(watchProfile.sdk, skippedApps).map { it.id }

    /** The official apps this setup needs: the inputs of [outputIds] in the current China mode, in catalogue order. */
    val inputIds: List<String> get() = inputIds(effectiveChinaMode())

    /** [inputIds] for an explicit China mode: an app with a `chinaFrom` needs that input instead of its usual one. */
    fun inputIds(chinaMode: Boolean): List<String> {
        val needed = AppCatalogue.current.selectedOutputs(watchProfile.sdk, skippedApps).mapNotNull { it.sourceInputId(chinaMode) }.toSet()
        return AppCatalogue.current.inputs.map { it.id }.filter { it in needed }
    }

    /** [outputIds] without the ones the user restored from Home: they are left out until installed again. */
    val activeOutputIds: List<String> get() = outputIds.filter { it !in restoredOutputs }
}

/**
 * The disabled set after loading: [stored] (null on a first run) plus every `offByDefault` pattern of
 * [catalogue] that is not in [known], the optional patterns this app had already seen. A pattern is
 * therefore switched off by default exactly once; turning it on later sticks across catalogue updates.
 * Returns the disabled set and the new known set.
 */
internal fun seedOffByDefault(stored: Set<String>?, known: Set<String>?, catalogue: Catalogue): Pair<Set<String>, Set<String>> {
    val seen = known.orEmpty()
    val fresh = catalogue.patterns.values.filter { it.offByDefault && it.id !in seen }.map { it.id }
    val optional = catalogue.patterns.values.filter { it.optional }.map { it.id }
    return (stored.orEmpty() + fresh) to (seen + optional)
}

/**
 * The apps an install from before the `knownApps` record already offered (the catalogue `apps` when it
 * shipped). An existing setup without the record knows exactly these, so only apps added later count as new.
 */
internal val LEGACY_KNOWN_APPS = setOf("health-monitor", "alarm", "bridge", "samsung-health")

/** Result of [seedNewApps]: the skipped set, the new known set and the apps [fresh]ly skipped by this seeding. */
internal data class AppSeed(val skipped: Set<String>, val known: Set<String>, val fresh: Set<String>)

/**
 * New optional apps are opt-in for an existing setup: every optional app of [catalogue] that is not in
 * [known] (the app ids this setup has already seen) is added to [storedSkipped], so a catalogue update
 * never adds an app, and the access it asks for, without the user turning it on. A first run
 * ([existingUser] false) keeps every app on, as before. An existing setup without a stored [known]
 * set (from before it was recorded) starts from [LEGACY_KNOWN_APPS].
 */
internal fun seedNewApps(storedSkipped: Set<String>?, known: Set<String>?, existingUser: Boolean, catalogue: Catalogue): AppSeed {
    val all = catalogue.apps.map { it.id }.toSet()
    val seen = known ?: if (existingUser) LEGACY_KNOWN_APPS else all
    val candidates = catalogue.apps.filter { it.optional && it.id !in seen }.map { it.id }.toSet()
    // A new app that an app the user already has (directly or transitively) requires is not switched off:
    // that would silently drop the existing app. It is still never applied unseen: the Home update offer
    // lists new apps and the install review asks again because the plan gained an app and its grants.
    val skippedBefore = storedSkipped.orEmpty()
    val requiresOf = catalogue.apps.associate { it.id to it.requires.toSet() }
    val neededByKept = HashSet<String>()
    // Apps the user keeps: known, not skipped, and not switched off through `requires` (the same closure
    // as LoadedCatalogue.effectiveSkipped), so a new app only a skipped app needs stays off.
    val effectivelySkipped = skippedBefore.toMutableSet()
    do {
        val grew = catalogue.apps.filter { it.id !in effectivelySkipped && it.requires.any { r -> r in effectivelySkipped } }
            .map { effectivelySkipped.add(it.id) }.isNotEmpty()
    } while (grew)
    val queue = ArrayDeque(all.filter { it in seen && it !in effectivelySkipped })
    while (queue.isNotEmpty()) {
        for (r in requiresOf[queue.removeFirst()].orEmpty()) if (neededByKept.add(r)) queue.add(r)
    }
    val fresh = candidates - neededByKept
    return AppSeed(skippedBefore + fresh, seen + all, fresh)
}

/**
 * The selections that later screens read (profile, prefix). Persisted in SharedPreferences once
 * [init] has run (the app does it in `PatcherApplication`); purely in-memory before that, which is
 * what unit tests see.
 */
object SetupSession {
    private const val PREFS = "setup"
    private const val KEY_PROFILE = "watchProfile"
    private const val KEY_PREFIX = "packagePrefix"
    private const val KEY_LOCKED = "prefixLocked"
    private const val KEY_DISABLED = "disabledPatches"
    private const val KEY_KNOWN_OPTIONAL = "knownOptionalPatches"
    private const val KEY_LEGACY_SAMSUNG_HEALTH = "includeSamsungHealth" // dropped flag, removed on the next save
    private const val KEY_SKIPPED_APPS = "skippedApps"
    private const val KEY_RESTORED = "restoredOutputs"
    private const val KEY_KNOWN_APPS = "knownApps"

    private val _state = MutableStateFlow(SessionState())
    val state: StateFlow<SessionState> = _state.asStateFlow()

    private val _newApps = MutableStateFlow<Set<String>>(emptySet())

    /** Optional apps a catalogue added that were left off for this setup during this process (the "New" chip on Acquire). */
    val newApps: StateFlow<Set<String>> = _newApps.asStateFlow()

    private var prefs: SharedPreferences? = null
    private var knownOptional: Set<String> = emptySet()
    private var knownApps: Set<String> = emptySet()

    /** Loads the stored setup; a first run stores the freshly generated prefix so it stays stable. */
    @Synchronized
    fun init(context: Context) {
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val locked = p.getBoolean(KEY_LOCKED, false)
        // A locked prefix is kept even if the validation rules changed: installed apps depend on it.
        val stored = p.getString(KEY_PREFIX, null)?.takeIf { locked || PackagePrefix.validate(it) == null }
        _newApps.value = emptySet()
        knownOptional = p.getStringSet(KEY_KNOWN_OPTIONAL, null)?.toSet().orEmpty()
        knownApps = p.getStringSet(KEY_KNOWN_APPS, null)?.toSet().orEmpty()
        val (disabled, skipped) = seed(
            p.getStringSet(KEY_DISABLED, null)?.toSet(),
            p.getStringSet(KEY_SKIPPED_APPS, null)?.toSet(),
            knownOptionalStored = p.contains(KEY_KNOWN_OPTIONAL),
            knownAppsStored = p.contains(KEY_KNOWN_APPS),
            existingUser = p.contains(KEY_PROFILE),
            catalogue = AppCatalogue.current.engine,
        )
        val loaded = SessionState(
            watchProfile = WatchProfile.entries.firstOrNull { it.name == p.getString(KEY_PROFILE, null) }
                ?: SessionState().watchProfile,
            packagePrefix = stored ?: PackagePrefix.generate(),
            prefixLocked = locked && stored != null,
            disabledPatches = disabled,
            skippedApps = skipped,
            restoredOutputs = p.getStringSet(KEY_RESTORED, null)?.toSet().orEmpty(),
        )
        prefs = p
        _state.value = loaded
        persist(p, loaded)
    }

    /**
     * A new catalogue replaced the loaded one while the process runs (`CatalogueUpdates.adoptPendingIfIdle`):
     * seeds its new `offByDefault` patterns and new optional apps right away, as the next start would, so no
     * build made before that start applies them. Choices the user made stay: only ids this setup never saw
     * are added. Does nothing before [init] (previews and unit tests have no stored setup to seed).
     */
    @Synchronized
    fun onCatalogueChanged(catalogue: Catalogue) {
        val p = prefs ?: return
        val current = _state.value
        val (disabled, skipped) = seed(
            current.disabledPatches, current.skippedApps,
            knownOptionalStored = true, knownAppsStored = true, existingUser = true, catalogue = catalogue,
        )
        val next = current.copy(disabledPatches = disabled, skippedApps = skipped)
        _state.value = next
        persist(p, next)
    }

    /** The one seeding path of [init] and [onCatalogueChanged]; updates the known sets and [newApps]. */
    private fun seed(
        disabled: Set<String>?, skipped: Set<String>?, knownOptionalStored: Boolean, knownAppsStored: Boolean,
        existingUser: Boolean, catalogue: Catalogue,
    ): Pair<Set<String>, Set<String>> {
        val (nextDisabled, nextKnownOptional) =
            seedOffByDefault(disabled, knownOptional.takeIf { knownOptionalStored }, catalogue)
        val apps = seedNewApps(skipped, knownApps.takeIf { knownAppsStored }, existingUser, catalogue)
        knownOptional = nextKnownOptional
        knownApps = apps.known
        _newApps.value = _newApps.value + apps.fresh
        return nextDisabled to apps.skipped
    }

    /** Back to the state before [init] (unit tests share this object across test classes). */
    @VisibleForTesting
    @Synchronized
    internal fun resetForTests() {
        prefs = null
        knownOptional = emptySet()
        knownApps = emptySet()
        _newApps.value = emptySet()
        _state.value = SessionState()
    }

    @Synchronized
    fun update(transform: (SessionState) -> SessionState) {
        val next = transform(_state.value)
        _state.value = next
        prefs?.let { persist(it, next) }
    }

    private fun persist(p: SharedPreferences, s: SessionState) {
        p.edit()
            .putString(KEY_PROFILE, s.watchProfile.name)
            .putString(KEY_PREFIX, s.packagePrefix)
            .putBoolean(KEY_LOCKED, s.prefixLocked)
            .putStringSet(KEY_DISABLED, s.disabledPatches.toSet())
            .putStringSet(KEY_KNOWN_OPTIONAL, knownOptional)
            .putStringSet(KEY_KNOWN_APPS, knownApps)
            .putStringSet(KEY_SKIPPED_APPS, s.skippedApps.toSet())
            .remove(KEY_LEGACY_SAMSUNG_HEALTH)
            .putStringSet(KEY_RESTORED, s.restoredOutputs.toSet())
            .apply()
    }
}
