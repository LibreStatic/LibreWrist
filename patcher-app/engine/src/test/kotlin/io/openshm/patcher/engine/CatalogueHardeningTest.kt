package io.openshm.patcher.engine

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Feature-scoped grants (`forApp`), the strict `inputs[]` schema and the closed `inject` vocabulary. */
class CatalogueHardeningTest {
    private val root = File(System.getProperty("shm.repoRoot"))
    private val original = File(root, "catalogue/catalogue.json").readText()

    private fun mutated(from: String, to: String, text: String = original): String {
        assertTrue("anchor not found: $from", from in text)
        return text.replaceFirst(from, to)
    }

    private fun assertRejected(text: String, expected: String) {
        try {
            Catalogue.parse(text)
            fail("expected a problem containing '$expected'")
        } catch (e: CatalogueException) {
            assertTrue(e.problems.toString(), e.problems.any { expected in it })
        }
    }

    private val forAlarm = "\"forApp\": \"alarm\""
    private val firstInputObtain = "\"obtain\": {\n        \"apkmirror\": \"samsung-electronics-co-ltd/samsung-health-monitor-2\","
    private val firstInputSdk = "\"minSdk\": 31,"

    @Test fun committedCatalogueTagsTheAlarmOnlyGrants() {
        val c = Catalogue.parse(original)
        val tagged = c.grants.flatMap { (out, list) -> list.filter { it.forApp != null }.map { Triple(out, it.kind, it.forApp) } }
        assertEquals(
            listOf(Triple("bridge-watch", "appop", "alarm"), Triple("bridge-watch", "notificationListener", "alarm")),
            tagged.sortedBy { it.second },
        )
        assertTrue(c.minAppVersion >= 73)
        for ((out, list) in c.grants) for (g in list) {
            assertTrue("$out ${g.kind} ${g.fields} has no why", g.why != null)
            for ((loc, table) in c.strings) assertTrue("$loc lacks ${g.why}", g.why in table)
        }
    }

    @Test fun forAppMayNameAnyOptionalApp() {
        val c = Catalogue.parse(mutated(forAlarm, "\"forApp\": \"health-monitor\""))
        assertTrue(c.grants.getValue("bridge-watch").any { it.forApp == "health-monitor" })
    }

    @Test fun forAppMustNameAnExistingApp() {
        for (bad in listOf("\"alarms\"", "\"\"", "\"Alarm\"", "1", "null", "true", "[\"alarm\"]")) {
            assertRejected(mutated(forAlarm, "\"forApp\": $bad"), "forApp must be the id of an optional app")
        }
    }

    @Test fun forAppMustNameAnOptionalApp() {
        val required = mutated(
            "\"optional\": true,\n      \"icon\": \"favorite\"", "\"optional\": false,\n      \"icon\": \"favorite\"",
            mutated(forAlarm, "\"forApp\": \"samsung-health\""),
        )
        assertRejected(required, "forApp must be the id of an optional app")
    }

    @Test fun badInputsAreRejected() {
        val cases = listOf(
            mutated(firstInputSdk, "$firstInputSdk\n      \"extra\": 1,") to "unknown keys [extra]",
            mutated(firstInputSdk, "") to "missing keys [minSdk]",
            mutated(firstInputSdk, "\"minSdk\": \"31\",") to "minSdk must be an integer in 1..99",
            mutated(firstInputSdk, "\"minSdk\": true,") to "minSdk must be an integer in 1..99",
            mutated(firstInputSdk, "\"minSdk\": 100,") to "minSdk must be an integer in 1..99",
            mutated("\"targetSdk\": 35,", "\"targetSdk\": 0,") to "targetSdk must be an integer in 1..99",
            mutated("\"versionCode\": 1503011,", "\"versionCode\": 1.5,") to "versionCode must be an integer",
            mutated("\"dpi\": \"nodpi\",", "\"dpi\": 1,") to "dpi must match",
            mutated("\"format\": \"apk\",", "\"format\": \"apks\",") to "format \"apk\"",
            mutated("\"file\": \"shm-phone-1.5.3.011.apk\",", "\"file\": \"../x.apk\",") to "file must match",
            mutated("\"abis\": [\n        \"arm64-v8a\",", "\"abis\": [\n        \"arm64 v8a\",") to "abis must be a list",
            mutated(firstInputObtain, "\"obtain\": {\n        \"url\": \"https://x\",\n        \"apkmirror\": \"a\",") to
                "unknown obtain keys [url]",
            mutated(firstInputObtain, "\"obtain\": {\n        \"apkmirror\": \"a/../b\",") to "obtain.apkmirror must match",
            mutated(firstInputObtain, "\"obtain\": {\n        \"apkmirror\": \"https://x.org/a\",") to "obtain.apkmirror must match",
            mutated("\"apkmirrorRelease\": \"samsung-health-monitor-1-5-3-011-release\"", "\"apkmirrorRelease\": \"a/b\"") to
                "obtain.apkmirrorRelease must match",
            mutated("\"onApkMirror\": false,", "\"onApkMirror\": \"no\",") to "obtain.onApkMirror must be a boolean",
            mutated("\"yyb\": true", "\"yyb\": \"a b\"") to "obtain.yyb must be a boolean",
        )
        for ((text, expected) in cases) assertRejected(text, expected)
    }

    @Test fun yybSlugIsAccepted() {
        Catalogue.parse(mutated("\"yyb\": true", "\"yyb\": \"com.sec.android.app.shealth\""))
    }

    @Test fun unknownOrDuplicateInjectionIsRejected() {
        val anchor = "\"shm-watch\": [\n          \"watch-mod\"\n        ]"
        assertRejected(mutated(anchor, "\"shm-watch\": [\n          \"watch-mod\",\n          \"curl-sh\"\n        ]"),
            "unknown injection 'curl-sh'")
        assertRejected(mutated(anchor, "\"shm-watch\": [\n          \"watch-mod\",\n          \"watch-mod\"\n        ]"),
            "must be a list without duplicates")
    }

    @Test fun injectionNamesMatchTheBundledAssets() {
        assertEquals(listOf("watch-mod", "alarm-fork", "shealth-link"), Catalogue.INJECTIONS)
        val used = Catalogue.parse(original).profiles.values.flatMap { it.inject.values.flatten() }.toSet()
        assertTrue(Catalogue.INJECTIONS.containsAll(used))
    }
}
