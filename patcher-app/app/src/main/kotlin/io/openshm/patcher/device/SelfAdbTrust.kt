package io.openshm.patcher.device

import android.content.Context
import io.openshm.patcher.adb.AdbIdentity

/**
 * Remembers that this phone's own Wireless debugging trusted one of this app's keys. It only gates
 * features that listen on the network (see [AdbPresence]); it never grants anything. The record is
 * bound to the key's fingerprint ([AdbDevices]): after the key changed it no longer counts.
 */
object SelfAdbTrust {
    /** Called when a self-ADB session reached Connected with [identity]. */
    fun record(context: Context, identity: AdbIdentity) = AdbDevices.recordPhone(context, identity)

    fun isTrusted(context: Context): Boolean = AdbDevices.phonePaired(context)
}
