package io.openshm.patcher.device

import io.openshm.patcher.adb.AdbException
import io.openshm.patcher.adb.ShellResult
import io.openshm.patcher.adb.WrongDeviceReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class WatchCheckerTest {
    private val pkg = "com.samsung.android.shealthmonitors"
    private val apk = "/data/app/~~x/$pkg-y/base.apk"

    private val withDriver = "    812 Ljava/lang/Object;\n      2 debug.shminterop.green_probe\n"
    private val withoutDriver = "    812 Ljava/lang/Object;\n"

    private class MapCache(val map: MutableMap<String, Boolean> = mutableMapOf()) : SupportCache {
        override fun get(key: String) = map[key]
        override fun put(key: String, value: Boolean) { map[key] = value }
    }

    private class Watch(
        val installed: Boolean = true,
        val unzipOut: String = "    812 Ljava/lang/Object;\n      2 debug.shminterop.green_probe\n",
        val unzipExit: Int = 0,
        val model: String = "SM-R920\n",
        val ppg: String = "0\n",
        val dumpsys: String = "    lastUpdateTime=2026-12-01 10:00:00\n",
        val pkgApk: String = "/data/app/~~x/com.samsung.android.shealthmonitors-y/base.apk",
        val serial: String = "RFATC068KTT\n",
        val ppgExit: Int = 0,
        val pmFails: Boolean = false,
        val modelFails: Boolean = false,
        val pmPathExit: Int? = null,
        val listExit: Int = 0,
    ) {
        val commands = mutableListOf<String>()

        fun shell(command: String): ShellResult {
            commands += command
            return when {
                command == "getprop ro.product.model" && modelFails -> throw java.io.IOException("timed out")
                command == "getprop ro.product.model" -> ShellResult(0, model, "")
                command == "getprop debug.shminterop.ppg_dump" -> ShellResult(ppgExit, ppg, "")
                command == "getprop ro.serialno" -> ShellResult(0, serial, "")
                command.startsWith("pm path ") && pmFails -> throw java.io.IOException("timed out")
                command.startsWith("pm path ") && pmPathExit != null -> ShellResult(pmPathExit, "", "Error: binder failure")
                command.startsWith("pm path ") -> if (installed) ShellResult(0, "package:$pkgApk\n", "") else ShellResult(1, "", "")
                command.startsWith("pm list packages ") ->
                    ShellResult(listExit, if (installed) "package:com.samsung.android.shealthmonitors\n" else "package:com.samsung.android.shealthmonitors.extra\n", "")
                command.startsWith("dumpsys package ") -> ShellResult(0, dumpsys, "")
                command.startsWith("unzip ") -> ShellResult(unzipExit, unzipOut, "")
                else -> error(command)
            }
        }
    }

    private fun checker(
        watch: Watch,
        cache: SupportCache = MapCache(),
        paired: Boolean = true,
        pkgName: String? = "com.samsung.android.shealthmonitors",
    ) = WatchChecker(
        paired = { paired },
        watchPackage = { pkgName },
        cache = cache,
        session = { block -> block { watch.shell(it) } },
    )

    private fun failing(e: Exception) = WatchChecker(
        paired = { true },
        watchPackage = { pkg },
        cache = MapCache(),
        session = { throw e },
    )

    @Test fun notPairedNeverRunsACommand() = runBlocking {
        val watch = Watch()
        assertEquals(WatchCheck.NotPaired, checker(watch, paired = false).check())
        assertEquals(emptyList<String>(), watch.commands)
    }

    @Test fun mapsEveryConnectionFailure() = runBlocking {
        suspend fun reason(e: Exception) = (failing(e).check() as WatchCheck.Unreachable).reason
        assertEquals(UnreachableReason.NeedsPairing, reason(AdbException.PairingRequired()))
        assertEquals(UnreachableReason.NeedsPairing, reason(AdbException.AuthenticationRejected()))
        assertEquals(UnreachableReason.WrongDevice, reason(AdbException.WrongDevice(WrongDeviceReason.NOT_A_WATCH)))
        assertEquals(UnreachableReason.KeyUnreadable, reason(AdbException.IdentityUnreadable()))
        assertEquals(UnreachableReason.NotFound, reason(AdbException.Discovery("none")))
        assertEquals(UnreachableReason.NotFound, reason(ConnectException()))
        assertEquals(UnreachableReason.NotFound, reason(SocketTimeoutException()))
        assertEquals(UnreachableReason.NotFound, reason(UnknownHostException()))
        assertEquals(UnreachableReason.NotFound, reason(NoRouteToHostException()))
        assertEquals(UnreachableReason.NotFound, reason(IOException("boom")))
        assertEquals(UnreachableReason.Other, reason(IllegalStateException("boom")))
    }

    @Test fun cancellationPropagates() {
        assertThrows(CancellationException::class.java) { runBlocking { failing(CancellationException("stop")).check() } }
    }

    @Test fun reportsAWatchWithoutTheWatchApps() = runBlocking {
        val watch = Watch(installed = false)
        assertEquals(WatchCheck.Connected("SM-R920", appsInstalled = false, greenTestSupported = null, ppgDump = false), checker(watch).check())
        assertFalse(watch.commands.any { it.startsWith("unzip") })
        // No known package at all: same answer without even asking the watch for it.
        val unknown = Watch()
        assertEquals(false, (checker(unknown, pkgName = null).check() as WatchCheck.Connected).appsInstalled)
        assertFalse(unknown.commands.any { it.startsWith("pm path") })
    }

    @Test fun readsTheDriverMarker() = runBlocking {
        assertEquals(WatchCheck.Connected("SM-R920", true, true, false), checker(Watch(unzipOut = withDriver)).check())
        assertEquals(WatchCheck.Connected("SM-R920", true, false, false), checker(Watch(unzipOut = withoutDriver)).check())
        // No dex bytes came out (unzip missing, extraction failed): unknown, never "no driver".
        assertEquals(WatchCheck.Connected("SM-R920", true, null, false), checker(Watch(unzipOut = "", unzipExit = 1)).check())
        assertEquals(null, (checker(Watch(unzipOut = "unzip: not found")).check() as WatchCheck.Connected).greenTestSupported)
        assertEquals(null, (checker(Watch(unzipOut = "      2 debug.shminterop.green_probe\n")).check() as WatchCheck.Connected).greenTestSupported)
    }

    @Test fun readsModelAndPpgDump() = runBlocking {
        val result = checker(Watch(model = "\n", ppg = "1\n")).check() as WatchCheck.Connected
        assertNull(result.model)
        assertEquals(true, result.ppgDump)
        // A read that fails is not reported as off: the switch must not offer to turn on what may already be on.
        assertNull((checker(Watch(ppgExit = 1, ppg = "")).check() as WatchCheck.Connected).ppgDump)
    }

    @Test fun aCachedAnswerSkipsTheSlowLookup() = runBlocking {
        val cache = MapCache()
        val first = Watch(unzipOut = withoutDriver)
        checker(first, cache).check()
        assertEquals(mapOf("RFATC068KTT|$pkg|shminterop|2026-12-01 10:00:00" to false), cache.map)
        val second = Watch(unzipOut = withDriver)
        assertEquals(false, (checker(second, cache).check() as WatchCheck.Connected).greenTestSupported)
        assertFalse(second.commands.any { it.startsWith("unzip") })
        // A new update time is another build: looked up again.
        val updated = Watch(unzipOut = withDriver, dumpsys = "lastUpdateTime=2026-12-02 09:00:00")
        assertEquals(true, (checker(updated, cache).check() as WatchCheck.Connected).greenTestSupported)
        // Another watch with the same build stamp is looked up on its own.
        val other = Watch(unzipOut = withDriver, serial = "OTHER123\n")
        assertEquals(true, (checker(other, cache).check() as WatchCheck.Connected).greenTestSupported)
        // Without a serial nothing is cached.
        val noSerial = MapCache()
        checker(Watch(serial = ""), noSerial).check()
        assertEquals(emptyMap<String, Boolean>(), noSerial.map)
    }

    @Test fun anUnknownAnswerIsNotCached() = runBlocking {
        val cache = MapCache()
        checker(Watch(unzipOut = "", unzipExit = 1), cache).check()
        assertEquals(emptyMap<String, Boolean>(), cache.map)
    }

    @Test fun theLookupCommandNamesTheApkAndProperty() = runBlocking {
        val watch = Watch()
        checker(watch).check()
        assertEquals(
            "unzip -p '${watch.pkgApk}' 'classes*.dex' 2>/dev/null | " +
                "grep -a -o -F -e 'debug.shminterop.green_probe' -e 'Ljava/lang/Object;' | sort | uniq -c",
            watch.commands.single { it.startsWith("unzip") },
        )
    }

    @Test fun aFailingAppDiagnosticNeverHidesThePpgOption() = runBlocking {
        val watch = Watch(ppg = "1\n", pmFails = true)
        val result = checker(watch).check() as WatchCheck.Connected
        // The option is read, before the diagnostics, and stays reachable to turn off.
        assertEquals(true, result.ppgDump)
        assertTrue(watch.commands.indexOf("getprop debug.shminterop.ppg_dump") < watch.commands.indexOfFirst { it.startsWith("pm path") })
        // A diagnostic that failed tells nothing: no rebuild prompt, the test stays allowed.
        assertEquals(true, result.appsInstalled)
        assertNull(result.greenTestSupported)
    }

    @Test fun thePpgOptionComesFirstAndTheModelIsOptional() = runBlocking {
        val watch = Watch(ppg = "1\n", modelFails = true)
        val result = checker(watch).check() as WatchCheck.Connected
        // The display-only model failing must not cost the option its state.
        assertEquals(true, result.ppgDump)
        assertNull(result.model)
        assertEquals("getprop debug.shminterop.ppg_dump", watch.commands.first())
    }

    @Test fun onlyAConfirmedAbsenceAsksForARebuild() = runBlocking {
        // pm path failed for another reason while the package list still names the app: installed, unknown driver.
        val failed = checker(Watch(pmPathExit = 1)).check() as WatchCheck.Connected
        assertEquals(true, failed.appsInstalled)
        assertNull(failed.greenTestSupported)
        // Neither command answered: still no rebuild prompt.
        assertEquals(true, (checker(Watch(installed = false, listExit = 1)).check() as WatchCheck.Connected).appsInstalled)
        // A list that only names a longer package is not the app.
        assertEquals(false, (checker(Watch(installed = false)).check() as WatchCheck.Connected).appsInstalled)
    }

    @Test fun theObserverWrapsExactlyThePpgRead() = runBlocking {
        val watch = Watch(ppg = "1\n")
        var inside: List<String> = emptyList()
        val result = checker(watch).check { read ->
            val before = watch.commands.size
            read().also { inside = watch.commands.drop(before) }
        } as WatchCheck.Connected
        // A caller that serializes its writes with this one read orders them against what the check reports.
        assertEquals(listOf("getprop debug.shminterop.ppg_dump"), inside)
        assertEquals(true, result.ppgDump)
    }
}
