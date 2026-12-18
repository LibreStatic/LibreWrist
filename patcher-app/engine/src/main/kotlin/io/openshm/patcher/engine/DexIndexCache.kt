package io.openshm.patcher.engine

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.lang.ref.SoftReference
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.Deflater
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Store for the per-dex trigram indexes of [DexTree], keyed by the SHA-256 (lowercase hex) of the
 * dex bytes. An index maps a class type (`Lcom/x/Y;`) to its bitset. Implementations must not
 * throw into a build; [DexTree] also guards every call.
 */
interface DexIndexCache {
    fun get(sha256: String): Map<String, LongArray>?
    fun put(sha256: String, index: Map<String, LongArray>)
}

/**
 * An in-memory layer in front of an optional [delegate] (the disk cache). One instance per
 * build lets the self-check reuse the indexes of the dex files that were copied unchanged.
 * Values are soft references: under memory pressure an index is dropped and rebuilt instead of
 * failing the build.
 */
class MemoryDexIndexCache(private val delegate: DexIndexCache? = null) : DexIndexCache {
    private val map = HashMap<String, SoftReference<Map<String, LongArray>>>()

    /** Lookups answered from memory. */
    @get:Synchronized var memoryHits = 0
        private set

    @Synchronized
    override fun get(sha256: String): Map<String, LongArray>? {
        map[sha256]?.get()?.let { memoryHits++; return it }
        val found = delegate?.get(sha256) ?: return null
        map[sha256] = SoftReference(found)
        return found
    }

    @Synchronized
    override fun put(sha256: String, index: Map<String, LongArray>) {
        map[sha256] = SoftReference(index)
        delegate?.put(sha256, index)
    }
}

/**
 * Disk cache: one gzip file per dex (`<sha256>.idx`) in [dir]. Layout of the decompressed stream:
 * int magic, int format version, int index scheme, int class count, then per class
 * UTF class type, int long count, that many big-endian longs.
 *
 * Writes go to a temp file that is renamed into place. A corrupt or mismatched file is a miss and
 * is deleted. The total size is kept under [maxBytes] by deleting the least recently used files
 * (by `lastModified`, touched on every hit). I/O failures are swallowed: the cache is only a
 * speed-up.
 */
class FileDexIndexCache(
    private val dir: File,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val scheme: Int = DexTree.INDEX_SCHEME,
    private val onLog: ((String) -> Unit)? = null,
) : DexIndexCache {

    @Synchronized
    override fun get(sha256: String): Map<String, LongArray>? {
        val f = fileFor(sha256) ?: return null
        if (!f.isFile) return null
        return try {
            val index = read(f)
            f.setLastModified(System.currentTimeMillis())
            index
        } catch (e: Exception) {
            log("dex index cache: dropped an unreadable entry (${e.javaClass.simpleName})")
            f.delete()
            null
        }
    }

    @Synchronized
    override fun put(sha256: String, index: Map<String, LongArray>) {
        val f = fileFor(sha256) ?: return
        var tmp: File? = null
        try {
            if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("cannot create the cache directory")
            val t = File(dir, "${f.name}.tmp-${System.nanoTime()}")
            tmp = t
            write(t, index)
            Files.move(t.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING)
            tmp = null
            prune()
        } catch (e: Exception) {
            log("dex index cache: not stored (${e.javaClass.simpleName})")
        } finally {
            tmp?.delete()
        }
    }

    /** Deletes the least recently used files until the total size is at most [maxBytes]. */
    @Synchronized
    fun prune() {
        val files = dir.listFiles() ?: return
        val now = System.currentTimeMillis()
        val live = ArrayList<File>()
        for (f in files) {
            if (!f.isFile) continue
            if (f.name.endsWith(SUFFIX)) live.add(f)
            else if (now - f.lastModified() > STALE_TMP_MS) f.delete() // leftover of a crashed write
        }
        var total = live.sumOf { it.length() }
        if (total <= maxBytes) return
        for (f in live.sortedBy { it.lastModified() }) {
            if (total <= maxBytes) break
            val n = f.length()
            if (f.delete()) total -= n
        }
    }

    private fun fileFor(sha256: String): File? =
        if (KEY_RE.matches(sha256)) File(dir, sha256 + SUFFIX) else null

    private fun read(f: File): Map<String, LongArray> {
        DataInputStream(BufferedInputStream(GZIPInputStream(FileInputStream(f), 1 shl 16), 1 shl 16)).use { input ->
            if (input.readInt() != MAGIC) throw IOException("bad magic")
            if (input.readInt() != FORMAT) throw IOException("format version")
            if (input.readInt() != scheme) throw IOException("index scheme")
            val count = input.readInt()
            if (count < 0 || count > MAX_CLASSES) throw IOException("bad class count")
            val out = HashMap<String, LongArray>(count * 2)
            for (i in 0 until count) {
                val name = input.readUTF()
                val n = input.readInt()
                if (n < 0 || n > MAX_LONGS) throw IOException("bad bitset size")
                val raw = ByteArray(n * 8)
                input.readFully(raw)
                val arr = LongArray(n)
                ByteBuffer.wrap(raw).asLongBuffer().get(arr)
                out[name] = arr
            }
            // reading to the end also verifies the gzip checksum
            if (input.read() != -1) throw IOException("trailing data")
            return out
        }
    }

    private fun write(f: File, index: Map<String, LongArray>) {
        val gz = object : GZIPOutputStream(FileOutputStream(f), 1 shl 16) {
            init { def.setLevel(Deflater.BEST_SPEED) }
        }
        DataOutputStream(BufferedOutputStream(gz, 1 shl 16)).use { out ->
            out.writeInt(MAGIC)
            out.writeInt(FORMAT)
            out.writeInt(scheme)
            out.writeInt(index.size)
            for ((name, arr) in index) {
                out.writeUTF(name)
                out.writeInt(arr.size)
                val bb = ByteBuffer.allocate(arr.size * 8)
                bb.asLongBuffer().put(arr)
                out.write(bb.array())
            }
        }
    }

    private fun log(line: String) {
        try { onLog?.invoke(line) } catch (_: Exception) { }
    }

    companion object {
        const val DEFAULT_MAX_BYTES = 512L * 1024 * 1024
        private const val SUFFIX = ".idx"
        private const val MAGIC = 0x44584958 // "DXIX"
        private const val FORMAT = 1
        private const val MAX_CLASSES = 10_000_000
        private const val MAX_LONGS = 1 shl 12
        private const val STALE_TMP_MS = 60L * 60 * 1000
        private val KEY_RE = Regex("[0-9a-f]{64}")
    }
}
