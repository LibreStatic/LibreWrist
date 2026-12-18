import java.io.StringReader
import java.util.Properties

// Pure JVM patch engine: interprets catalogue/catalogue.json on APK binaries. It runs both on the
// host (tests, equivalence oracle) and inside the Android app, so it must stay Android-compatible:
// no AWT, no javax.xml transformers, nothing above the Java 17 API level that API 31 lacks.
plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    api(libs.smali.dexlib2)
    implementation(libs.smali.smali)
    implementation(libs.smali.baksmali)
    implementation(libs.arsclib)
    implementation(libs.apksig)

    testImplementation(libs.junit4)
}

// Android API guard. The engine runs inside the app, whose minSdk is 31, but as a pure JVM module it
// is compiled against the JDK, and the app's lint does not apply NewApi to it. So a JDK method that
// Android 12 lacks compiles fine and only fails on the device (issue #41: InputStream.readNBytes(int)
// is API 33). This compilation builds the main sources a second time against the API 31 android.jar
// instead of the JDK, so such a call is an unresolved reference. It produces nothing that ships.
val engineMinSdk = 31
val androidSdkDir: Provider<String> = providers.environmentVariable("ANDROID_HOME")
    .orElse(providers.environmentVariable("ANDROID_SDK_ROOT"))
    // Parsed as properties, so an escaped path (Android Studio writes `C\:\\...` on Windows) decodes
    // to the same directory the Android build uses.
    .orElse(providers.fileContents(rootProject.layout.projectDirectory.file("local.properties")).asText.map { text ->
        Properties().apply { load(StringReader(text)) }.getProperty("sdk.dir").orEmpty()
    })
val minSdkAndroidJar: Provider<File> = run {
    val platform = "platforms/android-$engineMinSdk/android.jar" // a local: the lambda must not capture the script
    androidSdkDir.map { File(it, platform) }
}

val androidApiCheck = kotlin.target.compilations.create("androidApiCheck") {
    defaultSourceSet.kotlin.srcDir("src/main/kotlin")
    compileTaskProvider.configure {
        compilerOptions.freeCompilerArgs.add("-no-jdk")
        // Locals, so the action captures no script object (configuration cache).
        val jar = minSdkAndroidJar
        val missing = "install the SDK package \"platforms;android-$engineMinSdk\""
        doFirst { check(jar.get().isFile) { "missing ${jar.get()}: $missing" } }
    }
}
configurations.named("androidApiCheckImplementation") {
    extendsFrom(configurations.getByName("api"), configurations.getByName("implementation"))
}
dependencies {
    "androidApiCheckCompileOnly"(files(minSdkAndroidJar))
}
tasks.named("check") { dependsOn(androidApiCheck.compileTaskProvider) }

// Environment variables of the opt-in equivalence oracle (see OracleTest); forwarded to the test
// JVM through Gradle so that the daemon's own environment does not matter.
val oracleVariables = listOf("SHM_ORACLE_APKS", "SHM_ORACLE_WORK", "SHM_ORACLE_ONLY", "SHM_ORACLE_KEEP")
// Variables of the opt-in real-APK run (see RealApkPatchTest).
val realApkVariables = listOf("SHM_REAL_APK", "SHM_REAL_OUT", "SHM_REAL_CATALOGUE", "SHM_REAL_INPUT", "SHM_REAL_PROFILE", "SHM_REAL_INJECT", "SHM_REAL_KEYS", "OPENSHM_KEYS_DIR")

tasks.test {
    // CI runs :engine:test, not check: keep the API guard on that path.
    dependsOn(androidApiCheck.compileTaskProvider)
    // Heap for the equivalence oracle, which handles whole APKs; the Gradle daemon stays small.
    maxHeapSize = System.getenv("SHM_TEST_HEAP") ?: "3g"
    systemProperty("shm.repoRoot", rootProject.projectDir.parentFile.absolutePath)
    // The real bridge APKs for RealOwnAppTest, when the own-code build is part of the same run.
    systemProperty("shm.ownCodeApps", rootProject.projectDir.resolve("app/build/intermediates/ownCode/owncode/apps").absolutePath)
    mustRunAfter(":app:buildBridgePhoneApk", ":app:buildBridgeWatchApk")
    // The tests read the committed catalogue and its signature: re-run them when it changes.
    inputs.dir(rootProject.projectDir.parentFile.resolve("catalogue")).withPropertyName("catalogue")
    for (name in oracleVariables + realApkVariables) {
        providers.environmentVariable(name).orNull?.let { environment(name, it) }
    }
    // An oracle run depends on files outside the build; never skip it as up to date.
    if (providers.environmentVariable("SHM_ORACLE_APKS").isPresent) outputs.upToDateWhen { false }
    if (providers.environmentVariable("SHM_REAL_APK").isPresent) outputs.upToDateWhen { false }
}
