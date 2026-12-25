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

/**
 * The keys that signed the watch settings helper on this phone, as dumpsys package on the watch prints a signer. It
 * tells which keys are ours, not where a helper is, so it only grows: no removed helper, other watch or new setup
 * makes an entry wrong, and a helper left on any watch is still recognised after a key change. It counts for no
 * other app.
 */
class TrustHelperSigners(private val prefs: SharedPreferences) {
    constructor(context: Context) : this(context.applicationContext.getSharedPreferences("trust_helper", Context.MODE_PRIVATE))

    fun read(): Set<String> = prefs.getStringSet(KEY, emptySet()).orEmpty().toSet()

    /** Stores [signer] before returning, as it must outlive the process; false when that fails. */
    fun record(signer: String): Boolean = synchronized(TrustHelperSigners::class.java) {
        // Also for a known one: after a failed write the preferences hold it in memory only. Without a change it is cheap.
        prefs.edit().putStringSet(KEY, read() + signer).commit()
    }

    private companion object {
        const val KEY = "signers"
    }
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

/** The format the preference stores below write; a newer one (from a later LibreWrist) is read conservatively. */
internal const val RECORDS_FORMAT = 1
internal const val KEY_FORMAT = "format"

/** The stored format of [prefs]: absent means the first one (nothing older was ever written). */
internal fun storedFormat(prefs: SharedPreferences): Int = prefs.getInt(KEY_FORMAT, RECORDS_FORMAT)

/**
 * [AppliedGrantStore] in the `applied_grants` preferences. A file written in a newer format is only read
 * (its keys may not match ours; a grant they list that reads missing still stays off) and never rewritten.
 */
class PrefsAppliedGrants(private val prefs: SharedPreferences) : AppliedGrantStore {
    constructor(context: Context) : this(context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE))

    private val readOnly: Boolean get() = storedFormat(prefs) > RECORDS_FORMAT

    @Synchronized override fun applied(outputId: String): Set<String> =
        if (outputId == KEY_FORMAT) emptySet() else prefs.getStringSet(outputId, emptySet()).orEmpty().toSet()

    @Synchronized override fun record(outputId: String, keys: Set<String>) {
        if (readOnly || outputId == KEY_FORMAT) return
        val current = applied(outputId)
        if (current.containsAll(keys)) return
        prefs.edit().putInt(KEY_FORMAT, RECORDS_FORMAT).putStringSet(outputId, current + keys).apply()
    }

    @Synchronized override fun forget(outputId: String, keys: Set<String>?) {
        if (readOnly || outputId == KEY_FORMAT) return
        val rest = if (keys == null) emptySet() else applied(outputId) - keys
        if (rest.isEmpty()) prefs.edit().remove(outputId).apply() else prefs.edit().putStringSet(outputId, rest).apply()
    }

    private companion object {
        const val PREFS = "applied_grants"
    }
}

/**
 * [ConsentStore] in the `install_consent` preferences. A confirmation stored in a newer format covers
 * nothing here (the review is shown again) and is replaced by the next confirmation.
 */
class PrefsConsent(private val prefs: SharedPreferences) : ConsentStore {
    constructor(context: Context) : this(context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE))

    @Synchronized override fun read(): ConsentRecord? {
        if (storedFormat(prefs) > RECORDS_FORMAT) return null
        val hash = prefs.getString(KEY_HASH, null) ?: return null
        return ConsentRecord(hash, prefs.getStringSet(KEY_ITEMS, emptySet()).orEmpty().toSet(), prefs.getLong(KEY_AT, 0L))
    }

    @Synchronized override fun write(record: ConsentRecord) {
        prefs.edit().clear().putInt(KEY_FORMAT, RECORDS_FORMAT)
            .putString(KEY_HASH, record.hash).putStringSet(KEY_ITEMS, record.items).putLong(KEY_AT, record.atMillis).apply()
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

/** The output ids [items] name (`app:DEVICE:<id>:…`, `grant:<id>:…`). */
internal fun consentOutputs(items: Set<String>): Set<String> = items.mapNotNullTo(mutableSetOf()) { item ->
    val parts = item.split(':')
    when (parts[0]) {
        "app" -> parts.getOrNull(2)
        "grant" -> parts.getOrNull(1)
        else -> null
    }
}

/**
 * [confirmed] merged into [stored]: what the stored confirmation says about the outputs of [confirmed] is
 * replaced by it, everything else it covered (other apps, stock apps, developer mode) is kept, so a review
 * of one app does not undo the confirmation of the others. A damaged stored record is dropped.
 */
internal fun mergeConsent(stored: ConsentRecord?, confirmed: Set<String>): Set<String> {
    if (stored == null || !stored.intact) return confirmed
    val outputs = consentOutputs(confirmed)
    val kept = stored.items.filter { item -> consentOutputs(setOf(item)).none { it in outputs } }
    return kept.toSet() + confirmed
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

    /** The user confirmed the plan made of [items]; merged into the earlier confirmation (see [mergeConsent]). */
    @Synchronized
    fun confirm(items: Set<String>, atMillis: Long = System.currentTimeMillis()) {
        val merged = mergeConsent(_record.value, items)
        val record = ConsentRecord(consentHash(merged), merged, atMillis)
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
