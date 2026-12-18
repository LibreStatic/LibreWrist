package io.openshm.patcher.engine

import java.util.concurrent.atomic.AtomicInteger

/**
 * Small fork-join helper for the per-class work of the engine (disassembly, trigram indexing, method
 * selection). Workers take items in order, in chunks, and results are returned in input order, so a
 * parallel run gives exactly the sequential result. Only the work that is safe to run on several
 * threads goes through here: it must not touch shared mutable state.
 */
internal object Parallel {
    /**
     * Worker threads. A phone has the heap for little more than a few classes in flight per worker, so
     * the count stays low even on many-core hosts. Tests and tools can set 1 to run everything inline.
     */
    @Volatile var workers: Int = minOf(4, maxOf(1, Runtime.getRuntime().availableProcessors()))

    private const val CHUNK = 64

    /**
     * [fn] applied to every item; the results are in the order of [items]. If some items fail, the
     * exception of the first failing item (in list order) is thrown, as a sequential loop would.
     */
    fun <T, R> map(items: List<T>, fn: (T) -> R): List<R> {
        val n = items.size
        val w = minOf(workers, (n + CHUNK - 1) / CHUNK)
        if (w <= 1) return items.map(fn)
        val out = arrayOfNulls<Any?>(n)
        val errors = arrayOfNulls<Throwable>(n)
        val next = AtomicInteger(0)
        val failedAt = AtomicInteger(Int.MAX_VALUE)
        val work = Runnable {
            while (true) {
                val from = next.getAndAdd(CHUNK)
                if (from >= n || from >= failedAt.get()) break
                for (i in from until minOf(n, from + CHUNK)) {
                    try {
                        out[i] = fn(items[i])
                    } catch (t: Throwable) {
                        errors[i] = t
                        failedAt.getAndUpdate { if (i < it) i else it }
                        break
                    }
                }
            }
        }
        val threads = (1 until w).map { Thread(work, "openshm-worker-$it").apply { isDaemon = true; start() } }
        work.run()
        for (t in threads) {
            while (true) {
                try { t.join(); break } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            }
        }
        for (e in errors) if (e != null) throw e
        @Suppress("UNCHECKED_CAST")
        return out.asList() as List<R>
    }
}
