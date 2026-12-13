package io.openshm.patcher.adb

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Properties

/** Which device an ADB identity is for. */
enum class AdbRole { Watch, Phone }

/**
 * One local ADB identity bound to one device role: the key it presents and the name a pairing records
 * on the device (shown under Wireless debugging > Paired devices; fixed at pairing time, ASCII).
 */
class AdbIdentity(val role: AdbRole, val store: AdbKeyStore, val deviceName: String) {
    /** True when this identity is the original shared key (`noBackupFilesDir/adb`). */
    val isLegacy: Boolean get() = store.dir.name == AdbIdentityRegistry.LEGACY_DIR
}

/** How the phone's identity relates to the watch's. */
enum class PhoneKeyMode {
    /** The phone has its own key (`adb-phone`). */
    Separate,

    /** The phone still uses the original key it was paired with, shared with the watch, until it moves. */
    SharedLegacy,
}

/**
 * Which key each device uses, and the progressive move of the phone to a key of its own.
 *
 * - The watch always keeps the original key (`<base>/adb`), so updating LibreWrist never makes the
 *   watch pair again.
 * - The phone gets its own key (`<base>/adb-phone`, device name [PHONE_DEVICE_NAME]). A phone that
 *   was already paired with the original key keeps using it ([PhoneKeyMode.SharedLegacy]) until it
 *   has to pair again anyway (Android expired or revoked the pairing) or the user asked for a separate
 *   key; the pairing then uses the new key, and the mode is switched only after a verified successful
 *   connection ([adoptSeparatePhone]). Keys are never copied and the original key is never deleted
 *   by the move.
 * - When libadb's TLS context cannot be switched ([LibAdbTlsGate.isolationAvailable] false), both
 *   devices use the original key (the behaviour before this change), and [isolationAvailable] says so.
 *
 * The state is one small properties file in [baseDir] (the app's `noBackupFilesDir`), written
 * atomically, so it is never restored from a backup without the keys it describes.
 */
class AdbIdentityRegistry(
    private val baseDir: File,
    private val isolation: () -> Boolean = { LibAdbTlsGate.process.isolationAvailable },
) {
    private val file = File(baseDir, FILE)
    private val lock = Any()

    val legacyStore = AdbKeyStore(File(baseDir, LEGACY_DIR))
    val phoneStore = AdbKeyStore(File(baseDir, PHONE_DIR))

    /** The watch's identity: always the original key. */
    val watch = AdbIdentity(AdbRole.Watch, legacyStore, WATCH_DEVICE_NAME)

    private val legacyPhone = AdbIdentity(AdbRole.Phone, legacyStore, WATCH_DEVICE_NAME)
    private val separatePhone = AdbIdentity(AdbRole.Phone, phoneStore, PHONE_DEVICE_NAME)

    val isolationAvailable: Boolean get() = isolation()

    /**
     * Computes the initial state once, from what this install had before: a phone that trusted the
     * original key keeps it ([PhoneKeyMode.SharedLegacy]); otherwise the phone starts with its own key.
     * Creates and moves no key. Later calls do nothing.
     */
    fun initialize(phoneTrustsLegacyKey: Boolean) = synchronized(lock) {
        if (file.exists()) return
        val mode = if (phoneTrustsLegacyKey && legacyStore.exists()) PhoneKeyMode.SharedLegacy else PhoneKeyMode.Separate
        write(State(mode, separateRequested = false))
    }

    /** The persisted mode (before the isolation fallback). */
    fun phoneMode(): PhoneKeyMode = read().mode

    /** True when the phone uses the same key as the watch right now (shared mode, or the fallback). */
    fun phoneSharesWatchKey(): Boolean = phoneConnect().isLegacy

    /** The user asked to move the phone to its own key; the next phone attempt pairs with it. */
    fun separateRequested(): Boolean = read().let { it.mode == PhoneKeyMode.SharedLegacy && it.separateRequested }

    fun requestSeparatePhone(requested: Boolean) = synchronized(lock) {
        val state = read()
        if (state.mode == PhoneKeyMode.SharedLegacy && state.separateRequested != requested) {
            write(state.copy(separateRequested = requested))
        }
    }

    /** The key to reconnect to the phone with: the one it already trusts. */
    fun phoneConnect(): AdbIdentity = when {
        !isolationAvailable -> legacyPhone
        read().let { it.mode == PhoneKeyMode.SharedLegacy && !it.separateRequested } -> legacyPhone
        else -> separatePhone
    }

    /** The key a new phone pairing uses: the phone's own key whenever isolation works. */
    fun phonePairing(): AdbIdentity = if (isolationAvailable) separatePhone else legacyPhone

    /**
     * Records that the phone works with its own key. Call only after a verified successful connection
     * that used [identity]; anything else (the original key, isolation unavailable) changes nothing.
     */
    fun adoptSeparatePhone(identity: AdbIdentity): Boolean = synchronized(lock) {
        if (identity.role != AdbRole.Phone || identity.store.dir != phoneStore.dir || !isolationAvailable) return false
        val state = read()
        if (state.mode == PhoneKeyMode.Separate && !state.separateRequested) return false
        write(State(PhoneKeyMode.Separate, separateRequested = false))
        true
    }

    /**
     * "Forget on this phone" for the phone while it still shares the original key: LibreWrist stops
     * using that key for the phone (the watch still needs it, so it is not deleted).
     */
    fun detachPhoneFromLegacy() = synchronized(lock) {
        if (read().mode != PhoneKeyMode.Separate) write(State(PhoneKeyMode.Separate, separateRequested = false))
    }

    private data class State(val mode: PhoneKeyMode, val separateRequested: Boolean)

    private fun read(): State = synchronized(lock) {
        val props = Properties()
        if (file.isFile) runCatching { file.inputStream().use(props::load) }
        val mode = when (props.getProperty(KEY_MODE)) {
            MODE_SHARED -> PhoneKeyMode.SharedLegacy
            else -> PhoneKeyMode.Separate
        }
        State(mode, props.getProperty(KEY_REQUESTED) == "true")
    }

    private fun write(state: State) {
        val props = Properties()
        props.setProperty(KEY_SCHEMA, SCHEMA.toString())
        props.setProperty(KEY_MODE, if (state.mode == PhoneKeyMode.SharedLegacy) MODE_SHARED else MODE_SEPARATE)
        props.setProperty(KEY_REQUESTED, state.separateRequested.toString())
        PrivateFiles.writeProperties(file, props)
    }

    companion object {
        const val LEGACY_DIR = "adb"
        const val PHONE_DIR = "adb-phone"
        const val FILE = "adb-identities.properties"

        /** Name of the original key's pairings (watch, and phones paired before this change). */
        const val WATCH_DEVICE_NAME = "LibreWrist"

        /** Name of the phone's own key's pairing, so the user can tell it from an older entry. */
        const val PHONE_DEVICE_NAME = "LibreWrist phone"

        private const val SCHEMA = 2
        private const val KEY_SCHEMA = "schema"
        private const val KEY_MODE = "phone.mode"
        private const val KEY_REQUESTED = "phone.separateRequested"
        private const val MODE_SHARED = "shared-legacy"
        private const val MODE_SEPARATE = "separate"
    }
}

/** Small private files in the app's no-backup storage, written atomically (tmp, fsync, rename). */
internal object PrivateFiles {
    fun writeProperties(target: File, props: Properties) {
        val bytes = java.io.ByteArrayOutputStream().also { props.store(it, null) }.toByteArray()
        write(target, bytes)
    }

    fun write(target: File, bytes: ByteArray) {
        val dir = target.parentFile
        if (dir != null && !dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create ${dir.name}")
        val tmp = File(dir, target.name + ".tmp")
        tmp.delete()
        if (!tmp.createNewFile()) throw IOException("Cannot create ${target.name}")
        tmp.setReadable(false, false)
        tmp.setWritable(false, false)
        tmp.setReadable(true, true)
        tmp.setWritable(true, true)
        FileOutputStream(tmp).use {
            it.write(bytes)
            it.flush()
            it.fd.sync()
        }
        if (!tmp.renameTo(target)) {
            tmp.delete()
            throw IOException("Cannot store ${target.name}")
        }
    }
}
