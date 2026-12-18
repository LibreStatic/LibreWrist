package io.openshm.patcher.engine

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test

/**
 * Opt-in: runs the whole [Patcher] pipeline on a real APK and prints the phase report (times, index
 * and cache lines) and the output sha256, to profile a build on the host and to check that a change
 * of the engine leaves the output bytes alone (run before and after, compare the sha256).
 *
 * Skipped unless SHM_REAL_APK is set. Variables:
 *
 *   SHM_REAL_APK        the input APK (it must be the catalogue input SHM_REAL_INPUT)
 *   SHM_REAL_OUT        the signed output APK (a scratch path, not the repository or /tmp)
 *   SHM_REAL_CATALOGUE  catalogue JSON (default: the repository's catalogue/catalogue.json)
 *   SHM_REAL_INPUT      catalogue input id (default shealth-phone)
 *   SHM_REAL_PROFILE    catalogue profile (default shealth)
 *   SHM_REAL_INJECT     comma separated injection names the profile wants (stub classes stand in
 *                       for the real code; default: none)
 *   SHM_REAL_KEYS       directory with patcher.p12 and patcher.pass (default OPENSHM_KEYS_DIR or
 *                       ~/.local/share/openshm/keys)
 *   SHM_TEST_HEAP       heap of the test JVM (default 3g, as for the oracle)
 *
 * The report is in the test's system-out (the XML files under engine/build/test-results/test).
 */
class RealApkPatchTest {
    @Test fun patchTheRealApkAndReport() {
        val apk = System.getenv("SHM_REAL_APK")
        Assume.assumeTrue("SHM_REAL_APK is not set", apk != null)
        val repo = File(System.getProperty("shm.repoRoot"))
        val catalogue = Catalogue.parse((System.getenv("SHM_REAL_CATALOGUE")?.let { File(it) } ?: File(repo, "catalogue/catalogue.json")).readText())
        val keys = File(System.getenv("SHM_REAL_KEYS") ?: System.getenv("OPENSHM_KEYS_DIR") ?: (System.getProperty("user.home") + "/.local/share/openshm/keys"))
        val key = SigningKey.fromKeyStore(File(keys, "patcher.p12"), File(keys, "patcher.pass").readText().trim().toCharArray())
        val out = File(requireNotNull(System.getenv("SHM_REAL_OUT")) { "SHM_REAL_OUT is not set" })
        val injections = (System.getenv("SHM_REAL_INJECT") ?: "").split(',').filter { it.isNotEmpty() }.associateWith { name ->
            val cls = "com/example/Stub" + name.filter { it.isLetterOrDigit() }
            InjectionSource { mapOf("$cls.smali" to ".class public L$cls;\n.super Ljava/lang/Object;\n") }
        }
        val request = PatchRequest(
            File(apk), System.getenv("SHM_REAL_INPUT") ?: "shealth-phone", System.getenv("SHM_REAL_PROFILE") ?: "shealth", "com.example",
            injections, outputApk = out, signingKey = key, workDir = out.absoluteFile.parentFile,
        )
        val t0 = System.nanoTime()
        val report = Patcher(catalogue).patch(request)
        println(report.text())
        println("total ${(System.nanoTime() - t0) / 1_000_000} ms, output sha256 ${report.outputSha256}")
        assertTrue(report.error, report.ok)
    }
}
