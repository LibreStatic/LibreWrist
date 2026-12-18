package io.openshm.patcher.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RequiredLiteralsTest {
    private fun lits(py: String) = PyRegex.requiredLiterals(py)

    @Test fun plainRunsBetweenWildcards() {
        assertEquals(listOf("public static ", "(Ljava/lang/String;)Z"), lits("""public static \w+\(Ljava/lang/String;\)Z"""))
        assertEquals(listOf("public ", "(Lcom/samsung/SleepItem;L", ";)Ljava/lang/Object;"), lits("""public \w+\(Lcom/samsung/SleepItem;L\w+;\)Ljava/lang/Object;"""))
        assertEquals(listOf("isEnabled()Z"), lits("""isEnabled\(\)Z"""))
    }

    @Test fun optionalAndRepeatedCharactersAreNotRequiredBeyondTheirFirstCopy() {
        assertEquals(listOf("xyz"), lits("abc?xyz"))
        assertEquals(listOf("xyz"), lits("ab?xyz"))
        assertEquals(listOf("def"), lits("abc*def"))
        assertEquals(listOf("def"), lits("abc{0,2}def"))
        assertEquals(listOf("abc"), lits("abc+"))
        assertEquals(listOf("abc", "def"), lits("abc+def"))
        assertEquals(listOf("abc", "def"), lits("abc+?def"))
    }

    @Test fun whatItDoesNotUnderstandGivesNoNeedles() {
        for (re in listOf("foo|bar", "(?i)foobar", "a(b|c)defg", "\\Qfoobar\\E", "foo\\p{Alpha}bar", "(?P=x)foobar", "foobar(")) {
            assertEquals(re, emptyList<String>(), lits(re))
        }
    }

    @Test fun groupsClassesAndLabelCharactersAreNotUsed() {
        assertEquals(listOf("after"), lits("(?:inside)[abc]after"))
        assertEquals(listOf("tail"), lits("(?P<g>head)x{2}tail"))
        assertEquals(emptyList<String>(), lits("x:cond_0 y"))
        assertEquals(listOf("com/x"), lits("Lcom/x"))
    }

    /** The soundness property: every string the regex matches contains every needle. */
    @Test fun everyMatchContainsEveryNeedle() {
        val cases = mapOf(
            """public static \w+\(Ljava/lang/String;\)Z""" to listOf("public static foo(Ljava/lang/String;)Z", "public static a1(Ljava/lang/String;)Z"),
            """public (final )?\w+\(\)V""" to listOf("public final run()V", "public run()V"),
            """private (?:static )?get\w*\(\)Ljava/lang/String;""" to listOf("private static get()Ljava/lang/String;", "private getName()Ljava/lang/String;"),
            """a+bc?d{2}e""" to listOf("abdde", "aaabcdde"),
            """x.y[0-9]z\.w""" to listOf("xAy5z.w"),
        )
        for ((re, samples) in cases) {
            val p = PyRegex.compile(re)
            val needles = lits(re)
            for (s in samples) {
                assertTrue("$re must match $s", p.matcher(s).matches())
                for (n in needles) assertTrue("'$n' of $re in $s", n in s)
            }
        }
    }
}
