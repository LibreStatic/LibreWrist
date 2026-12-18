package io.openshm.patcher.engine

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.GZIPOutputStream
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FileDexIndexCacheTest {
    private val dir: File = Files.createTempDirectory("dex-index-test").toFile()

    @After fun cleanUp() { dir.deleteRecursively() }

    private fun key(n: Int) = "%064x".format(n)

    private fun sample(seed: Long, size: Int = 3): Map<String, LongArray> =
        (0 until size).associate { "Lcom/x/C$it;" to LongArray(4 + it) { j -> seed * 31 + it * 7 + j } }

    private fun assertSame(want: Map<String, LongArray>, got: Map<String, LongArray>?) {
        assertNotNull(got)
        assertEquals(want.keys, got!!.keys)
        for ((k, v) in want) assertArrayEquals(v, got.getValue(k))
    }

    @Test fun roundTrip() {
        val c = FileDexIndexCache(dir)
        assertNull(c.get(key(1)))
        c.put(key(1), sample(1))
        assertSame(sample(1), FileDexIndexCache(dir).get(key(1)))
        assertEquals(listOf("${key(1)}.idx"), dir.list()!!.toList())
    }

    @Test fun anEmptyIndexRoundTrips() {
        val c = FileDexIndexCache(dir)
        c.put(key(2), emptyMap())
        assertEquals(emptyMap<String, LongArray>(), c.get(key(2)))
    }

    @Test fun corruptFilesAreMissesAndAreDeleted() {
        val c = FileDexIndexCache(dir)
        c.put(key(1), sample(1))
        val f = File(dir, "${key(1)}.idx")
        val bytes = f.readBytes()
        // truncated
        f.writeBytes(bytes.copyOf(bytes.size / 2))
        assertNull(c.get(key(1)))
        assertFalse(f.exists())
        // not gzip at all
        f.writeBytes("garbage".toByteArray())
        assertNull(c.get(key(1)))
        assertFalse(f.exists())
        // valid gzip, wrong magic
        GZIPOutputStream(FileOutputStream(f)).use { it.write(ByteArray(64)) }
        assertNull(c.get(key(1)))
        assertFalse(f.exists())
    }

    @Test fun aDifferentSchemeIsAMissAndIsDeleted() {
        FileDexIndexCache(dir, scheme = 1).put(key(1), sample(1))
        val f = File(dir, "${key(1)}.idx")
        assertTrue(f.exists())
        assertNull(FileDexIndexCache(dir, scheme = 2).get(key(1)))
        assertFalse(f.exists())
    }

    @Test fun keysThatAreNotAHashAreIgnored() {
        val c = FileDexIndexCache(dir)
        c.put("../evil", sample(1))
        assertNull(c.get("../evil"))
        assertTrue(dir.list().isNullOrEmpty())
    }

    @Test fun pruneDropsTheLeastRecentlyUsedFirst() {
        val probe = FileDexIndexCache(dir)
        probe.put(key(0), sample(0))
        val size = File(dir, "${key(0)}.idx").length()
        dir.listFiles()!!.forEach { it.delete() }

        val c = FileDexIndexCache(dir, maxBytes = size * 3 + size / 2)
        val base = System.currentTimeMillis() - 100_000
        for (i in 1..3) {
            c.put(key(i), sample(i.toLong()))
            File(dir, "${key(i)}.idx").setLastModified(base + i * 1000L)
        }
        assertEquals(3, dir.list()!!.size)
        // a hit on 1 makes 2 the least recently used
        assertNotNull(c.get(key(1)))
        c.put(key(4), sample(4))
        val left = dir.list()!!.map { it.removeSuffix(".idx") }.toSet()
        assertFalse(key(2) in left)
        assertEquals(setOf(key(1), key(3), key(4)), left)
    }

    @Test fun noTempFilesAreLeftBehind() {
        val c = FileDexIndexCache(dir)
        c.put(key(1), sample(1))
        c.put(key(1), sample(2))
        assertTrue(dir.list()!!.all { it.endsWith(".idx") })
        assertSame(sample(2), c.get(key(1)))
    }

    @Test fun anUnwritableDirectoryNeverThrows() {
        val blocker = File(dir, "file").also { it.writeText("x") }
        val logs = ArrayList<String>()
        val c = FileDexIndexCache(File(blocker, "sub"), onLog = { logs.add(it) })
        c.put(key(1), sample(1))
        assertNull(c.get(key(1)))
        assertTrue(logs.isNotEmpty())
    }
}
