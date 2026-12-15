package io.openshm.patcher.adb

import java.io.ByteArrayInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AdbActivityAndStallTest {
    /** A shell channel that answers "ok" once [gate] opens (or right away without one). */
    private fun transport(gate: CountDownLatch? = null) = FakeTransport { dest ->
        gate?.await(5, TimeUnit.SECONDS)
        FakeChannel(v2Frames("ok"))
    }

    @Test
    fun `background commands never count as activity, real ones do`() = runBlocking {
        var now = 1_000L
        val activity = AdbActivity { now }
        val client = AdbClient(transport(), activity = activity)
        assertEquals(1_000L, activity.lastRealActivityAt)
        now = 5_000
        client.shell("echo", kind = OpKind.Background)
        assertEquals(1_000L, activity.lastRealActivityAt)
        now = 9_000
        client.shell("getprop")
        assertEquals(9_000L, activity.lastRealActivityAt)
        now = 12_000
        client.shell("pm install", kind = OpKind.Critical)
        assertEquals(12_000L, activity.lastRealActivityAt)
    }

    @Test
    fun `in-flight counts and the listener follow each command`() = runBlocking {
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        val activity = AdbActivity()
        activity.listener = object : AdbActivityListener {
            override fun onOpStarted(kind: OpKind) {
                events += "start $kind"
            }

            override fun onOpEnded(kind: OpKind) {
                events += "end $kind"
            }
        }
        val gate = CountDownLatch(1)
        val client = AdbClient(transport(gate), activity = activity)
        val running = async(Dispatchers.Default) { client.shell("install", kind = OpKind.Critical) }
        while (!activity.criticalInFlight) delay(5)
        assertTrue(activity.realInFlight)
        assertEquals(1, activity.inFlight(OpKind.Critical))
        gate.countDown()
        running.await()
        assertFalse(activity.criticalInFlight)
        assertFalse(activity.realInFlight)
        assertEquals(listOf("start Critical", "end Critical"), events)
    }

    @Test
    fun `a failed command still ends its in-flight count`() = runBlocking {
        val activity = AdbActivity()
        val client = AdbClient(FakeTransport { throw AdbException.Protocol("boom") }, activity = activity)
        try {
            client.shell("x", kind = OpKind.Critical)
            fail()
        } catch (e: AdbException) {
        }
        assertFalse(activity.criticalInFlight)
    }

    private fun apk(size: Int) = ByteArray(size) { (it % 251).toByte() }.let { bytes ->
        ApkSource("base.apk", bytes.size.toLong()) { ByteArrayInputStream(bytes) }
    }

    /** An install-write stream whose writes take [writeDelayMillis] each, or never finish ([hang]). */
    private class SlowWriteChannel(private val writeDelayMillis: Long, private val hang: Boolean) : AdbChannel {
        private val closed = CountDownLatch(1)
        private val result = FakeChannel(v2Frames("Success: streamed\n"))
        var writes = 0

        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            if (hang) {
                closed.await(10, TimeUnit.SECONDS)
                throw java.io.IOException("closed")
            }
            Thread.sleep(writeDelayMillis)
            writes++
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = result.read(buffer, offset, length)

        override fun close() {
            closed.countDown()
        }
    }

    private fun device(write: SlowWriteChannel) = FakeTransport { dest ->
        val cmd = dest.removePrefix("shell,v2,raw:")
        when {
            cmd.startsWith("cmd package install-create") -> FakeChannel(v2Frames("Success: created install session [5]\n"))
            cmd.startsWith("cmd package install-write") -> write
            cmd.startsWith("cmd package install-commit") -> FakeChannel(v2Frames("Success\n"))
            else -> FakeChannel(v2Frames(""))
        }
    }

    @Test
    fun `a slow transfer that keeps moving is not cut by the stall timeout`() = runBlocking {
        val channel = SlowWriteChannel(writeDelayMillis = 60, hang = false)
        val result = AdbInstaller(AdbClient(device(channel))).install(
            listOf(apk(6 * 64 * 1024)),
            stallTimeoutMillis = 200,
        )
        assertEquals(InstallResult.Success(5), result)
        assertEquals(6, channel.writes) // 6 x 60 ms: longer than the stall limit in total
    }

    @Test
    fun `a transfer with no progress is aborted by the stall timeout, not the overall cap`() = runBlocking {
        val channel = SlowWriteChannel(writeDelayMillis = 0, hang = true)
        val transport = device(channel)
        val started = System.currentTimeMillis()
        try {
            AdbInstaller(AdbClient(transport)).install(listOf(apk(1024)), stallTimeoutMillis = 200)
            fail("expected a stall timeout")
        } catch (e: AdbException.Timeout) {
            assertTrue(e.message!!.contains("no progress"))
        }
        assertTrue(System.currentTimeMillis() - started < 5_000)
        // The session was abandoned.
        assertTrue(transport.opened.any { it.contains("install-abandon 5") })
    }
}
