package io.openshm.patcher.engine

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Stages the real bridge APKs (built by `:app:buildBridge{Phone,Watch}Apk`) and injection dex files
 * (`:app:buildWatchModDex`, `:app:buildAlarmForkDex`) with a dotted prefix of
 * three parts, like the app does on the phone, so every compiled class of our own code must still
 * assemble after the rename (javac-made names such as enum switch maps included). Skipped when the
 * own-code build has not run; `:engine:test` runs after it whenever both are in one Gradle run.
 */
class RealOwnAppTest {
    private val dir = Files.createTempDirectory("real-own-app").toFile()
    private val catalogue = Catalogue.parse(File(System.getProperty("shm.repoRoot"), "catalogue/catalogue.json").readText())
    private val apps = File(System.getProperty("shm.ownCodeApps") ?: "/nonexistent")
    private val injections = File(System.getProperty("shm.ownCodeInjections") ?: "/nonexistent")

    @After fun tearDown() {
        dir.deleteRecursively()
    }

    private fun key(): SigningKey {
        val ks = File(dir, "k.p12")
        val p = ProcessBuilder(File(System.getProperty("java.home"), "bin/keytool").path, "-genkeypair", "-alias", "k", "-keyalg", "EC",
            "-groupname", "secp256r1", "-validity", "30", "-dname", "CN=test", "-keystore", ks.path, "-storetype", "PKCS12",
            "-storepass", "changeit", "-keypass", "changeit").redirectErrorStream(true).start()
        p.inputStream.readBytes()
        assertEquals(0, p.waitFor())
        return SigningKey.fromKeyStore(ks, "changeit".toCharArray())
    }

    private fun build(outputId: String, apk: String, cert: String?) {
        val placeholder = File(apps, apk)
        assumeTrue("own-code APK not built: $placeholder", placeholder.isFile)
        val copy = File(dir, apk).also { placeholder.copyTo(it) }
        val report = OwnAppBuilder(catalogue).build(
            OwnAppRequest(copy, outputId, "io.openshm.u29b49c", cert, File(dir, "out-$apk"), key(), dir),
        )
        assertNull(report.text(), report.error)
    }

    @Test fun thePhoneBridgeStagesWithADottedPrefix() = build("bridge-phone", "shm-bridge-phone.apk", "ab".repeat(32))

    @Test fun theWatchBridgeStagesWithADottedPrefix() = build("bridge-watch", "shm-bridge-watch.apk", null)

    private fun stageInjection(name: String) {
        val dex = File(injections, "$name.dex")
        assumeTrue("own-code dex not built: $dex", dex.isFile)
        val classes = DexInjection(dex.readBytes(), "io.openshm.u29b49c").classes()
        DexTree.buildDex(classes, 26)
    }

    @Test fun theWatchModInjectionStagesWithADottedPrefix() = stageInjection("watch-mod")

    @Test fun theAlarmForkInjectionStagesWithADottedPrefix() = stageInjection("alarm-fork")
}
