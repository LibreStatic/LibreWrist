package io.openshm.patcher.engine

import java.io.ByteArrayInputStream
import java.io.InputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class StreamsTest {
    private val data = ByteArray(20_000) { it.toByte() }

    @Test fun readsExactlyNWhenTheStreamIsLonger() {
        assertArrayEquals(data.copyOf(10), ByteArrayInputStream(data).readUpTo(10))
        assertArrayEquals(data.copyOf(12_000), ByteArrayInputStream(data).readUpTo(12_000))
    }

    @Test fun stopsAtTheEndOfAShorterStream() {
        assertArrayEquals(data, ByteArrayInputStream(data).readUpTo(50_000))
        assertEquals(0, ByteArrayInputStream(ByteArray(0)).readUpTo(10).size)
    }

    @Test fun zeroReadsNothingAndLeavesTheStreamUntouched() {
        val stream = ByteArrayInputStream(data)
        assertEquals(0, stream.readUpTo(0).size)
        assertEquals(data.size, stream.available())
    }

    @Test fun collectsShortReads() {
        // A stream that hands out at most 3 bytes per read, like an inflater or a socket can.
        val trickle = object : InputStream() {
            val inner = ByteArrayInputStream(data)
            override fun read(): Int = inner.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = inner.read(b, off, minOf(len, 3))
        }
        assertArrayEquals(data.copyOf(10_001), trickle.readUpTo(10_001))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsANegativeLength() {
        ByteArrayInputStream(data).readUpTo(-1)
    }
}
