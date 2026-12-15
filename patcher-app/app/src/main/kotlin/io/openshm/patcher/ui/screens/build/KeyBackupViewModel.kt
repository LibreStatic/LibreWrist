package io.openshm.patcher.ui.screens.build

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.openshm.patcher.data.CloudChoice
import io.openshm.patcher.data.CloudKeyBackup
import io.openshm.patcher.data.CredentialManagerPasswords
import io.openshm.patcher.data.KeyBackupRecord
import io.openshm.patcher.data.KeyBackup
import io.openshm.patcher.data.KeyBackupOutcome
import io.openshm.patcher.data.ManualKeyBackup
import io.openshm.patcher.data.cloudKeyBackup
import io.openshm.patcher.data.MediaStoreBackupFiles
import io.openshm.patcher.data.PrefsExportedCertRecord
import io.openshm.patcher.data.privateBackups
import io.openshm.patcher.data.signingKeyStore
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

fun KeyBackupOutcome.toStatus(): KeyBackupStatus = when (this) {
    KeyBackupOutcome.NoKey -> KeyBackupStatus.Hidden
    KeyBackupOutcome.AlreadyBackedUp, KeyBackupOutcome.Saved -> KeyBackupStatus.Saved
    KeyBackupOutcome.SavedPrivately -> KeyBackupStatus.PrivateOnly
    KeyBackupOutcome.SavedPrivatelyNoPasswordManager -> KeyBackupStatus.PrivateNoPasswordManager
    KeyBackupOutcome.PasswordDeclined -> KeyBackupStatus.Declined
    KeyBackupOutcome.PasswordNotSaved, KeyBackupOutcome.Failed -> KeyBackupStatus.Failed
}

/** The Google account row on the done screen, shown under the local backup outcome. */
enum class CloudPrompt {
    Hidden,

    /** The user was never asked: "Also keep a copy in your Google account?" */
    Ask,

    /** An earlier version uploaded the key without asking: say so once, with Keep and a way to delete it. */
    Notice,

    /** The key came back from the Google account copy into an install that was never asked: say so once, with Keep and Delete. */
    RestoredNotice,
}

/**
 * The consent logic of the Google account copy after a build, free of Android for tests. Nothing is
 * uploaded unless [KeyBackupRecord.cloudChoice] is Allowed; "No thanks" only records the answer and
 * deletes nothing (an existing copy may hold an earlier key; deleting it is a separate, explicit action
 * on the signing key screen).
 */
class CloudCopyFlow(private val record: KeyBackupRecord, private val cloud: CloudKeyBackup) {
    /** After the local backup: uploads when allowed and says which row to show. [keyShown] is false when there is no key. */
    suspend fun afterLocalBackup(keyShown: Boolean): CloudPrompt {
        if (!keyShown) return CloudPrompt.Hidden
        return when (record.cloudChoice) {
            CloudChoice.Allowed -> {
                saveQuietly()
                when {
                    !record.cloudNoticePending -> CloudPrompt.Hidden
                    record.cloudNoticeRestored -> CloudPrompt.RestoredNotice
                    else -> CloudPrompt.Notice
                }
            }
            CloudChoice.Unasked -> if (cloud.available()) CloudPrompt.Ask else CloudPrompt.Hidden
            CloudChoice.Declined -> CloudPrompt.Hidden
        }
    }

    suspend fun keep() {
        record.cloudChoice = CloudChoice.Allowed
        record.cloudNoticePending = false
        saveQuietly()
    }

    fun decline() {
        record.cloudChoice = CloudChoice.Declined
        record.cloudNoticePending = false
    }

    fun noticeSeen() {
        record.cloudNoticePending = false
    }

    private suspend fun saveQuietly() {
        try {
            cloud.save()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // Optional layer.
        }
    }
}

/**
 * Runs the automatic key backup once per done screen: it keeps the outcome across a rotation so the
 * password manager is not asked again. The Activity is needed only for the system prompt and is not kept.
 */
class KeyBackupViewModel(application: Application) : AndroidViewModel(application) {
    private val _status = MutableStateFlow(KeyBackupStatus.Hidden)
    val status: StateFlow<KeyBackupStatus> = _status.asStateFlow()
    private val _cloud = MutableStateFlow(CloudPrompt.Hidden)
    val cloud: StateFlow<CloudPrompt> = _cloud.asStateFlow()
    private val cloudFlow by lazy { getApplication<Application>().let { PrefsExportedCertRecord(it).let { r -> CloudCopyFlow(r, cloudKeyBackup(it, r)) } } }
    private var started = false

    /** [force] is the user pressing "Save backup": it runs even after a decline and clears it. */
    suspend fun run(activity: Context, force: Boolean = false) {
        if (force) {
            if (_status.value == KeyBackupStatus.Saving) return
        } else {
            if (started) return
            started = true
        }
        val app = getApplication<Application>()
        val backup = KeyBackup(
            signingKeyStore(app), PrefsExportedCertRecord(app), CredentialManagerPasswords(activity), MediaStoreBackupFiles(app), privateBackups(app),
        )
        val before = _status.value
        _status.value = KeyBackupStatus.Saving
        try {
            _status.value = backup.run(force).toStatus()
        } catch (e: CancellationException) {
            // Left the screen mid-way: the next visit starts over.
            started = false
            _status.value = if (force) before else KeyBackupStatus.Hidden
            throw e
        }
        // The optional Google account copy, after the outcome above so it can never change it; only with the user's consent.
        if (!force) _cloud.value = cloudFlow.afterLocalBackup(_status.value != KeyBackupStatus.Hidden)
    }

    /** "Keep a copy" on the done screen. */
    fun keepCloudCopy() {
        _cloud.value = CloudPrompt.Hidden
        viewModelScope.launch { cloudFlow.keep() }
    }

    /** "No thanks": records the answer; nothing is uploaded or deleted. */
    fun declineCloudCopy() {
        _cloud.value = CloudPrompt.Hidden
        cloudFlow.decline()
    }

    /** "Keep" on the notice about a copy an earlier version made. */
    fun cloudNoticeSeen() {
        _cloud.value = CloudPrompt.Hidden
        cloudFlow.noticeSeen()
    }

    /** Saves with a typed password (Android 13 and below, where the password manager is not used); the caller wipes both arrays. */
    suspend fun saveWithPassword(password: CharArray, confirm: CharArray): Boolean {
        val app = getApplication<Application>()
        val result = ManualKeyBackup(signingKeyStore(app), PrefsExportedCertRecord(app), MediaStoreBackupFiles(app)).save(password, confirm)
        if (result == ManualKeyBackup.Result.Saved) _status.value = KeyBackupStatus.Saved
        return result == ManualKeyBackup.Result.Saved
    }
}
