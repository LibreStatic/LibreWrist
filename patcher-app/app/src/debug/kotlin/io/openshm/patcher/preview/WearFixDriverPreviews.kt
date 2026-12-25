package io.openshm.patcher.preview

import androidx.compose.runtime.Composable
import io.openshm.patcher.R
import io.openshm.patcher.ui.components.CheckStatus
import io.openshm.patcher.ui.screens.selftest.SelfTestFix
import io.openshm.patcher.ui.screens.selftest.SelfTestRow
import io.openshm.patcher.ui.screens.selftest.SelfTestScreen
import io.openshm.patcher.ui.screens.selftest.SelfTestSection
import io.openshm.patcher.ui.screens.selftest.SelfTestText
import io.openshm.patcher.ui.screens.selftest.SelfTestUiState
import io.openshm.patcher.ui.screens.wearable.TroubleshootUiState
import io.openshm.patcher.ui.screens.wearable.WearableTroubleshootScreen

// The self-test's Data Layer row and its in-place fix, step by step (debug-only Compose Driver entries).

private fun wearState(status: CheckStatus, detail: Int, fix: SelfTestFix?, confirming: Boolean = false) = SelfTestUiState(
    listOf(
        SelfTestSection(
            R.string.selftest_section_phone,
            listOf(
                SelfTestRow("phone-pkg", SelfTestText(R.string.selftest_package_title, listOf("Samsung Health Monitor")), CheckStatus.Passed, SelfTestText(R.string.selftest_detail_leftovers_none)),
            ),
        ),
        SelfTestSection(
            R.string.selftest_section_watch,
            listOf(
                SelfTestRow("watch-pkg", SelfTestText(R.string.selftest_package_title, listOf("Samsung Health Monitor for Wear OS")), CheckStatus.Passed, SelfTestText(R.string.selftest_detail_leftovers_none)),
                SelfTestRow("watch-data-layer", SelfTestText(R.string.selftest_wear_title), status, SelfTestText(detail), fix),
            ),
        ),
    ),
    confirmingReinstall = confirming,
)

@Composable
private fun WearSample(state: SelfTestUiState) = SelfTestScreen(state, onEvent = {}, onContinue = {}, onBack = {})

@Composable
fun WearTransferPendingDriver() = PreviewHost(ColorMode.Fallback) {
    WearSample(wearState(CheckStatus.Failed, R.string.selftest_detail_wear_transfer_pending, SelfTestFix.ReinstallWatchApp))
}

@Composable
fun WearReinstallConfirmDriver() = PreviewHost(ColorMode.Fallback) {
    WearSample(wearState(CheckStatus.Failed, R.string.selftest_detail_wear_transfer_pending, SelfTestFix.ReinstallWatchApp, confirming = true))
}

@Composable
fun WearReinstallRunningDriver() = PreviewHost(ColorMode.Fallback) {
    WearSample(wearState(CheckStatus.Running, R.string.selftest_reinstall_progress, null))
}

@Composable
fun WearReinstallWaitingDriver() = PreviewHost(ColorMode.Fallback) {
    WearSample(wearState(CheckStatus.Running, R.string.selftest_reinstall_waiting, null))
}

@Composable
fun WearReinstallPassedDriver() = PreviewHost(ColorMode.Fallback) {
    WearSample(wearState(CheckStatus.Passed, R.string.selftest_detail_wear_ok, null))
}

@Composable
fun WearReinstallInstallErrorDriver() = PreviewHost(ColorMode.Fallback) {
    WearSample(wearState(CheckStatus.Failed, R.string.selftest_reinstall_error_install, SelfTestFix.InstallWatch))
}

@Composable
fun WearReinstallNotEnoughDriver() = PreviewHost(ColorMode.Fallback) {
    WearSample(wearState(CheckStatus.Failed, R.string.selftest_detail_wear_reinstall_not_enough, SelfTestFix.WearableTroubleshoot))
}

private fun trustState(confirming: Boolean = false) = SelfTestUiState(
    listOf(
        SelfTestSection(
            R.string.selftest_section_watch,
            listOf(
                SelfTestRow("watch-data-layer", SelfTestText(R.string.selftest_wear_title), CheckStatus.Passed, SelfTestText(R.string.selftest_detail_wear_ok)),
                SelfTestRow("watch-settings-link", SelfTestText(R.string.selftest_trust_title), CheckStatus.Warning, SelfTestText(R.string.selftest_detail_trust_missing), SelfTestFix.RefreshWatchTrust),
            ),
        ),
    ),
    confirmingTrustRefresh = confirming,
)

@Composable
fun WearTrustMissingDriver() = PreviewHost(ColorMode.Fallback) { WearSample(trustState()) }

@Composable
fun WearTrustConfirmDriver() = PreviewHost(ColorMode.Fallback) { WearSample(trustState(confirming = true)) }

@Composable
fun WearTroubleshootDriver() = PreviewHost(ColorMode.Fallback) {
    WearableTroubleshootScreen(TroubleshootUiState(), onEvent = {}, onBack = {}, fromPairing = false)
}

@Composable
fun WearTroubleshootConfirmDriver() = PreviewHost(ColorMode.Fallback) {
    WearableTroubleshootScreen(TroubleshootUiState(confirming = true), onEvent = {}, onBack = {}, fromPairing = false)
}
