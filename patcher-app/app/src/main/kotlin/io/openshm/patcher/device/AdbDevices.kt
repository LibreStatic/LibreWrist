package io.openshm.patcher.device

import android.content.Context
import io.openshm.patcher.adb.AdbDeviceRecord
import io.openshm.patcher.adb.AdbDeviceRecordStore
import io.openshm.patcher.adb.AdbIdentity
import io.openshm.patcher.adb.AdbIdentityRegistry
import io.openshm.patcher.adb.AdbKeyStore
import io.openshm.patcher.adb.AdbRole
import io.openshm.patcher.adb.FileAdbDeviceRecords
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * The app's ADB identities and device records, both in `noBackupFilesDir` next to the keys (so a
 * restore never brings back records without their keys). Created once per process; the first creation
 * after an update imports what older versions kept in SharedPreferences, without deleting it (a
 * downgrade still finds it).
 */
object AdbDevices {
    private const val WATCH_PREFS = "watch"
    private const val TRUST_PREFS = "self_adb"

    @Volatile
    private var identities: AdbIdentityRegistry? = null

    @Volatile
    private var records: FileAdbDeviceRecords? = null

    private val fingerprints = ConcurrentHashMap<String, String>()

    fun identities(context: Context): AdbIdentityRegistry {
        ensure(context)
        return identities!!
    }

    fun records(context: Context): AdbDeviceRecordStore {
        ensure(context)
        return records!!
    }

    /** SHA-256 fingerprint of [store]'s key, cached; null when there is no key yet (never creates one). */
    fun fingerprint(store: AdbKeyStore): String? {
        val path = store.dir.absolutePath
        fingerprints[path]?.let { return it }
        val fp = runCatching { store.fingerprintIfExists() }.getOrNull() ?: return null
        fingerprints[path] = fp
        return fp
    }

    /** Call after a key was created, deleted or replaced. */
    fun invalidateFingerprints() = fingerprints.clear()

    /** The watch's record, bound to the watch key: a record of another key reads as no pairing. */
    fun watchStore(context: Context): WatchHostStore =
        RecordWatchHostStore(records(context)) { fresh ->
            if (fresh) invalidateFingerprints()
            fingerprint(identities(context).watch.store)
        }

    @Synchronized
    private fun ensure(context: Context) {
        if (identities != null) return
        val app = context.applicationContext
        val base = app.noBackupFilesDir
        val registry = AdbIdentityRegistry(base)
        val file = FileAdbDeviceRecords(File(base, FileAdbDeviceRecords.FILE))
        val watchPrefs = app.getSharedPreferences(WATCH_PREFS, Context.MODE_PRIVATE)
        val trusted = app.getSharedPreferences(TRUST_PREFS, Context.MODE_PRIVATE).getBoolean("trusted", false)
        if (!file.exists) {
            importLegacy(
                records = file,
                legacyFingerprint = runCatching { registry.legacyStore.fingerprintIfExists() }.getOrNull(),
                watchHost = watchPrefs.getString("host", null),
                watchSerialPrefix = watchPrefs.getString("serialPrefix", null),
                phoneTrusted = trusted,
            )
            file.markInitialized()
        }
        registry.initialize(phoneTrustsLegacyKey = trusted)
        records = file
        identities = registry
    }

    /**
     * Turns what older versions stored in SharedPreferences into records bound to the original key.
     * Without that key on disk (the app data was restored, or it was lost) nothing is imported: the
     * old pairing cannot work, so the device counts as not paired. The preferences are left as they are.
     */
    internal fun importLegacy(
        records: AdbDeviceRecordStore,
        legacyFingerprint: String?,
        watchHost: String?,
        watchSerialPrefix: String?,
        phoneTrusted: Boolean,
    ) {
        if (legacyFingerprint == null) return
        if (watchHost != null && records.get(AdbRole.Watch) == null) {
            records.put(AdbDeviceRecord(AdbRole.Watch, legacyFingerprint, host = watchHost, guidPrefix = watchSerialPrefix))
        }
        if (phoneTrusted && records.get(AdbRole.Phone) == null) {
            records.put(AdbDeviceRecord(AdbRole.Phone, legacyFingerprint))
        }
    }

    /** The phone trusts [identity] now (a verified self-ADB connection): remember it. */
    fun recordPhone(context: Context, identity: AdbIdentity, now: Long = System.currentTimeMillis()) {
        val fp = fingerprint(identity.store) ?: return
        records(context).update(AdbRole.Phone) { old ->
            if (old != null && old.isFor(fp)) old.copy(lastActivityAt = now)
            else AdbDeviceRecord(AdbRole.Phone, fp, pairedAt = now, lastActivityAt = now)
        }
    }

    /** True when the phone's record belongs to the key LibreWrist reconnects to it with. */
    fun phonePaired(context: Context): Boolean {
        val fp = fingerprint(identities(context).phoneConnect().store) ?: return false
        return records(context).get(AdbRole.Phone)?.isFor(fp) == true
    }
}

/**
 * [WatchHostStore] over the watch's [AdbDeviceRecord]. A record written for another key (regenerated,
 * forgotten, restored) counts as no pairing. [fingerprint] (true = re-read the key) gives the watch
 * key's fingerprint, null while it does not exist.
 */
internal class RecordWatchHostStore(
    private val records: AdbDeviceRecordStore,
    private val now: () -> Long = System::currentTimeMillis,
    private val fingerprint: (fresh: Boolean) -> String?,
) : WatchHostStore {
    private fun current(): AdbDeviceRecord? = records.get(AdbRole.Watch)?.takeIf { it.isFor(fingerprint(false)) }

    private fun edit(change: (AdbDeviceRecord) -> AdbDeviceRecord) {
        val fp = fingerprint(false) ?: return
        records.update(AdbRole.Watch) { old -> change(old?.takeIf { it.isFor(fp) } ?: AdbDeviceRecord(AdbRole.Watch, fp)) }
    }

    override var host: String?
        get() = current()?.host
        set(value) = edit { it.copy(host = value) }

    override var serialPrefix: String?
        get() = current()?.guidPrefix
        set(value) = edit { it.copy(guidPrefix = value) }

    override var serial: String?
        get() = current()?.serial
        set(value) = edit { it.copy(serial = value) }

    override var model: String?
        get() = current()?.model
        set(value) = edit { it.copy(model = value) }

    override var lastActivityAt: Long?
        get() = current()?.lastActivityAt
        set(value) = edit { it.copy(lastActivityAt = value) }

    /** The pairing just created the key (on a first pairing): re-read it, then start a fresh record. */
    override fun paired(host: String) {
        val fp = fingerprint(true) ?: return
        records.put(AdbDeviceRecord(AdbRole.Watch, fp, host = host, pairedAt = now()))
    }

    override fun clear() = records.remove(AdbRole.Watch)
}
