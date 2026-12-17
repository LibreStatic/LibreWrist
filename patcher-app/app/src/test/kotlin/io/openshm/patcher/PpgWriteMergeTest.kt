package io.openshm.patcher

import io.openshm.patcher.device.UnreachableReason
import io.openshm.patcher.device.WatchCheck
import io.openshm.patcher.ui.screens.settings.mergePpgWrite
import org.junit.Assert.assertEquals
import org.junit.Test

class PpgWriteMergeTest {
    private val readBeforeWrite = WatchCheck.Connected("SM-R920", appsInstalled = true, greenTestSupported = true, ppgDump = false)

    @Test fun aWriteThatFinishedDuringTheCheckWins() {
        // Check again during a write: the check read "off" before the write turned the option on.
        assertEquals(true, (mergePpgWrite(readBeforeWrite, writtenSinceStart = true, lastWrite = true) as WatchCheck.Connected).ppgDump)
        // An unverified write leaves the state unknown, never the stale read.
        assertEquals(null, (mergePpgWrite(readBeforeWrite, writtenSinceStart = true, lastWrite = null) as WatchCheck.Connected).ppgDump)
    }

    @Test fun withoutAWriteTheCheckStands() {
        assertEquals(readBeforeWrite, mergePpgWrite(readBeforeWrite, writtenSinceStart = false, lastWrite = true))
        val unreachable = WatchCheck.Unreachable(UnreachableReason.NotFound)
        assertEquals(unreachable, mergePpgWrite(unreachable, writtenSinceStart = true, lastWrite = true))
    }
}
