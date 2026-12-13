package io.openshm.patcher.preview

import io.openshm.patcher.data.AppCatalogue
import io.openshm.patcher.data.Device
import io.openshm.patcher.data.SessionState
import io.openshm.patcher.data.WatchProfile
import io.openshm.patcher.ui.components.CheckStatus
import io.openshm.patcher.ui.screens.acquire.AcquireCard
import io.openshm.patcher.ui.screens.acquire.AcquireProgress
import io.openshm.patcher.ui.screens.acquire.AcquireUiState
import io.openshm.patcher.ui.screens.acquire.OptionalAppToggle
import io.openshm.patcher.ui.screens.acquire.GuidedBrowserUiState
import io.openshm.patcher.ui.screens.build.BuildDoneUiState
import io.openshm.patcher.ui.screens.build.KeyBackupStatus
import io.openshm.patcher.ui.screens.build.BuildStage
import io.openshm.patcher.ui.screens.build.BuildUiState
import io.openshm.patcher.ui.screens.build.CurrentApp
import io.openshm.patcher.ui.screens.build.BuiltOutput
import io.openshm.patcher.ui.screens.build.finish
import io.openshm.patcher.ui.screens.build.startStage
import io.openshm.patcher.ui.screens.customize.CustomizeUiState
import io.openshm.patcher.ui.screens.customize.customizeStateFor
import io.openshm.patcher.ui.screens.devmode.DevModeUiState
import io.openshm.patcher.ui.screens.disable.DisableStockUiState
import io.openshm.patcher.ui.screens.disable.StockOutcome
import io.openshm.patcher.ui.screens.disable.StockAppChoice
import io.openshm.patcher.ui.screens.home.HomeStatus
import io.openshm.patcher.ui.screens.home.HomeUiState
import io.openshm.patcher.ui.screens.home.InstalledBuild
import io.openshm.patcher.ui.screens.home.OfferGrant
import io.openshm.patcher.ui.screens.home.UpdateOffer
import io.openshm.patcher.ui.screens.install.GrantRow
import io.openshm.patcher.data.GrantKind
import io.openshm.patcher.ui.screens.install.InstallItem
import io.openshm.patcher.ui.screens.install.SelfAdbPhase
import io.openshm.patcher.ui.screens.install.SignatureConflict
import io.openshm.patcher.ui.screens.install.AdbOutcome
import io.openshm.patcher.ui.screens.install.InstallUiState
import io.openshm.patcher.device.DetectedWatch
import io.openshm.patcher.device.DeviceLogState
import io.openshm.patcher.device.DeviceLogsState
import io.openshm.patcher.device.DisconnectReason
import io.openshm.patcher.device.LogDevice
import io.openshm.patcher.device.LogLinkStatus
import io.openshm.patcher.ui.screens.devicelogs.DeviceLogsUiState
import io.openshm.patcher.ui.screens.profile.PairedCheck
import io.openshm.patcher.ui.screens.profile.ProfileUiState
import io.openshm.patcher.ui.screens.profile.WatchModelHint
import io.openshm.patcher.ui.screens.watchpair.WatchProfileCorrection
import io.openshm.patcher.ui.screens.selftest.AllSetUiState
import io.openshm.patcher.ui.screens.selftest.SelfTestFix
import io.openshm.patcher.ui.screens.selftest.SelfTestRow
import io.openshm.patcher.ui.screens.selftest.SelfTestSection
import io.openshm.patcher.ui.screens.selftest.SelfTestText
import io.openshm.patcher.ui.screens.selftest.SelfTestUiState
import io.openshm.patcher.ui.screens.watchpair.WatchPairUiState
import io.openshm.patcher.ui.screens.wearable.BondedDevice
import io.openshm.patcher.ui.screens.wearable.WearableFacts
import io.openshm.patcher.ui.screens.wearable.wearableState
import io.openshm.patcher.ui.screens.signingkey.ImportConfirmation
import io.openshm.patcher.ui.screens.signingkey.SigningKeyForm
import io.openshm.patcher.ui.screens.signingkey.SigningKeyUiState
import io.openshm.patcher.ui.screens.welcome.WelcomeUiState
import io.openshm.patcher.ui.screens.welcome.buildChanges
import io.openshm.patcher.R
import io.openshm.patcher.ui.screens.revert.Presence
import io.openshm.patcher.ui.screens.revert.RevertAction
import io.openshm.patcher.ui.screens.revert.RevertItem
import io.openshm.patcher.ui.screens.revert.RevertPhase
import io.openshm.patcher.ui.screens.revert.RevertRow
import io.openshm.patcher.ui.screens.revert.RevertScope
import io.openshm.patcher.ui.screens.revert.RevertUiState
import io.openshm.patcher.ui.screens.revert.SelfUninstallResult
import io.openshm.patcher.ui.screens.revert.StepOutcome
import io.openshm.patcher.ui.screens.revert.WatchStatus

/**
 * Fake UiState for previews and the Compose Driver. Everything structural (inputs, patches,
 * outputs, grants, stock apps) comes from the bundled catalogue; only the dynamic parts (progress,
 * sizes, the sample prefix and the sample watch address) are invented, and only in this debug source set.
 */
internal object PreviewData {
    /** The same shape the app generates: `io.openshm.u<6 hex>`. */
    const val PREFIX = "io.openshm.u3fa91c"

    /** A documentation-range address (RFC 5737), never a real device. */
    const val WATCH_ADDRESS = "192.0.2.17:37115"

    private const val MB = 1024L * 1024L

    private val session = SessionState(WatchProfile.WearOs5, PREFIX)

    fun welcome(sheet: Boolean = false, logsAvailable: Boolean = false, canRevert: Boolean = false) =
        WelcomeUiState(changesSheetVisible = sheet, changes = buildChanges(PREFIX, WatchProfile.WearOs5), logsAvailable = logsAvailable, canRevert = canRevert)

    private fun revertItem(outputId: String, device: Device, action: RevertAction = RevertAction.Uninstall) = AppCatalogue.current.output(outputId).let {
        RevertItem(device, it.label, it.packageName(PREFIX), action)
    }

    /** What a full install leaves: three watch apps, the stock app turned off, the display setting, three phone apps. */
    private fun revertRows(outcomes: Map<String, StepOutcome> = emptyMap(), withWatch: Boolean = true, withPhone: Boolean = true): List<RevertRow> {
        val catalogue = AppCatalogue.current
        val stock = catalogue.stockAppsToDisable.first { it.device == Device.Watch }
        val items = buildList {
            if (withWatch) {
                add(revertItem(SampleApps.watchLinked.id, Device.Watch))
                add(revertItem(SampleApps.watchOther.id, Device.Watch))
                add(revertItem(SampleApps.watchMain.id, Device.Watch))
                add(RevertItem(Device.Watch, stock.label, stock.packageName, RevertAction.Enable))
                catalogue.platform.revertSettings.filter { it.device == "watch" }.forEach {
                    add(RevertItem(Device.Watch, it.key, it.key, RevertAction.RestoreSetting))
                }
                catalogue.globalSettingEntries.keys.forEach { add(RevertItem(Device.Watch, it, it, RevertAction.RemoveExemption)) }
            }
            if (withPhone) {
                add(revertItem(SampleApps.phoneExtra.id, Device.Phone))
                add(revertItem(SampleApps.phoneSigner.id, Device.Phone))
                add(revertItem(SampleApps.phoneMain.id, Device.Phone))
            }
        }
        return items.map { RevertRow(it, outcomes[it.key]) }
    }

    fun revertReview() = RevertUiState(
        phase = RevertPhase.Review,
        rows = revertRows(),
        notInstalled = listOf(RevertItem(Device.Watch, "Alarm", "${SampleApps.watchOther.packageName(PREFIX)}.old", RevertAction.Uninstall, Presence.Absent)),
    )

    fun revertProbing() = RevertUiState(phase = RevertPhase.Probing)

    /** The watch could not be reached: the phone's entries wait for the user to retry or skip the watch. */
    fun revertWatchUnreachable() = RevertUiState(
        phase = RevertPhase.Review,
        rows = revertRows(withWatch = false),
        watch = WatchStatus.Unreachable,
        watchErrorRes = R.string.watch_error_unreachable,
    )

    fun revertRunning(): RevertUiState {
        val rows = revertRows()
        val outcomes = mapOf(
            rows[0].item.key to StepOutcome.Done,
            rows[1].item.key to StepOutcome.Done,
            rows[2].item.key to StepOutcome.Running,
        )
        return RevertUiState(phase = RevertPhase.Running, rows = revertRows(outcomes))
    }

    fun revertDoneComplete() = RevertUiState(
        phase = RevertPhase.Done,
        complete = true,
        rows = revertRows(revertRows().associate { it.item.key to StepOutcome.Done }),
    )

    /** The user declined one phone prompt and the watch dropped out half way. */
    private fun scopedRevertItem(outputId: String, device: Device) = revertItem(outputId, device).copy(outputId = outputId)

    /** "Restore the watch" waiting for the confirmation: the watch apps and the settings it changed. */
    fun revertWatchReview() = RevertUiState(
        scope = RevertScope.Watch,
        phase = RevertPhase.Review,
        rows = revertRows(withPhone = false),
    )

    /** One phone app removed from Home: the phone is the only device involved. */
    fun revertOutputDone(): RevertUiState {
        val item = scopedRevertItem(SampleApps.phoneSigner.id, Device.Phone)
        return RevertUiState(
            scope = RevertScope.Output(SampleApps.phoneSigner.id),
            phase = RevertPhase.Done,
            complete = true,
            watch = WatchStatus.NotNeeded,
            rows = listOf(RevertRow(item, StepOutcome.Done)),
        )
    }

    fun revertDonePartial(): RevertUiState {
        val rows = revertRows()
        val outcomes = rows.associate { it.item.key to (StepOutcome.Done as StepOutcome) } + mapOf(
            rows[3].item.key to StepOutcome.WatchUnreachable("The watch is not reachable"),
            rows[4].item.key to StepOutcome.WatchUnreachable("The watch is not reachable"),
            rows[7].item.key to StepOutcome.Cancelled,
        )
        return RevertUiState(
            phase = RevertPhase.Done,
            complete = false,
            watch = WatchStatus.Unreachable,
            rows = revertRows(outcomes),
            selfUninstall = SelfUninstallResult.Cancelled,
        )
    }

    fun profile() = ProfileUiState()

    fun profileCertainHint() = ProfileUiState(
        hint = WatchModelHint.Certain("Galaxy Watch7 (A1B2)"),
        pairedCheck = PairedCheck.Done,
    )

    fun profileDependsHint() = ProfileUiState(
        selected = WatchProfile.WearOs3Or4,
        hint = WatchModelHint.Depends("Galaxy Watch6 (A1B2)"),
        pairedCheck = PairedCheck.Done,
    )

    fun profileDetected() = ProfileUiState(
        selected = WatchProfile.WearOs3Or4,
        detected = DetectedWatch(33, "13"),
    )

    fun profileNetworkDetected() = ProfileUiState(
        detected = DetectedWatch(36, null, DetectedWatch.Source.Network, "SM-R920"),
    )

    fun profileDenied() = ProfileUiState(pairedCheck = PairedCheck.Denied)

    fun wearable(
        packages: Set<String> = AppCatalogue.current.platform.companionApp.let { setOf(it.packageName, it.watchPlugins[1]) },
        bluetoothAllowed: Boolean = true,
        bonded: List<BondedDevice> = listOf(BondedDevice("Galaxy Watch5 Pro (A1B2)", 0x0700)),
    ) = AppCatalogue.current.platform.companionApp.let { wearableState(WearableFacts(packages, bluetoothAllowed, bonded), it) }

    fun watchPairEmpty() = WatchPairUiState()

    fun watchPairCorrection() = WatchPairUiState(
        foundAddress = WATCH_ADDRESS,
        guideOpen = false,
        correction = WatchProfileCorrection(WatchProfile.WearOs3Or4, "13"),
    )

    /** Found by discovery: the guide has closed by itself and the code entry shows. */
    fun watchPairReady() = WatchPairUiState(foundAddress = WATCH_ADDRESS, guideOpen = false, code = "123456")

    fun watchPairGuide(step: Int) = WatchPairUiState(guideStep = step)

    fun watchPairManual(host: String = "", port: String = "", code: String = "") =
        WatchPairUiState(guideOpen = false, manual = true, host = host, port = port, code = code)

    fun watchPairPairing() = WatchPairUiState(foundAddress = WATCH_ADDRESS, guideOpen = false, code = "123456", pairing = true)

    fun watchPairReconnecting() = WatchPairUiState(guideOpen = false, reconnecting = true)

    fun watchPairReconnectHint() = WatchPairUiState(guideOpen = false, rememberedNotFound = true)

    fun watchPairReconnected() = WatchPairUiState(paired = true, reconnected = true, reconnectedModel = "SM-R920")

    fun watchPairError() =
        WatchPairUiState(foundAddress = WATCH_ADDRESS, guideOpen = false, code = "123456", errorRes = R.string.watchpair_error_wrong_code)

    fun acquire() = AcquireUiState(
        listOf(
            AcquireCard(SampleApps.input(SampleApps.phoneMain), AcquireProgress.Verified(91 * MB)),
            AcquireCard(SampleApps.input(SampleApps.watchMain), AcquireProgress.Downloading(58 * MB, 91 * MB)),
            AcquireCard(SampleApps.input(SampleApps.watchOther)),
        ),
        optionalApps = AppCatalogue.current.apps.filter { it.optional }.let { apps ->
            // the last one stands for an app a catalogue update added: off and marked new
            apps.mapIndexed { i, app -> OptionalAppToggle(app, i == 0, isNew = i == apps.lastIndex) }
        },
    )

    fun acquireAllVerified() = AcquireUiState(
        AppCatalogue.current.inputs.map { AcquireCard(it, AcquireProgress.Verified(40 * MB)) },
    )

    fun guidedBrowser(step: Int = 2, wrongVersion: Boolean = false): GuidedBrowserUiState {
        val (title, body) = when (step) {
            1 -> "Open the right release" to "Open version 1.5.2.009 of the app."
            2 -> "Pick the variant" to "In the variants table, pick the APK (not BUNDLE) marked nodpi for version 1.5.2.009."
            else -> "Download" to "Tap Download APK. The patcher picks the file up when it finishes."
        }
        return GuidedBrowserUiState(
            host = "www.apkmirror.com",
            appLabel = SampleApps.input(SampleApps.watchMain).label,
            coachStep = step,
            coachTotal = 3,
            coachTitle = title,
            coachBody = if (wrongVersion) "That is another version. Go back and open 1.5.2.009." else body,
            target = "1.5.2.009 · APK, not bundle · nodpi · armeabi-v7a",
        )
    }

    fun customize(focusInputIds: Set<String>? = null): CustomizeUiState = customizeStateFor(session, focusInputIds)

    /** A running build at output [number] (1-based) of [total]; the log has a few live lines. */
    fun build(stage: BuildStage = BuildStage.Apply, number: Int = 2, total: Int = 5) =
        BuildUiState(
            patchCount = AppCatalogue.current.patternCount(SessionState().inputIds),
            running = true,
            overall = ((number - 1) + stage.ordinal / BuildStage.entries.size.toFloat()) / total,
            currentApp = AppCatalogue.current.outputs[(number - 1).coerceIn(0, AppCatalogue.current.outputs.lastIndex)].let {
                CurrentApp(it.id, it.label, it.packageName(PREFIX), it.device, number, total)
            },
            log = listOf(
                "00:41 == ${AppCatalogue.current.outputs[1].id} (2/5) ==",
                "00:41 ok   check-request (0 ms)",
                "00:42 ok   unpack (118 ms)",
                "00:43 ok   detect-family (240 ms)",
                *AppCatalogue.current.patches(requireNotNull(SampleApps.phoneMain.inputId)).filter { !it.injection }.take(2)
                    .mapIndexed { i, patch -> "00:44   + ${patch.id}: ${3 - 2 * i} patched site${if (i == 0) "s" else ""}" }.toTypedArray(),
            ),
        ).startStage(stage)

    /** The same build after the user cancelled it. */
    fun buildCancelled() = build().copy(running = false, cancelled = true)

    fun buildFinished() =
        BuildUiState(patchCount = AppCatalogue.current.patternCount(SessionState().inputIds)).finish()

    fun buildDone(backup: KeyBackupStatus = KeyBackupStatus.Hidden, reused: Set<String> = emptySet()) = BuildDoneUiState(
        backup = backup,
        outputs = AppCatalogue.current.outputs.map {
            BuiltOutput(it.id, it.label, it.device, it.packageName(PREFIX), sizeBytes = (30 + it.id.length * 3) * MB, reused = it.id in reused)
        },
        patchCount = AppCatalogue.current.patternCount(SessionState().inputIds),
    )

    private fun installItems(device: Device, grantStatus: (Int) -> CheckStatus, itemStatus: (Int) -> CheckStatus) =
        AppCatalogue.current.outputs.filter { it.device == device }.mapIndexed { index, out ->
            InstallItem(
                outputId = out.id,
                label = out.label,
                packageName = out.packageName(PREFIX),
                status = itemStatus(index),
                grants = AppCatalogue.current.grants[out.id].orEmpty().map {
                    GrantRow(it, grantStatus(index), manual = device == Device.Phone && it.kind in PHONE_USER_KINDS)
                },
                onboarding = out.userOnboarding,
            )
        }

    private val PHONE_USER_KINDS = setOf(GrantKind.Permission, GrantKind.AppOp)

    /** Health Monitor installed, the bridge being sent. */
    fun installPhone() = InstallUiState(
        installItems(Device.Phone, { CheckStatus.Pending }) { i ->
            if (i == 0) CheckStatus.Passed else CheckStatus.Running
        },
        running = true,
    )

    /** Everything installed; some access granted, the rest waiting for the user, and the Wireless debugging fallback at the code step. */
    fun installPhoneGrants(adb: SelfAdbPhase? = SelfAdbPhase.WaitingForCode) = InstallUiState(
        installItems(Device.Phone, { CheckStatus.Pending }) { CheckStatus.Passed }.map { item ->
            item.copy(grants = item.grants.mapIndexed { n, row -> if (n < 3) row.copy(status = CheckStatus.Passed) else row })
        },
        selfAdb = adb,
    )

    /** The Wireless debugging run ended with [outcome]: the dialog or overlay is up over the list. */
    fun installPhoneAdbOutcome(outcome: AdbOutcome) = installPhoneGrants(adb = null).copy(adbOutcome = outcome)

    /** Health Monitor refused because another key signed the installed copy; optionally with the confirmation open. */
    fun installPhoneConflict(confirming: Boolean = false): InstallUiState {
        val items = installItems(Device.Phone, { CheckStatus.Pending }) { CheckStatus.Pending }
            .mapIndexed { i, item -> if (i == 0) item.copy(status = CheckStatus.Failed) else item }
        return InstallUiState(
            items,
            errorRes = R.string.reinstall_error_phone,
            errorDetail = "INSTALL_FAILED_UPDATE_INCOMPATIBLE",
            conflict = SignatureConflict(items[0].outputId, items[0].packageName, Device.Phone),
            confirmingReinstall = confirming,
        )
    }

    /** Android is asking to remove a bridge copy of an earlier prefix; the notice is up before its dialog. */
    fun installPhoneRemovingLeftovers() = InstallUiState(
        installItems(Device.Phone, { CheckStatus.Pending }) { CheckStatus.Pending },
        running = true,
        removingLeftovers = listOf(SampleApps.leftover(SampleApps.phoneSigner)),
    )

    /** The removal of that copy was declined, so it stays and the notice says how to retry. */
    fun installPhoneLeftoversKept() = InstallUiState(
        installItems(Device.Phone, { CheckStatus.Pending }) { CheckStatus.Pending },
        leftoversKept = listOf(SampleApps.leftover(SampleApps.phoneSigner)),
    )

    /** Everything is installed, but copies of an earlier prefix are still on the phone: the notice offers to remove them. */
    fun installPhoneLeftoversFound() = InstallUiState(
        installItems(Device.Phone, { CheckStatus.Passed }) { CheckStatus.Passed },
        leftoversFound = listOf("io.openshm.u5c71d0.shealth", "io.openshm.u8b02e4.shealth", "io.openshm.u8b02e4.shmbridge.phone"),
    )

    fun installWatch() = InstallUiState(
        installItems(Device.Watch, { CheckStatus.Pending }) { i ->
            when (i) {
                0 -> CheckStatus.Passed
                1 -> CheckStatus.Running
                else -> CheckStatus.Pending
            }
        },
        running = true,
    )

    fun installWatchUnreachable() = InstallUiState(
        installItems(Device.Watch, { CheckStatus.Pending }) { i -> if (i == 0) CheckStatus.Failed else CheckStatus.Pending },
        errorRes = R.string.watch_error_unreachable,
        errorDetail = "The watch's Wireless debugging service was not found",
    )

    fun devMode() = DevModeUiState()

    fun disableStock() = DisableStockUiState(
        AppCatalogue.current.stockAppsToDisable.filter { it.device == Device.Watch }.map { StockAppChoice(it, selected = true) },
    )

    /** The watch was checked and the stock app is off already. */
    fun disableStockAlreadyOff() = DisableStockUiState(
        AppCatalogue.current.stockAppsToDisable.filter { it.device == Device.Watch }
            .map { StockAppChoice(it, selected = false, outcome = StockOutcome.AlreadyOff) },
    )

    private fun t(res: Int, vararg args: String) = SelfTestText(res, args.toList())

    private fun app(id: String) = AppCatalogue.current.output(id).label

    private val humanQuestions = listOf(
        Triple("human-platform", R.string.selftest_watch_platform, R.string.selftest_platform_question),
        Triple("human-watch-connected", R.string.selftest_gms_title, R.string.selftest_gms_question),
        Triple("human-shm", R.string.selftest_shm_title, R.string.selftest_shm_question),
        Triple("human-ecg", R.string.selftest_ecg_title, R.string.selftest_ecg_question),
    )

    private fun human(answered: Int, failedAt: Int? = null) = SelfTestSection(
        R.string.selftest_section_human,
        humanQuestions.mapIndexed { i, (id, title, question) ->
            val status = when {
                i == failedAt -> CheckStatus.Failed
                i < answered -> CheckStatus.Passed
                else -> CheckStatus.Pending
            }
            SelfTestRow(
                id, t(title), status,
                detail = if (i == failedAt) t(R.string.selftest_detail_answered_no) else null,
                fix = if (i == failedAt) SelfTestFix.DevMode else null,
                question = question,
            )
        },
    )

    private fun checkedRow(id: String, title: SelfTestText, detail: SelfTestText, status: CheckStatus = CheckStatus.Passed, fix: SelfTestFix? = null) =
        SelfTestRow(id, title, status, detail, fix)

    /** Every automated check passed and the questions are being answered. */
    fun selfTest(): SelfTestUiState = SelfTestUiState(
        listOf(
            SelfTestSection(
                R.string.selftest_section_phone,
                listOf(
                    checkedRow("phone-pkg-${SampleApps.phoneMain.id}", t(R.string.selftest_package_title, app(SampleApps.phoneMain.id)), t(R.string.selftest_detail_package_ok, "1.5.2.004")),
                    checkedRow("phone-pkg-${SampleApps.phoneSigner.id}", t(R.string.selftest_package_title, app(SampleApps.phoneSigner.id)), t(R.string.selftest_detail_package_ok_no_version)),
                    checkedRow("phone-grants-${SampleApps.phoneSigner.id}", t(R.string.selftest_grants_title, app(SampleApps.phoneSigner.id)), t(R.string.selftest_detail_grants_ok)),
                ),
            ),
            SelfTestSection(
                R.string.selftest_section_watch,
                listOf(
                    checkedRow("watch-pkg-${SampleApps.watchMain.id}", t(R.string.selftest_package_title, app(SampleApps.watchMain.id)), t(R.string.selftest_detail_watch_ok)),
                    checkedRow("watch-pkg-${SampleApps.watchLinked.id}", t(R.string.selftest_package_title, app(SampleApps.watchLinked.id)), t(R.string.selftest_detail_watch_ok)),
                    checkedRow("watch-grants-${SampleApps.watchLinked.id}", t(R.string.selftest_grants_title, app(SampleApps.watchLinked.id)), t(R.string.selftest_detail_grants_ok)),
                    checkedRow("watch-stock", t(R.string.selftest_stock_title, "Samsung Health Monitor"), t(R.string.selftest_detail_stock_off)),
                ),
            ),
            SelfTestSection(
                R.string.selftest_section_link,
                listOf(checkedRow("link-bridge", t(R.string.selftest_bridge_link_title), t(R.string.selftest_detail_bridge_ok))),
            ),
            human(answered = 1),
        ),
    )

    /** Every check passed and the answers were reused: nothing they depend on changed. */
    fun selfTestReused(): SelfTestUiState = selfTest().let { s ->
        s.copy(
            manualReused = true,
            sections = s.sections.map { section ->
                section.copy(rows = section.rows.map { if (it.isHuman) it.copy(status = CheckStatus.Passed, detail = t(R.string.selftest_detail_answer_reused)) else it })
            },
        )
    }

    /** A run with failures that have a fix, a warning and a link that is down. */
    fun selfTestFailures(): SelfTestUiState = SelfTestUiState(
        listOf(
            SelfTestSection(
                R.string.selftest_section_phone,
                listOf(
                    checkedRow(
                        "phone-pkg-${SampleApps.phoneMain.id}", t(R.string.selftest_package_title, app(SampleApps.phoneMain.id)),
                        t(R.string.selftest_detail_hash_mismatch), CheckStatus.Failed, SelfTestFix.InstallPhone,
                    ),
                    checkedRow("phone-pkg-${SampleApps.phoneSigner.id}", t(R.string.selftest_package_title, app(SampleApps.phoneSigner.id)), t(R.string.selftest_detail_package_ok, "0.3.0")),
                    checkedRow(
                        "phone-grants-${SampleApps.phoneSigner.id}", t(R.string.selftest_grants_title, app(SampleApps.phoneSigner.id)),
                        t(R.string.selftest_detail_grants_missing, "BridgeNotificationListener, BLUETOOTH_CONNECT"), CheckStatus.Failed, SelfTestFix.InstallPhone,
                    ),
                ),
            ),
            SelfTestSection(
                R.string.selftest_section_watch,
                listOf(
                    checkedRow("watch-pkg-${SampleApps.watchMain.id}", t(R.string.selftest_package_title, app(SampleApps.watchMain.id)), t(R.string.selftest_detail_watch_ok)),
                    checkedRow(
                        "watch-grants-${SampleApps.watchMain.id}", t(R.string.selftest_grants_title, app(SampleApps.watchMain.id)),
                        t(R.string.selftest_detail_grants_optional, "SCHEDULE_EXACT_ALARM"), CheckStatus.Warning, SelfTestFix.InstallWatch,
                    ),
                    checkedRow(
                        "watch-stock", t(R.string.selftest_stock_title, "Samsung Health Monitor"),
                        t(R.string.selftest_detail_stock_still_on), CheckStatus.Warning, SelfTestFix.DisableStock,
                    ),
                ),
            ),
            SelfTestSection(
                R.string.selftest_section_link,
                listOf(
                    checkedRow(
                        "link-bridge", t(R.string.selftest_bridge_link_title),
                        t(R.string.selftest_detail_bridge_link_down), CheckStatus.Failed,
                    ),
                ),
            ),
            human(answered = 1, failedAt = 1),
        ),
    )

    /** The watch cannot be reached: every watch row is skipped and points to pairing; one row is still running. */
    fun selfTestWatchOff(): SelfTestUiState {
        val skipped = { id: String, title: SelfTestText ->
            checkedRow(id, title, t(R.string.selftest_detail_watch_skipped), CheckStatus.Warning, SelfTestFix.WatchPair)
        }
        return SelfTestUiState(
            listOf(
                SelfTestSection(
                    R.string.selftest_section_phone,
                    listOf(
                        checkedRow("phone-pkg-${SampleApps.phoneMain.id}", t(R.string.selftest_package_title, app(SampleApps.phoneMain.id)), t(R.string.selftest_detail_package_ok, "1.5.2.004")),
                        SelfTestRow("phone-grants-${SampleApps.phoneSigner.id}", t(R.string.selftest_grants_title, app(SampleApps.phoneSigner.id)), CheckStatus.Running),
                    ),
                ),
                SelfTestSection(
                    R.string.selftest_section_watch,
                    listOf(
                        skipped("watch-pkg-${SampleApps.watchMain.id}", t(R.string.selftest_package_title, app(SampleApps.watchMain.id))),
                        skipped("watch-pkg-${SampleApps.watchLinked.id}", t(R.string.selftest_package_title, app(SampleApps.watchLinked.id))),
                        skipped("watch-stock", t(R.string.selftest_stock_title, "Samsung Health Monitor")),
                    ),
                ),
                human(answered = 0),
            ),
        )
    }

    fun allSet(logsAvailable: Boolean = false) = AllSetUiState(passed = 8, total = 8, logsAvailable = logsAvailable)

    private val logSamples get() = listOf(
        "1234  1301 I ActivityManager: Start proc 4821:${SampleApps.watchMain.packageName(PREFIX)}/u0a123 for service",
        "4821  4821 D ShmBridge: bridge starting, protocol 3",
        "4821  4850 I HealthTracking: connected to the sensor service",
        "4821  4850 W HealthTracking: ECG sensor busy, retrying in 500 ms",
        "4821  4850 I HealthTracking: ECG tracker ready",
        "4821  4821 D AlarmBridge: alarm channel opened",
    )

    /** About 40 threadtime lines, enough to scroll. */
    fun deviceLogLines(count: Int = 40): List<String> =
        List(count) { "10-12 09:14:%02d.%03d  %s".format(it / 3, (it * 137) % 1000, logSamples[it % logSamples.size]) }

    fun deviceLogs(tab: LogDevice = LogDevice.Watch, watchStatus: LogLinkStatus = LogLinkStatus.Streaming) = DeviceLogsUiState(
        logs = DeviceLogsState(
            capturing = true,
            startedAtMillis = System.currentTimeMillis() - 6 * 60_000L,
            deadlineMillis = System.currentTimeMillis() + 24 * 60_000L,
            watch = DeviceLogState(
                LogDevice.Watch, watchStatus, lineCount = 1284,
                packages = listOf(SampleApps.watchMain.packageName(PREFIX), SampleApps.watchLinked.packageName(PREFIX)) +
                    AppCatalogue.current.platform.logPackages["watch"].orEmpty(),
                tail = deviceLogLines(), deviceLabel = "SM-L320 · Android 15",
            ),
            phone = DeviceLogState(LogDevice.Phone, LogLinkStatus.Disconnected(DisconnectReason.WirelessDebuggingOff)),
        ),
        tab = tab,
    )

    /** Device logs before any recording: the start card with "Include health data" off. */
    fun deviceLogsIdle() = deviceLogs().let { state ->
        state.copy(logs = state.logs.copy(capturing = false, startedAtMillis = null, deadlineMillis = null, watch = state.logs.watch.copy(status = LogLinkStatus.Idle)))
    }

    /** The export review with personal details hidden, as the redactor writes them. */
    fun deviceLogsReview(): DeviceLogsUiState {
        val redactor = io.openshm.patcher.device.logs.LogRedactor(PREFIX)
        val lines = deviceLogLines().map(redactor::redact)
        return deviceLogsIdle().copy(
            logs = deviceLogsIdle().logs.copy(healthCaptured = true),
            review = io.openshm.patcher.ui.screens.devicelogs.ExportReviewState(
                redact = true,
                includeHealth = false,
                preview = listOf(
                    io.openshm.patcher.device.logs.LogExport.SectionPreview("WATCH", "SM-L320 · Android 15", lines.take(8), lines.takeLast(4), 1284),
                    io.openshm.patcher.device.logs.LogExport.SectionPreview("PHONE", null, emptyList(), emptyList(), 0),
                ),
            ),
        )
    }

    /** [restoreSheet] opens the restore sheet for the build [restoreOf] (the watch Health Monitor by default). */
    fun home(
        update: Boolean = true, restoreSheet: Boolean = false, menu: Boolean = false, patchesOnly: Boolean = false,
        restoreOf: String = SampleApps.watchMain.id, newAccess: Boolean = false,
    ): HomeUiState {
        val builds = AppCatalogue.current.outputs.map { InstalledBuild(it.id, it.label, it.packageName(PREFIX), it.device, customizable = it.inputId != null) }
        return HomeUiState(
            status = HomeStatus(CheckStatus.Passed, daysAgo = 2),
            update = when {
                !update -> null
                newAccess -> {
                    val bridge = AppCatalogue.current.output("bridge-watch")
                    UpdateOffer(
                        bridge.label, "", "", accessOnly = true,
                        newGrants = AppCatalogue.current.grants.getValue(bridge.id).filter { it.engine?.forApp != null }
                            .map { OfferGrant(bridge.label, it) },
                        newApps = listOf(AppCatalogue.current.apps.first { it.id == "alarm" }.title),
                    )
                }
                patchesOnly -> UpdateOffer(SampleApps.input(SampleApps.watchMain).label, "1.5.2.009", "1.5.2.009", patchesOnly = true)
                else -> UpdateOffer(SampleApps.input(SampleApps.watchMain).label, "1.5.2.009", "1.5.3.000")
            },
            builds = builds,
            menuOpen = menu,
            restoreTarget = if (restoreSheet) builds.first { it.id == restoreOf } else null,
        )
    }

    private const val SAMPLE_SHA = "dc277d5d75f361b48da0bff95496463c464ad303419d8f19da38a990d8239d99"
    private const val OTHER_SHA = "3b9a0c41e2d57f86a1c4d09be7f2538a64d1e0c97b35f82a46de10b9c78f5a02"

    fun signingKey(
        keyExists: Boolean = true,
        form: SigningKeyForm = SigningKeyForm.None,
        formError: Int? = null,
        backedUp: Boolean = false,
        confirmation: Boolean = false,
    ) = SigningKeyUiState(
        loading = false,
        keyExists = keyExists,
        certificateSha256 = if (keyExists) SAMPLE_SHA else null,
        backedUp = backedUp,
        form = form,
        formError = formError,
        confirmation = if (confirmation) ImportConfirmation(SAMPLE_SHA, OTHER_SHA) else null,
    )

    /** The signing key screen with the Google account switch on and the one-time notice for an earlier upload. */
    fun signingKeyCloud(notice: Boolean = true, choice: io.openshm.patcher.data.CloudChoice = io.openshm.patcher.data.CloudChoice.Allowed) =
        signingKey(backedUp = true).copy(
            cloudAvailable = true,
            cloudChoice = choice,
            cloud = if (choice == io.openshm.patcher.data.CloudChoice.Allowed) io.openshm.patcher.ui.screens.signingkey.CloudStatus.Saved else io.openshm.patcher.ui.screens.signingkey.CloudStatus.None,
            cloudStored = true,
            cloudNotice = notice,
        )
}
