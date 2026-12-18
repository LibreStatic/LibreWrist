package io.openshm.patcher.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ParallelTest {
    private inline fun withWorkers(n: Int, body: () -> Unit) {
        val saved = Parallel.workers
        Parallel.workers = n
        try { body() } finally { Parallel.workers = saved }
    }

    @Test fun resultsComeBackInInputOrder() = withWorkers(4) {
        val items = (0 until 5000).toList()
        assertEquals(items.map { it * 3 }, Parallel.map(items) { it * 3 })
    }

    @Test fun aSmallListRunsInline() = withWorkers(4) {
        val threads = Parallel.map(listOf(1, 2, 3)) { Thread.currentThread() }
        assertTrue(threads.all { it === Thread.currentThread() })
    }

    @Test fun theFirstFailureInListOrderIsTheOneThrown() = withWorkers(4) {
        val items = (0 until 2000).toList()
        try {
            Parallel.map(items) { if (it == 700 || it == 1500) throw PatchFailure("bad $it") else it }
            fail()
        } catch (e: PatchFailure) {
            assertEquals("bad 700", e.message)
        }
    }

    @Test fun oneWorkerIsTheSequentialLoop() = withWorkers(1) {
        val order = ArrayList<Int>()
        Parallel.map((0 until 500).toList()) { order.add(it) }
        assertEquals((0 until 500).toList(), order)
    }
}
