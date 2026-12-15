package io.openshm.patcher

import io.openshm.patcher.build.FirstKeyDecision
import io.openshm.patcher.build.firstKeyDecision
import io.openshm.patcher.data.CloudChoice
import io.openshm.patcher.data.CloudChoiceMigration
import io.openshm.patcher.data.CloudKeyBackup
import io.openshm.patcher.data.CloudRestoreResult
import io.openshm.patcher.data.CloudSaveResult
import io.openshm.patcher.data.KeyBackupRecord
import io.openshm.patcher.data.SigningKeyStore
import io.openshm.patcher.data.migrateCloudChoice
import io.openshm.patcher.ui.screens.build.CloudCopyFlow
import io.openshm.patcher.ui.screens.build.CloudPrompt
import io.openshm.patcher.ui.screens.build.cloudNoticeText
import io.openshm.patcher.ui.screens.signingkey.CloudStatus
import io.openshm.patcher.ui.screens.signingkey.SigningKeyPresenter
import java.io.File
import java.nio.file.Files
import javax.crypto.KeyGenerator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Google account copy of the signing key is opt-in: nothing is uploaded unless the user allowed it,
 * declining never deletes or overwrites anything, and a copy that holds another key (the reinstall case)
 * is never replaced without an explicit user action.
 */
class CloudConsentTest {
    private class Record(
        override var sha256: String? = null,
        override var backupFile: String? = null,
        override var declinedSha256: String? = null,
        override var cloudSha256: String? = null,
        override var backupPrivate: Boolean = false,
        override var privateBackupFile: String? = null,
        override var cloudChoice: CloudChoice = CloudChoice.Unasked,
        override var cloudNoticePending: Boolean = false,
        override var cloudNoticeRestored: Boolean = false,
    ) : KeyBackupRecord

    private val wrap = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val dirs = mutableListOf<File>()
    private val vault = FakeKeyVault()

    private fun newDir() = Files.createTempDirectory("consent-test").toFile().also { dirs += it }
    private fun keyStore(withKey: Boolean = true) = SigningKeyStore(newDir()) { wrap }.also { if (withKey) it.load() }
    private fun cloud(store: SigningKeyStore, record: KeyBackupRecord) = CloudKeyBackup(store, record, vault, Dispatchers.Unconfined)

    @After fun tearDown() = dirs.forEach { it.deleteRecursively() }

    // ---- uploads only with consent ----

    @Test fun saveIsRefusedUnlessTheUserAllowedIt() = runBlocking {
        val store = keyStore()
        for (choice in listOf(CloudChoice.Unasked, CloudChoice.Declined)) {
            val record = Record(cloudChoice = choice)
            assertEquals(CloudSaveResult.NotAllowed, cloud(store, record).save())
            assertEquals(CloudSaveResult.NotAllowed, cloud(store, record).save(replaceForeign = true))
            assertNull(record.cloudSha256)
        }
        assertTrue(vault.writes.isEmpty())
        assertTrue(vault.deletes.isEmpty())
    }

    @Test fun aDeclinedBackupNeverUploadsByAnyPath() = runBlocking {
        val store = keyStore()
        val record = Record(cloudChoice = CloudChoice.Declined)
        val backup = cloud(store, record)
        // The done screen.
        val flow = CloudCopyFlow(record, backup)
        assertEquals(CloudPrompt.Hidden, flow.afterLocalBackup(keyShown = true))
        // The signing key screen: opening it, syncing, and an import that replaces the key.
        val presenter = SigningKeyPresenter(store, record, Dispatchers.Unconfined, cloud = backup)
        presenter.start()
        presenter.syncCloud()
        presenter.syncCloud(replaceForeign = true)
        val other = keyStore()
        val password = "a-long-password".toCharArray()
        val bytes = other.exportPkcs12(password.copyOf())
        presenter.submitImport(password.copyOf())
        presenter.inspectFile { bytes }
        presenter.confirmImport()
        assertEquals(other.certificateSha256(), store.certificateSha256())
        assertTrue("nothing may be written: ${vault.writes}", vault.writes.isEmpty())
        assertEquals(CloudChoice.Declined, record.cloudChoice)
        assertEquals(CloudStatus.None, presenter.state.value.cloud)
    }

    @Test fun anUnaskedInstallIsAskedOnceAndNoThanksOnlyRecordsTheAnswer() = runBlocking {
        val store = keyStore()
        // An earlier copy (maybe of another key) is in the vault: "No thanks" must not touch it.
        val donor = keyStore()
        cloud(donor, Record(cloudChoice = CloudChoice.Allowed)).save()
        val before = vault.entries.mapValues { it.value.copyOf() }
        vault.writes.clear()
        vault.deletes.clear()
        val record = Record()
        val flow = CloudCopyFlow(record, cloud(store, record))
        assertEquals(CloudPrompt.Ask, flow.afterLocalBackup(keyShown = true))
        assertEquals(CloudPrompt.Hidden, flow.afterLocalBackup(keyShown = false))
        flow.decline()
        assertEquals(CloudChoice.Declined, record.cloudChoice)
        assertEquals(CloudPrompt.Hidden, flow.afterLocalBackup(keyShown = true))
        assertTrue(vault.writes.isEmpty())
        assertTrue(vault.deletes.isEmpty())
        assertEquals(before.keys, vault.entries.keys)
    }

    @Test fun keepAllowsAndUploads() = runBlocking {
        val store = keyStore()
        val record = Record()
        val flow = CloudCopyFlow(record, cloud(store, record))
        flow.keep()
        assertEquals(CloudChoice.Allowed, record.cloudChoice)
        assertEquals(store.certificateSha256(), record.cloudSha256)
        assertTrue(vault.writes.contains(CloudKeyBackup.META_KEY))
    }

    @Test fun withoutPlayServicesNothingIsAsked() = runBlocking {
        vault.isAvailable = false
        val record = Record()
        assertEquals(CloudPrompt.Hidden, CloudCopyFlow(record, cloud(keyStore(), record)).afterLocalBackup(keyShown = true))
    }

    // ---- migration of existing installs ----

    @Test fun migrationKeepsAnExistingUploadAndAsksTheRest() {
        assertEquals(CloudChoiceMigration(CloudChoice.Allowed, true), migrateCloudChoice(null, "ab".repeat(32)))
        assertEquals(CloudChoiceMigration(CloudChoice.Unasked, false), migrateCloudChoice(null, null))
        assertEquals(CloudChoiceMigration(CloudChoice.Declined, false), migrateCloudChoice("Declined", "ab".repeat(32)))
        assertEquals(CloudChoiceMigration(CloudChoice.Allowed, false), migrateCloudChoice("Allowed", null))
        assertEquals(CloudChoiceMigration(CloudChoice.Unasked, false), migrateCloudChoice("garbage", null))
    }

    @Test fun aMigratedInstallSeesTheNoticeOnceAndKeepsUploading() = runBlocking {
        val store = keyStore()
        val migrated = migrateCloudChoice(null, "ab".repeat(32))
        val record = Record(cloudChoice = migrated.choice, cloudNoticePending = migrated.noticePending)
        val flow = CloudCopyFlow(record, cloud(store, record))
        assertEquals(CloudPrompt.Notice, flow.afterLocalBackup(keyShown = true))
        assertTrue(vault.writes.contains(CloudKeyBackup.META_KEY))
        flow.noticeSeen()
        assertEquals(CloudPrompt.Hidden, flow.afterLocalBackup(keyShown = true))
        assertEquals(CloudChoice.Allowed, record.cloudChoice)
        assertFalse("a migrated upload is not called a restore", record.cloudNoticeRestored)
    }

    @Test fun aRestoredKeyGetsTheRestoredNoticeNotTheWithoutAskingOne() = runBlocking {
        val donor = keyStore()
        cloud(donor, Record(cloudChoice = CloudChoice.Allowed)).save()
        val record = Record(cloudChoice = CloudChoice.Unasked)
        val fresh = keyStore(withKey = false)
        assertTrue(cloud(fresh, record).restoreIfNoKey() is CloudRestoreResult.Restored)
        val flow = CloudCopyFlow(record, cloud(fresh, record))
        assertEquals(CloudPrompt.RestoredNotice, flow.afterLocalBackup(keyShown = true))
        flow.noticeSeen()
        assertEquals(CloudPrompt.Hidden, flow.afterLocalBackup(keyShown = true))

        val presenterRecord = Record(cloudChoice = CloudChoice.Allowed, cloudNoticePending = true, cloudNoticeRestored = true)
        val presenter = SigningKeyPresenter(fresh, presenterRecord, Dispatchers.Unconfined, cloud = cloud(fresh, presenterRecord))
        presenter.start()
        assertTrue(presenter.state.value.cloudNotice)
        assertTrue(presenter.state.value.cloudNoticeRestored)
        assertEquals(R.string.privacy_cloud_notice_restored, cloudNoticeText(restored = true))
        assertEquals(R.string.privacy_cloud_notice, cloudNoticeText(restored = false))
    }

    // ---- restore keeps the user's choice ----

    @Test fun restoreSetsAllowedOnlyFromUnasked() = runBlocking {
        val donor = keyStore()
        cloud(donor, Record(cloudChoice = CloudChoice.Allowed)).save()
        val sha = donor.certificateSha256()
        for ((before, after) in listOf(
            CloudChoice.Unasked to CloudChoice.Allowed,
            CloudChoice.Declined to CloudChoice.Declined,
            CloudChoice.Allowed to CloudChoice.Allowed,
        )) {
            val record = Record(cloudChoice = before)
            val fresh = keyStore(withKey = false)
            assertEquals(CloudRestoreResult.Restored(sha), cloud(fresh, record).restoreIfNoKey())
            assertEquals("from $before", after, record.cloudChoice)
            assertEquals("notice from $before", before == CloudChoice.Unasked, record.cloudNoticePending)
            assertEquals("restored notice from $before", before == CloudChoice.Unasked, record.cloudNoticeRestored)
        }
    }

    // ---- the Google copy is never overwritten by a different key ----

    @Test fun aReinstallWithANewKeyAndAnEmptyRecordDoesNotOverwriteTheOldCopy() = runBlocking {
        val old = keyStore()
        cloud(old, Record(cloudChoice = CloudChoice.Allowed)).save()
        vault.writes.clear()
        // Reinstall: the signing prefs are not in any backup, so the record is empty; the user allows the copy again.
        val fresh = keyStore()
        val record = Record(cloudChoice = CloudChoice.Allowed)
        assertEquals(CloudSaveResult.Differs, cloud(fresh, record).save())
        assertTrue(vault.writes.isEmpty())
        assertEquals(old.certificateSha256(), cloud(fresh, record).storedCertificateSha256())
    }

    @Test fun anUnreadableVaultIsNeverWrittenOver() = runBlocking {
        val old = keyStore()
        cloud(old, Record(cloudChoice = CloudChoice.Allowed)).save()
        vault.writes.clear()
        vault.failRetrieve = true
        val record = Record(cloudChoice = CloudChoice.Allowed)
        assertEquals(CloudSaveResult.Unavailable, cloud(keyStore(), record).save())
        assertTrue(vault.writes.isEmpty())
        vault.failRetrieve = false
        assertEquals(old.certificateSha256(), cloud(old, Record()).storedCertificateSha256())
    }

    @Test fun deleteAllRemovesTheCommitFirstAndClearsTheRecord() = runBlocking {
        val store = keyStore()
        val record = Record(cloudChoice = CloudChoice.Allowed)
        cloud(store, record).save()
        vault.deletes.clear()
        assertTrue(cloud(store, record).deleteAll())
        assertEquals(listOf(CloudKeyBackup.META_KEY), vault.deletes[0])
        assertEquals((0 until CloudKeyBackup.MAX_CHUNKS).map(CloudKeyBackup::chunkKey), vault.deletes[1])
        assertTrue(vault.entries.isEmpty())
        assertNull(record.cloudSha256)
        vault.failing = true
        assertFalse(cloud(store, record).deleteAll())
    }

    @Test fun presenterSwitchOffAsksThenDeletesAndStopsUploads() = runBlocking {
        val store = keyStore()
        val record = Record(cloudChoice = CloudChoice.Allowed)
        val presenter = SigningKeyPresenter(store, record, Dispatchers.Unconfined, cloud = cloud(store, record))
        presenter.start()
        assertEquals(CloudStatus.Saved, presenter.state.value.cloud)
        presenter.setCloudCopy(false)
        assertTrue(presenter.state.value.cloudConfirmDelete)
        assertEquals("nothing happens before the confirmation", CloudChoice.Allowed, record.cloudChoice)
        assertTrue(vault.entries.isNotEmpty())
        presenter.deleteCloudCopy()
        assertEquals(CloudChoice.Declined, record.cloudChoice)
        assertTrue(vault.entries.isEmpty())
        assertFalse(presenter.state.value.cloudStored)
        vault.writes.clear()
        presenter.syncCloud()
        assertTrue(vault.writes.isEmpty())
        presenter.setCloudCopy(true)
        assertEquals(CloudChoice.Allowed, record.cloudChoice)
        assertTrue(vault.writes.contains(CloudKeyBackup.META_KEY))
    }

    @Test fun presenterWarnsWhenTheStoredCopyIsAnotherKey() = runBlocking {
        val old = keyStore()
        cloud(old, Record(cloudChoice = CloudChoice.Allowed)).save()
        val store = keyStore()
        val record = Record(cloudChoice = CloudChoice.Allowed)
        val presenter = SigningKeyPresenter(store, record, Dispatchers.Unconfined, cloud = cloud(store, record))
        presenter.start()
        assertEquals(CloudStatus.Differs, presenter.state.value.cloud)
        assertTrue(presenter.state.value.cloudStoredOtherKey)
    }

    // ---- first-key guard ----

    @Test fun firstKeyDecisionTable() {
        val restored = CloudRestoreResult.Restored("ab")
        data class Row(val exists: Boolean, val restore: CloudRestoreResult?, val play: Boolean, val chose: Boolean, val expected: FirstKeyDecision)
        val rows = listOf(
            Row(true, null, true, false, FirstKeyDecision.UseExisting),
            Row(false, CloudRestoreResult.KeyExists, true, false, FirstKeyDecision.UseExisting),
            Row(false, restored, true, false, FirstKeyDecision.UseExisting),
            Row(false, CloudRestoreResult.NotFound, true, false, FirstKeyDecision.Create),
            Row(false, CloudRestoreResult.NotFound, false, false, FirstKeyDecision.Create),
            Row(false, CloudRestoreResult.Unavailable, false, false, FirstKeyDecision.Create),
            Row(false, CloudRestoreResult.Failed, false, false, FirstKeyDecision.Create),
            Row(false, null, false, false, FirstKeyDecision.Create),
            Row(false, CloudRestoreResult.Unavailable, true, false, FirstKeyDecision.Block),
            Row(false, CloudRestoreResult.Failed, true, false, FirstKeyDecision.Block),
            Row(false, null, true, false, FirstKeyDecision.Block),
            Row(false, CloudRestoreResult.Unavailable, true, true, FirstKeyDecision.Create),
            Row(false, CloudRestoreResult.Failed, true, true, FirstKeyDecision.Create),
            Row(false, null, true, true, FirstKeyDecision.Create),
        )
        for (r in rows) assertEquals(r.toString(), r.expected, firstKeyDecision(r.exists, r.restore, r.play, r.chose))
    }

    @Test fun aVaultThatDoesNotAnswerIsUnavailableNotNotFound() = runBlocking {
        val donor = keyStore()
        cloud(donor, Record(cloudChoice = CloudChoice.Allowed)).save()
        vault.failRetrieve = true
        val fresh = keyStore(withKey = false)
        assertEquals(CloudRestoreResult.Unavailable, cloud(fresh, Record()).restoreIfNoKey())
        assertFalse(fresh.exists())
        vault.failRetrieve = false
        vault.entries.remove(CloudKeyBackup.chunkKey(0))
        assertEquals(CloudRestoreResult.Failed, cloud(fresh, Record()).restoreIfNoKey())
        vault.entries.clear()
        assertEquals(CloudRestoreResult.NotFound, cloud(fresh, Record()).restoreIfNoKey())
    }
}
