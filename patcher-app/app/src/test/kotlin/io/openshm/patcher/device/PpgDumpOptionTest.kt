package io.openshm.patcher.device

import io.openshm.patcher.adb.ShellResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class PpgDumpOptionTest {
    /** A watch that keeps one property; [connected] false means no connection. */
    private class FakeWatch(
        var prop: String = "",
        var connected: Boolean = true,
        var failSet: Boolean = false,
        var reachable: Boolean = true,
        paired: Boolean = true,
    ) {
        val commands = mutableListOf<String>()
        val option = PpgDumpOption({ paired }) { command, connect ->
            commands += command
            when {
                !connected && (!connect || !reachable) -> null
                command == "getprop debug.shminterop.ppg_dump" -> ShellResult(0, prop + "\n", "")
                command.startsWith("setprop debug.shminterop.ppg_dump ") ->
                    if (failSet) ShellResult(1, "", "denied") else { prop = command.substringAfterLast(' '); ShellResult(0, "", "") }
                else -> error(command)
            }
        }
    }

    @Test fun onOnlyWhenThePropertyIsOne() = runBlocking {
        val watch = FakeWatch()
        assertEquals(PpgDumpStatus.Off, watch.option.read())
        watch.prop = "0"
        assertEquals(PpgDumpStatus.Off, watch.option.read())
        watch.prop = "true"
        assertEquals(PpgDumpStatus.Off, watch.option.read())
        watch.prop = "1"
        assertEquals(PpgDumpStatus.On, watch.option.read())
    }

    @Test fun turningOnAndOffSetsThePropertyAndReadsItBack() = runBlocking {
        val watch = FakeWatch()
        watch.connected = false // the link closed meanwhile: a change connects again
        assertEquals(PpgDumpStatus.On, watch.option.set(true))
        assertEquals("1", watch.prop)
        assertEquals(PpgDumpStatus.Off, watch.option.set(false))
        assertEquals("0", watch.prop)
        assertEquals(
            listOf(
                "setprop debug.shminterop.ppg_dump 1", "getprop debug.shminterop.ppg_dump",
                "setprop debug.shminterop.ppg_dump 0", "getprop debug.shminterop.ppg_dump",
            ),
            watch.commands,
        )
    }

    @Test fun passiveReadWithoutConnectionIsUnknownAndConnectingReadSeesTheValue() = runBlocking {
        val watch = FakeWatch(prop = "1", connected = false)
        assertEquals(PpgDumpStatus.Unknown, watch.option.read())
        assertEquals(PpgDumpStatus.On, watch.option.read(connect = true))
        watch.prop = "0"
        assertEquals(PpgDumpStatus.Off, watch.option.read(connect = true))
    }

    @Test fun neverPairedWatchHasNoActions() = runBlocking {
        val watch = FakeWatch(paired = false)
        assertEquals(PpgDumpStatus.NotPaired, watch.option.read())
        assertEquals(PpgDumpStatus.NotPaired, watch.option.read(connect = true))
        assertEquals(PpgDumpStatus.NotPaired, watch.option.set(true))
        assertEquals(emptyList<String>(), watch.commands)
    }

    @Test fun unavailableWhenConnectingOrTheCommandFails() = runBlocking {
        val offline = FakeWatch(connected = false, reachable = false)
        assertEquals(PpgDumpStatus.Unavailable, offline.option.read(connect = true))
        assertEquals(PpgDumpStatus.Unavailable, offline.option.set(true))
        val denied = FakeWatch(failSet = true)
        assertEquals(PpgDumpStatus.Unavailable, denied.option.set(true))
        assertEquals("", denied.prop)
        val throwing = PpgDumpOption({ true }) { _, _ -> throw java.io.IOException("closed") }
        assertEquals(PpgDumpStatus.Unavailable, throwing.read(connect = true))
        assertEquals(PpgDumpStatus.Unknown, throwing.read())
    }

    @Test fun usesThePropertyOfTheInstalledPrefix() = runBlocking {
        val commands = mutableListOf<String>()
        val option = PpgDumpOption({ true }, { "io.openshm.u3fa91c" }) { command, _ ->
            commands += command
            ShellResult(0, if (command.startsWith("getprop")) "1\n" else "", "")
        }
        assertEquals(PpgDumpStatus.On, option.set(true))
        assertEquals(
            listOf("setprop debug.io.openshm.u3fa91c.ppg_dump 1", "getprop debug.io.openshm.u3fa91c.ppg_dump"),
            commands,
        )
    }
}
