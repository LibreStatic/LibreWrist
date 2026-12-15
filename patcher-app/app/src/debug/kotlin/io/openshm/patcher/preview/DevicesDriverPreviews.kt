package io.openshm.patcher.preview

import androidx.compose.runtime.Composable
import io.openshm.patcher.R
import io.openshm.patcher.adb.AdbRole
import io.openshm.patcher.ui.screens.devices.DeviceCard
import io.openshm.patcher.ui.screens.devices.DeviceStatus
import io.openshm.patcher.ui.screens.devices.DevicesDialog
import io.openshm.patcher.ui.screens.devices.DevicesScreen
import io.openshm.patcher.ui.screens.devices.DevicesUiState

private const val SAMPLE_MD5 = "3F:2A:91:0C:7D:E4:55:18:A0:6B:C2:9E:41:D7:08:F3"
private const val SAMPLE_SHA = "9c4be0f1a27d5e83b6c01f4a9d2e7b58c3a1f06e4d9b27c85a3e0f1d6b4c2a97"
private const val PHONE_MD5 = "A1:07:5C:E2:9B:34:F8:61:0D:C7:2E:95:4A:B3:16:D0"
private const val PHONE_SHA = "1e7a3c95d0b4f28e6a1c07d5b9e3f4a28c6d1b0e97f3a5c24d8b6e1f0a3c5d79"

private fun sample(dialog: DevicesDialog? = null) = DevicesUiState(
    watch = DeviceCard(
        role = AdbRole.Watch,
        status = DeviceStatus.Connected,
        model = "SM-R910",
        serialTail = "3ABC",
        lastActivityAt = System.currentTimeMillis() - 4 * 60_000,
        operations = listOf(R.string.devices_op_install),
        busy = true,
        keyMd5 = SAMPLE_MD5,
        keySha256 = SAMPLE_SHA,
    ),
    phone = DeviceCard(
        role = AdbRole.Phone,
        status = DeviceStatus.NotConnected,
        model = "Pixel 8",
        lastActivityAt = System.currentTimeMillis() - 26 * 60 * 60_000L,
        keyMd5 = PHONE_MD5,
        keySha256 = PHONE_SHA,
    ),
    dialog = dialog,
)

/** Settings > Devices with a watch installing and this phone paired but idle. */
@Composable
fun DevicesDriver() = PreviewHost(ColorMode.Fallback) { DevicesScreen(sample(), onEvent = {}, onBack = {}) }

/** The phone still shares the watch's original key, and the watch was replaced. */
@Composable
fun DevicesSharedKeyDriver() = PreviewHost(ColorMode.Fallback) {
    DevicesScreen(
        sample().let {
            it.copy(
                watch = it.watch.copy(status = DeviceStatus.WrongDevice, operations = emptyList(), busy = false, sharedKey = true),
                phone = it.phone.copy(keyMd5 = SAMPLE_MD5, keySha256 = SAMPLE_SHA, sharedKey = true),
            )
        },
        onEvent = {},
        onBack = {},
    )
}

/** "Remove access on the device" instructions for this phone. */
@Composable
fun DevicesRemoveAccessDriver() = PreviewHost(ColorMode.Fallback) {
    DevicesScreen(sample(DevicesDialog.RemoveAccess(AdbRole.Phone)), onEvent = {}, onBack = {})
}

/** The watch key cannot be read: consent before a new key. */
@Composable
fun DevicesKeyUnreadableDriver() = PreviewHost(ColorMode.Fallback) {
    DevicesScreen(
        sample(DevicesDialog.ReplaceKey(AdbRole.Watch)).let {
            it.copy(watch = DeviceCard(AdbRole.Watch, DeviceStatus.KeyUnreadable))
        },
        onEvent = {},
        onBack = {},
    )
}
