package io.openshm.patcher.data

import android.content.Context
import android.content.SharedPreferences
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.MessageDigest

/*
 * A minimal record of what the setup changed that the devices cannot tell afterwards, for the revert:
 * which stock apps WE turned off (and which were already off), the previous value of a setting before we
 * changed it, and the signer of each app we installed. Kept in its own preference file, which the backup
 * rules leave out (it describes this phone's and this watch's state).
 */

/** The signer of an installed app as recorded: [sha256] (as the phone reads it) and [short] (as `dumpsys package` on the watch prints it). */
data class SignerRecord(val sha256: String, val short: String)

data class SetupJournalState(
    /** `DEVICE:package` of stock apps the setup turned off. */
    val stockDisabledByUs: Set<String> = emptySet(),
    /** `DEVICE:package` of stock apps that were already off when the setup looked. */
    val stockOffBefore: Set<String> = emptySet(),
    /** `DEVICE:setting key` to the value before the setup changed it (empty string: it was unset). */
    val previousSettings: Map<String, String> = emptyMap(),
    /** `DEVICE:package` to the signer of the copy the setup installed. */
    val signers: Map<String, SignerRecord> = emptyMap(),
    /** `DEVICE:package` of apps this journal saw installed where there was none (not updates of an earlier copy). */
    val freshInstalls: Set<String> = emptySet(),
) {
    fun stockDisabledByUs(device: Device, pkg: String) = key(device, pkg) in stockDisabledByUs
    fun stockOffBefore(device: Device, pkg: String) = key(device, pkg) in stockOffBefore
    fun previousSetting(device: Device, setting: String): String? = previousSettings[key(device, setting)]
    fun signer(device: Device, pkg: String): SignerRecord? = signers[key(device, pkg)]
    fun freshlyInstalled(device: Device, pkg: String) = key(device, pkg) in freshInstalls

    companion object {
        fun key(device: Device, name: String) = "${device.name}:$name"
    }
}

interface SetupJournal {
    fun read(): SetupJournalState

    /** The setup turned [pkg] off; recorded only when it was not already off before. */
    fun stockDisabled(device: Device, pkg: String)

    /** [pkg] was already off when the setup looked; ignored when the setup is the one that turned it off. */
    fun stockAlreadyOff(device: Device, pkg: String)

    /** [setting] is about to be changed from [previous] (null: unset); only the first value is kept. */
    fun settingChanged(device: Device, setting: String, previous: String?)

    /** The setup installed [pkg] signed by [signer]. */
    fun installed(device: Device, pkg: String, signer: SignerRecord)

    /**
     * [pkg] was installed where no copy was before, so whatever the setup finds off right after it was off
     * before LibreWrist touched anything (an earlier LibreWrist did not install it).
     */
    fun freshInstall(device: Device, pkg: String)

    /** [pkg] is gone (uninstalled by the revert or as a leftover). */
    fun removed(device: Device, pkg: String)

    /** The stock app [pkg] was turned back on. */
    fun stockEnabled(device: Device, pkg: String)

    /** The setup was undone completely. */
    fun clear()
}

/** A journal applying the rules of [SetupJournal] to an in-memory state; [persist] stores each new state. */
open class MemorySetupJournal(initial: SetupJournalState = SetupJournalState()) : SetupJournal {
    private var state = initial

    protected open fun persist(state: SetupJournalState) = Unit

    @Synchronized private fun change(transform: (SetupJournalState) -> SetupJournalState) {
        val next = transform(state)
        if (next != state) {
            state = next
            persist(next)
        }
    }

    @Synchronized override fun read(): SetupJournalState = state

    override fun stockDisabled(device: Device, pkg: String) = change { s ->
        val k = SetupJournalState.key(device, pkg)
        if (k in s.stockOffBefore) s else s.copy(stockDisabledByUs = s.stockDisabledByUs + k)
    }

    override fun stockAlreadyOff(device: Device, pkg: String) = change { s ->
        val k = SetupJournalState.key(device, pkg)
        if (k in s.stockDisabledByUs) s else s.copy(stockOffBefore = s.stockOffBefore + k)
    }

    override fun settingChanged(device: Device, setting: String, previous: String?) = change { s ->
        val k = SetupJournalState.key(device, setting)
        if (k in s.previousSettings) s else s.copy(previousSettings = s.previousSettings + (k to previous.orEmpty()))
    }

    override fun installed(device: Device, pkg: String, signer: SignerRecord) = change { s ->
        s.copy(signers = s.signers + (SetupJournalState.key(device, pkg) to signer))
    }

    override fun freshInstall(device: Device, pkg: String) = change { s -> s.copy(freshInstalls = s.freshInstalls + SetupJournalState.key(device, pkg)) }

    override fun removed(device: Device, pkg: String) = change { s ->
        val k = SetupJournalState.key(device, pkg)
        s.copy(signers = s.signers - k, freshInstalls = s.freshInstalls - k)
    }

    override fun stockEnabled(device: Device, pkg: String) = change { s ->
        val k = SetupJournalState.key(device, pkg)
        s.copy(stockDisabledByUs = s.stockDisabledByUs - k, stockOffBefore = s.stockOffBefore - k)
    }

    override fun clear() = change { SetupJournalState() }
}

/**
 * [MemorySetupJournal] backed by the `setup_journal` preferences. A journal written in a newer format
 * (by a later LibreWrist) is neither read nor overwritten: the revert then asks before each change, as
 * it does without a journal.
 */
class PrefsSetupJournal internal constructor(private val prefs: SharedPreferences) : MemorySetupJournal(load(prefs)) {
    override fun persist(state: SetupJournalState) {
        if (storedFormat(prefs) > RECORDS_FORMAT) return
        prefs.edit()
            .clear()
            .putInt(KEY_FORMAT, RECORDS_FORMAT)
            .putStringSet(KEY_STOCK_BY_US, state.stockDisabledByUs)
            .putStringSet(KEY_STOCK_BEFORE, state.stockOffBefore)
            .putStringSet(KEY_SETTINGS, state.previousSettings.map { (k, v) -> "$k=$v" }.toSet())
            .putStringSet(KEY_SIGNERS, state.signers.map { (k, v) -> "$k=${v.sha256}/${v.short}" }.toSet())
            .putStringSet(KEY_FRESH, state.freshInstalls)
            .apply()
    }

    companion object {
        private const val PREFS = "setup_journal"
        private const val KEY_STOCK_BY_US = "stockDisabledByUs"
        private const val KEY_STOCK_BEFORE = "stockOffBefore"
        private const val KEY_SETTINGS = "previousSettings"
        private const val KEY_SIGNERS = "signers"
        private const val KEY_FRESH = "freshInstalls"

        @Volatile
        private var instance: PrefsSetupJournal? = null

        /** The process-wide journal. */
        fun get(context: Context): PrefsSetupJournal = instance ?: synchronized(this) {
            instance ?: PrefsSetupJournal(context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)).also { instance = it }
        }

        private fun load(p: SharedPreferences) = if (storedFormat(p) > RECORDS_FORMAT) SetupJournalState() else SetupJournalState(
            stockDisabledByUs = p.getStringSet(KEY_STOCK_BY_US, emptySet()).orEmpty().toSet(),
            stockOffBefore = p.getStringSet(KEY_STOCK_BEFORE, emptySet()).orEmpty().toSet(),
            previousSettings = p.getStringSet(KEY_SETTINGS, emptySet()).orEmpty()
                .mapNotNull { e -> e.indexOf('=').takeIf { it > 0 }?.let { e.substring(0, it) to e.substring(it + 1) } }.toMap(),
            signers = p.getStringSet(KEY_SIGNERS, emptySet()).orEmpty().mapNotNull { e ->
                val at = e.lastIndexOf('=')
                val parts = if (at > 0) e.substring(at + 1).split('/') else emptyList()
                if (parts.size == 2) e.substring(0, at) to SignerRecord(parts[0], parts[1]) else null
            }.toMap(),
            freshInstalls = p.getStringSet(KEY_FRESH, emptySet()).orEmpty().toSet(),
        )
    }
}

/** The signer of our current signing key, or null while there is no key (never creates one). */
fun ownSigner(context: Context): SignerRecord? = try {
    val store = signingKeyStore(context)
    if (!store.exists()) null else signerOf(store.load().certificates.first().encoded)
} catch (e: IOException) {
    null
} catch (e: GeneralSecurityException) {
    null
} catch (e: RuntimeException) {
    null
}

/** The [SignerRecord] of a certificate given as DER bytes. */
fun signerOf(der: ByteArray): SignerRecord = SignerRecord(
    sha256 = MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { "%02x".format(it) },
    short = io.openshm.patcher.ui.screens.install.certificateShortHash(der),
)
