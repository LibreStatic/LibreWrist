package io.openshm.patcher.data

import android.content.Context
import android.content.SharedPreferences
import io.openshm.patcher.ui.screens.install.ConsentRecord
import io.openshm.patcher.ui.screens.install.consentHash
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/*
 * What the install steps remember between runs: the grants each output got (so a grant the user turned off
 * later is recognised and left off) and the last confirmed plan (so an unchanged plan runs without a new
 * review). Both live in their own preference files, which the backup rules leave out: they describe this
 * phone's and this watch's state, not a choice to carry to a new phone.
 */

/** The grants (by `grantKey`) applied to each output by an earlier run. */
interface AppliedGrantStore {
    fun applied(outputId: String): Set<String>

    /** Adds [keys] to what [outputId] got. */
    fun record(outputId: String, keys: Set<String>)

    /** Forgets [keys] of [outputId], or everything it got when [keys] is null (the app was removed). */
    fun forget(outputId: String, keys: Set<String>? = null)
}

/** The last confirmed plan. */
interface ConsentStore {
    fun read(): ConsentRecord?
    fun write(record: ConsentRecord)
    fun clear()
}

class MemoryAppliedGrants : AppliedGrantStore {
    private val map = HashMap<String, Set<String>>()

    @Synchronized override fun applied(outputId: String): Set<String> = map[outputId].orEmpty()

    @Synchronized override fun record(outputId: String, keys: Set<String>) {
        if (keys.isNotEmpty()) map[outputId] = map[outputId].orEmpty() + keys
    }

    @Synchronized override fun forget(outputId: String, keys: Set<String>?) {
        if (keys == null) map.remove(outputId) else map[outputId] = map[outputId].orEmpty() - keys
    }
}

class MemoryConsent(private var record: ConsentRecord? = null) : ConsentStore {
    @Synchronized override fun read(): ConsentRecord? = record
    @Synchronized override fun write(record: ConsentRecord) { this.record = record }
    @Synchronized override fun clear() { record = null }
}

class PrefsAppliedGrants(private val prefs: SharedPreferences) : AppliedGrantStore {
    constructor(context: Context) : this(context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE))

    @Synchronized override fun applied(outputId: String): Set<String> = prefs.getStringSet(outputId, emptySet()).orEmpty().toSet()

    @Synchronized override fun record(outputId: String, keys: Set<String>) {
        val current = applied(outputId)
        if (current.containsAll(keys)) return
        prefs.edit().putStringSet(outputId, current + keys).apply()
    }

    @Synchronized override fun forget(outputId: String, keys: Set<String>?) {
        val rest = if (keys == null) emptySet() else applied(outputId) - keys
        if (rest.isEmpty()) prefs.edit().remove(outputId).apply() else prefs.edit().putStringSet(outputId, rest).apply()
    }

    private companion object {
        const val PREFS = "applied_grants"
    }
}

class PrefsConsent(private val prefs: SharedPreferences) : ConsentStore {
    constructor(context: Context) : this(context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE))

    @Synchronized override fun read(): ConsentRecord? {
        val hash = prefs.getString(KEY_HASH, null) ?: return null
        return ConsentRecord(hash, prefs.getStringSet(KEY_ITEMS, emptySet()).orEmpty().toSet(), prefs.getLong(KEY_AT, 0L))
    }

    @Synchronized override fun write(record: ConsentRecord) {
        prefs.edit().putString(KEY_HASH, record.hash).putStringSet(KEY_ITEMS, record.items).putLong(KEY_AT, record.atMillis).apply()
    }

    @Synchronized override fun clear() {
        prefs.edit().clear().apply()
    }

    private companion object {
        const val PREFS = "install_consent"
        const val KEY_HASH = "hash"
        const val KEY_ITEMS = "items"
        const val KEY_AT = "at"
    }
}

/**
 * The last confirmed plan, process-wide, so every install screen sees a confirmation given on the review
 * screen right away. [attach] binds it to its store once (the first screen that needs it does).
 */
object InstallConsent {
    private val _record = MutableStateFlow<ConsentRecord?>(null)
    val record: StateFlow<ConsentRecord?> = _record.asStateFlow()

    @Volatile
    private var store: ConsentStore? = null

    @Synchronized
    fun attach(store: ConsentStore) {
        if (this.store != null) return
        this.store = store
        _record.value = store.read()
    }

    /** Replaces the store (tests). */
    @Synchronized
    internal fun reset(store: ConsentStore?) {
        this.store = store
        _record.value = store?.read()
    }

    /** True when the confirmed plan covers [items] (see [ConsentRecord.covers]). */
    fun covers(items: Set<String>): Boolean = _record.value?.covers(items) == true

    /** The user confirmed the plan made of [items]. */
    @Synchronized
    fun confirm(items: Set<String>, atMillis: Long = System.currentTimeMillis()) {
        val record = ConsentRecord(consentHash(items), items, atMillis)
        store?.write(record)
        _record.value = record
    }

    /** The setup was undone: nothing is confirmed any more. */
    @Synchronized
    fun clear() {
        store?.clear()
        _record.value = null
    }
}
