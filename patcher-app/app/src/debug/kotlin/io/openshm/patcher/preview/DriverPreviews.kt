package io.openshm.patcher.preview

import io.openshm.patcher.ui.screens.build.BuildDoneScreen
import io.openshm.patcher.ui.screens.install.AdbOutcome
import io.openshm.patcher.ui.screens.build.KeyBackupStatus
import io.openshm.patcher.ui.screens.build.ManualBackupDialog
import io.openshm.patcher.ui.screens.welcome.SkipDialog
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.openshm.patcher.R
import io.openshm.patcher.ui.components.PhoneWatchIllustration
import io.openshm.patcher.ui.components.TimeBackdrop
import io.openshm.patcher.ui.components.WelcomeHero
import io.openshm.patcher.ui.screens.profile.GuideStep
import io.openshm.patcher.ui.screens.profile.WatchVersionGuide
import io.openshm.patcher.ui.screens.signingkey.SigningKeyForm
import io.openshm.patcher.ui.screens.install.SelfAdbPhase
import io.openshm.patcher.ui.screens.phoneadb.PhoneAdbUiState
import androidx.compose.runtime.CompositionLocalProvider
import io.openshm.patcher.device.DebugSetupState
import io.openshm.patcher.device.DebugStep
import io.openshm.patcher.ui.screens.install.LocalDebugSetupState
import io.openshm.patcher.ui.screens.wearable.ClearOutcome
import io.openshm.patcher.ui.screens.wearable.TroubleshootUiState
import io.openshm.patcher.ui.screens.welcome.ChangesContent
import io.openshm.patcher.ui.screens.welcome.buildChanges
import io.openshm.patcher.data.AutomationState
import io.openshm.patcher.ui.screens.welcome.AutomationHelp
import io.openshm.patcher.data.WatchProfile
import io.openshm.patcher.device.LogDevice
import io.openshm.patcher.device.LogLinkStatus

/*
 * Public zero-argument composables for the Compose Driver (tools/compose-driver). They use the
 * fallback palette so renders do not depend on the wallpaper. Run:
 *   scripts/compose-driver.sh list
 *   scripts/compose-driver.sh start WelcomeDriver [--dark] [--font-scale 2.0]
 */

@Composable
fun WelcomeDriver() = PreviewHost(ColorMode.Fallback) { WelcomeSample() }

/** A returning user: both side links (device logs, undo) under the switches, the tallest Welcome. */
@Composable
fun WelcomeReturningDriver() = PreviewHost(ColorMode.Fallback) { WelcomeSample(logsAvailable = true, canRevert = true) }

/** The (?) of the "Show Tic's tips" switch. */
@Composable
fun WelcomeGuideHelpDriver() = PreviewHost(ColorMode.Fallback) { WelcomeSample(help = AutomationHelp.Guide) }

/** Welcome over the floating backdrop, as PatcherApp layers them (still, like every driver). */
/** Unattended mode off: the two dependent switches are disabled and shown off. */
@Composable
fun WelcomeUnattendedOffDriver() = PreviewHost(ColorMode.Fallback) { WelcomeSample(automation = AutomationState(unattended = false, freeRun = true)) }

/** All three switches on, the red one included. */
@Composable
fun WelcomeAutomationOnDriver() = PreviewHost(ColorMode.Fallback) { WelcomeSample(automation = AutomationState(freeRun = true, uninstallMismatch = true)) }

/** China mode set by the user: its row shows even though previews never detect China. */
@Composable
fun WelcomeChinaModeDriver() = PreviewHost(ColorMode.Fallback) { WelcomeSample(automation = AutomationState(chinaMode = true)) }

/** The warning shown before "Advance freely" is turned on. */
@Composable
fun WelcomeFreeRunWarningDriver() = PreviewHost(ColorMode.Fallback) { WelcomeSample(freeRunWarning = true) }

/** The first-launch notice: the official apps are fetched by hand before unattended mode can run end to end. */
@Composable
fun WelcomeAppsNoticeDriver() = PreviewHost(ColorMode.Fallback) { WelcomeSample(appsNotice = true) }

/** The explanation behind the (?) of the red switch. */
@Composable
fun WelcomeAutomationHelpDriver() = PreviewHost(ColorMode.Fallback) { WelcomeSample(help = AutomationHelp.Uninstall) }

/** The advance countdown frozen mid-fill on the pill buttons and a dialog text button. */
@Composable
fun PrimaryActionCountdownDriver() = PreviewHost(ColorMode.Fallback) { CountdownSample(0.45f) }

/** Welcome with the watch reachable over ADB: the device logs link shows at the bottom. */
@Composable
fun WelcomeWatchDriver() = PreviewHost(ColorMode.Fallback) { WelcomeSample(logsAvailable = true) }

/** Welcome after a setup installed something: the "Undo all changes" link shows. */
@Composable
fun WelcomeRevertDriver() = PreviewHost(ColorMode.Fallback) { WelcomeSample(canRevert = true) }

/** Welcome with both bottom links (device logs and undo), the tallest action block on a phone. */
@Composable
fun WelcomeAllLinksDriver() = PreviewHost(ColorMode.Fallback) { WelcomeSample(logsAvailable = true, canRevert = true) }

/** Undo all changes: checking the devices. */
@Composable
fun RevertProbingDriver() = PreviewHost(ColorMode.Fallback) { RevertSample(PreviewData.revertProbing()) }

/** Undo all changes: what will be removed on the watch and the phone, before the user confirms. */
@Composable
fun RevertReviewDriver() = PreviewHost(ColorMode.Fallback) { RevertSample(PreviewData.revertReview()) }

/** Undo all changes: the watch could not be reached; retry or skip it. */
@Composable
fun RevertWatchUnreachableDriver() = PreviewHost(ColorMode.Fallback) { RevertSample(PreviewData.revertWatchUnreachable()) }

/** Undo all changes: part way through. */
@Composable
fun RevertRunningDriver() = PreviewHost(ColorMode.Fallback) { RevertSample(PreviewData.revertRunning()) }

/** Undo all changes: everything undone, with the manual steps and the self-uninstall button. */
@Composable
fun RevertDoneCompleteDriver() = PreviewHost(ColorMode.Fallback) { RevertSample(PreviewData.revertDoneComplete()) }

/** Restore the watch, waiting for the confirmation. */
@Composable
fun RevertWatchReviewDriver() = PreviewHost(ColorMode.Fallback) { RevertSample(PreviewData.revertWatchReview()) }

/** One phone app removed from Home: done. */
@Composable
fun RevertOutputDoneDriver() = PreviewHost(ColorMode.Fallback) { RevertSample(PreviewData.revertOutputDone()) }

/** Undo all changes: partial (watch lost, one prompt declined). */
@Composable
fun RevertDonePartialDriver() = PreviewHost(ColorMode.Fallback) { RevertSample(PreviewData.revertDonePartial()) }

/** AllSet with the watch reachable over ADB. */
@Composable
fun AllSetWatchDriver() = PreviewHost(ColorMode.Fallback) { AllSetSample(logsAvailable = true) }

/** Device logs: the watch tab streaming ~40 lines, the phone tab disconnected. */
@Composable
fun DeviceLogsDriver() = PreviewHost(ColorMode.Fallback) { DeviceLogsSample() }

/** Device logs on the phone tab, disconnected because Wireless debugging is off. */
@Composable
fun DeviceLogsPhoneDriver() = PreviewHost(ColorMode.Fallback) { DeviceLogsSample(PreviewData.deviceLogs(tab = LogDevice.Phone)) }

/** Device logs before a recording: nothing records until Start. */
@Composable
fun DeviceLogsIdleDriver() = PreviewHost(ColorMode.Fallback) { DeviceLogsSample(PreviewData.deviceLogsIdle()) }

/** Device logs with the "Include health data" consent pop-up open. */
@Composable
fun DeviceLogsHealthConsentDriver() = PreviewHost(ColorMode.Fallback) {
    DeviceLogsSample(PreviewData.deviceLogsIdle().copy(healthConfirm = true))
}

/** The export review sheet with personal details hidden. */
@Composable
fun DeviceLogsExportReviewDriver() = PreviewHost(ColorMode.Fallback) { DeviceLogsSample(PreviewData.deviceLogsReview()) }

/** The done screen asking once about the Google account copy of the key. */
@Composable
fun BuildDoneCloudAskDriver() = PreviewHost(ColorMode.Fallback) {
    BuildDoneScreen(PreviewData.buildDone(io.openshm.patcher.ui.screens.build.KeyBackupStatus.Saved).copy(cloud = io.openshm.patcher.ui.screens.build.CloudPrompt.Ask), {}, {})
}

/** The signing key screen with the Google account switch and the notice for an earlier automatic upload. */
@Composable
fun SigningKeyCloudDriver() = PreviewHost(ColorMode.Fallback) {
    io.openshm.patcher.ui.screens.signingkey.SigningKeyScreen(PreviewData.signingKeyCloud(), {}, {})
}

/** The Build screen after the Google account could not be checked for an earlier key. */
@Composable
fun BuildKeyCheckDriver() = PreviewHost(ColorMode.Fallback) {
    io.openshm.patcher.ui.screens.build.BuildScreen(
        PreviewData.build(io.openshm.patcher.ui.screens.build.BuildStage.Apply).copy(running = false, failed = true, keyCheckBlocked = true, currentApp = null),
        {}, {},
    )
}

/** Device logs on the watch tab while reconnecting. */
@Composable
fun DeviceLogsReconnectingDriver() = PreviewHost(ColorMode.Fallback) {
    DeviceLogsSample(PreviewData.deviceLogs(watchStatus = LogLinkStatus.Reconnecting))
}

@Composable
fun WelcomeBackdropDriver() = PreviewHost(ColorMode.Fallback) {
    Box {
        TimeBackdrop(dispersed = false)
        WelcomeSample()
    }
}

/** The welcome hero frozen mid-heartbeat while the watch shows the ECG trace. */
@Composable
fun WelcomeHeroEcgDriver() = PreviewHost(ColorMode.Fallback) {
    WelcomeHero(Modifier.fillMaxWidth().height(220.dp), frozenAt = 4.488f)
}

/** The watch-version guide's content (outside its dialog window) at each step. */
@Composable
fun GuidePanelDriver() = GuideDriver(GuideStep.Panel)

@Composable
fun GuideSettingsDriver() = GuideDriver(GuideStep.Settings)

@Composable
fun GuideAboutDriver() = GuideDriver(GuideStep.About)

@Composable
fun GuideSoftwareDriver() = GuideDriver(GuideStep.Software)

@Composable
private fun GuideDriver(step: GuideStep) = PreviewHost(ColorMode.Fallback) {
    WatchVersionGuide(step = step, onStep = {}, onDone = {}, modifier = Modifier.padding(16.dp))
}

@Composable
fun WelcomeChangesDriver() = PreviewHost(ColorMode.Fallback) { WelcomeSample(sheet = true) }

/** The "what will change" content without the modal sheet, so it renders full length. */
@Composable
fun ChangesDriver() = PreviewHost(ColorMode.Fallback) {
    ChangesContent(buildChanges(PreviewData.PREFIX, WatchProfile.WearOs5), Modifier.padding(top = 16.dp))
}

@Composable
fun WelcomeSkipDriver() = PreviewHost(ColorMode.Fallback) { WelcomeSample(skip = SampleSkipping) }

@Composable
fun WelcomeCheckingDriver() = PreviewHost(ColorMode.Fallback) { WelcomeSample(skip = SkipDialog.Checking) }

@Composable
fun ProfileDriver() = PreviewHost(ColorMode.Fallback) { ProfileSample() }

@Composable
fun ProfileCertainHintDriver() = PreviewHost(ColorMode.Fallback) { ProfileSample(ProfileVariant.CertainHint) }

@Composable
fun ProfileDependsHintDriver() = PreviewHost(ColorMode.Fallback) { ProfileSample(ProfileVariant.DependsHint) }

@Composable
fun ProfileDetectedDriver() = PreviewHost(ColorMode.Fallback) { ProfileSample(ProfileVariant.Detected) }

@Composable
fun ProfileNetworkDetectedDriver() = PreviewHost(ColorMode.Fallback) { ProfileSample(ProfileVariant.NetworkDetected) }

@Composable
fun ProfileDeniedDriver() = PreviewHost(ColorMode.Fallback) { ProfileSample(ProfileVariant.Denied) }

@Composable
fun WatchPairCorrectionDriver() = PreviewHost(ColorMode.Fallback) { WatchPairSample(PreviewData.watchPairCorrection()) }

/** "Is your watch paired?": everything found; then each failing check; then the Bluetooth permission denied. */
@Composable
fun WearablePairingDriver() = PreviewHost(ColorMode.Fallback) { WearablePairingSample() }

@Composable
fun WearablePairingMissingDriver() = PreviewHost(ColorMode.Fallback) {
    WearablePairingSample(PreviewData.wearable(packages = emptySet(), bonded = emptyList()))
}

@Composable
fun WearablePairingNoWatchDriver() = PreviewHost(ColorMode.Fallback) { WearablePairingSample(PreviewData.wearable(bonded = emptyList())) }

@Composable
fun WearablePairingDeniedDriver() = PreviewHost(ColorMode.Fallback) {
    WearablePairingSample(PreviewData.wearable(bluetoothAllowed = false, bonded = emptyList()))
}

/** "Trouble pairing?": idle, waiting for the pairing code, the warning dialog, clearing, done, failed. */
@Composable
fun WearableTroubleshootDriver() = PreviewHost(ColorMode.Fallback) { WearableTroubleshootSample() }

@Composable
fun WearableTroubleshootCodeDriver() = PreviewHost(ColorMode.Fallback) {
    WearableTroubleshootSample(TroubleshootUiState(adb = SelfAdbPhase.WaitingForCode, pendingClear = true))
}

@Composable
fun WearableTroubleshootDialogDriver() = PreviewHost(ColorMode.Fallback) {
    WearableTroubleshootSample(TroubleshootUiState(confirming = true))
}

@Composable
fun WearableTroubleshootDoneDriver() = PreviewHost(ColorMode.Fallback) {
    WearableTroubleshootSample(TroubleshootUiState(outcome = ClearOutcome.Success))
}

@Composable
fun WearableTroubleshootFailedDriver() = PreviewHost(ColorMode.Fallback) {
    WearableTroubleshootSample(
        TroubleshootUiState(outcome = ClearOutcome.Failed, errorRes = R.string.troubleshoot_clear_failed, detail = "Failed"),
    )
}

/** Watch pairing: the inline guide at its first and last steps, found, manual, pairing and failed. */
@Composable
fun WatchPairDriver() = PreviewHost(ColorMode.Fallback) { WatchPairSample() }

@Composable
fun WatchPairGuideLastDriver() = PreviewHost(ColorMode.Fallback) { WatchPairSample(PreviewData.watchPairGuide(3)) }

@Composable
fun WatchPairGuideWifiDriver() = PreviewHost(ColorMode.Fallback) { WatchPairSample(PreviewData.watchPairGuide(1)) }

@Composable
fun WatchPairGuideWirelessDriver() = PreviewHost(ColorMode.Fallback) { WatchPairSample(PreviewData.watchPairGuide(2), subStep = 3) }

@Composable
fun WatchPairReadyDriver() = PreviewHost(ColorMode.Fallback) { WatchPairSample(PreviewData.watchPairReady()) }

@Composable
fun WatchPairManualDriver() = PreviewHost(ColorMode.Fallback) { WatchPairSample(PreviewData.watchPairManual()) }

@Composable
fun WatchPairManualInvalidDriver() = PreviewHost(ColorMode.Fallback) {
    WatchPairSample(PreviewData.watchPairManual(host = "192.168 .1", port = "70000", code = "12"))
}

@Composable
fun WatchPairPairingDriver() = PreviewHost(ColorMode.Fallback) { WatchPairSample(PreviewData.watchPairPairing()) }

@Composable
fun WatchPairReconnectingDriver() = PreviewHost(ColorMode.Fallback) { WatchPairSample(PreviewData.watchPairReconnecting()) }

@Composable
fun WatchPairReconnectHintDriver() = PreviewHost(ColorMode.Fallback) { WatchPairSample(PreviewData.watchPairReconnectHint()) }

@Composable
fun WatchPairReconnectedDriver() = PreviewHost(ColorMode.Fallback) { WatchPairSample(PreviewData.watchPairReconnected()) }

@Composable
fun WatchPairErrorDriver() = PreviewHost(ColorMode.Fallback) { WatchPairSample(PreviewData.watchPairError()) }

/** The phone and watch illustration on the tertiary container, at the two sizes the app uses. */
@Composable
fun PhoneWatchIllustrationDriver() = PreviewHost(ColorMode.Fallback) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Surface(shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.tertiaryContainer) {
            PhoneWatchIllustration(Modifier.padding(16.dp), scale = 0.8f, linkColor = MaterialTheme.colorScheme.tertiary)
        }
        PhoneWatchIllustration()
    }
}

@Composable
fun AcquireDriver() = PreviewHost(ColorMode.Fallback) { AcquireSample() }

@Composable
fun GuidedBrowserDriver() = PreviewHost(ColorMode.Fallback) { GuidedBrowserSample() }

@Composable
fun GuidedBrowserStep1Driver() = PreviewHost(ColorMode.Fallback) { GuidedBrowserSample(step = 1) }

@Composable
fun GuidedBrowserWrongVersionDriver() = PreviewHost(ColorMode.Fallback) { GuidedBrowserSample(step = 1, wrongVersion = true) }

@Composable
fun GuidedBrowserStep3Driver() = PreviewHost(ColorMode.Fallback) { GuidedBrowserSample(step = 3) }

@Composable
fun CustomizeDriver() = PreviewHost(ColorMode.Fallback) { CustomizeSample() }

/** Focus mode of a per-app rebuild: only the Health Monitor watch app's patches show. */
@Composable
fun CustomizeRebuildDriver() = PreviewHost(ColorMode.Fallback) { CustomizeSample(setOf(SampleApps.watchMain.id)) }

@Composable
fun BuildDriver() = PreviewHost(ColorMode.Fallback) { BuildSample() }

/** The longest ring caption in Spanish ("Autocomprobación"): render with `--qualifiers es`. */
@Composable
fun BuildSelfCheckDriver() = PreviewHost(ColorMode.Fallback) { BuildSample(selfCheck = true) }

@Composable
fun BuildAlmostDoneDriver() = PreviewHost(ColorMode.Fallback) { BuildSample(almostDone = true) }

@Composable
fun BuildCancelledDriver() = PreviewHost(ColorMode.Fallback) { BuildSample(cancelled = true) }

@Composable
fun BuildLogDriver() = PreviewHost(ColorMode.Fallback) { BuildSample(logSheet = true) }

@Composable
fun BuildDoneDriver() = PreviewHost(ColorMode.Fallback) { BuildDoneSample() }

@Composable
fun BuildDoneBackupDriver() = PreviewHost(ColorMode.Fallback) { BuildDoneSample(KeyBackupStatus.Failed) }

@Composable
fun BuildDoneBackupSavedDriver() = PreviewHost(ColorMode.Fallback) { BuildDoneSample(KeyBackupStatus.Saved) }

@Composable
fun BuildDoneBackupDeclinedDriver() = PreviewHost(ColorMode.Fallback) { BuildDoneSample(KeyBackupStatus.Declined) }

@Composable
fun BuildDoneBackupPrivateDriver() = PreviewHost(ColorMode.Fallback) { BuildDoneSample(KeyBackupStatus.PrivateOnly) }

@Composable
fun BuildDoneBackupNoManagerDriver() = PreviewHost(ColorMode.Fallback) { BuildDoneSample(KeyBackupStatus.PrivateNoPasswordManager) }

@Composable
fun ManualBackupDialogDriver() = PreviewHost(ColorMode.Fallback) { ManualBackupDialog({ _, _ -> true }, {}) }

@Composable
fun BuildDoneBackupSavingDriver() = PreviewHost(ColorMode.Fallback) { BuildDoneSample(KeyBackupStatus.Saving) }

@Composable
fun InstallPhoneDriver() = PreviewHost(ColorMode.Fallback) { InstallPhoneSample() }

@Composable
fun InstallPhoneGrantsDriver() = PreviewHost(ColorMode.Fallback) { InstallPhoneSample(grants = true) }

@Composable
fun InstallPhoneAdbReadyDriver() = PreviewHost(ColorMode.Fallback) { InstallPhoneSample(grants = true, adb = null) }

@Composable
fun InstallPhoneAdbSuccessDriver() = PreviewHost(ColorMode.Fallback) { InstallPhoneAdbOutcomeSample(AdbOutcome.Success) }

@Composable
fun InstallPhoneAdbFailureDriver() = PreviewHost(ColorMode.Fallback) {
    InstallPhoneAdbOutcomeSample(AdbOutcome.Failure("Applied over ADB but the system still reports these as missing: ANSWER_PHONE_CALLS, READ_CALL_LOG"))
}

@Composable
fun InstallPhoneAdbWaitingDriver() = PreviewHost(ColorMode.Fallback) { InstallPhoneSample(grants = true, adb = SelfAdbPhase.WaitingForService) }

/** The notification frame that goes with the code step. */
@Composable
fun SetupIllustrationCodeDriver() = PreviewHost(ColorMode.Fallback) { SetupIllustrationSample(DebugStep.TypeCode) }

/** The Wireless debugging frame that goes with the turn-on step. */
@Composable
fun SetupIllustrationTurnOnDriver() = PreviewHost(ColorMode.Fallback) { SetupIllustrationSample(DebugStep.TurnOnWirelessDebugging) }

/** Install step with debugging blocked by policy: no Wireless debugging buttons, the card names the way out. */
@Composable
fun InstallPhoneAdbBlockedDriver() = PreviewHost(ColorMode.Fallback) {
    CompositionLocalProvider(LocalDebugSetupState provides DebugSetupState(debuggingBlocked = true, developerOptions = true, adbWifi = false)) {
        InstallPhoneSample(grants = true, adb = null)
    }
}

/** Install step with Developer options hidden: the card's About phone button is the only action. */
@Composable
fun InstallPhoneAdbUnlockDriver() = PreviewHost(ColorMode.Fallback) {
    CompositionLocalProvider(LocalDebugSetupState provides DebugSetupState(debuggingBlocked = false, developerOptions = false, adbWifi = false)) {
        InstallPhoneSample(grants = true, adb = null)
    }
}

/** "Connect this phone" (unattended only) with debugging blocked: the way out is turning unattended mode off. */
@Composable
fun PhoneAdbBlockedDriver() = PreviewHost(ColorMode.Fallback) {
    CompositionLocalProvider(LocalDebugSetupState provides DebugSetupState(debuggingBlocked = true, developerOptions = true, adbWifi = false)) {
        PhoneAdbSample(PhoneAdbUiState())
    }
}

@Composable
fun InstallPhoneConflictDriver() = PreviewHost(ColorMode.Fallback) { InstallPhoneConflictSample() }

@Composable
fun InstallPhoneLeftoversDriver() = PreviewHost(ColorMode.Fallback) { InstallPhoneLeftoversSample() }

@Composable
fun InstallPhoneLeftoversKeptDriver() = PreviewHost(ColorMode.Fallback) { InstallPhoneLeftoversSample(kept = true) }

@Composable
fun InstallPhoneLeftoversFoundDriver() = PreviewHost(ColorMode.Fallback) { InstallPhoneLeftoversSample(found = true) }

@Composable
fun InstallPhoneConflictDialogDriver() = PreviewHost(ColorMode.Fallback) { InstallPhoneConflictSample(confirming = true) }

@Composable
fun WatchInstallDriver() = PreviewHost(ColorMode.Fallback) { WatchInstallSample() }

@Composable
fun WatchInstallUnreachableDriver() = PreviewHost(ColorMode.Fallback) { WatchInstallSample(unreachable = true) }

@Composable
fun DevModeDriver() = PreviewHost(ColorMode.Fallback) { DevModeSample() }

@Composable
fun DisableStockDriver() = PreviewHost(ColorMode.Fallback) { DisableStockSample() }

@Composable
fun DisableStockAlreadyOffDriver() = PreviewHost(ColorMode.Fallback) { DisableStockSample(alreadyOff = true) }

@Composable
fun SelfTestDriver() = PreviewHost(ColorMode.Fallback) { SelfTestSample() }

@Composable
fun SelfTestFailuresDriver() = PreviewHost(ColorMode.Fallback) { SelfTestSample(SelfTestVariant.Failures) }

@Composable
fun SelfTestReusedDriver() = PreviewHost(ColorMode.Fallback) { SelfTestSample(SelfTestVariant.Reused) }

@Composable
fun SelfTestWatchOffDriver() = PreviewHost(ColorMode.Fallback) { SelfTestSample(SelfTestVariant.WatchOff) }

@Composable
fun AllSetDriver() = PreviewHost(ColorMode.Fallback) { AllSetSample() }

@Composable
fun HomeDriver() = PreviewHost(ColorMode.Fallback) { HomeSample() }

@Composable
fun HomePatchesUpdateDriver() = PreviewHost(ColorMode.Fallback) { HomeSample(patchesOnly = true) }

/** A catalogue update that only adds access (an app the user turned on, with its grants and reasons). */
@Composable
fun HomeAccessUpdateDriver() = PreviewHost(ColorMode.Fallback) { HomeSample(newAccess = true) }

@Composable
fun HomeRestoreDriver() = PreviewHost(ColorMode.Fallback) { HomeSample(restoreSheet = true) }

@Composable
fun HomeRestoreAppDriver() = PreviewHost(ColorMode.Fallback) { HomeSample(restoreSheet = true, restoreOf = SampleApps.watchLinked.id) }

@Composable
fun HomeMenuDriver() = PreviewHost(ColorMode.Fallback) { HomeSample(menu = true) }

@Composable
fun SigningKeyDriver() = PreviewHost(ColorMode.Fallback) { SigningKeySample() }

@Composable
fun SigningKeyEmptyDriver() = PreviewHost(ColorMode.Fallback) { SigningKeySample(keyExists = false) }

@Composable
fun SigningKeyExportDriver() = PreviewHost(ColorMode.Fallback) {
    SigningKeySample(form = SigningKeyForm.Export, formError = R.string.signing_key_error_short)
}

@Composable
fun SigningKeyImportConfirmDriver() = PreviewHost(ColorMode.Fallback) {
    SigningKeySample(form = SigningKeyForm.Import, confirmation = true)
}

private val SampleAppUpdate = io.openshm.patcher.data.AppUpdate(
    build = 9,
    versionName = "0.1.0",
    apkUrl = "https://example.invalid/openshm-patcher-0.1.0-r9.apk",
    apkName = "openshm-patcher-0.1.0-r9.apk",
    sha256 = "ab".repeat(32),
    notes = "Fixes the watch SHM closing on open on the Galaxy Watch8.\nRecognizes the watch plugin of every Galaxy Watch family.",
    sizeBytes = 42L * 1024 * 1024,
)

@Composable
fun SettingsDriver() = PreviewHost(ColorMode.Fallback) {
    io.openshm.patcher.ui.screens.settings.SettingsScreen(
        io.openshm.patcher.ui.screens.settings.SettingsUiState(versionName = "0.1.0", versionCode = 7),
        notice = null, onNoticeShown = {}, onAutoCheck = {}, onAdvanceSeconds = {}, onCheckNow = {}, onSigningKey = {}, onBack = {},
    )
}

@Composable
fun SettingsPpgDumpDriver() = PreviewHost(ColorMode.Fallback) {
    io.openshm.patcher.ui.screens.settings.SettingsScreen(
        io.openshm.patcher.ui.screens.settings.SettingsUiState(versionName = "0.1.0", versionCode = 7, watch = io.openshm.patcher.ui.screens.settings.WatchUi.Result(connectedWatch())),
        notice = null, onNoticeShown = {}, onAutoCheck = {}, onAdvanceSeconds = {}, onCheckNow = {}, onSigningKey = {}, onBack = {},
    )
}

@Composable
fun SettingsPpgDumpConsentDriver() = PreviewHost(ColorMode.Fallback) {
    io.openshm.patcher.ui.screens.settings.SettingsScreen(
        io.openshm.patcher.ui.screens.settings.SettingsUiState(
            versionName = "0.1.0", versionCode = 7, watch = io.openshm.patcher.ui.screens.settings.WatchUi.Result(connectedWatch()), ppgDumpConfirm = true,
        ),
        notice = null, onNoticeShown = {}, onAutoCheck = {}, onAdvanceSeconds = {}, onCheckNow = {}, onSigningKey = {}, onBack = {},
    )
}

private fun connectedWatch(
    appsInstalled: Boolean = true,
    greenTestSupported: Boolean? = true,
    ppgDump: Boolean = false,
) = io.openshm.patcher.device.WatchCheck.Connected("SM-R920", appsInstalled, greenTestSupported, ppgDump)

@Composable
private fun SettingsWith(state: io.openshm.patcher.ui.screens.settings.WatchUi, ppgDumpBusy: Boolean = false) =
    PreviewHost(ColorMode.Fallback) {
        io.openshm.patcher.ui.screens.settings.SettingsScreen(
            io.openshm.patcher.ui.screens.settings.SettingsUiState(versionName = "0.1.0", versionCode = 7, watch = state, ppgDumpBusy = ppgDumpBusy),
            notice = null, onNoticeShown = {}, onAutoCheck = {}, onAdvanceSeconds = {}, onCheckNow = {}, onSigningKey = {}, onBack = {},
        )
    }

private fun result(check: io.openshm.patcher.device.WatchCheck) = io.openshm.patcher.ui.screens.settings.WatchUi.Result(check)

/** Developer options while the watch is being looked up. */
@Composable
fun SettingsWatchCheckingDriver() = SettingsWith(io.openshm.patcher.ui.screens.settings.WatchUi.Checking)

@Composable
fun SettingsWatchUnreachableDriver() = SettingsWith(
    result(io.openshm.patcher.device.WatchCheck.Unreachable(io.openshm.patcher.device.UnreachableReason.NotFound)),
)

@Composable
fun SettingsWatchNotPairedDriver() = SettingsWith(result(io.openshm.patcher.device.WatchCheck.NotPaired))

@Composable
fun SettingsWatchConnectedDriver() = SettingsWith(result(connectedWatch(ppgDump = true)))

@Composable
fun SettingsWatchOldAppsDriver() = SettingsWith(result(connectedWatch(greenTestSupported = false)))

@Composable
fun SettingsWatchNoAppsDriver() = SettingsWith(result(connectedWatch(appsInstalled = false, greenTestSupported = null)))

private fun greenRunning(phase: io.openshm.patcher.device.GreenLightPhase) =
    io.openshm.patcher.ui.screens.greentest.GreenTestUiState(phase = phase)

private fun greenFinished(outcome: io.openshm.patcher.ui.screens.greentest.GreenTestOutcome) =
    io.openshm.patcher.ui.screens.greentest.GreenTestUiState(outcome = outcome)

@Composable
private fun GreenTestWith(state: io.openshm.patcher.ui.screens.greentest.GreenTestUiState) = PreviewHost(ColorMode.Fallback) {
    io.openshm.patcher.ui.screens.greentest.GreenTestScreen(state, onCancel = {}, onRetry = {}, onDone = {}, onRebuild = {})
}

@Composable
fun GreenTestRunningDriver() = GreenTestWith(greenRunning(io.openshm.patcher.device.GreenLightPhase.Measuring(12_000)))

@Composable
fun GreenTestWorksDriver() = GreenTestWith(
    greenFinished(
        io.openshm.patcher.ui.screens.greentest.GreenTestOutcome.Finished(io.openshm.patcher.device.GreenLightResult.Works(2000, 1950)),
    ),
)

@Composable
fun GreenTestNoResponseDriver() = GreenTestWith(
    greenFinished(
        io.openshm.patcher.ui.screens.greentest.GreenTestOutcome.Finished(io.openshm.patcher.device.GreenLightResult.NoResponse),
    ),
)

@Composable
fun GreenTestLeftAppDriver() = GreenTestWith(greenFinished(io.openshm.patcher.ui.screens.greentest.GreenTestOutcome.LeftApp))

@Composable
fun GreenTestBothDriver() = GreenTestWith(
    greenFinished(
        io.openshm.patcher.ui.screens.greentest.GreenTestOutcome.Finished(
            io.openshm.patcher.device.GreenLightReport(
                io.openshm.patcher.device.GreenLightMode.Both,
                mapOf(
                    io.openshm.patcher.device.GreenLightSource.OnDemand to
                        io.openshm.patcher.device.GreenLightResult.NoSignal(2000, mapOf(-1 to 2000)),
                    io.openshm.patcher.device.GreenLightSource.Continuous to io.openshm.patcher.device.GreenLightResult.Works(500, 500),
                ),
            ),
        ),
    ).copy(mode = io.openshm.patcher.device.GreenLightMode.Both),
)

@Composable
fun GreenTestOnDemandRunningDriver() = GreenTestWith(
    greenRunning(io.openshm.patcher.device.GreenLightPhase.Measuring(8_000)).copy(mode = io.openshm.patcher.device.GreenLightMode.OnDemand),
)

@Composable
fun SettingsNoRepoDriver() = PreviewHost(ColorMode.Fallback) {
    io.openshm.patcher.ui.screens.settings.SettingsScreen(
        io.openshm.patcher.ui.screens.settings.SettingsUiState(updatesAvailable = false, versionName = "0.1.0", versionCode = 6),
        notice = null, onNoticeShown = {}, onAutoCheck = {}, onAdvanceSeconds = {}, onCheckNow = {}, onSigningKey = {}, onBack = {},
    )
}

@Composable
fun AppUpdateDialogDriver() = PreviewHost(ColorMode.Fallback) {
    io.openshm.patcher.ui.update.AppUpdateDialog(
        io.openshm.patcher.ui.update.AppUpdateUiState.Available(SampleAppUpdate), {}, {}, {}, {},
    )
}

@Composable
fun AppUpdateDownloadingDriver() = PreviewHost(ColorMode.Fallback) {
    io.openshm.patcher.ui.update.AppUpdateDialog(
        io.openshm.patcher.ui.update.AppUpdateUiState.Downloading(SampleAppUpdate, 0.4f), {}, {}, {}, {},
    )
}

@Composable
fun SigningKeyImportDriver() = PreviewHost(ColorMode.Fallback) { SigningKeySample(form = SigningKeyForm.Import) }

/** BuildDone after a build that kept two unchanged apps from the previous one. */
@Composable
fun BuildDoneReusedDriver() = PreviewHost(ColorMode.Fallback) { BuildDoneSample(reused = setOf(SampleApps.phoneMain.id, SampleApps.watchLinked.id)) }

/** "Connect this phone" while it waits for Wireless debugging to be turned on. */
@Composable
fun PhoneAdbWaitingDriver() = PreviewHost(ColorMode.Fallback) { PhoneAdbSample(PhoneAdbUiState(phase = SelfAdbPhase.WaitingForService), subStep = 1) }

/** "Connect this phone" asking for the pairing code. */
@Composable
fun PhoneAdbCodeDriver() = PreviewHost(ColorMode.Fallback) { PhoneAdbSample(PhoneAdbUiState(phase = SelfAdbPhase.WaitingForCode)) }

/** "Connect this phone" after a failed attempt: Retry shows, never an automatic one. */
@Composable
fun PhoneAdbFailedDriver() = PreviewHost(ColorMode.Fallback) {
    PhoneAdbSample(PhoneAdbUiState(phase = SelfAdbPhase.Failed, error = "Connection refused"))
}

/** A dialog window is not captured by the driver, so the consent pop-ups are drawn inline in a card for the visual check. */
@Composable
private fun ConsentCardSample(title: String, lead: String, sections: List<io.openshm.patcher.ui.components.ConsentSection>, confirm: String) =
    androidx.compose.material3.Surface(
        Modifier.padding(24.dp),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(28.dp),
        color = androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        androidx.compose.foundation.layout.Column(Modifier.padding(24.dp), verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(16.dp)) {
            androidx.compose.material3.Text(title, style = androidx.compose.material3.MaterialTheme.typography.headlineSmall)
            io.openshm.patcher.ui.components.ConsentBody(lead, sections)
            androidx.compose.foundation.layout.Row(Modifier.fillMaxWidth(), horizontalArrangement = androidx.compose.foundation.layout.Arrangement.End) {
                androidx.compose.material3.TextButton({}) { androidx.compose.material3.Text(androidx.compose.ui.res.stringResource(io.openshm.patcher.R.string.action_cancel)) }
                androidx.compose.material3.TextButton({}) { androidx.compose.material3.Text(confirm) }
            }
        }
    }

@Composable
fun HealthConsentBodyDriver() = PreviewHost(ColorMode.Fallback) {
    ConsentCardSample(
        androidx.compose.ui.res.stringResource(io.openshm.patcher.R.string.privacy_health_consent_title),
        androidx.compose.ui.res.stringResource(io.openshm.patcher.R.string.privacy_health_consent_lead),
        io.openshm.patcher.ui.screens.devicelogs.healthConsentSections(),
        androidx.compose.ui.res.stringResource(io.openshm.patcher.R.string.privacy_health_consent_confirm),
    )
}

@Composable
fun PpgDumpConsentBodyDriver() = PreviewHost(ColorMode.Fallback) {
    ConsentCardSample(
        androidx.compose.ui.res.stringResource(io.openshm.patcher.R.string.settings_ppg_dump_confirm_title),
        androidx.compose.ui.res.stringResource(io.openshm.patcher.R.string.settings_ppg_dump_confirm_lead),
        io.openshm.patcher.ui.screens.settings.ppgDumpConsentSections(),
        androidx.compose.ui.res.stringResource(io.openshm.patcher.R.string.settings_ppg_dump_confirm),
    )
}
