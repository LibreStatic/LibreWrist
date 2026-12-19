# Third-party components of the patcher app

Every library the app or its engine ships with must be listed here with its licence before it is
added to a build file. Build-only and test-only tools are listed separately.

## Shipped in the app

| Component | Coordinates | Licence | Used by |
|---|---|---|---|
| libadb-android | `com.github.MuntashirAkon:libadb-android:3.1.1` (JitPack) | GPL-3.0-or-later **or** Apache-2.0 (we use Apache-2.0; per-file SPDX header `GPL-3.0-or-later OR Apache-2.0`; the POM only says "Other") | `:adb` |
| spake2-java (Android binding) | `com.github.MuntashirAkon.spake2-java:spake2-android:2.2.1` (JitPack, pulled by libadb-android) | LGPL-3.0 (POM; dynamically linked native library, see note) | `:adb`, via libadb-android |
| Bouncy Castle | `org.bouncycastle:bcprov-jdk15to18:1.81` (Maven Central; also pulled by libadb-android at the same version) | MIT (Bouncy Castle Licence) | `:adb` (self-signed ADB certificate), `:app` (self-signed signing certificate) and libadb-android |
| Conscrypt | `org.conscrypt:conscrypt-android:2.5.3` (Maven Central) | Apache-2.0 | `:adb`: TLS 1.3 and key-material export for pairing, loaded by libadb-android reflectively |
| AndroidX Annotation | `androidx.annotation:annotation:1.9.1` (pulled by libadb-android) | Apache-2.0 | `:adb`, via libadb-android |
| Jetpack Compose (BOM, UI, foundation, runtime) | `androidx.compose:compose-bom` and the libraries it pins | Apache-2.0 | `:app` |
| Material 3 (incl. the Expressive APIs: `MaterialExpressiveTheme`, `MaterialShapes`, wavy progress) | `androidx.compose.material3:material3` | Apache-2.0 | `:app` |
| Material Icons Extended | `androidx.compose.material:material-icons-extended` | Apache-2.0 | `:app` |
| Compose Google Fonts (downloadable fonts API; Roboto Flex is fetched at runtime through Google Play services, no font file is bundled) | `androidx.compose.ui:ui-text-google-fonts` | Apache-2.0 (Roboto Flex itself: SIL OFL 1.1) | `:app` |
| Navigation Compose | `androidx.navigation:navigation-compose` | Apache-2.0 | `:app` |
| Credential Manager | `androidx.credentials:credentials` 1.5.0 | Apache-2.0 | `:app`; saves and reads the exported signing key's password in the system password manager |
| Credential Manager Play services provider | `androidx.credentials:credentials-play-services-auth` 1.5.0 | Apache-2.0 | `:app`; Google Password Manager on Android 12 and 13. Pulls the Google Play services auth client libraries (`com.google.android.gms`, Android SDK / Play services terms, not Apache-2.0) as transitive dependencies |
| Google Play services Block Store | `com.google.android.gms:play-services-auth-blockstore` 16.4.0 | Android SDK / Play services terms (not Apache-2.0) | `:app`; optional extra copy of the signing key in the Google account (end-to-end encrypted cloud backup). Used only when Google Play services is present; every failure falls back to the normal file backup |
| Lifecycle (runtime and ViewModel for Compose) | `androidx.lifecycle:lifecycle-runtime-compose`, `lifecycle-viewmodel-compose` | Apache-2.0 | `:app` |
| Activity Compose, Core KTX | `androidx.activity:activity-compose`, `androidx.core:core-ktx` | Apache-2.0 | `:app` |
| kotlinx.coroutines | `org.jetbrains.kotlinx:kotlinx-coroutines-core`, `kotlinx-coroutines-android` 1.9.0 (Maven Central) | Apache-2.0 | `:adb` (declared directly); reaches `:app` through `:adb` and the AndroidX libraries |
| kotlinx.serialization core | `org.jetbrains.kotlinx:kotlinx-serialization-core` 1.7.3 | Apache-2.0 | transitive of the AndroidX libraries |
| Google Play services client libraries pulled by the Credential Manager provider | `com.google.android.gms:play-services-auth` 21.1.1, `play-services-auth-api-phone` 18.0.2, `play-services-auth-base` 18.0.10, `play-services-base` 18.5.0, `play-services-basement` 18.4.0, `play-services-fido` 21.0.0, `play-services-identity-credentials` 16.0.0-alpha02, `play-services-tasks` 18.2.0 | Android SDK / Play services terms (not Apache-2.0) | transitive of `credentials-play-services-auth` and `play-services-auth-blockstore` |
| Sign in with Google ID library | `com.google.android.libraries.identity.googleid:googleid` 1.1.0 | Android SDK / Play services terms (not Apache-2.0) | transitive of `credentials-play-services-auth` |
| Other AndroidX libraries pulled transitively | `androidx.biometric:biometric` 1.1.0 (adds `USE_BIOMETRIC` / `USE_FINGERPRINT` to the manifest), `androidx.appcompat:appcompat` 1.2.0, `androidx.fragment:fragment` 1.5.7, `androidx.window:window` 1.5.0, and the rest of the AndroidX graph resolved by the Compose BOM | Apache-2.0 | transitive of Credential Manager and Compose |
| Annotation artifacts | `com.google.errorprone:error_prone_annotations` 2.11.0, `com.google.j2objc:j2objc-annotations` 1.3, `org.jspecify:jspecify` 1.0.0 | Apache-2.0 | transitive (no runtime code) |

Note: libadb-android states that its spake2 dependency is LGPL. It is linked dynamically as a
separate library, which keeps the app's own licence choice open; the exact licence text of each
version in use must be checked when the version is pinned. Verified for the pinned versions: the
libadb-android 3.1.1 sources carry `GPL-3.0-or-later OR Apache-2.0` headers (one file also carries
`BSD-3-Clause`), and the spake2-android 2.2.1 POM declares LGPL-3.0. The native libraries of
spake2-android and conscrypt-android 2.5.3 have 16 KiB ELF segment alignment (checked on arm64-v8a).

Considered and not used: `sun-security-android` (the certificate generator libadb-android's README
suggests) is GPL-2.0 per its POM, so the ADB certificate is generated with Bouncy Castle instead.

### Patch engine (`:engine`)

| Component | Coordinates | Licence | Used for |
|---|---|---|---|
| smali / baksmali / dexlib2 / smali-util | `com.android.tools.smali:smali`, `smali-baksmali`, `smali-dexlib2`, `smali-util` 3.0.10 | BSD-3-Clause | dex disassembly and assembly |
| ARSCLib | `io.github.reandroid:ARSCLib` 1.4.0 | Apache-2.0 | binary AndroidManifest.xml and resources.arsc |
| apksig | `com.android.tools.build:apksig` 9.3.1 | Apache-2.0 | APK signing and signature verification |
| Kotlin standard library | `org.jetbrains.kotlin:kotlin-stdlib`, `org.jetbrains:annotations` | Apache-2.0 | language runtime |
| Guava (Android flavour) and its support artifacts | `com.google.guava:guava` 31.1-android, `failureaccess`, `listenablefuture`; `com.google.errorprone:error_prone_annotations`, `com.google.j2objc:j2objc-annotations` | Apache-2.0 | transitive of dexlib2 |
| Checker Framework annotations | `org.checkerframework:checker-qual` | MIT | transitive of Guava |
| JSR-305 | `com.google.code.findbugs:jsr305` | BSD-3-Clause | transitive of dexlib2 |
| JCommander | `org.jcommander:jcommander` | Apache-2.0 | transitive of smali |
| ANTLR 3 runtime, tool and ST4 / StringTemplate 3, ANTLR 2 | `org.antlr:antlr-runtime`, `antlr`, `ST4`, `stringtemplate`; `antlr:antlr` | BSD-3-Clause (ANTLR 2: BSD-style, public domain) | transitive of the smali assembler |
| Framework resource ids | `engine/src/main/resources/io/openshm/patcher/engine/framework-ids.txt` | Apache-2.0 (AOSP) | `android:` attribute and style ids; plain `name=id` data generated from the public Android SDK `android.jar` by `engine/tools/GenFrameworkIds.java` (no SDK code is copied) |

Licences were written down from the published metadata of the pinned versions; re-check the exact
text when a version changes. No jar is committed to this repository.

## Bundled into the watch bridge APK

Not part of the patcher app's own dependency graph: `app/own-code.gradle.kts` resolves them in the
`bridgeWatchLibs` configuration (Maven Central / Google Maven, pinned in `gradle/verification-metadata.xml`),
extracts the jars (AAR `classes.jar`; AAR resources are not packaged) and dexes them into the
`shm-bridge-watch.apk` asset, whose code ends up on the user's watch. Only that APK carries them. Closure
of `androidx.health:health-services-client:1.1.0` (runtime variant). Licences are those of the published POMs.

| Component | Coordinates | Licence | Used for |
|---|---|---|---|
| Health Services client | `androidx.health:health-services-client:1.1.0` | Apache-2.0 | workouts through Health Services (declared directly) |
| Health Services protobuf (shaded protobuf-lite) | `androidx.health:health-services-client-external-protobuf:1.1.0` | BSD-3-Clause (POM) | transitive |
| Health Services protos | `androidx.health:health-services-client-proto:1.1.0` | Apache-2.0 | transitive |
| AndroidX Annotation (JVM) | `androidx.annotation:annotation-jvm:1.8.1` | Apache-2.0 | transitive |
| AndroidX Annotation Experimental | `androidx.annotation:annotation-experimental:1.1.0` | Apache-2.0 | transitive |
| AndroidX Arch Core runtime | `androidx.arch.core:core-runtime:2.1.0` | Apache-2.0 | transitive |
| AndroidX Arch Core common | `androidx.arch.core:core-common:2.1.0` | Apache-2.0 | transitive |
| AndroidX Collection | `androidx.collection:collection:1.0.0` | Apache-2.0 | transitive |
| AndroidX Concurrent futures | `androidx.concurrent:concurrent-futures:1.1.0` | Apache-2.0 | transitive |
| AndroidX Concurrent futures (Kotlin) | `androidx.concurrent:concurrent-futures-ktx:1.1.0` | Apache-2.0 | transitive |
| AndroidX Core | `androidx.core:core:1.7.0` | Apache-2.0 | transitive |
| AndroidX Core KTX | `androidx.core:core-ktx:1.7.0` | Apache-2.0 | transitive |
| AndroidX Lifecycle common | `androidx.lifecycle:lifecycle-common:2.3.1` | Apache-2.0 | transitive |
| AndroidX Lifecycle runtime | `androidx.lifecycle:lifecycle-runtime:2.3.1` | Apache-2.0 | transitive |
| AndroidX VersionedParcelable | `androidx.versionedparcelable:versionedparcelable:1.1.1` | Apache-2.0 | transitive |
| Guava (Android flavour) | `com.google.guava:guava:32.0.1-android` | Apache-2.0 | transitive |
| Guava failureaccess | `com.google.guava:failureaccess:1.0.1` | Apache-2.0 | transitive of Guava |
| Guava listenablefuture (empty placeholder) | `com.google.guava:listenablefuture:9999.0-empty-to-avoid-conflict-with-guava` | Apache-2.0 | transitive of Guava (no classes) |
| JSR-305 annotations | `com.google.code.findbugs:jsr305:3.0.2` | Apache-2.0 (POM) | transitive of Guava (no runtime code) |
| Checker Framework annotations | `org.checkerframework:checker-qual:3.33.0` | MIT | transitive of Guava (no runtime code) |
| Error Prone annotations | `com.google.errorprone:error_prone_annotations:2.18.0` | Apache-2.0 | transitive of Guava (no runtime code) |
| J2ObjC annotations | `com.google.j2objc:j2objc-annotations:2.8` | Apache-2.0 | transitive of Guava (no runtime code) |
| JSpecify | `org.jspecify:jspecify:1.0.0` | Apache-2.0 | transitive (no runtime code) |
| Kotlin standard library | `org.jetbrains.kotlin:kotlin-stdlib:2.1.20` | Apache-2.0 | transitive |
| JetBrains annotations | `org.jetbrains:annotations:23.0.0` | Apache-2.0 | transitive of the Kotlin standard library (no runtime code) |
| kotlinx.coroutines (JVM core) | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.9.0` | Apache-2.0 | transitive of the Health Services client |

## Build and test only (never in the app)

| Component | Coordinates | Licence |
|---|---|---|
| Compose Driver (headless Compose renderer with an HTTP API; `tools/compose-driver`, test classpath only) | `io.github.jdemeulenaere:compose-driver` 0.5.0 | Apache-2.0 (from the artifact POM) |
| Robolectric (runs the Compose Driver server and any Android unit test) | `org.robolectric:robolectric` | MIT (from the artifact POM) |
| AndroidX Test JUnit ext and runner (on-device tests of `:adb`) | `androidx.test.ext:junit`, `androidx.test:runner` | Apache-2.0 |
| Compose UI Test manifest (debug builds with the driver enabled only) | `androidx.compose.ui:ui-test-manifest` | Apache-2.0 |
| Compose tooling and tooling-preview (`@Preview`, debug builds only) | `androidx.compose.ui:ui-tooling`, `ui-tooling-preview` | Apache-2.0 |
| JUnit 4, kotlinx-coroutines-test | `junit:junit`, `org.jetbrains.kotlinx:kotlinx-coroutines-test` | EPL-1.0, Apache-2.0 |
| Compose UI Test JUnit4 (unit tests of `:app`) | `androidx.compose.ui:ui-test-junit4` | Apache-2.0 |
| Gradle (build tool; distribution pinned by `distributionSha256Sum` in `gradle/wrapper/gradle-wrapper.properties`, checked by `gradlew`) | Gradle 9.5.0 | Apache-2.0 |
| Android Gradle Plugin | `com.android.application` / `com.android.library` 9.3.1 | Apache-2.0 |
| Kotlin Gradle plugins (JVM, Compose compiler) | `org.jetbrains.kotlin.jvm`, `org.jetbrains.kotlin.plugin.compose` 2.4.10 | Apache-2.0 |
| apktool (PC pipeline only, `scripts/fetch_deps.sh`, SHA-256 pinned; not used by the patcher app) | `apktool_3.0.3.jar` (GitHub release) | Apache-2.0 |
| Android SDK build-tools (`d8`, `aapt2`) and platform `android.jar` (build the own-code assets in `app/own-code.gradle.kts`; run at build time only, never shipped; `PLATFORM_API` / `BUILD_TOOLS_VERSION`, default 36 / 36.0.0) | Android SDK `build-tools;36.0.0`, `platforms;android-36` | Apache-2.0 (build-tools, `d8`); Android SDK licence terms (platform) |
