package io.openshm.patcher.preview

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.openshm.patcher.device.DebugSetupState
import io.openshm.patcher.device.DebugStep
import io.openshm.patcher.ui.screens.install.LocalDebugSetupState
import io.openshm.patcher.ui.screens.install.SelfAdbPhase
import io.openshm.patcher.ui.screens.install.SetupGuide
import io.openshm.patcher.ui.screens.install.SetupStepCard
import io.openshm.patcher.ui.screens.install.rememberDebugStep
import io.openshm.patcher.R

/*
 * Drivers for the guided Wireless debugging setup: the step card (with Tic or as plain text) in each
 * state, and the whole guide as the screens show it.
 */

@Composable
private fun StepCard(step: DebugStep, showTic: Boolean = true) = PreviewHost(ColorMode.Fallback) {
    SetupStepCard(step, showTic, onOpenAboutPhone = {}, modifier = Modifier.padding(16.dp))
}

/** Developer options are hidden: Tic points at About phone, with the button that opens it. */
@Composable
fun SetupStepUnlockDriver() = StepCard(DebugStep.UnlockDeveloperOptions)

@Composable
fun SetupStepTurnOnDriver() = StepCard(DebugStep.TurnOnWirelessDebugging)

@Composable
fun SetupStepPairDriver() = StepCard(DebugStep.OpenPairingDialog)

@Composable
fun SetupStepCodeDriver() = StepCard(DebugStep.TypeCode)

/** Debugging is blocked by policy: no progress dots, Tic is sad, and the text ends with the way out. */
@Composable
fun SetupStepBlockedDriver() = PreviewHost(ColorMode.Fallback) {
    SetupStepCard(
        DebugStep.Blocked, showTic = true, onOpenAboutPhone = {}, modifier = Modifier.padding(16.dp),
        blockedWayOut = R.string.setup_blocked_way_out_install,
    )
}

/** "Show Tic's tips" off: the same step as plain text. */
@Composable
fun SetupStepPlainDriver() = StepCard(DebugStep.UnlockDeveloperOptions, showTic = false)

/** The whole guide while waiting for the pairing screen, with Wireless debugging still off. */
@Composable
fun SetupGuideDriver() = PreviewHost(ColorMode.Fallback) {
    CompositionLocalProvider(LocalDebugSetupState provides DebugSetupState(debuggingBlocked = false, developerOptions = true, adbWifi = false)) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
            SetupGuide(rememberDebugStep(SelfAdbPhase.WaitingForService))
        }
    }
}
