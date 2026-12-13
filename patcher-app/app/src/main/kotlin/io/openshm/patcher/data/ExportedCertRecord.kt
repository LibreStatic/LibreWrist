package io.openshm.patcher.data

import android.content.Context

/** The certificate digest of the signing key the user last exported or imported, to know when a backup is due. */
interface ExportedCertRecord {
    var sha256: String?
}

/** What the automatic backup remembers on top of [ExportedCertRecord]. All values are public (digests and a file name). */
interface KeyBackupRecord : ExportedCertRecord {
    /** The file name of the last automatic backup. */
    var backupFile: String?

    /** The last backup is only the private copy in app storage (the password manager did not take the password). */
    var backupPrivate: Boolean

    /** The file name of the last private copy of the key; kept even after a later public backup. */
    var privateBackupFile: String?

    /** The certificate digest whose password manager prompt the user declined: no automatic prompt again. */
    var declinedSha256: String?

    /** The certificate digest whose copy reached the Google account (end-to-end encrypted Block Store backup). */
    var cloudSha256: String?

    /** Whether the user wants a copy of the key in the Google account. Nothing is uploaded unless it is [CloudChoice.Allowed]. */
    var cloudChoice: CloudChoice

    /** An earlier version uploaded the key without asking: the user is told once and offered Keep or Delete. */
    var cloudNoticePending: Boolean

    /**
     * Why [cloudNoticePending] is set: true when the key came back from the Google account copy into an
     * install that had never been asked (the copy was the user's own earlier choice or an earlier
     * version's), false when an earlier version uploaded it without asking.
     */
    var cloudNoticeRestored: Boolean
}

/** The user's answer about the optional Google account copy of the signing key. */
enum class CloudChoice {
    /** Never asked: no upload. */
    Unasked,
    Allowed,
    Declined,
    ;

    companion object {
        fun parse(value: String?): CloudChoice? = entries.firstOrNull { it.name == value }
    }
}

/** The stored choice, or what an install from before the choice existed gets: see [migrateCloudChoice]. */
data class CloudChoiceMigration(val choice: CloudChoice, val noticePending: Boolean)

/**
 * The choice for a record written before [KeyBackupRecord.cloudChoice] existed. Earlier versions uploaded
 * the key without asking, so a record that says a copy reached the account ([cloudSha256] set) keeps it as
 * [CloudChoice.Allowed] and gets a one-time notice; anything else is [CloudChoice.Unasked].
 */
fun migrateCloudChoice(stored: String?, cloudSha256: String?): CloudChoiceMigration {
    CloudChoice.parse(stored)?.let { return CloudChoiceMigration(it, false) }
    return if (cloudSha256 != null) CloudChoiceMigration(CloudChoice.Allowed, true) else CloudChoiceMigration(CloudChoice.Unasked, false)
}

/** [ExportedCertRecord] in the "signing" SharedPreferences. Holds a public digest only. */
class PrefsExportedCertRecord(context: Context) : KeyBackupRecord {
    private val prefs = context.applicationContext.getSharedPreferences("signing", Context.MODE_PRIVATE)

    override var sha256: String?
        get() = prefs.getString(KEY, null)
        set(value) = prefs.edit().putString(KEY, value).apply()

    override var backupFile: String?
        get() = prefs.getString(BACKUP_FILE, null)
        set(value) = prefs.edit().putString(BACKUP_FILE, value).apply()

    override var backupPrivate: Boolean
        get() = prefs.getBoolean(BACKUP_PRIVATE, false)
        set(value) = prefs.edit().putBoolean(BACKUP_PRIVATE, value).apply()

    override var privateBackupFile: String?
        get() = prefs.getString(PRIVATE_FILE, null)
        set(value) = prefs.edit().putString(PRIVATE_FILE, value).apply()

    override var declinedSha256: String?
        get() = prefs.getString(DECLINED, null)
        set(value) = prefs.edit().putString(DECLINED, value).apply()

    override var cloudSha256: String?
        get() = prefs.getString(CLOUD, null)
        set(value) = prefs.edit().putString(CLOUD, value).apply()

    override var cloudChoice: CloudChoice
        get() {
            val stored = prefs.getString(CHOICE, null)
            CloudChoice.parse(stored)?.let { return it }
            val migrated = migrateCloudChoice(stored, cloudSha256)
            prefs.edit().putString(CHOICE, migrated.choice.name).putBoolean(NOTICE, migrated.noticePending).apply()
            return migrated.choice
        }
        set(value) = prefs.edit().putString(CHOICE, value.name).apply()

    override var cloudNoticePending: Boolean
        get() {
            cloudChoice // runs the migration first
            return prefs.getBoolean(NOTICE, false)
        }
        set(value) = prefs.edit().putBoolean(NOTICE, value).apply()

    override var cloudNoticeRestored: Boolean
        get() = prefs.getBoolean(NOTICE_RESTORED, false)
        set(value) = prefs.edit().putBoolean(NOTICE_RESTORED, value).apply()

    private companion object {
        const val CHOICE = "keyBackupCloudChoice"
        const val NOTICE = "keyBackupCloudNotice"
        const val NOTICE_RESTORED = "keyBackupCloudNoticeRestored"
        const val CLOUD = "keyBackupCloudSha256"
        const val KEY = "exportedCertSha256"
        const val BACKUP_FILE = "keyBackupFile"
        const val BACKUP_PRIVATE = "keyBackupPrivate"
        const val PRIVATE_FILE = "keyBackupPrivateFile"
        const val DECLINED = "keyBackupDeclinedSha256"
    }
}

/** True when a key exists whose certificate was never exported (or was replaced since). Does disk and crypto work. */
fun signingKeyBackupDue(store: SigningKeyStore, record: ExportedCertRecord): Boolean =
    try {
        store.exists() && store.certificateSha256() != record.sha256
    } catch (e: java.io.IOException) {
        false
    }
