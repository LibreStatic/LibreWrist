package io.openshm.patcher.adb

import java.io.File
import java.util.Properties

/**
 * What LibreWrist remembers about one paired device. [identitySha256] is the fingerprint of the local
 * key the pairing belongs to: when the key on disk is a different one (it was regenerated, forgotten,
 * or the app data was restored without it) the record is stale and the device counts as not paired.
 * None of this is secret; it never holds key material.
 */
data class AdbDeviceRecord(
    val role: AdbRole,
    val identitySha256: String,
    /** Last address that worked (the watch's IP). */
    val host: String? = null,
    /** The `adb-<serial>-` prefix of the device's mDNS instance name. */
    val guidPrefix: String? = null,
    /** Serial and model read after the first connection, compared on later connections. */
    val serial: String? = null,
    val model: String? = null,
    val pairedAt: Long? = null,
    /** Last real operation (keep-alive pings excluded). */
    val lastActivityAt: Long? = null,
) {
    /** True when this record belongs to the key with [fingerprint]. */
    fun isFor(fingerprint: String?): Boolean = fingerprint != null && identitySha256 == fingerprint
}

/** Where device records live; the real one is [FileAdbDeviceRecords], tests use [MemoryAdbDeviceRecords]. */
interface AdbDeviceRecordStore {
    fun get(role: AdbRole): AdbDeviceRecord?

    fun put(record: AdbDeviceRecord)

    fun remove(role: AdbRole)

    /** Applies [change] to the record of [role] atomically; null removes it. */
    fun update(role: AdbRole, change: (AdbDeviceRecord?) -> AdbDeviceRecord?)
}

class MemoryAdbDeviceRecords : AdbDeviceRecordStore {
    private val records = HashMap<AdbRole, AdbDeviceRecord>()

    @Synchronized override fun get(role: AdbRole) = records[role]

    @Synchronized override fun put(record: AdbDeviceRecord) {
        records[record.role] = record
    }

    @Synchronized override fun remove(role: AdbRole) {
        records.remove(role)
    }

    @Synchronized override fun update(role: AdbRole, change: (AdbDeviceRecord?) -> AdbDeviceRecord?) {
        val next = change(records[role])
        if (next == null) records.remove(role) else records[role] = next.copy(role = role)
    }
}

/** Device records in one properties file in the app's no-backup storage, written atomically. */
class FileAdbDeviceRecords(private val file: File) : AdbDeviceRecordStore {
    private val lock = Any()

    /** Only this process writes the file, so what it last read or wrote stays valid. */
    private var cache: Map<AdbRole, AdbDeviceRecord>? = null

    /** The file was written by a later LibreWrist ([SCHEMA] newer than this one): read it, never overwrite it. */
    private var newerSchema = false

    /** True once the file exists (the legacy import ran). */
    val exists: Boolean get() = file.isFile

    override fun get(role: AdbRole): AdbDeviceRecord? = synchronized(lock) { readAll()[role] }

    override fun put(record: AdbDeviceRecord) = update(record.role) { record }

    override fun remove(role: AdbRole) = update(role) { null }

    override fun update(role: AdbRole, change: (AdbDeviceRecord?) -> AdbDeviceRecord?) = synchronized(lock) {
        val all = readAll().toMutableMap()
        val before = all[role]
        val next = change(before)?.copy(role = role)
        if (next == before && file.isFile) return
        if (next == null) all.remove(role) else all[role] = next
        writeAll(all)
    }

    /** Writes the file even when empty, which marks the legacy import as done. */
    fun markInitialized() = synchronized(lock) {
        if (!file.isFile) writeAll(readAll())
    }

    private fun readAll(): Map<AdbRole, AdbDeviceRecord> = cache ?: load().also { cache = it }

    private fun load(): Map<AdbRole, AdbDeviceRecord> {
        if (!file.isFile) return emptyMap()
        val props = Properties()
        runCatching { file.inputStream().use(props::load) }
        newerSchema = (props.getProperty("schema")?.toIntOrNull() ?: SCHEMA) > SCHEMA
        return AdbRole.entries.mapNotNull { role ->
            val p = role.name.lowercase() + "."
            val identity = props.getProperty(p + "identity") ?: return@mapNotNull null
            role to AdbDeviceRecord(
                role = role,
                identitySha256 = identity,
                host = props.getProperty(p + "host"),
                guidPrefix = props.getProperty(p + "guidPrefix"),
                serial = props.getProperty(p + "serial"),
                model = props.getProperty(p + "model"),
                pairedAt = props.getProperty(p + "pairedAt")?.toLongOrNull(),
                lastActivityAt = props.getProperty(p + "lastActivityAt")?.toLongOrNull(),
            )
        }.toMap()
    }

    private fun writeAll(records: Map<AdbRole, AdbDeviceRecord>) {
        if (newerSchema) {
            cache = records.toMap() // this run only; the newer file stays as it is
            return
        }
        val props = Properties()
        props.setProperty("schema", SCHEMA.toString())
        for ((role, r) in records) {
            val p = role.name.lowercase() + "."
            props.setProperty(p + "identity", r.identitySha256)
            r.host?.let { props.setProperty(p + "host", it) }
            r.guidPrefix?.let { props.setProperty(p + "guidPrefix", it) }
            r.serial?.let { props.setProperty(p + "serial", it) }
            r.model?.let { props.setProperty(p + "model", it) }
            r.pairedAt?.let { props.setProperty(p + "pairedAt", it.toString()) }
            r.lastActivityAt?.let { props.setProperty(p + "lastActivityAt", it.toString()) }
        }
        PrivateFiles.writeProperties(file, props)
        cache = records.toMap()
    }

    companion object {
        /** The format this version writes. */
        const val SCHEMA = 1

        const val FILE = "adb-devices.properties"
    }
}
