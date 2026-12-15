package io.openshm.patcher.build

import io.openshm.patcher.data.CloudRestoreResult

/** What a build does when it needs the signing key. */
enum class FirstKeyDecision {
    /** A key is there (it existed, or it just came back from the Google account). */
    UseExisting,

    /** No key anywhere we could look: the first key is created. */
    Create,

    /** A copy may exist in the Google account but could not be checked: the user decides (retry, import, or new key). */
    Block,
}

/**
 * Whether a build may create a new signing key. A new key cannot update apps signed with an earlier one,
 * so it is never created silently while an earlier copy might exist: when Play services is installed but
 * the account copy could not be checked ([restore] Unavailable, Failed or null for an unexpected error),
 * the build stops and asks, unless the user already chose to create a new key ([userChoseNewKey]).
 * Without Play services there is no account copy to wait for, and [CloudRestoreResult.NotFound] means
 * the account answered and has none: both create the key as before.
 */
fun firstKeyDecision(
    keyExists: Boolean,
    restore: CloudRestoreResult?,
    playServicesInstalled: Boolean,
    userChoseNewKey: Boolean,
): FirstKeyDecision = when {
    keyExists || restore is CloudRestoreResult.Restored || restore == CloudRestoreResult.KeyExists -> FirstKeyDecision.UseExisting
    userChoseNewKey -> FirstKeyDecision.Create
    restore == CloudRestoreResult.NotFound -> FirstKeyDecision.Create
    !playServicesInstalled -> FirstKeyDecision.Create
    else -> FirstKeyDecision.Block
}

/** The user's explicit "Create a new key" after a [FirstKeyDecision.Block]; held in memory for the next build only. */
object FirstKeyGate {
    @Volatile
    var newKeyConfirmed: Boolean = false
        private set

    fun confirmNewKey() {
        newKeyConfirmed = true
    }

    /** Called once the key exists, so the consent is used for one key only. */
    fun consumed() {
        newKeyConfirmed = false
    }
}
