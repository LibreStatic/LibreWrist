package io.openshm.patcher.engine

import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DexTreeTest {
    private val api = 31
    private val cls2 = """.class public Lw2/k;
.super Ljava/lang/Object;

.method public static e(I)V
    .locals 1

    const-string v0, "needle-string-123"

    return-void
.end method
"""
    private fun tree(onTiming: ((String) -> Unit)? = null, cache: DexIndexCache? = null): DexTree {
        val d1 = DexTree.buildDex(mapOf("com/example/util/A.smali" to A_SMALI.replace(".abstract", ".abstract").replace(
            ".method public abstract nolocals()Z\n.end method\n", "")), api)
        val d2 = DexTree.buildDex(mapOf("w2/k.smali" to cls2), api)
        return DexTree(listOf("classes.dex" to d1, "classes2.dex" to d2), api, cache, onTiming)
    }

    private val needleFilters = listOf(
        ClassFilter(requireAll = listOf("needle-string-123")),
        ClassFilter(requireAll = listOf("\"MARK\"")),
        ClassFilter(requireAny = listOf("\"MARK\"", "needle-string-123")),
        ClassFilter(requireAll = listOf("absent-needle-zzz")),
    )

    private class CountingCache : DexIndexCache {
        val map = HashMap<String, Map<String, LongArray>>()
        var gets = 0
        var puts = 0
        override fun get(sha256: String): Map<String, LongArray>? { gets++; return map[sha256] }
        override fun put(sha256: String, index: Map<String, LongArray>) { puts++; map[sha256] = index }
    }

    private fun cacheStats(lines: List<String>): Pair<Int, Int> {
        val m = Regex("""\(dex cache: (\d+) hit, (\d+) built\)""").find(lines.single { it.startsWith("index:") })!!
        return m.groupValues[1].toInt() to m.groupValues[2].toInt()
    }

    @Test fun candidatesAreTheSameWithAndWithoutTheCacheAndASecondTreeHitsIt() {
        val plain = tree()
        val cache = CountingCache()
        val firstLines = ArrayList<String>()
        val first = tree({ firstLines.add(it) }, cache)
        val secondLines = ArrayList<String>()
        val second = tree({ secondLines.add(it) }, cache)
        for (f in needleFilters) {
            val want = plain.candidates(f)
            assertEquals(want, first.candidates(f))
            assertEquals(want, second.candidates(f))
        }
        assertEquals(0 to 2, cacheStats(firstLines))
        assertEquals(2, cache.puts)
        // the second tree read both indexes from the cache and disassembled nothing
        assertEquals(2 to 0, cacheStats(secondLines))
        assertEquals(2, cache.puts)
        assertTrue(secondLines.single { it.startsWith("index:") }.contains(" 0 smali chars"))
    }

    @Test fun aCacheEntryThatDoesNotCoverTheDexIsNotTrusted() {
        val cache = CountingCache()
        tree(cache = cache).candidates(needleFilters[0])
        for (k in cache.map.keys.toList()) cache.map[k] = emptyMap()
        val lines = ArrayList<String>()
        val t = tree({ lines.add(it) }, cache)
        assertEquals(listOf("smali_classes2/w2/k.smali"), t.candidates(needleFilters[0]))
        assertEquals(0 to 2, cacheStats(lines))
    }

    @Test fun aFailingCacheNeverFailsTheLookup() {
        val broken = object : DexIndexCache {
            override fun get(sha256: String): Map<String, LongArray>? = throw IllegalStateException("boom")
            override fun put(sha256: String, index: Map<String, LongArray>) = throw IllegalStateException("boom")
        }
        val lines = ArrayList<String>()
        val t = tree({ lines.add(it) }, broken)
        assertEquals(listOf("smali_classes2/w2/k.smali"), t.candidates(needleFilters[0]))
        assertTrue(lines.any { it.startsWith("dex cache: get failed") })
    }

    @Test fun memoryLayerServesTheSecondTreeAndWrapsTheDiskCache() {
        val disk = CountingCache()
        val memory = MemoryDexIndexCache(disk)
        tree(cache = memory).candidates(needleFilters[0])
        val lines = ArrayList<String>()
        tree({ lines.add(it) }, memory).candidates(needleFilters[0])
        assertEquals(2 to 0, cacheStats(lines))
        assertEquals(2, memory.memoryHits)
        assertEquals(2, disk.puts)
    }

    @Test fun timingHookFiresOnceAfterTheIndexBuild() {
        val lines = ArrayList<String>()
        val t = tree({ lines.add(it) })
        assertTrue(lines.isEmpty()) // the index is lazy
        t.candidates(ClassFilter(requireAll = listOf("needle-string-123")))
        t.candidates(ClassFilter(requireAll = listOf("\"MARK\"")))
        assertEquals(1, lines.size)
        val m = Regex("""index: (\d+) classes, (\d+) smali chars, \d+ ms \(dex cache: \d+ hit, \d+ built\)""").matchEntire(lines[0])
        assertNotNull(lines[0], m)
        assertTrue(m!!.groupValues[1].toInt() > 0)
    }

    @Test fun layoutLikeApktool() {
        val t = tree()
        assertEquals(listOf("smali/com/example/util/A.smali", "smali_classes2/w2/k.smali"), t.candidates())
        assertEquals("smali_classes2/w2/k.smali", t.classPath("w2/k"))
        assertNull(t.classPath("w2/none"))
        assertTrue(t.read("smali_classes2/w2/k.smali").startsWith(".class public Lw2/k;\n.super Ljava/lang/Object;\n"))
    }

    @Test fun needleFilterNeverMissesAndPrunes() {
        val t = tree()
        assertEquals(listOf("smali_classes2/w2/k.smali"), t.candidates(ClassFilter(requireAll = listOf("needle-string-123"))))
        assertEquals(listOf("smali/com/example/util/A.smali"), t.candidates(ClassFilter(requireAll = listOf("\"MARK\""))))
        assertEquals(2, t.candidates(ClassFilter(requireAny = listOf("\"MARK\"", "needle-string-123"))).size)
        assertEquals(2, t.candidates(ClassFilter(requireAll = listOf("ab"))).size) // too short to index
    }

    @Test fun opsPatchAndRebuildOnlyTheTouchedDex() {
        val t = tree()
        val ctx = PatchContext(t)
        op("replaceInClass", """{"className": "w2/k", "old": "needle-string-123", "new": "patched"}""").apply(ctx)
        val result = t.rebuild()
        assertEquals(listOf("classes2.dex"), result.changed.map { it.entryName })
        assertNull(result.injected)
        val dex = DexBackedDexFile(Opcodes.forApi(api), result.changed[0].bytes)
        assertEquals(listOf("Lw2/k;"), dex.classes.map { it.type })
        val back = DexTree(listOf("classes.dex" to DexTree.buildDex(mapOf("w2/k.smali" to cls2), api)), api)
        assertTrue("needle-string-123" in back.read("smali/w2/k.smali"))
        val patched = DexTree(listOf("classes.dex" to result.changed[0].bytes), api)
        assertTrue("\"patched\"" in patched.read("smali/w2/k.smali"))
        assertFalse("needle-string-123" in patched.read("smali/w2/k.smali"))
    }

    @Test fun removeDirAndInjection() {
        val t = tree()
        val ctx = PatchContext(t)
        op("removeSmaliDir", """{"rel": "w2"}""").apply(ctx)
        assertNull(t.classPath("w2/k"))
        val inject = InjectionSource { mapOf("com/example/inj/I.smali" to ".class public Lcom/example/inj/I;\n.super Ljava/lang/Object;\n") }
        val r = t.rebuild(listOf(inject))
        assertEquals(listOf("classes2.dex"), r.changed.map { it.entryName })
        assertEquals("classes3.dex", r.injected!!.entryName)
        assertNotNull(DexBackedDexFile(Opcodes.forApi(api), r.injected!!.bytes).classes.firstOrNull { it.type == "Lcom/example/inj/I;" })
    }

    @Test fun injectionOfAnExistingClassFails() {
        val t = tree()
        val inject = InjectionSource { mapOf("w2/k.smali" to ".class public Lw2/k;\n.super Ljava/lang/Object;\n") }
        try {
            t.rebuild(listOf(inject))
            org.junit.Assert.fail()
        } catch (e: PatchFailure) {
            assertTrue("already present" in e.message!!)
        }
    }

    private fun smali(cls: String, mark: String) = """.class public L$cls;
.super Ljava/lang/Object;

.method public static m(I)V
    .locals 1

    const-string v0, "$mark"

    return-void
.end method
"""

    private val keptFilters = listOf("alpha-mark", "beta-mark", "gamma-mark", "delta-mark", "patched-mark").map { ClassFilter(requireAll = listOf(it)) }

    private fun input() = DexTree(listOf("classes.dex" to DexTree.buildDex(mapOf(
        "a/First.smali" to smali("a/First", "alpha-mark"),
        "a/Second.smali" to smali("a/Second", "beta-mark"),
        "a/Third.smali" to smali("a/Third", "gamma-mark"),
    ), api)), api)

    @Test fun aTreeOverTheRebuiltDexKeepsTheIndexOfTheClassesNobodyTouched() {
        val before = input()
        before.candidates(keptFilters[0]) // builds the index
        before.write("smali/a/Third.smali", before.read("smali/a/Third.smali").replace("gamma-mark", "patched-mark"))
        val rebuilt = before.rebuild().changed.single().bytes
        val lines = ArrayList<String>()
        val after = DexTree(listOf("classes.dex" to rebuilt), api, onTiming = { lines.add(it) }, carry = before.indexCarry())
        val fresh = DexTree(listOf("classes.dex" to rebuilt), api)
        for (f in keptFilters) assertEquals(fresh.candidates(f), after.candidates(f))
        assertEquals(listOf("smali/a/Third.smali"), after.candidates(keptFilters[4]))
        assertTrue(lines.single(), "2 classes kept from the input tree" in lines.single())
    }

    @Test fun keptIndexEntriesThatDoNotMatchTheirClassAreDroppedNotTrusted() {
        val before = input()
        before.candidates(keptFilters[0])
        // the second tree's dex has another text for a class the first tree never touched
        val other = DexTree.buildDex(mapOf(
            "a/First.smali" to smali("a/First", "delta-mark"),
            "a/Second.smali" to smali("a/Second", "beta-mark"),
            "a/Third.smali" to smali("a/Third", "gamma-mark"),
        ), api)
        val lines = ArrayList<String>()
        val after = DexTree(listOf("classes.dex" to other), api, onTiming = { lines.add(it) }, carry = before.indexCarry())
        val fresh = DexTree(listOf("classes.dex" to other), api)
        for (f in keptFilters) assertEquals(fresh.candidates(f), after.candidates(f))
        assertEquals(listOf("smali/a/First.smali"), after.candidates(keptFilters[3]))
        assertTrue(lines.toString(), lines.any { "do not match" in it })
        assertTrue(lines.toString(), lines.last().startsWith("index: 3 classes") && "kept" !in lines.last())
    }

    @Test fun noIndexNoCarry() {
        assertNull(input().indexCarry())
    }

    @Test fun parallelSelectionGivesTheSequentialResult() {
        val files = (0 until 300).associate { i ->
            "p/C$i.smali" to """.class public Lp/C$i;
.super Ljava/lang/Object;

.method public static m$i(Ljava/lang/String;)Z
    .locals 1

    const/4 v0, 0x${i % 2}

    return v0
.end method
"""
        }
        val dex = DexTree.buildDex(files, api)
        val sel = MethodSelector(Args(j("""{"sigRegex": "public static m\\d*7\\(Ljava/lang/String;\\)Z"}""")))
        val saved = Parallel.workers
        try {
            Parallel.workers = 1
            val sequential = sel.select(DexTree(listOf("classes.dex" to dex), api)).map { it.path to it.sigs }
            Parallel.workers = 4
            val parallel = sel.select(DexTree(listOf("classes.dex" to dex), api)).map { it.path to it.sigs }
            assertEquals(30, sequential.size)
            assertEquals(sequential, parallel)
        } finally {
            Parallel.workers = saved
        }
    }

    @Test fun anUnassemblablePatchFails() {
        val t = tree()
        t.write("smali_classes2/w2/k.smali", "not smali at all")
        try {
            t.rebuild()
            org.junit.Assert.fail()
        } catch (e: PatchFailure) {
            assertTrue("does not assemble" in e.message!!)
        }
    }
}
