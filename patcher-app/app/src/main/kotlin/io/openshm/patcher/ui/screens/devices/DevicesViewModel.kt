package io.openshm.patcher.ui.screens.devices

import android.app.Application
import android.os.Build
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.openshm.patcher.R
import io.openshm.patcher.adb.AdbDeviceRecord
import io.openshm.patcher.adb.AdbKeyStore
import io.openshm.patcher.adb.AdbRole
import io.openshm.patcher.adb.KeyStatus
import io.openshm.patcher.device.AdbDevices
import io.openshm.patcher.device.AdbPurpose
import io.openshm.patcher.device.DisconnectResult
import io.openshm.patcher.device.LaunchRequest
import io.openshm.patcher.device.PhoneSettings
import io.openshm.patcher.device.SelfAdbController
import io.openshm.patcher.device.SelfAdbPurpose
import io.openshm.patcher.device.SelfAdbSnapshot
import io.openshm.patcher.device.WatchConnection
import io.openshm.patcher.device.WatchLink
import io.openshm.patcher.device.WatchLinkStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class DeviceStatus { NotPaired, NotConnected, Connecting, Connected, NeedsPairing, WrongDevice, KeyUnreadable }

/** One device on the Devices screen. */
data class DeviceCard(
    val role: AdbRole,
    val status: DeviceStatus = DeviceStatus.NotPaired,
    val model: String? = null,
    val serialTail: String? = null,
    /** Last real operation (keep-alive pings excluded). */
    val lastActivityAt: Long? = null,
    /** What the connection is used for right now. */
    @StringRes val operations: List<Int> = emptyList(),
    /** A step runs that must not be interrupted: Disconnect and Forget wait. */
    val busy: Boolean = false,
    /** Fingerprint as Android shows it under Wireless debugging > Paired devices (MD5). */
    val keyMd5: String? = null,
    val keySha256: String? = null,
    /** This device uses the same key as the other one. */
    val sharedKey: Boolean = false,
) {
    val canDisconnect: Boolean get() = status == DeviceStatus.Connected || status == DeviceStatus.Connecting
    val canForget: Boolean get() = status != DeviceStatus.NotPaired || keyMd5 != null
}

sealed interface DevicesDialog {
    data class Forget(val role: AdbRole) : DevicesDialog
    data class RemoveAccess(val role: AdbRole) : DevicesDialog
    data class ReplaceKey(val role: AdbRole) : DevicesDialog
}

data class DevicesUiState(
    val watch: DeviceCard = DeviceCard(AdbRole.Watch),
    val phone: DeviceCard = DeviceCard(AdbRole.Phone),
    /** False when this version can only use one key for both devices. */
    val isolationAvailable: Boolean = true,
    /** The phone moves to its own key the next time it pairs (only while it shares the watch's key). */
    val separateRequested: Boolean = false,
    val dialog: DevicesDialog? = null,
    @StringRes val message: Int? = null,
)

sealed interface DevicesEvent {
    data class Disconnect(val role: AdbRole) : DevicesEvent
    data class AskForget(val role: AdbRole) : DevicesEvent
    data object ConfirmForget : DevicesEvent
    data class AskRemoveAccess(val role: AdbRole) : DevicesEvent
    data class AskReplaceKey(val role: AdbRole) : DevicesEvent
    data object ConfirmReplaceKey : DevicesEvent
    data class RequestSeparateKey(val requested: Boolean) : DevicesEvent
    data object OpenWirelessDebugging : DevicesEvent
    data object Dismiss : DevicesEvent
    data object MessageShown : DevicesEvent
}

/** The key behind a card, read without creating one. */
internal data class KeyInfo(val status: KeyStatus, val md5: String?, val sha256: String?)

internal fun keyInfo(store: AdbKeyStore): KeyInfo = when (val status = store.status()) {
    KeyStatus.Ready -> KeyInfo(status, runCatching { store.androidFingerprint() }.getOrNull(), runCatching { store.fingerprint() }.getOrNull())
    else -> KeyInfo(status, null, null)
}

@StringRes
internal fun purposeLabel(purpose: AdbPurpose): Int = when (purpose) {
    AdbPurpose.Detect -> R.string.devices_op_detect
    AdbPurpose.Pair -> R.string.devices_op_pair
    AdbPurpose.Build -> R.string.devices_op_build
    AdbPurpose.Install -> R.string.devices_op_install
    AdbPurpose.Revert -> R.string.devices_op_revert
    AdbPurpose.SelfTest -> R.string.devices_op_selftest
    AdbPurpose.DevMode -> R.string.devices_op_devmode
    AdbPurpose.DisableStock -> R.string.devices_op_disable_stock
    AdbPurpose.Diagnostics -> R.string.devices_op_diagnostics
}

@StringRes
internal fun phonePurposeLabel(purpose: SelfAdbPurpose): Int = when (purpose) {
    SelfAdbPurpose.PhoneGrants -> R.string.devices_op_install
    SelfAdbPurpose.Troubleshoot -> R.string.devices_op_troubleshoot
    SelfAdbPurpose.PhoneLog -> R.string.devices_op_diagnostics
    SelfAdbPurpose.Setup -> R.string.devices_op_pair
    SelfAdbPurpose.SelfTest -> R.string.devices_op_selftest
}

/** The watch's card from the link's status, its record (null when stale) and its key. */
internal fun watchCard(status: WatchLinkStatus, record: AdbDeviceRecord?, key: KeyInfo, sharedKey: Boolean): DeviceCard {
    val deviceStatus = when {
        key.status == KeyStatus.Unreadable -> DeviceStatus.KeyUnreadable
        else -> when (status.connection) {
            WatchConnection.NotPaired -> DeviceStatus.NotPaired
            WatchConnection.Idle -> DeviceStatus.NotConnected
            WatchConnection.Connecting -> DeviceStatus.Connecting
            WatchConnection.Connected -> DeviceStatus.Connected
            WatchConnection.NeedsPairing -> DeviceStatus.NeedsPairing
            WatchConnection.WrongDevice -> DeviceStatus.WrongDevice
            WatchConnection.KeyUnreadable -> DeviceStatus.KeyUnreadable
        }
    }
    return DeviceCard(
        role = AdbRole.Watch,
        status = deviceStatus,
        model = record?.model,
        serialTail = record?.serial?.takeLast(4),
        lastActivityAt = status.lastActivityAt ?: record?.lastActivityAt,
        operations = status.purposes.map(::purposeLabel).distinct(),
        busy = status.criticalBusy,
        keyMd5 = key.md5,
        keySha256 = key.sha256,
        sharedKey = sharedKey,
    )
}

/** This phone's card from the self-ADB attempt, whether the phone trusts the current key, its record and key. */
internal fun phoneCard(
    snapshot: SelfAdbSnapshot,
    paired: Boolean,
    record: AdbDeviceRecord?,
    key: KeyInfo,
    sharedKey: Boolean,
    model: String?,
): DeviceCard {
    val deviceStatus = when {
        key.status == KeyStatus.Unreadable -> DeviceStatus.KeyUnreadable
        snapshot.active && snapshot.client != null -> DeviceStatus.Connected
        snapshot.active -> DeviceStatus.Connecting
        paired -> DeviceStatus.NotConnected
        else -> DeviceStatus.NotPaired
    }
    return DeviceCard(
        role = AdbRole.Phone,
        status = deviceStatus,
        model = model,
        lastActivityAt = if (paired) record?.lastActivityAt else null,
        operations = if (snapshot.active) listOfNotNull(snapshot.purpose?.let(::phonePurposeLabel)) else emptyList(),
        busy = snapshot.granting,
        keyMd5 = key.md5,
        keySha256 = key.sha256,
        sharedKey = sharedKey,
    )
}

/**
 * The Devices screen: the paired watch and this phone, their connection, keys and the three distinct
 * actions (disconnect, forget on this phone, remove access on the device).
 */
class DevicesViewModel(application: Application) : AndroidViewModel(application) {
    private val link = WatchLink.get(application)
    private val identities = AdbDevices.identities(application)
    private val records = AdbDevices.records(application)

    private val _state = MutableStateFlow(DevicesUiState())
    val state: StateFlow<DevicesUiState> = _state.asStateFlow()

    private val outgoing = Channel<LaunchRequest>(Channel.BUFFERED)

    /** Settings screens to open; the nav host starts them from the activity. */
    val launches: Flow<LaunchRequest> = outgoing.receiveAsFlow()

    /** Bumped after every action that changes keys or records. */
    private val reload = MutableStateFlow(0)

    init {
        viewModelScope.launch(Dispatchers.IO) {
            combine(link.status, SelfAdbController.state, reload) { watch, phone, _ -> watch to phone }
                .collect { (watch, phone) -> refresh(watch, phone) }
        }
    }

    private fun refresh(watch: WatchLinkStatus, phone: SelfAdbSnapshot) {
        val shared = identities.phoneSharesWatchKey()
        val watchKey = keyInfo(identities.watch.store)
        val phoneIdentity = identities.phoneConnect()
        val phoneKey = keyInfo(phoneIdentity.store)
        val watchRecord = records.get(AdbRole.Watch)?.takeIf { it.isFor(watchKey.sha256) }
        val phoneRecord = records.get(AdbRole.Phone)?.takeIf { it.isFor(phoneKey.sha256) }
        val watchCard = watchCard(watch, watchRecord, watchKey, shared && phoneRecord != null)
        val phoneCard = phoneCard(phone, phoneRecord != null, phoneRecord, phoneKey, shared, Build.MODEL)
        _state.update {
            it.copy(
                watch = watchCard,
                phone = phoneCard,
                isolationAvailable = identities.isolationAvailable,
                separateRequested = identities.separateRequested(),
            )
        }
    }

    fun onEvent(event: DevicesEvent) {
        when (event) {
            is DevicesEvent.Disconnect -> disconnect(event.role)
            is DevicesEvent.AskForget -> _state.update { it.copy(dialog = DevicesDialog.Forget(event.role)) }
            DevicesEvent.ConfirmForget -> (_state.value.dialog as? DevicesDialog.Forget)?.let { forget(it.role) }
            is DevicesEvent.AskRemoveAccess -> _state.update { it.copy(dialog = DevicesDialog.RemoveAccess(event.role)) }
            is DevicesEvent.AskReplaceKey -> _state.update { it.copy(dialog = DevicesDialog.ReplaceKey(event.role)) }
            DevicesEvent.ConfirmReplaceKey -> (_state.value.dialog as? DevicesDialog.ReplaceKey)?.let { replaceKey(it.role) }
            is DevicesEvent.RequestSeparateKey -> background {
                identities.requestSeparatePhone(event.requested)
            }
            DevicesEvent.OpenWirelessDebugging -> outgoing.trySend(PhoneSettings.wirelessDebugging().copy(guide = null))
            DevicesEvent.Dismiss -> _state.update { it.copy(dialog = null) }
            DevicesEvent.MessageShown -> _state.update { it.copy(message = null) }
        }
    }

    private fun disconnect(role: AdbRole) {
        val message = when (role) {
            AdbRole.Watch -> when (link.disconnect()) {
                is DisconnectResult.Busy -> R.string.devices_busy
                DisconnectResult.Done -> R.string.devices_disconnected
                DisconnectResult.NotConnected -> null
            }
            AdbRole.Phone -> {
                val snapshot = SelfAdbController.state.value
                when {
                    snapshot.granting -> R.string.devices_busy
                    snapshot.active -> {
                        SelfAdbController.finish()
                        R.string.devices_disconnected
                    }
                    else -> null
                }
            }
        }
        _state.update { it.copy(message = message) }
    }

    private fun forget(role: AdbRole) {
        _state.update { it.copy(dialog = null) }
        background {
            val busy = when (role) {
                AdbRole.Watch -> forgetWatch()
                AdbRole.Phone -> forgetPhone()
            }
            if (busy) _state.update { it.copy(message = R.string.devices_busy) }
        }
    }

    /** True when refused because a step runs. */
    private fun forgetWatch(): Boolean {
        val phoneShares = identities.phoneSharesWatchKey()
        if (phoneShares && SelfAdbController.state.value.granting) return true
        if (link.forgetPairing() is DisconnectResult.Busy) return true
        // The record is gone first; then the key (nothing points to a missing key in between).
        if (phoneShares) {
            if (SelfAdbController.state.value.active) SelfAdbController.finish()
            records.remove(AdbRole.Phone)
            identities.detachPhoneFromLegacy()
        }
        identities.watch.store.reset()
        AdbDevices.invalidateFingerprints()
        return false
    }

    private fun forgetPhone(): Boolean {
        val snapshot = SelfAdbController.state.value
        if (snapshot.granting) return true
        if (snapshot.active) SelfAdbController.finish()
        val identity = identities.phoneConnect()
        records.remove(AdbRole.Phone)
        if (identity.isLegacy) {
            // The watch still needs the original key: LibreWrist only stops using it for this phone.
            identities.detachPhoneFromLegacy()
        } else {
            identity.store.reset()
        }
        AdbDevices.invalidateFingerprints()
        return false
    }

    private fun replaceKey(role: AdbRole) {
        _state.update { it.copy(dialog = null) }
        background {
            val store = if (role == AdbRole.Watch) identities.watch.store else identities.phoneConnect().store
            store.replaceUnreadable()
            records.remove(role)
            AdbDevices.invalidateFingerprints()
        }
    }

    private fun background(block: () -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching(block)
            reload.update { it + 1 }
        }
    }
}
