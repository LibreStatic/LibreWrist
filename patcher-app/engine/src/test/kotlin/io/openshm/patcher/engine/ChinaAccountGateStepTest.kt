package io.openshm.patcher.engine

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The `shealth-china-account-gate` step must match its own patched form: re-applying it is a
 * no-op, and the post-build self-check finds it again in the recompiled APK, where baksmali
 * renders the code back (labels canonical, no unreferenced labels).
 */
class ChinaAccountGateStepTest {
    private val root = File(System.getProperty("shm.repoRoot"))
    private val api = 26

    private fun step(): Map<String, Any?> {
        @Suppress("UNCHECKED_CAST")
        val patterns = (Json.parse(File(root, "catalogue/catalogue.json").readText()) as Map<String, Any?>)["patterns"] as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val ops = (patterns["shealth-china-account-gate"] as Map<String, Any?>)["ops"] as List<Map<String, Any?>>
        return ops.single { it["op"] == "insertInMethodAtMatch" }
    }

    /** One stock-shaped OOBE path: the account-country check, then the Smart Switch check. */
    private fun site(cls: String, static: Boolean, ctx: String, r: String, r2: String) = """
.class public final L$cls;
.super Ljava/lang/Object;

.method public ${if (static) "static " else ""}final q0(Landroid/content/Context;)V
    .registers 6

    invoke-static {$ctx}, Lzz1;->a(Landroid/content/Context;)Z

    move-result $r

    if-eqz $r, :cond_a

    invoke-static {$ctx}, Lcom/samsung/android/sdk/healthdata/privileged/smartswitch/SmartSwitchUtil;->isRestoreAvailable(Landroid/content/Context;)Z

    move-result $r2

    if-nez $r2, :cond_a

    const-string $r2, "Global APK, China SACC, NO Smart Switch"

    invoke-static {$r2}, Lzz1;->b(Ljava/lang/String;)V

    :cond_a
    return-void
.end method
"""

    @Test fun matchesItsOwnPatchedAndRebuiltForm() {
        val dex = DexTree.buildDex(mapOf(
            "c3g.smali" to site("c3g", static = false, ctx = "p1", r = "v3", r2 = "v0"),
            "zq0.smali" to site("zq0", static = true, ctx = "p0", r = "v1", r2 = "v0"),
        ), api)
        val tree = DexTree(listOf("classes.dex" to dex), api)
        val ctx = PatchContext(tree)
        val op = OpRegistry.prepare("insertInMethodAtMatch", step() - "op")

        val first = op.apply(ctx)
        assertEquals(2, first.size)
        assertTrue(first.none { "already applied" in it })
        val patched = tree.read("smali/c3g.smali")
        assertTrue("move-result v3\n\n    const/4 v3, 0x0\n\n    if-eqz v3, :cond_" in patched)

        // re-applying finds both sites already applied and changes nothing
        val second = op.apply(ctx)
        assertEquals(2, second.size)
        assertTrue(second.all { "already applied" in it })
        assertEquals(patched, tree.read("smali/c3g.smali"))
        assertEquals(2, op.verifyApplied(ctx).size)

        // the on-device self-check reads the recompiled APK with canonical labels
        val result = tree.rebuild()
        val back = DexTree(listOf("classes.dex" to result.changed.single().bytes), api)
        assertTrue("    const/4 v1, 0x0\n\n    if-eqz v1, :cond_" in back.read("smali/zq0.smali"))
        val rebuilt = PatchContext(CanonicalLabelsTree(back), canon = SmaliText::canonLabels)
        assertEquals(2, op.verifyApplied(rebuilt).size)
    }
}
