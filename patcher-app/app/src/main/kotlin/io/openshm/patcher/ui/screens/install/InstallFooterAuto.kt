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
    state.done -> true
    !state.consentCovered -> false
    phone && state.canSkipGrants -> false
    else -> state.errorRes == null
}

/**
 * Whether an install step is waiting for the user, so an unattended run asks for attention: the
 * phone's Wireless debugging must be opened or its pairing code typed, installing apps must be
 * allowed, a signature conflict must be resolved, the phone bridge still needs to be opened, or
 * (phone) access is still open after the install.
 * Errors are not waits: they end the run instead.
 */
internal fun installNeedsUser(state: InstallUiState, phone: Boolean): Boolean = when {
    state.selfAdb in SELF_ADB_USER_PHASES -> true
    state.running || state.selfAdb != null || state.errorRes != null -> false
    else -> state.needsUnknownSources || state.conflict != null || (!state.consentCovered && !state.done) || state.confirmingLeftovers ||
        (phone && (state.canSkipGrants || state.bridgeNeedsOpen))
}

private val SELF_ADB_USER_PHASES = setOf(
    SelfAdbPhase.WaitingForService,
    SelfAdbPhase.WaitingForCode,
    SelfAdbPhase.WrongCode,
    SelfAdbPhase.Ambiguous,
)
