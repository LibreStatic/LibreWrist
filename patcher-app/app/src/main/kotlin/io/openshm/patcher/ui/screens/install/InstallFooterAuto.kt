package io.openshm.patcher.ui.screens.install

/**
 * Whether the primary footer button of an install step advances by itself when unattended:
 * Continue once done, and "Start installing" while there is no error and the user confirmed exactly
 * this set of changes on the review screen ([InstallUiState.consentCovered]). Retry, "Check again",
 * "Continue anyway" and "Review the changes" never do.
 */
internal fun installFooterAuto(state: InstallUiState, phone: Boolean): Boolean = when {
    state.running -> false
    phone && state.bridgeNeedsOpen -> false
    // Removing old copies needs the user's confirmation: the run stops on the removal card.
    state.leftoversWaiting -> false
    state.done -> true
    !state.consentCovered -> false
    phone && state.canSkipGrants -> false
    else -> state.errorRes == null
}

/**
 * Whether an install step is waiting for the user, so an unattended run asks for attention: the
 * phone's Wireless debugging must be opened or its pairing code typed, installing apps must be
 * allowed, a signature conflict must be resolved, the phone bridge still needs to be opened,
 * (phone) access is still open after the install, or old copies wait for the user to remove them.
 * Errors are not waits: they end the run instead.
 */
internal fun installNeedsUser(state: InstallUiState, phone: Boolean): Boolean = when {
    state.selfAdb in SELF_ADB_USER_PHASES -> true
    state.running || state.selfAdb != null || state.errorRes != null -> false
    else -> state.needsUnknownSources || state.conflict != null || (!state.consentCovered && !state.done) || state.confirmingLeftovers ||
        (phone && (state.canSkipGrants || state.bridgeNeedsOpen)) || state.leftoversWaiting
}

/**
 * Whether the phone step moves on by itself once the "all set" overlay of a successful Wireless
 * debugging grant run ends. It stays on the step while the phone bridge still needs opening or old
 * copies wait for the user to remove them: moving on would skip the removal card, and the self-test
 * would send the user back to this step again and again.
 */
internal fun continuesAfterAdbSuccess(state: InstallUiState): Boolean = !state.bridgeNeedsOpen && !state.leftoversWaiting

/** Old copies our key signed are listed and nothing is removing them: only the user can confirm the removal. */
internal val InstallUiState.leftoversWaiting: Boolean
    get() = leftoversFound.isNotEmpty() && removingLeftovers.isEmpty()

private val SELF_ADB_USER_PHASES = setOf(
    SelfAdbPhase.WaitingForService,
    SelfAdbPhase.WaitingForCode,
    SelfAdbPhase.WrongCode,
    SelfAdbPhase.Ambiguous,
)
