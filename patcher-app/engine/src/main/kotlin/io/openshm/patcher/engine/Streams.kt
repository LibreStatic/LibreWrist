package io.openshm.patcher.engine

import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Reads up to [n] bytes, fewer only when the stream ends first. Same contract as
 * `InputStream.readNBytes(int)`, which is written out here because Android only has it from API 33
 * and the app runs from API 31 (issue #41).
 */
fun InputStream.readUpTo(n: Int): ByteArray {
    require(n >= 0) { "negative length $n" }
    val out = ByteArrayOutputStream(minOf(n, 8192))
    val buffer = ByteArray(8192)
    var remaining = n
    while (remaining > 0) {
        val read = read(buffer, 0, minOf(buffer.size, remaining))
        if (read < 0) break
        out.write(buffer, 0, read)
        remaining -= read
    }
    return out.toByteArray()
}
