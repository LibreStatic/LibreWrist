package io.openshm.patcher.adb

import java.io.File
import java.lang.reflect.Modifier
import java.security.MessageDigest
import java.security.interfaces.RSAPublicKey
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

private class CountingResetter(override var available: Boolean = true) : TlsContextResetter {
    val resets = AtomicInteger()

    override fun reset() {
        resets.incrementAndGet()
    }
}

class LibAdbTlsGateTest {
    @Test
    fun `the same key never drops the cached context`() {
        val r = CountingResetter()
        val gate = LibAdbTlsGate(r)
        repeat(3) { gate.with("watch") { } }
        assertEquals(0, r.resets.get())
    }

    @Test
    fun `switching keys drops the cached context once per switch`() {
        val r = CountingResetter()
        val gate = LibAdbTlsGate(r)
        gate.with("watch") { }
        gate.with("phone") { }
        gate.with("phone") { }
        gate.with("watch") { }
        assertEquals(2, r.resets.get())
        assertEquals(2, gate.resetCount)
    }

    @Test
    fun `a failed setup leaves the context unknown, so it is dropped before the next one`() {
        val r = CountingResetter()
        val gate = LibAdbTlsGate(r)
        try {
            gate.with("watch") { throw AdbException.Timeout("connect") }
            fail()
        } catch (e: AdbException.Timeout) {
        }
        gate.with("watch") { }
        assertEquals(1, r.resets.get())
        gate.with("watch") { }
        assertEquals(1, r.resets.get())
    }

    @Test
    fun `setups with the same key run concurrently`() {
        val gate = LibAdbTlsGate(CountingResetter())
        val inside = CountDownLatch(2)
        val threads = (1..2).map {
            Thread {
                gate.with("watch") {
                    inside.countDown()
                    // Both must be inside at the same time, or this waits out its timeout.
                    assertTrue(inside.await(5, TimeUnit.SECONDS))
                }
            }.also { it.start() }
        }
        threads.forEach { it.join(10_000) }
        assertEquals(0, inside.count)
    }

    @Test
    fun `a setup with another key waits until the running one is done`() {
        val r = CountingResetter()
        val gate = LibAdbTlsGate(r)
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val order = java.util.Collections.synchronizedList(mutableListOf<String>())
        val first = Thread {
            gate.with("watch") {
                entered.countDown()
                finish.await(5, TimeUnit.SECONDS)
                order += "watch done"
            }
        }.also { it.start() }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val second = Thread { gate.with("phone") { order += "phone" } }.also { it.start() }
        Thread.sleep(150)
        assertTrue("the phone setup must not run under the watch's context", order.isEmpty())
        finish.countDown()
        first.join(5_000)
        second.join(5_000)
        assertEquals(listOf("watch done", "phone"), order)
        assertEquals(1, r.resets.get())
    }

    @Test
    fun `waiting for another key gives up after the limit`() {
        val gate = LibAdbTlsGate(CountingResetter(), waitMillis = 100)
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val first = Thread {
            gate.with("watch") {
                entered.countDown()
                finish.await(5, TimeUnit.SECONDS)
            }
        }.also { it.start() }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        try {
            gate.with("phone") { }
            fail()
        } catch (e: AdbException.Timeout) {
        } finally {
            finish.countDown()
            first.join(5_000)
        }
    }

    @Test
    fun `without the reset a second key is refused and the first keeps working`() {
        val r = CountingResetter(available = false)
        val gate = LibAdbTlsGate(r)
        assertFalse(gate.isolationAvailable)
        gate.with("watch") { }
        try {
            gate.with("phone") { }
            fail()
        } catch (e: AdbException.RestartRequired) {
        }
        gate.with("watch") { }
        // A failure does not lock out the key in use either.
        runCatching { gate.with("watch") { throw AdbException.Timeout("x") } }
        gate.with("watch") { }
        assertEquals(0, r.resets.get())
    }
}

/**
 * Pins the libadb internals [LibAdbSslContextResetter] and [AdbPublicKeyEncoding] rely on. When the
 * library is updated this fails first; re-check the reflection target and the encoding, then update
 * the pinned version here.
 */
class LibAdbReflectionContractTest {
    private val pinnedVersion = "3.1.1"

    @Test
    fun `the libadb version is the one this contract was checked against`() {
        val toml = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "gradle/libs.versions.toml") }
            .first { it.isFile }
        val version = toml.readLines().map { it.trim() }.first { it.startsWith("libadb =") }
            .substringAfter('"').substringBefore('"')
        assertEquals("libadb was updated: re-check LibAdbTlsGate and AdbPublicKeyEncoding", pinnedVersion, version)
    }

    @Test
    fun `SslUtils keeps one static, non-final SSLContext field that the resetter can clear`() {
        val cls = Class.forName("io.github.muntashirakon.adb.SslUtils")
        val f = cls.getDeclaredField("sslContext")
        assertTrue(Modifier.isStatic(f.modifiers))
        assertFalse(Modifier.isFinal(f.modifiers))
        assertEquals(SSLContext::class.java, f.type)
        assertTrue(LibAdbSslContextResetter.available)
        LibAdbSslContextResetter.reset()
        f.isAccessible = true
        assertEquals(null, f.get(null))
    }

    @Test
    fun `our ADB public key encoding matches libadb's, so the shown MD5 is what Android shows`() {
        val dir = File(System.getProperty("java.io.tmpdir"), "adb-contract-" + System.nanoTime())
        try {
            val store = AdbKeyStore(dir)
            val pub = store.certificate().publicKey as RSAPublicKey
            val m = Class.forName("io.github.muntashirakon.adb.AndroidPubkey").getDeclaredMethod("encode", RSAPublicKey::class.java)
            m.isAccessible = true
            val theirs = m.invoke(null, pub) as ByteArray
            assertArrayEquals(theirs, AdbPublicKeyEncoding.encode(pub))
            val md5 = MessageDigest.getInstance("MD5").digest(theirs).joinToString(":") { "%02X".format(it) }
            assertEquals(md5, store.androidFingerprint())
        } finally {
            dir.deleteRecursively()
        }
    }
}
